// Reproducible, version-locked patches for MapLibre GL JS 4.7.1.
import fs from 'node:fs';
import crypto from 'node:crypto';

const file = new URL('../app/src/main/assets/vendor/maplibre-gl.js', import.meta.url);
const upstreamSha256 = 'be9633c4d870e26fb37f1cfe5c5a77181667114003ea16207ac7850d8da8add1';
const patches = [
  // Run normal placement when a moving badge bucket reloads.
  {
    before: 'const a=this.crossTileSymbolIndex.addLayer(i,l[i.source],t.center.lng);r=r||a;}',
    after: 'const a=this.crossTileSymbolIndex.addLayer(i,l[i.source],t.center.lng);r=r||a;if(a&&i.metadata&&i.metadata["sloi:place-on-reload"]===!0&&l[i.source].some((t=>t.getBucket(i)?.justReloaded)))s=!0;}',
  },
  // SourceCache._updateRetainedTiles: a loading child may reuse a cached
  // ancestor. _addTile consumes that hit synchronously before any fetch.
  {
    before: 't=this.getTile(o),!t&&n&&(t=this._addTile(o)),t)',
    after: 't=this.getTile(o),!t&&(n||(this.id==="openmaptiles"||this.id==="city-street-preview")&&this._cache.has(o))&&(t=this._addTile(o)),t)',
  },
];
const sha = text => crypto.createHash('sha256').update(text).digest('hex');
const source = fs.readFileSync(file, 'utf8');
const undo = text => patches.reduceRight((result, { before, after }) => result.replace(after, before), text);
const upstream = undo(source);
if (sha(upstream) !== upstreamSha256) throw Error('Unexpected MapLibre bundle: refusing to patch an unknown version');

// Accept the original or any complete prefix of the patch sequence, including
// the placement-only bundle shipped in 0.7.5. --check never writes the file.
let patched = upstream, recognized = source === upstream;
for (const { before, after } of patches) {
  if (patched.split(before).length !== 2 || patched.includes(after)) throw Error('Unexpected MapLibre patch site');
  patched = patched.replace(before, after);
  recognized ||= source === patched;
}
if (!recognized || undo(patched) !== upstream) throw Error('Unexpected MapLibre patch sequence');
if (source !== patched) {
  if (process.argv.includes('--check')) throw Error('MapLibre patches are missing');
  fs.writeFileSync(file, patched);
}
console.log(`MapLibre patches ${source === patched ? 'verified' : 'applied'}: ${sha(patched)}`);
