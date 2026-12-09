#!/usr/bin/env python3
"""T008 benchmark runner: ClickHouse vs TimescaleDB on the same synthetic IoT data.

Runs against the Docker engine selected by DOCKER_CONTEXT / DOCKER_HOST, which
must be the remote dependency host (see AGENTS.md 5.1). Only the Python
standard library is used.

Usage:
    python3 bench.py run --engine clickhouse --data-dir /srv/tsdb-data --label aliyun-2c2g
    python3 bench.py run --engine timescale  --data-dir /srv/tsdb-data --label aliyun-2c2g
    python3 bench.py report results/*-aliyun-2c2g.json > results/aliyun-2c2g.md

The data directory must contain readings.csv produced by
tools/iot-datagen/gen_iot_readings.py; it is mounted read-only at /data.
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
CSV_NAME = "readings.csv"

# Each query exists in both dialects and must return the same number of rows;
# the runner records that count so the two engines can be cross-checked.
QUERIES = [
    {
        "id": "Q1",
        "title": "One batch: hourly avg/min/max temperature per device",
        "clickhouse": """
            SELECT device_id, toStartOfHour(ts) AS h,
                   avg(temperature), min(temperature), max(temperature)
            FROM iot.readings WHERE batch_id = 'BATCH-00042'
            GROUP BY device_id, h ORDER BY device_id, h""",
        "timescale": """
            SELECT device_id, time_bucket('1 hour', ts) AS h,
                   avg(temperature), min(temperature), max(temperature)
            FROM readings WHERE batch_id = 'BATCH-00042'
            GROUP BY device_id, h ORDER BY device_id, h""",
    },
    {
        "id": "Q2",
        "title": "All data: top 10 batches by over-temperature (>8 C) readings",
        "clickhouse": """
            SELECT batch_id, countIf(temperature > 8) AS over, count() AS total
            FROM iot.readings GROUP BY batch_id ORDER BY over DESC, batch_id LIMIT 10""",
        "timescale": """
            SELECT batch_id, count(*) FILTER (WHERE temperature > 8) AS over, count(*) AS total
            FROM readings GROUP BY batch_id ORDER BY over DESC, batch_id LIMIT 10""",
    },
    {
        "id": "Q3",
        "title": "Last hour: latest reading per device",
        "clickhouse": """
            SELECT device_id, argMax(temperature, ts), max(ts)
            FROM iot.readings WHERE ts >= '2026-11-02 23:00:00'
            GROUP BY device_id ORDER BY device_id""",
        "timescale": """
            SELECT DISTINCT ON (device_id) device_id, temperature, ts
            FROM readings WHERE ts >= '2026-11-02 23:00:00+00'
            ORDER BY device_id, ts DESC""",
    },
    {
        "id": "Q4",
        "title": "One device: raw readings over 6 hours",
        "clickhouse": """
            SELECT * FROM iot.readings
            WHERE device_id = 'DEV-000777'
              AND ts >= '2026-11-02 06:00:00' AND ts < '2026-11-02 12:00:00'
            ORDER BY ts""",
        "timescale": """
            SELECT * FROM readings
            WHERE device_id = 'DEV-000777'
              AND ts >= '2026-11-02 06:00:00+00' AND ts < '2026-11-02 12:00:00+00'
            ORDER BY ts""",
    },
    {
        "id": "Q5",
        "title": "All data: 5-minute downsample of the whole fleet",
        "clickhouse": """
            SELECT toStartOfFiveMinutes(ts) AS b, avg(temperature), max(temperature), count()
            FROM iot.readings GROUP BY b ORDER BY b""",
        "timescale": """
            SELECT time_bucket('5 minutes', ts) AS b, avg(temperature), max(temperature), count(*)
            FROM readings GROUP BY b ORDER BY b""",
    },
]

# Variants change one thing at a time against the baseline so each effect can be read on its own.
# ClickHouse: (users.d profile file, schema file). TimescaleDB: settings applied with ALTER SYSTEM.
VARIANTS = {
    "clickhouse": {
        "": ("low-memory.xml", "schema.sql"),                 # baseline: max_threads=2, ZSTD codecs
        "threads": ("threads-auto.xml", "schema.sql"),        # thread and memory caps removed
        "threads4": ("threads-4.xml", "schema.sql"),          # oversubscribe: 4 threads on 2 vCPU
        "lz4": ("threads-auto.xml", "schema-lz4.sql"),        # + default LZ4 instead of Gorilla/Delta+ZSTD
        "lz4-skipidx": ("threads-auto.xml", "schema-lz4-skipidx.sql"),  # + minmax skip index on ts
    },
    "timescale": {
        "": {},
        "parallel": {"max_parallel_workers_per_gather": "2"},
    },
}

SMALL_BATCH_ROWS = 1000
SMALL_BATCH_COUNT = 200


# ---------------------------------------------------------------- pure helpers

_UNITS = {"b": 1, "kib": 1024, "mib": 1024 ** 2, "gib": 1024 ** 3,
          "kb": 1000, "mb": 1000 ** 2, "gb": 1000 ** 3}


def parse_mem(text: str) -> int:
    """Parse the used part of `docker stats` MemUsage, e.g. '123.4MiB / 2GiB'."""
    used = text.split("/")[0].strip()
    m = re.fullmatch(r"([\d.]+)\s*([A-Za-z]+)", used)
    if not m:
        raise ValueError(f"unrecognised memory value: {text!r}")
    unit = m.group(2).lower()
    if unit not in _UNITS:
        raise ValueError(f"unrecognised memory unit: {text!r}")
    return int(float(m.group(1)) * _UNITS[unit])


def parse_clickhouse_time(stderr: str) -> float:
    """clickhouse-client --time prints elapsed seconds as the last number on stderr."""
    nums = re.findall(r"^\s*(\d+\.\d+)\s*$", stderr, re.M)
    if not nums:
        raise ValueError(f"no timing in clickhouse output: {stderr!r}")
    return float(nums[-1]) * 1000.0


def parse_psql_time(output: str) -> float:
    """psql \\timing prints 'Time: 12.345 ms' (or with a trailing '(00:01.234)')."""
    nums = re.findall(r"Time: ([\d.]+) ms", output)
    if not nums:
        raise ValueError(f"no timing in psql output: {output!r}")
    return float(nums[-1])


def sql_literal(value: str) -> str:
    return "'" + value.replace("'", "''") + "'"


def csv_row_to_values(line: str) -> str:
    ts, dev, batch, temp, hum, lat, lon, bat, seq = line.rstrip("\n").split(",")
    return (f"({sql_literal(ts)},{sql_literal(dev)},{sql_literal(batch)},"
            f"{float(temp)},{float(hum)},{float(lat)},{float(lon)},{int(bat)},{int(seq)})")


def small_batch_sql(csv_path: Path, table: str, rows_per_batch: int, batches: int,
                    prefix: str = "") -> tuple[str, int]:
    """Build one INSERT statement per batch from the first rows of the CSV."""
    parts = [prefix] if prefix else []
    total = 0
    with csv_path.open(encoding="utf-8") as f:
        for _ in range(batches):
            values = []
            for _ in range(rows_per_batch):
                line = f.readline()
                if not line:
                    break
                values.append(csv_row_to_values(line))
            if not values:
                break
            total += len(values)
            parts.append(f"INSERT INTO {table} VALUES {','.join(values)};")
    return "\n".join(parts) + "\n", total


def summarise(samples_ms: list[float]) -> dict:
    """First run is reported separately; the rest are warm runs."""
    if not samples_ms:
        raise ValueError("no samples")
    warm = samples_ms[1:] or samples_ms
    return {"first_ms": round(samples_ms[0], 1),
            "warm_median_ms": round(statistics.median(warm), 1),
            "warm_min_ms": round(min(warm), 1),
            "warm_max_ms": round(max(warm), 1),
            "runs": len(samples_ms)}


def mib(n: int | None) -> str:
    return "-" if n is None else f"{n / 1024 ** 2:,.0f} MiB"


def render_report(results: list[dict]) -> str:
    """Render a side-by-side Markdown report from one or more result files."""
    if not results:
        raise ValueError("no results")
    invalid = [f"{r.get('engine')}{'-' + r['variant'] if r.get('variant') else ''}-{r.get('label')}"
               f" ({r.get('invalid_reason', 'run did not finish')})"
               for r in results if r.get("valid") is not True]
    if invalid:
        raise ValueError("invalid samples cannot be compared: " + "; ".join(invalid))
    # Same data, same limits (ADR-004): the header below speaks for every column.
    for key, what in (("env", "resource limits"), ("rows", "row counts")):
        values = {json.dumps(r.get(key), sort_keys=True) for r in results}
        if len(values) > 1:
            raise ValueError(f"samples differ in {what}: " + ", ".join(sorted(values)))
    cols = [r["engine"] + (f" ({r['variant']})" if r.get("variant") else "") for r in results]
    out = ["# T008 benchmark results", ""]
    env = results[0]["env"]
    out.append(f"- Label: `{results[0]['label']}`; limits: {env['cpus']} vCPU, {env['mem']}; "
               f"rows: {results[0]['rows']:,}")
    seen = set()
    for r in results:
        line = f"- {r['engine']}: `{r['version']}`, run at {r['started_at']}"
        if line not in seen:  # the compressed variant repeats its row-store run's header
            seen.add(line)
            out.append(line)
    out += ["", "| Metric | " + " | ".join(cols) + " |", "|---" * (len(cols) + 1) + "|"]

    def row(name, fn):
        out.append(f"| {name} | " + " | ".join(fn(r) for r in results) + " |")

    row("Idle memory after start", lambda r: mib(r.get("idle_mem_bytes")))
    row("Bulk load (single stream)", lambda r: f"{r['bulk_load']['seconds']:.1f} s, "
        f"{r['bulk_load']['rows_per_s']:,.0f} rows/s" if r.get("bulk_load") else "-")
    row("Peak memory during bulk load", lambda r: mib(r.get("bulk_load", {}).get("peak_mem_bytes")))
    row(f"Small batches ({SMALL_BATCH_COUNT} x {SMALL_BATCH_ROWS} rows)",
        lambda r: f"{r['small_batch']['seconds']:.1f} s, {r['small_batch']['rows_per_s']:,.0f} rows/s"
        if r.get("small_batch") else "-")
    row("On-disk size", lambda r: mib(r.get("storage", {}).get("on_disk_bytes")))
    for q in QUERIES:
        qid = q["id"]
        row(f"{qid} warm median (first)", lambda r, qid=qid:
            f"{r['queries'][qid]['warm_median_ms']:,.1f} ms ({r['queries'][qid]['first_ms']:,.1f})"
            if qid in r.get("queries", {}) else "-")
    row("Peak memory during queries", lambda r: mib(r.get("query_peak_mem_bytes")))
    out += ["", "Query result row counts (must match across engines):", ""]
    for q in QUERIES:
        counts = {c: r.get("queries", {}).get(q["id"], {}).get("result_rows") for c, r in zip(cols, results)}
        out.append(f"- {q['id']} {q['title']}: " + ", ".join(f"{c}={v}" for c, v in counts.items()))
    notes = [n for r in results for n in r.get("notes", [])]
    if notes:
        out += ["", "Notes:", ""] + [f"- {n}" for n in notes]
    return "\n".join(out) + "\n"


# ------------------------------------------------------------- docker plumbing

def project_name(engine: str, variant: str, label: str) -> str:
    """One Compose project per run, so cleanup never touches another run's containers or volumes."""
    raw = "-".join(p for p in ("tsdb", engine, variant, label) if p).lower()
    name = re.sub(r"[^a-z0-9_-]+", "-", raw).strip("-_")
    if not name:
        raise ValueError("empty compose project name")
    return name


class Docker:
    def __init__(self, data_dir: Path, profile: str, env: dict, project: str):
        self.profile = profile
        self.project = project
        self.env = {**os.environ, **env, "TSDB_DATA_DIR": str(data_dir)}

    def _base(self) -> list[str]:
        return ["docker", "compose", "-p", self.project, "-f", str(HERE / "docker-compose.yml"),
                "--profile", self.profile]

    def compose(self, *args: str, check: bool = True) -> subprocess.CompletedProcess:
        cmd = [*self._base(), *args]
        p = subprocess.run(cmd, env=self.env, text=True, capture_output=True)
        if check and p.returncode != 0:
            # Surface compose's own message; a bare CalledProcessError hides why a container died.
            logs = subprocess.run(cmd[:-len(args)] + ["logs", "--tail", "50"], env=self.env,
                                  text=True, capture_output=True).stdout
            raise RuntimeError(f"docker compose {' '.join(args)} failed ({p.returncode}):\n"
                               f"{p.stderr[-2000:]}\n--- container logs ---\n{logs[-4000:]}")
        return p

    def exec(self, *cmd: str, stdin: str | None = None, check: bool = True) -> subprocess.CompletedProcess:
        args = [*self._base(), "exec", "-T", self.profile, *cmd]
        p = subprocess.run(args, env=self.env, input=stdin, text=True, capture_output=True)
        if check and p.returncode != 0:
            raise RuntimeError(f"command failed ({p.returncode}): {' '.join(cmd)[:200]}\n{p.stderr[-2000:]}")
        return p

    def container_id(self) -> str:
        return self.compose("ps", "-q", self.profile).stdout.strip()

    def mem_bytes(self) -> int:
        out = subprocess.run(["docker", "stats", "--no-stream", "--format", "{{.MemUsage}}",
                              self.container_id()], env=self.env, check=True, text=True,
                             capture_output=True).stdout
        return parse_mem(out.strip())


class PeakMemory:
    """Samples `docker stats` in the background and keeps the maximum."""

    def __init__(self, docker: Docker):
        self.docker = docker
        self.peak = 0
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._loop, daemon=True)

    def _loop(self):
        while not self._stop.is_set():
            try:
                self.peak = max(self.peak, self.docker.mem_bytes())
            except (subprocess.CalledProcessError, ValueError):
                pass
            self._stop.wait(0.5)

    def __enter__(self):
        self._thread.start()
        return self

    def __exit__(self, *exc):
        self._stop.set()
        self._thread.join()


# --------------------------------------------------------------------- engines

class ClickHouse:
    name = "clickhouse"

    def __init__(self, docker: Docker, schema_file: str = "schema.sql"):
        self.d = docker
        self.schema_file = schema_file

    def sql(self, query: str) -> str:
        return self.d.exec("clickhouse-client", "--query", query).stdout

    def settings(self) -> dict:
        names = ("max_threads", "max_memory_usage", "input_format_parallel_parsing")
        return {n: self.sql(f"SELECT getSetting('{n}')").strip() for n in names}

    def version(self) -> str:
        return self.sql("SELECT version()").strip()

    def schema(self):
        self.d.exec("clickhouse-client", "--queries-file", f"/bench/{self.schema_file}")

    def bulk_load(self):
        self.d.exec("bash", "-c", f"clickhouse-client --query 'INSERT INTO iot.readings FORMAT CSV' "
                                  f"< /data/{CSV_NAME}")

    def small_batch(self, sql_file: str):
        self.d.exec("clickhouse-client", "--queries-file", f"/data/{sql_file}")

    def small_batch_table(self) -> tuple[str, str]:
        return "iot.readings_small", ""

    def settle(self, timeout_s: int = 600) -> dict:
        start = time.monotonic()
        while time.monotonic() - start < timeout_s:
            if self.sql("SELECT count() FROM system.merges").strip() == "0":
                break
            time.sleep(5)
        parts = self.sql("SELECT count() FROM system.parts WHERE database='iot' "
                         "AND table='readings' AND active").strip()
        return {"settle_seconds": round(time.monotonic() - start, 1), "active_parts": int(parts)}

    def count(self) -> int:
        return int(self.sql("SELECT count() FROM iot.readings").strip())

    def storage(self) -> dict:
        on_disk, raw = self.sql("SELECT sum(bytes_on_disk), sum(data_uncompressed_bytes) FROM system.parts "
                                "WHERE database='iot' AND table='readings' AND active").split()
        return {"on_disk_bytes": int(on_disk), "uncompressed_bytes": int(raw)}

    def timed(self, query: str) -> float:
        p = self.d.exec("clickhouse-client", "--time", "--format", "Null", "--query", query)
        return parse_clickhouse_time(p.stderr)

    def result_rows(self, query: str) -> int:
        return int(self.sql(f"SELECT count() FROM ({query})").strip())


class Timescale:
    name = "timescale"
    psql = ("psql", "-U", "postgres", "-d", "iot", "-X", "-q", "-v", "ON_ERROR_STOP=1")

    def __init__(self, docker: Docker, overrides: dict | None = None):
        self.d = docker
        self.overrides = overrides or {}

    def sql(self, query: str) -> str:
        return self.d.exec(*self.psql, "-A", "-t", "-c", query).stdout

    def version(self) -> str:
        pg = self.sql("SHOW server_version").strip()
        ts = self.sql("SELECT extversion FROM pg_extension WHERE extname='timescaledb'").strip()
        return f"PostgreSQL {pg} / TimescaleDB {ts}"

    def schema(self):
        self.d.exec(*self.psql, "-f", "/bench/schema.sql")
        for name, value in self.overrides.items():
            self.sql(f"ALTER SYSTEM SET {name} = '{value}'")
        if self.overrides:
            self.sql("SELECT pg_reload_conf()")

    def bulk_load(self):
        self.sql(f"COPY readings FROM '/data/{CSV_NAME}' WITH (FORMAT csv)")

    def small_batch(self, sql_file: str):
        self.d.exec(*self.psql, "-f", f"/data/{sql_file}")

    def small_batch_table(self) -> tuple[str, str]:
        return "readings_small", "SET timezone = 'UTC';"

    def settle(self, timeout_s: int = 600) -> dict:
        start = time.monotonic()
        self.sql("VACUUM ANALYZE readings")
        return {"settle_seconds": round(time.monotonic() - start, 1)}

    def count(self) -> int:
        return int(self.sql("SELECT count(*) FROM readings").strip())

    def storage(self) -> dict:
        return {"on_disk_bytes": int(self.sql("SELECT hypertable_size('readings')").strip())}

    def compress(self) -> dict:
        start = time.monotonic()
        n = self.sql("SELECT count(compress_chunk(c, if_not_compressed => true)) "
                     "FROM show_chunks('readings') c").strip()
        self.sql("VACUUM ANALYZE readings")
        return {"chunks": int(n), "seconds": round(time.monotonic() - start, 1)}

    def settings(self) -> dict:
        names = ("shared_buffers", "effective_cache_size", "work_mem", "maintenance_work_mem",
                 "max_parallel_workers_per_gather", "max_wal_size", "synchronous_commit")
        return {n: self.sql(f"SHOW {n}").strip() for n in names}

    def timed(self, query: str) -> float:
        one_line = " ".join(query.split())
        p = self.d.exec(*self.psql, "-c", "\\timing on", "-c", "\\o /dev/null", "-c", one_line)
        return parse_psql_time(p.stdout + p.stderr)

    def result_rows(self, query: str) -> int:
        return int(self.sql(f"SELECT count(*) FROM ({query}) q").strip())


# ---------------------------------------------------------------------- runner

def log(msg: str):
    print(f"[{dt.datetime.now():%H:%M:%S}] {msg}", file=sys.stderr, flush=True)


def run_queries(engine, repeats: int) -> tuple[dict, int]:
    out = {}
    with PeakMemory(engine.d) as pm:
        for q in QUERIES:
            sql = q[engine.name]
            samples = [engine.timed(sql) for _ in range(repeats + 1)]
            out[q["id"]] = {**summarise(samples), "result_rows": engine.result_rows(sql)}
            log(f"{q['id']}: {out[q['id']]}")
    return out, pm.peak


class InvalidBenchmark(Exception):
    """The run cannot be used as evidence, e.g. the import lost rows."""


def check_complete(engine: str, loaded: int, expected: int):
    if loaded != expected:
        raise InvalidBenchmark(f"{engine}: loaded {loaded} rows, expected {expected}")


def run(args) -> dict:
    data_dir = Path(args.data_dir).resolve()
    csv = data_dir / CSV_NAME
    if not csv.is_file():
        raise SystemExit(f"{csv} not found: generate it with tools/iot-datagen first")
    env = {"TSDB_CPUS": args.cpus, "TSDB_MEM": args.mem,
           "TSDB_MEM_TUNE": args.mem.upper().rstrip("B") + "B"}
    variants = VARIANTS[args.engine]
    if args.variant not in variants:
        raise SystemExit(f"unknown variant {args.variant!r} for {args.engine}: {sorted(variants)}")
    project = project_name(args.engine, args.variant, args.label)
    if args.engine == "clickhouse":
        users_file, schema_file = variants[args.variant]
        env["TSDB_CH_USERS"] = f"./clickhouse/users.d/{users_file}"
        docker = Docker(data_dir, args.engine, env, project)
        engine = ClickHouse(docker, schema_file)
    else:
        docker = Docker(data_dir, args.engine, env, project)
        engine = Timescale(docker, variants[args.variant])
    with csv.open(encoding="utf-8") as f:
        expected_rows = sum(1 for _ in f)

    table, prefix = engine.small_batch_table()
    sql_text, small_rows = small_batch_sql(csv, table, SMALL_BATCH_ROWS, SMALL_BATCH_COUNT, prefix)
    small_file = f"small_batches_{project}.sql"
    (data_dir / small_file).write_text(sql_text, encoding="utf-8")

    result = {"engine": engine.name, "variant": args.variant, "label": args.label,
              "started_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds"),
              "env": {"cpus": args.cpus, "mem": args.mem}, "rows": expected_rows, "notes": [],
              "compose_project": project,
              # Only a run that finishes with the full data set is a valid sample (ADR-004).
              "valid": False}
    log(f"starting {engine.name} with {args.cpus} vCPU / {args.mem}")
    # TimescaleDB also writes a compressed-variant sample; it must not survive a failed rerun either.
    comp_variant = "-".join(v for v in (args.variant, "compressed") if v) if isinstance(engine, Timescale) else None
    comp_written = False
    docker.compose("down", "-v", check=False)
    try:
        # Startup is inside the protected block: a failed start still overwrites any earlier
        # result with an invalid one and removes half-started containers.
        docker.compose("up", "-d", "--wait")
        result["version"] = engine.version()
        time.sleep(args.idle_wait)
        result["idle_mem_bytes"] = docker.mem_bytes()
        engine.schema()
        result["engine_settings"] = engine.settings()

        log("bulk load")
        with PeakMemory(docker) as pm:
            t0 = time.monotonic()
            engine.bulk_load()
            secs = time.monotonic() - t0
        result["settle"] = engine.settle()
        loaded = engine.count()
        # Throughput from the rows actually loaded, never from the expected count.
        result["bulk_load"] = {"seconds": round(secs, 1), "rows": loaded,
                               "rows_per_s": round(loaded / secs), "peak_mem_bytes": pm.peak}
        check_complete(engine.name, loaded, expected_rows)
        result["storage"] = engine.storage()
        log(f"loaded {loaded} rows in {secs:.1f}s, storage {result['storage']}")

        log("small batches")
        t0 = time.monotonic()
        engine.small_batch(small_file)
        secs = time.monotonic() - t0
        result["small_batch"] = {"seconds": round(secs, 1), "rows": small_rows,
                                 "rows_per_s": round(small_rows / secs)}

        log("queries")
        result["queries"], result["query_peak_mem_bytes"] = run_queries(engine, args.repeats)
        # TimescaleDB is measured twice: row store (above) and columnstore (compressed chunks).
        if isinstance(engine, Timescale):
            log("compress chunks")
            comp = dict(result, variant=comp_variant, notes=[])
            comp["compress"] = engine.compress()
            comp["storage"] = engine.storage()
            comp.pop("bulk_load", None)
            comp.pop("small_batch", None)
            comp["queries"], comp["query_peak_mem_bytes"] = run_queries(engine, args.repeats)
            comp["valid"] = True
            write(comp, args)
            comp_written = True
        result["valid"] = True
    except InvalidBenchmark as e:
        result["invalid_reason"] = str(e)
        raise
    except BaseException as e:
        result["invalid_reason"] = f"{type(e).__name__}: {e}"
        raise
    finally:
        # Partial results are still written so a crash (for example OOM) is visible.
        write(result, args)
        if comp_variant is not None and not comp_written:
            write(dict(result, variant=comp_variant, valid=False,
                       invalid_reason=result.get("invalid_reason", "run did not finish")), args)
        if not args.keep:
            docker.compose("down", "-v", check=False)
    return result


def write(result: dict, args):
    out_dir = HERE / "results"
    out_dir.mkdir(exist_ok=True)
    suffix = f"-{result['variant']}" if result.get("variant") else ""
    path = out_dir / f"{result['engine']}{suffix}-{args.label}.json"
    path.write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    log(f"wrote {path}")


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description="T008 time-series database benchmark")
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("--engine", choices=("clickhouse", "timescale"), required=True)
    r.add_argument("--data-dir", required=True)
    r.add_argument("--label", required=True, help="environment label used in result file names")
    r.add_argument("--variant", default="", help="configuration variant, see VARIANTS (default: baseline)")
    r.add_argument("--cpus", default="2")
    r.add_argument("--mem", default="2g")
    r.add_argument("--repeats", type=int, default=5, help="warm runs per query after the first")
    r.add_argument("--idle-wait", type=int, default=20, help="seconds to wait before idle memory sample")
    r.add_argument("--keep", action="store_true", help="leave the container running for inspection")
    rep = sub.add_parser("report")
    rep.add_argument("files", nargs="+")
    args = p.parse_args(argv)
    if args.cmd == "run":
        try:
            run(args)
        except InvalidBenchmark as e:
            log(f"INVALID RUN: {e}")
            return 2
    else:
        results = [json.loads(Path(f).read_text(encoding="utf-8")) for f in args.files]
        try:
            sys.stdout.write(render_report(results))
        except ValueError as e:
            sys.stderr.write(f"report refused: {e}\n")
            return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
