-- T624 a second vector collection per generation, filled by the embedding model of another vendor (ADR-0047).
-- Vectors of different models cannot be compared, so the models are part of what a generation is.

-- Until now every index was built with the one model common-ai is configured for, by default this one. If a
-- deployment had set trustscf.ai.qwen.embedding-model to another model, correct the rows by hand.
ALTER TABLE kn_index_generation
    ADD COLUMN vector_model        VARCHAR(100) NOT NULL DEFAULT 'qwen/text-embedding-v4' AFTER lead_chars,
    ADD COLUMN backup_vector_model VARCHAR(100) NULL AFTER vector_model;

ALTER TABLE kn_index_generation ALTER COLUMN vector_model DROP DEFAULT;

-- missing_vectors: set while an INDEXED version is searchable but one collection (PRIMARY or BACKUP) lacks its
-- vectors, because that model failed. attempts, next_at, lease and error then describe the attempts to add them.
ALTER TABLE kn_index_state
    ADD COLUMN missing_vectors VARCHAR(16) NULL AFTER status;
