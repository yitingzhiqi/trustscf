# tools/perf

HTTP baseline tooling (T012). Results and the procedure behind them: `docs/perf/baseline-p0.md`.

| File | Purpose |
|---|---|
| `k6/http-baseline.js` | Reusable k6 script; every knob is an environment variable (header comment lists them). Profiles `smoke` (1 VU, 20 requests) and `steady` (open model, constant arrival rate). |
| `run-docker-baseline.sh` | Starts the target image and k6 on one Docker host, warms the JVM up, runs a series of steady steps, writes `results/<UTC timestamp>/`, then removes every container and network it created. |
| `results/` | Run output, git-ignored. Copy the parts worth keeping into `docs/perf/`. |

## Run the P0 baseline (remote Docker host only, AGENTS.md 5.1)

```bash
# 1. Wherever JDK 25 + Maven work (CI, cloud session): build the jar, then copy it to the host's
#    spikes/version-matrix/vm-web/target/ if the host cannot build it itself.
make perf-jar
# 2. On the Docker host, from the repo root:
make perf-image                          # trustscf/vm-web:perf from deploy/docker/spring-boot-service.Dockerfile
make perf-baseline                       # defaults: 500..5000 req/s, 30 s per step, about 5 minutes
```

Override any parameter on the command line, for example
`RATES="200 400" DURATION=1m APP_CPUSET= K6_CPUSET= make perf-baseline` (empty cpuset = no pinning).

## Reuse in later phases

- Another service: `IMAGE=trustscf/scf-core:dev TARGET_PATH=/api/... EXPECT_BODY= tools/perf/run-docker-baseline.sh`.
- POST endpoints: run the k6 script directly with `METHOD=POST BODY='{"...":"..."}'`.
- Services already deployed (compose, k3s): skip the wrapper and run k6 in the same network, e.g.
  `docker run --rm --network <net> -v $PWD/tools/perf/k6:/scripts:ro -v $PWD/out:/results -e BASE_URL=http://svc:8080 -e RATE=500 grafana/k6:2.4.0 run /scripts/http-baseline.js`.
- PC-2 scenarios that need data setup or several endpoints get their own script next to this one and
  can copy its `handleSummary` so every report shares the same table columns.

## Reading a step

`thresholds = FAIL` means at least one of: error rate >= 1 %, p95 >= 200 ms, p99 >= 500 ms, failed
checks >= 1 %, or k6 could not start more than 1 % of the planned requests (`dropped`). The last one is
the usual sign of saturation: responses slowed down, all VUs were busy, and the offered rate was not
delivered. The highest step that still passes is the sustainable throughput for that setup.

## Run the PC-2 baseline

Use a remote Docker host for baseline runs. A disposable cloud session can run the
smoke check. The host needs Docker with Compose v2, Bash, jq, flock and at
least 3 GiB of available RAM. With a local JDK 25, the runner builds with `./mvnw`.
Otherwise it runs `mvn` directly in the pinned `maven:3.9.11-eclipse-temurin-25-noble`
image and caches dependencies in `target/pc2-maven/repository`. `IMAGE_PREFIX`
also applies to the Maven image.

```bash
make perf-pc2 S=all                   # s1, s2, s3, s4 in sequence
SMOKE=1 make perf-pc2 S=all           # 10/s, 10 s warmup, 30 s steady, one round each
KEEP=1 make perf-pc2 S=s4            # retain the stack for inspection
make perf-pc2-down S=all             # remove PC-2 containers, networks and volumes
```

`SKIP_BUILD=1` reuses the selected `trustscf/<service>:pc2` service images and the
tool jars in the relevant modules' `target/` directories. `IMAGE_PREFIX` prefixes
external image names (for example `mirror.gcr.io/`). Existing image tags are reused.
Default app and driver CPU sets are `APP_CPUSET=0-2` and `K6_CPUSET=3`. Supply
sets supported by the host or pass an empty value to disable that binding.
`PRE_VUS`, `MAX_VUS` and `SETUP_VUS` tune driver resources. With `S=all KEEP=1`
the runner stops each retained stack before starting the next.

Results go in `tools/perf/pc2/results/<UTC timestamp>/<scenario>/`. Each round has a
JSON summary, a Markdown row, environment and JVM settings, container resource
samples and GC logs. The scenario's `summary.md` gives the median and verdict. The JSON `pc2` section contains the
official workload metrics. The raw k6 metrics also include driver control traffic.
See `docs/perf/pc2-baseline.md` for the full workload and reporting rules.

Each S1 round keeps `emqx-metrics-before.txt` (after warmup, before the steady
simulator) and `emqx-metrics-after.txt` (after the existing 30-second wait and Kafka
probe). The `emqx_dropped_queue_full` count in the JSON, round row and summary
is the delta of EMQX's `delivery.dropped.queue_full` counter across those snapshots.
The pinned EMQX image exposes that counter through `emqx ctl broker metrics`.
It can exit with status 1 after printing the counters. The runner checks the
counter in stdout to determine whether the snapshot is valid.
A missing, invalid or decreasing counter produces `n/a` and fails the round.
`iot-ingest-metrics.txt` holds the `iot_ingest_*` Prometheus series captured after
the probe. These service metrics are cumulative since startup.

To check the S1 reporting path without starting the workload or using `SMOKE=1`,
run the test with sample EMQX CLI snapshots. It checks the delta and the failing
round for a missing or reset counter.

```bash
./mvnw -pl tools/perf/pc2-tools -am test \
  -Dtest=Pc2Test#s1ReportsQueueFullDeltaAndFailsWhenTheCounterIsUnavailable \
  -Dsurefire.failIfNoSpecifiedTests=false
```
