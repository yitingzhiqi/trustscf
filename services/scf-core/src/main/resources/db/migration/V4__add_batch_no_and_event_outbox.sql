-- T111: an order may carry the shipment batch number (IoT batchId = reconciliation batch). NULL for
-- orders placed without one, including every order placed before this migration.
ALTER TABLE purchase_order
    ADD COLUMN batch_no VARCHAR(40) NULL AFTER order_no,
    ADD KEY idx_purchase_order_batch (batch_no);

-- T111: business events waiting for Kafka. Written in the transaction of the change they describe and
-- published afterwards, like ledger_outbox (ADR-0006), so a Kafka outage never fails a business request.
CREATE TABLE event_outbox (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    -- The eventId inside the payload; consumers deduplicate by it.
    event_id         VARCHAR(64)  NOT NULL,
    -- Full topic name including the environment, e.g. dev.trustscf.scf.order-events.
    topic            VARCHAR(128) NOT NULL,
    -- Kafka record key (order or receivable number): one partition, so one order's events stay in order.
    message_key      VARCHAR(128) NOT NULL,
    -- The event as JSON, fixed at commit time; every retry sends these exact bytes.
    payload          TEXT         NOT NULL,
    -- PENDING (waiting or in flight), PUBLISHED (the broker acknowledged it).
    status           VARCHAR(16)  NOT NULL,
    attempts         INT          NOT NULL DEFAULT 0,
    -- Fencing token: +1 on every claim, so a paused worker can never record the outcome of a later lease.
    lease_generation BIGINT       NOT NULL DEFAULT 0,
    -- Due time while PENDING; while a worker holds the row it is the end of its lease.
    next_attempt_at  DATETIME(3)  NOT NULL,
    last_error       VARCHAR(500) NULL,
    kafka_partition  INT          NULL,
    kafka_offset     BIGINT       NULL,
    created_at       DATETIME(3)  NOT NULL,
    updated_at       DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_event_outbox_event (event_id),
    KEY idx_event_outbox_due (status, next_attempt_at),
    KEY idx_event_outbox_key (topic, message_key, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
