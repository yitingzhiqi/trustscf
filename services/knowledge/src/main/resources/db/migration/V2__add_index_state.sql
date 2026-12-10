-- T204 chunking and indexing (ADR-0016). The version row also becomes the outbox of its index job, next to
-- the anchor columns: PENDING rows are chunked, embedded and written to Milvus and Elasticsearch by the
-- indexer until both stores hold them.
--
-- index_status:
--   PENDING     not indexed yet (or being retried; index_error holds the last failure)
--   INDEXED     every chunk is in both stores; index_chunks says how many
--   SUPERSEDED  a newer version of the document is INDEXED, so this one was removed or never written:
--               only the latest indexed version is searchable, and it stays so until a newer one is indexed
--   FAILED      the original in S3 is missing or no longer has the recorded hash; never indexed
-- index_lease: random token of the indexer that holds the lease. Renewal and every state change check it,
-- so an indexer whose lease expired (another one took over) can neither renew nor publish nor delete.
-- Existing versions start PENDING and due at once (the fixed past date avoids any clock or time zone skew
-- between the application and the database).
ALTER TABLE kn_document_version
    ADD COLUMN index_status   VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    ADD COLUMN index_attempts INT         NOT NULL DEFAULT 0,
    ADD COLUMN index_next_at  DATETIME(6) NOT NULL DEFAULT '2000-01-01 00:00:00',
    ADD COLUMN index_lease    CHAR(36)    NULL,
    ADD COLUMN index_error    VARCHAR(64) NULL,
    ADD COLUMN index_chunks   INT         NULL,
    ADD COLUMN indexed_at     DATETIME(6) NULL,
    ADD KEY idx_kn_document_index_due (index_status, index_next_at);
