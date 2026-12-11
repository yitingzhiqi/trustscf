# Flink runtime (JDK 21)

Image and on-demand cluster for the Flink jobs in `flink-jobs/` (T104; the T007 spike was the first job). Why Flink runs on JDK 21 while every other service runs on
JDK 25, and how the two are kept apart: [ADR-0003](../../docs/adr/0003-flink-jdk21-runtime.md).

| File | Purpose |
|---|---|
| `Dockerfile` | Multi-stage: Maven on Temurin 21 builds the shaded job jar, `flink:2.2.1-java21` runs it in application mode (`/opt/flink/usrlib`). |
| `compose.flink.yml` | One JobManager + one TaskManager on the remote host, joining the T005 network. Draft until T005 merges. |

## Build

From the repository root, on the remote host or in CI:

```bash
docker build -f deploy/flink/Dockerfile -t trustscf/flink-jobs:dev .
```

Base images come from Docker Hub (the AWS host `dev-aws` pulls it directly). Where Docker Hub is not reachable,
override both build args with a registry mirror:

```bash
docker build -f deploy/flink/Dockerfile \
  --build-arg BUILDER_IMAGE=<mirror>/maven:3.9.11-eclipse-temurin-21 \
  --build-arg FLINK_IMAGE=<mirror>/flink:2.2.1-java21 \
  -t trustscf/flink-jobs:dev .
```

## Run (remote host only)

1. Kafka, SeaweedFS, ClickHouse and the ledger service are up (T005, T102). Create the tables once:
   `clickhouse-client --database trustscf --multiquery < flink-jobs/src/main/resources/clickhouse/iot_telemetry_raw.sql`
   and the same for `iot_batch_anchor.sql`.
2. `.env` holds `KAFKA_BOOTSTRAP_SERVERS`, `CLICKHOUSE_URL`, `CLICKHOUSE_PASSWORD`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`,
   `TRUSTSCF_LEDGER_URL` (never committed). The job is described in [docs/iot/merkle-batches.md](../../docs/iot/merkle-batches.md).
3. `docker compose --env-file .env -f deploy/flink/compose.flink.yml up -d`
4. Web UI: `ssh -N -L 8081:127.0.0.1:8081 <remote>` and open http://localhost:8081.
5. Stop when done. The T104 job keeps window state, so stop it **with a savepoint** first, otherwise readings of
   windows that have not fired yet never reach a Merkle batch (docs/iot/merkle-batches.md section 4):
   `docker compose -f deploy/flink/compose.flink.yml exec jobmanager flink stop --savepointPath /opt/flink/checkpoints/savepoints <jobId>`,
   and start again with `--fromSavepoint <path>` appended to the jobmanager command. Then
   `docker compose -f deploy/flink/compose.flink.yml down` (the 4 GB `dev-aws` host cannot keep it
   running next to the base group).

Memory: JobManager 768 MB + TaskManager 1 GB. The base group on `dev-aws` (4 GB) is capped at about 2.6 GB, so run
Flink only while part of the base group (for example Nacos and EMQX) is stopped, or on a separate machine.

## Verified so far

- The runtime image `flink:2.2.1-java21` ships OpenJDK 21.0.13 and contains `flink-connector-base` inside
  `flink-dist` (so the job jar marks it `provided`); the shaded job jar lands in `/opt/flink/usrlib`, owned by
  the `flink` user (uid 9999).
- 2026-12-08, stop and recovery with this compose file against the T005 Kafka (4.3.2) and ClickHouse (26.8.59.11)
  services, run in a cloud sandbox (user decision; same images and compose files as the remote host):
  - Found and fixed: the `flink-checkpoints` volume was created root-owned, so the `flink` user could not write
    checkpoints and the job never started. The image now creates `/opt/flink/checkpoints` owned by `flink`, and a
    new named volume copies that ownership.
  - TaskManager killed mid-stream (3,000 events at 100/s): after it came back the JobManager logged
    `Restoring job ... from Checkpoint 7 ... chk-7` and the job kept running.
  - Whole cluster stopped, 1,000 new events plus 200 re-sent old ones produced while it was down, cluster started:
    this is a new job (no HA), so it logs `No checkpoint found during restore` and resumes from the Kafka offsets
    committed by the last checkpoint. Result: consumer lag 0 on all 3 partitions (4,200 messages),
    4,200 raw rows, 4,000 unique `event_id`, `FINAL` count 4,000, ids 0 to 3,999: nothing lost, duplicates only
    from the re-sent events and collapsed by `ReplacingMergeTree`.
  - Consequence: a full restart keeps no operator state. This job is stateless, so that is fine; a stateful job
    (P1 windows) needs JobManager HA or a stop-with-savepoint and `--fromSavepoint` restart.
- `docker kill` does not trigger `restart: unless-stopped` (Docker treats it as a manual stop); a crash or OOM kill
  does.


### Upgrading the IoT job to T113

T113 changes the `TelemetryRecord` serializer schema and introduces new window trigger state. Compatibility
with a pre-T113 savepoint is unverified. Stop the old job with a savepoint and retain it, together with the
old job artifact, for rollback. If a restore with the new artifact fails, start T113 without that savepoint
using a fresh Kafka consumer group and replay the retained topic from its earliest available offsets
(the job falls back to earliest when the group has no committed offsets). Check that Kafka retention covers the unfinished
windows before switching. A restart from committed offsets alone can omit the old job's buffered readings.

Replaying completed windows uses the existing S3 and ledger idempotency checks. If replay computes different
bytes for an existing window, the job records `OBJECT_CONFLICT` and preserves the existing original and root.
This development job has no production restore requirement for pre-T113 state.
