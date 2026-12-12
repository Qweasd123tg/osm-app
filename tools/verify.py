#!/usr/bin/env python3
"""Run the Sloi regression suite sequentially and verify the assets of a built APK."""

import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import sys
from zipfile import ZipFile

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
ASSETS = ROOT / "app/src/main/assets"


def check_apk(path):
    files = {"assets/" + f.relative_to(ASSETS).as_posix(): f for f in ASSETS.rglob("*") if f.is_file()}
    with ZipFile(path) as apk:
        names = apk.namelist()
        if len(set(names)) != len(names):
            raise ValueError("APK contains duplicate entries")
        if "assets/map-data.js" in names or any(n.startswith("assets/fixtures/") for n in names):
            raise ValueError("Test district bundled with the APK")
        mismatches = [key for key, f in files.items() if key not in names or apk.read(key) != f.read_bytes()]
        if mismatches:
            raise ValueError("Missing or stale APK assets: " + ", ".join(mismatches[:10]))
        if (bad := apk.testzip()) is not None:
            raise ValueError("Corrupt APK entry: " + bad)
    print(f"APK matches {len(files)} files. SHA-256 {hashlib.sha256(path.read_bytes()).hexdigest()}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", type=Path, help="Also run mobile browser tests with this Chromium executable")
    parser.add_argument("--apk", type=Path, help="Also check a built APK against this checkout")
    args = parser.parse_args()
    commands = [
        ["node", "tools/check_assets.mjs"],
        ["node", "tools/patch_maplibre_placement.mjs", "--check"],
        ["node", "tools/prepare_map_fonts.mjs", "--check"],
    ]
    js = sorted(TOOLS.glob("test_*.mjs"))
    commands.extend(["node", str(path)] for path in js)
    browsers = []
    if args.chromium:
        if not args.chromium.is_file():
            parser.error(f"Chromium not found at {args.chromium}")
        browsers = sorted(TOOLS.glob("test_*browser.py"))
        commands.extend([sys.executable, str(path), "--chromium", str(args.chromium.resolve())] for path in browsers)
    failed = []
    for index, command in enumerate(commands, 1):
        name = Path(command[1]).name
        print(f"[{index}/{len(commands)}] {name}", flush=True)
        try:
            subprocess.run(command, cwd=ROOT, env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
                           timeout=240, check=True)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            print(error, file=sys.stderr)
            failed.append(name)
    if args.apk:
        check_apk(args.apk)
    if failed:
        raise SystemExit("Failed: " + ", ".join(failed))
    print(f"Passed 3 asset checks, {len(js)} JS suites and {len(browsers)} browser suites.")


if __name__ == "__main__":
    main()
