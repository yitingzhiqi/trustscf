CREATE DATABASE IF NOT EXISTS iot;

-- Sorting key follows the main access path: a batch, then its devices, then time.
-- Daily partitions make retention (DROP PARTITION) cheap.
CREATE TABLE IF NOT EXISTS iot.readings
(
    ts          DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    device_id   LowCardinality(String),
    batch_id    LowCardinality(String),
    temperature Float32 CODEC(Gorilla, ZSTD(1)),
    humidity    Float32 CODEC(Gorilla, ZSTD(1)),
    latitude    Float64 CODEC(Gorilla, ZSTD(1)),
    longitude   Float64 CODEC(Gorilla, ZSTD(1)),
    battery     UInt8,
    seq         UInt32 CODEC(Delta, ZSTD(1))
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(ts)
ORDER BY (batch_id, device_id, ts);

CREATE TABLE IF NOT EXISTS iot.readings_small AS iot.readings;
