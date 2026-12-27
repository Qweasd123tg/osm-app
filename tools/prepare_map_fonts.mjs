// node tools/prepare_map_fonts.mjs [--check]
// Rebuild with Node 22, npm and curl (tested on Linux x64). --check is offline.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const output = fileURLToPath(new URL('../app/src/main/assets/vendor/map-fonts/', import.meta.url));
const revision = 'ffebf8c1ee449e544955a7e813c54f9b73848eac';
const fonts = {
  Regular: 'b85c38ecea8a7cfb39c24e395a4007474fa5a4fc864f6ee33309eb4948d232d5',
  Bold: 'c976e4b1b99edc88775377fcc21692ca4bfa46b6d6ca6522bfda505b28ff9d6a',
  Italic: '36cff144df01309dab648bea71baff9bb074026914afe63aeacc8bc90b67a28b',
};
const starts = [0, 256, 1024, 1280, 8192, 8448]; // Keep in sync with basemap.js transformRequest.
const checksum = 'fe90a03255bf80c3846020e1cfc3f4141096c3fefb6b7e770214faeaf55f9dd8';

function source(path, sha256) {
  const url = `https://raw.githubusercontent.com/notofonts/noto-fonts/${revision}/${path}`;
  const bytes = execFileSync('curl', ['-fsSL', '--retry', '2', '--max-time', '60', url]);
  if (createHash('sha256').update(bytes).digest('hex') !== sha256) throw Error(`Changed source: ${url}`);
  return bytes;
}

async function prepare(check, dir) {
  let range;
  if (!check) {
    execFileSync('npm', ['install', '--ignore-scripts', '--no-audit', '--no-fund',
      '--cache', join(dir, 'cache'), '--prefix', dir, 'fontnik@0.7.7'], { cwd: dir });
    range = promisify(createRequire(import.meta.url)(join(dir, 'node_modules/fontnik')).range);
  }
  const files = new Map();
  const read = path => readFileSync(join(output, path));
  files.set('NOTICE.txt', check ? read('NOTICE.txt') : Buffer.from(`Noto Sans 2.008
Regular and Bold: Copyright 2015-2021 Google LLC. All Rights Reserved.
Italic: Copyright 2015-2022 Google LLC. All Rights Reserved.

These subsets were converted from the hinted TrueType fonts to MapLibre
SDF glyph blocks using fontnik 0.7.7. The blocks remain under the SIL
Open Font License 1.1 included in OFL.txt.

https://github.com/notofonts/noto-fonts/tree/${revision}/hinted/ttf/NotoSans
`));
  files.set('OFL.txt', check ? read('OFL.txt') :
    source('LICENSE', '0dab92d0544f7b233403f14b84a663bdbfa746982eda629e7f4f9ffe1b036feb'));
  for (const [face, hash] of Object.entries(fonts)) {
    const font = check ? null : source(`hinted/ttf/NotoSans/NotoSans-${face}.ttf`, hash);
    for (const start of starts) {
      const end = start + 255;
      const path = `Noto Sans ${face}/${start}-${end}.pbf`;
      files.set(path, check ? read(path) : await range({font, start, end}));
    }
  }
  const digest = createHash('sha256');
  for (const bytes of files.values()) digest.update(bytes);
  if (digest.digest('hex') !== checksum) throw Error('Unexpected Noto Sans glyphs or license');
  if (!check) for (const [path, bytes] of files) {
    mkdirSync(dirname(join(output, path)), { recursive: true });
    writeFileSync(join(output, path), bytes);
  }
  console.log(`Verified ${files.size - 2} Noto Sans glyph blocks and license notices`);
}

const check = process.argv[2] === '--check';
if (process.argv.length > (check ? 3 : 2)) throw Error('Usage: node tools/prepare_map_fonts.mjs [--check]');
const dir = check ? null : mkdtempSync(join(tmpdir(), 'sloi-map-fonts-'));
try {
  await prepare(check, dir);
} finally {
  if (dir) rmSync(dir, { recursive: true, force: true });
}
