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
  // VectorTileSource.load: a late TileJSON response or cancellation must
  // never clear the controller, metadata or coverage of the new source.
  // G merges explicit source options with the returned metadata.
  {
    before: 'this.setEventedParent(s);}load(){return e._(this,void 0,void 0,(function*(){this._loaded=!1,this.fire(new e.k("dataloading",{dataType:"source"})),this._tileJSONRequest=new AbortController;try{const t=yield G(this._options,this.map._requestManager,this._tileJSONRequest);this._tileJSONRequest=null,this._loaded=!0,this.map.style.sourceCaches[this.id].clearTiles(),t&&(e.e(this,t),t.bounds&&(this.tileBounds=new W(t.bounds,this.minzoom,this.maxzoom)),this.fire(new e.k("data",{dataType:"source",sourceDataType:"metadata"})),this.fire(new e.k("data",{dataType:"source",sourceDataType:"content"})));}catch(t){this._tileJSONRequest=null,this.fire(new e.j(t));}}))}',
    after: 'this.setEventedParent(s);}load(){return e._(this,void 0,void 0,(function*(){this._loaded=!1;const i=this._tileJSONRequest=new AbortController;this.fire(new e.k("dataloading",{dataType:"source"}));if(this._tileJSONRequest!==i)return;try{const t=yield G(this._options,this.map._requestManager,i);if(this._tileJSONRequest!==i)return;this._loaded=!0,this.map.style.sourceCaches[this.id].clearTiles();if(this._tileJSONRequest!==i)return;t&&(e.e(this,t),this.bounds=t.bounds,this.tileBounds=t.bounds?new W(t.bounds,this.minzoom,this.maxzoom):void 0,this.fire(new e.k("data",{dataType:"source",sourceDataType:"metadata"})),this._tileJSONRequest===i&&this.fire(new e.k("data",{dataType:"source",sourceDataType:"content"})));}catch(t){if(this._tileJSONRequest===i)this.fire(new e.j(t));}finally{if(this._tileJSONRequest===i)this._tileJSONRequest=null;}}))}',
  },
  // VectorTileSource.loadTile: an HTTP 404 in the shared basemap denotes
  // missing coverage. Let SourceCache retain parents and report the tile as
  // errored. A valid, empty HTTP 200 still counts as coverage.
  {
    before: 'if(e&&404!==e.status)throw e;this._afterTileLoadWorkerResponse(t,null);',
    after: 'if(e&&(404!==e.status||this.id==="openmaptiles"))throw e;this._afterTileLoadWorkerResponse(t,null);',
  },
  // SourceCache._loadTile: the upstream 404 branch searches for parents
  // but emits no completion event. Schedule the normal source update after
  // that search, so a missing basemap reaches idle and recovery can react.
  {
    before: 'catch(i){t.state="errored",404!==i.status?this._source.fire(new e.j(i,{tile:t})):this.update(this.transform,this.terrain);}',
    after: 'catch(i){t.state="errored",404!==i.status?this._source.fire(new e.j(i,{tile:t})):(this.update(this.transform,this.terrain),"openmaptiles"===this.id&&!t.aborted&&this._source.fire(new e.k("data",{dataType:"source",tile:t,coord:t.tileID})));}',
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
