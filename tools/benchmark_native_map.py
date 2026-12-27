#!/usr/bin/env python3
"""Measure the installed Sloi native renderer on an Android emulator."""

import argparse
import json
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time


REPORT_TIMEOUT = 105
ADB_TIMEOUT = 10
POLL_INTERVAL = 0.5
NATIVE_BACKENDS = ("opengl", "vulkan", "sloi")
SCENES = ("base", "center", "traffic")


class BenchmarkError(RuntimeError):
    pass


def emulator_serial(value):
    if not re.fullmatch(r"emulator-[0-9]+", value):
        raise argparse.ArgumentTypeError("Specify an emulator serial, e.g. emulator-5554")
    return value


def adb(serial, *args, timeout=ADB_TIMEOUT):
    return subprocess.run(
        ["adb", "-s", serial, *args],
        capture_output=True,
        timeout=timeout,
    )


def require_success(result, operation):
    if result.returncode:
        detail = (result.stderr or result.stdout).decode("utf-8", errors="replace").strip()
        raise BenchmarkError(f"{operation} failed ({result.returncode}): {detail}")
    return result.stdout


def verify_emulator(serial):
    for property_name in ("ro.kernel.qemu", "ro.boot.qemu"):
        result = adb(serial, "shell", "getprop", property_name)
        if require_success(result, "Checking emulator").strip() == b"1":
            return
    raise BenchmarkError(f"{serial} is not identified as an Android emulator")


def app_package(backend):
    return "app.sloi.map" if backend in ("web", "sloi") else f"app.sloi.lab.{backend}"


def launch_benchmark(serial, package, benchmark_id, scene="base"):
    result = adb(
        serial, "shell", "am", "start", "-W", "-n",
        f"{package}/app.sloi.map.NativeMapActivity",
        "--es", "benchmarkId", benchmark_id, "--es", "benchmarkScene", scene, timeout=60,
    )
    output = require_success(result, "Launching benchmark")
    # am can report a failed activity start even with a successful shell exit.
    messages = output + b"\n" + result.stderr
    status = re.search(rb"(?m)^[ \t]*Status:[ \t]*(.*)$", messages)
    if re.search(rb"(?m)^[ \t]*Error:", messages) or (status and status[1].strip() != b"ok"):
        raise BenchmarkError(messages.decode("utf-8", errors="replace").strip())


def validate_report(report, backend, scene):
    renderer = "vulkan" if backend == "sloi" else backend
    runs = report.get("runs")
    if report.get("backend") != renderer or not isinstance(runs, list):
        raise BenchmarkError("Benchmark returned an invalid report")
    if report.get("scene", "base") != scene:
        raise BenchmarkError(f"Benchmark scene differs from requested {scene}")
    if scene == "traffic":
        if len(runs) != 2 or any(
            not isinstance(run, dict) or any(
                type(run.get(key)) is not int or run[key] <= 0
                for key in ("vehicles", "routeFeatures")
            )
            for run in runs
        ):
            raise BenchmarkError("Traffic benchmark requires visible vehicles and route features in both runs")


def wait_for_report(serial, package, backend, benchmark_id, scene="base"):
    deadline = time.monotonic() + REPORT_TIMEOUT
    while time.monotonic() < deadline:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        try:
            result = adb(
                serial, "shell", "run-as", package, "cat", "files/measurement.json",
                timeout=min(ADB_TIMEOUT, remaining),
            )
        except subprocess.TimeoutExpired:
            # The same deadline also bounds individual ADB calls.
            continue

        if result.returncode == 0:
            try:
                report = json.loads(result.stdout)
            except (ValueError, UnicodeError):
                report = None
            if isinstance(report, dict) and report.get("id") == benchmark_id:
                if not report.get("error"):
                    validate_report(report, backend, scene)
                return report, result.stdout
        elif b"No such file or directory" not in result.stderr + result.stdout:
            require_success(result, "Reading benchmark report")

        time.sleep(max(0, min(POLL_INTERVAL, deadline - time.monotonic())))
    raise BenchmarkError(f"No report for benchmark {benchmark_id} after {REPORT_TIMEOUT} seconds")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", type=emulator_serial)
    parser.add_argument("--backend", choices=NATIVE_BACKENDS, required=True,
                        help="sloi selects the Vulkan renderer inside the main app")
    parser.add_argument("--scene", choices=SCENES, default="base")
    parser.add_argument("--output", type=Path, help="Save the matching JSON report to this file")
    args = parser.parse_args(argv)

    try:
        verify_emulator(args.serial)
        package = app_package(args.backend)
        benchmark_id = secrets.token_hex(8)
        launch_benchmark(args.serial, package, benchmark_id, args.scene)
        report, raw = wait_for_report(args.serial, package, args.backend, benchmark_id, args.scene)
        if args.output is not None:
            args.output.write_bytes(raw)
        sys.stdout.buffer.write(raw if raw.endswith(b"\n") else raw + b"\n")
        sys.stdout.buffer.flush()
        if report.get("error"):
            raise BenchmarkError(str(report["error"]))
    except (BenchmarkError, OSError, subprocess.TimeoutExpired) as error:
        print(f"Benchmark failed: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
