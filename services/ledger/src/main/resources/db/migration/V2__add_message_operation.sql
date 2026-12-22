-- Who replayed or discarded which failed message, and why (T615, ADR-0039). Written in the same
-- transaction as the status change and never updated.
CREATE TABLE ledger_message_operation (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    message_id      BIGINT       NOT NULL,
    -- REPLAY or DISCARD.
    action          VARCHAR(16)  NOT NULL,
    -- Caller id from the operator's JWT (X-Caller-Id).
    operator_id     VARCHAR(64)  NOT NULL,
    -- Required for DISCARD.
    reason          VARCHAR(200) NULL,
    -- The message as the operator found it; a replay overwrites these on the message row.
    from_status     VARCHAR(16)  NOT NULL,
    from_error_code VARCHAR(64)  NULL,
    created_at      DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_ledger_message_operation_message (message_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
