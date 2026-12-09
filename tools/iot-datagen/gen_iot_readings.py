#!/usr/bin/env python3
"""Generate synthetic cold-chain IoT readings as CSV.

All data is synthetic and deterministic for a given seed, so two runs with the
same arguments produce byte-identical files. Only the Python standard library
is used.

Columns (no header by default):
    ts, device_id, batch_id, temperature, humidity, latitude, longitude, battery, seq

Rows are emitted in time order (all devices for tick 0, then tick 1, ...),
which mimics how readings arrive from the MQTT ingestion pipeline.
"""
from __future__ import annotations

import argparse
import datetime as dt
import math
import random
import sys
from dataclasses import dataclass
from typing import Iterator, TextIO

COLUMNS = (
    "ts", "device_id", "batch_id", "temperature", "humidity",
    "latitude", "longitude", "battery", "seq",
)

# Cold-chain fruit is expected to stay between 2 and 8 degrees Celsius.
TARGET_TEMP_LOW = 2.0
TARGET_TEMP_HIGH = 8.0


@dataclass
class Device:
    device_id: str
    batch_id: str
    base_temp: float
    base_humidity: float
    lat: float
    lon: float
    d_lat: float
    d_lon: float
    battery: float
    rng: random.Random
    excursion_left: int = 0


def build_devices(devices: int, devices_per_batch: int, seed: int) -> list[Device]:
    if devices <= 0:
        raise ValueError("devices must be positive")
    if devices_per_batch <= 0:
        raise ValueError("devices_per_batch must be positive")
    result = []
    for i in range(devices):
        rng = random.Random(seed * 1_000_003 + i)
        # Start somewhere in southern China and drift slowly, like a truck route.
        result.append(Device(
            device_id=f"DEV-{i:06d}",
            batch_id=f"BATCH-{i // devices_per_batch:05d}",
            base_temp=rng.uniform(3.0, 6.0),
            base_humidity=rng.uniform(80.0, 92.0),
            lat=rng.uniform(21.5, 25.5),
            lon=rng.uniform(108.0, 116.0),
            d_lat=rng.uniform(-0.0004, 0.0004),
            d_lon=rng.uniform(-0.0004, 0.0004),
            battery=rng.uniform(70.0, 100.0),
            rng=rng,
        ))
    return result


def generate(devices: int, interval_s: int, hours: float, start: dt.datetime,
             seed: int, devices_per_batch: int = 20,
             excursion_rate: float = 0.0005) -> Iterator[tuple]:
    """Yield reading tuples in time order.

    excursion_rate is the per-reading probability that a temperature excursion
    (for example a door left open) starts; an excursion lasts 10 to 40 readings
    and pushes the temperature above TARGET_TEMP_HIGH.
    """
    if interval_s <= 0:
        raise ValueError("interval_s must be positive")
    if hours <= 0:
        raise ValueError("hours must be positive")
    if not 0.0 <= excursion_rate <= 1.0:
        raise ValueError("excursion_rate must be within [0, 1]")
    if start.tzinfo is None:
        start = start.replace(tzinfo=dt.timezone.utc)
    fleet = build_devices(devices, devices_per_batch, seed)
    ticks = int(hours * 3600 // interval_s)
    for tick in range(ticks):
        ts = start + dt.timedelta(seconds=tick * interval_s)
        ts_text = ts.astimezone(dt.timezone.utc).strftime("%Y-%m-%d %H:%M:%S.000")
        # Slow day/night cycle shared by all devices.
        daily = 0.6 * math.sin(2 * math.pi * (tick * interval_s) / 86400)
        for d in fleet:
            rng = d.rng
            if d.excursion_left == 0 and rng.random() < excursion_rate:
                d.excursion_left = rng.randint(10, 40)
            temp = d.base_temp + daily + rng.gauss(0, 0.3)
            if d.excursion_left > 0:
                temp += rng.uniform(4.0, 9.0)
                d.excursion_left -= 1
            humidity = min(100.0, max(0.0, d.base_humidity + rng.gauss(0, 1.5)))
            d.lat += d.d_lat
            d.lon += d.d_lon
            d.battery = max(0.0, d.battery - 0.0005)
            yield (
                ts_text, d.device_id, d.batch_id, round(temp, 2), round(humidity, 1),
                round(d.lat, 6), round(d.lon, 6), int(d.battery), tick,
            )


def write_csv(rows: Iterator[tuple], out: TextIO, header: bool = False) -> int:
    count = 0
    if header:
        out.write(",".join(COLUMNS) + "\n")
    write = out.write
    for r in rows:
        write(f"{r[0]},{r[1]},{r[2]},{r[3]},{r[4]},{r[5]},{r[6]},{r[7]},{r[8]}\n")
        count += 1
    return count


def parse_args(argv: list[str]) -> argparse.Namespace:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--devices", type=int, default=2000)
    p.add_argument("--interval", type=int, default=30, help="seconds between readings per device")
    p.add_argument("--hours", type=float, default=48)
    p.add_argument("--start", default="2026-11-01T00:00:00+00:00", help="ISO-8601 start time")
    p.add_argument("--seed", type=int, default=42)
    p.add_argument("--devices-per-batch", type=int, default=20)
    p.add_argument("--excursion-rate", type=float, default=0.0005)
    p.add_argument("--header", action="store_true")
    p.add_argument("--out", default="-", help="output file, '-' for stdout")
    return p.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    start = dt.datetime.fromisoformat(args.start)
    rows = generate(args.devices, args.interval, args.hours, start, args.seed,
                    args.devices_per_batch, args.excursion_rate)
    if args.out == "-":
        n = write_csv(rows, sys.stdout, args.header)
    else:
        with open(args.out, "w", encoding="utf-8", newline="\n", buffering=1 << 20) as f:
            n = write_csv(rows, f, args.header)
    print(f"wrote {n} rows", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
