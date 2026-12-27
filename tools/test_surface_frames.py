#!/usr/bin/env python3
"""Synthetic tests of SurfaceFlinger sampling and camera-window accounting."""

import unittest
from subprocess import CompletedProcess
from unittest.mock import patch

from benchmark_native_map import app_package, launch_benchmark, validate_report
from surface_frames import (
    BenchmarkError, MAX_TIMESTAMP, SampleHistory, benchmark_with_samples, clock_offset, find_layer,
    cpu_ticks, memory_kib, parse_clock, parse_latency, process_ids, summarize,
)


class SurfaceFramesTest(unittest.TestCase):
    def test_resource_counters_include_host_and_its_webview_only(self):
        def result(text):
            return CompletedProcess([], 0, text.encode(), b"")

        processes = (result("123\n"), result(
            "    app=ProcessRecord{abc 456:com.google.android.webview:sandboxed_process0:x}\n"
            "    app=ProcessRecord{def 789:unrelated}\n"))
        with patch("surface_frames.adb", side_effect=processes):
            self.assertEqual(process_ids("emulator-5582", "web"), [123, 456])
        with patch("surface_frames.adb", return_value=result("123\n")) as mock:
            self.assertEqual(process_ids("emulator-5582", "sloi"), [123])
            mock.assert_called_once_with("emulator-5582", "shell", "pidof", "app.sloi.map")
        data = "123 (a process) S 0 0 0 0 0 0 0 0 0 0 51 10\n456 (b) R 0 0 0 0 0 0 0 0 0 0 22 2\n"
        with patch("surface_frames.adb", return_value=result(data)):
            self.assertEqual(cpu_ticks("emulator-5582", [123, 456]), 85)
        with patch("surface_frames.adb", return_value=result("TOTAL PSS: 1024 TOTAL RSS: 1780 TOTAL SWAP PSS: 43")):
            self.assertEqual(memory_kib("emulator-5582", [123, 456]), {"pssKiB": 2048, "swapPssKiB": 86})

    def test_layer_selection(self):
        listing = """RequestedLayerState{8601ad4 SurfaceView[app.sloi.lab.vulkan/app.sloi.map.NativeMapActivity](BLAST)#193 parentId=192}
RequestedLayerState{SurfaceView[app.sloi.lab.vulkan/app.sloi.map.NativeMapActivity]#192 parentId=190}
RequestedLayerState{518ca3 SurfaceView[app.sloi.map/app.sloi.map.NativeMapActivity](BLAST)#350 parentId=349}
RequestedLayerState{app.sloi.map/app.sloi.map.NativeMapActivity#348 parentId=347}
RequestedLayerState{Background for 8601ad4 SurfaceView[app.sloi.lab.vulkan/app.sloi.map.NativeMapActivity]#194 parentId=192}
RequestedLayerState{app.sloi.map/app.sloi.map.MainActivity#123 parentId=119}
RequestedLayerState{c923b11 app.sloi.map/app.sloi.map.MainActivity#122 parentId=119}"""
        self.assertEqual(
            find_layer(listing, "vulkan"),
            "8601ad4 SurfaceView[app.sloi.lab.vulkan/app.sloi.map.NativeMapActivity](BLAST)#193",
        )
        self.assertEqual(find_layer(listing, "sloi"),
                         "518ca3 SurfaceView[app.sloi.map/app.sloi.map.NativeMapActivity](BLAST)#350")
        self.assertEqual(find_layer(listing, "web"), "app.sloi.map/app.sloi.map.MainActivity#123")
        self.assertEqual(find_layer("app.sloi.map/app.sloi.map.MainActivity", "web"),
                         "app.sloi.map/app.sloi.map.MainActivity")
        with self.assertRaisesRegex(BenchmarkError, "found 0"):
            find_layer(listing, "opengl")
        with self.assertRaisesRegex(BenchmarkError, "found 2"):
            find_layer(listing + "\napp.sloi.map/app.sloi.map.MainActivity#124", "web")

    def test_native_benchmark_scene(self):
        self.assertEqual(app_package("sloi"), "app.sloi.map")
        self.assertEqual(app_package("opengl"), "app.sloi.lab.opengl")
        response = CompletedProcess([], 0, b"Status: ok\n", b"")
        with patch("benchmark_native_map.adb", return_value=response) as mock:
            launch_benchmark("emulator-5582", app_package("sloi"), "test", "traffic")
            mock.assert_called_once_with(
                "emulator-5582", "shell", "am", "start", "-W", "-n",
                "app.sloi.map/app.sloi.map.NativeMapActivity",
                "--es", "benchmarkId", "test", "--es", "benchmarkScene", "traffic", timeout=60,
            )
        legacy = {"backend": "vulkan", "runs": [{}, {}]}
        validate_report(legacy, "sloi", "base")
        validate_report(legacy, "vulkan", "base")
        with self.assertRaisesRegex(BenchmarkError, "scene"):
            validate_report(legacy, "sloi", "center")
        center = {**legacy, "scene": "center"}
        validate_report(center, "sloi", "center")
        with self.assertRaisesRegex(BenchmarkError, "invalid report"):
            validate_report(center, "opengl", "center")
        traffic = {"backend": "vulkan", "scene": "traffic",
                   "runs": [{"vehicles": 15, "routeFeatures": 2}, {"vehicles": 25, "routeFeatures": 1}]}
        validate_report(traffic, "sloi", "traffic")
        validate_report(traffic, "vulkan", "traffic")
        for bad_run in ([], [{"vehicles": 1, "routeFeatures": 1}],
                        [{}, traffic["runs"][1]],
                        [traffic["runs"][0], {"vehicles": 3, "routeFeatures": 0}],
                        [traffic["runs"][0], {"vehicles": True, "routeFeatures": 1}]):
            with self.assertRaisesRegex(BenchmarkError, "Traffic benchmark"):
                validate_report({**traffic, "runs": bad_run}, "sloi", "traffic")
        with self.assertRaisesRegex(BenchmarkError, "supports only the base"):
            benchmark_with_samples("emulator-5582", "web", scene="center")

    def test_parse_latency_and_overlap(self):
        output = f"16666666\n0 0 0\n1 100 101\n2 {MAX_TIMESTAMP} 103\n4 100 105\n"
        self.assertEqual(parse_latency(output), (16_666_666, {100}))
        history = SampleHistory()
        history.add("16666666\n")
        history.add(output)
        history.add("16666666\n1 100 101\n2 200 201")
        self.assertEqual(history.frames, {100, 200})
        self.assertEqual(history.count, 2)
        history.add("16666666\n3 300 301")
        self.assertEqual(history.breaks, [(200, 300)])
        with self.assertRaisesRegex(BenchmarkError, "clock went backwards"):
            history.add("16666666\n1 100 101\n")
        with self.assertRaisesRegex(BenchmarkError, "refresh period changed"):
            history.add("16666667\n3 300 301")
        with self.assertRaises(BenchmarkError):
            parse_latency("16666666\n3 400")

    def test_device_clock_bracket(self):
        output = "1798356922716451190\n704.45 810.96\n1798356922729842111"
        before = parse_clock(output)
        self.assertEqual(before, 1798356218273146650)
        self.assertEqual(clock_offset(before, before + 2_000_000), before + 1_000_000)
        with self.assertRaisesRegex(BenchmarkError, "offset changed"):
            clock_offset(before, before + 50_000_001)
        with self.assertRaises(BenchmarkError):
            parse_clock("1000000\n0.00 0.00\n60000000")

    def test_motion_windows_only(self):
        offset_ms = 1_700_000_000_000
        period_ms = 20
        starts = [10_000, 13_000, 16_000, 30_000, 33_000, 36_000]
        frames_ms = set(range(9_600, 39_000, period_ms))
        for start in starts[:3]:
            frames_ms.remove(start + 500)
        for start in starts[3:]:
            # One dropped frame every 100ms inside the trimmed window.
            for elapsed in range(240, 2200, 100):
                frames_ms.remove(start + elapsed)

        benchmark = [
            {
                "pitch": pitch,
                "windowsMs": [[offset_ms + start, offset_ms + start + 2400] for start in group],
            }
            for pitch, group in zip((0, 45), (starts[:3], starts[3:]))
        ]
        history = SampleHistory()
        frames = sorted(frames_ms)
        for i in range(0, len(frames), 64):
            dump = "\n".join(
                f"{(ms - 1) * 1_000_000} {ms * 1_000_000} {(ms + 1) * 1_000_000}"
                for ms in frames[max(0, i - 64):i + 64]
            )
            history.add("20000000\n" + dump)
        self.assertEqual(len(history.frames), len(frames_ms))
        flat, tilt = summarize(benchmark, history, offset_ms * 1_000_000)
        self.assertEqual(summarize({"runs": benchmark}, history, offset_ms * 1_000_000), [flat, tilt])
        self.assertAlmostEqual(flat["fps"], 49.5)
        self.assertAlmostEqual(flat["longIntervalFraction"], 1 / 99)
        self.assertEqual(flat["intervals"], 297)
        self.assertEqual(flat["frames"], 300)
        self.assertEqual(flat["p95Ms"], 20)
        self.assertAlmostEqual(tilt["fps"], 40)
        self.assertAlmostEqual(tilt["longIntervalFraction"], 0.25)
        self.assertEqual(tilt["p95Ms"], 40)
        self.assertEqual(tilt["durationMs"], 6000)
        history.breaks = [(18_440_000_000, 29_000_000_000)]
        self.assertEqual(summarize(benchmark, history, offset_ms * 1_000_000), [flat, tilt])
        history.breaks.append((31_100_000_000, 31_320_000_000))
        with self.assertRaisesRegex(BenchmarkError, "overlap"):
            summarize(benchmark, history, offset_ms * 1_000_000)
        history.breaks.clear()
        history.frames = {frame for frame in history.frames if frame < 37_000_000_000}
        with self.assertRaisesRegex(BenchmarkError, "cover the motion window"):
            summarize(benchmark, history, offset_ms * 1_000_000)


if __name__ == "__main__":
    unittest.main()
