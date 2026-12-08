-- Preserve uploaded originals for project source versions that use the shared attachment parser.
-- Legacy text versions continue to use their canonical UTF-8 text as the attachment bytes.
CREATE TABLE IF NOT EXISTS ai_project_source_original (
  source_id VARCHAR(64) NOT NULL,
  version_no INT NOT NULL,
  original_bytes MEDIUMBLOB NOT NULL,
  PRIMARY KEY (source_id, version_no),
  CONSTRAINT fk_project_source_original_version FOREIGN KEY (source_id, version_no)
    REFERENCES ai_project_source_version(source_id, version_no) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
