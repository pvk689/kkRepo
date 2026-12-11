package com.github.klboke.kkrepo.server.goartifact;

import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.persistence.jdbc.api.GoPrivateModuleDao;
import com.github.klboke.kkrepo.protocol.goartifact.GoVersions;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager;
import com.google.common.util.concurrent.Striped;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Serves Go modules that live in private git hosts: fetches them with git using the SSH key or
 * HTTPS token stored per repository and builds .info/.mod/.zip the way the go command does, so
 * clients keep using one GOPROXY and need no GOPRIVATE. Read access follows the repository's
 * normal privileges.
 *
 * <p>Multi-replica: one fetch per module version across replicas (database lease); the bare git
 * repositories under the temp dir and the repo-root cache are node-local, rebuildable caches.
 */
@Service
public class GoPrivateModuleService {
  private static final Logger log = LoggerFactory.getLogger(GoPrivateModuleService.class);

  public static final class NotFound extends RuntimeException {
    NotFound(String message) {
      super(message);
    }
  }

  /** Another replica cached the file while this request waited for the lease. */
  public static final class AlreadyCached extends RuntimeException {
    AlreadyCached() {
      super("cached", null, false, false);
    }
  }

  public record TestResult(boolean ok, long durationMs, List<String> versions, String message) {}

  private static final Pattern HTTP_DENIED = Pattern.compile("(?<![.\\w])(401|403)(?![.\\w])");
  private static final long MEMORY_LIMIT = 1_048_576;
  private static final Duration GIT_CACHE_IDLE = Duration.ofDays(7);
  private static final long SWEEP_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(10);

  private final GoPrivateModuleDao dao;
  private final Semaphore slots;
  private final long timeoutSeconds;
  private final String tempDir;
  private final long maxModuleBytes;
  private final long minFreeBytes;
  private final MeterRegistry meters;
  private final FencedLeaseManager leases;
  private final LocalCache<String, GoImportDiscovery.RepoRoot> roots = LocalCacheFactory.standard()
      .<String, GoImportDiscovery.RepoRoot>builder("go-private-repo-roots")
      .maximumSize(10_000)
      .expireAfterWrite(Duration.ofHours(1))
      .build();
  private final Striped<Lock> repoLocks = Striped.lock(64);
  private volatile HttpClient goGetClient = GoImportDiscovery.newClient(null);
  private volatile String goGetScheme = "https";
  private volatile Boolean available;
  private volatile Boolean sshAvailable;
  private volatile long lastSweep = System.nanoTime() - SWEEP_INTERVAL_NANOS;

  @Autowired
  public GoPrivateModuleService(
      GoPrivateModuleDao dao,
      @Value("${kkrepo.go.private.max-concurrent:16}") int maxConcurrent,
      @Value("${kkrepo.go.private.timeout-seconds:300}") long timeoutSeconds,
      @Value("${kkrepo.go.private.temp-dir:}") String tempDir,
      @Value("${kkrepo.go.private.max-module-bytes:524288000}") long maxModuleBytes,
      @Value("${kkrepo.go.private.min-free-bytes:1073741824}") long minFreeBytes,
      ObjectProvider<MeterRegistry> meters) {
    this(dao, maxConcurrent, timeoutSeconds, tempDir, maxModuleBytes, minFreeBytes,
        meters == null ? null : meters.getIfAvailable());
  }

  GoPrivateModuleService(GoPrivateModuleDao dao, int maxConcurrent, long timeoutSeconds,
      String tempDir, long maxModuleBytes, long minFreeBytes, MeterRegistry meters) {
    this.dao = dao;
    // One fetch per module version across replicas.
    this.leases = new FencedLeaseManager(new FencedLeaseManager.Store() {
      @Override
      public Optional<FencedLeaseManager.Row> tryAcquireLease(
          String key, String owner, Instant now, Instant expiresAt) {
        return dao.tryAcquireLease(key, owner, now, expiresAt)
            .map(r -> new FencedLeaseManager.Row(r.leaseKey(), r.owner(), r.fencingToken(), r.expiresAt()));
      }

      @Override
      public boolean renewLease(String key, String owner, long token, Instant now, Instant expiresAt) {
        return dao.renewLease(key, owner, token, now, expiresAt);
      }

      @Override
      public void releaseLease(String key, String owner, long token) {
        dao.releaseLease(key, owner, token);
      }
    }, Duration.ofSeconds(timeoutSeconds + 60), Duration.ofSeconds(timeoutSeconds), "go-private-lease-renewal",
        key -> new IllegalStateException("Another replica is fetching this module: " + key));
    this.slots = new Semaphore(Math.max(1, maxConcurrent));
    this.timeoutSeconds = timeoutSeconds;
    this.tempDir = tempDir == null ? "" : tempDir.trim();
    this.maxModuleBytes = maxModuleBytes;
    this.minFreeBytes = minFreeBytes;
    this.meters = meters;
  }

  /** True when the git binary can run; checked once. */
  public boolean available() {
    Boolean current = available;
    if (current == null) {
      current = probe("git", "--version");
      available = current;
    }
    return current;
  }

  /** True when the ssh client can run; only needed for SSH keys. */
  public boolean sshAvailable() {
    Boolean current = sshAvailable;
    if (current == null) {
      current = probe("ssh", "-V");
      sshAvailable = current;
    }
    return current;
  }

  private static boolean probe(String... cmd) {
    try {
      Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
          .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
      if (!p.waitFor(10, TimeUnit.SECONDS)) {
        p.destroyForcibly();
        return false;
      }
      return p.exitValue() == 0;
    } catch (IOException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  public boolean matches(long repositoryId, GoPath path) {
    if (!available()) return false;
    Optional<GoPrivateModuleDao.Config> config = dao.find(repositoryId);
    if (config.isEmpty() || !config.get().enabled()) return false;
    return matchesPatterns(config.get().patterns(), path.module());
  }

  static boolean matchesPatterns(String patterns, String module) {
    for (String p : patternList(patterns)) {
      if (p.endsWith("/*")) {
        String prefix = p.substring(0, p.length() - 1);
        if (module.startsWith(prefix) || module.equals(p.substring(0, p.length() - 2))) return true;
      } else if (module.equals(p) || module.startsWith(p + "/")) {
        return true;
      }
    }
    return false;
  }

  private static List<String> patternList(String patterns) {
    List<String> out = new ArrayList<>();
    if (patterns == null) return out;
    for (String raw : patterns.split("[,\\s]+")) {
      if (!raw.isBlank()) out.add(raw.trim());
    }
    return out;
  }

  /** SSH unless only an HTTPS token is stored. */
  static boolean usesSsh(GoPrivateModuleDao.Config c) {
    return !blank(c.sshPrivateKey()) || blank(c.httpsToken());
  }

  static String authMethod(GoPrivateModuleDao.Config c) {
    return usesSsh(c) ? "SSH" : "HTTPS";
  }

  /** Hosts of the patterns, without port: the machines the HTTPS token is sent to. */
  static Set<String> hosts(String patterns) {
    Set<String> out = new LinkedHashSet<>();
    for (String p : patternList(patterns)) {
      String host = p.split("/", 2)[0];
      int colon = host.indexOf(':');
      if (colon > 0) host = host.substring(0, colon);
      if (!host.isEmpty() && !host.contains("*")) out.add(host);
    }
    return out;
  }

  /** Returns the body for the requested path; closing it removes the temp files. */
  public InputStream fetch(long repositoryId, GoPath path, BooleanSupplier cachedNow) throws IOException {
    return measured(repositoryId, path, "go-private:" + repositoryId + ":" + path.path(), cachedNow,
        () -> fetchLocked(repositoryId, path));
  }

  /** The .info, .mod and .zip of one version; valid until the handler returns. */
  public interface VersionHandler<T> {
    T handle(Map<GoAssetKind, Path> files) throws IOException;
  }

  /**
   * Fetches module@version once and hands its .info, .mod and .zip to {@code handler}, so one git
   * fetch fills the cache for all three. The lease is per version: parallel requests for the
   * three files of a version wait for the first one, then find their file cached.
   */
  public <T> T fetchVersion(long repositoryId, GoPath path, BooleanSupplier cachedNow,
      VersionHandler<T> handler) throws IOException {
    String key = "go-private:" + repositoryId + ":" + path.module() + "@" + path.version();
    return measured(repositoryId, path, key, cachedNow, () -> downloadVersion(repositoryId, path, handler));
  }

  private interface Locked<T> {
    T run() throws IOException;
  }

  private <T> T measured(long repositoryId, GoPath path, String key, BooleanSupplier cachedNow,
      Locked<T> work) throws IOException {
    long start = System.nanoTime();
    String outcome = "error";
    try {
      try (FencedLeaseManager.Lease lease = leases.acquire(key)) {
        if (cachedNow.getAsBoolean()) {
          outcome = "cached";
          throw new AlreadyCached();
        }
        T result = work.run();
        outcome = "ok";
        return result;
      }
    } catch (NotFound e) {
      outcome = "not_found";
      log.info("Private Go module not found: repository={} path={} reason={}", repositoryId, path.path(), e.getMessage());
      throw e;
    } catch (IOException | RuntimeException e) {
      if (!(e instanceof AlreadyCached)) {
        log.warn("Private Go module fetch failed: repository={} path={} error={}",
            repositoryId, path.path(), e.getMessage());
      }
      throw e;
    } finally {
      long nanos = System.nanoTime() - start;
      log.info("Private Go module fetch: repository={} path={} kind={} outcome={} durationMs={}",
          repositoryId, path.path(), path.kind(), outcome, nanos / 1_000_000);
      if (meters != null) {
        Timer.builder("kkrepo_go_private_fetch")
            .description("Private Go module fetches from git")
            .tag("kind", path.kind().name().toLowerCase())
            .tag("outcome", outcome)
            .register(meters)
            .record(nanos, TimeUnit.NANOSECONDS);
      }
    }
  }

  private interface Work<T> {
    T run(GoGitModuleSource source, Path dir) throws IOException;
  }

  /** Runs {@code work} with a fresh temp dir holding the credentials; the dir is removed afterwards unless kept. */
  private <T> T withSource(long scope, GoPrivateModuleDao.Config config, String module, Work<T> work)
      throws IOException {
    boolean acquired = false;
    Path dir = createWorkDir();
    try {
      acquired = slots.tryAcquire(timeoutSeconds, TimeUnit.SECONDS);
      if (!acquired) throw new IOException("Too many concurrent private module fetches");
      writeConfig(dir, config);
      GoGit git = new GoGit(dir, gitEnv(dir, config), timeoutSeconds);
      GoImportDiscovery discovery = new GoImportDiscovery(goGetClient, goGetScheme,
          usesSsh(config) ? null : new GoImportDiscovery.Credentials(httpsLogin(config), config.httpsToken().trim(),
              hosts(config.patterns())));
      GoGitModuleSource source = new GoGitModuleSource(git, gitCacheRoot(), Long.toString(scope), roots,
          repoLocks, module, discovery);
      return work.run(source, dir);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted", e);
    } finally {
      if (acquired) slots.release();
      deleteQuietly(dir);
    }
  }

  private <T> T downloadVersion(long repositoryId, GoPath path, VersionHandler<T> handler) throws IOException {
    GoPrivateModuleDao.Config config = dao.find(repositoryId).orElseThrow(() -> new NotFound(path.path()));
    return withSource(repositoryId, config, path.module(), (source, dir) -> {
      Map<GoAssetKind, Path> files = download(source, dir, path);
      return handler.handle(files);
    });
  }

  private Map<GoAssetKind, Path> download(GoGitModuleSource source, Path dir, GoPath path) throws IOException {
    Path out = Files.createDirectory(dir.resolve("out"));
    GoGitModuleSource.Files3 got = source.download(path.version(), out);
    Map<GoAssetKind, Path> files = new EnumMap<>(GoAssetKind.class);
    files.put(GoAssetKind.INFO, Files.write(out.resolve("v.info"), got.info()));
    files.put(GoAssetKind.MODULE, Files.write(out.resolve("v.mod"), got.mod()));
    files.put(GoAssetKind.PACKAGE, got.zip());
    if (tooBig(got.zip())) {
      if (path.kind() == GoAssetKind.PACKAGE) checkSize(got.zip());
      files.remove(GoAssetKind.PACKAGE);
    }
    return files;
  }

  private boolean tooBig(Path file) throws IOException {
    return maxModuleBytes > 0 && Files.size(file) > maxModuleBytes;
  }

  private void checkSize(Path file) throws IOException {
    if (tooBig(file)) {
      throw new IOException("Module file is " + (Files.size(file) >> 20) + " MiB, above the limit of "
          + (maxModuleBytes >> 20) + " MiB (kkrepo.go.private.max-module-bytes)");
    }
  }

  /** Lists the versions of {@code module} with an unsaved config, for the admin "Test connection". */
  public TestResult test(GoPrivateModuleDao.Config config, String module) {
    long start = System.nanoTime();
    try {
      // A scope of its own so an unsaved config never reuses another one's repositories.
      long scope = -1 - Math.abs((long) java.util.Objects.hash(config.repositoryId(), config.sshPrivateKey(),
          config.httpsToken(), config.gitConfig()));
      List<String> versions = withSource(scope, config, module,
          (source, dir) -> GoVersions.listVersions(source.versions()));
      return new TestResult(true, (System.nanoTime() - start) / 1_000_000, versions,
          versions.isEmpty() ? "Connected; the module has no tagged versions" : "Connected");
    } catch (NotFound e) {
      return new TestResult(false, (System.nanoTime() - start) / 1_000_000, List.of(),
          "Module not found or not accessible: " + e.getMessage());
    } catch (IOException | RuntimeException e) {
      return new TestResult(false, (System.nanoTime() - start) / 1_000_000, List.of(), e.getMessage());
    }
  }

  private Path baseDir() {
    return tempDir.isEmpty() ? Paths.get(System.getProperty("java.io.tmpdir")) : Paths.get(tempDir);
  }

  private Path gitCacheRoot() {
    return baseDir().resolve("kkrepo-go-git");
  }

  private Path createWorkDir() throws IOException {
    Path base = baseDir();
    Files.createDirectories(base);
    sweepGitCache(base);
    long free = Files.getFileStore(base).getUsableSpace();
    if (minFreeBytes > 0 && free < minFreeBytes) {
      throw new IOException("Not enough free disk space in " + base + " for private module fetches ("
          + (free >> 20) + " MiB free, " + (minFreeBytes >> 20) + " MiB required)");
    }
    return Files.createTempDirectory(base, "kkrepo-go-");
  }

  /**
   * Drops cached git repositories idle for a week, and the least recently used ones while free
   * space is below min-free-bytes. Repositories in use are skipped.
   */
  void sweepGitCache(Path base) {
    long now = System.nanoTime();
    boolean lowSpace;
    try {
      lowSpace = minFreeBytes > 0 && Files.getFileStore(base).getUsableSpace() < minFreeBytes;
    } catch (IOException e) {
      lowSpace = false;
    }
    if (!lowSpace && now - lastSweep < SWEEP_INTERVAL_NANOS) return;
    lastSweep = now;
    Path root = gitCacheRoot();
    if (!Files.isDirectory(root)) return;
    List<Path> repos;
    try (Stream<Path> list = Files.list(root)) {
      repos = new ArrayList<>(list.filter(Files::isDirectory).toList());
    } catch (IOException e) {
      return;
    }
    Map<Path, Instant> used = new HashMap<>();
    for (Path repo : repos) used.put(repo, lastUsed(repo));
    repos.sort(Comparator.comparing(used::get));
    Instant idle = Instant.now().minus(GIT_CACHE_IDLE);
    for (Path repo : repos) {
      boolean stale = used.get(repo).isBefore(idle);
      if (!stale && !lowSpace) continue;
      Lock lock = repoLocks.get(repo.getFileName().toString());
      if (!lock.tryLock()) continue;
      try {
        deleteQuietly(repo);
        log.info("Removed cached git repository of private Go modules: {}", repo.getFileName());
      } finally {
        lock.unlock();
      }
      if (lowSpace) {
        try {
          lowSpace = Files.getFileStore(base).getUsableSpace() < minFreeBytes;
        } catch (IOException e) {
          lowSpace = false;
        }
      }
    }
  }

  private static Instant lastUsed(Path repo) {
    try {
      Path marker = repo.resolve(GoGitModuleSource.MARKER);
      FileTime t = Files.getLastModifiedTime(Files.exists(marker) ? marker : repo);
      return t.toInstant();
    } catch (IOException e) {
      return Instant.EPOCH;
    }
  }

  private InputStream fetchLocked(long repositoryId, GoPath path) throws IOException {
    GoPrivateModuleDao.Config config = dao.find(repositoryId).orElseThrow(() -> new NotFound(path.path()));
    return withSource(repositoryId, config, path.module(), (source, dir) -> switch (path.kind()) {
      case LIST -> new ByteArrayInputStream(
          String.join("\n", GoVersions.listVersions(source.versions())).getBytes(StandardCharsets.UTF_8));
      case LATEST -> new ByteArrayInputStream(source.latest().json().getBytes(StandardCharsets.UTF_8));
      default -> open(download(source, dir, path).get(path.kind()), path);
    });
  }

  /** Reads the file now when small; otherwise copies it out of the work dir, removed on close. */
  private InputStream open(Path file, GoPath path) throws IOException {
    if (file == null) throw new NotFound(path.path());
    checkSize(file);
    if (Files.size(file) < MEMORY_LIMIT) return new ByteArrayInputStream(Files.readAllBytes(file));
    Path copy = Files.createTempFile(baseDir(), "kkrepo-go-body-", ".tmp");
    Files.move(file, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    return new FilterInputStream(Files.newInputStream(copy)) {
      @Override
      public void close() throws IOException {
        try {
          super.close();
        } finally {
          Files.deleteIfExists(copy);
        }
      }
    };
  }

  private static void writeConfig(Path dir, GoPrivateModuleDao.Config c) throws IOException {
    boolean ssh = usesSsh(c);
    if (ssh && !blank(c.sshPrivateKey())) writeSecret(dir.resolve("id"), ensureNl(c.sshPrivateKey()));
    Files.writeString(dir.resolve("ssh_config"), ensureNl(c.sshConfig()));
    Files.writeString(dir.resolve("known_hosts"), ensureNl(c.sshKnownHosts()));
    Files.writeString(dir.resolve("gitconfig"), ensureNl(c.gitConfig()));
    if (!ssh) {
      // git over HTTPS (curl) reads $HOME/.netrc.
      String login = httpsLogin(c);
      StringBuilder netrc = new StringBuilder();
      for (String host : hosts(c.patterns())) {
        netrc.append("machine ").append(host).append(" login ").append(login)
            .append(" password ").append(c.httpsToken().trim()).append('\n');
      }
      writeSecret(dir.resolve(".netrc"), netrc.toString());
    }
  }

  private static String httpsLogin(GoPrivateModuleDao.Config c) {
    return blank(c.httpsUsername()) ? "oauth2" : c.httpsUsername().trim();
  }

  /** Tests only: go-get discovery over {@code scheme} through {@code proxy}. */
  void goGetForTests(String scheme, ProxySelector proxy) {
    goGetScheme = scheme;
    goGetClient = GoImportDiscovery.newClient(proxy);
  }

  private static Map<String, String> gitEnv(Path dir, GoPrivateModuleDao.Config config) {
    Map<String, String> env = new HashMap<>();
    env.put("HOME", dir.toString());
    env.put("NETRC", dir.resolve(".netrc").toString());
    env.put("GIT_TERMINAL_PROMPT", "0");
    env.put("GIT_CONFIG_GLOBAL", dir.resolve("gitconfig").toString());
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    env.put("GIT_CEILING_DIRECTORIES", dir.getParent().toString());
    String hostKeys = config.insecureHostKey()
        ? " -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"
        : " -o StrictHostKeyChecking=yes -o UserKnownHostsFile=" + dir.resolve("known_hosts");
    String identity = !usesSsh(config) || blank(config.sshPrivateKey())
        ? "" : " -i " + dir.resolve("id") + " -o IdentitiesOnly=yes";
    env.put("GIT_SSH_COMMAND", "ssh -F " + dir.resolve("ssh_config") + identity + " -o BatchMode=yes" + hostKeys);
    return env;
  }

  private static void writeSecret(Path file, String content) throws IOException {
    Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.writeString(file, content);
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  private static String ensureNl(String s) {
    return s == null ? "" : s.endsWith("\n") ? s : s + "\n";
  }

  /** A short reason for common git / ssh failures, or null. */
  static String explain(String msg) {
    String m = msg.toLowerCase();
    if (m.contains("permission denied (publickey")) return "SSH key rejected by the git host";
    if (m.contains("host key verification failed") || m.contains("no matching host key")) {
      return "SSH host key not trusted (check Trusted SSH host keys)";
    }
    if (m.contains("could not resolve hostname") || m.contains("could not resolve host")
        || m.contains("no such host")) {
      return "Git host name cannot be resolved";
    }
    if (m.contains("connection timed out") || m.contains("operation timed out")) return "Connection to the git host timed out";
    if (m.contains("connection refused")) return "Connection to the git host refused";
    if (m.contains("terminal prompts disabled") || m.contains("could not read username")
        || m.contains("authentication failed") || m.contains("http basic: access denied")
        || HTTP_DENIED.matcher(m).find()) {
      return "HTTPS credentials missing or rejected";
    }
    return null;
  }

  private static void deleteQuietly(Path dir) {
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
      });
    } catch (IOException ignored) {
    }
  }
}
