# Demo environment orchestration (T503)

| File | Purpose |
|---|---|
| `run-demo-env.sh` | Runs existing P1–P4 launchers, inspects health and cleanup, samples resources, and writes reports |
| `test-demo-env.sh` | Tests the shell entry points with temporary fixtures and Docker, curl, Make and Maven stubs |

| Subcommand | Make target | Behavior |
|---|---|---|
| `round` | `make demo-env` | Preflight, shared build, serial KEEP runs, health and secret checks, down, and cleanup verification |
| `check` | `make demo-env-check` | Read-only health table for running demos. Exits nonzero if a check fails or no demo is running |
| `verify-clean` | `make demo-env-verify-clean` | Read-only inventory of demo leftovers, including stopped containers |

| Variable | Default | Behavior |
|---|---|---|
| `DEMOS` | `p1 p2 p3 p4` | Space-separated subset in execution order |
| `CHAIN` | `memory` | Set to `fisco` for temporary FISCO on P1–P3 and to check its health |
| `SKIP_BUILD` | `0` | Set to `1` to reuse jars and each selected Flink demo's classpath |
| `DEMO_ENV_WORK` | `target/demo-env/<UTC timestamp>` | Empty directory for logs, samples, and reports |
| `MIN_MEM_GB` | `10` | Minimum available memory in GiB |
| `MIN_DISK_GB` | `15` | Minimum available disk space for `target/`, in GiB |
| `JAVA_HOME`, `JAVA21_HOME` | Session configuration | JDK 25 for the main reactor and JDK 21 for P1/P3 Flink |
| `MVN`, `MVN_FLAGS` | Repository Maven wrapper, `-B -ntp` | Maven executable and flags for the shared build |
| `TRUSTSCF_DASHSCOPE_API_KEY` | Session configuration | Required for P2–P4 |
| `TRUSTSCF_OPENAI_API_KEY` | Optional | Enables the P4 OpenAI segment |

Run `tools/demo-env/test-demo-env.sh` from any directory. The test uses Linux process state, Bash and jq. It uses Python 3, when available, for the temporary loopback listeners. It uses neither a real Docker daemon nor model credentials.

The [operations guide](../../docs/demo/env.md) describes the full run, manual KEEP workflow, reports, and cleanup.
