-- T203 document import (ADR-0015). Database trustscf_knowledge, owned by the knowledge service only.

-- One row per stored version of a document. The original lives in S3 under a content-addressed key;
-- only its SHA-256 goes on chain, under DOC:<doc_id>:v<version>. The row doubles as the outbox for that
-- anchor: PENDING rows are handed to the ledger by the anchor dispatcher until the ledger accepts them.
CREATE TABLE kn_document_version (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    doc_id            VARCHAR(48)  NOT NULL,
    version           INT          NOT NULL,
    doc_type          VARCHAR(16)  NOT NULL,
    title             VARCHAR(200) NOT NULL,
    media_type        VARCHAR(40)  NOT NULL,
    size_bytes        BIGINT       NOT NULL,
    content_hash      CHAR(64)     NOT NULL,
    object_key        VARCHAR(200) NOT NULL,
    anchor_key        VARCHAR(128) NOT NULL,
    -- PENDING: not yet accepted by the ledger; SUBMITTED: the ledger accepted it (its own outbox delivers
    -- it to the chain); REJECTED: the ledger refused it for good, e.g. the key already holds another hash.
    anchor_status     VARCHAR(16)  NOT NULL,
    anchor_attempts   INT          NOT NULL DEFAULT 0,
    anchor_next_at    DATETIME(6)  NOT NULL,
    anchor_error      VARCHAR(64)  NULL,
    ledger_message_id BIGINT       NULL,
    created_at        DATETIME(6)  NOT NULL,
    submitted_at      DATETIME(6)  NULL,
    PRIMARY KEY (id),
    -- Versions are numbered per document without gaps; a concurrent import of other content retries.
    UNIQUE KEY uk_kn_document_version (doc_id, version),
    -- Importing the same bytes again is a replay of the version that holds them (idempotency key).
    UNIQUE KEY uk_kn_document_content (doc_id, content_hash),
    UNIQUE KEY uk_kn_document_anchor (anchor_key),
    KEY idx_kn_document_anchor_due (anchor_status, anchor_next_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
