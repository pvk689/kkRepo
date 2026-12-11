package com.github.klboke.kkrepo.server.goartifact;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.klboke.kkrepo.persistence.jdbc.api.GoPrivateModuleDao;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Builds public modules from GitHub with the private-module code and compares the go.sum hashes
 * with sum.golang.org. Needs the network: {@code -Dkkrepo.test.go-sum-network=true}.
 */
@EnabledIfSystemProperty(named = "kkrepo.test.go-sum-network", matches = "true")
class GoPrivateModuleChecksumNetworkTest {
  private static final GoPrivateModuleDao.Config CONFIG = new GoPrivateModuleDao.Config(
      1L, true, "github.com/*", "KEY", "", "", "", true, null, null);

  private static final GoPrivateModuleService SERVICE = new GoPrivateModuleService(new GoPrivateModuleDao() {
    public Optional<Config> find(long id) { return Optional.of(CONFIG); }
    public void save(Config c) { }
    public void delete(long id) { }
    public Optional<Lease> tryAcquireLease(String k, String o, Instant n, Instant e) {
      return Optional.of(new Lease(k, o, 1, e));
    }
    public boolean renewLease(String k, String o, long t, Instant n, Instant e) { return true; }
    public void releaseLease(String k, String o, long t) { }
  }, 2, 600, System.getProperty("java.io.tmpdir"), 500L << 20, 0, (io.micrometer.core.instrument.MeterRegistry) null);

  @ParameterizedTest
  @CsvSource({
      "github.com/pkg/errors, v0.9.1",
      "github.com/google/uuid, v1.6.0",
      "github.com/go-chi/chi/v5, v5.0.12",
      "github.com/gorilla/mux, v1.8.1",
      "github.com/dgrijalva/jwt-go, v3.2.0+incompatible",
      "github.com/davecgh/go-spew, v1.1.2-0.20180830191138-d8f796af33cc",
      "github.com/testcontainers/testcontainers-go/modules/redis, v0.30.0",
      "github.com/stretchr/testify, v1.9.0",
      "github.com/googleapis/gax-go/v2, v2.12.0",
      "github.com/testcontainers/testcontainers-go, v0.30.0",
      "github.com/ugorji/go/codec, v1.2.12",
  })
  void matchesSumDb(String module, String version) throws Exception {
    String lookup = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI.create("https://sum.golang.org/lookup/" + module + "@" + version)).build(),
        HttpResponse.BodyHandlers.ofString()).body();
    String zipSum = null;
    String modSum = null;
    for (String line : lookup.split("\n")) {
      String[] f = line.split(" ");
      if (f.length == 3 && f[0].equals(module) && f[1].equals(version)) zipSum = f[2];
      if (f.length == 3 && f[0].equals(module) && f[1].equals(version + "/go.mod")) modSum = f[2];
    }
    GoPath path = GoPath.versioned(module, version, GoAssetKind.PACKAGE);
    Map<GoAssetKind, byte[]> files = SERVICE.fetchVersion(1L, path, () -> false, got -> Map.of(
        GoAssetKind.MODULE, Files.readAllBytes(got.get(GoAssetKind.MODULE)),
        GoAssetKind.PACKAGE, Files.readAllBytes(got.get(GoAssetKind.PACKAGE))));
    assertEquals(modSum, GoPrivateModuleFetchTest.hash1(
        Map.of("go.mod", files.get(GoAssetKind.MODULE))), "go.mod of " + module);
    assertEquals(zipSum, GoPrivateModuleFetchTest.zipHash1(files.get(GoAssetKind.PACKAGE)), "zip of " + module);
  }
}
