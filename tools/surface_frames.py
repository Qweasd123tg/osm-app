#!/usr/bin/env python3
"""Sample Android compositor presentation times during a Sloi camera benchmark."""

import argparse
from decimal import Decimal
import json
import math
from pathlib import Path
import re
import shlex
import statistics
import subprocess
import sys
import time

from benchmark_native_map import (
    BenchmarkError, NATIVE_BACKENDS, SCENES, adb, app_package, emulator_serial, require_success, verify_emulator,
)


ROOT = Path(__file__).resolve().parents[1]
POLL_SECONDS = 0.45
TIMEOUT_SECONDS = 150
TRIM_NS = 200_000_000
MAX_TIMESTAMP = (1 << 63) - 1


def find_layer(listing, backend):
    if backend == "web":
        target = r"app\.sloi\.map/app\.sloi\.map\.MainActivity"
    else:
        activity = re.escape(f"{app_package(backend)}/app.sloi.map.NativeMapActivity")
        target = rf"[^\n]*SurfaceView\[{activity}\]\(BLAST\)"
    names = set()
    for line in listing.splitlines():
        name = line.strip()
        if name.startswith("RequestedLayerState{"):
            name = name.removeprefix("RequestedLayerState{").split(" parentId=", 1)[0]
        if re.fullmatch(target + r"(?:#\d+)?", name):
            names.add(name)
    if len(names) != 1:
        raise BenchmarkError(f"Expected one active {backend} presentation layer, found {len(names)}")
    return names.pop()


def parse_latency(output):
    lines = output.split()
    if not lines or (len(lines) - 1) % 3:
        raise BenchmarkError("Invalid SurfaceFlinger latency dump")
    try:
        refresh = int(lines[0])
        timestamps = {int(value) for value in lines[2::3]}
    except ValueError as error:
        raise BenchmarkError("Non-numeric SurfaceFlinger latency dump") from error
    if refresh <= 0:
        raise BenchmarkError("Invalid display refresh period")
    return refresh, {value for value in timestamps if 0 < value < MAX_TIMESTAMP}


class SampleHistory:
    def __init__(self):
        self.frames = set()
        self.previous = set()
        self.breaks = []
        self.refresh_ns = None
        self.count = 0

    def add(self, output):
        refresh, frames = parse_latency(output)
        # Idle layers may have no history until the first camera movement.
        # Only a break that touches a measured window invalidates that run.
        if not frames:
            return
        if self.previous and max(frames) < max(self.previous):
            raise BenchmarkError("SurfaceFlinger presentation clock went backwards")
        if self.refresh_ns is not None and self.refresh_ns != refresh:
            raise BenchmarkError("Display refresh period changed during sampling")
        if self.previous and not (self.previous & frames):
            self.breaks.append((max(self.previous), min(frames)))
        self.refresh_ns = refresh
        self.count += 1
        self.previous = frames
        self.frames.update(frames)


def parse_clock(output):
    # /proc/uptime exposes two decimal places. Account for that quantization
    # and use the midpoint of dates bracketing the uptime read.
    try:
        before, uptime, after = output.splitlines()
        start, end = int(before), int(after)
        uptime_ns = int(Decimal(uptime.split()[0]) * 1_000_000_000)
    except (ValueError, ArithmeticError, IndexError) as error:
        raise BenchmarkError("Invalid Android clock sample") from error
    if not 0 <= end - start <= 50_000_000:
        raise BenchmarkError("Android clock read took more than 50 ms or time changed")
    return (start + end) // 2 - uptime_ns


def read_clock(serial):
    # Busy guest scheduling may occasionally stretch the bracket.
    for _ in range(3):
        output = require_success(
            adb(serial, "shell", "date +%s%N; cat /proc/uptime; date +%s%N"),
            "Reading Android clocks",
        ).decode()
        try:
            return parse_clock(output)
        except BenchmarkError:
            continue
    raise BenchmarkError("Unable to bracket Android clock within 50 ms")


def process_ids(serial, backend):
    package = app_package(backend)
    main = require_success(adb(serial, "shell", "pidof", package), "Finding app process").strip()
    pids = [int(main)]
    if backend == "web":
        # Only the sandbox service bound to this package, never a browser's renderer.
        services = require_success(
            adb(serial, "shell", "dumpsys", "activity", "services", package), "Finding WebView renderer",
        ).decode()
        renderers = re.findall(r"(?m)^\s*app=ProcessRecord\{\S+ (\d+):[^\s]+:sandboxed_process", services)
        if not renderers:
            raise BenchmarkError("No WebView renderer attributed to Sloi")
        pids.extend(sorted({int(pid) for pid in renderers}))
    return pids


def cpu_ticks(serial, pids):
    data = require_success(
        adb(serial, "shell", "cat", *(f"/proc/{pid}/stat" for pid in pids)), "Reading process CPU times",
    ).decode()
    # Fields 14 and 15 are user and kernel ticks. The second field can contain spaces.
    fields = [line.rsplit(") ", 1)[-1].split() for line in data.splitlines()]
    if len(fields) != len(pids) or any(len(row) < 13 for row in fields):
        raise BenchmarkError("Invalid process CPU data")
    return sum(int(row[11]) + int(row[12]) for row in fields)


def memory_kib(serial, pids):
    total = swap = 0
    for pid in pids:
        data = require_success(adb(serial, "shell", "dumpsys", "meminfo", str(pid)), "Reading PSS")
        match = re.search(rb"TOTAL PSS:\s+(\d+).*?TOTAL SWAP PSS:\s+(\d+)", data)
        if not match:
            raise BenchmarkError("PSS and swap PSS unavailable")
        total += int(match[1])
        swap += int(match[2])
    return {"pssKiB": total, "swapPssKiB": swap}


def clock_offset(before, after):
    if abs(before - after) > 50_000_000:
        raise BenchmarkError("Android epoch-to-uptime offset changed by more than 50 ms")
    return (before + after) // 2


def summarize(benchmark, history, offset_ns):
    runs = benchmark if isinstance(benchmark, list) else benchmark.get("runs")
    if not isinstance(runs, list) or len(runs) != 2:
        raise BenchmarkError("Expected a 2D and a 3D camera run")

    frames = sorted(history.frames)
    if len(frames) < 2:
        raise BenchmarkError("Insufficient presentation timestamps")
    previous_end = 0
    results = []
    for pitch, run in zip((0, 45), runs):
        windows = run.get("windowsMs")
        if run.get("pitch") != pitch or not isinstance(windows, list) or len(windows) != 3:
            raise BenchmarkError(f"Missing three motion windows at pitch {pitch}")
        gaps = []
        frame_count = 0
        for window in windows:
            if (not isinstance(window, list) or len(window) != 2
                    or not all(isinstance(t, int) and t > 0 for t in window)):
                raise BenchmarkError("Motion windows must contain integer Android epoch milliseconds")
            start, end = (t * 1_000_000 - offset_ns for t in window)
            if start < previous_end or end - start <= 2 * TRIM_NS:
                raise BenchmarkError("Invalid or overlapping motion windows")
            previous_end = end
            start += TRIM_NS
            end -= TRIM_NS
            if start < frames[0] or end > frames[-1]:
                raise BenchmarkError("SurfaceFlinger samples do not cover the motion window")
            if any(left < end and right > start for left, right in history.breaks):
                raise BenchmarkError("SurfaceFlinger samples do not overlap within a motion window")
            selected = [frame for frame in frames if start <= frame <= end]
            if len(selected) < 2:
                raise BenchmarkError("Insufficient presented frames inside the motion window")
            frame_count += len(selected)
            gaps.extend(b - a for a, b in zip(selected, selected[1:]))
        count = len(gaps)
        ordered = sorted(gaps)
        results.append({
            "pitch": pitch,
            "frames": frame_count,
            "intervals": count,
            "fps": count * 1_000_000_000 / sum(gaps),
            "medianMs": statistics.median(gaps) / 1_000_000,
            "p95Ms": ordered[math.ceil(0.95 * count) - 1] / 1_000_000,
            "longIntervalFraction": sum(gap > 1.5 * history.refresh_ns for gap in gaps) / count,
            "durationMs": sum(gaps) / 1_000_000,
        })
    return results


def benchmark_with_samples(serial, backend, resources=False, scene="base"):
    if backend == "web" and scene != "base":
        raise BenchmarkError("The web benchmark supports only the base scene")
    listing = require_success(
        adb(serial, "shell", "dumpsys SurfaceFlinger --list"), "Listing presentation layers",
    ).decode()
    layer = find_layer(listing, backend)
    history = SampleHistory()

    def sample():
        output = require_success(
            adb(serial, "shell", "dumpsys SurfaceFlinger --latency " + shlex.quote(layer)),
            "Reading SurfaceFlinger latency",
        ).decode()
        history.add(output)

    if resources:
        pids = process_ids(serial, backend)
        hz = int(require_success(adb(serial, "shell", "getconf", "CLK_TCK"), "Reading tick rate"))
        initial_ticks = cpu_ticks(serial, pids)
    before = read_clock(serial)
    sample()
    if backend == "web":
        command = ["node", "tools/benchmark_android_map.mjs", serial, "--frames"]
    else:
        command = [sys.executable, "tools/benchmark_native_map.py", serial, "--backend", backend,
                   "--scene", scene]

    deadline = time.monotonic() + TIMEOUT_SECONDS
    with subprocess.Popen(command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as process:
        try:
            while True:
                if time.monotonic() >= deadline:
                    raise BenchmarkError("Camera benchmark timed out")
                try:
                    stdout, stderr = process.communicate(timeout=POLL_SECONDS)
                    break
                except subprocess.TimeoutExpired:
                    sample()
            sample()
        finally:
            if process.poll() is None:
                process.kill()
                process.communicate()
    if process.returncode:
        raise BenchmarkError(stderr.decode(errors="replace").strip() or "Camera benchmark failed")
    after = read_clock(serial)
    if resources:
        spent = cpu_ticks(serial, pids) - initial_ticks
        if spent < 0 or hz <= 0 or process_ids(serial, backend) != pids:
            raise BenchmarkError("Process list or clock changed during measurement")
        stats = {"processes": len(pids), "cpuSeconds": spent / hz, **memory_kib(serial, pids)}
    benchmark = json.loads(stdout)
    offset = clock_offset(before, after)

    return {
        "backend": backend,
        "scene": scene,
        "layer": layer,
        "refreshPeriodNs": history.refresh_ns,
        "sampleCount": history.count,
        "uniqueTimestamps": len(history.frames),
        "clockOffsetBeforeNs": before,
        "clockOffsetAfterNs": after,
        "benchmark": benchmark,
        "presentation": summarize(benchmark, history, offset),
        **({"resources": stats} if resources else {}),
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", type=emulator_serial)
    parser.add_argument("--backend", choices=("web", *NATIVE_BACKENDS), required=True)
    parser.add_argument("--scene", choices=SCENES, default="base")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--resources", action="store_true", help="Also sample app CPU time and PSS on Android 16")
    args = parser.parse_args(argv)
    try:
        verify_emulator(args.serial)
        report = benchmark_with_samples(args.serial, args.backend, args.resources, args.scene)
        args.output.write_text(json.dumps(report, indent=2) + "\n")
        for run in report["presentation"]:
            print(
                f"{args.backend} pitch={run['pitch']}°: "
                f"{run['fps']:.1f} FPS, P95 {run['p95Ms']:.1f} ms, "
                f"{run['longIntervalFraction']:.1%} long intervals ({run['intervals']} samples)"
            )
    except (BenchmarkError, OSError, ValueError, subprocess.TimeoutExpired) as error:
        print(f"Presentation benchmark failed: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
