import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const source=fs.readFileSync(new URL('../app/src/main/assets/search-controller.js',import.meta.url),'utf8');
const photon={features:[{geometry:{type:'Point',coordinates:[30.3,59.9]},properties:{name:'Невский',street:'Невский проспект',housenumber:'1',city:'Петербург',country:'Россия'}}]};
const requests=[];
const context={window:{fetch:async(url,options)=>{
  requests.push({url,options});
  const zoom=new URL(url).searchParams.get('zoom');
  // The real endpoint rejects decimals including "15.0", not just fractions.
  if(zoom!==null&&!/^\d+$/.test(zoom))return new Response('{"zoom":"TYPE_CONVERSION_FAILED"}',{status:400});
  return new Response(JSON.stringify(photon));
}},URL,URLSearchParams,AbortController,TextDecoder,setTimeout,clearTimeout};
vm.createContext(context);
vm.runInContext(fs.readFileSync(new URL('../app/src/main/assets/transit-search.js',import.meta.url),'utf8'),context);
vm.runInContext(source,context);
const api=context.window.SloiSearch;
const plain=value=>JSON.parse(JSON.stringify(value));
assert.deepEqual(plain(api.normalizePhoton(photon)),[{name:'Невский',display_name:'Невский, Невский проспект 1, Петербург, Россия',longitude:30.3,latitude:59.9}]);
assert.equal(api.normalizePhoton({features:[...photon.features,...photon.features,{geometry:{type:'Point',coordinates:[null,59.9]},properties:{name:'Bad'}}]}).length,1);
await api.webPlaces('Невский',{center:[30.3,59.9],zoom:15});
assert.equal(new URL(requests[0].url).hostname,'photon.komoot.io');
assert.equal(new URL(requests[0].url).searchParams.get('limit'),'6');
assert.equal(new URL(requests[0].url).searchParams.get('lat'),'59.9');
assert.equal(new URL(requests[0].url).searchParams.has('lang'),false,'Demo does not accept Russian lang parameter');
for(const [zoom,expected]of [[15,15],[14.781,15],[19,18],[100,18],[-10,0],[0,0],[NaN,12],[Infinity,12]]){
  await api.webPlaces('Московская',{center:[30.32,59.9],zoom});
  assert.equal(new URL(requests.at(-1).url).searchParams.get('zoom'),String(expected));
}
const original=photon.features;
const feature=properties=>({geometry:original[0].geometry,properties});
photon.features=[
  feature({name:'Садовая',osm_key:'railway',osm_value:'station'}),
  feature({name:'Садовая аптека',type:'other',street:'Садовая улица',housenumber:'9'}),
  feature({name:'Садовая остановка',osm_key:'highway',osm_value:'bus_stop'}),
  feature({name:'Садовая улица',type:'street'}),
  feature({name:'Дальняя улица',type:'street'}),
  feature({street:'Садовая улица',housenumber:'12',type:'house'}),
];
const names=async query=>plain(await api.webPlaces(query)).map(place=>place.name);
assert.deepEqual(await names('Садов'),['Садовая улица','Садовая аптека','Садовая улица 12','Садовая','Дальняя улица','Садовая остановка']);
assert.equal((await names('ул. Садовая, д. 12'))[0],'Садовая улица 12');
assert.equal(api.normalizePhoton({features:[photon.features[0],
  feature({street:'Невский проспект',housenumber:'1',type:'house'})]}, 'Невский пр-т, д. 1')[0].name, 'Невский проспект 1');
assert.equal((await names('Садовая 1'))[0],'Садовая');
assert.equal((await names('12'))[0],'Садовая');
for(const query of ['метро Садовая','ост. Садовая','ст. м. Садовая','49','49А','Другая улица']) {
  assert.equal((await names(query))[0],'Садовая',query);
}
photon.features=original;
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const letterCalls=[];
const letterSearch=api.create({places:()=>{throw Error('Single-letter route must not search addresses');},
  providers:()=>[{moduleId:'routes',search:async query=>{letterCalls.push(query);return [];}}]});
await letterSearch.submit('А');await letterSearch.submit('a');
assert.deepEqual(letterCalls,['А','a']);letterSearch.dispose();
const calls=[],results=[],errors=[];
let transportResolve;
const control=api.create({debounceMs:5,places:(query,{signal})=>new Promise(resolve=>calls.push({query,signal,resolve})),
  providers:()=>[{moduleId:'spb-bus',search:()=>new Promise(resolve=>transportResolve=resolve)}],
  onResults:value=>results.push(plain(value)),onError:(error,kind)=>errors.push({error,kind})});
control.input('Н');await sleep(10);assert.equal(calls.length,0);
control.compositionStart();control.input('Не');await sleep(10);assert.equal(calls.length,0);
control.compositionEnd('Нев');control.input('Невс');control.input('Невский');await sleep(12);
assert.equal(calls.length,1);assert.equal(calls[0].query,'Невский');
calls[0].resolve([{name:'Street'}]);await sleep(1);
assert.equal(results.at(-1).places[0].name,'Street','Places appear before slow transport response');
const oldTransportResolve=transportResolve;
control.input('Париж');assert(calls[0].signal.aborted);await sleep(12);
oldTransportResolve([{title:'Old route'}]);await sleep(1);assert.equal(results.at(-1).query,'Париж');assert.equal(results.at(-1).transport.length,0);
calls[1].resolve([{name:'Paris'}]);transportResolve([{title:'New route'}]);await sleep(1);
assert.equal(results.at(-1).transport[0].title,'New route');
await control.submit('Париж');assert.equal(calls.length,2,'Repeated complete query uses cache');
control.input('');await sleep(12);assert.equal(calls.length,2);assert.equal(results.at(-1).places.length,0);
control.submit('Отмена');await sleep(1);const pending=calls.at(-1);control.cancel();assert(pending.signal.aborted);
pending.resolve([{name:'Stale'}]);transportResolve([]);await sleep(1);assert.notEqual(results.at(-1).places[0]?.name,'Stale');
control.dispose();control.input('Disposed');await sleep(12);assert.equal(calls.length,3);assert.equal(errors.length,0);
const failed=api.create({places:async()=>{throw Error('Offline');},onError:(error,kind)=>errors.push({error,kind})});
await failed.submit('Невский');assert.equal(errors.at(-1).kind,'places');failed.dispose();

// A completed place response must be reusable before a slow/failing transport
// provider completes, and cached suggestions must appear in the input handler,
// before its debounce or another network request can run.
const instantResults=[],instantCalls=[];
let bias='Петербург',resolveTransport;
const instant=api.create({debounceMs:5,contextKey:()=>bias,
  places:(query,{signal})=>new Promise(resolve=>instantCalls.push({query,signal,resolve})),
  providers:()=>[{moduleId:'slow-bus',search:()=>new Promise(resolve=>resolveTransport=resolve)}],
  onResults:value=>instantResults.push(plain(value))});
instant.input('Невский');await sleep(12);
instantCalls[0].resolve([{name:'Невский проспект',display_name:'Невский проспект, Петербург',longitude:30.3,latitude:59.9}]);
await sleep(1);
instant.input('Невс');
assert.equal(instantResults.at(-1).query,'Невс');
assert.equal(instantResults.at(-1).places[0].name,'Невский проспект','Matching prefix appears synchronously');
instant.input('Пари');
assert.equal(instantResults.at(-1).places.length,0,'Unrelated old results must not be relabelled');
instant.input('Невский');
assert.equal(instantResults.at(-1).places[0].name,'Невский проспект','Place cache does not wait for transport');
await sleep(12);
assert.equal(instantCalls.length,1,'Only incomplete transport is retried, not completed Photon data');
resolveTransport([]);await sleep(1);
const beforeCache=instantCalls.length;
instant.input('НЕВСКИЙ');
assert.equal(instantResults.at(-1).places[0].name,'Невский проспект');
await sleep(12);assert.equal(instantCalls.length,beforeCache,'Exact cache bypasses debounce and providers');
bias='Москва';instant.input('Невский');
assert.equal(instantResults.at(-1).places.length,0,'Cached suggestions belong to their location bias');
await sleep(12);assert.equal(instantCalls.length,2);
instantCalls[1].resolve([]);resolveTransport([]);await sleep(1);
instant.input('Невский');assert.equal(instantResults.at(-1).places.length,0,'Authoritative cached empty result remains empty');
instant.dispose();

const fallbackCalls=[], localMatches=[];
const nearby=api.create({localFirst:context.window.SloiTransitSearch.localPlace,
  places:async q=>{fallbackCalls.push(q);return [{name:q}]},
  providers:()=>[{moduleId:'local',search:async q=>q.includes('Купчино')?[{name:'Местная станция'}]:[]}],
  onResults:value=>localMatches.push(plain(value))});
await nearby.submit('метро Купчино');
assert.equal(localMatches.at(-1).transport[0].name,'Местная станция');
await nearby.submit('Купчино');
await nearby.submit('остановка Незнакомая');
assert.deepEqual(fallbackCalls,['Купчино','остановка Незнакомая']);
nearby.dispose();

// While the phone reads a downloaded address, don't briefly offer a different
// destination with the same name. Explicit route numbers must still be instant.
context.window.SloiOfflinePlacesRevision='installed';
const localFrames=[];
let releaseAddress;
const indexed=api.create({
  places:()=>new Promise(resolve=>{releaseAddress=resolve}),
  providers:()=>[{moduleId:'transit',search:async query=>[{name:query,kind:'metro_station'}]}],
  onResults:value=>localFrames.push(plain(value))});
const street=indexed.submit('Невск');await sleep(10);
assert.equal(localFrames.some(frame=>frame.transport.length),false);
releaseAddress([{name:'Невский проспект'}]);await street;
assert.equal(localFrames.at(-1).places[0].name,'Невский проспект');
assert.equal(localFrames.at(-1).transport.length,1);
const number=indexed.submit('45');await sleep(5);
assert.equal(localFrames.at(-1).transport[0].name,'45');
releaseAddress([]);await number;
const slow=indexed.submit('Московский');await sleep(220);
assert.equal(localFrames.at(-1).transport[0].name,'Московский','A slow address service must not hold the transit list indefinitely');
releaseAddress([]);await slow;
const skip=indexed.submit('Сенная');await sleep(10);
indexed.cancel();const countBefore=localFrames.length;
releaseAddress([]);await skip;await sleep(200);
assert.equal(localFrames.length,countBefore,'A cancelled merge cannot reopen stale suggestions');
indexed.dispose();
delete context.window.SloiOfflinePlacesRevision;

let partialCalls=0;
const partial=api.create({places:async()=>{partialCalls++;return[{name:'Париж'}]},
  providers:()=>[{moduleId:'failed-bus',search:async()=>{throw Error('Bus unavailable')}}]});
await partial.submit('Париж');await partial.submit('Париж');
assert.equal(partialCalls,1,'A failed module cannot invalidate a successful location response');partial.dispose();
// One positive-only geocoder cache, separate transport providers and request lifetimes.
context.window.navigator = { onLine: true };
let revision = 1, transitRevision = 1, area = '30.32,59.91,15', now = 1000;
context.Date = { now: () => now };
const placeCache = api.createPlaceCache(() => [revision, transitRevision]);
const shared = { placeCache, contextKey: () => area };
const firstFrames = [], secondFrames = [], requestsByField = [], blocked = [];
const make = (field, frames) => api.create({ ...shared,
  onResults: value => frames.push(plain(value)),
  providers: () => [{moduleId:'local', search: async () => [{name: field}]}],
  places(query, {signal}) {
    requestsByField.push([field,query]);
    if (query.startsWith('Ждать')) return new Promise(resolve => blocked.push({signal,resolve}));
    if (query === 'Пусто' || !context.window.navigator.onLine) return [];
    if (query === 'Ошибка') throw Error('Offline');
    return [{name:query, longitude:30.3, latitude:59.9}];
  },
});
const first = make('main',firstFrames), second = make('route',secondFrames);
await first.submit('Большая 45');
second.input('большая');
assert.equal(secondFrames.at(-1).places[0].name,'Большая 45');
for (const q of ['45','Большая 4','трамвай 45']) {
  second.input(q);
  assert.deepEqual(secondFrames.at(-1).places,[],q);
}
second.input('  БОЛЬШАЯ   45  ');
assert.equal(secondFrames.at(-1).places[0].name,'Большая 45');
assert.deepEqual(secondFrames.at(-1).transport,[]);
await second.submit('Большая 45');
assert.equal(secondFrames.at(-1).transport[0].name,'route');
assert.equal(requestsByField.length,1);
await second.submit('45'); await first.submit('45');
assert.equal(requestsByField.length,3,'Do not bypass the route catalogue with a numeric endpoint hit');
for (const q of ['Пусто','Ошибка']) {
  const before = requestsByField.length;
  await first.submit(q); await first.submit(q); await second.submit(q);
  assert.equal(requestsByField.length,before+3,'No negative cache');
}
for (const change of [()=>area='30.32,59.91,16', ()=>area='30.98,59.91,16', ()=>revision++, ()=>transitRevision++,
                       ()=>context.window.navigator.onLine=false, ()=>context.window.navigator.onLine=true]) {
  change();
  const before = requestsByField.length;
  second.input('Большая 45');
  assert.deepEqual(secondFrames.at(-1).places,[]);
  await second.submit('Большая 45');
  assert.equal(requestsByField.length,before+1);
}
for (const query of ['Ждать отмены','Ждать смены']) {
  const pending = first.submit(query); await sleep(0);
  if (query === 'Ждать отмены') first.cancel(); else revision++;
  blocked.at(-1).resolve([{name:query}]); await pending;
  assert(blocked.at(-1).signal.aborted);
  second.input(query);
  assert.deepEqual(secondFrames.at(-1).places,[]);
  second.cancel();
}
for (let i=0;i<32;i++) await first.submit('Дом '+i);
second.input('Дом 0'); second.cancel();
await first.submit('Дом 32');
first.dispose();
second.input('Дом 0');
assert.equal(secondFrames.at(-1).places[0].name,'Дом 0','A hit updates LRU order and survives disposal of a single consumer');
second.input('Дом 1');
assert.deepEqual(secondFrames.at(-1).places,[],'The oldest address was evicted');
now += 300001;
second.input('Дом 0');
assert.deepEqual(secondFrames.at(-1).places,[],'Reads do not extend the five-minute TTL');
second.dispose();
console.log('Search controller OK: immediate context-aware exact/prefix cache, independent partial caches, debounce/IME, abort/stale suppression and Photon addresses');
