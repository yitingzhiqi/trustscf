-- T617 index generations (ADR-0041). The index state moves from the version row to its own table, one row per
-- version and generation, so that a second index can be built next to the one that answers searches.

-- One row per index ever built: which rules and settings its chunks were made with, and where they are stored.
-- Rows are kept after the index is dropped, as the record of who rebuilt, switched and dropped what.
--
-- status:
--   ACTIVE    answers searches; exactly one (uk_kn_index_generation_active)
--   STANDBY   kept complete by the indexer but not searched: a rebuild in progress, or the previous index
--             waiting for a rollback
--   DROPPING  no longer written; its collection and index are deleted once no indexer holds a
--             lease on it and the searches that started before the switch are over
--   DROPPED   its collection and index are gone
-- rules_version: IndexRules.VERSION at creation; 0 for an index that predates this table (rules unknown).
CREATE TABLE kn_index_generation (
    id                INT          NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    rules_version     INT          NOT NULL,
    dimensions        INT          NOT NULL,
    max_chars         INT          NOT NULL,
    overlap_chars     INT          NOT NULL,
    lead_chars        INT          NOT NULL,
    vector_collection VARCHAR(255) NOT NULL,
    keyword_index     VARCHAR(255) NOT NULL,
    created_by        VARCHAR(64)  NOT NULL,
    created_at        DATETIME(6)  NOT NULL,
    activated_by      VARCHAR(64)  NULL,
    activated_at      DATETIME(6)  NULL,
    dropped_by        VARCHAR(64)  NULL,
    drop_requested_at DATETIME(6)  NULL,
    dropped_at        DATETIME(6)  NULL,
    active_marker     TINYINT GENERATED ALWAYS AS (IF(status = 'ACTIVE', 1, NULL)) VIRTUAL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_kn_index_generation_active (active_marker)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

-- The outbox of the indexer. The columns mean what the index_* columns of V2 meant, now per generation. A version
-- without a row for a generation is due there: the indexer adds the row on its next run.
CREATE TABLE kn_index_state (
    generation_id INT         NOT NULL,
    version_id    BIGINT      NOT NULL,
    status        VARCHAR(16) NOT NULL,
    attempts      INT         NOT NULL DEFAULT 0,
    next_at       DATETIME(6) NOT NULL,
    lease         CHAR(36)    NULL,
    error         VARCHAR(64) NULL,
    chunks        INT         NULL,
    indexed_at    DATETIME(6) NULL,
    PRIMARY KEY (generation_id, version_id),
    KEY idx_kn_index_state_due (generation_id, status, next_at),
    KEY idx_kn_index_state_version (version_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

-- The existing index becomes generation 1. Its row in kn_index_generation is written by the application on first
-- use, because the collection and index names depend on its configuration.
INSERT INTO kn_index_state (generation_id, version_id, status, attempts, next_at, lease, error, chunks, indexed_at)
SELECT 1, id, index_status, index_attempts, index_next_at, index_lease, index_error, index_chunks, indexed_at
  FROM kn_document_version;

ALTER TABLE kn_document_version
    DROP KEY idx_kn_document_index_due,
    DROP COLUMN index_status,
    DROP COLUMN index_attempts,
    DROP COLUMN index_next_at,
    DROP COLUMN index_lease,
    DROP COLUMN index_error,
    DROP COLUMN index_chunks,
    DROP COLUMN indexed_at;
