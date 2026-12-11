package com.github.klboke.kkrepo.server.goartifact;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.persistence.jdbc.api.GoPrivateModuleDao;
import com.github.klboke.kkrepo.protocol.goartifact.GoVersions;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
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
 * Serves Go modules that live in private git hosts: runs {@code go mod download} with the SSH key or
 * HTTPS token stored per repository, so clients keep using one GOPROXY and need no GOPRIVATE.
 * Read access follows the repository's normal privileges.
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

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern NOT_FOUND = Pattern.compile(
      "(?i)(not found|could not be found|unknown revision|no matching versions|invalid version|repository .* not found|does not exist)");
  private static final Pattern HTTP_DENIED = Pattern.compile("(?<![.\\w])(401|403)(?![.\\w])");
  private static final long MEMORY_LIMIT = 1_048_576;

  private final GoPrivateModuleDao dao;
  private final Semaphore slots;
  private final long timeoutSeconds;
  private final String goBinary;
  private final String tempDir;
  private final long maxModuleBytes;
  private final long minFreeBytes;
  private final MeterRegistry meters;
  private final FencedLeaseManager leases;
  private volatile Boolean available;
  private volatile Boolean sshAvailable;

  public GoPrivateModuleService(GoPrivateModuleDao dao, int maxConcurrent, long timeoutSeconds, String goBinary) {
    this(dao, maxConcurrent, timeoutSeconds, goBinary, "", 500L << 20, 0, (MeterRegistry) null);
  }

  @Autowired
  public GoPrivateModuleService(
      GoPrivateModuleDao dao,
      @Value("${kkrepo.go.private.max-concurrent:16}") int maxConcurrent,
      @Value("${kkrepo.go.private.timeout-seconds:300}") long timeoutSeconds,
      @Value("${kkrepo.go.private.go-binary:go}") String goBinary,
      @Value("${kkrepo.go.private.temp-dir:}") String tempDir,
      @Value("${kkrepo.go.private.max-module-bytes:524288000}") long maxModuleBytes,
      @Value("${kkrepo.go.private.min-free-bytes:1073741824}") long minFreeBytes,
      ObjectProvider<MeterRegistry> meters) {
    this(dao, maxConcurrent, timeoutSeconds, goBinary, tempDir, maxModuleBytes, minFreeBytes,
        meters == null ? null : meters.getIfAvailable());
  }

  GoPrivateModuleService(GoPrivateModuleDao dao, int maxConcurrent, long timeoutSeconds, String goBinary,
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
    this.goBinary = goBinary;
    this.tempDir = tempDir == null ? "" : tempDir.trim();
    this.maxModuleBytes = maxModuleBytes;
    this.minFreeBytes = minFreeBytes;
    this.meters = meters;
  }

  /** True when the go and git binaries can run; checked once. */
  public boolean available() {
    Boolean current = available;
    if (current == null) {
      current = probe(goBinary, "version") && probe("git", "--version");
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

  /** Files of one {@code go mod download}; valid until the handler returns. */
  public interface VersionHandler<T> {
    T handle(Map<GoAssetKind, Path> files) throws IOException;
  }

  /**
   * Downloads module@version once and hands its .info, .mod and .zip to {@code handler}, so one git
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
            .description("Private Go module fetches run with go mod download")
            .tag("kind", path.kind().name().toLowerCase())
            .tag("outcome", outcome)
            .register(meters)
            .record(nanos, TimeUnit.NANOSECONDS);
      }
    }
  }

  private <T> T downloadVersion(long repositoryId, GoPath path, VersionHandler<T> handler)
      throws IOException {
    GoPrivateModuleDao.Config config = dao.find(repositoryId).orElseThrow(() -> new NotFound(path.path()));
    Path dir = createWorkDir();
    try {
      Map<GoAssetKind, Path> files = new EnumMap<>(GoAssetKind.class);
      boolean acquired = false;
      try {
        acquired = slots.tryAcquire(timeoutSeconds, TimeUnit.SECONDS);
        if (!acquired) throw new IOException("Too many concurrent private module fetches");
        writeConfig(dir, config);
        JsonNode out = run(dir, config, "mod", "download", "-json", path.module() + "@" + path.version());
        addFile(files, GoAssetKind.INFO, out.path("Info").asText());
        addFile(files, GoAssetKind.MODULE, out.path("GoMod").asText());
        addFile(files, GoAssetKind.PACKAGE, out.path("Zip").asText());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted", e);
      } finally {
        if (acquired) slots.release();
      }
      Path zip = files.get(GoAssetKind.PACKAGE);
      if (zip != null && tooBig(zip)) {
        if (path.kind() == GoAssetKind.PACKAGE) checkSize(zip);
        files.remove(GoAssetKind.PACKAGE);
      }
      if (!files.containsKey(path.kind())) throw new NotFound(path.path());
      return handler.handle(files);
    } finally {
      deleteQuietly(dir);
    }
  }

  private static void addFile(Map<GoAssetKind, Path> files, GoAssetKind kind, String file) {
    if (file != null && !file.isBlank() && Files.exists(Paths.get(file))) files.put(kind, Paths.get(file));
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
      List<String> versions = withWorkDir(config, dir -> listVersions(dir, config, module));
      return new TestResult(true, (System.nanoTime() - start) / 1_000_000, versions,
          versions.isEmpty() ? "Connected; the module has no tagged versions" : "Connected");
    } catch (NotFound e) {
      return new TestResult(false, (System.nanoTime() - start) / 1_000_000, List.of(),
          "Module not found or not accessible: " + e.getMessage());
    } catch (IOException | RuntimeException e) {
      return new TestResult(false, (System.nanoTime() - start) / 1_000_000, List.of(), e.getMessage());
    }
  }

  private interface Work<T> {
    T run(Path dir) throws IOException, InterruptedException;
  }

  /** Runs {@code work} in a fresh temp dir holding the credentials; the dir is removed afterwards. */
  private <T> T withWorkDir(GoPrivateModuleDao.Config config, Work<T> work) throws IOException {
    boolean acquired = false;
    Path dir = createWorkDir();
    try {
      acquired = slots.tryAcquire(timeoutSeconds, TimeUnit.SECONDS);
      if (!acquired) throw new IOException("Too many concurrent private module fetches");
      writeConfig(dir, config);
      return work.run(dir);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted", e);
    } finally {
      if (acquired) slots.release();
      deleteQuietly(dir);
    }
  }

  private Path createWorkDir() throws IOException {
    Path base = tempDir.isEmpty() ? Paths.get(System.getProperty("java.io.tmpdir")) : Paths.get(tempDir);
    Files.createDirectories(base);
    long free = Files.getFileStore(base).getUsableSpace();
    if (minFreeBytes > 0 && free < minFreeBytes) {
      throw new IOException("Not enough free disk space in " + base + " for private module fetches ("
          + (free >> 20) + " MiB free, " + (minFreeBytes >> 20) + " MiB required)");
    }
    return Files.createTempDirectory(base, "kkrepo-go-");
  }

  private List<String> listVersions(Path dir, GoPrivateModuleDao.Config config, String module)
      throws IOException, InterruptedException {
    JsonNode out = run(dir, config, "list", "-m", "-versions", "-json", module + "@latest");
    List<String> versions = new ArrayList<>();
    for (JsonNode v : out.path("Versions")) versions.add(v.asText());
    return GoVersions.listVersions(versions);
  }

  private InputStream fetchLocked(long repositoryId, GoPath path) throws IOException {
    GoPrivateModuleDao.Config config = dao.find(repositoryId).orElseThrow(() -> new NotFound(path.path()));
    String module = path.module();
    boolean acquired = false;
    Path dir = createWorkDir();
    boolean keep = false;
    try {
      acquired = slots.tryAcquire(timeoutSeconds, TimeUnit.SECONDS);
      if (!acquired) throw new IOException("Too many concurrent private module fetches");
      writeConfig(dir, config);
      switch (path.kind()) {
        case LIST -> {
          return new ByteArrayInputStream(
              String.join("\n", listVersions(dir, config, module)).getBytes(StandardCharsets.UTF_8));
        }
        case LATEST -> {
          JsonNode out = run(dir, config, "mod", "download", "-json", module + "@latest");
          return readSmall(dir, out.path("Info").asText());
        }
        default -> {
          JsonNode out = run(dir, config, "mod", "download", "-json", module + "@" + path.version());
          String file = switch (path.kind()) {
            case INFO -> out.path("Info").asText();
            case MODULE -> out.path("GoMod").asText();
            default -> out.path("Zip").asText();
          };
          InputStream body = open(dir, file);
          keep = true;
          return body;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted", e);
    } finally {
      if (acquired) slots.release();
      if (!keep) deleteQuietly(dir);
    }
  }

  private static InputStream readSmall(Path dir, String file) throws IOException {
    if (file == null || file.isBlank() || !Files.exists(Paths.get(file))) throw new NotFound(file);
    return new ByteArrayInputStream(Files.readAllBytes(Paths.get(file)));
  }

  private InputStream open(Path dir, String file) throws IOException {
    if (file == null || file.isBlank() || !Files.exists(Paths.get(file))) throw new NotFound(file);
    Path f = Paths.get(file);
    checkSize(f);
    long size = Files.size(f);
    // Small files are read now so the temp dir can go; the zip streams and cleans up on close.
    if (size < MEMORY_LIMIT) {
      byte[] bytes = Files.readAllBytes(f);
      deleteQuietly(dir);
      return new ByteArrayInputStream(bytes);
    }
    return new FilterInputStream(Files.newInputStream(f)) {
      @Override
      public void close() throws IOException {
        try {
          super.close();
        } finally {
          deleteQuietly(dir);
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
      // go (go-get discovery) and git (curl) both read $HOME/.netrc.
      String login = blank(c.httpsUsername()) ? "oauth2" : c.httpsUsername().trim();
      StringBuilder netrc = new StringBuilder();
      for (String host : hosts(c.patterns())) {
        netrc.append("machine ").append(host).append(" login ").append(login)
            .append(" password ").append(c.httpsToken().trim()).append('\n');
      }
      writeSecret(dir.resolve(".netrc"), netrc.toString());
    }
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

  private JsonNode run(Path dir, GoPrivateModuleDao.Config config, String... args)
      throws IOException, InterruptedException {
    List<String> cmd = new ArrayList<>();
    cmd.add(goBinary);
    cmd.addAll(List.of(args));
    ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
    Map<String, String> env = pb.environment();
    env.put("HOME", dir.toString());
    env.put("NETRC", dir.resolve(".netrc").toString());
    env.put("GOMODCACHE", dir.resolve("mod").toString());
    env.put("GOCACHE", dir.resolve("cache").toString());
    env.put("GOPATH", dir.resolve("gopath").toString());
    env.put("GOFLAGS", "-modcacherw");
    env.put("GOPROXY", "direct");
    env.put("GOSUMDB", "off");
    env.put("GOPRIVATE", "*");
    env.put("GOTOOLCHAIN", "local");
    env.put("GIT_TERMINAL_PROMPT", "0");
    env.put("GIT_CONFIG_GLOBAL", dir.resolve("gitconfig").toString());
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    String hostKeys = config.insecureHostKey()
        ? " -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"
        : " -o StrictHostKeyChecking=yes -o UserKnownHostsFile=" + dir.resolve("known_hosts");
    String identity = !usesSsh(config) || blank(config.sshPrivateKey()) ? "" : " -i " + dir.resolve("id") + " -o IdentitiesOnly=yes";
    env.put("GIT_SSH_COMMAND", "ssh -F " + dir.resolve("ssh_config") + identity + " -o BatchMode=yes" + hostKeys);
    Path outFile = dir.resolve("out.json");
    Path errFile = dir.resolve("err.txt");
    pb.redirectOutput(outFile.toFile()).redirectError(errFile.toFile());
    Process p = pb.start();
    if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      throw new IOException("go " + String.join(" ", args) + " timed out after " + timeoutSeconds + "s");
    }
    String out = Files.exists(outFile) ? Files.readString(outFile) : "";
    String err = Files.exists(errFile) ? Files.readString(errFile) : "";
    JsonNode json;
    try {
      json = out.isBlank() ? JSON.createObjectNode() : JSON.readTree(out);
    } catch (IOException e) {
      json = JSON.createObjectNode();
    }
    String jsonErr = json.path("Error").asText("");
    if (p.exitValue() != 0 || !jsonErr.isEmpty()) {
      String msg = (jsonErr.isEmpty() ? err : jsonErr + "\n" + err).trim();
      String hint = explain(msg);
      if (hint == null && NOT_FOUND.matcher(msg).find()) throw new NotFound(shorten(msg));
      throw new IOException((hint == null ? "go failed" : hint) + ": " + shorten(msg));
    }
    return json;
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

  private static String shorten(String msg) {
    return msg.length() > 500 ? msg.substring(0, 500) : msg;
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
