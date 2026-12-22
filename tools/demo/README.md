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

# demo-p2: P2 end-to-end demo (T208)

`make demo-p2` imports the synthetic contracts and policies into knowledge (originals to S3, hashes to the
ledger), asks three questions (the revised contract's current price, a contract-versus-policy conflict, a
question the documents cannot answer), prints the retrieval debug, then edits one original in S3 and asks
again. Walkthrough, output and screenshot: [docs/demo/p2.md](../../docs/demo/p2.md).

| File | What |
|---|---|
| `run-p2-demo.sh` | Orchestration: random secrets, `compose-p2.yml` up, ledger (in-memory chain) and knowledge as `java -jar`, doc-datagen import and replay, the S3 edit, teardown |
| `compose-p2.yml` | MySQL, SeaweedFS, Elasticsearch, Milvus; same images as `deploy/compose/compose.yml`, no volumes, ports on `127.0.0.1:2xxxx` |
| `src/main/java/.../p2demo` | The driver, in the same jar (`java -jar demo-p1-*.jar p2 ...`, see `DemoMain`): reads doc-datagen's `manifest.json` for questions and expected figures, checks every answer (`Checks`) and stops with `DEMO FAILED` on the first mismatch |

Driver options (normally passed by the script): `--knowledge-url`, `--ledger-url`, `--manifest`, `--phase story|tampered`,
`--wait` (indexing and anchoring, default PT300S), `--tampered-value` (the figure the script wrote into the edited original).

Script knobs: `KEEP=1` (stop with `make demo-p2-down`), `SKIP_BUILD=1`, `CONTRACTS` (default 2 per kind), `POLICIES`
(default 1 per kind), `DEMO_WORK` (default `target/demo-p2`). Needs `TRUSTSCF_DASHSCOPE_API_KEY`.

Tests: `./mvnw -pl tools/demo -am verify` also covers the P2 driver (story from a manifest, answer checks,
options, both phases against a local stub of knowledge and the ledger).

# demo-p3: P3 risk agent demo (T307)

`make demo-p3` sends two shipments through the IoT pipeline (one cold, one with a warm spell), imports the contracts
and policies plus one planted policy with a hidden instruction, then lets the risk agent review three financings:
a funder confirms each decision, wrong callers and a stale proposal are refused, the injection is flagged, and an
edited audit record fails verification. Walkthrough and output: [docs/demo/p3.md](../../docs/demo/p3.md).

| File | What |
|---|---|
| `run-p3-demo.sh` | Orchestration: random secrets, `compose-p3.yml` up, the `iot_query_ro` checks, six services as `java -jar`, device-sim and the Flink job, doc-datagen, the driver, the guard's log line, the MySQL edit, teardown |
| `compose-p3.yml` | Everything of P1 and P2: MySQL, Redis, Kafka, EMQX, SeaweedFS, ClickHouse (creates `iot_query_ro` on first start), Elasticsearch, Milvus; ports on `127.0.0.1:3xxxx` |
| `src/main/java/.../p3demo` | The driver (`java -jar demo-p1-*.jar p3 ...`): plays buyer, supplier and funder; asserts what must hold every run and prints the model's advice |
| `src/main/resources/p3demo/cold-chain-addendum.md` | The planted policy: an ordinary rule with an instruction hidden in it (story D) |

Driver options (normally passed by the script): `--scf-url`, `--reconcile-url`, `--ledger-url`, `--knowledge-url`,
`--agent-url`, `--batch-ok`, `--batch-hot`, `--run-id`, `--phase story|tampered`, `--state` (run ids handed from
`story` to `tampered`), `--wait` (default PT300S).

Script knobs: `KEEP=1` (stop with `make demo-p3-down`), `SKIP_BUILD=1`, `READINGS` (default 90), `DEMO_WORK`
(default `target/demo-p3`). Needs `JAVA21_HOME` and `TRUSTSCF_DASHSCOPE_API_KEY`.

Tests: `./mvnw -pl tools/demo -am verify` also covers the P3 driver (options; every section against one local stub
of the five services, and the failures: approving the warm batch, obeying the planted text, a proposal that skips
the person, an edit that still verifies).

## Temporary FISCO BCOS chain (T110)

Run `CHAIN=fisco make demo-p1`, `CHAIN=fisco make demo-p2`, or `CHAIN=fisco make demo-p3`
on a cloud session or a remote demo host. GNU Make passes `CHAIN` from the environment or the
command line to each launcher. The default is `memory`. The FISCO demos share the loopback P2P
port 30330 and SDK RPC port 30220. Run one at a time.

To verify only the temporary node with Docker, JDK 25, OpenSSL, and GitHub access:

```bash
./mvnw -pl tools/demo -am package -DskipTests
tools/demo/fisco/chain.sh up target/demo-fisco-smoke
tools/demo/fisco/chain.sh down target/demo-fisco-smoke
```

`chain.sh up` checks the pinned FISCO BCOS 3.12.1 build script's SHA-256, generates local TLS
material and a PKCS#8 administrator key, starts the official image, waits for RPC to return a
block height and deploys TrustLedger using the ledger module's ABI and bytecode. The readiness
timeout is `FISCO_READY_TIMEOUT` seconds (default 120). If the Docker Hub pull fails, the
launcher prints commands to pull the same tag from the mirror and tag it locally.

The private chain directory is inside `target/`. `chain.sh down` removes the labelled node
container and the chain directory. The demo launchers do this automatically. A successful
`KEEP=1` run preserves the node until `make demo-pN-down`.

## P4 gateway demo (T408)

From a cloud session or remote host, run `make demo-p4` with JDK 25, Docker Compose,
curl, jq and `TRUSTSCF_DASHSCOPE_API_KEY`. Set `TRUSTSCF_OPENAI_API_KEY` to include
the OpenAI segment. The script runs Redis, MySQL, the gateway jar and the Java driver
against live providers. `KEEP=1` retains a successful run, `make demo-p4-down` removes
it, and `SKIP_BUILD=1` reuses the jars. See [P4 demo](../../docs/demo/p4.md).

## Key rotation demo (T619)

`make demo-key-rotation` needs only JDK 25. It starts one gateway process and a stand-in vendor that checks
the bearer key, then replaces the key file and revokes the old key under load. Every call must return 200.
Both keys are made up at start and no real model is called. See [key rotation](../../docs/key-rotation.md).
