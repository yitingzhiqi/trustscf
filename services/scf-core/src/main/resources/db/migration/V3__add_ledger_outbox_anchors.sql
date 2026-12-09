ALTER TABLE ledger_outbox
    ADD COLUMN delivery_type VARCHAR(16) NOT NULL DEFAULT 'STATE_CHANGE',
    MODIFY COLUMN from_state VARCHAR(32) NULL,
    MODIFY COLUMN to_state VARCHAR(32) NULL,
    ADD COLUMN anchor_hash CHAR(64) NULL,
    ADD COLUMN anchor_payload TEXT NULL,
    ADD CONSTRAINT chk_ledger_outbox_delivery CHECK (
        (delivery_type = 'STATE_CHANGE' AND from_state IS NOT NULL AND to_state IS NOT NULL
            AND anchor_hash IS NULL AND anchor_payload IS NULL)
        OR
        (delivery_type = 'ANCHOR' AND from_state IS NULL AND to_state IS NULL
            AND anchor_hash IS NOT NULL AND anchor_payload IS NOT NULL)
    );

-- If an earlier T106 build ran against this database, stop delivering its pending synthetic
-- financing transitions. Keep their history for reconciliation, including any delivered rows.
UPDATE ledger_outbox
   SET status = 'FAILED', last_error_code = 'LEGACY_FINANCING_STATE_CHANGE', updated_at = CURRENT_TIMESTAMP(3)
 WHERE delivery_type = 'STATE_CHANGE' AND status = 'PENDING' AND business_key REGEXP '^FIN-[0-9]+$';
