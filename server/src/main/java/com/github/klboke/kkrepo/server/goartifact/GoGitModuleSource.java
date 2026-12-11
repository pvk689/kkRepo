package com.github.klboke.kkrepo.server.goartifact;

import com.github.klboke.kkrepo.cache.LocalCache;
import com.google.common.util.concurrent.Striped;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves one private module straight from git, the way cmd/go modfetch does with GOPROXY=direct
 * (codeRepo over codehost/git), without the go binary: repo root like RepoRootForImportPath,
 * versions from tags, .info/.mod/.zip from a node-local bare repository.
 */
final class GoGitModuleSource {
  private static final Logger log = LoggerFactory.getLogger(GoGitModuleSource.class);
  static final String MARKER = "kkrepo-last-used";
  private static final Pattern NOT_FOUND = Pattern.compile(
      "(?i)(not found|could not be found|does not exist|does not appear to be a git repository|unknown revision|returned error: 404"
          + "|couldn't find remote ref|no such ref)");
  private static final Pattern HEX = Pattern.compile("^[0-9a-f]+$");

  /** A .info / @latest answer; Origin as the go command writes it into its module cache. */
  record RevInfo(String version, Instant time, String url, String subdir, String hash, String ref) {
    String json() {
      StringBuilder o = new StringBuilder("{\"VCS\":\"git\",\"URL\":").append(quote(url));
      if (!subdir.isEmpty()) o.append(",\"Subdir\":").append(quote(subdir));
      o.append(",\"Hash\":").append(quote(hash));
      if (!ref.isEmpty() && !GoModuleRules.isPseudoVersion(version)) o.append(",\"Ref\":").append(quote(ref));
      return "{\"Version\":" + quote(version) + ",\"Time\":\"" + time + "\",\"Origin\":" + o + "}}";
    }
  }

  static String quote(String s) {
    StringBuilder b = new StringBuilder("\"");
    for (char c : s.toCharArray()) {
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '<' -> b.append("\\u003c");
        case '>' -> b.append("\\u003e");
        case '&' -> b.append("\\u0026");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        case ' ', ' ' -> b.append(String.format("\\u%04x", (int) c));
        default -> {
          if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
          else b.append(c);
        }
      }
    }
    return b.append('"').toString();
  }

  record Files3(byte[] info, byte[] mod, Path zip) {}

  private record Dir(String dir, byte[] gomod) {}

  private record Rev(String hash, Instant time) {}

  private final GoGit git;
  private final Path cacheRoot;
  private final String scope;
  private final LocalCache<String, GoImportDiscovery.RepoRoot> roots;
  private final Striped<Lock> locks;
  private final String module;
  private final GoImportDiscovery discovery;

  private String root;
  private String repoUrl;
  private Map<String, String> refs;
  private String codeDir;
  private String pathMajor;
  private String pseudoMajor;
  private Path repo;
  private boolean fetchedAll;
  // The ref a pseudo-version's commit was fetched through, deepened for the base-tag check.
  private String tipRef;
  private String tipHash;

  GoGitModuleSource(GoGit git, Path cacheRoot, String scope, LocalCache<String, GoImportDiscovery.RepoRoot> roots,
      Striped<Lock> locks, String module, GoImportDiscovery discovery) {
    this.git = git;
    this.cacheRoot = cacheRoot;
    this.scope = scope;
    this.roots = roots;
    this.locks = locks;
    this.module = module;
    this.discovery = discovery;
  }

  // ---- repository root ----

  /** Finds the git repository holding the module and loads its refs. */
  void open() throws IOException {
    if (refs != null) return;
    String key = scope + " " + module;
    GoImportDiscovery.RepoRoot cached = roots.getIfPresent(key);
    if (cached != null) {
      try {
        refs = lsRemote(cached.url());
        setRoot(cached);
        return;
      } catch (GoPrivateModuleService.NotFound e) {
        roots.invalidate(key);
      }
    }
    GoImportDiscovery.RepoRoot found = resolve();
    setRoot(found);
    roots.put(key, found);
  }

  /** cmd/go RepoRootForImportPath, with {@code git ls-remote} probing when go-get gives no usable root. */
  private GoImportDiscovery.RepoRoot resolve() throws IOException {
    GoImportDiscovery.Static known = GoImportDiscovery.fromVcsPaths(module);
    if (known != null && !known.schemeless()) {
      refs = lsRemote(known.repo());
      return new GoImportDiscovery.RepoRoot(known.root(), known.repo(), "");
    }
    if (known != null) {
      // As cmd/go pings a repo path ending in .git: the first secure scheme git accepts.
      IOException first = null;
      for (String s : List.of("https://", "ssh://")) {
        try {
          refs = lsRemote(s + known.repo());
          return new GoImportDiscovery.RepoRoot(known.root(), s + known.repo(), "");
        } catch (GoGit.HostUnreachable e) {
          if (first == null) first = e;
          break;
        } catch (IOException | GoPrivateModuleService.NotFound e) {
          if (first == null) first = e instanceof IOException io ? io : new IOException(e.getMessage());
        }
      }
      if (first instanceof GoGit.HostUnreachable || first instanceof GoGit.CredentialsRejected) throw first;
      throw new GoPrivateModuleService.NotFound(module + ": no secure protocol found for repository (" + first.getMessage() + ")");
    }
    try {
      GoImportDiscovery.RepoRoot found = discovery.discover(module, System.nanoTime() + git.remainingNanos());
      try {
        refs = lsRemote(found.url());
        return found;
      } catch (GoGit.HostUnreachable e) {
        throw e;
      } catch (IOException | GoPrivateModuleService.NotFound e) {
        log.debug("go-import root {} of {} rejected by git ls-remote, probing path prefixes: {}",
            found.root(), module, e.getMessage());
      }
    } catch (GoImportDiscovery.Failed e) {
      log.debug("go-get discovery of {} failed, probing path prefixes: {}", module, e.getMessage());
    }
    return probe();
  }

  /** The shortest prefix of the module path, from host plus two elements, that git accepts. */
  private GoImportDiscovery.RepoRoot probe() throws IOException {
    String[] segs = module.split("/");
    IOException credentials = null;
    IOException other = null;
    for (int n = Math.min(3, segs.length); n <= segs.length; n++) {
      String candidate = String.join("/", Arrays.copyOfRange(segs, 0, n));
      String url = "https://" + candidate + ".git";
      try {
        refs = lsRemote(url);
        return new GoImportDiscovery.RepoRoot(candidate, url, "");
      } catch (GoPrivateModuleService.NotFound e) {
        // not a repository; try a longer prefix
      } catch (GoGit.CredentialsRejected e) {
        if (credentials == null) credentials = e;
      } catch (GoGit.HostUnreachable e) {
        throw e;
      } catch (IOException e) {
        if (other == null) other = e;
      }
    }
    if (credentials != null) throw credentials;
    if (other != null) throw other;
    throw new GoPrivateModuleService.NotFound("no git repository found for " + module);
  }

  private void setRoot(GoImportDiscovery.RepoRoot rr) {
    this.root = rr.root();
    this.repoUrl = rr.url();
    if (!GoImportDiscovery.hasPathPrefix(module, root)) {
      throw new GoPrivateModuleService.NotFound("mismatched repo: found " + root + " for " + module);
    }
    GoModuleRules.SplitPath split = GoModuleRules.splitPathVersion(module);
    if (!split.ok()) throw new GoPrivateModuleService.NotFound("invalid module path " + module);
    String pathPrefix = root.equals(module) ? module : split.prefix();
    pathMajor = split.pathMajor();
    pseudoMajor = GoModuleRules.pathMajorPrefix(pathMajor);
    codeDir = "";
    if (!root.equals(module)) {
      if (!GoImportDiscovery.hasPathPrefix(pathPrefix, root)) {
        throw new GoPrivateModuleService.NotFound("repository rooted at " + root + " cannot contain module " + module);
      }
      codeDir = pathPrefix.substring(root.length()).replaceAll("^/+|/+$", "");
    }
    if (!rr.subdir().isEmpty()) {
      String joined = java.nio.file.Paths.get("/", codeDir, rr.subdir()).normalize().toString();
      codeDir = joined.replaceAll("^/+|/+$", "");
    }
  }

  private Map<String, String> lsRemote(String url) throws IOException {
    GoGit.Result r = git.run(null, "ls-remote", "-q", url);
    if (r.exit() != 0) throw fail(r, "git ls-remote");
    Map<String, String> out = new LinkedHashMap<>();
    for (String line : r.stdout().split("\n")) {
      String[] f = line.trim().split("\\s+");
      if (f.length != 2) continue;
      if (f[1].equals("HEAD") || f[1].startsWith("refs/heads/") || f[1].startsWith("refs/tags/")) out.put(f[1], f[0]);
    }
    for (String ref : List.copyOf(out.keySet())) {
      if (ref.endsWith("^{}")) {
        out.put(ref.substring(0, ref.length() - 3), out.remove(ref));
      }
    }
    return out;
  }

  /** NotFound for a missing repo / ref, else an IOException naming the cause. */
  static IOException fail(GoGit.Result r, String what) {
    String msg = r.stderr().trim();
    String hint = GoPrivateModuleService.explain(msg);
    String shortMsg = msg.length() > 500 ? msg.substring(0, 500) : msg;
    if (hint != null) {
      return hint.startsWith("HTTPS")
          ? new GoGit.CredentialsRejected(hint + ": " + shortMsg)
          : new GoGit.HostUnreachable(hint + ": " + shortMsg);
    }
    if (NOT_FOUND.matcher(msg).find()) throw new GoPrivateModuleService.NotFound(shortMsg);
    return new IOException(what + " failed: " + shortMsg);
  }

  private String tagPrefix() {
    return codeDir.isEmpty() ? "" : codeDir + "/";
  }

  // ---- versions ----

  /** The @v/list of the module: tags of its directory and major version, plus +incompatible ones. */
  List<String> versions() throws IOException {
    open();
    String p = tagPrefix();
    List<String> list = new ArrayList<>();
    List<String> incompatible = new ArrayList<>();
    for (String ref : refs.keySet()) {
      if (!ref.startsWith("refs/tags/" + p)) continue;
      String v = ref.substring("refs/tags/".length() + p.length());
      if (v.isEmpty() || !v.equals(GoModuleRules.canonical(v)) || GoModuleRules.isPseudoVersion(v)) continue;
      if (!GoModuleRules.matchPathMajor(v, pathMajor)) {
        if (codeDir.isEmpty() && pathMajor.isEmpty() && GoModuleRules.major(v).compareTo("v1") > 0) incompatible.add(v);
        continue;
      }
      list.add(v);
    }
    Comparator<String> order = Comparator.comparing((String v) -> v, GoModuleRules::compare)
        .thenComparing(Comparator.naturalOrder());
    list.sort(order);
    incompatible.sort(order);
    if (incompatible.isEmpty() || !pathMajor.isEmpty()) return list;
    return withRepo(() -> {
      if (!list.isEmpty() && tagHasRootGoMod(list.get(list.size() - 1))) return list;
      List<String> out = new ArrayList<>(list);
      String lastMajor = null;
      boolean lastMajorHasGoMod = false;
      for (int i = 0; i < incompatible.size(); i++) {
        String v = incompatible.get(i);
        String major = GoModuleRules.major(v);
        if (!major.equals(lastMajor)) {
          int j = i;
          while (j + 1 < incompatible.size() && GoModuleRules.major(incompatible.get(j + 1)).equals(major)) j++;
          lastMajor = major;
          lastMajorHasGoMod = tagHasRootGoMod(incompatible.get(j));
        }
        if (!lastMajorHasGoMod) out.add(v + "+incompatible");
      }
      return out;
    });
  }

  private boolean tagHasRootGoMod(String tag) throws IOException {
    String hash = refs.get("refs/tags/" + tag);
    ensureCommit("refs/tags/" + tag, hash);
    return readFile(hash, "go.mod", GoModuleRules.MAX_GO_MOD) != null;
  }

  /**
   * The @latest answer, as cmd/go's "latest" query: highest release, else highest prerelease, else
   * a pseudo-version of HEAD, leaving out versions retracted by the go.mod of the latest version
   * (found ignoring retractions). When every candidate is retracted there is no answer.
   */
  RevInfo latest() throws IOException {
    List<String> versions = versions();
    return withRepo(() -> {
      String top = pickLatest(versions, v -> true);
      RevInfo head = top == null ? headInfo(versions) : null;
      List<GoModuleRules.Retraction> retract = retractions(top != null ? statTag(top).hash() : head.hash());
      Predicate<String> allowed = v -> !GoModuleRules.isRetracted(retract, v);
      String pick = retract.isEmpty() ? top : pickLatest(versions, allowed);
      if (pick != null) return tagInfo(pick);
      if (head == null) head = headInfo(versions);
      if (allowed.test(head.version())) return head;
      throw new GoPrivateModuleService.NotFound(module + "@latest: no matching versions for query \"latest\""
          + " (all versions retracted)");
    });
  }

  /** queryMatcher.filterVersions plus the highest release / prerelease pick; null when none. */
  private String pickLatest(List<String> versions, Predicate<String> allowed) throws IOException {
    String release = null;
    String prerelease = null;
    boolean needIncompatible = false;
    String lastCompatible = null;
    for (String v : versions) {
      if (!allowed.test(v)) continue;
      if (!needIncompatible) {
        if (!v.endsWith("+incompatible")) {
          lastCompatible = v;
        } else if (lastCompatible != null) {
          if (hasGoMod(lastCompatible)) break;
          needIncompatible = true;
        }
      }
      if (GoModuleRules.prerelease(v).isEmpty()) {
        if (release == null || GoModuleRules.compare(v, release) > 0) release = v;
      } else if (prerelease == null || GoModuleRules.compare(v, prerelease) > 0) {
        prerelease = v;
      }
    }
    return release != null ? release : prerelease;
  }

  private boolean hasGoMod(String version) throws IOException {
    byte[] gomod = findDir(statTag(version).hash()).gomod();
    return gomod != null && !Arrays.equals(gomod, GoModuleRules.legacyGoMod(module));
  }

  /** Retractions in the module's go.mod at {@code hash}; none when it cannot be read. */
  private List<GoModuleRules.Retraction> retractions(String hash) throws IOException {
    try {
      return GoModuleRules.retractions(findDir(hash).gomod());
    } catch (GoPrivateModuleService.NotFound e) {
      return List.of();
    }
  }

  private RevInfo tagInfo(String version) throws IOException {
    Rev rev = statTag(version);
    String v = canonicalize(rev.hash(), GoModuleRules.canonical(stripIncompatible(version)), version);
    return info(v, rev);
  }

  private RevInfo info(String version, Rev rev) {
    String ref = GoModuleRules.isPseudoVersion(version) ? "" : "refs/tags/" + tagPrefix() + stripIncompatible(version);
    return new RevInfo(version, rev.time(), repoUrl, codeDir, rev.hash(), ref);
  }

  /**
   * codeRepo.Latest: the highest non-retracted canonical tag on HEAD, else a pseudo-version based
   * on the highest non-retracted tag merged into HEAD.
   */
  private RevInfo headInfo(List<String> versions) throws IOException {
    String head = refs.get("HEAD");
    if (head == null) throw new GoPrivateModuleService.NotFound("no commits in " + root);
    ensureCommit("HEAD", head);
    Rev rev = new Rev(head, commitTime(head));
    Predicate<String> retracted = retractedVersions(versions);
    String prefix = tagPrefix();
    String highest = "";
    for (Map.Entry<String, String> e : refs.entrySet()) {
      if (!e.getKey().startsWith("refs/tags/" + prefix) || !e.getValue().equals(head)) continue;
      String tag = e.getKey().substring("refs/tags/".length());
      String v = tagToVersion(tag);
      if (v.isEmpty() || !v.equals(tag.substring(prefix.length()))) continue;
      if (GoModuleRules.compare(highest, v) < 0 && !retracted.test(v)
          && (GoModuleRules.matchPathMajor(v, pathMajor) || canUseIncompatible(head, v, ""))) {
        highest = v;
      }
    }
    if (!highest.isEmpty()) return info(canonicalize(head, highest, ""), rev);
    String tag = recentTag(head, retracted);
    String base = tag == null ? "" : tagToVersion(tag);
    String v = GoModuleRules.pseudoVersion(pseudoMajor, base, rev.time(), head.substring(0, 12));
    return info(canonicalize(head, v, ""), rev);
  }

  /** codeRepo.retractedVersions: retractions of the highest compatible release (else prerelease). */
  private Predicate<String> retractedVersions(List<String> versions) throws IOException {
    String highest = null;
    for (String v : versions) {
      if (v.endsWith("+incompatible")) break;
      if (GoModuleRules.prerelease(v).isEmpty() || highest == null || !GoModuleRules.prerelease(highest).isEmpty()) {
        highest = v;
      }
    }
    if (highest == null) return v -> false;
    List<GoModuleRules.Retraction> retract;
    try {
      retract = retractions(statTag(highest).hash());
    } catch (GoPrivateModuleService.NotFound e) {
      retract = List.of();
    }
    List<GoModuleRules.Retraction> r = retract;
    return v -> GoModuleRules.isRetracted(r, v);
  }

  /** .info, .mod and .zip of one version; the zip is written into {@code outDir}. */
  Files3 download(String version, Path outDir) throws IOException {
    open();
    return withRepo(() -> {
      Rev rev;
      String resolved;
      if (GoModuleRules.isPseudoVersion(version)) {
        rev = statPseudo(version);
        resolved = canonicalize(rev.hash(), version, version);
        validatePseudo(rev.hash(), version);
      } else {
        rev = statTag(version);
        resolved = canonicalize(rev.hash(), stripIncompatible(version), version);
      }
      if (!resolved.equals(version)) {
        throw new GoPrivateModuleService.NotFound(module + "@" + version + " resolves to " + resolved);
      }
      Dir dir = findDir(rev.hash());
      byte[] mod = dir.gomod() != null ? dir.gomod()
          : ("module " + module + "\n").getBytes(StandardCharsets.UTF_8);
      byte[] info = info(version, rev).json().getBytes(StandardCharsets.UTF_8);
      Path archive = outDir.resolve("archive.zip");
      List<String> args = new ArrayList<>(List.of("--literal-pathspecs", "-c", "core.autocrlf=input",
          "-c", "core.eol=lf", "archive", "--format=zip", "--prefix=prefix/", rev.hash()));
      if (!dir.dir().isEmpty()) args.add(dir.dir());
      GoGit.Result r = git.runToFile(repo, archive, args.toArray(String[]::new));
      if (r.exit() != 0) {
        if (r.stderr().contains("did not match any files")) throw new GoPrivateModuleService.NotFound(r.stderr().trim());
        throw fail(r, "git archive");
      }
      Path zip = outDir.resolve("module.zip");
      try {
        String hash = rev.hash();
        GoModuleZipBuilder.build(archive, dir.dir(), () -> readFile(hash, "LICENSE", GoModuleRules.MAX_LICENSE),
            module, version, zip);
      } catch (GoModuleZipBuilder.InvalidModule e) {
        throw new GoPrivateModuleService.NotFound(module + "@" + version + ": " + e.getMessage());
      } finally {
        Files.deleteIfExists(archive);
      }
      return new Files3(info, mod, zip);
    });
  }

  // ---- version resolution (cmd/go codeRepo.convert) ----

  private static String stripIncompatible(String v) {
    return v.endsWith("+incompatible") ? v.substring(0, v.length() - "+incompatible".length()) : v;
  }

  private Rev statTag(String version) throws IOException {
    String tag = tagPrefix() + stripIncompatible(version);
    String hash = refs.get("refs/tags/" + tag);
    if (hash == null) throw new GoPrivateModuleService.NotFound("unknown revision " + tag);
    ensureCommit("refs/tags/" + tag, hash);
    return new Rev(hash, commitTime(hash));
  }

  private Rev statPseudo(String version) throws IOException {
    String rev = GoModuleRules.parsePseudo(version).rev();
    if (!HEX.matcher(rev).matches() || rev.length() < 7 || rev.length() > 40) {
      throw new GoPrivateModuleService.NotFound("unknown revision " + rev);
    }
    Instant claimed;
    try {
      claimed = GoModuleRules.pseudoTime(version);
    } catch (RuntimeException e) {
      throw new GoPrivateModuleService.NotFound(version + ": malformed time");
    }
    String full = revParse(rev);
    if (full == null) {
      String ref = null;
      String hash = null;
      for (Map.Entry<String, String> e : refs.entrySet()) {
        if (!e.getValue().startsWith(rev)) continue;
        if (hash != null && !hash.equals(e.getValue())) throw new GoPrivateModuleService.NotFound("ambiguous revision " + rev);
        if (ref == null || ref.compareTo(e.getKey()) > 0) ref = e.getKey();
        hash = e.getValue();
      }
      if (ref != null) {
        if (fetchRef(ref, hash)) {
          tipRef = ref;
          tipHash = hash;
        }
      } else if (refs.get("HEAD") != null && fetchSince("HEAD", refs.get("HEAD"), claimed)) {
        // Most pseudo-versions name a commit of the default branch: its history back to the
        // commit's time is enough, instead of the whole repository.
        tipRef = "HEAD";
        tipHash = refs.get("HEAD");
      }
      full = revParse(rev);
      if (full == null) {
        fetchAll();
        full = revParse(rev);
      }
      if (full == null) throw new GoPrivateModuleService.NotFound("unknown revision " + rev);
    }
    String shortHash = full.substring(0, 12);
    if (!rev.equals(shortHash)) {
      throw new GoPrivateModuleService.NotFound(version + ": does not match short name of revision (expected " + shortHash + ")");
    }
    Instant time = commitTime(full);
    if (!claimed.equals(time)) {
      throw new GoPrivateModuleService.NotFound(version + ": does not match version-control timestamp (expected "
          + time + ")");
    }
    return new Rev(full, time);
  }

  /** The base tag of a pseudo-version must be an ancestor of its commit. */
  private void validatePseudo(String hash, String version) throws IOException {
    String base;
    try {
      base = GoModuleRules.pseudoBase(stripIncompatible(version));
    } catch (IllegalArgumentException e) {
      throw new GoPrivateModuleService.NotFound(version + ": " + e.getMessage());
    }
    if (base.isEmpty()) {
      if (pseudoMajor.isEmpty() && GoModuleRules.major(version).equals("v1")) {
        throw new GoPrivateModuleService.NotFound(version + ": major version without preceding tag must be v0, not v1");
      }
      return;
    }
    String prefix = tagPrefix();
    for (Map.Entry<String, String> e : refs.entrySet()) {
      if (e.getKey().startsWith("refs/tags/") && e.getValue().equals(hash)) {
        String tag = e.getKey().substring("refs/tags/".length());
        String versionOnly = tag.startsWith(prefix) ? tag.substring(prefix.length()) : tag;
        if (versionOnly.equals(base)) {
          throw new GoPrivateModuleService.NotFound(version + ": tag " + tag + " is already canonical");
        }
      }
    }
    String lastTag = null;
    for (Map.Entry<String, String> e : refs.entrySet()) {
      if (!e.getKey().startsWith("refs/tags/" + prefix + base)) continue;
      String tag = e.getKey().substring("refs/tags/".length());
      if (GoModuleRules.compare(tag.substring(prefix.length()), base) != 0) continue;
      lastTag = tag;
      if (descendsFrom(hash, e.getKey(), e.getValue())) return;
    }
    if (lastTag == null) throw new GoPrivateModuleService.NotFound(version + ": preceding tag (" + base + ") not found");
    throw new GoPrivateModuleService.NotFound(version + ": revision is not a descendent of preceding tag (" + lastTag + ")");
  }

  /**
   * Whether the tag's commit is an ancestor of {@code hash}. A yes from a shallow repository is
   * final; a no is final only with full history, so the history is deepened first back to the
   * tag's commit time along the ref the commit came from, then fully fetched.
   */
  private boolean descendsFrom(String hash, String tagRef, String tagHash) throws IOException {
    ensureCommit(tagRef, tagHash);
    if (isAncestor(tagHash, hash)) return true;
    if (!shallow()) return false;
    Instant since = commitTime(tagHash);
    Instant commit = commitTime(hash);
    if (commit.isBefore(since)) since = commit;
    String ref = tipRef != null ? tipRef : "HEAD";
    String tip = tipRef != null ? tipHash : refs.get("HEAD");
    if (tip != null && fetchSince(ref, tip, since) && isAncestor(tagHash, hash)) return true;
    if (!shallow()) return false;
    fetchAll();
    return isAncestor(tagHash, hash);
  }

  private boolean isAncestor(String ancestor, String hash) throws IOException {
    GoGit.Result r = git.run(repo, "merge-base", "--is-ancestor", ancestor, hash);
    if (r.exit() == 0) return true;
    if (r.exit() == 1) return false;
    throw fail(r, "git merge-base");
  }

  /** codeRepo.convert's checkCanonical: version {@code v} as the module system names it. */
  private String canonicalize(String hash, String v, String statVers) throws IOException {
    findDir(hash);
    if (!statVers.isEmpty() && v.equals(stripIncompatible(statVers))) v = statVers;
    String base = stripIncompatible(v);
    if (!GoModuleRules.matchPathMajor(base, pathMajor)) {
      if (canUseIncompatible(hash, base, statVers)) {
        v = base + "+incompatible";
      } else {
        throw new GoPrivateModuleService.NotFound(module + "@" + v + ": "
            + (pathMajor.isEmpty() ? "module contains a go.mod file, so module path must match major version"
                : "module path includes a major version suffix, so major version must match"));
      }
    } else if (v.endsWith("+incompatible")) {
      throw new GoPrivateModuleService.NotFound(module + "@" + v + ": +incompatible suffix not allowed");
    }
    return v;
  }

  private boolean canUseIncompatible(String hash, String v, String statVers) throws IOException {
    if (!codeDir.isEmpty() || !pathMajor.isEmpty()) return false;
    if (readFile(hash, "go.mod", GoModuleRules.MAX_GO_MOD) != null) return false;
    if (!v.isEmpty() && !statVers.endsWith("+incompatible")) {
      return readFile(hash, GoModuleRules.major(v) + "/go.mod", GoModuleRules.MAX_GO_MOD) == null;
    }
    return true;
  }

  /** cmd/go findDir: the module directory at {@code hash} and its go.mod (null when synthesized). */
  private Dir findDir(String hash) throws IOException {
    String file1 = join(codeDir, "go.mod");
    byte[] gomod1 = readFile(hash, file1, GoModuleRules.MAX_GO_MOD);
    String mpath1 = GoModuleRules.modulePath(gomod1);
    boolean found1 = gomod1 != null && (GoModuleRules.isMajor(mpath1, pathMajor)
        || pathMajor.isEmpty() && mpath1.startsWith("gopkg.in/"));
    if (!pathMajor.isEmpty() && !root.equals(module) && !pathMajor.startsWith(".")) {
      String dir2 = join(codeDir, pathMajor.substring(1));
      byte[] gomod2 = readFile(hash, join(dir2, "go.mod"), GoModuleRules.MAX_GO_MOD);
      boolean found2 = gomod2 != null && GoModuleRules.isMajor(GoModuleRules.modulePath(gomod2), pathMajor);
      if (found1 && found2) {
        throw new GoPrivateModuleService.NotFound(file1 + " and " + dir2 + "/go.mod both have " + pathMajor + " module paths");
      }
      if (found2) return new Dir(dir2, gomod2);
      if (gomod2 != null) throw new GoPrivateModuleService.NotFound(dir2 + "/go.mod has a non-" + pathMajor + " module path");
    }
    if (found1) return new Dir(codeDir, gomod1);
    if (gomod1 != null) {
      throw new GoPrivateModuleService.NotFound(file1 + " has non-matching module path \"" + mpath1 + "\"");
    }
    if (codeDir.isEmpty() && (pathMajor.isEmpty() || pathMajor.startsWith("."))) return new Dir("", null);
    throw new GoPrivateModuleService.NotFound("missing " + file1 + (pathMajor.isEmpty() ? "" : " and " + pathMajor + "/go.mod"));
  }

  private static String join(String dir, String file) {
    return dir.isEmpty() ? file : dir + "/" + file;
  }

  private String tagToVersion(String tag) {
    String prefix = tagPrefix();
    if (!tag.startsWith(prefix)) return "";
    String trimmed = tag.substring(prefix.length());
    if (GoModuleRules.isPseudoVersion(tag)) return "";
    String v = GoModuleRules.canonical(trimmed);
    if (v.isEmpty() || !trimmed.startsWith(v)) return "";
    return v;
  }

  /** gitRepo.RecentTag: highest allowed tag merged into {@code hash}, or null. */
  private String recentTag(String hash, Predicate<String> retracted) throws IOException {
    String tag = describe(hash, retracted);
    if (tag != null) return tag;
    String prefix = "refs/tags/" + tagPrefix() + "v";
    if (refs.keySet().stream().noneMatch(r -> r.startsWith(prefix))) return null;
    fetchAll();
    return describe(hash, retracted);
  }

  private String describe(String hash, Predicate<String> retracted) throws IOException {
    GoGit.Result r = git.run(repo, "for-each-ref", "--format=%(refname)", "--merged", hash);
    if (r.exit() != 0) throw fail(r, "git for-each-ref");
    String prefix = tagPrefix();
    String highest = "";
    for (String line : r.stdout().split("\n")) {
      line = line.trim();
      if (!line.startsWith("refs/tags/")) continue;
      String tag = line.substring("refs/tags/".length());
      if (!tag.startsWith(prefix)) continue;
      String v = tagToVersion(tag);
      if (v.isEmpty()) continue;
      if (!GoModuleRules.matchPathMajor(v, pathMajor) && !canUseIncompatible(hash, v, "") || retracted.test(v)) continue;
      String semtag = tag.substring(prefix.length());
      if (GoModuleRules.compare(semtag, highest) > 0) highest = semtag;
    }
    return highest.isEmpty() || HEX.matcher(prefix + highest).matches() ? null : prefix + highest;
  }

  // ---- local bare repository ----

  interface RepoWork<T> {
    T run() throws IOException;
  }

  /**
   * Runs {@code work} with the module's bare repository locked. The repository is a node-local
   * cache keyed by repository id and URL; it can be deleted at any time and is rebuilt by fetches.
   */
  private <T> T withRepo(RepoWork<T> work) throws IOException {
    open();
    String name = cacheName(scope + "\n" + repoUrl);
    Lock lock = locks.get(name);
    try {
      if (!lock.tryLock(git.remainingNanos(), TimeUnit.NANOSECONDS)) throw new IOException("Timed out waiting for " + root);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted", e);
    }
    try {
      repo = cacheRoot.resolve(name);
      if (!Files.exists(repo.resolve("HEAD"))) initRepo();
      repairShallow();
      Path marker = repo.resolve(MARKER);
      if (!Files.exists(marker)) Files.createFile(marker);
      Files.setLastModifiedTime(marker, FileTime.from(Instant.now()));
      return work.run();
    } finally {
      lock.unlock();
    }
  }

  private void initRepo() throws IOException {
    Files.createDirectories(cacheRoot);
    GoGit.Result r = git.run(null, "init", "--bare", "-q", repo.toString());
    if (r.exit() != 0) throw fail(r, "git init");
    // As cmd/go: archives ignore export-ignore / export-subst so the zip hash is stable.
    Files.createDirectories(repo.resolve("info"));
    Files.writeString(repo.resolve("info/attributes"), "\n* -export-subst -export-ignore\n");
  }

  /**
   * Drops shallow boundaries whose commit is missing (left by an aborted or mixed-depth fetch);
   * with one of them, git fails every later fetch with "error in object: unshallow".
   */
  private void repairShallow() throws IOException {
    Path file = repo.resolve("shallow");
    if (!Files.exists(file)) return;
    List<String> keep = new ArrayList<>();
    int dropped = 0;
    for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
      String sha = line.trim();
      if (sha.isEmpty()) continue;
      if (git.run(repo, "cat-file", "-e", sha + "^{commit}").exit() == 0) keep.add(sha);
      else dropped++;
    }
    if (dropped == 0) return;
    log.warn("Dropped {} missing shallow commit(s) in the git cache of {}", dropped, repoUrl);
    if (keep.isEmpty()) Files.delete(file);
    else Files.writeString(file, String.join("\n", keep) + "\n", StandardCharsets.UTF_8);
  }

  /** Last resort for a broken cache: start the bare repository again. */
  private void resetRepo() throws IOException {
    log.warn("Resetting the git cache of {}", repoUrl);
    if (Files.exists(repo)) {
      try (var paths = Files.walk(repo)) {
        for (Path x : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(x);
      }
    }
    initRepo();
    Files.createFile(repo.resolve(MARKER));
  }

  static String cacheName(String key) {
    try {
      byte[] d = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(d, 0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private String revParse(String rev) throws IOException {
    GoGit.Result r = git.run(repo, "rev-parse", "--verify", "--quiet", rev + "^{commit}");
    return r.exit() == 0 ? r.stdout().trim() : null;
  }

  private void ensureCommit(String ref, String hash) throws IOException {
    if (revParse(hash) != null) return;
    if (!fetchRef(ref, hash)) fetchAll();
    if (revParse(hash) == null) throw new GoPrivateModuleService.NotFound("unknown revision " + hash);
  }

  /**
   * Shallow fetch of one ref, as cmd/go does before falling back to a full fetch. A repository
   * that already has full history fetches it without depth, so it stays complete.
   */
  private boolean fetchRef(String ref, String hash) throws IOException {
    String refspec = ref.equals("HEAD") ? hash + ":refs/dummy" : ref + ":" + ref;
    return fetch(complete() ? List.of() : List.of("--depth=1"), refspec);
  }

  /**
   * Deepens the history of {@code ref} (at {@code hash}) back to {@code since}. Only for a ref
   * whose tip is not older: git sends the whole history of a ref with no commit after the date.
   */
  private boolean fetchSince(String ref, String hash, Instant since) throws IOException {
    if (fetchedAll || complete()) return false;
    ensureCommit(ref, hash);
    if (commitTime(hash).isBefore(since)) return false;
    String refspec = ref.equals("HEAD") ? hash + ":refs/dummy" : ref + ":" + ref;
    return fetch(List.of("--shallow-since=@" + (since.getEpochSecond() - 1)), refspec);
  }

  private boolean fetch(List<String> options, String refspec) throws IOException {
    List<String> args = new ArrayList<>(List.of("-c", "protocol.version=2", "fetch", "-f"));
    args.addAll(options);
    args.add(repoUrl);
    args.add(refspec);
    GoGit.Result r = git.run(repo, args.toArray(String[]::new));
    if (r.exit() == 0) return true;
    IOException error;
    try {
      error = fail(r, "git fetch");
    } catch (GoPrivateModuleService.NotFound e) {
      return false;
    }
    if (error instanceof GoGit.HostUnreachable || error instanceof GoGit.CredentialsRejected) throw error;
    return false;
  }

  private boolean shallow() {
    return Files.exists(repo.resolve("shallow"));
  }

  /** Full history of what was fetched: not shallow and not empty. */
  private boolean complete() throws IOException {
    if (shallow()) return false;
    GoGit.Result r = git.run(repo, "for-each-ref", "--count=1", "--format=%(refname)");
    return r.exit() == 0 && !r.stdout().isBlank();
  }

  private void fetchAll() throws IOException {
    if (fetchedAll) return;
    GoGit.Result r = fetchAllRefs();
    if (r.exit() != 0 && !hostOrCredentials(r)) {
      resetRepo();
      r = fetchAllRefs();
    }
    if (r.exit() != 0) throw fail(r, "git fetch");
    if (shallow()) {
      repairShallow();
      r = git.run(repo, "fetch", "--unshallow", "-f", repoUrl);
      if (r.exit() != 0 && !hostOrCredentials(r)) {
        resetRepo();
        r = fetchAllRefs();
      }
      if (r.exit() != 0) throw fail(r, "git fetch --unshallow");
    }
    fetchedAll = true;
  }

  private GoGit.Result fetchAllRefs() throws IOException {
    return git.run(repo, "fetch", "-f", repoUrl, "refs/heads/*:refs/heads/*", "refs/tags/*:refs/tags/*");
  }

  /** A host or credential failure: a fresh repository would fail the same way. */
  private static boolean hostOrCredentials(GoGit.Result r) {
    try {
      IOException e = fail(r, "git fetch");
      return e instanceof GoGit.HostUnreachable || e instanceof GoGit.CredentialsRejected;
    } catch (GoPrivateModuleService.NotFound e) {
      return false;
    }
  }

  private Instant commitTime(String hash) throws IOException {
    GoGit.Result r = git.run(repo, "-c", "log.showsignature=false", "log", "--no-decorate", "-n1",
        "--format=format:%H %ct", hash);
    if (r.exit() != 0) throw new GoPrivateModuleService.NotFound("unknown revision " + hash);
    String[] f = r.stdout().trim().split(" ");
    if (f.length < 2) throw new IOException("unexpected response from git log: " + r.stdout());
    return Instant.ofEpochSecond(Long.parseLong(f[1]));
  }

  /** File content at {@code hash}, or null when it does not exist. */
  private byte[] readFile(String hash, String file, long max) throws IOException {
    GoGit.Result r = git.runBytes(repo, max, "cat-file", "blob", hash + ":" + file);
    return r.exit() == 0 ? r.bytes() : null;
  }
}
