package com.github.klboke.kkrepo.persistence.jdbc.api;

import java.time.Instant;
import java.util.Optional;

/** Per-repository private Go module settings and the fenced lease that serializes fetches. */
public interface GoPrivateModuleDao {
  record Config(long repositoryId, boolean enabled, String patterns, String sshPrivateKey,
                String sshConfig, String gitConfig, String sshKnownHosts, boolean insecureHostKey,
                String httpsUsername, String httpsToken) {}

  record Lease(String leaseKey, String owner, long fencingToken, Instant expiresAt) {}

  Optional<Config> find(long repositoryId);

  void save(Config config);

  void delete(long repositoryId);

  Optional<Lease> tryAcquireLease(String leaseKey, String owner, Instant now, Instant expiresAt);

  boolean renewLease(String leaseKey, String owner, long fencingToken, Instant now, Instant expiresAt);

  void releaseLease(String leaseKey, String owner, long fencingToken);
}
