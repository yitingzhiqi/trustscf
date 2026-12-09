-- Local message table of the ledger service (T102, ADR-0002).
-- Every write request becomes one row before it goes to the chain; a background dispatcher
-- retries with exponential backoff and moves a row to DEAD after the last attempt.
CREATE TABLE ledger_message (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    -- Natural idempotency key: ANCHOR|<businessKey>|<hash hex> or STATE|<businessKey>|<requestId>.
    dedup_key       VARCHAR(300) NOT NULL,
    kind            VARCHAR(16)  NOT NULL,
    business_key    VARCHAR(128) NOT NULL,
    digest_hex      CHAR(64)     NULL,
    request_id      VARCHAR(128) NULL,
    from_state      VARCHAR(32)  NULL,
    to_state        VARCHAR(32)  NULL,
    -- PENDING (waiting or in flight), SUCCEEDED, FAILED (rejected by the chain's rules), DEAD.
    status          VARCHAR(16)  NOT NULL,
    -- Retry budget of the current round; reset by an operator replay.
    attempts        INT          NOT NULL DEFAULT 0,
    -- Fencing token: +1 on every claim and every replay, never reset. Each outcome is recorded with
    -- the generation its worker claimed, so a paused worker can never touch a later lease.
    lease_generation BIGINT      NOT NULL DEFAULT 0,
    -- Due time while PENDING; while a worker holds the message it is the end of the lease.
    next_attempt_at DATETIME(3)  NOT NULL,
    last_error_code VARCHAR(64)  NULL,
    last_error      VARCHAR(500) NULL,
    tx_hash         VARCHAR(80)  NULL,
    block_number    BIGINT       NULL,
    applied         BOOLEAN      NULL,
    created_at      DATETIME(3)  NOT NULL,
    updated_at      DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ledger_message_dedup (dedup_key),
    KEY idx_ledger_message_due (status, next_attempt_at),
    KEY idx_ledger_message_business_key (business_key, kind)
)
-- Binary collation: business keys, request ids and dedup keys are case-sensitive, exactly like the
-- Java value types and the contract. The server default (utf8mb4_0900_ai_ci) would treat DOC-A and
-- doc-a as the same key and silently swallow the second anchor as a duplicate.
DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
