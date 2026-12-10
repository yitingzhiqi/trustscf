# demo-p1: P1 end-to-end demo (T109)

`make demo-p1` runs the whole P1 story with throwaway dependencies and prints every step with its ledger
transaction. The walkthrough, output and screenshot are in [docs/demo/p1.md](../../docs/demo/p1.md).

| File | What |
|---|---|
| `run-p1-demo.sh` | Orchestration: random secrets, `compose.yml` up, Kafka topic and ClickHouse tables, services as `java -jar` per phase, the IoT part (device-sim, Flink job, batch verifier), the S3 tampering, teardown |
| `compose.yml` | MySQL, Redis, Kafka, EMQX, SeaweedFS, ClickHouse; same images as `deploy/compose/compose.yml`, no volumes, ports on `127.0.0.1:1xxxx` |
| `src/main/java/.../p1demo` | The driver (`demo-p1` jar): plays buyer, supplier, financier and operator against scf-core, reconcile and ledger |

Driver options (normally passed by the script): `--scf-url`, `--reconcile-url`, `--ledger-url`, `--batch`,
`--run-id` (prefix of every Idempotency-Key; the same id replays the same run), `--iot-env`, `--ledger-wait`.
The operator token comes from `TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN` in the environment, never from an argument.

Script knobs: `KEEP=1` (leave everything running; stop with `make demo-p1-down`), `SKIP_BUILD=1`,
`DEVICES` (default 3; all devices ride in shipment batch `BATCH-00000`), `READINGS` (default 90, one per second; keep it above 70 so a 1-minute window
closes), `DEMO_WORK` (logs and state, default `target/demo-p1`).

Tests: `./mvnw -pl tools/demo -am verify` (configuration, request building, document chain, tampering,
error handling against a local HTTP stub). The full run is the integration check; it needs Docker and is not
part of `make verify`.
