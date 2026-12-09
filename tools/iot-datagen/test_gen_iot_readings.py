"""Unit tests for gen_iot_readings. Run: python3 -m unittest discover tools/iot-datagen"""
import datetime as dt
import io
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gen_iot_readings as g  # noqa: E402

START = dt.datetime(2026, 11, 1, tzinfo=dt.timezone.utc)


def rows(**kw):
    args = dict(devices=10, interval_s=60, hours=1, start=START, seed=7)
    args.update(kw)
    return list(g.generate(**args))


class GenerateTest(unittest.TestCase):
    def test_row_count_is_devices_times_ticks(self):
        self.assertEqual(len(rows()), 10 * 60)

    def test_same_seed_is_deterministic(self):
        a, b = io.StringIO(), io.StringIO()
        g.write_csv(iter(rows()), a)
        g.write_csv(iter(rows()), b)
        self.assertEqual(a.getvalue(), b.getvalue())

    def test_different_seed_changes_values(self):
        self.assertNotEqual(rows(seed=1), rows(seed=2))

    def test_rows_are_time_ordered_and_utc(self):
        data = rows()
        self.assertEqual(data[0][0], "2026-11-01 00:00:00.000")
        self.assertEqual([r[0] for r in data], sorted(r[0] for r in data))

    def test_naive_start_is_treated_as_utc(self):
        self.assertEqual(rows(start=START.replace(tzinfo=None))[0][0], "2026-11-01 00:00:00.000")

    def test_batches_group_devices(self):
        data = rows(devices=45, devices_per_batch=20)
        batches = {r[1]: r[2] for r in data}
        self.assertEqual(batches["DEV-000000"], "BATCH-00000")
        self.assertEqual(batches["DEV-000019"], "BATCH-00000")
        self.assertEqual(batches["DEV-000020"], "BATCH-00001")
        self.assertEqual(batches["DEV-000044"], "BATCH-00002")

    def test_values_in_plausible_ranges(self):
        for r in rows(devices=50, hours=2):
            self.assertTrue(-5 < r[3] < 25, r)
            self.assertTrue(0 <= r[4] <= 100, r)
            self.assertTrue(0 <= r[7] <= 100, r)

    def test_no_excursion_keeps_temperature_below_upper_bound(self):
        data = rows(devices=50, hours=2, excursion_rate=0.0)
        over = sum(1 for r in data if r[3] > g.TARGET_TEMP_HIGH)
        self.assertEqual(over, 0)

    def test_excursions_produce_over_temperature_readings(self):
        data = rows(devices=50, hours=2, excursion_rate=0.01)
        self.assertGreater(sum(1 for r in data if r[3] > g.TARGET_TEMP_HIGH), 0)

    def test_seq_counts_ticks_per_device(self):
        seqs = [r[8] for r in rows() if r[1] == "DEV-000003"]
        self.assertEqual(seqs, list(range(60)))

    def test_header_written_once(self):
        buf = io.StringIO()
        n = g.write_csv(iter(rows(hours=0.1)), buf, header=True)
        lines = buf.getvalue().splitlines()
        self.assertEqual(lines[0], ",".join(g.COLUMNS))
        self.assertEqual(len(lines), n + 1)

    def test_invalid_arguments_rejected(self):
        for bad in (dict(devices=0), dict(interval_s=0), dict(hours=0),
                    dict(excursion_rate=1.5), dict(devices_per_batch=0)):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                rows(**bad)


if __name__ == "__main__":
    unittest.main()
