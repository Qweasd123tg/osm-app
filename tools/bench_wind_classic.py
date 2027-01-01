#!/usr/bin/env python3
"""Check all eight classic slices bit for bit, then compare host JVM timings.

No Android runtime. Measures the engine only, not tile, forecast or UI latency.
"""
import argparse
import json
import os
from pathlib import Path
import tempfile

from test_wind_classic import block, cases, classpath, compile_java, grid, run


def fixtures():
    yield from cases()
    # Production grids plus narrow domains, partial row bands and oblique flow.
    for size, sweeps in ((192, 28), (128, 18), (19, 28), (12, 18), (34, 28)):
        g = grid(size, size if size >= 128 else 55, 480 / size)
        buildings = [block(g, x, y, x + max(1, size/18), y + max(2, size/24),
                           20 + (x+y) % 40, 0 if x % 2 else 3.5)
                     for y in range(1, g['height'], max(5, size//11))
                     for x in range(2, size-1, max(6, size//10))]
        for angle in (0, 37, 90, 191.8, 270):
            yield {'name': f'grid-{size}-{angle}', 'grid': g, 'footprints': buildings,
                   'from': angle, 'iterations': sweeps, 'offsets': []}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--baseline', default='v0.7.40')
    parser.add_argument('--candidate', default='worktree')
    parser.add_argument('--classpath')
    args = parser.parse_args()
    cp = classpath(args)
    with tempfile.TemporaryDirectory(prefix='sloi-wind-bench-') as tmp:
        root = Path(tmp)
        scenes = list(fixtures())
        fixture = root / 'cases.json'
        fixture.write_text(json.dumps(scenes))
        expected = sum(case['grid']['width'] * case['grid']['height'] * 8 * 2 * 4 for case in scenes)
        commands = []
        for label, revision in [('before', args.baseline), ('after', args.candidate)]:
            folder = root / label
            folder.mkdir()
            classes = compile_java(revision, folder, cp)
            cmd = ['java', '-XX:ActiveProcessorCount=2', '-Xms192m', '-Xmx384m', '-cp',
                   os.pathsep.join((str(classes), cp)), 'app.sloi.map.WindClassicParity']
            run([*cmd, fixture, folder / 'layers', 'snapshot'])
            commands.append((revision, cmd))
        before, after = ((root / label / 'layers').read_bytes() for label in ('before', 'after'))
        if len(before) != expected or before != after:
            raise SystemExit('Missing or changed classic velocity components')
        print(f'{len(scenes)} scenes, 8 heights: {expected // 4:,} Float32 components bit-identical', flush=True)
        for revision, cmd in commands:
            print(f'Host JVM: {revision}', flush=True)
            run([*cmd, fixture, 'benchmark'])


if __name__ == '__main__':
    main()
