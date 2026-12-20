# iot-ingest

The service accepts signed MQTT 5 telemetry from EMQX at QoS 1. It verifies the
signature over the original bytes, uses Redis to claim the environment and
event ID, then waits for Kafka to confirm the write. Rejected and duplicate
readings are acknowledged. An in-progress claim or a failed write is retried
in the same lane. Kafka records are keyed by device ID.

## Read-only query API

Both endpoints are GET only. gateway-edge forwards `/api/iot/batches/**` for GET and nothing else (T602,
ADR-0010), so device key registration stays internal.

| Endpoint | Answer |
| --- | --- |
| `GET /api/iot/batches/{batchId}/windows` | Aggregated, anchored windows of a batch from ClickHouse (T302). Needs `TRUSTSCF_IOT_QUERY_CLICKHOUSE_URL`. |
| `GET /api/iot/batches/{batchId}/windows/{window}/verification` | Recomputes the window's Merkle root from its original in S3 and compares it with the ledger (T602): `MATCH`, `MISMATCH`, `NOT_ANCHORED` or `OBJECT_MISSING`. Also needs `TRUSTSCF_IOT_VERIFY_LEDGER_URL` and `S3_ENDPOINT`, `S3_ACCESS_KEY`, `S3_SECRET_KEY` (optionally `S3_REGION`, `S3_BUCKET`). See [docs/iot/merkle-batches.md](../../docs/iot/merkle-batches.md#51-经-api-校验t602). |

Without these settings ingestion works as before and the query answers 503. Give iot-ingest an S3 key that
can only read the IoT bucket.

## MQTT concurrency

| Spring property | Default | Valid values |
| --- | --- | --- |
| `trustscf.iot.mqtt.workers` | `8` | `1` to `64` |
| `trustscf.iot.mqtt.lane-capacity` | `256` | Positive integer |

Set the properties through Spring configuration, or use the environment
variables `TRUSTSCF_IOT_MQTT_WORKERS` and `TRUSTSCF_IOT_MQTT_LANECAPACITY`.
The receiver selects a lane with `floorMod(deviceId.hashCode(), workers)` using
the device ID from the MQTT topic. A full lane blocks the receiver. Each lane
handles messages in receive order, including retries. One worker gives serial
processing across devices.

On shutdown the receiver and lanes stop, with a shared 10-second join budget.
Messages without a wire PUBACK are eligible for broker redelivery. Keep the same
MQTT client ID across restarts to resume the persistent session. See
[ADR-0030](../../docs/adr/0030-iot-ingest-device-lanes.md).

## Metrics

Prometheus exposes these Micrometer meters through `/actuator/prometheus`.

| Meter | Labels | Measurement |
| --- | --- | --- |
| `iot.ingest.stage.duration` | `stage` | Time in key lookup, signature verification, parsing, claim, publish through Kafka confirmation, and claim completion. Stage values are `key`, `verify`, `parse`, `claim`, `publish`, and `complete`. |
| `iot.ingest.handle.duration` | | Time from receiving a message until the application call to `acknowledge()` returns, including queueing and retries. The client's wait to send PUBACKs in order is excluded. |
| `iot.ingest.lane.queue` | `lane` | Queued messages waiting for a worker, sampled per lane. |

The timers expose p50 and p99. Prometheus uses underscore-separated names and
reports timers in seconds. [PC-2 S1 collection steps](../../tools/perf/README.md)
