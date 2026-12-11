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
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GoPrivateModuleFetchTest {
  private static final GoPrivateModuleDao.Config CONFIG = new GoPrivateModuleDao.Config(
      1L, true, "git.example/*", "KEY", "", "", "host ssh-ed25519 AAAA", false, null, null);

  /** In-memory DAO: one config, leases always granted. */
  private static final class StubDao implements GoPrivateModuleDao {
    public Optional<Config> find(long id) { return Optional.of(CONFIG); }
    public void save(Config c) { }
    public void delete(long id) { }
    public Optional<Lease> tryAcquireLease(String k, String o, Instant n, Instant e) {
      return Optional.of(new Lease(k, o, 1, e));
    }
    public boolean renewLease(String k, String o, long t, Instant n, Instant e) { return true; }
    public void releaseLease(String k, String o, long t) { }
  }

  private Path fakeGo(Path dir, String body) throws IOException {
    Path go = dir.resolve("go");
    Files.writeString(go, "#!/bin/sh\n" + body + "\n");
    Files.setPosixFilePermissions(go, PosixFilePermissions.fromString("rwxr-xr-x"));
    return go;
  }

  private GoPrivateModuleService service(Path go, long timeout) {
    return new GoPrivateModuleService(new StubDao(), 2, timeout, go.toString());
  }

  private static String read(InputStream in) throws IOException {
    try (in) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void downloadsModFileThroughGo(@TempDir Path dir) throws Exception {
    Path go = fakeGo(dir, """
        echo 'module git.example/x' > "$HOME/m.mod"
        printf '{"GoMod":"%s/m.mod","Info":"%s/m.info"}' "$HOME" "$HOME"
        """);
    GoPath path = GoPath.parse("git.example/x/@v/v1.0.0.mod");
    assertEquals("module git.example/x\n",
        read(service(go, 20).fetch(1L, path, () -> false)));
  }

  @Test
  void oneDownloadGivesAllThreeFiles(@TempDir Path dir) throws Exception {
    Path calls = dir.resolve("calls");
    Path go = fakeGo(dir, """
        echo x >> '%s'
        echo 'module git.example/x' > "$HOME/m.mod"
        echo '{"Version":"v1.0.0"}' > "$HOME/m.info"
        echo zip > "$HOME/m.zip"
        printf '{"GoMod":"%%s/m.mod","Info":"%%s/m.info","Zip":"%%s/m.zip"}' "$HOME" "$HOME" "$HOME"
        """.formatted(calls));
    GoPath path = GoPath.parse("git.example/x/@v/v1.0.0.zip");
    java.util.Map<GoAssetKind, String> got = service(go, 20).fetchVersion(1L, path, () -> false, files -> {
      java.util.Map<GoAssetKind, String> m = new java.util.EnumMap<>(GoAssetKind.class);
      for (var e : files.entrySet()) m.put(e.getKey(), Files.readString(e.getValue()).trim());
      return m;
    });
    assertEquals(java.util.Set.of(GoAssetKind.INFO, GoAssetKind.MODULE, GoAssetKind.PACKAGE), got.keySet());
    assertEquals("zip", got.get(GoAssetKind.PACKAGE));
    assertEquals(1, Files.readAllLines(calls).size());
  }

  @Test
  void listsVersions(@TempDir Path dir) throws Exception {
    Path go = fakeGo(dir, "echo '{\"Versions\":[\"v1.1.0\",\"v1.0.0\"]}'");
    GoPath path = GoPath.parse("git.example/x/@v/list");
    assertEquals("v1.0.0\nv1.1.0", read(service(go, 20).fetch(1L, path, () -> false)).trim());
  }

  @Test
  void mapsNotFoundAndSkipsWhenAlreadyCached(@TempDir Path dir) throws Exception {
    Path go = fakeGo(dir, "echo '{\"Error\":\"unknown revision v0.9.9\"}'; exit 1");
    GoPath path = GoPath.parse("git.example/x/@v/v0.9.9.info");
    assertThrows(GoPrivateModuleService.NotFound.class,
        () -> service(go, 20).fetch(1L, path, () -> false));
    assertThrows(GoPrivateModuleService.AlreadyCached.class,
        () -> service(go, 20).fetch(1L, path, () -> true));
  }

  @Test
  void timesOut(@TempDir Path dir) throws Exception {
    Path go = fakeGo(dir, "sleep 30");
    GoPath path = GoPath.parse("git.example/x/@v/v1.0.0.zip");
    assertThrows(IOException.class, () -> service(go, 1).fetch(1L, path, () -> false));
  }

  @Test
  void testConnectionSendsTokenThroughNetrc(@TempDir Path dir) throws Exception {
    Path go = fakeGo(dir, """
        if grep -qx 'machine git.example login ci password TOK' "$NETRC" && [ ! -e "$HOME/id" ]; then
          echo '{"Versions":["v1.0.0"]}'
        else
          echo 'fatal: could not read Username: terminal prompts disabled' >&2; exit 1
        fi
        """);
    GoPrivateModuleDao.Config https = new GoPrivateModuleDao.Config(
        1L, true, "git.example/*", null, "", "", "", false, "ci", "TOK");
    GoPrivateModuleService.TestResult ok = service(go, 20).test(https, "git.example/x");
    assertTrue(ok.ok(), ok.message());
    assertEquals("Connected", ok.message());
    assertEquals(java.util.List.of("v1.0.0"), ok.versions());

    GoPrivateModuleService.TestResult denied = service(go, 20).test(CONFIG, "git.example/x");
    assertFalse(denied.ok());
    assertTrue(denied.message().startsWith("HTTPS credentials missing or rejected"), denied.message());
  }
}
