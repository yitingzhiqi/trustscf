# T008 benchmark results

- Label: `aws-2c-2g`; limits: 2 vCPU, 2g; rows: 11,520,000
- clickhouse: `26.8.58.3`, run at 2026-12-08T15:24:13+00:00
- timescale: `PostgreSQL 17.12 / TimescaleDB 2.32.2`, run at 2026-12-08T15:18:00+00:00

| Metric | clickhouse | timescale | timescale (compressed) |
|---|---|---|---|
| Idle memory after start | 89 MiB | 88 MiB | 88 MiB |
| Bulk load (single stream) | 14.5 s, 792,796 rows/s | 139.1 s, 82,826 rows/s | - |
| Peak memory during bulk load | 347 MiB | 804 MiB | - |
| Small batches (200 x 1000 rows) | 12.4 s, 16,106 rows/s | 4.4 s, 45,233 rows/s | - |
| On-disk size | 190 MiB | 2,851 MiB | 215 MiB |
| Q1 warm median (first) | 16.0 ms (17.0) | 53.7 ms (204.4) | 18.6 ms (19.1) |
| Q2 warm median (first) | 301.0 ms (348.0) | 1,622.0 ms (2,941.3) | 133.8 ms (133.5) |
| Q3 warm median (first) | 193.0 ms (199.0) | 25.7 ms (55.5) | 127.4 ms (130.9) |
| Q4 warm median (first) | 6.0 ms (11.0) | 8.1 ms (14.1) | 9.4 ms (10.8) |
| Q5 warm median (first) | 462.0 ms (454.0) | 1,483.6 ms (1,461.9) | 293.2 ms (334.7) |
| Peak memory during queries | 181 MiB | 818 MiB | 613 MiB |

Query result row counts (must match across engines):

- Q1 One batch: hourly avg/min/max temperature per device: clickhouse=960, timescale=960, timescale (compressed)=960
- Q2 All data: top 10 batches by over-temperature (>8 C) readings: clickhouse=10, timescale=10, timescale (compressed)=10
- Q3 Last hour: latest reading per device: clickhouse=2000, timescale=2000, timescale (compressed)=2000
- Q4 One device: raw readings over 6 hours: clickhouse=720, timescale=720, timescale (compressed)=720
- Q5 All data: 5-minute downsample of the whole fleet: clickhouse=576, timescale=576, timescale (compressed)=576
