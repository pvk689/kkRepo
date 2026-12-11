package com.github.klboke.kkrepo.persistence.jdbc.internal;

import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.persistence.jdbc.api.GoPrivateModuleDao;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcGoPrivateModuleDao implements GoPrivateModuleDao {
  private final JdbcTemplate jdbc;
  private volatile SecretCipher cipher;

  public JdbcGoPrivateModuleDao(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<Config> find(long repositoryId) {
    return jdbc.query("""
        SELECT repository_id, enabled, patterns, ssh_private_key, ssh_config, git_config,
          ssh_known_hosts, insecure_host_key, https_username, https_token
        FROM go_private_module WHERE repository_id = ?
        """, (rs, row) -> {
          String key = rs.getString("ssh_private_key");
          String token = rs.getString("https_token");
          return new Config(rs.getLong("repository_id"), rs.getBoolean("enabled"),
              rs.getString("patterns"), key == null ? null : cipher().decrypt(key),
              rs.getString("ssh_config"), rs.getString("git_config"),
              rs.getString("ssh_known_hosts"), rs.getBoolean("insecure_host_key"),
              rs.getString("https_username"), token == null ? null : cipher().decrypt(token));
        }, repositoryId).stream().findFirst();
  }

  @Override
  public void save(Config c) {
    String key = blank(c.sshPrivateKey()) ? null : cipher().encrypt(c.sshPrivateKey());
    String token = blank(c.httpsToken()) ? null : cipher().encrypt(c.httpsToken());
    int n = jdbc.update("""
        UPDATE go_private_module SET enabled = ?, patterns = ?, ssh_private_key = ?,
          ssh_config = ?, git_config = ?, ssh_known_hosts = ?, insecure_host_key = ?,
          https_username = ?, https_token = ?, updated_at = CURRENT_TIMESTAMP WHERE repository_id = ?
        """, c.enabled(), c.patterns(), key, c.sshConfig(), c.gitConfig(), c.sshKnownHosts(), c.insecureHostKey(),
        c.httpsUsername(), token, c.repositoryId());
    if (n == 0) {
      jdbc.update("""
          INSERT INTO go_private_module (repository_id, enabled, patterns, ssh_private_key,
            ssh_config, git_config, ssh_known_hosts, insecure_host_key, https_username, https_token)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """, c.repositoryId(), c.enabled(), c.patterns(), key, c.sshConfig(), c.gitConfig(), c.sshKnownHosts(), c.insecureHostKey(),
          c.httpsUsername(), token);
    }
  }

  @Override
  public void delete(long repositoryId) {
    jdbc.update("DELETE FROM go_private_module WHERE repository_id = ?", repositoryId);
  }

  @Override
  @Transactional
  public Optional<Lease> tryAcquireLease(String leaseKey, String owner, Instant now, Instant expiresAt) {
    Timestamp cur = Timestamp.from(now);
    int updated = jdbc.update("""
        UPDATE go_private_lease SET owner = ?, fencing_token = fencing_token + 1,
          expires_at = ?, updated_at = ?
        WHERE lease_key = ? AND (expires_at < ? OR owner = ?)
        """, owner, Timestamp.from(expiresAt), cur, leaseKey, cur, owner);
    if (updated == 0) {
      Object[] args = {leaseKey, owner, Timestamp.from(expiresAt), cur};
      if (!JdbcInserts.tryUpdate(jdbc, """
          INSERT INTO go_private_lease (lease_key, owner, fencing_token, expires_at, updated_at)
          VALUES (?, ?, 1, ?, ?)
          """, new ArgumentPreparedStatementSetter(args))) {
        return Optional.empty();
      }
    }
    return jdbc.query("SELECT lease_key, owner, fencing_token, expires_at FROM go_private_lease WHERE lease_key = ?",
        (rs, row) -> new Lease(rs.getString("lease_key"), rs.getString("owner"),
            rs.getLong("fencing_token"), rs.getTimestamp("expires_at").toInstant()), leaseKey)
        .stream().filter(l -> l.owner().equals(owner)).findFirst();
  }

  @Override
  public boolean renewLease(String leaseKey, String owner, long token, Instant now, Instant expiresAt) {
    return jdbc.update("""
        UPDATE go_private_lease SET expires_at = ?, updated_at = ?
        WHERE lease_key = ? AND owner = ? AND fencing_token = ? AND expires_at >= ?
        """, Timestamp.from(expiresAt), Timestamp.from(now), leaseKey, owner, token,
        Timestamp.from(now)) == 1;
  }

  @Override
  public void releaseLease(String leaseKey, String owner, long token) {
    Instant now = Instant.now();
    jdbc.update("""
        UPDATE go_private_lease SET expires_at = ?, updated_at = ?
        WHERE lease_key = ? AND owner = ? AND fencing_token = ?
        """, Timestamp.from(now.minusMillis(1)), Timestamp.from(now), leaseKey, owner, token);
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  private SecretCipher cipher() {
    SecretCipher current = cipher;
    if (current == null) {
      current = new SecretCipher(EncryptionSecrets.credentialSecret());
      cipher = current;
    }
    return current;
  }
}
