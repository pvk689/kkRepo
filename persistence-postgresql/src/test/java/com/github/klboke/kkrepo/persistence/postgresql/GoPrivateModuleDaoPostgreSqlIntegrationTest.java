package com.github.klboke.kkrepo.persistence.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.GoPrivateModuleDao;
import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcGoPrivateModuleDao;
import com.github.klboke.kkrepo.persistence.postgresql.support.PostgreSqlIntegrationTestSupport;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;

class GoPrivateModuleDaoPostgreSqlIntegrationTest extends PostgreSqlIntegrationTestSupport {

  @Test
  void configRoundTripsAndEncryptsTheKey() {
    long repo = insertRepository("go-private-db");
    GoPrivateModuleDao dao = new JdbcGoPrivateModuleDao(jdbc());
    dao.save(new GoPrivateModuleDao.Config(
        repo, true, "gitlab.example/*", "KEY-MATERIAL", "Host x", "[url]", "hosts", false, "ci", "TOKEN-MATERIAL"));
    GoPrivateModuleDao.Config read = dao.find(repo).orElseThrow();
    assertEquals("KEY-MATERIAL", read.sshPrivateKey());
    assertEquals("hosts", read.sshKnownHosts());
    String raw = jdbc().queryForObject(
        "SELECT ssh_private_key FROM go_private_module WHERE repository_id = ?", String.class, repo);
    assertFalse(raw.contains("KEY-MATERIAL"));
    assertEquals("ci", read.httpsUsername());
    assertEquals("TOKEN-MATERIAL", read.httpsToken());
    String rawToken = jdbc().queryForObject(
        "SELECT https_token FROM go_private_module WHERE repository_id = ?", String.class, repo);
    assertFalse(rawToken.contains("TOKEN-MATERIAL"));
    dao.save(new GoPrivateModuleDao.Config(repo, false, "a/*", "KEY-MATERIAL", "", "", "", true, null, null));
    assertFalse(dao.find(repo).orElseThrow().enabled());
    dao.delete(repo);
    assertTrue(dao.find(repo).isEmpty());
  }

  @Test
  void leaseIsExclusiveUntilReleasedOrExpired() {
    GoPrivateModuleDao dao = new JdbcGoPrivateModuleDao(jdbc());
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    GoPrivateModuleDao.Lease first = dao.tryAcquireLease("k", "a", now, now.plusSeconds(60)).orElseThrow();
    assertTrue(dao.tryAcquireLease("k", "b", now, now.plusSeconds(60)).isEmpty());
    assertTrue(dao.renewLease("k", "a", first.fencingToken(), now, now.plusSeconds(60)));
    dao.releaseLease("k", "a", first.fencingToken());
    GoPrivateModuleDao.Lease second =
        dao.tryAcquireLease("k", "b", Instant.now().plusSeconds(1), Instant.now().plusSeconds(90)).orElseThrow();
    assertEquals(first.fencingToken() + 1, second.fencingToken());
  }

  private long insertRepository(String name) {
    jdbc().update("INSERT INTO blob_store (name, type, attributes_json) VALUES (?, 'S3', CAST('{}' AS jsonb))", name + "-store");
    long blobStoreId = jdbc().queryForObject("SELECT id FROM blob_store WHERE name = ?", Long.class, name + "-store");
    jdbc().update("""
        INSERT INTO repository (name, format, type, recipe_name, blob_store_id, attributes_json)
        VALUES (?, 'go', 'proxy', 'go-proxy', ?, CAST('{}' AS jsonb))
        """, name, blobStoreId);
    return jdbc().queryForObject("SELECT id FROM repository WHERE name = ?", Long.class, name);
  }
}
