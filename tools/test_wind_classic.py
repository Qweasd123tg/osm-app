#!/usr/bin/env python3
"""Compare restored native wind with the JavaScript model released in 0.7.26.

Node executes the original wind-field.js from Git. Both implementations receive
identical geographic polygons, grids, bearings and iteration counts. The check
covers masks, shelter heights, horizontal velocity at interior cell centres,
interpolated point readings and particle velocities. The Java fixture also checks
the production field builder and the available elevated slices.
No Android device, emulator or browser is required.
"""
import argparse
from collections import defaultdict
import json
import math
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile

from test_wind_parity import ROOT, JAVA_ROOT, JAVA_FILES, classpath, run, source

REFERENCE = "0bacb93"
JS_PATH = Path("extensions/wind/src/main/assets/wind-field.js")
FIXTURES = ROOT / "tools/wind-parity"
# Tolerate Float32 intermediate rounding and platform libm differences.
# At 5 m/s reference wind, this is < 0.00005 m/s at 1.75 m.
# Masks and roof heights must match exactly.
TOLERANCE = 2e-5
OFFSETS = ((.5, .5), (.19, .71), (.88, .03), (.01, .99))


def grid(width, height, cell, lon=30.31973, lat=59.934):
    return {"lng": lon, "lat": lat, "cell": cell, "width": width, "height": height,
            "dx": cell / (111320 * math.cos(math.radians(lat))), "dy": cell / 111320}


def point(g, x, y):
    lon = g["lng"] + (x - g["width"] / 2) * g["dx"]
    return [(lon + 180) % 360 - 180, g["lat"] - (y - g["height"] / 2) * g["dy"]]


def ring(g, *coords):
    vertices = [point(g, x, y) for x, y in zip(coords[::2], coords[1::2])]
    return vertices + vertices[:1]


def block(g, x, y, right, bottom, top, base=0):
    return {"rings": [ring(g, x, y, right, y, right, bottom, x, bottom)],
            "top": top, "base": base}


def districts():
    dense = grid(96, 78, 2.5)
    buildings = [
        block(dense, x + .12, y + .19, x + 10.27, y + 7.79, 20 + (x + y) % 30)
        for y in range(6, 66, 13) for x in range(6, 85, 17)
    ]
    buildings += [
        block(dense, 19.15, 17.1, 19.8, 29.7, 9),
        block(dense, -2.2, 31.1, 6.2, 45.4, 18),
        block(dense, 89.1, 5.2, 98.8, 17.7, 25),
    ]
    yield "dense", dense, buildings
    arches = grid(87, 92, 3.1)
    yield "arches", arches, [
        block(arches, 12.3, 11.4, 27.9, 46.1, 23),
        block(arches, 28.1, 27.1, 50.2, 37.8, 30, 7.5),
        block(arches, 51.1, 14.21, 72.7, 52.34, 85),
        block(arches, 31.21, 60.1, 45.89, 83.4, 103, 4.3),
        block(arches, 9.13, 72.22, 25.67, 88.7, 136),
        {"rings": [ring(arches, 50.1, 63.1, 80.14, 57.71, 84.1, 86.3, 53.3, 89.9),
                   ring(arches, 57.4, 66.1, 73.24, 64.7, 76.9, 80.8, 58.4, 82.22)],
         "top": 22, "base": 0},
        block(arches, 15.12, 54.22, 15.21, 64.1, 18),
    ]
    # Same 238 x 238 m district at two numerical resolutions,
    # with 3 m and 2.7 m passages. The finer grid resolves the smaller
    # passage, while the coarse grid leaves no open cell centre in it.
    for name, size in (("passage-coarse", 80), ("passage-fine", 96)):
        g = grid(size, size, 238 / size)
        def local(metres):
            return size / 2 + metres / g["cell"]
        yield name, g, [
            block(g, local(-18), local(-44), local(-1.5), local(-4), 24),
            block(g, local(1.5), local(-44), local(18), local(-4), 24),
            block(g, local(-18), local(5), local(-1.35), local(51), 24),
            block(g, local(1.35), local(5), local(18), local(51), 24),
            block(g, local(-58), local(-32), local(-29), local(33), 36),
            block(g, local(29), local(-33.1), local(58), local(30.3), 20),
        ]
    dateline = grid(64, 48, 5, 179.9992, 42.5)
    yield "dateline", dateline, [
        block(dateline, 15.2, 5.1, 29.4, 20.2, 32),
        block(dateline, 22.3, 21.7, 46.2, 38.9, 81, 4),
        block(dateline, 43.3, 7.1, 58.8, 20.9, 36),
    ]
    g = grid(53, 47, 2.25)
    yield "subcell-only", g, [block(g, 17.05, 17.1, 17.2, 33.44, 18)]
    yield "open", g, []


def cases():
    for district, g, buildings in districts():
        for bearing, sweeps in ((0, 28), (37, 28), (137, 28), (225, 28),
                                 (270, 28), (319, 18), (270, 18)):
            yield {"name": f"{district}-{bearing}-{sweeps}", "grid": g,
                   "footprints": buildings, "from": bearing, "iterations": sweeps,
                   "offsets": OFFSETS}


def compile_java(candidate, directory, cp):
    src = directory / "src"
    src.mkdir()
    classes = directory / "classes"
    classes.mkdir()
    files = []
    for name in dict.fromkeys((*JAVA_FILES, "NativeWindClassic.java")):
        target = src / name
        target.write_bytes(source(candidate, JAVA_ROOT / name))
        files.append(target)
    run(["javac", "-encoding", "UTF-8", "--release", "17", "-cp", cp,
         "-d", classes, *files, FIXTURES / "WindClassicParity.java"])
    return classes


def statistics():
    return {"count": 0, "different": 0, "outside_tolerance": 0,
            "max_abs": 0.0, "sum_squared": 0.0}


def update(stats, old, new, tolerance):
    # Both centre arrays use NaN for a blocked cell.
    stats["count"] += 1
    if math.isnan(old) and math.isnan(new):
        return
    if not math.isfinite(old) or not math.isfinite(new):
        stats["different"] += 1
        stats["outside_tolerance"] += 1
        return
    error = abs(old - new)
    stats["different"] += int(error > 0)
    stats["outside_tolerance"] += int(error > tolerance)
    stats["max_abs"] = max(stats["max_abs"], error)
    stats["sum_squared"] += error * error


def totals_for(stats):
    result = dict(stats)
    result["rms"] = math.sqrt(result.pop("sum_squared") / max(1, result["count"]))
    return result


def read_records(path, fmt, expected):
    data = path.read_bytes()
    if len(data) != fmt.size * expected:
        raise AssertionError(f"{path.name}: unexpected byte length {len(data)} for {expected} records")
    return struct.iter_unpack(fmt.format, data)


def compare(inputs, baseline, candidate):
    cases_with_failures = {}
    totals = defaultdict(statistics)
    expected_names = {case["name"] for case in inputs}
    for path in (baseline, candidate):
        if {entry.name for entry in path.iterdir()} != expected_names:
            raise AssertionError(f"Unexpected cases in {path}")
    for case in inputs:
        name, g = case["name"], case["grid"]
        size = g["width"] * g["height"]
        interior = (g["width"] - 2) * (g["height"] - 2)
        old, new = baseline / name, candidate / name
        local = defaultdict(statistics)
        for label, count, spec, tolerance in (
            ("solid.b", size, ">B", 0),
            ("roofs.f", size, ">f", 0),
            ("east.f", interior, ">f", TOLERANCE),
            ("south.f", interior, ">f", TOLERANCE),
        ):
            fmt = struct.Struct(spec)
            for (a,), (b,) in zip(read_records(old / label, fmt, count),
                                  read_records(new / label, fmt, count)):
                update(local[label], a, b, tolerance)

        fmt = struct.Struct(">Bddd")
        count = size * len(case["offsets"])
        samples = read_records(old / "samples.bin", fmt, count)
        direct = read_records(new / "samples.bin", fmt, count)
        motion = read_records(new / "velocity.bin", fmt, count)
        for a, b, c in zip(samples, direct, motion):
            update(local["sample-status"], a[0], b[0], 0)
            # sample status 0: unavailable, 1: blocked, 2: valid.
            # Particle integration returns only a boolean.
            update(local["velocity-status"], int(a[0] == 2), c[0], 0)
            if a[0] == b[0] == 2:
                for x, y in zip(a[1:], b[1:]):
                    update(local["sample-components-and-ratio"], x, y, TOLERANCE)
            if a[0] == 2 and c[0] == 1:
                for x, y in zip(a[1:], c[1:]):
                    update(local["velocity-components-and-ratio"], x, y, TOLERANCE)

        failed = {}
        for label, stats in local.items():
            total = totals[label]
            for key in ("count", "different", "outside_tolerance", "sum_squared"):
                total[key] += stats[key]
            total["max_abs"] = max(total["max_abs"], stats["max_abs"])
            if stats["outside_tolerance"]:
                failed[label] = totals_for(stats)
        if failed:
            cases_with_failures[name] = failed
    aggregates = {label: totals_for(stats) for label, stats in sorted(totals.items())}
    for label, stats in aggregates.items():
        print(f"{label}: {stats['count']:,} values, "
              f"{stats['outside_tolerance']:,} outside tolerance, "
              f"max abs {stats['max_abs']:.9g}, rms {stats['rms']:.9g}")
    if cases_with_failures:
        print(json.dumps(cases_with_failures, indent=2))
    print(f"{len(cases_with_failures)}/{len(inputs)} cases failed (tolerance {TOLERANCE:g})")
    return {"cases": len(inputs), "tolerance": TOLERANCE, "totals": aggregates,
            "failures": cases_with_failures}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reference", default=REFERENCE,
                        help="Git revision containing the old JavaScript model")
    parser.add_argument("--candidate", default="worktree", help="Native Git revision or worktree")
    parser.add_argument("--classpath", help="GeoJSON and Gson jars (platform classpath separator)")
    parser.add_argument("--json", type=Path, help="Save the report to a JSON file")
    args = parser.parse_args()
    cp = classpath(args)
    inputs = list(cases())
    with tempfile.TemporaryDirectory(prefix="sloi-wind-classic-") as temporary:
        temp = Path(temporary)
        fixtures = temp / "cases.json"
        fixtures.write_text(json.dumps(inputs))
        original = temp / "wind-field.js"
        original.write_bytes(source(args.reference, JS_PATH))
        baseline = temp / "javascript"
        candidate = temp / "native"
        baseline.mkdir()
        candidate.mkdir()
        print(f"Executing original wind-field.js from {args.reference} on {len(inputs)} cases", flush=True)
        run(["node", FIXTURES / "wind-classic.cjs", original, fixtures, baseline])
        classes = compile_java(args.candidate, temp, cp)
        print(f"Checking the production Java field from {args.candidate}", flush=True)
        run(["java", "-XX:ActiveProcessorCount=2", "-Xmx512m", "-cp",
             os.pathsep.join((str(classes), cp)), "app.sloi.map.WindClassicParity",
             fixtures, candidate])
        result = compare(inputs, baseline, candidate)
    result.update(reference=args.reference, candidate=args.candidate)
    if args.json:
        args.json.write_text(json.dumps(result, indent=2) + "\n")
    return int(bool(result["failures"]))


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (AssertionError, OSError, RuntimeError, subprocess.CalledProcessError) as exc:
        print(f"Classic wind comparison failed: {exc}", file=sys.stderr)
        sys.exit(2)
