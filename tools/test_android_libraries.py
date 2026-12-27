"""Validate optional Slint APK libraries and the Android Rust build selection."""

import io
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import build_android_layers as build
import verify


STOP_SYMBOLS = b"Java_app_sloi_map_StopNameLayer_initialize\0Java_app_sloi_map_StopNameLayer_visible\0"
SLINT_SYMBOLS = b"Java_app_sloi_map_SlintDock_frame\0Java_app_sloi_map_SlintDock_release\0"


def elf(abi, alignment=16384, symbols=b""):
    elf_class, machine = verify.ANDROID_ELF[abi]
    header, segment = (64, 56) if elf_class == 2 else (52, 32)
    data = bytearray(header + segment)
    data[:6] = b"\x7fELF" + bytes((elf_class, 1))
    struct.pack_into("<HH", data, 16, 3, machine)
    if elf_class == 2:
        struct.pack_into("<Q", data, 32, header)
        struct.pack_into("<HH", data, 54, segment, 1)
        struct.pack_into("<Q", data, header + 48, alignment)
    else:
        struct.pack_into("<I", data, 28, header)
        struct.pack_into("<HH", data, 42, segment, 1)
        struct.pack_into("<I", data, header + 28, alignment)
    struct.pack_into("<I", data, header, 1)
    return bytes(data) + symbols


def libraries(with_slint):
    result = {}
    for abi in ("arm64-v8a", "x86"):
        result[f"lib/{abi}/{verify.MAP_LIBRARY}"] = elf(abi, 4096 if abi == "x86" else 16384)
        result[f"lib/{abi}/{verify.RUST_LIBRARY}"] = elf(abi, symbols=STOP_SYMBOLS)
        if with_slint:
            result[f"lib/{abi}/{verify.SLINT_LIBRARY}"] = elf(abi, symbols=SLINT_SYMBOLS)
    return result


class ApkTests(unittest.TestCase):
    def verify(self, entries, require_slint=False):
        buffer = io.BytesIO()
        with ZipFile(buffer, "w") as archive:
            for name, data in entries.items():
                archive.writestr(name, data)
            verify.check_vulkan_libraries(archive, set(entries), require_slint=require_slint)

    def test_vulkan_without_slint(self):
        self.verify(libraries(False))

    def test_slint_auto_detected_and_required(self):
        entries = libraries(True)
        self.verify(entries)
        self.verify(entries, require_slint=True)
        with self.assertRaisesRegex(ValueError, "Missing Vulkan libraries"):
            self.verify(libraries(False), require_slint=True)

    def test_slint_requires_all_selected_abis(self):
        entries = libraries(True)
        del entries[f"lib/x86/{verify.SLINT_LIBRARY}"]
        with self.assertRaisesRegex(ValueError, "Missing Vulkan libraries"):
            self.verify(entries)

    def test_unexpected_native_library(self):
        entries = libraries(True)
        entries["lib/x86/libunknown.so"] = elf("x86")
        with self.assertRaisesRegex(ValueError, "Unexpected Vulkan libraries"):
            self.verify(entries)

    def test_slint_jni_and_alignment(self):
        entries = libraries(True)
        path = f"lib/x86/{verify.SLINT_LIBRARY}"
        entries[path] = elf("x86", alignment=4096, symbols=SLINT_SYMBOLS)
        with self.assertRaisesRegex(ValueError, "alignment"):
            self.verify(entries)
        entries[path] = elf("x86", symbols=b"Java_app_sloi_map_SlintDock_frame\0")
        with self.assertRaisesRegex(ValueError, "Missing Slint JNI symbol release"):
            self.verify(entries)


class BuildTests(unittest.TestCase):
    def build(self, component, output, target_dir, abis="arm64-v8a,x86_64", fail=False):
        calls = []

        def fake_build(cargo, abi, args, bin_dir):
            calls.append((cargo, abi, args.component, args.manifest, args.offline))
            if fail and len(calls) == 2:
                raise subprocess.CalledProcessError(1, cargo)
            folder = target_dir / abi
            folder.mkdir(parents=True, exist_ok=True)
            filename = build.COMPONENTS[args.component][1]
            library = folder / filename
            library.write_bytes(filename.encode())
            return library

        argv = ["build_android_layers.py", "--abis", abis, "--output", str(output),
                "--target-dir", str(target_dir), "--toolchain", "1.100.1", "--offline"]
        if component:
            argv.extend(("--component", component))
        with patch("sys.argv", argv), patch.object(build, "ndk_directory", return_value=Path("unused")), \
                patch.object(build, "toolchain_bin", return_value=Path("unused")), \
                patch.object(build, "build_library", side_effect=fake_build):
            build.main()
        return calls

    def test_default_and_slint_outputs(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "jni"
            targets = Path(directory) / "cargo"
            for component, expected in ((None, "layers"), ("slint", "slint")):
                manifest, filename = build.COMPONENTS[expected]
                calls = self.build(component, output, targets)
                self.assertEqual([call[1] for call in calls], ["arm64-v8a", "x86_64"])
                for cargo, abi, name, path, offline in calls:
                    self.assertEqual(cargo, ["cargo", "+1.100.1"])
                    self.assertEqual(name, expected)
                    self.assertEqual(path, build.ROOT / manifest)
                    self.assertTrue(offline)
                    self.assertTrue((output / abi / filename).is_file())
            self.build("slint", output, targets, abis="arm64-v8a")
            self.assertFalse((output / "x86_64" / verify.SLINT_LIBRARY).exists())
            self.assertTrue((output / "x86_64" / verify.RUST_LIBRARY).exists())

    def test_failed_rebuild_keeps_previous_outputs(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "jni"
            targets = Path(directory) / "cargo"
            self.build("slint", output, targets)
            old = output / "arm64-v8a" / verify.SLINT_LIBRARY
            old.write_bytes(b"previous")
            with patch.object(build.argparse.ArgumentParser, "exit", side_effect=SystemExit(1)):
                with self.assertRaises(SystemExit):
                    self.build("slint", output, targets, fail=True)
            self.assertEqual(old.read_bytes(), b"previous")


if __name__ == "__main__":
    unittest.main()
