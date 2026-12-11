CREATE TABLE go_private_module (
  repository_id BIGINT UNSIGNED NOT NULL,
  enabled TINYINT(1) NOT NULL DEFAULT 1,
  patterns TEXT NOT NULL,
  ssh_private_key MEDIUMTEXT NULL,
  ssh_config TEXT NULL,
  git_config TEXT NULL,
  ssh_known_hosts TEXT NULL,
  insecure_host_key TINYINT(1) NOT NULL DEFAULT 0,
  https_username VARCHAR(255) NULL,
  https_token TEXT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (repository_id),
  CONSTRAINT fk_go_private_module_repository FOREIGN KEY (repository_id) REFERENCES repository(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE go_private_lease (
  lease_key VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  owner VARCHAR(128) NOT NULL,
  fencing_token BIGINT NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (lease_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
