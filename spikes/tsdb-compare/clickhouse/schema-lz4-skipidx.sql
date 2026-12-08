CREATE DATABASE IF NOT EXISTS iot;

-- Variant "lz4-skipidx": schema-lz4.sql plus a minmax skip index on ts, so time
-- filters that are not a prefix of the sorting key (Q3) can skip granules.
-- Sorting key follows the main access path: a batch, then its devices, then time.
-- Daily partitions make retention (DROP PARTITION) cheap.
CREATE TABLE IF NOT EXISTS iot.readings
(
    ts          DateTime64(3, 'UTC'),
    device_id   LowCardinality(String),
    batch_id    LowCardinality(String),
    temperature Float32,
    humidity    Float32,
    latitude    Float64,
    longitude   Float64,
    battery     UInt8,
    seq         UInt32,
    INDEX ts_minmax ts TYPE minmax GRANULARITY 1
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(ts)
ORDER BY (batch_id, device_id, ts);

CREATE TABLE IF NOT EXISTS iot.readings_small AS iot.readings;
