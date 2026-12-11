package com.github.klboke.kkrepo.server.goartifact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.GoPrivateModuleDao;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Private modules served from real git repositories (bare repos reached through file:// URLs). */
class GoPrivateModuleFetchTest {
  @TempDir
  Path tmp;

  private Path remote;
  private GoPrivateModuleDao.Config config;
  private GoGetTestServer goGet;

  /** In-memory DAO: one config, leases always granted. */
  private final class StubDao implements GoPrivateModuleDao {
    public Optional<Config> find(long id) { return Optional.of(config); }
    public void save(Config c) { }
    public void delete(long id) { }
    public Optional<Lease> tryAcquireLease(String k, String o, Instant n, Instant e) {
      return Optional.of(new Lease(k, o, 1, e));
    }
    public boolean renewLease(String k, String o, long t, Instant n, Instant e) { return true; }
    public void releaseLease(String k, String o, long t) { }
  }

  @BeforeEach
  void setUp() throws IOException {
    remote = Files.createDirectories(tmp.resolve("remote"));
    config = sshConfig("[url \"file://" + remote + "/\"]\n\tinsteadOf = https://git.example/\n");
    goGet = new GoGetTestServer();
  }

  @AfterEach
  void tearDown() {
    goGet.close();
  }

  /** .info / @latest JSON with the Origin cmd/go writes; {@code ref} empty for pseudo-versions. */
  static String info(String version, String time, String url, String subdir, String hash, String ref) {
    return "{\"Version\":\"" + version + "\",\"Time\":\"" + time + "\",\"Origin\":{\"VCS\":\"git\",\"URL\":\"" + url + "\""
        + (subdir.isEmpty() ? "" : ",\"Subdir\":\"" + subdir + "\"") + ",\"Hash\":\"" + hash + "\""
        + (ref.isEmpty() ? "" : ",\"Ref\":\"" + ref + "\"") + "}}";
  }

  private String url(String name) {
    return "https://git.example/owner/" + name + ".git";
  }

  private static GoPrivateModuleDao.Config sshConfig(String gitConfig) {
    return new GoPrivateModuleDao.Config(1L, true, "git.example/*", "KEY", "", gitConfig, "", true, null, null);
  }

  private GoPrivateModuleService service(long timeout) throws IOException {
    GoPrivateModuleService s = new GoPrivateModuleService(new StubDao(), 2, timeout,
        Files.createDirectories(tmp.resolve("work")).toString(), 500L << 20, 0, (io.micrometer.core.instrument.MeterRegistry) null);
    s.goGetForTests("http", goGet.proxy());
    return s;
  }

  // ---- git fixtures ----

  private static String git(Path dir, String date, String... args) throws IOException, InterruptedException {
    List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.com",
        "-c", "init.defaultBranch=main", "-c", "tag.gpgSign=false", "-c", "commit.gpgSign=false"));
    cmd.addAll(List.of(args));
    ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
    pb.environment().keySet().removeIf(k -> k.startsWith("GIT_"));
    pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
    pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
    if (date != null) {
      pb.environment().put("GIT_COMMITTER_DATE", date);
      pb.environment().put("GIT_AUTHOR_DATE", "2001-01-01T00:00:00Z");
    }
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (p.waitFor() != 0) throw new IOException("git " + String.join(" ", args) + ": " + out);
    return out.trim();
  }

  /** A work tree whose commits are later published as a bare repo. */
  private final class Repo {
    final Path dir;
    final String name;

    Repo(String name) throws Exception {
      this.name = name;
      this.dir = Files.createDirectories(tmp.resolve("src").resolve(name));
      git(dir, null, "init", "-q");
    }

    Repo file(String path, String content) throws IOException {
      Path f = dir.resolve(path);
      Files.createDirectories(f.getParent());
      Files.writeString(f, content);
      return this;
    }

    Repo symlink(String path, String target) throws IOException {
      Path f = dir.resolve(path);
      Files.createDirectories(f.getParent());
      Files.createSymbolicLink(f, Path.of(target));
      return this;
    }

    String commit(String date) throws Exception {
      git(dir, date, "add", "-A");
      git(dir, date, "commit", "-q", "-m", "c " + date);
      return git(dir, null, "rev-parse", "HEAD");
    }

    Repo tag(String tag) throws Exception {
      git(dir, null, "tag", tag);
      return this;
    }

    Repo annotatedTag(String tag) throws Exception {
      git(dir, "2030-01-01T00:00:00Z", "tag", "-a", "-m", tag, tag);
      return this;
    }

    void publish() throws Exception {
      publishAt("owner/" + name + ".git");
    }

    void publishAt(String relPath) throws Exception {
      Path bare = remote.resolve(relPath);
      if (!Files.exists(bare)) {
        Files.createDirectories(bare.getParent());
        git(tmp, null, "clone", "-q", "--bare", dir.toString(), bare.toString());
      } else {
        git(dir, null, "push", "-q", "-f", "--tags", bare.toString(), "main");
      }
    }
  }

  private static String read(InputStream in) throws IOException {
    try (in) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private String get(String path) throws IOException {
    return read(service(30).fetch(1L, GoPath.parse(path), () -> false));
  }

  private Map<GoAssetKind, byte[]> version(String module, String version) throws IOException {
    GoPath path = GoPath.versioned(module, version, GoAssetKind.PACKAGE);
    return service(30).fetchVersion(1L, path, () -> false, files -> {
      Map<GoAssetKind, byte[]> m = new EnumMap<>(GoAssetKind.class);
      for (var e : files.entrySet()) m.put(e.getKey(), Files.readAllBytes(e.getValue()));
      return m;
    });
  }

  /** Name -> content of the zip entries, which must all sit under {@code module@version/}. */
  private static Map<String, String> zipFiles(byte[] zip, String prefix) throws IOException {
    Path f = Files.createTempFile("go-zip", ".zip");
    try {
      Files.write(f, zip);
      Map<String, String> out = new TreeMap<>();
      try (ZipFile z = new ZipFile(f.toFile())) {
        for (ZipEntry e : Collections.list(z.entries())) {
          assertTrue(e.getName().startsWith(prefix), e.getName());
          out.put(e.getName().substring(prefix.length()),
              new String(z.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8));
        }
      }
      return out;
    } finally {
      Files.deleteIfExists(f);
    }
  }

  /** golang.org/x/mod/sumdb/dirhash.Hash1 over the files of a module zip. */
  static String hash1(Map<String, byte[]> files) throws Exception {
    MessageDigest h = MessageDigest.getInstance("SHA-256");
    for (String name : new TreeMap<>(files).keySet()) {
      String fileHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(files.get(name)));
      h.update((fileHash + "  " + name + "\n").getBytes(StandardCharsets.UTF_8));
    }
    return "h1:" + Base64.getEncoder().encodeToString(h.digest());
  }

  static String zipHash1(byte[] zip) throws Exception {
    Path f = Files.createTempFile("go-zip", ".zip");
    try {
      Files.write(f, zip);
      Map<String, byte[]> files = new TreeMap<>();
      try (ZipFile z = new ZipFile(f.toFile())) {
        for (ZipEntry e : Collections.list(z.entries())) files.put(e.getName(), z.getInputStream(e).readAllBytes());
      }
      return hash1(files);
    } finally {
      Files.deleteIfExists(f);
    }
  }

  // ---- tests ----

  @Test
  void servesTaggedVersionWithGoZipRules() throws Exception {
    Repo r = new Repo("lib");
    r.file("go.mod", "module git.example/owner/lib\n\ngo 1.25\n")
        .file("a.go", "package lib\n")
        .file("LICENSE", "MIT\n")
        .file("pkg/vendor/vendor.go", "package vendor\n")
        .file("vendor/modules.txt", "# none\n")
        .file("vendor/x.io/y/y.go", "package y\n")
        .file("nested/go.mod", "module git.example/owner/lib/nested\n")
        .file("nested/n.go", "package nested\n")
        .file(".hg_archival.txt", "x\n")
        .file(".gitattributes", "a.go export-ignore\n")
        .symlink("link.go", "a.go");
    String first = r.commit("2024-01-02T03:04:05Z");
    r.tag("v1.0.0").tag("v1.2").tag("v2.0.0").tag("nested/v0.1.0");
    r.file("b.go", "package lib\n");
    String second = r.commit("2024-02-03T04:05:06Z");
    r.annotatedTag("v1.1.0");
    r.publish();

    assertEquals("v1.0.0\nv1.1.0", get("git.example/owner/lib/@v/list"));
    String v110 = info("v1.1.0", "2024-02-03T04:05:06Z", url("lib"), "", second, "refs/tags/v1.1.0");
    assertEquals(v110, get("git.example/owner/lib/@latest"));

    Map<GoAssetKind, byte[]> files = version("git.example/owner/lib", "v1.1.0");
    assertEquals(Set.of(GoAssetKind.INFO, GoAssetKind.MODULE, GoAssetKind.PACKAGE), files.keySet());
    assertEquals(v110, new String(files.get(GoAssetKind.INFO), StandardCharsets.UTF_8));
    assertEquals("module git.example/owner/lib\n\ngo 1.25\n", new String(files.get(GoAssetKind.MODULE), StandardCharsets.UTF_8));
    // go >= 1.24: vendor/modules.txt dropped, pkg/vendor/vendor.go kept; export-ignore is not honored (as cmd/go).
    Map<String, String> zip = zipFiles(files.get(GoAssetKind.PACKAGE), "git.example/owner/lib@v1.1.0/");
    assertEquals(Set.of(".gitattributes", "LICENSE", "a.go", "b.go", "go.mod", "pkg/vendor/vendor.go"), zip.keySet());
    Map<String, byte[]> expected = new TreeMap<>();
    for (var e : zip.entrySet()) {
      expected.put("git.example/owner/lib@v1.1.0/" + e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8));
    }
    assertEquals(hash1(expected), zipHash1(files.get(GoAssetKind.PACKAGE)));

    // The nested module is its own module with tags prefixed by its directory.
    assertEquals("v0.1.0", get("git.example/owner/lib/nested/@v/list"));
    Map<GoAssetKind, byte[]> nestedFiles = version("git.example/owner/lib/nested", "v0.1.0");
    assertEquals(info("v0.1.0", "2024-01-02T03:04:05Z", url("lib"), "nested", first, "refs/tags/nested/v0.1.0"),
        new String(nestedFiles.get(GoAssetKind.INFO), StandardCharsets.UTF_8));
    Map<String, String> nested = zipFiles(nestedFiles.get(GoAssetKind.PACKAGE), "git.example/owner/lib/nested@v0.1.0/");
    assertEquals(Map.of("go.mod", "module git.example/owner/lib/nested\n", "n.go", "package nested\n",
        "LICENSE", "MIT\n"), nested);
  }

  @Test
  void oldGoVersionKeepsVendorModulesTxt() throws Exception {
    Repo r = new Repo("old");
    r.file("go.mod", "module git.example/owner/old\n\ngo 1.20\n")
        .file("vendor/modules.txt", "# none\n")
        .file("pkg/vendor/vendor.go", "package vendor\n")
        .file("pkg/vendor/x/x.go", "package x\n");
    r.commit("2024-01-02T03:04:05Z");
    r.tag("v1.0.0").publish();
    Map<String, String> zip = zipFiles(version("git.example/owner/old", "v1.0.0").get(GoAssetKind.PACKAGE),
        "git.example/owner/old@v1.0.0/");
    assertEquals(Set.of("go.mod", "vendor/modules.txt"), zip.keySet());
  }

  @Test
  void majorSubdirectoryAndRootLicense() throws Exception {
    Repo r = new Repo("multi");
    r.file("go.mod", "module git.example/owner/multi\n")
        .file("LICENSE", "BSD\n")
        .file("m.go", "package multi\n")
        .file("v2/go.mod", "module git.example/owner/multi/v2\n")
        .file("v2/x.go", "package multi\n");
    r.commit("2024-01-02T03:04:05Z");
    r.tag("v1.0.0").tag("v2.0.0").publish();

    assertEquals("v1.0.0", get("git.example/owner/multi/@v/list"));
    assertEquals("v2.0.0", get("git.example/owner/multi/v2/@v/list"));
    Map<GoAssetKind, byte[]> v2 = version("git.example/owner/multi/v2", "v2.0.0");
    assertEquals("module git.example/owner/multi/v2\n", new String(v2.get(GoAssetKind.MODULE), StandardCharsets.UTF_8));
    assertEquals(Map.of("go.mod", "module git.example/owner/multi/v2\n", "x.go", "package multi\n", "LICENSE", "BSD\n"),
        zipFiles(v2.get(GoAssetKind.PACKAGE), "git.example/owner/multi/v2@v2.0.0/"));
    // The v1 zip leaves out v2/, a nested module.
    assertEquals(Set.of("go.mod", "LICENSE", "m.go"),
        zipFiles(version("git.example/owner/multi", "v1.0.0").get(GoAssetKind.PACKAGE),
            "git.example/owner/multi@v1.0.0/").keySet());
  }

  @Test
  void incompatibleVersionsWithoutGoMod() throws Exception {
    Repo r = new Repo("legacy");
    r.file("l.go", "package legacy\n").file("sub/s.go", "package sub\n");
    r.commit("2024-01-02T03:04:05Z");
    r.tag("v1.0.0").tag("v2.0.0");
    r.file("l2.go", "package legacy\n");
    String head = r.commit("2024-01-03T03:04:05Z");
    r.tag("v2.1.0").publish();

    assertEquals("v1.0.0\nv2.0.0+incompatible\nv2.1.0+incompatible", get("git.example/owner/legacy/@v/list"));
    assertEquals(info("v2.1.0+incompatible", "2024-01-03T03:04:05Z", url("legacy"), "", head, "refs/tags/v2.1.0"),
        get("git.example/owner/legacy/@latest"));
    Map<GoAssetKind, byte[]> files = version("git.example/owner/legacy", "v2.1.0+incompatible");
    assertEquals("module git.example/owner/legacy\n", new String(files.get(GoAssetKind.MODULE), StandardCharsets.UTF_8));
    assertEquals(Set.of("l.go", "l2.go", "sub/s.go"),
        zipFiles(files.get(GoAssetKind.PACKAGE), "git.example/owner/legacy@v2.1.0+incompatible/").keySet());
    assertThrows(GoPrivateModuleService.NotFound.class, () -> version("git.example/owner/legacy", "v1.0.0+incompatible"));
  }

  @Test
  void pseudoVersions() throws Exception {
    Repo r = new Repo("pseudo");
    r.file("go.mod", "module git.example/owner/pseudo\n").file("p.go", "package pseudo\n");
    String first = r.commit("2024-01-02T03:04:05Z");
    r.publish();

    String latest = "v0.0.0-20240102030405-" + first.substring(0, 12);
    assertEquals(info(latest, "2024-01-02T03:04:05Z", url("pseudo"), "", first, ""),
        get("git.example/owner/pseudo/@latest"));
    assertEquals("", get("git.example/owner/pseudo/@v/list"));
    assertEquals(Set.of("go.mod", "p.go"),
        zipFiles(version("git.example/owner/pseudo", latest).get(GoAssetKind.PACKAGE),
            "git.example/owner/pseudo@" + latest + "/").keySet());

    r.tag("v1.2.3");
    r.file("q.go", "package pseudo\n");
    String second = r.commit("2024-03-04T05:06:07Z");
    r.publish();
    String afterTag = "v1.2.4-0.20240304050607-" + second.substring(0, 12);
    assertEquals(info(afterTag, "2024-03-04T05:06:07Z", url("pseudo"), "", second, ""),
        get("git.example/owner/pseudo/@v/" + afterTag + ".info"));

    // Wrong time, unknown commit, wrong base: not found.
    assertThrows(GoPrivateModuleService.NotFound.class,
        () -> version("git.example/owner/pseudo", "v1.2.4-0.20240304050608-" + second.substring(0, 12)));
    assertThrows(GoPrivateModuleService.NotFound.class,
        () -> version("git.example/owner/pseudo", "v0.0.0-20240304050607-0123456789ab"));
    assertThrows(GoPrivateModuleService.NotFound.class,
        () -> version("git.example/owner/pseudo", "v1.5.1-0.20240304050607-" + second.substring(0, 12)));
  }

  @Test
  void notFoundAndAlreadyCached() throws Exception {
    Repo r = new Repo("nf");
    r.file("go.mod", "module git.example/owner/nf\n");
    r.commit("2024-01-02T03:04:05Z");
    r.tag("v1.0.0").publish();
    GoPath unknownTag = GoPath.parse("git.example/owner/nf/@v/v0.9.9.info");
    assertThrows(GoPrivateModuleService.NotFound.class, () -> service(30).fetch(1L, unknownTag, () -> false));
    assertThrows(GoPrivateModuleService.AlreadyCached.class, () -> service(30).fetch(1L, unknownTag, () -> true));
    assertThrows(GoPrivateModuleService.NotFound.class, () -> get("git.example/owner/missing/@v/list"));
    // A path inside the repo that is not a module (no go.mod there).
    assertThrows(GoPrivateModuleService.NotFound.class, () -> version("git.example/owner/nf/sub", "v1.0.0"));
  }

  @Test
  void vanityImportPathFromGoImportMeta() throws Exception {
    Repo r = new Repo("vlib");
    r.file("go.mod", "module vanity.example/x\n").file("x.go", "package x\n")
        .file("sub/go.mod", "module vanity.example/x/sub\n").file("sub/s.go", "package sub\n");
    String c = r.commit("2024-05-06T07:08:09Z");
    r.tag("v1.0.0").tag("sub/v0.2.0").publish();
    goGet.meta("vanity.example/x", "vanity.example/x git https://git.example/owner/vlib");
    goGet.meta("vanity.example/x/sub", "vanity.example/x git https://git.example/owner/vlib");

    assertEquals("v1.0.0", get("vanity.example/x/@v/list"));
    Map<GoAssetKind, byte[]> files = version("vanity.example/x", "v1.0.0");
    assertEquals(info("v1.0.0", "2024-05-06T07:08:09Z", "https://git.example/owner/vlib", "", c, "refs/tags/v1.0.0"),
        new String(files.get(GoAssetKind.INFO), StandardCharsets.UTF_8));
    assertEquals(Set.of("go.mod", "x.go"), zipFiles(files.get(GoAssetKind.PACKAGE), "vanity.example/x@v1.0.0/").keySet());
    assertEquals(info("v0.2.0", "2024-05-06T07:08:09Z", "https://git.example/owner/vlib", "sub", c, "refs/tags/sub/v0.2.0"),
        get("vanity.example/x/sub/@latest"));

    // Go 1.25 subdirectory field: the module tree and its tags live under go/.
    Repo m = new Repo("mono");
    m.file("README", "x\n").file("go/go.mod", "module sd.example/m\n").file("go/m.go", "package m\n");
    String mc = m.commit("2024-06-07T08:09:10Z");
    m.tag("go/v1.3.0").publish();
    goGet.meta("sd.example/m", "sd.example/m git https://git.example/owner/mono go");
    assertEquals(info("v1.3.0", "2024-06-07T08:09:10Z", "https://git.example/owner/mono", "go", mc, "refs/tags/go/v1.3.0"),
        get("sd.example/m/@latest"));
    assertEquals(Set.of("go.mod", "m.go"),
        zipFiles(version("sd.example/m", "v1.3.0").get(GoAssetKind.PACKAGE), "sd.example/m@v1.3.0/").keySet());
  }

  @Test
  void gitPathElementNeedsNoDiscovery() throws Exception {
    Repo r = new Repo("dg");
    r.file("go.mod", "module git.example/owner/dg.git\n").file("sub/go.mod", "module git.example/owner/dg.git/sub\n");
    String c = r.commit("2024-01-02T03:04:05Z");
    r.tag("v1.0.0").tag("sub/v1.1.0").publish();
    assertEquals(info("v1.0.0", "2024-01-02T03:04:05Z", "https://git.example/owner/dg", "", c, "refs/tags/v1.0.0"),
        get("git.example/owner/dg.git/@latest"));
    assertEquals(info("v1.1.0", "2024-01-02T03:04:05Z", "https://git.example/owner/dg", "sub", c, "refs/tags/sub/v1.1.0"),
        get("git.example/owner/dg.git/sub/@latest"));
    assertEquals(List.of(), goGet.requests);
  }

  @Test
  void goGetRootRejectedByGitFallsBackToPrefixProbing() throws Exception {
    // Without credentials GitLab answers a nested-group path with host/<first>/<second>.
    Repo r = new Repo("proj");
    r.file("go.mod", "module git.example/grp/sub/proj\n");
    String c = r.commit("2024-01-02T03:04:05Z");
    r.tag("v0.3.0").publishAt("grp/sub/proj.git");
    goGet.meta("git.example/grp/sub/proj", "git.example/grp/sub git https://git.example/grp/sub.git");
    goGet.meta("git.example/grp/sub", "git.example/grp/sub git https://git.example/grp/sub.git");
    assertEquals(info("v0.3.0", "2024-01-02T03:04:05Z", "https://git.example/grp/sub/proj.git", "", c, "refs/tags/v0.3.0"),
        get("git.example/grp/sub/proj/@latest"));
  }

  @Test
  void latestSkipsRetractedVersions() throws Exception {
    Repo r = new Repo("ret");
    r.file("go.mod", "module git.example/owner/ret\n");
    String c1 = r.commit("2024-01-01T00:00:00Z");
    r.tag("v1.0.0");
    r.file("a.go", "package ret\n");
    r.commit("2024-02-01T00:00:00Z");
    r.tag("v1.1.0");
    r.file("go.mod", "module git.example/owner/ret\n\nretract (\n\tv1.2.0 // self\n\t[v1.1.0, v1.1.5]\n)\n");
    r.commit("2024-03-01T00:00:00Z");
    r.tag("v1.2.0").publish();
    // @v/list keeps every tag; clients filter.
    assertEquals("v1.0.0\nv1.1.0\nv1.2.0", get("git.example/owner/ret/@v/list"));
    assertEquals(info("v1.0.0", "2024-01-01T00:00:00Z", url("ret"), "", c1, "refs/tags/v1.0.0"),
        get("git.example/owner/ret/@latest"));

    // Every tag retracted: the pseudo-version of HEAD, based on no retracted tag.
    Repo all = new Repo("allret");
    all.file("go.mod", "module git.example/owner/allret\n");
    all.commit("2024-01-01T00:00:00Z");
    all.tag("v1.0.0");
    all.file("go.mod", "module git.example/owner/allret\n\nretract [v1.0.0, v1.1.0]\n");
    String head = all.commit("2024-02-01T00:00:00Z");
    all.tag("v1.1.0").publish();
    String pseudo = "v0.0.0-20240201000000-" + head.substring(0, 12);
    assertEquals(info(pseudo, "2024-02-01T00:00:00Z", url("allret"), "", head, ""),
        get("git.example/owner/allret/@latest"));

    // And when that pseudo-version is retracted too, there is no latest version.
    Repo none = new Repo("noneleft");
    none.file("go.mod", "module git.example/owner/noneleft\n\nretract [v0.0.0-0, v1.0.0]\n");
    none.commit("2024-01-01T00:00:00Z");
    none.tag("v1.0.0").publish();
    GoPrivateModuleService.NotFound e = assertThrows(GoPrivateModuleService.NotFound.class,
        () -> get("git.example/owner/noneleft/@latest"));
    assertTrue(e.getMessage().contains("no matching versions"), e.getMessage());
  }

  @Test
  void pseudoVersionFetchesOnlyTheHistoryItNeeds() throws Exception {
    Repo r = new Repo("deep");
    r.file("go.mod", "module git.example/owner/deep\n");
    String old = r.commit("2020-01-01T00:00:00Z");
    r.tag("v0.1.0");
    r.file("a", "1\n");
    String tagged = r.commit("2021-01-01T00:00:00Z");
    r.tag("v1.0.0");
    r.file("b", "2\n");
    String mid = r.commit("2022-01-01T00:00:00Z");
    r.file("c", "3\n");
    r.commit("2023-01-01T00:00:00Z");
    r.file("d", "4\n");
    r.commit("2024-01-01T00:00:00Z");
    r.publish();

    String v = "v1.0.1-0.20220101000000-" + mid.substring(0, 12);
    Map<GoAssetKind, byte[]> files = version("git.example/owner/deep", v);
    assertEquals(info(v, "2022-01-01T00:00:00Z", url("deep"), "", mid, ""),
        new String(files.get(GoAssetKind.INFO), StandardCharsets.UTF_8));
    assertEquals(Set.of("go.mod", "a", "b"), zipFiles(files.get(GoAssetKind.PACKAGE), "git.example/owner/deep@" + v + "/").keySet());
    Path cache;
    try (var dirs = Files.list(tmp.resolve("work").resolve("kkrepo-go-git"))) {
      cache = dirs.filter(Files::isDirectory).findFirst().orElseThrow();
    }
    assertTrue(Files.exists(cache.resolve("shallow")), "repository stays shallow");
    assertTrue(hasObject(cache, tagged));
    assertFalse(hasObject(cache, old), "history before the base tag is not fetched");

    // An older base tag deepens the history further; a wrong time is still rejected.
    String olderBase = "v0.1.1-0.20220101000000-" + mid.substring(0, 12);
    assertEquals(info(olderBase, "2022-01-01T00:00:00Z", url("deep"), "", mid, ""),
        new String(version("git.example/owner/deep", olderBase).get(GoAssetKind.INFO), StandardCharsets.UTF_8));
    assertTrue(hasObject(cache, old));
    assertThrows(GoPrivateModuleService.NotFound.class,
        () -> version("git.example/owner/deep", "v1.0.1-0.20220101000001-" + mid.substring(0, 12)));
  }

  @Test
  void shallowEntryWithoutCommitIsRepaired() throws Exception {
    Repo r = new Repo("broken");
    r.file("go.mod", "module git.example/owner/broken\n");
    String old = r.commit("2020-01-01T00:00:00Z");
    r.tag("v0.1.0");
    r.file("a", "1\n");
    r.commit("2021-01-01T00:00:00Z");
    r.tag("v1.0.0");
    r.file("b", "2\n");
    String mid = r.commit("2022-01-01T00:00:00Z");
    r.file("c", "3\n");
    r.commit("2024-01-01T00:00:00Z");
    r.publish();

    version("git.example/owner/broken", "v1.0.1-0.20220101000000-" + mid.substring(0, 12));
    Path cache;
    try (var dirs = Files.list(tmp.resolve("work").resolve("kkrepo-go-git"))) {
      cache = dirs.filter(Files::isDirectory).findFirst().orElseThrow();
    }
    // A boundary commit missing from the object store, as left by an aborted fetch.
    String missing = "15b492f5d17818a10bcd72108446a00c74133e69";
    Files.writeString(cache.resolve("shallow"), missing + "\n", java.nio.file.StandardOpenOption.APPEND);

    String olderBase = "v0.1.1-0.20220101000000-" + mid.substring(0, 12);
    assertEquals(info(olderBase, "2022-01-01T00:00:00Z", url("broken"), "", mid, ""),
        new String(version("git.example/owner/broken", olderBase).get(GoAssetKind.INFO), StandardCharsets.UTF_8));
    assertTrue(hasObject(cache, old));
    assertFalse(Files.exists(cache.resolve("shallow")) && Files.readString(cache.resolve("shallow")).contains(missing));
  }

  private static boolean hasObject(Path bare, String hash) throws InterruptedException {
    try {
      git(bare, null, "cat-file", "-e", hash + "^{commit}");
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  @Test
  void timesOut() throws Exception {
    config = sshConfig("[protocol \"ext\"]\n\tallow = always\n[url \"ext::sh -c sleep% 30 \"]\n"
        + "\tinsteadOf = https://slow.example/\n");
    long start = System.nanoTime();
    GoPath path = GoPath.parse("slow.example/a/b/@v/list");
    IOException e = assertThrows(IOException.class, () -> service(1).fetch(1L, path, () -> false));
    assertTrue(e.getMessage().contains("timed out"), e.getMessage());
    assertTrue(System.nanoTime() - start < 20_000_000_000L);
  }

  @Test
  void testConnectionSendsTokenThroughNetrc() throws Exception {
    Repo r = new Repo("tok");
    r.file("go.mod", "module git.example/owner/tok\n");
    r.commit("2024-01-02T03:04:05Z");
    r.tag("v1.0.0").publish();
    Path script = tmp.resolve("serve.sh");
    Files.writeString(script, """
        #!/bin/sh
        if grep -qx 'machine git.example login ci password TOK' "$HOME/.netrc" && [ ! -e "$HOME/id" ]; then
          exec git upload-pack "$1"
        fi
        echo 'fatal: could not read Username for https://git.example: terminal prompts disabled' >&2
        exit 128
        """);
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    String gitConfig = "[protocol \"ext\"]\n\tallow = always\n[url \"ext::" + script + " " + remote + "/\"]\n"
        + "\tinsteadOf = https://git.example/\n";
    GoPrivateModuleDao.Config https = new GoPrivateModuleDao.Config(
        1L, true, "git.example/*", null, "", gitConfig, "", false, "ci", "TOK");
    GoPrivateModuleService.TestResult ok = service(30).test(https, "git.example/owner/tok");
    assertTrue(ok.ok(), ok.message());
    assertEquals("Connected", ok.message());
    assertEquals(List.of("v1.0.0"), ok.versions());

    GoPrivateModuleDao.Config wrong = new GoPrivateModuleDao.Config(
        1L, true, "git.example/*", null, "", gitConfig, "", false, "ci", "BAD");
    GoPrivateModuleService.TestResult denied = service(30).test(wrong, "git.example/owner/tok");
    assertFalse(denied.ok());
    assertTrue(denied.message().startsWith("HTTPS credentials missing or rejected"), denied.message());
  }
}
