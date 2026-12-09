-- One row per shipment batch and event-time window (T104): aggregates, Merkle root, where the original
-- file is and what the ledger answered. Same convention as iot_telemetry_raw (T007): ReplacingMergeTree
-- ordered by the idempotency key, the newest row wins on merge. Query with FINAL for one row per window.
CREATE TABLE IF NOT EXISTS iot_batch_anchor
(
    batch_id                    String,
    window_start                DateTime64(3, 'UTC'),
    window_end                  DateTime64(3, 'UTC'),
    anchor_key                  String,
    object_key                  String,
    merkle_root                 String,
    leaf_count                  UInt32,
    device_count                UInt32,
    duplicate_count             UInt32,
    conflicting_duplicate_count UInt32,
    temperature_min             Float64,
    temperature_max             Float64,
    temperature_avg             Float64,
    humidity_min                Float64,
    humidity_max                Float64,
    humidity_avg                Float64,
    excursion_count             UInt32,
    anchor_status               LowCardinality(String),
    ledger_message_id           Nullable(Int64),
    tx_hash                     Nullable(String),
    error_code                  Nullable(String),
    processed_at                DateTime64(3, 'UTC') DEFAULT now64(3)
)
ENGINE = ReplacingMergeTree(processed_at)
PARTITION BY toYYYYMM(window_start)
ORDER BY (batch_id, window_start);
