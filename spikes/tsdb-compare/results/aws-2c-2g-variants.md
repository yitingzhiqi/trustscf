# T008 benchmark results

- Label: `aws-2c-2g`; limits: 2 vCPU, 2g; rows: 11,520,000
- clickhouse: `26.8.58.3`, run at 2026-12-08T15:47:27+00:00
- clickhouse: `26.8.58.3`, run at 2026-12-08T15:48:42+00:00
- clickhouse: `26.8.58.3`, run at 2026-12-08T15:49:57+00:00
- clickhouse: `26.8.58.3`, run at 2026-12-08T15:51:12+00:00
- clickhouse: `26.8.58.3`, run at 2026-12-08T15:52:23+00:00
- timescale: `PostgreSQL 17.12 / TimescaleDB 2.32.2`, run at 2026-12-08T15:53:34+00:00

| Metric | clickhouse (baseline-rerun) | clickhouse (threads) | clickhouse (threads4) | clickhouse (lz4) | clickhouse (lz4-skipidx) | timescale (parallel) | timescale (parallel-compressed) |
|---|---|---|---|---|---|---|---|
| Idle memory after start | 82 MiB | 90 MiB | 89 MiB | 89 MiB | 90 MiB | 65 MiB | 65 MiB |
| Bulk load (single stream) | 14.5 s, 793,020 rows/s | 14.8 s, 779,952 rows/s | 14.6 s, 789,166 rows/s | 13.1 s, 876,499 rows/s | 13.1 s, 876,091 rows/s | 139.2 s, 82,767 rows/s | - |
| Peak memory during bulk load | 325 MiB | 331 MiB | 345 MiB | 326 MiB | 325 MiB | 634 MiB | - |
| Small batches (200 x 1000 rows) | 12.3 s, 16,196 rows/s | 12.4 s, 16,176 rows/s | 12.3 s, 16,209 rows/s | 12.4 s, 16,194 rows/s | 12.3 s, 16,210 rows/s | 4.8 s, 41,938 rows/s | - |
| On-disk size | 190 MiB | 190 MiB | 190 MiB | 262 MiB | 262 MiB | 2,851 MiB | 215 MiB |
| Q1 warm median (first) | 17.0 ms (17.0) | 17.0 ms (23.0) | 16.0 ms (18.0) | 14.0 ms (16.0) | 14.0 ms (15.0) | 53.7 ms (673.7) | 18.5 ms (18.7) |
| Q2 warm median (first) | 294.0 ms (346.0) | 296.0 ms (348.0) | 298.0 ms (350.0) | 164.0 ms (169.0) | 166.0 ms (178.0) | 1,688.9 ms (5,425.2) | 139.8 ms (140.3) |
| Q3 warm median (first) | 185.0 ms (189.0) | 178.0 ms (178.0) | 189.0 ms (187.0) | 89.0 ms (87.0) | 86.0 ms (85.0) | 25.3 ms (61.2) | 126.3 ms (128.7) |
| Q4 warm median (first) | 6.0 ms (10.0) | 6.0 ms (10.0) | 6.0 ms (10.0) | 5.0 ms (11.0) | 8.0 ms (14.0) | 7.7 ms (14.7) | 9.1 ms (10.0) |
| Q5 warm median (first) | 476.0 ms (469.0) | 474.0 ms (439.0) | 462.0 ms (460.0) | 269.0 ms (272.0) | 267.0 ms (273.0) | 1,492.3 ms (1,460.0) | 301.9 ms (299.7) |
| Peak memory during queries | 148 MiB | 153 MiB | 154 MiB | 158 MiB | 158 MiB | 965 MiB | 666 MiB |

Query result row counts (must match across engines):

- Q1 One batch: hourly avg/min/max temperature per device: clickhouse (baseline-rerun)=960, clickhouse (threads)=960, clickhouse (threads4)=960, clickhouse (lz4)=960, clickhouse (lz4-skipidx)=960, timescale (parallel)=960, timescale (parallel-compressed)=960
- Q2 All data: top 10 batches by over-temperature (>8 C) readings: clickhouse (baseline-rerun)=10, clickhouse (threads)=10, clickhouse (threads4)=10, clickhouse (lz4)=10, clickhouse (lz4-skipidx)=10, timescale (parallel)=10, timescale (parallel-compressed)=10
- Q3 Last hour: latest reading per device: clickhouse (baseline-rerun)=2000, clickhouse (threads)=2000, clickhouse (threads4)=2000, clickhouse (lz4)=2000, clickhouse (lz4-skipidx)=2000, timescale (parallel)=2000, timescale (parallel-compressed)=2000
- Q4 One device: raw readings over 6 hours: clickhouse (baseline-rerun)=720, clickhouse (threads)=720, clickhouse (threads4)=720, clickhouse (lz4)=720, clickhouse (lz4-skipidx)=720, timescale (parallel)=720, timescale (parallel-compressed)=720
- Q5 All data: 5-minute downsample of the whole fleet: clickhouse (baseline-rerun)=576, clickhouse (threads)=576, clickhouse (threads4)=576, clickhouse (lz4)=576, clickhouse (lz4-skipidx)=576, timescale (parallel)=576, timescale (parallel-compressed)=576

Notes:

- Run 2 baseline; produced as variant "" and renamed here so run 1 stays intact.
