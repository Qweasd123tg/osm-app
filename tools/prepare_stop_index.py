#!/usr/bin/env python3
"""Build or verify the small Rust index shared by Android WebView and the browser."""
import argparse
import os
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[1]
CRATE = ROOT / "native/layers"
ASSET = ROOT / "app/src/main/assets/stop-index.wasm"
TARGET = "wasm32-unknown-unknown"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="compare without replacing the bundled module")
    args = parser.parse_args()
    # Keep developer-specific paths out of the shipped WebAssembly module.
    env = os.environ.copy()
    paths = [(ROOT, "/sloi"), (Path.home(), "/home/builder")]
    env["CARGO_ENCODED_RUSTFLAGS"] = "\x1f".join(f"--remap-path-prefix={a}={b}" for a, b in paths)
    target_dir = CRATE / "target"
    subprocess.run(["cargo", "build", "--release", "--locked", "--lib", "--target", TARGET,
                    "--target-dir", target_dir], cwd=CRATE, env=env, check=True)
    data = (target_dir / TARGET / "release/sloi_layers.wasm").read_bytes()
    if not data.startswith(b"\0asm") or len(data) > 256 * 1024:
        raise SystemExit("Invalid or oversized WebAssembly module")
    if args.check:
        if ASSET.read_bytes() != data:
            raise SystemExit("Bundled module differs. Check the Rust version and rebuild the stop index.")
    else:
        ASSET.write_bytes(data)
    print(f"{ASSET} ({len(data):,} bytes)")


if __name__ == "__main__":
    main()
