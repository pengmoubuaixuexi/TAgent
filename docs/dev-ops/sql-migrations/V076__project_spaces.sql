-- Private projects and immutable text source snapshots (run against the application MySQL database).
CREATE TABLE IF NOT EXISTS ai_project_storage_usage (
  owner_user_id VARCHAR(64) NOT NULL PRIMARY KEY,
  used_bytes BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS ai_project_space (
  project_id VARCHAR(64) NOT NULL PRIMARY KEY,
  owner_user_id VARCHAR(64) NOT NULL,
  name VARCHAR(128) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_project_owner (project_id, owner_user_id),
  KEY idx_project_list (owner_user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS ai_project_session (
  project_id VARCHAR(64) NOT NULL,
  owner_user_id VARCHAR(64) NOT NULL,
  session_id VARCHAR(255) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (owner_user_id, session_id),
  CONSTRAINT fk_project_session_owner FOREIGN KEY (project_id, owner_user_id)
    REFERENCES ai_project_space(project_id, owner_user_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS ai_project_source (
  source_id VARCHAR(64) NOT NULL PRIMARY KEY,
  project_id VARCHAR(64) NOT NULL,
  name VARCHAR(255) NOT NULL,
  current_version INT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT fk_project_source_space FOREIGN KEY (project_id)
    REFERENCES ai_project_space(project_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS ai_project_source_version (
  source_id VARCHAR(64) NOT NULL,
  version_no INT NOT NULL,
  name VARCHAR(255) NOT NULL,
  body_text MEDIUMTEXT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (source_id, version_no),
  CONSTRAINT fk_project_version_source FOREIGN KEY (source_id)
    REFERENCES ai_project_source(source_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- Retain origin after normal chat attachment content expires. Existing chat files have no project origin.
CREATE TABLE IF NOT EXISTS ai_project_source_attachment (
  attachment_id VARCHAR(64) NOT NULL PRIMARY KEY,
  source_id VARCHAR(64) NOT NULL,
  version_no INT NOT NULL,
  CONSTRAINT fk_project_attachment_version FOREIGN KEY (source_id, version_no)
    REFERENCES ai_project_source_version(source_id, version_no) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
