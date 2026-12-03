// Reproducible, version-locked patch for MapLibre GL JS 4.7.1.
// Keep collision placement current when a moving badge bucket reloads. This
// uses the engine's normal placement, opacity history and reload skipFade.
import fs from 'node:fs';
import crypto from 'node:crypto';

const file = new URL('../app/src/main/assets/vendor/maplibre-gl.js', import.meta.url);
const upstreamSha256 = 'be9633c4d870e26fb37f1cfe5c5a77181667114003ea16207ac7850d8da8add1';
const before = 'const a=this.crossTileSymbolIndex.addLayer(i,l[i.source],t.center.lng);r=r||a;}';
const after = 'const a=this.crossTileSymbolIndex.addLayer(i,l[i.source],t.center.lng);r=r||a;if(a&&i.metadata&&i.metadata["sloi:place-on-reload"]===!0&&l[i.source].some((t=>t.getBucket(i)?.justReloaded)))s=!0;}';
const sha = text => crypto.createHash('sha256').update(text).digest('hex');
const count = (text, part) => text.split(part).length - 1;
const source = fs.readFileSync(file, 'utf8');
if (count(source, after) === 1 && sha(source.replace(after, before)) === upstreamSha256) {
  console.log(`MapLibre placement patch verified: ${sha(source)}`);
} else if (sha(source) === upstreamSha256 && count(source, before) === 1) {
  if (process.argv.includes('--check')) throw Error('MapLibre placement patch is missing');
  const patched = source.replace(before, after);
  fs.writeFileSync(file, patched);
  console.log(`MapLibre placement patch applied: ${sha(patched)}`);
} else throw Error('Unexpected MapLibre bundle: refusing to patch an unknown version');
