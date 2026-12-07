# Flink runtime (JDK 21)

Image and on-demand cluster for Flink jobs. Why Flink runs on JDK 21 while every other service runs on
JDK 25, and how the two are kept apart: [ADR-0003](../../docs/adr/0003-flink-jdk21-runtime.md).

| File | Purpose |
|---|---|
| `Dockerfile` | Multi-stage: Maven on Temurin 21 builds the shaded job jar, `flink:2.2.1-java21` runs it in application mode (`/opt/flink/usrlib`). |
| `compose.flink.yml` | One JobManager + one TaskManager on the remote host, joining the T005 network. Draft until T005 merges. |

## Build

From the repository root, on the remote host or in CI:

```bash
docker build -f deploy/flink/Dockerfile -t trustscf/flink-telemetry:dev .
```

The host in Guangzhou cannot pull from Docker Hub directly. Point both base images at the project's ACR
mirror (synced by the T005 image-sync workflow), for example:

```bash
docker build -f deploy/flink/Dockerfile \
  --build-arg BUILDER_IMAGE=<acr-registry>/trustscf/maven:3.9.11-eclipse-temurin-21 \
  --build-arg FLINK_IMAGE=<acr-registry>/trustscf/flink:2.2.1-java21 \
  -t trustscf/flink-telemetry:dev .
```

Add both tags to the image-sync list: `maven:3.9.11-eclipse-temurin-21`, `flink:2.2.1-java21`.

## Run (remote host only)

1. Kafka and ClickHouse are up (T005). Create the table once:
   `clickhouse-client --database trustscf --multiquery < spikes/flink-job/src/main/resources/clickhouse/iot_telemetry_raw.sql`
2. `.env` holds `KAFKA_BOOTSTRAP_SERVERS`, `CLICKHOUSE_URL`, `CLICKHOUSE_PASSWORD` (never committed).
3. `docker compose --env-file .env -f deploy/flink/compose.flink.yml up -d`
4. Web UI: `ssh -N -L 8081:127.0.0.1:8081 <remote>` and open http://localhost:8081.
5. Stop when done: `docker compose -f deploy/flink/compose.flink.yml down` (the 2 GB host cannot keep it running
   next to the base group).

Memory: JobManager 768 MB + TaskManager 1 GB. On the 2 GB trial host run it only while Kafka/Nacos/EMQX are down,
or on the pay-as-you-go machine planned for heavy components.

## Verified so far

- The runtime image `flink:2.2.1-java21` ships OpenJDK 21.0.13 and contains `flink-connector-base` inside
  `flink-dist` (so the job jar marks it `provided`); the shaded job jar lands in `/opt/flink/usrlib`, owned by
  the `flink` user (uid 9999).
- Not yet: running the cluster against real Kafka and ClickHouse (needs the remote host).
