-- Durable idempotency guard shared by every service (common-idempotency, ADR-005).
-- Each service owns its own copy of this table in its own database; no cross-service access.
-- Version 0.1 sorts before every service's own V1 migration.
CREATE TABLE idempotency_record (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    scope      VARCHAR(64)  NOT NULL COMMENT 'Operation namespace, e.g. scf.financing-apply',
    idem_key   VARCHAR(128) NOT NULL COMMENT 'Client Idempotency-Key or message id',
    created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_idempotency_scope_key (scope, idem_key),
    KEY idx_idempotency_created_at (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_bin;
