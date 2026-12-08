# flink-job spike (T007)

Minimal Flink job on a separate JDK 21 runtime: Kafka topic `iot.telemetry.raw` (JSON) → parse and validate →
ClickHouse table `iot_telemetry_raw`. No business logic. Why a separate runtime: [ADR-0003](../../docs/adr/0003-flink-jdk21-runtime.md).
Real jobs go to `flink-jobs/` in P1 and reuse this build setup.

| Version | |
|---|---|
| JDK | 21 (enforcer rejects anything else) |
| Flink | 2.2.1 (`flink:2.2.1-java21` image) |
| Kafka connector | `flink-connector-kafka` 5.1.0-2.2 (kafka-clients 4.2.0) |
| ClickHouse connector | official `com.clickhouse.flink:flink-connector-clickhouse-2.0.0` 0.3.0 (`all` classifier) |
| Jackson | 2.22.4 (same line as the Kafka connector), shaded and relocated |

## Build and test

```bash
make verify-flink JAVA21_HOME=/path/to/jdk-21              # unit tests + MiniCluster, no containers
make test-integration-flink JAVA21_HOME=/path/to/jdk-21    # + KafkaToClickHouseIT, remote/CI only
```

| Test | Covers |
|---|---|
| `TelemetryParserTest` | valid reading, boundaries, malformed JSON, wrong types, out-of-range values, ids that could break downstream formats |
| `ClickHouseRowFormatterTest` | exact `JSONEachRow` line, UTC millisecond timestamp |
| `JobConfigTest` | defaults, fail-fast on missing settings, password never in `toString`, sink builds offline |
| `PipelineMiniClusterTest` | the real pipeline on Flink's in-process MiniCluster on JDK 21; invalid records dropped |
| `KafkaToClickHouseIT` | **acceptance** (passed 2026-12-08): 100 readings + 1 re-delivered + 1 poisoned record through real Kafka 4.1 and ClickHouse 25.8; exactly 100 rows after `FINAL` |

## Delivery semantics

At-least-once end to end: offsets are committed on checkpoints, and the async ClickHouse sink can repeat a batch
after a failure. The table is a `ReplacingMergeTree` ordered by `(device_id, event_id)`, so repeated rows collapse
on merge; queries that need exact counts use `FINAL`. That is the idempotency AGENTS.md requires for consumers.

## Findings worth knowing

- The ClickHouse sink pings the server when it is built (`setVerifyConnectivity`, default on). Good for production
  (a wrong password fails at submission); unit tests turn it off.
- `flink-connector-base` is inside `flink-dist` in the image, so it is `provided`; shading it would duplicate classes.
- The Kafka connector brings Jackson 2.22.4 while Flink 2.2.1 itself uses 2.18.2 (shaded inside Flink). The job
  imports `jackson-bom` 2.22.4 so core and databind match; `requireUpperBoundDeps` catches future drift.
- `OffsetResetStrategy` is deprecated in kafka-clients 4.x but still the type the connector API takes.
- Flink 2.x logs through SLF4J 1.7 and `log4j-slf4j-impl`, not SLF4J 2.
- Log4j: the test classpath uses log4j-core 2.25.6 (>= 2.25.4, CVE-2026-34477 / GHSA-6hg6-v5c8-fphq). The runtime
  image `flink:2.2.1-java21` ships its own `/opt/flink/lib/log4j-core-2.24.3.jar` (checked 2026-12-08), which is in the
  affected range. The advisory only affects SMTP, Socket and Syslog appenders configured with a nested `<Ssl>` element;
  the image uses console/file appenders only, so the job is not exposed. Revisit when Flink ships a patched image, or
  before adding a TLS log appender.
- Flink 2.2.1 pins `commons-compress` 1.26.0 without its `commons-codec` dependency. Testcontainers needs both to copy
  files into containers, so the tests add `commons-codec` with test scope (`NoClassDefFoundError: org/apache/commons/codec/Charsets`
  otherwise).
