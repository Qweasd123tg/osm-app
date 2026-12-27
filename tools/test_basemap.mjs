import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const source = fs.readFileSync(path.join(root, 'app/src/main/assets/basemap.js'), 'utf8');
const context = { window: { location: { href: 'https://appassets.androidplatform.net/assets/index.html' } }, URL };
vm.createContext(context);
new vm.Script(fs.readFileSync(path.join(root, 'app/src/main/assets/building-info.js'), 'utf8'), { filename: 'building-info.js' }).runInContext(context);
new vm.Script(source, { filename: 'basemap.js' }).runInContext(context);
const api = context.window.SloiBasemap;
{
  // Skip covered/fading tiles, stop at the first usable roof, and retain
  // equivalent coverage when only the sorted API is available.
  let probes = 0, sorts = 0;
  const cache = {
    _tiles: { hidden: { roof: true }, road: {}, house: { roof: true }, last: {} },
    _isIdRenderable(id) { probes++; return id !== 'hidden'; },
    getRenderableIds() { sorts++; return ['road', 'house', 'last']; },
  };
  const roof = tile => tile.roof;
  assert.equal(api.hasRenderableTile(null), false);
  assert.equal(api.hasRenderableTile(cache), true);
  assert.equal(probes, 2);
  probes = 0;
  assert.equal(api.hasRenderableTile(cache, roof), true);
  assert.equal(probes, 3);
  assert.equal(sorts, 0);
  delete cache._isIdRenderable;
  assert.equal(api.hasRenderableTile(cache, roof), true);
  delete cache._tiles.house.roof;
  assert.equal(api.hasRenderableTile(cache, roof), false);
  assert.equal(sorts, 2);
}
const plain = (value) => JSON.parse(JSON.stringify(value));
const light = api.createStyle();
const dark = api.createStyle('dark');
assert.equal(light.version, 8);
assert.deepEqual(Object.keys(light.sources), ['openmaptiles']);
assert.equal(light.sources.openmaptiles.type, 'vector');
assert.equal(light.sources.openmaptiles.url, 'https://tiles.openfreemap.org/planet');
assert.equal(light.sprite, 'https://appassets.androidplatform.net/assets/vendor/ofm-sprite');
assert.equal(light.glyphs, 'https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf');
const glyphUrl = (face, range) => light.glyphs.replace('{fontstack}', face).replace('{range}', range);
const apkPage = context.window.location.href;
const faces = ['Noto Sans Regular', 'Noto Sans Bold', 'Noto Sans Italic'];
const ranges = ['0-255', '256-511', '1024-1279', '1280-1535', '8192-8447', '8448-8703'];
for (const face of faces) for (const range of ranges) {
  const asset = `vendor/map-fonts/${face}/${range}.pbf`;
  assert.ok(fs.statSync(path.join(root, 'app/src/main/assets', asset)).size > 0);
  for (const page of [apkPage, 'http://localhost:8080/demo/index.html?theme=dark#map']) {
    context.window.location.href = page;
    for (const name of [face, encodeURIComponent(face)]) {
      const result = api.transformRequest(glyphUrl(name, range), 'Glyphs');
      assert.deepEqual(plain(result), { url: new URL(asset, page).href });
    }
  }
}
context.window.location.href = apkPage;
// A local stop name (for example «Трамвайный парк № 1») must not
// make an otherwise offline map request another glyph range.
const stopNames = JSON.parse(fs.readFileSync(path.join(root, 'app/src/main/assets/modules/bus-stops-spb.json'), 'utf8'));
const stopChars = new Set(stopNames.stops.map(row => row[1]).join(''));
for (const char of stopChars) {
  const start = Math.floor(char.codePointAt(0) / 256) * 256;
  const range = `${start}-${start + 255}`;
  assert.ok(api.transformRequest(glyphUrl(faces[0], range), 'Glyphs'), `Missing local glyph block ${range} for ${char}`);
}
const known = glyphUrl('Noto%20Sans%20Bold', '0-255');
for (const type of ['Tile', 'Source', 'SpriteImage', 'Glyph', undefined]) {
  assert.equal(api.transformRequest(known, type), undefined);
}
for (const url of [
  known.replace('https:', 'http:'), known.replace('.org/', '.org.evil.test/'),
  known.replace('.org/', '.org:444/'), known.replace('tiles.', 'user@tiles.'),
  known.replace('/fonts/', '/other/../fonts/'), known.replace('/fonts/', '/fonts/%2e%2e/fonts/'),
  known + '?v=2', known + '#id', known + '/more', known.replace('%20', '%2520'),
  glyphUrl('Noto Sans Bold,Other', '0-255'), glyphUrl('Noto Sans Light', '0-255'),
  glyphUrl('Noto Sans Bold', '512-767'), glyphUrl('Noto Sans Bold', '65536-65791'),
  glyphUrl('..', '0-255'), glyphUrl('Noto Sans Bold', '../0-255'),
]) assert.equal(api.transformRequest(url, 'Glyphs'), undefined, url);
assert.equal(new Set(light.layers.map((layer) => layer.id)).size, light.layers.length);
assert.ok(light.layers.length > 80);
function luminance(hex) {
  const rgb=hex.slice(1).match(/../g).map(x=>parseInt(x,16)/255).map(x=>x<=.04045?x/12.92:((x+.055)/1.055)**2.4);
  return .2126*rgb[0]+.7152*rgb[1]+.0722*rgb[2];
}
const contrast=(a,b)=>(Math.max(luminance(a),luminance(b))+.05)/(Math.min(luminance(a),luminance(b))+.05);
for(const theme of ['light','dark']) {
  const layers=api.createStyle(theme).layers;
  const ground=layers.find(l=>l.id===`base-${theme}:background`).paint['background-color'];
  const road=layers.find(l=>l.id===`base-${theme}:highway_major_inner`).paint['line-color'];
  const minor = layers.find(layer => layer.id === `base-${theme}:highway_minor`);
  const widths = minor.paint['line-width'];
  const service = ['==', ['get', 'class'], 'service'];
  assert.deepEqual(plain(widths[widths.indexOf(18)+1]), ['case', service, 3.5, 8]);
  assert.deepEqual(plain(minor.paint['line-opacity'].slice(0, 3)),
    ['case', ['all', service, ['==', ['get', 'brunnel'], 'tunnel']], .3]);
  const vegetation = layers.find(layer => layer.id === `base-${theme}:${theme === 'dark' ? 'landuse_park' : 'park'}`);
  const canopy = layers.find(layer => layer.id === `base-${theme}:landcover_wood`);
  const residential = layers.findIndex(layer => layer.id === `base-${theme}:landuse_residential`);
  const water = layers.findIndex(layer => layer.id === `base-${theme}:water`);
  assert.equal(vegetation['source-layer'], 'landuse', 'Protected districts in the general park source stay excluded');
  assert.deepEqual(plain(vegetation.filter), ['all', ['==', ['geometry-type'], 'Polygon'],
    ['match', ['get', 'class'], ['park', 'garden', 'recreation_ground', 'grass', 'meadow'], true, false]]);
  assert.deepEqual(plain(canopy.filter), ['all', ['==', ['geometry-type'], 'Polygon'],
    ['match', ['get', 'class'], ['wood', 'grass'], true, false]]);
  for (const layer of [vegetation, canopy]) {
    const index = layers.indexOf(layer);
    assert(residential < index && index < water, 'Vegetation stays above residential land and below water');
    assert.equal(layer.paint['fill-opacity'], 1);
    assert.equal(layer.paint['fill-color'], theme === 'dark' ? '#20362e' : '#d8ead7');
  }
  assert(contrast(road,ground)<2.1,`${theme} roads should recede behind the selected route`);
  assert(contrast(theme==='dark'?'#f0ad4e':'#396cc4',ground)>contrast(road,ground)*1.5,'Route colors remain more prominent');
  assert.notEqual(road,'#ffffff');
  const motorwayLabels = layers.find(layer => layer.id === (theme === 'light' ? 'base-light:highway-name-major' : 'base-dark:highway_name_other'));
  assert.equal(motorwayLabels.filter[0], 'any');
  assert.deepEqual(plain(motorwayLabels.filter[2]), ['has', 'local_name']);
  if (theme === 'dark') assert.deepEqual(plain(layers.find(layer => layer.id === 'base-dark:highway_name_motorway').filter.at(-1)), ['has','ref']);
  const owned = layers.filter(layer => layer.id.startsWith(`base-${theme}:`));
  const places = owned.filter(layer => layer['source-layer'] === 'place');
  const visibleAt = zoom => places.filter(layer => (layer.minzoom ?? 0) <= zoom && (layer.maxzoom ?? 24) > zoom);
  assert.deepEqual(plain(visibleAt(2).map(layer => layer.id)), [`base-${theme}:label_country_1`]);
  assert.equal(visibleAt(3).length, 2, 'Second-rank countries appear before small countries and cities');
  assert(visibleAt(10).some(layer => layer.id.endsWith(':label_city')));
  assert.equal(visibleAt(16).length, 0, 'Settlement labels leave space for street addresses');
  assert(places.every(layer => layer.layout['text-transform'] !== 'uppercase'));
  const regional = owned.find(layer => /:(boundary_3|boundary_state)$/.test(layer.id));
  assert.equal(regional.minzoom, 8);
  for (const layer of owned.filter(layer => layer.id.includes('shield'))) {
    assert.deepEqual(plain(layer.filter[1]), ['has', 'ref']);
    assert(!JSON.stringify(layer.filter).includes('["<=",["get","ref_length"]'),
      'Ordinary streets have no numeric ref_length');
  }
  const numbers=layers.find(l=>l.id===`base-${theme}:housenumber`);
  assert.equal(numbers['source-layer'],'housenumber');
  assert.equal(numbers.minzoom,16);
  assert.equal(numbers.layout['text-allow-overlap'],false);
  const building=layers.find(l=>l.id===`base-${theme}:building`).paint['fill-color'];
  assert(contrast(numbers.paint['text-color'],building)>3);
  const roadNames = layers.filter(layer => layer.id.startsWith(`base-${theme}:`)
    && /^highway[-_]name/.test(layer.id.split(':')[1]));
  assert(roadNames.length > 0);
  for (const layer of roadNames) {
    const shield = layer.id.endsWith('motorway');
    assert.equal(layer.layout['text-pitch-alignment'], shield ? 'viewport' : 'map');
    assert.equal(layer.layout['text-rotation-alignment'], shield ? 'viewport' : 'map');
    assert.equal(layer.layout['symbol-placement'], 'line', 'Road names keep their actual road placement');
  }
}
const buildings=context.window.SloiBuildingInfo;
const ring=[[0,0],[10,0],[10,10],[0,10],[0,0]], hole=[[4,4],[6,4],[6,6],[4,6],[4,4]];
const footprint={geometry:{type:'Polygon',coordinates:[ring,hole]}};
const house=(x,y,housenumber)=>({geometry:{type:'Point',coordinates:[x,y]},properties:{housenumber}});
assert.equal(buildings.containedNumber(footprint,[house(5,5,'1'),house(20,8,'2')]),'','Courtyard and neighbouring addresses do not belong to the building');
assert.equal(buildings.containedNumber(footprint,[house(1,1,'12'),house(1,1,'12'),house(11,5,'14')]),'12');
assert.equal(buildings.containedNumber(footprint,[house(1,1,'12'),house(8,8,'14')]),'','An ambiguous address must not be guessed');
assert.deepEqual(plain(buildings.details({house_number:'12 к. 2',street:'Лесной проспект',
  building_type:'apartments',levels:9,height:27,height_source:'levels'})),
  {title:'Лесной проспект, 12 к. 2',address:'Лесной проспект, 12 к. 2',rows:['Многоквартирный дом','Этажей: 9','Высота: ≈ 27 м']});
assert.deepEqual(plain(buildings.details({building_type:'yes',height:4,height_source:'default'})).rows,[]);
assert.deepEqual(plain(buildings.details({name:'Школа',height:180,building_height:462,height_source:'height'},'46')).rows,
  ['Номер дома: 46','Высота: 462 м']);
for (const style of [light, dark]) for (const layer of style.layers) {
  assert.ok(layer.id.startsWith('base-light:') || layer.id.startsWith('base-dark:'));
  assert.notEqual(layer.type, 'raster');
  if (layer.source) assert.equal(layer.source, 'openmaptiles');
  assert.notEqual(layer['source-layer'], 'poi');
  assert.equal(layer.layout.visibility, layer.metadata['sloi:basemap-theme'] === (style === light ? 'light' : 'dark') ? 'visible' : 'none');
  if (layer.layout['text-field']?.[0] === 'coalesce') assert.deepEqual(plain(layer.layout['text-field'][1]), ['get', 'name:ru']);
}
// Returned styles are independent even when the map mutates its own style.
light.layers[0].paint['background-color'] = 'red';
light.sources.openmaptiles.url = 'https://invalid.example/';
assert.notEqual(api.createStyle().layers[0].paint['background-color'], 'red');
assert.equal(api.createStyle().sources.openmaptiles.url, 'https://tiles.openfreemap.org/planet');
const style = api.createStyle();
const hidden = style.layers.find((layer) => layer.id.startsWith('base-dark:'));
hidden.metadata['sloi:basemap-visibility'] = 'none';
style.layers.push({ id: 'custom-route', layout: { visibility: 'visible' } });
style.layers.push({ id: 'base-dark:foreign', layout: { visibility: 'none' } });
let writes = 0;
const map = {
  getStyle: () => style,
  getLayoutProperty: (id, property) => style.layers.find((layer) => layer.id === id).layout[property],
  setLayoutProperty(id, property, value) { writes++; style.layers.find((layer) => layer.id === id).layout[property] = value; },
};
api.applyTheme(map, 'dark');
assert.ok(writes > 0);
assert.equal(map.getLayoutProperty(hidden.id, 'visibility'), 'none');
assert.equal(map.getLayoutProperty('custom-route', 'visibility'), 'visible');
assert.equal(map.getLayoutProperty('base-dark:foreign', 'visibility'), 'none');
const firstWrites = writes;
api.applyTheme(map, 'dark');
assert.equal(writes, firstWrites, 'Unchanged theme must not issue paint/layout work');
api.applyTheme(map, 'light');
assert.equal(style.layers.find((layer) => layer.id.startsWith('base-light:')).layout.visibility, 'visible');
for (const suffix of ['.json', '@2x.json']) {
  const sprite = JSON.parse(fs.readFileSync(path.join(root, `app/src/main/assets/vendor/ofm-sprite${suffix}`), 'utf8'));
  assert.ok(Object.keys(sprite).length > 50);
  for (const layer of api.createStyle().layers) {
    const pattern=layer.paint?.['fill-pattern'];
    if (typeof pattern==='string') assert.ok(sprite[pattern],`Missing bundled fill pattern: ${pattern}`);
    const icon = layer.layout['icon-image'];
    const images = icon?.[0] === 'step' ? icon.slice(2).filter((_, index) => index % 2 === 0) : [icon];
    for (const name of images) {
      if (typeof name === 'string' && name) assert.ok(sprite[name], `Missing bundled icon: ${name}`);
    }
  }
}
for (const suffix of ['.png', '@2x.png']) {
  const png = fs.readFileSync(path.join(root, `app/src/main/assets/vendor/ofm-sprite${suffix}`));
  assert.equal(png.readUInt32BE(0), 0x89504e47);
}
console.log('Basemap OK: vector-only shared source, independent styles, owned theme groups, preserved hidden/custom layers, local sprites and glyphs');
