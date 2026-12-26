import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const code = fs.readFileSync(new URL('../app/src/main/assets/stop-routes.js', import.meta.url), 'utf8');
const display = {};
const displayContext = vm.createContext({ window: display });
vm.runInContext(code, displayContext);
const label = display.SloiStopRoutes.displayName;
{
  // A catalog can contain thousands of platforms. An official ID only
  // requires measuring its candidate, while a name lookup can discard
  // remote latitude bands before calculating spherical distances.
  const api = display.SloiStopRoutes;
  const query = [30.49, 60];
  const remote = Array.from({ length: 4500 }, (_, i) => ({
    id: String(i + 10), name: 'Товарищеский проспект', coordinates: [30.49, 59.4 + i / 100000],
  }));
  const near = { id: '1', name: 'Товарищеский проспект', coordinates: [30.49, 60 + 20 / 111320] };
  const across = { id: '2', name: near.name, coordinates: [30.49, 60 + 55 / 111320] };
  const candidates = [...remote, across, near];
  const counted = vm.runInContext(`
    let distanceCalls = 0;
    const hypot = Math.hypot;
    Math.hypot = (...args) => { distanceCalls++; return hypot(...args); };
    () => { const calls = distanceCalls; distanceCalls = 0; return calls; }
  `, displayContext);
  assert.equal(api.matchPlatforms({ id: near.id, coordinates: query }, candidates).platform, near);
  assert.equal(counted(), 1);
  assert.equal(api.matchPlatforms({ id: remote[0].id, coordinates: query }, candidates).kind, 'missing');
  assert.equal(counted(), 0);
  assert.equal(api.matchPlatforms({ name: near.name, coordinates: query }, candidates).platform.id, near.id);
  assert.equal(counted(), 2);
  const ambiguous = api.matchPlatforms({ name: near.name, coordinates: query }, candidates, false);
  assert.deepEqual(Array.from(ambiguous.platforms, p => p.id), ['1', '2']);
  assert.equal(counted(), 2);
  vm.runInContext('Math.hypot = hypot', displayContext);
}
assert.equal(label('Конечная станция "Ст. метро "Старая Деревня"'), 'Метро «Старая Деревня»');
assert.equal(label('Конечная станция "Ул. Есенина" (посадки и высадки нет)'), 'Ул. Есенина (посадки и высадки нет)');
assert.equal(display.SloiStopRoutes.terminalName('Конечная станция "Ул. Есенина" (посадки и высадки нет)'), 'Ул. Есенина');
assert.equal(display.SloiStopRoutes.terminalName('А.С. ул. Костюшко, посадки и высадки нет'), 'А.С. ул. Костюшко');
assert.equal(label('СТ. МЕТРО "НЕВСКИЙ ПР."'), 'Метро «Невский пр.»');
assert.equal(label('СТ. МЕТРО "ПЛОЩАДЬ ВОССТАНИЯ"'), 'Метро «Площадь Восстания»');
assert.equal(label('УЛ. ГАЛСТЯНА'), 'Ул. Галстяна');
const covered = (rows, name = 'ТОВАРИЩЕСКИЙ ПР.', transportType = 'bus') => [...display.SloiStopRoutes.coveredStopIds(rows,
  [{ properties: { name, transportType }, geometry: { coordinates: [30.49, 60] } }])];
const sign = (id, meters, name = 'Товарищеский проспект') => [id, name, 30.49, 60 + meters / 111320];
assert.deepEqual(covered([sign('across', 19), sign('same', -7), sign('other', 1, 'Пр. Большевиков')]), ['same']);
assert.deepEqual(covered([sign('far', 29)]), []);
assert.deepEqual(covered([sign('road', 10)], 'ТОВАРИЩЕСКИЙ ПР.', 'tram'), [], 'A tram platform cannot replace a bus stop');
assert.deepEqual(covered([sign('road', 10)], 'ТОВАРИЩЕСКИЙ ПР.', 'trolley'), ['road']);
assert.deepEqual(covered([sign('one', 8), sign('two', -9)]), [], 'Keep both platforms on an ambiguous match');
assert.deepEqual(covered([sign('unknown', 4)], 'Остановка без имени'), []);
assert.deepEqual(covered([sign('station', 10, 'Станция метро «Приморская»')], 'СТ. МЕТРО "ПРИМОРСКАЯ"'), ['station']);
// An A→B journey keeps the city point when the nearby sign serves a
// different mode. Opposite platforms at the same distance are ambiguous.
const journeyStop = { properties: { name: 'ТОВАРИЩЕСКИЙ ПР.', transportType: 'bus' }, geometry: { coordinates: [30.49, 60] } };
const renderedSign = meters => ({ properties: { kind: 'bus_stop', name: 'Товарищеский проспект' },
  geometry: { coordinates: sign('osm', meters).slice(2) } });
const signed = display.SloiStopRoutes.signedJourneyStops;
assert(signed([renderedSign(7)], [journeyStop]).has(journeyStop));
assert.equal(signed([renderedSign(7), renderedSign(-8)], [journeyStop]).size, 0);
assert.equal(signed([renderedSign(7)], [{ ...journeyStop, properties: { ...journeyStop.properties, metro: true } }]).size, 0);
assert.equal(signed([renderedSign(7)], [{ ...journeyStop, properties: { ...journeyStop.properties, transportType: 'tram' } }]).size, 0);
assert.equal(label('Конечная станция "Завод "Северная верфь"'), 'Завод «Северная верфь»');
const portal = 'https://transport.orgp.spb.ru/api/visary/stop';
const north = { Id: 39881, Name: 'УЛ. ГАЛСТЯНА', Latitude: 59.841115, Longitude: 30.319456, TransportType: 'bus' };
const south = { Id: 39882, Name: 'УЛ. ГАЛСТЯНА', Latitude: 59.840687, Longitude: 30.319708, TransportType: 'bus' };
const northOsm = { name: 'улица Галстяна', coordinates: [30.3194262, 59.8411465] };
const southOsm = { name: 'улица Галстяна', coordinates: [30.319661, 59.8406279] };
const route = (id, number, type = 'bus') => ({ Id: String(id), ShortName: String(number), TransportType: type });
const northResponse = { ...north, Routes: [null, route(1306, 11), null] };
const southResponse = { ...south, Routes: [route(1693, 62), null, route(1329, 3), route(1329, 3), route(8, 9, 'unknown')] };

function harness(handler, options = {}) {
  const requests = [];
  const window = { fetch: async (url, init) => {
    requests.push({ url, ...init });
    return handler(url, init);
  } };
  vm.runInNewContext(code, {
    window, AbortController, TextDecoder, URLSearchParams,
    setTimeout: options.setTimeout || setTimeout, clearTimeout,
  });
  return { load: window.SloiStopRoutes.load, requests };
}
const numbers = result => Array.from(result.routes, route => route.number);

{
  const h = harness((url) => Response.json(url.endsWith('/all') ? [south, north] : url.endsWith('/39881') ? northResponse : southResponse));
  assert.deepEqual(numbers(await h.load(northOsm)), ['11']);
  assert.deepEqual(numbers(await h.load(southOsm)), ['3', '62'], 'Opposite platforms must not merge routes');
  assert.deepEqual(h.requests.map(row => row.url), [portal + '/all', portal + '/39881', portal + '/all', portal + '/39882']);
  const body = h.requests[0].body;
  assert.equal(h.requests[0].method, 'POST');
  assert.match(body.get('topLeftLat'), /^59,\d+$/);
  assert.match(body.get('bottomRightLon'), /^30,\d+$/);
  assert.equal(body.get('take'), '50');
  assert.equal(body.has('transportTypes'), false);
  assert.deepEqual(numbers(await h.load({ ...northOsm, id: '39881' })), ['11']);
  assert.equal(h.requests.length, 4, 'A chosen official platform reuses its recent response');
  assert.equal((await h.load({ ...northOsm, id: '39881', coordinates: [30.4, 59.85] })).kind, 'missing',
    'Even a cached response must match the point coordinates');
}

{
  const h = harness(() => Response.json({ ...north, Routes: [route(1306, 11), route(1306, 11), route(1307, 11)] }));
  const result = await h.load({ ...northOsm, id: north.Id });
  assert.deepEqual(Array.from(result.routes, route => route.id), ['1306', '1307'], 'Same-number variants retain distinct exact IDs');
}

{
  const h = harness(url => Response.json(url.endsWith('/all')
    ? [north, { ...south, Latitude: north.Latitude - .0001, TransportType: 'trolley' }]
    : { ...north, Routes: [] }));
  const ambiguous = await h.load(northOsm);
  assert.equal(ambiguous.kind, 'choose');
  assert.deepEqual(Array.from(ambiguous.platforms, row => row.id), ['39881', '39882']);
  assert.equal(h.requests.length, 1, 'Do not silently select a nearby same-name platform');
  assert.equal((await h.load(ambiguous.platforms[0])).routes.length, 0);
  const unknown = await h.load({ ...northOsm, name: 'Другое название' });
  assert.equal(unknown.kind, 'choose', 'Proximity alone does not establish a match');
}

{
  const h = harness(() => new Response(null, { status: 204 }));
  assert.equal((await h.load({ ...northOsm, id: '39881' })).kind, 'missing');
  assert.equal(h.requests[0].url, portal + '/39881', 'Known IDs bypass nearby discovery');
}

{
  const h = harness(() => new Response('busy', { status: 503 }));
  await assert.rejects(h.load(northOsm), /503/);
  const mismatched = harness(() => Response.json(southResponse));
  await assert.rejects(mismatched.load({ ...northOsm, id: '39881' }), /повреждённые/);
  const big = harness(() => new Response('[]', { headers: { 'content-length': '1048577' } }));
  await assert.rejects(big.load(northOsm), /повреждённые/);
  const streamed = harness(() => new Response(' '.repeat(1048577) + '[]'));
  await assert.rejects(streamed.load(northOsm), /повреждённые/);
}

{
  const waitForAbort = (_url, init) => new Promise((_, reject) => init.signal.addEventListener('abort', () => reject(init.signal.reason)));
  const h = harness(waitForAbort);
  const abort = new AbortController();
  const pending = h.load(northOsm, { signal: abort.signal });
  abort.abort();
  await assert.rejects(pending, { name: 'AbortError' });
  assert(h.requests[0].signal.aborted);
  await assert.rejects(h.load(northOsm, { signal: abort.signal }), { name: 'AbortError' });
  assert.equal(h.requests.length, 1);
  const deadline = harness(waitForAbort, { setTimeout: callback => setTimeout(callback, 1) });
  await assert.rejects(deadline.load(northOsm), /не ответил вовремя/);
}
console.log('Stop routes OK: platform identity, opposite directions, ambiguous lookup, response limits, cancellation and separate timeout');
