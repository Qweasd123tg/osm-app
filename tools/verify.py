#!/usr/bin/env python3
"""Run the Sloi regression suite and optionally verify the main and extension APKs."""

import argparse
import hashlib
import math
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import struct
import subprocess
import sys
import tempfile
from zipfile import BadZipFile, ZipFile, ZIP_DEFLATED

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
ASSETS = ROOT / "app/src/main/assets"
EXTENSIONS = {"wind": "app.sloi.wind", "skate": "app.sloi.skate"}
APK_METADATA = {
    "AndroidManifest.xml",
    "resources.arsc",
    "META-INF/com/android/build/gradle/app-metadata.properties",
    "META-INF/version-control-info.textproto",
    "META-INF/MANIFEST.MF",
}
APK_SIGNATURE_ENTRY = re.compile(r"META-INF/[A-Za-z0-9_-]{1,8}\.(?:SF|RSA|DSA|EC)")


def source_files(directory, prefix):
    return {prefix + f.relative_to(directory).as_posix(): f for f in directory.rglob("*") if f.is_file()}


def archive_entries(apk):
    names = apk.namelist()
    if len(set(names)) != len(names):
        raise ValueError("APK contains duplicate entries")
    return set(names)


def check_assets(apk, names, directory, additional=None):
    assets = source_files(directory, "assets/")
    if not assets:
        raise ValueError(f"No source assets in {directory}")
    if additional:
        if assets.keys() & additional.keys():
            raise ValueError("Generated assets overlap source assets")
        assets.update(additional)
    if directory == ASSETS and any(name.startswith("assets/dexopt/") for name in names):
        # AGP embeds a paired ART profile in release builds. Compare both binaries
        # with the actual Gradle outputs, keeping the rest of the asset set strict.
        for filename, group in (("baseline.prof", "binary_art_profile"),
                                ("baseline.profm", "binary_art_profile_metadata")):
            profile = ROOT / "app/build/intermediates" / group / "release/compileReleaseArtProfile" / filename
            if not profile.is_file():
                raise ValueError("Build the release APK first to verify " + filename)
            assets["assets/dexopt/" + filename] = profile
    included = {name for name in names if name.startswith("assets/") and not name.endswith("/")}
    if missing := sorted(assets.keys() - included):
        raise ValueError("Missing APK assets: " + ", ".join(missing[:10]))
    if extra := sorted(included - assets.keys()):
        raise ValueError("Unexpected APK assets: " + ", ".join(extra[:10]))
    for name in sorted(assets):
        if apk.read(name) != assets[name].read_bytes():
            raise ValueError("Stale APK asset: " + name)
    return len(assets)


def check_integrity(apk):
    if (bad := apk.testzip()) is not None:
        raise ValueError("Corrupt APK entry: " + bad)


def print_apk_result(path, asset_count):
    print(f"{path}: APK matches {asset_count} files. SHA-256 {hashlib.sha256(path.read_bytes()).hexdigest()}")


VULKAN_NOTICE = "assets/vendor/maplibre-native.LICENSE.txt"
VULKAN_STYLES = {"assets/light.json", "assets/dark.json"}
MAP_LIBRARY = "libmaplibre.so"
RUST_LIBRARY = "libsloi_layers.so"
SLINT_LIBRARY = "libsloi_ui.so"
# Values are ELF class (32/64 bit) and e_machine.
ANDROID_ELF = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62), "x86": (1, 3)}


def check_elf(data, abi, entry):
    elf_class, machine = ANDROID_ELF[abi]
    header_size, offset_position, table_position, format_string = (
        (64, 32, 54, "<Q") if elf_class == 2 else (52, 28, 42, "<I")
    )
    if (len(data) < header_size or data[:6] != b"\x7fELF" + bytes((elf_class, 1))
            or struct.unpack_from("<HH", data, 16) != (3, machine)):
        raise ValueError("Invalid ELF shared library for " + entry)
    offset = struct.unpack_from(format_string, data, offset_position)[0]
    entry_size, count = struct.unpack_from("<HH", data, table_position)
    expected_size = 56 if elf_class == 2 else 32
    if not count or entry_size != expected_size or offset + entry_size * count > len(data):
        raise ValueError("Invalid ELF program headers in " + entry)
    alignment_position = 48 if elf_class == 2 else 28
    alignments = [
        struct.unpack_from(format_string, data, p + alignment_position)[0]
        for p in range(offset, offset + entry_size * count, entry_size)
        if struct.unpack_from("<I", data, p)[0] == 1  # PT_LOAD
    ]
    # Android's 16 KiB page check targets arm64-v8a and x86_64. MapLibre's
    # two 32-bit prebuilts target 4 KiB pages. Our Rust library uses 16 KiB on all ABIs.
    minimum = 4096 if elf_class == 1 and entry.endswith("/" + MAP_LIBRARY) else 16384
    if not alignments or any(x < minimum or x & (x - 1) for x in alignments):
        raise ValueError(f"Invalid ELF load alignment (minimum {minimum} bytes): {entry}")


def check_vulkan_libraries(apk, names, require_slint=False, expected_abis=None,
                           require_compressed_native=False):
    libraries = {name for name in names if name.startswith("lib/") and not name.endswith("/")}
    abis = {name.split("/")[1] for name in libraries}
    if not abis or not abis.issubset(ANDROID_ELF):
        raise ValueError("Missing or unsupported Vulkan ABI")
    if expected_abis is not None and abis != set(expected_abis):
        raise ValueError(f"APK ABIs differ: expected {', '.join(sorted(expected_abis))}, "
                         f"found {', '.join(sorted(abis))}")
    components = {MAP_LIBRARY, RUST_LIBRARY}
    if require_slint or any(name.endswith("/" + SLINT_LIBRARY) for name in libraries):
        components.add(SLINT_LIBRARY)
    expected = {f"lib/{abi}/{name}" for abi in abis for name in components}
    if missing := sorted(expected - libraries):
        raise ValueError("Missing Vulkan libraries: " + ", ".join(missing))
    if extra := sorted(libraries - expected):
        raise ValueError("Unexpected Vulkan libraries: " + ", ".join(extra))
    for entry in sorted(expected):
        if require_compressed_native and apk.getinfo(entry).compress_type != ZIP_DEFLATED:
            raise ValueError("Native library is not DEFLATE-compressed: " + entry)
        abi = entry.split("/")[1]
        binary = apk.read(entry)
        check_elf(binary, abi, entry)
        if entry.endswith("/" + RUST_LIBRARY):
            for symbol in ("initialize", "visible"):
                if f"Java_app_sloi_map_StopNameLayer_{symbol}\0".encode() not in binary:
                    raise ValueError("Missing Rust stop layer JNI symbol: " + entry)
        if entry.endswith("/" + SLINT_LIBRARY):
            for owner, symbol in (("SlintDock", "frame"), ("SlintDock", "release"),
                                  ("SlintRender", "draw"), ("SlintScene", "frame"), ("SlintScene", "dispose")):
                if f"Java_app_sloi_map_{owner}_{symbol}\0".encode() not in binary:
                    raise ValueError(f"Missing Slint JNI symbol {symbol} ({owner}): {entry}")


def check_apk_size(path, max_apk_mib=None):
    file_size = path.stat().st_size
    if max_apk_mib is not None:
        limit = int(max_apk_mib * 1024**2)
        if file_size > limit:
            raise ValueError(f"APK size {file_size / 1024**2:.2f} MiB exceeds {max_apk_mib:g} MiB")
    return file_size


def check_standalone_manifest(manifest, require_compressed_native=False):
    # A downloadable ABI APK must be installable by itself, with no base or config APK.
    if re.search(r"^\s*A: split=", manifest, re.M):
        raise ValueError("APK manifest requires a separate base APK")
    for flag in ("isSplitRequired", "isFeatureSplit"):
        if re.search(rf":{flag}\(0x[0-9a-fA-F]+\)=(?:true|0xffffffff|1)\b", manifest):
            raise ValueError(f"APK manifest has android:{flag}=true")
    if require_compressed_native:
        extraction = re.search(r":extractNativeLibs\(0x[0-9a-fA-F]+\)=(\S+)", manifest)
        # Omission defaults to extraction. An explicit false is incompatible
        # with compressed .so entries because the linker cannot map them in-place.
        if extraction and extraction.group(1) not in ("true", "0xffffffff", "1"):
            raise ValueError("Compressed native libraries require android:extractNativeLibs=true")


def check_apk(path, require_vulkan=False, require_slint=False, expected_abis=None,
              require_compressed_native=False, max_apk_mib=None):
    file_size = check_apk_size(path, max_apk_mib)
    with ZipFile(path) as apk:
        names = archive_entries(apk)
        if "assets/map-data.js" in names or any(n.startswith("assets/fixtures/") for n in names):
            raise ValueError("Test district bundled with the APK")
        vulkan = require_vulkan or require_slint or expected_abis is not None or require_compressed_native or any(
            re.fullmatch(r"lib/[^/]+/(?:libmaplibre|libsloi_ui)\.so", name) for name in names
        )
        if vulkan:
            check_vulkan_libraries(apk, names, require_slint=require_slint,
                                   expected_abis=expected_abis,
                                   require_compressed_native=require_compressed_native)
            with tempfile.TemporaryDirectory(prefix="sloi-verify-style-") as directory:
                output = Path(directory)
                subprocess.run(["node", str(TOOLS / "prepare_native_map_style.mjs"), str(output)],
                               cwd=ROOT, timeout=30, check=True, capture_output=True)
                additional = {name: output / PurePosixPath(name).name for name in VULKAN_STYLES}
                additional[VULKAN_NOTICE] = ROOT / "native-map/src/main" / VULKAN_NOTICE
                asset_count = check_assets(apk, names, ASSETS, additional)
        else:
            asset_count = check_assets(apk, names, ASSETS)
        check_integrity(apk)
        native = [entry for entry in apk.infolist()
                  if entry.filename.startswith("lib/") and not entry.is_dir()]
        archive_native_size = sum(entry.compress_size for entry in native)
        unpacked_native_size = sum(entry.file_size for entry in native)
    if expected_abis is not None or require_compressed_native:
        aapt2 = find_build_tool("aapt2")
        if not aapt2:
            raise ValueError("Standalone APK verification requires aapt2 from Android SDK build-tools")
        manifest = subprocess.run(
            [aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", str(path.resolve())],
            capture_output=True, text=True, timeout=30, check=True,
        ).stdout
        check_standalone_manifest(manifest, require_compressed_native=require_compressed_native)
    print_apk_result(path, asset_count)
    print(f"APK download: {file_size / 1024**2:.2f} MiB; "
          f"native libraries within APK: {archive_native_size / 1024**2:.2f} MiB; "
          f"native libraries uncompressed (all included ABIs): {unpacked_native_size / 1024**2:.2f} MiB.")


def find_build_tool(name):
    if executable := shutil.which(name):
        return executable
    sdk_dirs = [Path(os.environ[var]) for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT") if os.environ.get(var)]
    properties = ROOT / "local.properties"
    if properties.is_file():
        for line in properties.read_text().splitlines():
            key, _, value = line.partition("=")
            if key.strip() == "sdk.dir" and value.strip():
                sdk_dirs.append(Path(value.strip().replace(r"\:", ":").replace(r"\ ", " ")))
    sdk_dirs.extend([Path.home() / "Android/Sdk", Path.home() / "Library/Android/sdk"])
    filename = name + ((".bat" if name == "apksigner" else ".exe") if os.name == "nt" else "")
    for sdk in sdk_dirs:
        for candidate in sorted((sdk / "build-tools").glob(f"*/{filename}"), reverse=True):
            if candidate.is_file() and os.access(candidate, os.X_OK):
                return str(candidate)
    return None


def signing_certificates(path, apksigner):
    result = subprocess.run([apksigner, "verify", "--print-certs", str(path.resolve())],
                            capture_output=True, text=True, timeout=30)
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})$", result.stdout, re.M)
    if result.returncode or not digests:
        raise ValueError(f"Unable to verify APK signer for {path}")
    return set(digests)


def check_extension_apk(path, extension, aapt2):
    src = ROOT / "extensions" / extension / "src/main"
    with ZipFile(path) as apk:
        names = archive_entries(apk)
        if "AndroidManifest.xml" not in names:
            raise ValueError("Missing AndroidManifest.xml")

        command = [aapt2, "dump", "packagename", str(path.resolve())]
        result = subprocess.run(command, capture_output=True, text=True, timeout=30)
        if result.returncode or not result.stdout.strip():
            raise ValueError("Cannot read APK package name: " + result.stderr.strip())
        package = result.stdout.strip()
        if package != EXTENSIONS[extension]:
            raise ValueError(f"Expected package {EXTENSIONS[extension]}, found {package}")

        manifest = subprocess.run([aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", str(path.resolve())],
                                  capture_output=True, text=True, timeout=30, check=True).stdout
        if not re.search(r":hasCode\(0x0101000c\)=false\b", manifest):
            raise ValueError("Extension must declare android:hasCode=false")
        if re.search(r"^\s*E: (?:activity|service|provider|receiver|instrumentation|uses-permission)\b", manifest, re.M):
            raise ValueError("Extension declares executable components or permissions")

        if dex := sorted(name for name in names if name.lower().endswith(".dex")):
            raise ValueError("Extension APK contains DEX: " + ", ".join(dex))
        asset_count = check_assets(apk, names, src / "assets")
        # AAPT shortens resource filenames in optimized APKs. Resolve the
        # single installer icon through resources.arsc, never a res/* wildcard.
        table = subprocess.run([aapt2, "dump", "resources", str(path.resolve())],
                               capture_output=True, text=True, timeout=30, check=True).stdout
        resources = set(re.findall(r"drawable/ic_extension\s+\(\) \(file\) (res/[\w/-]+\.xml) type=XML", table))
        if len(resources) != 1 or not resources.issubset(names):
            raise ValueError("Missing extension icon in resources.arsc or APK")
        allowed = APK_METADATA | resources | {name for name in names if APK_SIGNATURE_ENTRY.fullmatch(name)}
        allowed.update(name for name in names if name.startswith("assets/") and not name.endswith("/"))
        directories = {f"{parent}/" for name in allowed for parent in PurePosixPath(name).parents if parent.parts}
        if extra := sorted(names - allowed - directories):
            raise ValueError("Unexpected APK entries: " + ", ".join(extra[:10]))
        check_integrity(apk)
    print_apk_result(path, asset_count)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", type=Path, help="Also run mobile browser tests with this Chromium executable")
    parser.add_argument("--apk", type=Path, help="Also check a built APK against this checkout")
    parser.add_argument("--vulkan", action="store_true", help="Require the integrated Vulkan build when checking --apk")
    parser.add_argument("--slint", action="store_true", help="Require Vulkan with Slint when checking --apk")
    parser.add_argument("--abi", choices=tuple(ANDROID_ELF), action="append",
                        help="Require precisely these ABIs in a standalone --apk; repeat for several ABIs")
    parser.add_argument("--compressed-native", action="store_true",
                        help="Require compressed .so entries and native library extraction in --apk")
    parser.add_argument("--max-apk-mib", type=float, metavar="MIB",
                        help="Fail if --apk is larger than this many MiB on disk")
    parser.add_argument("--extension-apks", type=Path, nargs=2, metavar=("WIND_APK", "SKATE_APK"),
                        help="Also check the wind and skate APKs (requires Android SDK build-tools)")
    args = parser.parse_args()
    if args.vulkan and not args.apk:
        parser.error("--vulkan requires --apk")
    if args.slint and not args.apk:
        parser.error("--slint requires --apk")
    if (args.abi or args.compressed_native or args.max_apk_mib is not None) and not args.apk:
        parser.error("--abi, --compressed-native and --max-apk-mib require --apk")
    if args.abi and len(set(args.abi)) != len(args.abi):
        parser.error("--abi must list distinct ABIs")
    if args.max_apk_mib is not None and (not math.isfinite(args.max_apk_mib) or args.max_apk_mib <= 0):
        parser.error("--max-apk-mib must be finite and positive")
    asset_checks = [
        ["node", "tools/check_assets.mjs"],
        ["node", "tools/patch_maplibre_placement.mjs", "--check"],
        ["node", "tools/prepare_map_fonts.mjs", "--check"],
        [sys.executable, "tools/prepare_slint_icons.py", "--check"],
        [sys.executable, "tools/prepare_material_palette.py", "--check"],
    ]
    commands = asset_checks + [
        [sys.executable, "tools/test_surface_frames.py"],
        [sys.executable, "tools/test_android_libraries.py"],
    ]
    js = sorted(TOOLS.glob("test_*.mjs"))
    commands.extend(["node", str(path)] for path in js)
    browsers = []
    if args.chromium:
        if not args.chromium.is_file():
            parser.error(f"Chromium not found at {args.chromium}")
        browsers = sorted(TOOLS.glob("test_*browser.py"))
        commands.extend([sys.executable, str(path), "--chromium", str(args.chromium.resolve())] for path in browsers)
    if args.extension_apks:
        aapt2, apksigner = find_build_tool("aapt2"), find_build_tool("apksigner")
        if not aapt2 or not apksigner:
            parser.error("--extension-apks requires aapt2 and apksigner from Android SDK build-tools")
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
        try:
            check_apk(args.apk, require_vulkan=args.vulkan, require_slint=args.slint,
                      expected_abis=args.abi, require_compressed_native=args.compressed_native,
                      max_apk_mib=args.max_apk_mib)
        except (BadZipFile, OSError, ValueError, subprocess.SubprocessError) as error:
            failed.append(f"{args.apk}: {error}")
    if args.extension_apks:
        try:
            files = ([args.apk] if args.apk else []) + list(args.extension_apks)
            reference = signing_certificates(files[0], apksigner)
            if not all(signing_certificates(path, apksigner) == reference for path in files[1:]):
                raise ValueError("APK signing certificates differ")
            print(f"Matching APK signers for {len(files)} packages")
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            failed.append(f"APK signatures: {error}")
        for extension, path in zip(EXTENSIONS, args.extension_apks):
            try:
                check_extension_apk(path, extension, aapt2)
            except (BadZipFile, OSError, ValueError, subprocess.SubprocessError) as error:
                failed.append(f"{path}: {error}")
    if failed:
        raise SystemExit("Failed: " + ", ".join(failed))
    print(f"Passed {len(asset_checks)} asset checks, SurfaceFlinger sampler tests, Android library tests, {len(js)} JS suites and {len(browsers)} browser suites.")


if __name__ == "__main__":
    main()
