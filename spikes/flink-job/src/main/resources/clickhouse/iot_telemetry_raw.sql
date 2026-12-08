-- Raw cold-chain readings written by the T007 Flink spike. Synthetic data only.
-- ReplacingMergeTree + ORDER BY (device_id, event_id) makes re-delivered rows collapse on merge, so the
-- at-least-once sink stays idempotent. Query with FINAL (or GROUP BY event_id) for exact counts.
CREATE TABLE IF NOT EXISTS iot_telemetry_raw
(
    event_id      String,
    device_id     LowCardinality(String),
    batch_id      String,
    event_time    DateTime64(3, 'UTC'),
    temperature_c Float64,
    humidity_pct  Float64,
    ingested_at   DateTime64(3, 'UTC') DEFAULT now64(3)
)
ENGINE = ReplacingMergeTree(ingested_at)
PARTITION BY toYYYYMM(event_time)
ORDER BY (device_id, event_id);
