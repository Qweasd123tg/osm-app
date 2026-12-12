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
const cancel = new AbortController(); cancel.abort();
await assert.rejects(search.search('м Невский', {signal:cancel.signal}),{name:'AbortError'});
center={lat:55.7558,lng:37.6173};
assert.equal((await search.search('Парк Победы')).length,0,'Do not pollute local addresses with another city');
assert.equal((await search.search('м. Парк Победы'))[0].kind,'metro_station');
zoom=2;
assert.equal((await search.search('Садовая'))[0].kind,'metro_station');
const partial=env.SloiTransitSearch.create({metro:env.SloiMetro,stops:{catalog(){throw Error('unavailable')}}});
assert.equal((await partial.search('Садовая'))[0].kind,'metro_station');
console.log('Local transit search OK: stations, entrances, transfers, 70 m platforms, aliases, travel, cancellation');
