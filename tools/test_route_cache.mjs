import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const source = name => fs.readFileSync(new URL('../app/src/main/assets/' + name, import.meta.url), 'utf8');
const scripts = ['stop-spurs.js', 'modules/bundled.js'].map(name => new vm.Script(source(name)));
const worker = new vm.Script(source('route-cache.js'));
const stores = new Map();
let now = 1800000000000;
class Clock extends Date { static now() { return now; } }

// Simulate only the asynchronous IDB methods used here. Recreating both VM
// contexts leaves only the synthetic persistent stores, as after a restart.
function request(read) {
  const req = {};
  queueMicrotask(() => { req.result = structuredClone(read()); req.onsuccess?.(); });
  return req;
}
const database = {
  createObjectStore(name) { stores.set(name, new Map()); },
  transaction() {
    const tx = { objectStore(name) {
      const store = stores.get(name);
      return {
        clear: () => store.clear(), delete: key => store.delete(key),
        get: key => request(() => store.get(key)),
        getAll: () => request(() => [...store.values()]),
        put: (value, key = value.key) => store.set(key, structuredClone(value)),
      };
    } };
    setImmediate(() => tx.oncomplete());
    return tx;
  },
};
const indexedDB = { open() {
  const req = { result: database };
  queueMicrotask(() => { if (!stores.size) req.onupgradeneeded(); req.onsuccess(); });
  return req;
} };
class Worker {
  constructor(path) {
    assert.equal(path, 'route-cache.js');
    this.self = { postMessage: data => this.onmessage({ data: structuredClone(data) }) };
    const context = vm.createContext(Object.assign(this.self, { self: this.self, indexedDB, TextEncoder, Date: Clock,
      importScripts(path) {
        assert.equal(path, 'stop-routes.js');
        vm.runInContext(source(path), context);
      } }));
    worker.runInContext(context);
  }
  postMessage(data) { this.self.onmessage({ data: structuredClone(data) }); }
  terminate() {}
}
const json = value => new Response(JSON.stringify(value));
function app(fetch, WorkerClass = Worker, onLine = true) {
  const window = { fetch, Worker: WorkerClass, navigator: { onLine } };
  const context = vm.createContext({ window, AbortController, URL, URLSearchParams, TextDecoder, Date: Clock,
    setTimeout: (fn, ms) => ms === 30000 ? setTimeout(fn, ms).unref() : setTimeout(fn, ms), clearTimeout });
  for (const script of scripts) script.runInContext(context);
  const api = window.SloiBundledModules;
  let factory;
  api.register({ register(_, run) { factory = run; } });
  async function preview(route, direction = 1) {
    let geo;
    await factory({ preview: true, signal: new AbortController().signal, settings: {
      route: route.number, routeId: route.id, transportType: route.type, direction, stops: true,
    }, setGeoJson: (_, data) => { geo = data; } });
    return geo.features;
  }
  return { ...api, search: api.searchProviders[0].search, preview };
}

const selection = { id: '101', number: '45', type: 'tram', stopId: 'PRIVATE' };
function payload(id = '101', type = 'tram') {
  return {
    TransportType: type, Number: '45', RouteId: id, VehicleId: 'PRIVATE',
    Directions: [1, 2].map(Direction => {
      const [start, end] = Direction === 1 ? [30, 31] : [31, 30];
      return { Direction, Extra: 'PRIVATE', Items: [{
        Order: 1, Shape: start + ' 60,' + end + ' 60', GPS: 'PRIVATE',
        StartStopName: 'Пункт ' + start, StartStopId: start, StartStopLatitude: 60, StartStopLongitude: start,
        FinishStopName: 'Пункт ' + end, FinishStopId: end, FinishStopLatitude: 60, FinishStopLongitude: end,
      }] };
    }),
  };
}
let calls = 0;
const live = app(async () => { calls++; return json(payload()); });
const first = await live.loadRoute(selection);
const original = [await live.preview(first), await live.preview(first, 2)];
assert.equal(calls, 1, 'Reuse the exact response when changing directions');
assert.equal(await live.cachedRouteCount(), 1);
const routes = stores.get('routes'), directory = stores.get('directory');
assert(!JSON.stringify([[...routes], [...directory]]).includes('PRIVATE'));
const savedAt = now;
now += 600000;
const offline = app(async () => { throw new Error('offline'); });
const route = await offline.loadRoute(selection);
assert.equal(route.savedAt, savedAt);
assert.deepEqual(structuredClone(route.directions), structuredClone(first.directions));
for (let i = 0; i < 2; i++) assert.deepEqual(structuredClone(await offline.preview(route, i + 1)), structuredClone(original[i]));
assert.equal(directory.get('tram:101').savedAt, savedAt, 'Reading a stored scheme never refreshes its timestamp');
for (const wrong of [{ id: '102' }, { number: '44' }, { type: 'bus' }]) {
  await assert.rejects(offline.loadRoute({ ...selection, ...wrong }), /недоступен/);
}
const partial = [];
await assert.rejects(offline.search('трамвай 45', { onPartial: items => partial.push(...items) }), { hasSavedRoutes: true });
assert.equal(partial.length, 1);
assert.equal(partial[0].settings.routeId, '101');
assert.equal(partial[0].savedAt, savedAt);
assert.match(partial[0].subtitle, /Схема от/);
assert.equal((await offline.search('4'))[0].title, 'Трамвай 45');
await assert.rejects(offline.search('автобус 45'), /недоступен/);
const catalog = app(async () => json(['tram', 'bus'].map(TransportType => ({
  Id: 101, Entity: 'route', Title: '45', Data: JSON.stringify({ TransportType, LongName: 'Парк' }),
}))));
const items = await catalog.search('45');
assert.equal(items.length, 2);
assert(items.every(item => item.subtitle === 'Парк' && !item.savedAt));
let attempts = 0;
const stalled = app((_, options) => new Promise((_, reject) => {
  attempts++;
  options.signal.addEventListener('abort', () => reject(new Error('aborted')));
}), Worker, false);
assert.equal((await stalled.loadRoute(selection)).savedAt, savedAt);
assert.equal((await stalled.search('45'))[0].savedAt, savedAt);
const osm = { coordinates: [30, 60], name: 'пункт 30' };
const known = await stalled.savedStopRoutes({ ...osm, id: 30 });
assert.deepEqual(known, { kind: 'routes', platform: { id: '30', name: 'Пункт 30', coordinates: [30, 60], type: 'tram' },
  routes: [{ id: '101', number: '45', type: 'tram' }] }, 'No forced direction for a shared stop');
assert.deepEqual(await stalled.savedStopRoutes(osm), known);
assert.equal((await stalled.savedStopRoutes({ ...osm, id: 31 })).kind, 'missing', 'Known IDs do not fall back to namesakes');
assert.equal((await stalled.savedStopRoutes({ ...osm, id: 30, coordinates: [30, 60.0007] })).kind, 'missing');
assert.equal((await stalled.savedStopRoutes({ ...osm, id: 30, coordinates: [30, 60.00065] })).kind, 'routes');
assert.equal((await stalled.savedStopRoutes({ ...osm, coordinates: [30, 60.00065] })).kind, 'missing');
assert.equal((await stalled.savedStopRoutes({ ...osm, coordinates: [30, 60.00044] })).kind, 'choose');
assert.equal((await stalled.savedStopRoutes({ ...osm, name: 'Неизвестная' })).kind, 'choose');
const cancelStop = new AbortController();
const pendingStop = stalled.savedStopRoutes(osm, { signal: cancelStop.signal });
cancelStop.abort();
await assert.rejects(pendingStop, { name: 'AbortError' });
await assert.rejects(stalled.savedStopRoutes(osm, { signal: cancelStop.signal }), { name: 'AbortError' });
assert.equal(attempts, 0, 'Airplane mode does not start catalog, stop or geometry requests');
let timedOut = false;
const tunnel = app((_, options) => new Promise((_, reject) => {
  options.signal.addEventListener('abort', () => { timedOut = true; reject(new Error('cancel')); });
}));
assert.equal((await tunnel.loadRoute(selection)).savedAt, savedAt);
assert(timedOut, 'A stalled portal is canceled once the local preview takes over');
const controller = new AbortController();
const canceled = offline.loadRoute(selection, { signal: controller.signal });
controller.abort();
await assert.rejects(canceled, { name: 'AbortError' });

for (const Directions of [null, [{ Direction: 1, Items: [{ Order: 0, Shape: 'bad' }] }]]) {
  let tries = 0;
  const badSchema = app(async () => json(tries++ ? payload() : { ...payload(), Directions }));
  assert.equal((await badSchema.loadRoute(selection)).savedAt, savedAt);
  assert.equal((await badSchema.loadRoute(selection)).savedAt, undefined, 'Invalid portal JSON must not poison retries');
}
const malformed = payload();
malformed.Directions[1].Items[0].Shape = '36 60,400 60';
const incomplete = app(async () => json(malformed));
await incomplete.preview(await incomplete.loadRoute(selection));
assert.equal(await incomplete.cachedRouteCount(), 1);
assert.equal(directory.get('tram:101').savedAt, savedAt, 'A broken reverse direction cannot replace good geometry');
const unavailable = app(async () => json(payload()), class { constructor() { throw new Error('denied'); } });
await unavailable.preview(await unavailable.loadRoute(selection));
assert.equal(await unavailable.cachedRouteCount(), 0);

const twoPlatforms = payload('111', 'bus');
twoPlatforms.Number = '3';
const south = twoPlatforms.Directions[1].Items[0];
south.FinishStopId = 32;
south.FinishStopLatitude = 60.0001;
south.Shape = '31 60,30 60.0001';
const bus = app(async () => json(twoPlatforms));
await bus.preview(await bus.loadRoute({ type: 'bus', id: '111', number: '3' }));
assert.equal(await bus.cachedRouteCount(), 2);
const choose = await stalled.savedStopRoutes(osm);
assert.equal(choose.kind, 'choose');
assert.deepEqual(choose.platforms.map(p => p.id), ['30', '32']);
assert.equal(choose.platforms[0].distance, 0);
assert(choose.platforms[1].distance > 10);
assert.deepEqual((await stalled.savedStopRoutes(choose.platforms[0])).routes,
  [{ type: 'bus', number: '3', id: '111', direction: 1 }, ...known.routes]);
assert.deepEqual((await stalled.savedStopRoutes(choose.platforms[1])).routes,
  [{ type: 'bus', number: '3', id: '111', direction: 2 }], 'Opposite platforms never merge');
assert.equal(attempts, 0);
const reopened = app(async () => { throw new Error('offline'); }, Worker, false);
assert.deepEqual(await reopened.savedStopRoutes(osm), choose, 'An offline restart reconstructs the platform index');
const invalidStop = new AbortController();
invalidStop.abort();
await assert.rejects(reopened.savedStopRoutes(osm, { signal: invalidStop.signal }), { name: 'AbortError' });

const collection = app(async url => json(payload(new URL(url).searchParams.get('routeId'))));
for (let i = 0; i < 41; i++) {
  now += 1000;
  await collection.preview(await collection.loadRoute({ ...selection, id: String(200 + i) }));
}
assert.equal(await collection.cachedRouteCount(), 40);
assert.equal(routes.size, 40);
assert(!routes.has('tram:200') && routes.has('tram:240'));
for (const row of directory.values()) row.bytes = 2 * 1024 * 1024;
assert.equal(await collection.cachedRouteCount(), 6, 'Respect 12 MiB even below count limit');
assert.equal(routes.size, 6);
assert.equal((await stalled.savedStopRoutes(osm)).routes.length, 6, 'Evicted schemes do not appear in the stop index');
routes.set('tram:240', JSON.stringify(payload('239')));
await assert.rejects(offline.loadRoute({ ...selection, id: '240' }), /недоступен/);
assert(!routes.has('tram:240'), 'Discard invalid local identity');
now += 30 * 86400000;
assert.equal((await stalled.savedStopRoutes(osm)).kind, 'missing');
assert.equal(await collection.cachedRouteCount(), 0);
assert.equal(routes.size, 0);
await collection.preview(await collection.loadRoute(selection));
assert.equal(await collection.clearRouteCache(), true);
assert.equal(routes.size, 0);
assert.equal(directory.size, 0);
assert.equal((await stalled.savedStopRoutes(osm)).kind, 'missing');
let complete;
const late = app(() => new Promise(resolve => { complete = resolve; }));
const pending = late.loadRoute(selection);
assert.equal(await late.clearRouteCache(), true);
complete(json(payload()));
await late.preview(await pending);
assert.equal(await late.cachedRouteCount(), 0, 'Responses requested before clear cannot repopulate persistent storage');
console.log('Route cache OK: worker, identity, offline preview, both directions, search, stop lookup, expiry, size and clear');
