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
