#!/usr/bin/env python3
"""Compare pedestrian wind on identical inputs using two isolated revisions.

No Android SDK/device is needed. Java-only mode uses the cached MapLibre
GeoJSON and Gson jars. The optional JNI mode compiles the production pressure
solver and JNI adapter for the host with locked, offline Cargo dependencies.
The worktree and Git branches are never switched.
"""
import argparse
from collections import defaultdict
import json
import math
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
JAVA_ROOT = Path("app/src/vulkan/java/app/sloi/map")
RUST_ROOT = Path("native/layers")
JAVA_FILES = [
    "NativeOutdoorWindField.java", "NativeOutdoorWindMotion.java",
    "NativeOutdoorWindPressure.java", "NativeOutdoorWindSolver.java",
    "NativeWindProjection.java", "NativeWindViewport.java", "NativeWindWalls.java",
]


def run(command, cwd=ROOT, env=None, capture=False):
    return subprocess.run([str(x) for x in command], cwd=cwd, env=env, check=True,
                          stdout=subprocess.PIPE if capture else None)


def source(revision, path):
    if revision == "worktree":
        return (ROOT / path).read_bytes()
    return run(["git", "show", revision + ":" + path.as_posix()], capture=True).stdout


def find_jar(pattern, cache):
    matches = sorted(cache.glob(pattern))
    if not matches:
        raise RuntimeError(f"No dependency matching {pattern} in {cache}. Supply --classpath.")
    return matches[-1]


def classpath(args):
    if args.classpath:
        return args.classpath
    cache = Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle")))
    cache = cache / "caches/modules-2/files-2.1"
    geojson = find_jar("org.maplibre.gl/android-sdk-geojson/*/*/*.jar", cache)
    gson = find_jar("com.google.code.gson/gson/*/*/*.jar", cache)
    return os.pathsep.join(map(str, (geojson, gson)))


def compile_java(revision, root, cp):
    src = root / "java"
    src.mkdir(parents=True)
    files = []
    classic = JAVA_ROOT / "NativeWindClassic.java"
    has_classic = (ROOT / classic).exists() if revision == "worktree" else subprocess.run(
        ["git", "cat-file", "-e", f"{revision}:{classic.as_posix()}"], cwd=ROOT,
        stderr=subprocess.DEVNULL).returncode == 0
    for name in JAVA_FILES + ([classic.name] if has_classic else []):
        target = src / name
        target.write_bytes(source(revision, JAVA_ROOT / name))
        files.append(target)
    fixture = ROOT / "tools/wind-parity/WindParity.java"
    classes = root / "classes"
    classes.mkdir()
    run(["javac", "-encoding", "UTF-8", "--release", "17", "-cp", cp,
         "-d", classes, *files, fixture])
    return classes


def compile_native(revision, root, args, target):
    project = root / "native"
    src = project / "src"
    src.mkdir(parents=True)
    # The Android adapter uses JNI alone. Enable the same module and dependency
    # on the host in the temporary manifest and entrypoint; leave its code intact.
    for name in ("android.rs", "wind.rs", "stops.rs", "lib.rs"):
        data = source(revision, RUST_ROOT / "src" / name)
        if name == "lib.rs":
            data = data.replace(b'#[cfg(target_os = "android")]\nmod android;', b'mod android;')
        (src / name).write_bytes(data)
    manifest = source(revision, RUST_ROOT / "Cargo.toml").decode()
    manifest = manifest.replace('[target.\'cfg(target_os = "android")\'.dependencies]', '')
    (project / "Cargo.toml").write_text(manifest)
    (project / "Cargo.lock").write_bytes(source(revision, RUST_ROOT / "Cargo.lock"))
    cargo = ["cargo"]
    if args.rust_toolchain:
        cargo += ["+" + args.rust_toolchain]
    run([*cargo, "build", "--offline", "--locked", "--release", "--target-dir", target,
         "--jobs", str(args.jobs)], cwd=project)
    native = root / "jni"
    native.mkdir()
    library = target / "release" / "libsloi_layers.so"
    if not library.is_file():
        raise RuntimeError(f"Host library missing: {library}")
    shutil.copyfile(library, native / library.name)
    return native


def snapshots(root, classes, cp, backend, native):
    output = root / ("snapshots-" + backend)
    output.mkdir()
    if backend == "java":
        native = root / "java-fallback"
        native.mkdir()
    print(f"Collecting {root.name} using {backend}", flush=True)
    run(["java", f"-Djava.library.path={native}", "-XX:ActiveProcessorCount=2",
         "-Xmx512m", "-cp", os.pathsep.join((cp, str(classes))),
         "app.sloi.map.WindParity", output, str(backend == "jni").lower()])
    return output


def size_stats(size, difference=0, maximum=0, nonfinite=0):
    return {"count": size, "different": difference, "max_abs": maximum, "nonfinite": nonfinite}


def accumulate(total, next_stats):
    for key in ("count", "different", "nonfinite"):
        total[key] += next_stats[key]
    total["max_abs"] = max(total["max_abs"], next_stats["max_abs"])


def numbers(a, b, kind):
    size = struct.calcsize(kind)
    if len(a) != len(b) or len(a) % size:
        raise AssertionError(f"Different array lengths: {len(a)}, {len(b)} (element {size})")
    count = len(a) // size
    if a == b:
        return size_stats(count)
    stats = size_stats(count)
    for offset in range(0, len(a), size):
        x_bytes = a[offset:offset+size]
        y_bytes = b[offset:offset+size]
        if x_bytes == y_bytes:
            continue
        stats["different"] += 1
        x = struct.unpack(kind, x_bytes)[0]
        y = struct.unpack(kind, y_bytes)[0]
        if math.isfinite(x) and math.isfinite(y):
            stats["max_abs"] = max(stats["max_abs"], abs(x - y))
        elif not (math.isnan(x) and math.isnan(y)) and x != y:
            stats["nonfinite"] += 1
    return stats


def decode_paths(data):
    record = struct.Struct(">qffI")
    position = 0
    paths = {}
    while position < len(data):
        header = data[position:position+record.size]
        identifier, _, _, entries = record.unpack(header)
        position += record.size
        end = position + entries * 4
        if entries % 4 or end > len(data) or identifier in paths:
            raise AssertionError("Invalid or duplicate path record")
        paths[identifier] = (header, data[position:end])
        position = end
    return paths


def path_stats(a, b):
    old, new = decode_paths(a), decode_paths(b)
    common = old.keys() & new.keys()
    stats = {"old": len(old), "new": len(new), "missing": len(old.keys() - new.keys()),
             "added": len(new.keys() - old.keys()), "changed": 0, "length_changed": 0,
             "order_changed": int(list(old) != list(new)),
             "old_vertices": sum(len(path) // 16 for _, path in old.values()),
             "new_vertices": sum(len(path) // 16 for _, path in new.values()),
             "floats": size_stats(0)}
    for identifier in common:
        old_header, old_path = old[identifier]
        new_header, new_path = new[identifier]
        if (old_header, old_path) != (new_header, new_path):
            stats["changed"] += 1
        if len(old_path) != len(new_path):
            stats["length_changed"] += 1
        # Max difference at corresponding vertex indices. For differently
        # sized paths the ID/length counts also preserve the mismatch.
        end = min(len(old_path), len(new_path))
        accumulate(stats["floats"], numbers(old_path[:end], new_path[:end], ">f"))
    return stats


def paths_changed(stats):
    return stats["added"] + stats["missing"] + stats["changed"] + stats["order_changed"] != 0


def compare(old, new):
    cases = sorted(p.name for p in old.iterdir())
    if cases != sorted(p.name for p in new.iterdir()):
        raise AssertionError("Different fixture cases")
    sums = defaultdict(lambda: size_stats(0))
    paths = defaultdict(lambda: {"old": 0, "new": 0, "missing": 0, "added": 0,
                                 "changed": 0, "length_changed": 0, "order_changed": 0,
                                 "old_vertices": 0, "new_vertices": 0, "floats": size_stats(0)})
    details = {}
    for case in cases:
        a, b = old / case, new / case
        names = sorted(p.name for p in a.iterdir())
        if names != sorted(p.name for p in b.iterdir()):
            raise AssertionError(f"Different output files in {case}")
        mismatches = {}
        for name in names:
            x, y = (a/name).read_bytes(), (b/name).read_bytes()
            if name.endswith(".paths"):
                stats = path_stats(x, y)
                for key in stats:
                    if key == "floats":
                        accumulate(paths[name][key], stats[key])
                    else:
                        paths[name][key] += stats[key]
                if paths_changed(stats):
                    mismatches[name] = stats
                continue
            kind = {".b": ">B", ".f": ">f", ".d": ">d"}[Path(name).suffix]
            stats = numbers(x, y, kind)
            if name == "sample-mask.b":
                # Individual bit counts identify changed wall/obstacle/ray
                # classification even when several bits in one sample differ.
                delta = [u ^ v for u, v in zip(x, y)]
                flags = ["raster-solid", "public-missing", "public-solid", "wall-contained",
                         "sample-moving", "wall-clear", "ray-occluded", "raster-passable"]
                stats["flags"] = {flag: sum(bool(v & (1 << i)) for v in delta)
                                  for i, flag in enumerate(flags)}
            accumulate(sums[name], stats)
            if stats["different"]:
                mismatches[name] = stats
        if mismatches:
            details[case] = mismatches
    for key, stats in sorted(sums.items()):
        print(f"{key}: {stats['different']}/{stats['count']} changed,"
              f" max abs {stats['max_abs']:.9g}, nonfinite mismatches {stats['nonfinite']}")
    for key, stats in sorted(paths.items()):
        print(f"{key}: {stats['old']} -> {stats['new']} paths,"
              f" {stats['old_vertices']} -> {stats['new_vertices']} vertices,"
              f" added {stats['added']}, missing {stats['missing']}, changed {stats['changed']},"
              f" different order in {stats['order_changed']} cases,"
              f" changed floats {stats['floats']['different']} / {stats['floats']['count']},"
              f" max abs {stats['floats']['max_abs']:.9g}")
    print(f"{len(details)}/{len(cases)} cases with differences")
    if details:
        print(json.dumps(details, indent=2))
    return {"cases": len(cases), "arrays": dict(sums), "paths": dict(paths), "mismatches": details}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", default="v0.7.35", help="Git ref (default v0.7.35)")
    parser.add_argument("--candidate", default="worktree", help="Git ref or worktree (default)")
    parser.add_argument("--backend", choices=["java", "jni", "both"], default="java")
    parser.add_argument("--classpath", help="GeoJSON and Gson JARs separated by the platform classpath separator")
    parser.add_argument("--rust-toolchain", help="Optional rustup toolchain for the host JNI build")
    parser.add_argument("--jobs", type=int, default=2, help="Maximum Cargo build jobs")
    parser.add_argument("--json", type=Path, help="Save comparison report to a JSON file")
    args = parser.parse_args()
    cp = classpath(args)
    backends = ("java", "jni") if args.backend == "both" else (args.backend,)
    report = {"baseline": args.baseline, "candidate": args.candidate, "results": {}}
    with tempfile.TemporaryDirectory(prefix="sloi-wind-parity-") as temporary:
        temp = Path(temporary)
        revisions = {}
        for label, revision in (("baseline", args.baseline), ("candidate", args.candidate)):
            directory = temp / label
            classes = compile_java(revision, directory, cp)
            library = compile_native(revision, directory, args, temp / "cargo") if "jni" in backends else None
            revisions[label] = directory, classes, library
        for backend in backends:
            print(f"Comparing {args.baseline} and {args.candidate} ({backend})", flush=True)
            old, new = (snapshots(directory, classes, cp, backend, library)
                        for directory, classes, library in revisions.values())
            report["results"][backend] = compare(old, new)
    if args.json:
        args.json.write_text(json.dumps(report, indent=2) + "\n")
    return 1 if any(result["mismatches"] for result in report["results"].values()) else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (subprocess.CalledProcessError, AssertionError, OSError, RuntimeError) as exc:
        print(f"Wind comparison failed: {exc}", file=sys.stderr)
        sys.exit(2)
