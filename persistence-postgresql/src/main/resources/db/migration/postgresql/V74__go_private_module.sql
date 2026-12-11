CREATE TABLE go_private_module (
  repository_id BIGINT PRIMARY KEY REFERENCES repository(id) ON DELETE CASCADE,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  patterns TEXT NOT NULL,
  ssh_private_key TEXT NULL,
  ssh_config TEXT NULL,
  git_config TEXT NULL,
  ssh_known_hosts TEXT,
  insecure_host_key BOOLEAN NOT NULL DEFAULT FALSE,
  https_username VARCHAR(255) NULL,
  https_token TEXT NULL,
  updated_at TIMESTAMPTZ(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE go_private_lease (
  lease_key VARCHAR(512) PRIMARY KEY,
  owner VARCHAR(128) NOT NULL,
  fencing_token BIGINT NOT NULL,
  expires_at TIMESTAMPTZ(3) NOT NULL,
  updated_at TIMESTAMPTZ(3) NOT NULL
);
