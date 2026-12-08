CREATE EXTENSION IF NOT EXISTS timescaledb;

CREATE TABLE IF NOT EXISTS readings (
    ts          timestamptz      NOT NULL,
    device_id   text             NOT NULL,
    batch_id    text             NOT NULL,
    temperature real,
    humidity    real,
    latitude    double precision,
    longitude   double precision,
    battery     smallint,
    seq         integer
);
-- One chunk per day, matching the ClickHouse daily partition.
SELECT create_hypertable('readings', by_range('ts', INTERVAL '1 day'), if_not_exists => TRUE);
CREATE INDEX IF NOT EXISTS readings_batch_device_ts ON readings (batch_id, device_id, ts DESC);
CREATE INDEX IF NOT EXISTS readings_device_ts ON readings (device_id, ts DESC);

-- Columnstore (compression) layout: segment by device, order by time.
ALTER TABLE readings SET (
    timescaledb.compress,
    timescaledb.compress_segmentby = 'batch_id, device_id',
    timescaledb.compress_orderby = 'ts'
);

CREATE TABLE IF NOT EXISTS readings_small (LIKE readings INCLUDING ALL);
SELECT create_hypertable('readings_small', by_range('ts', INTERVAL '1 day'), if_not_exists => TRUE);
