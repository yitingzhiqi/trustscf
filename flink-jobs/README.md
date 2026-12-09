# flink-jobs (JDK 21)

Stream jobs on the Flink runtime, built separately from the JDK 25 services ([ADR-0003](../docs/adr/0003-flink-jdk21-runtime.md)).
Build setup comes from the T007 spike (`spikes/flink-job`).

| Job / tool | What | Docs |
|---|---|---|
| `IotBatchAnchorJob` (T104) | Kafka telemetry -> per batch x 10-minute event-time window: Merkle root, original file in S3 (SeaweedFS), root anchored through the ledger service, aggregates in ClickHouse | [docs/iot/merkle-batches.md](../docs/iot/merkle-batches.md), [ADR-0012](../docs/adr/0012-iot-batch-merkle-anchoring.md) |
| `VerifyBatchTool` | Recompute one batch window from S3 and compare with the chain (`make iot-batch-verify`) | same |

```bash
make verify-flink JAVA21_HOME=/path/to/jdk-21              # unit tests + MiniCluster, no containers
make test-integration-flink JAVA21_HOME=/path/to/jdk-21    # + IotBatchAnchorIT (Kafka, ClickHouse, SeaweedFS), remote/CI only
```

Versions are the spike's (Flink 2.2.1, Kafka connector 5.1.0-2.2, ClickHouse connector 0.3.0, Jackson 2.22.4) plus
AWS SDK v2 `s3` 2.60.1 with the JDK URLConnection transport only. ClickHouse tables: `src/main/resources/clickhouse/`.
