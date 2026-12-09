-- scf-core business tables (T105, ADR-0006). Database trustscf_scf_core, owned by scf-core only (ADR-005).
-- Binary collation everywhere: business numbers and request ids are case-sensitive, like the
-- ledger's keys (ADR-0002); amounts are DECIMAL, never floating point.

-- One purchase order of a batch of cold-chain goods. Parties are generated ids, never names.
CREATE TABLE purchase_order (
    id                BIGINT        NOT NULL COMMENT 'Snowflake id assigned by the service',
    order_no          VARCHAR(40)   NOT NULL,
    buyer_id          VARCHAR(64)   NOT NULL,
    supplier_id       VARCHAR(64)   NOT NULL,
    sku               VARCHAR(64)   NOT NULL,
    quantity          INT           NOT NULL,
    unit_price        DECIMAL(18, 2) NOT NULL,
    currency          CHAR(3)       NOT NULL,
    payment_term_days INT           NOT NULL,
    -- PLACED, SHIPPED, RECEIVED, CANCELLED
    status            VARCHAR(16)   NOT NULL,
    -- Optimistic lock: every update is "... WHERE id = ? AND version = ?" and bumps it.
    version           INT           NOT NULL DEFAULT 0,
    shipped_at        DATETIME(3)   NULL,
    created_at        DATETIME(3)   NOT NULL,
    updated_at        DATETIME(3)   NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_purchase_order_no (order_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

-- Goods receipt: the buyer accepted (part of) an order. One receipt per order in P1.
CREATE TABLE goods_receipt (
    id                BIGINT        NOT NULL,
    order_id          BIGINT        NOT NULL,
    received_quantity INT           NOT NULL,
    amount            DECIMAL(18, 2) NOT NULL,
    received_at       DATETIME(3)   NOT NULL,
    created_at        DATETIME(3)   NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_goods_receipt_order (order_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

-- Receivable of the supplier (creditor) on the buyer (debtor), born from a goods receipt.
CREATE TABLE receivable (
    id            BIGINT        NOT NULL,
    -- Business key on chain (ADR-0002): generated, no personal data.
    receivable_no VARCHAR(40)   NOT NULL,
    order_id      BIGINT        NOT NULL,
    receipt_id    BIGINT        NOT NULL,
    creditor_id   VARCHAR(64)   NOT NULL,
    debtor_id     VARCHAR(64)   NOT NULL,
    amount        DECIMAL(18, 2) NOT NULL,
    currency      CHAR(3)       NOT NULL,
    due_date      DATE          NOT NULL,
    -- CREATED, CONFIRMED, FINANCING_REQUESTED, FINANCED, SETTLED, CANCELLED (ReceivableStatus)
    status        VARCHAR(24)   NOT NULL,
    version       INT           NOT NULL DEFAULT 0,
    created_at    DATETIME(3)   NOT NULL,
    updated_at    DATETIME(3)   NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_receivable_no (receivable_no),
    UNIQUE KEY uk_receivable_order (order_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

-- Request-id idempotency of every state-changing command. Written in the command's own
-- transaction: a retry with the same request id finds this row and gets the same answer; the
-- primary key settles concurrent duplicates (the loser rolls back and reads the winner's row).
CREATE TABLE command_log (
    request_id  VARCHAR(128) NOT NULL,
    command     VARCHAR(32)  NOT NULL,
    -- SHA-256 of command + target + parameters: the same id with another payload is a conflict.
    fingerprint CHAR(64)     NOT NULL,
    -- Id of the resource the command produced or changed (order, receivable).
    result_id   BIGINT       NOT NULL,
    created_at  DATETIME(3)  NOT NULL,
    PRIMARY KEY (request_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

-- Local outbox of receivable state changes for the ledger (ADR-0002, ADR-0006). A row is
-- inserted in the same transaction as the state change; a background dispatcher hands it to the
-- ledger's accept API outside any transaction. The ledger request id is derived from the row id,
-- so every retry of one row reuses it and the ledger / chain deduplicate.
CREATE TABLE ledger_outbox (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    business_key      VARCHAR(128) NOT NULL,
    -- LedgerService ReceivableState names (NONE for the first transition).
    from_state        VARCHAR(32)  NOT NULL,
    to_state          VARCHAR(32)  NOT NULL,
    -- PENDING (waiting or in flight), DELIVERED (the ledger stored it), FAILED (the ledger rejected it).
    status            VARCHAR(16)  NOT NULL,
    attempts          INT          NOT NULL DEFAULT 0,
    -- Fencing token: +1 on every claim, so a paused worker can never record the outcome of a later lease.
    lease_generation  BIGINT       NOT NULL DEFAULT 0,
    -- Due time while PENDING; while a worker holds the row it is the end of its lease.
    next_attempt_at   DATETIME(3)  NOT NULL,
    last_error_code   VARCHAR(64)  NULL,
    last_error        VARCHAR(500) NULL,
    ledger_message_id BIGINT       NULL,
    created_at        DATETIME(3)  NOT NULL,
    updated_at        DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_ledger_outbox_due (status, next_attempt_at),
    KEY idx_ledger_outbox_key (business_key, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
