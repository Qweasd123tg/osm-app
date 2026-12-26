import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const assets = file => new URL('../app/src/main/assets/' + file, import.meta.url);
const files = [];
const env = vm.createContext({
  AbortController, TextDecoder, TextEncoder, setTimeout, clearTimeout,
  fetch: async (file, opts) => {
    const name = String(file);
    assert(['modules/metro-spb.json','modules/bus-stops-spb.json'].includes(name));
    files.push(name);
    return new Response(fs.readFileSync(assets(name)), {headers:{'Content-Type':'application/json'}});
  },
});
for (const name of ['modules/bus-stops.js','modules/metro.js','transit-search.js']) {
  vm.runInContext(fs.readFileSync(assets(name),'utf8'),env);
}
let center = { lng:30.316, lat:59.94 }, zoom = 15;
const search = env.SloiTransitSearch.create({getCenter:()=>center, getZoom:()=>zoom});
assert.equal((await search.search('45')).length,0);
assert.equal((await search.search('трамвай 45')).length,0);
assert.equal(files.length,0);
const metro = await search.search('м. Невский');
assert.equal(metro[0]?.kind,'metro_station');
assert.equal(metro[0]?.name,'Невский проспект');
assert(metro[0].entrances.some(item=>item.ref==='1'));
assert.equal(metro[0].lines[0].id,'2');
const interchange=await search.search('ст. м. Технологический инст');
assert.equal(interchange.length,1);
assert.equal(interchange[0].lines.length,2);
assert(interchange[0].entrances.length);
assert.equal((await search.search('Метро Садовая'))[0].name,'Садовая');
assert.equal((await search.search('м. Спасская'))[0].name,'Спасская');
assert.equal((await search.search('метро Сенная'))[0].name,'Сенная площадь');
assert.equal((await search.search('метро Парк победы'))[0].kind,'metro_station');
const platforms = await search.search('остановка Капитанская улица');
assert(platforms.length >= 2, 'A second platform 443 m away cannot be selected via the 70 m lookup');
assert(platforms.every(item=>item.kind==='bus_stop' && item.subtitle.includes('от центра карты')));
assert.equal((await search.search('Ост. Ул. Ленина'))[0].kind,'bus_stop');
assert.equal((await search.search('Невский пр-т'))[0].kind,'metro_station');
assert.equal(files.length,2, 'Load only local snapshots and reuse the validated indexes');
// Repeated typing should only test candidates with the matching word prefix.
// The actual city snapshot contains thousands of names.
const prefixQueries = [
  ['остановка Капитанская', 'остановка Капитанская улица'],
  ['ост. Ул. Ленина', 'остановка Ленина у'],
];
for (const pair of prefixQueries) {
  for (const text of pair) assert.ok((await search.search(text)).length > 0, text);
}
vm.runInContext(`
  let starts = 0;
  const originalStartsWith = String.prototype.startsWith;
  String.prototype.startsWith = function (prefix) {
    starts++;
    return originalStartsWith.call(this, prefix);
  };
`, env);
const indexed = await search.search('остановка Капитанская улица');
assert.deepEqual(JSON.stringify(indexed), JSON.stringify(platforms));
assert.ok(vm.runInContext('starts', env) < 250, 'A selective prefix must not scan the whole city');
vm.runInContext('String.prototype.startsWith = originalStartsWith', env);
const cancel = new AbortController(); cancel.abort();
await assert.rejects(search.search('м Невский', {signal:cancel.signal}),{name:'AbortError'});
center={lat:55.7558,lng:37.6173};
assert.equal((await search.search('Парк Победы')).length,0,'Do not pollute local addresses with another city');
assert.equal((await search.search('м. Парк Победы'))[0].kind,'metro_station');
zoom=2;
assert.equal((await search.search('Садовая'))[0].kind,'metro_station');
const partial=env.SloiTransitSearch.create({metro:env.SloiMetro,stops:{catalog(){throw Error('unavailable')}}});
assert.equal((await partial.search('Садовая'))[0].kind,'metro_station');
// Platforms often sit across the road, share a public name and have a
// different abbreviated spelling. Surface their actual lines and next stop.
vm.runInContext(fs.readFileSync(assets('stop-routes.js'),'utf8'),env);
const local = {
  stops:{1:['СТ. МЕТРО "НЕВСКИЙ ПР."',30.326,59.935],2:['Ст. метро "Невский проспект"',30.326,59.9352],
    3:['Литейный пр.',30.35,59.94],4:['Большая Конюшенная ул.',30.31,59.939]},
  routes:[{number:'191',type:'bus',directions:[{stops:['1','3']}]},
    {number:'24',type:'bus',directions:[{stops:['1','3']},{stops:['2','4']}]},
    {number:'27',type:'bus',directions:[{stops:['1','3']}]}],
};
center={lng:30.326,lat:59.935};
env.SloiTransitCatalog={revision:1,available:()=>true,index:async()=>local};
const closeStops=await search.search('остановка Невский пр-т');
assert.equal(closeStops.length,2);
assert.equal(closeStops[0].stopId,'1');
assert.equal(closeStops[0].transportType,'bus');
assert.match(closeStops[0].subtitle,/24, 27, 191 → Литейный пр\./);
assert.match(closeStops[1].subtitle,/24 → Большая Конюшенная/);
assert.equal((await search.search('остановка Невский проспект'))[0].stopId,'1');
// Search enrichment is scoped to the index and revision. Even partial
// queries for the same platforms must reuse its service summaries.
let routeScans = 0;
const localRoutes = local.routes;
Object.defineProperty(local, 'routes', { get() { routeScans++; return localRoutes; } });
env.SloiTransitCatalog.revision++;
const first = await search.search('остановка Невский пр');
assert.equal(routeScans,1);
const repeated = await search.search('остановка Невский проспект');
assert.equal(routeScans,1);
assert.equal(repeated[0].subtitle,first[0].subtitle);
center={lng:30.325,lat:59.935};
const moved = await search.search('остановка Невский проспект');
assert.equal(routeScans,1);
assert.notEqual(moved[0].distanceLabel,repeated[0].distanceLabel);
center={lng:30.326,lat:59.935};
localRoutes.push({number:'5',type:'trolley',directions:[{stops:['1','4']}]});
env.SloiTransitCatalog.revision++;
const mixed=(await search.search('остановка Невский проспект'))[0];
assert.equal(routeScans,2, 'Read the updated catalog after a revision change');
assert.equal(mixed.transportType,undefined);
assert.match(mixed.subtitle,/Тб 5, А 24, А 27, А 191/);
assert.ok(!mixed.subtitle.includes('→'), 'No single direction when services diverge');
env.SloiTransitCatalog={revision:3,available:()=>false};
assert.ok((await search.search('остановка Капитанская улица')).every(r=>!r.stopId));
console.log('Local transit search OK: stations, entrances, transfers, 70 m platforms, aliases, travel, cancellation');
