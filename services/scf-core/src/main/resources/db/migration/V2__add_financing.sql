-- T106: reserved and lifetime disbursed principal share a receivable's face-value limit.
-- Defaults also initialize receivables created before this migration.
ALTER TABLE receivable
    ADD COLUMN financing_committed DECIMAL(18, 2) NOT NULL DEFAULT 0,
    ADD COLUMN financing_remaining DECIMAL(18, 2) GENERATED ALWAYS AS (amount - financing_committed) STORED,
    ADD CONSTRAINT chk_receivable_financing_credit CHECK (financing_committed BETWEEN 0 AND amount);

CREATE TABLE financing (
    id                       BIGINT         NOT NULL,
    receivable_id            BIGINT         NOT NULL,
    application_ref          VARCHAR(64)    NOT NULL,
    amount                   DECIMAL(18, 2) NOT NULL,
    -- REQUESTED, APPROVED, PENDING_CONFIRMATION, DISBURSED, SETTLED, REJECTED
    status                   VARCHAR(24)    NOT NULL,
    current_confirmation_id  BIGINT         NULL,
    created_at               DATETIME(3)    NOT NULL,
    updated_at               DATETIME(3)    NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_financing_application (receivable_id, application_ref),
    KEY idx_financing_receivable_status (receivable_id, status),
    CONSTRAINT fk_financing_receivable FOREIGN KEY (receivable_id) REFERENCES receivable (id),
    CONSTRAINT chk_financing_amount CHECK (amount > 0)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

-- Every preparation has its own durable id and deadline, including preparations superseded after expiry.
CREATE TABLE disbursement_confirmation (
    id           BIGINT       NOT NULL,
    financing_id BIGINT       NOT NULL,
    expires_at   DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_confirmation_financing FOREIGN KEY (financing_id) REFERENCES financing (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
