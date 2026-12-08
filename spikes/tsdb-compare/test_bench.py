"""Unit tests for the parts of bench.py that need no database.
Run: python3 -m unittest discover -s spikes/tsdb-compare"""
import os
import sys
import tempfile
import json
import subprocess
import unittest
from unittest import mock
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bench  # noqa: E402

CSV = ("2026-11-01 00:00:00.000,DEV-000000,BATCH-00000,4.98,89.3,22.997222,112.911169,94,0\n"
       "2026-11-01 00:00:00.000,DEV-000001,BATCH-00000,4.28,90.2,24.019505,110.117107,72,0\n"
       "2026-11-01 00:00:30.000,DEV-000000,BATCH-00000,5.01,88.0,22.9,112.9,94,1\n")


class ParseTest(unittest.TestCase):
    def test_parse_mem_units(self):
        self.assertEqual(bench.parse_mem("512MiB / 2GiB"), 512 * 1024 ** 2)
        self.assertEqual(bench.parse_mem("1.5GiB / 2GiB"), int(1.5 * 1024 ** 3))
        self.assertEqual(bench.parse_mem("800kB / 2GB"), 800_000)
        self.assertEqual(bench.parse_mem("0B / 0B"), 0)

    def test_parse_mem_rejects_garbage(self):
        for bad in ("", "--", "12 parsecs / 2GiB"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                bench.parse_mem(bad)

    def test_parse_clickhouse_time_takes_last_number(self):
        self.assertAlmostEqual(bench.parse_clickhouse_time("0.012\n0.345\n"), 345.0)

    def test_parse_clickhouse_time_missing(self):
        with self.assertRaises(ValueError):
            bench.parse_clickhouse_time("Code: 62. DB::Exception: Syntax error")

    def test_parse_psql_time(self):
        self.assertEqual(bench.parse_psql_time("Timing is on.\nTime: 12.345 ms\n"), 12.345)
        self.assertEqual(bench.parse_psql_time("Time: 1234.500 ms (00:01.235)\n"), 1234.5)
        with self.assertRaises(ValueError):
            bench.parse_psql_time("ERROR: relation does not exist")


class SqlTest(unittest.TestCase):
    def test_literal_escapes_quotes(self):
        self.assertEqual(bench.sql_literal("a'b"), "'a''b'")

    def test_row_to_values(self):
        self.assertEqual(bench.csv_row_to_values(CSV.splitlines()[0]),
                         "('2026-11-01 00:00:00.000','DEV-000000','BATCH-00000',"
                         "4.98,89.3,22.997222,112.911169,94,0)")

    def test_row_with_wrong_column_count_rejected(self):
        with self.assertRaises(ValueError):
            bench.csv_row_to_values("a,b,c")

    def test_small_batches_split_and_stop_at_eof(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "r.csv"
            p.write_text(CSV)
            sql, total = bench.small_batch_sql(p, "t", rows_per_batch=2, batches=5, prefix="SET x;")
        lines = sql.strip().splitlines()
        self.assertEqual(total, 3)
        self.assertEqual(lines[0], "SET x;")
        self.assertEqual(len(lines), 3)
        self.assertTrue(all(line.startswith("INSERT INTO t VALUES (") for line in lines[1:]))
        self.assertEqual(lines[1].count("),("), 1)

    def test_every_query_has_both_dialects(self):
        ids = [q["id"] for q in bench.QUERIES]
        self.assertEqual(len(ids), len(set(ids)))
        for q in bench.QUERIES:
            self.assertTrue(q["clickhouse"].strip() and q["timescale"].strip(), q["id"])
            self.assertIn("iot.readings", q["clickhouse"])
            self.assertNotIn("iot.", q["timescale"])


class VariantTest(unittest.TestCase):
    def test_baseline_exists_for_each_engine(self):
        self.assertEqual(set(bench.VARIANTS), {"clickhouse", "timescale"})
        for engine in bench.VARIANTS.values():
            self.assertIn("", engine)

    def test_clickhouse_variant_files_exist(self):
        root = Path(bench.__file__).resolve().parent / "clickhouse"
        for name, (users, schema) in bench.VARIANTS["clickhouse"].items():
            with self.subTest(variant=name):
                self.assertTrue((root / "users.d" / users).is_file(), users)
                self.assertTrue((root / schema).is_file(), schema)

    def test_clickhouse_variant_schemas_define_same_table(self):
        root = Path(bench.__file__).resolve().parent / "clickhouse"
        for _, schema in bench.VARIANTS["clickhouse"].values():
            text = (root / schema).read_text()
            self.assertIn("ORDER BY (batch_id, device_id, ts)", text)
            self.assertIn("PARTITION BY toYYYYMMDD(ts)", text)

    def test_timescale_overrides_are_plain_settings(self):
        for overrides in bench.VARIANTS["timescale"].values():
            for name, value in overrides.items():
                self.assertRegex(name, r"^[a-z_]+$")
                self.assertRegex(value, r"^[0-9A-Za-z]+$")


class SummaryTest(unittest.TestCase):
    def test_first_run_separate_from_warm(self):
        s = bench.summarise([100.0, 10.0, 30.0, 20.0])
        self.assertEqual((s["first_ms"], s["warm_median_ms"], s["warm_min_ms"], s["warm_max_ms"]),
                         (100.0, 20.0, 10.0, 30.0))

    def test_single_sample(self):
        self.assertEqual(bench.summarise([5.0])["warm_median_ms"], 5.0)

    def test_empty_rejected(self):
        with self.assertRaises(ValueError):
            bench.summarise([])

    def _result(self, engine, variant="", q1_rows=960):
        return {"engine": engine, "variant": variant, "label": "test", "started_at": "now",
                "env": {"cpus": "2", "mem": "2g"}, "rows": 100, "version": "v",
                "idle_mem_bytes": 200 * 1024 ** 2,
                "bulk_load": {"seconds": 10.0, "rows_per_s": 10, "peak_mem_bytes": 1024 ** 3},
                "storage": {"on_disk_bytes": 50 * 1024 ** 2},
                "queries": {"Q1": {"first_ms": 9.0, "warm_median_ms": 3.0, "result_rows": q1_rows}},
                "notes": [], "valid": True}

    def test_report_has_one_column_per_result(self):
        md = bench.render_report([self._result("clickhouse"), self._result("timescale", "compressed")])
        self.assertIn("| Metric | clickhouse | timescale (compressed) |", md)
        self.assertIn("3.0 ms (9.0)", md)
        self.assertIn("Q1 One batch", md)
        self.assertIn("| Q2 warm median (first) | - | - |", md)

    def test_report_lists_each_engine_version_once(self):
        md = bench.render_report([self._result("timescale"), self._result("timescale", "compressed")])
        self.assertEqual(md.count("- timescale: `v`"), 1)

    def test_report_requires_results(self):
        with self.assertRaises(ValueError):
            bench.render_report([])

    def test_report_refuses_invalid_or_unfinished_samples(self):
        bad = dict(self._result("timescale"), valid=False, invalid_reason="timescale: loaded 1 rows, expected 2")
        unfinished = {k: v for k, v in self._result("clickhouse").items() if k != "valid"}
        for sample in (bad, unfinished):
            with self.assertRaises(ValueError) as ctx:
                bench.render_report([self._result("clickhouse"), sample])
            self.assertIn("invalid samples", str(ctx.exception))

    def test_report_refuses_samples_with_different_limits(self):
        other = dict(self._result("timescale"), env={"cpus": "2", "mem": "4g"})
        with self.assertRaises(ValueError) as ctx:
            bench.render_report([self._result("clickhouse"), other])
        self.assertIn("resource limits", str(ctx.exception))

    def test_report_refuses_samples_with_different_row_counts(self):
        other = dict(self._result("timescale"), rows=99)
        with self.assertRaises(ValueError) as ctx:
            bench.render_report([self._result("clickhouse"), other])
        self.assertIn("row counts", str(ctx.exception))


class ProjectNameTest(unittest.TestCase):
    def test_each_run_gets_its_own_project(self):
        a = bench.project_name("clickhouse", "", "aws-2c-2g")
        b = bench.project_name("clickhouse", "lz4", "aws-2c-2g")
        c = bench.project_name("clickhouse", "", "other")
        self.assertEqual(a, "tsdb-clickhouse-aws-2c-2g")
        self.assertEqual(len({a, b, c}), 3)

    def test_name_is_compose_safe(self):
        self.assertEqual(bench.project_name("timescale", "", "My Label/2"), "tsdb-timescale-my-label-2")


class _FakeDocker:
    instances = []
    fail_up = False

    def __init__(self, data_dir, profile, env, project):
        self.project = project
        self.calls = []
        _FakeDocker.instances.append(self)

    def compose(self, *args, check=True):
        self.calls.append(args)
        if args[:1] == ("up",) and type(self).fail_up:
            raise subprocess.CalledProcessError(1, ["docker", "compose", "up"])

    def mem_bytes(self):
        return 1


class _FakeEngine:
    """Simulated ClickHouse whose import silently drops rows."""
    name = "clickhouse"
    loaded = 1

    def __init__(self, docker, schema_file="schema.sql"):
        self.docker = docker

    def small_batch_table(self):
        return "t", "p"

    def version(self):
        return "fake"

    def schema(self):
        pass

    def settings(self):
        return {}

    def bulk_load(self):
        pass

    def settle(self):
        return {}

    def count(self):
        return type(self).loaded

    def storage(self):
        return {}

    def small_batch(self, f):
        pass


class _FakeTimescale(_FakeEngine):
    name = "timescale"


class InvalidRunTest(unittest.TestCase):
    """Short import: the run must fail, exit non-zero and leave an invalid result behind."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        tmp = Path(self.tmp.name)
        (tmp / "data").mkdir()
        (tmp / "data" / bench.CSV_NAME).write_text(
            "2026-12-01 00:00:00,B1,D1,4.0,90.0,0,0,0\n2026-12-01 00:00:01,B1,D1,4.1,90.0,0,0,0\n",
            encoding="utf-8")
        self.data_dir = tmp / "data"
        self.patches = [mock.patch.object(bench, "HERE", tmp), mock.patch.object(bench, "Docker", _FakeDocker),
                        mock.patch.object(bench, "ClickHouse", _FakeEngine),
                        mock.patch.object(bench, "PeakMemory", _NoPeak),
                        mock.patch.object(bench, "small_batch_sql", lambda *a, **k: ("", 0)),
                        mock.patch.object(bench.time, "sleep", lambda s: None)]
        for p in self.patches:
            p.start()

    def tearDown(self):
        for p in self.patches:
            p.stop()
        self.tmp.cleanup()

    def _argv(self):
        return ["run", "--engine", "clickhouse", "--data-dir", str(self.data_dir), "--label", "t",
                "--idle-wait", "0"]

    def test_short_read_exits_non_zero_and_marks_result_invalid(self):
        _FakeEngine.loaded = 1   # expected 2
        self.assertEqual(bench.main(self._argv()), 2)
        result = json.loads((Path(self.tmp.name) / "results" / "clickhouse-t.json").read_text(encoding="utf-8"))
        self.assertFalse(result["valid"])
        self.assertIn("loaded 1 rows, expected 2", result["invalid_reason"])
        self.assertEqual(result["bulk_load"]["rows"], 1)

    def test_cleanup_only_touches_this_runs_project(self):
        _FakeEngine.loaded = 1
        bench.main(self._argv())
        self.assertEqual(_FakeDocker.instances[-1].project, "tsdb-clickhouse-t")

    def _write_stale(self, name):
        results = Path(self.tmp.name) / "results"
        results.mkdir(exist_ok=True)
        (results / name).write_text(json.dumps({"valid": True}), encoding="utf-8")
        return results / name

    def test_failed_start_invalidates_an_earlier_result_and_cleans_up(self):
        stale = self._write_stale("clickhouse-t.json")
        with mock.patch.object(_FakeDocker, "fail_up", True):
            with self.assertRaises(subprocess.CalledProcessError):
                bench.main(self._argv())
        result = json.loads(stale.read_text(encoding="utf-8"))
        self.assertFalse(result["valid"])
        self.assertIn("CalledProcessError", result["invalid_reason"])
        self.assertEqual(_FakeDocker.instances[-1].calls[-1], ("down", "-v"))

    def test_failed_timescale_run_also_invalidates_the_compressed_sample(self):
        stale = self._write_stale("timescale-compressed-t.json")
        argv = ["run", "--engine", "timescale"] + self._argv()[3:]
        with mock.patch.object(bench, "Timescale", _FakeTimescale), mock.patch.object(_FakeDocker, "fail_up", True):
            with self.assertRaises(subprocess.CalledProcessError):
                bench.main(argv)
        result = json.loads(stale.read_text(encoding="utf-8"))
        self.assertFalse(result["valid"])
        self.assertIn("CalledProcessError", result["invalid_reason"])



class _NoPeak:
    def __init__(self, docker):
        self.peak = 0

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


if __name__ == "__main__":
    unittest.main()

