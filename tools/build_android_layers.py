#!/usr/bin/env python3
"""Cross-compile a Sloi Rust component into a Gradle jniLibs directory."""

import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
COMPONENTS = {
    "layers": ("native/layers/Cargo.toml", "libsloi_layers.so"),
    "slint": ("native/slint-ui/Cargo.toml", "libsloi_ui.so"),
}
MIN_SDK = 26
ABI_TARGETS = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64-linux-android"),
    "armeabi-v7a": ("armv7-linux-androideabi", "armv7a-linux-androideabi"),
    "x86_64": ("x86_64-linux-android", "x86_64-linux-android"),
    "x86": ("i686-linux-android", "i686-linux-android"),
}


def parse_abis(value):
    abis = [abi.strip() for abi in value.split(",")]
    if not abis or len(set(abis)) != len(abis) or any(abi not in ABI_TARGETS for abi in abis):
        raise argparse.ArgumentTypeError("Select distinct Android ABIs: " + ", ".join(ABI_TARGETS))
    return abis


def ndk_directory(explicit):
    for value in (explicit, os.environ.get("ANDROID_NDK_HOME"), os.environ.get("ANDROID_NDK_ROOT")):
        if value:
            directory = Path(value).expanduser().resolve()
            if not (directory / "source.properties").is_file():
                raise ValueError(f"Android NDK directory not found: {directory}")
            return directory

    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or Path.home() / "Android/Sdk")
    side_by_side = sdk / "ndk"
    # Ignore backup directories and incomplete SDK Manager installations.
    versions = [
        path for path in side_by_side.glob("*")
        if re.fullmatch(r"\d+(?:\.\d+)+", path.name)
        and (path / "source.properties").is_file()
        and (path / "toolchains/llvm/prebuilt").is_dir()
    ]
    if versions:
        return max(versions, key=lambda path: tuple(map(int, path.name.split(".")))).resolve()
    raise ValueError("Android NDK not installed. Set ANDROID_NDK_HOME to an installed NDK directory.")


def toolchain_bin(ndk):
    prebuilt = ndk / "toolchains/llvm/prebuilt"
    host = {"linux": "linux-", "darwin": "darwin-", "win32": "windows-"}.get(sys.platform)
    if host is not None:
        for path in sorted(prebuilt.glob(host + "*")):
            if (path / "bin").is_dir():
                return path / "bin"
    raise ValueError(f"No Android NDK LLVM toolchain for {sys.platform} in {ndk}")


def executable(bin_dir, name):
    suffix = ".exe" if sys.platform == "win32" else ""
    for candidate in (bin_dir / (name + suffix), bin_dir / (name + ".cmd")):
        if candidate.is_file():
            return candidate
    raise ValueError(f"Android NDK tool not found: {name} in {bin_dir}")


def build_library(cargo, abi, args, bin_dir):
    target, clang_target = ABI_TARGETS[abi]
    linker = executable(bin_dir, f"{clang_target}{MIN_SDK}-clang")
    env = os.environ.copy()
    env[f"CARGO_TARGET_{target.upper().replace('-', '_')}_LINKER"] = str(linker)
    # The NDK r23 defaults to 4 KiB ELF segments. Request 16 KiB explicitly,
    # including for newer NDK releases. Apply the linker flags only to the
    # Android library, keeping host-side build scripts and proc macros native.
    command = [
        *cargo, "rustc", "--release", "--locked", "--lib",
        "--manifest-path", str(args.manifest), "--target", target,
        "--target-dir", str(args.target_dir),
    ]
    if args.offline:
        command.append("--offline")
    command += ["--", "-C", "link-arg=-Wl,-z,max-page-size=16384",
                "-C", "link-arg=-Wl,-z,common-page-size=16384"]
    subprocess.run(command, env=env, cwd=args.manifest.parent, check=True)
    library = args.target_dir / target / "release" / COMPONENTS[args.component][1]
    if not library.is_file():
        raise ValueError(f"Cargo did not produce {library}")
    readelf = executable(bin_dir, "llvm-readelf")
    headers = subprocess.check_output([str(readelf), "-lW", str(library)], text=True)
    alignments = [
        int(line.split()[-1], 0)
        for line in headers.splitlines() if line.lstrip().startswith("LOAD ")
    ]
    if not alignments or min(alignments) < 16384:
        raise ValueError(f"{abi}: expected 16 KiB aligned ELF load segments in {library}")
    print(f"{abi}: {library.stat().st_size:,} bytes, ELF load alignment >= 16 KiB", flush=True)
    return library


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--component", choices=COMPONENTS, default="layers")
    parser.add_argument("--abis", required=True, type=parse_abis)
    parser.add_argument("--output", required=True, type=Path, help="generated Android jniLibs directory")
    parser.add_argument("--target-dir", required=True, type=Path, help="Cargo build directory")
    parser.add_argument("--manifest", type=Path, help="override the selected component's Cargo manifest")
    parser.add_argument("--ndk", type=Path, help="override the installed Android NDK")
    parser.add_argument("--toolchain", default=os.environ.get("SLOI_RUST_TOOLCHAIN", "1.100.1"),
                        help="rustup toolchain with the selected Android targets")
    parser.add_argument("--offline", action="store_true", help="use only cached Cargo dependencies")
    args = parser.parse_args()
    manifest, filename = COMPONENTS[args.component]
    args.manifest = (args.manifest or ROOT / manifest).resolve()
    args.output = args.output.resolve()
    args.target_dir = args.target_dir.resolve()

    try:
        ndk = ndk_directory(args.ndk)
        bin_dir = toolchain_bin(ndk)
        cargo = ["cargo", "+" + args.toolchain] if args.toolchain else ["cargo"]
        args.output.mkdir(parents=True, exist_ok=True)
        # Compile all requested ABIs before replacing the generated libraries.
        # A failed Cargo invocation must also fail the Gradle build.
        with tempfile.TemporaryDirectory(prefix=f"sloi-{args.component}-", dir=args.output.parent) as staging:
            pending = Path(staging)
            for abi in args.abis:
                library = build_library(cargo, abi, args, bin_dir)
                directory = pending / abi
                directory.mkdir()
                shutil.copyfile(library, directory / filename)
            for abi in args.abis:
                destination = args.output / abi
                destination.mkdir(exist_ok=True)
                (pending / abi / filename).replace(destination / filename)
            # A different selection must not package binaries from an earlier
            # invocation. This directory may contain other native libraries.
            for abi in ABI_TARGETS.keys() - set(args.abis):
                (args.output / abi / filename).unlink(missing_ok=True)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Rust {args.component} build failed: {error}\n")


if __name__ == "__main__":
    main()
