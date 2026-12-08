-- Verified source excerpts selected by the user or retained after a confirmed local revision.
CREATE TABLE IF NOT EXISTS ai_project_citation (
    citation_id CHAR(64) NOT NULL,
    project_id VARCHAR(64) NOT NULL,
    artifact_id VARCHAR(64) NOT NULL,
    artifact_revision INT NOT NULL,
    paragraph_index INT NOT NULL,
    paragraph_hash CHAR(64) NOT NULL,
    unique_block BOOLEAN NOT NULL,
    source_id VARCHAR(64) NOT NULL,
    source_version INT NOT NULL,
    quote_text TEXT NOT NULL,
    PRIMARY KEY (citation_id),
    INDEX idx_project_citation_artifact (project_id, artifact_id),
    CONSTRAINT fk_project_citation_project FOREIGN KEY (project_id)
        REFERENCES ai_project_space (project_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
