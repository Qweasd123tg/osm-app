import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const code = fs.readFileSync(new URL('../app/src/main/assets/stop-routes.js', import.meta.url), 'utf8');
const stop = { id: '39881', coordinates: [30.319456, 59.841115], name: 'Ул. Галстяна' };
const leg = { type: 'bus', routeId: '1306', routeNumber: '11', stops: [stop],
  boardingTime: Date.parse('2030-07-01T11:31:00+03:00') }; // Monday
let now = Date.parse("2026-12-25T10:00:00+03:00");
class CurrentDate extends Date { static now() { return now; } }
const route = { RouteId: '1306', RouteNumber: '11', TransportType: 'bus' };
const weekday = { ServiceId: '174624', ServiceName: 'Будние дни' };
const weekend = { ServiceId: '174625', ServiceName: 'Выходные дни' };
const departure = (time, service = weekday, direction = false) => ({
  ...route, ...service, Departure: time, Arrival: time, Direction: direction,
});
const frequency = (service = weekday, interval = 444) => ({
  ...route, ...service, StopId: stop.id, StopName: 'УЛ. ГАЛСТЯНА',
  StartTime: '10:00:00', EndTime: '16:00:00', HeadwaySecs: interval,
});
// Real portal field names and examples from stop 39881, with unsorted and
// duplicate rows as observed in the published schedule.
const plan = [departure('11:38:00'), departure('11:31:00'), departure('11:23:00'), departure('11:31:00'),
  departure('11:35:00', weekend), departure('11:25:00', weekend)];
const freq = [frequency(weekend, 546), frequency(), frequency()];

function harness(handler = () => new Response(null, { status: 204 }), options = {}) {
  const requests = [];
  const window = {
    navigator: { onLine: options.online !== false },
    fetch: async (url, init) => {
      requests.push({ url: new URL(url), ...init });
      return handler(requests.at(-1).url, init);
    },
  };
  vm.runInNewContext(code, { window, AbortController, TextDecoder, URLSearchParams, setTimeout, clearTimeout, Date: CurrentDate });
  return { headway: window.SloiStopRoutes.headway, load: window.SloiStopRoutes.load, requests };
}

function deferredHarness() {
  const responses = [];
  const h = harness((url, init) => new Promise(resolve => responses.push(resolve)));
  return { ...h, responses };
}

async function waitForRequests(h, count) {
  for (let i = 0; h.requests.length < count && i < 100; ++i) {
    await new Promise(resolve => setImmediate(resolve));
  }
  assert.equal(h.requests.length, count);
}

{
  const h = harness(url => Response.json(url.pathname.endsWith('/plan') ? plan : freq));
  assert.equal(await h.headway(leg), 444);
  assert.deepEqual(h.requests.map(row => row.url.pathname), ['/api/visary/stop/plan', '/api/visary/stop/frequency']);
  for (const { url, method } of h.requests) {
    assert.equal(url.origin, 'https://transport.orgp.spb.ru');
    assert.equal(url.searchParams.get('stopId'), stop.id);
    assert.equal(url.searchParams.get('routeId'), leg.routeId);
    assert.equal(method, 'GET');
  }
  assert.equal(h.requests[1].url.searchParams.get('direction'), 'false');
  assert.equal(await h.headway({ ...leg, boardingTime: leg.boardingTime + 7 * 60000 }), 444,
    'Another departure in the same period uses cached timetable data');
  assert.equal(h.requests.length, 2);
  assert.equal(await h.headway({ ...leg, boardingTime: leg.boardingTime + 60000 }), null,
    'A nearby departure cannot establish the itinerary service');
  const abort = new AbortController();
  abort.abort();
  await assert.rejects(h.headway(leg, abort.signal), { name: 'AbortError' });
}
{
  const sharedClock = [...plan, departure('11:31:00', weekend), departure('11:41:00', weekend)];
  const h = harness(url => Response.json(url.pathname.endsWith('/plan') ? sharedClock : freq));
  assert.equal(await h.headway(leg), 444, 'Resolve ordinary service classes using Moscow weekday');
  assert.equal(await h.headway({ ...leg, boardingTime: Date.parse('2030-07-06T11:31:00+03:00') }), 546);
  const ambiguous = harness(url => Response.json(url.pathname.endsWith('/plan') ? [
    ...sharedClock, departure('11:31:00', weekday, true),
  ] : freq));
  assert.equal(await ambiguous.headway(leg), null, 'The same service can depart in two directions');
  assert.equal(ambiguous.requests.length, 1);
}
{
  // For today's boarding, the portal's active service wins over an ordinary
  // day class. This supports holidays with a weekend timetable on weekdays.
  const today = new Date(now + 3 * 3600000).toISOString().slice(0, 10);
  const active = { ServiceId: '174626', ServiceName: 'Праздничные дни' };
  const h = harness(url => {
    if (url.pathname.endsWith('/plan')) return Response.json([...plan, departure('11:31:00', active, true)]);
    if (url.pathname.endsWith('/frequency')) return Response.json([frequency(active, 620)]);
    return Response.json({ Id: 39881, Name: 'УЛ. ГАЛСТЯНА', Longitude: stop.coordinates[0],
      Latitude: stop.coordinates[1], TransportType: 'bus',
      Routes: [{ Id: '1306', ShortName: '11', TransportType: 'bus', Direction: true, ...active }] });
  });
  assert.equal(await h.headway({ ...leg, boardingTime: Date.parse(today + 'T11:31:00+03:00') }), 620);
  assert.equal(h.requests.at(-1).url.searchParams.get('direction'), 'true');
}
{
  const h = harness(url => url.pathname.endsWith('/plan') ? Response.json(plan) : new Response('busy', { status: 503 }));
  assert.equal(await h.headway(leg), 420, 'Use next departure gap of matched service if official interval is unavailable');
  assert.equal(await h.headway({ ...leg, boardingTime: Date.parse('2030-07-01T11:38:00+03:00') }), null,
    'Do not wrap to another service day or use another service for the last departure');
  const conflict = harness(url => Response.json(url.pathname.endsWith('/plan') ? plan : [...freq, frequency(weekday, 450)]));
  assert.equal(await conflict.headway(leg), null, 'Contradictory official intervals are ambiguous');
  const unrelated = harness(url => Response.json(url.pathname.endsWith('/plan')
    ? [{ ...departure('11:31:00'), RouteId: '888' }, { ...departure('11:31:00'), TransportType: 'tram' }] : freq));
  assert.equal(await unrelated.headway(leg), null);
  assert.equal(unrelated.requests.length, 1);
}
{
  const h = harness(() => Response.json([]), { online: false });
  assert.equal(await h.headway(leg), null);
  assert.equal(h.requests.length, 0);
  const online = harness();
  for (const invalid of [{ ...leg, type: 'subway' }, { ...leg, routeId: 'invalid' },
    { ...leg, stops: [] }, { ...leg, boardingTime: NaN }]) assert.equal(await online.headway(invalid), null);
  assert.equal(online.requests.length, 0);
}
{
  const abort = new AbortController();
  const h = harness((url, init) => new Promise((_, reject) =>
    init.signal.addEventListener('abort', () => reject(init.signal.reason))));
  const pending = h.headway(leg, abort.signal);
  abort.abort();
  await assert.rejects(pending, { name: 'AbortError' });
  assert.equal(h.requests.length, 1);
  assert(h.requests[0].signal.aborted);
  const big = harness(() => new Response('[]', { headers: { 'content-length': '1048577' } }));
  assert.equal(await big.headway(leg), null);
}

{
  // Viewing three equivalent departures at once should reuse both portal
  // endpoints. Cancelling one view must not disrupt the other consumers.
  const h = deferredHarness(), abort = new AbortController();
  const removed = h.headway(leg, abort.signal);
  const rejected = assert.rejects(removed, { name: 'AbortError' });
  const a = h.headway(leg);
  const b = h.headway({ ...leg, boardingTime: leg.boardingTime + 7 * 60000 });
  assert.equal(h.requests.length, 1);
  h.responses[0](Response.json(plan));
  await waitForRequests(h, 2);
  abort.abort();
  await rejected;
  assert.equal(h.requests[1].signal.aborted, false);
  h.responses[1](Response.json(freq));
  assert.deepEqual(await Promise.all([a, b]), [444, 444]);
  assert.equal(h.requests.length, 2, 'A concurrent group shares one plan and one frequency request');
}
{
  // Card A is destroyed and B immediately opens at the same boarding point.
  // The aborted owner must never receive A's answer or trigger frequency.
  const h = deferredHarness(), abort = new AbortController();
  const first = h.headway(leg, abort.signal);
  const rejected = assert.rejects(first, { name: 'AbortError' });
  abort.abort();
  const second = h.headway({ ...leg, boardingTime: leg.boardingTime + 7 * 60000 });
  await rejected;
  assert.equal(h.requests.length, 1);
  assert.equal(h.requests[0].signal.aborted, false, 'Same-turn handoff keeps one shared request alive');
  h.responses[0](Response.json(plan));
  await waitForRequests(h, 2);
  h.responses[1](Response.json(freq));
  assert.equal(await second, 444);
}
{
  // Simulate a transport that still resolves an aborted fetch. A subsequent
  // fresh request must be independent and the old data must not be cached.
  const h = deferredHarness(), abort = new AbortController();
  const initial = h.headway(leg, abort.signal);
  abort.abort();
  await assert.rejects(initial, { name: 'AbortError' });
  assert(h.requests[0].signal.aborted);
  const fresh = h.headway(leg);
  await waitForRequests(h, 2);
  h.responses[1](Response.json(plan));
  await waitForRequests(h, 3);
  h.responses[2](Response.json([frequency(weekday, 510)]));
  assert.equal(await fresh, 510);
  h.responses[0](Response.json([]));
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(await h.headway(leg), 510);
  assert.equal(h.requests.length, 3, 'A cancelled old response cannot poison the current cache');
}
{
  const h = deferredHarness(), abort = new AbortController();
  const pending = h.headway(leg, abort.signal);
  abort.abort();
  await assert.rejects(pending, { name: 'AbortError' });
  h.responses[0](Response.json(plan));
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(h.requests.length, 1, 'A departed consumer does not trigger a follow-up frequency request');
}
{
  let attempt = 0;
  const h = harness(url => {
    if (url.pathname.endsWith('/plan')) {
      if (++attempt === 1) return new Response('busy', { status: 503 });
      if (attempt === 2) return Response.json({ error: 'invalid timetable' });
      return Response.json(plan);
    }
    return Response.json(freq);
  });
  assert.equal(await h.headway(leg), null);
  assert.equal(await h.headway(leg), null);
  assert.equal(await h.headway(leg), 444);
  assert.deepEqual(h.requests.map(row => row.url.pathname.split('/').at(-1)), ['plan', 'plan', 'plan', 'frequency']);
}
{
  // A temporary frequency failure produces the current departure gap. A
  // later request can still obtain the official period without repeating plan.
  const h = deferredHarness();
  const first = h.headway(leg), second = h.headway(leg);
  h.responses[0](Response.json(plan));
  await waitForRequests(h, 2);
  h.responses[1](new Response('busy', { status: 503 }));
  assert.deepEqual(await Promise.all([first, second]), [420, 420]);
  const retry = h.headway(leg);
  await waitForRequests(h, 3);
  h.responses[2](Response.json(freq));
  assert.equal(await retry, 444);
  assert.deepEqual(h.requests.map(row => row.url.pathname.split('/').at(-1)), ['plan', 'frequency', 'frequency']);
}
{
  const h = harness(url => Response.json(url.pathname.endsWith('/plan') ? plan : freq));
  const initial = now;
  assert.equal(await h.headway(leg), 444);
  now += 5 * 60000;
  assert.equal(await h.headway(leg), 444);
  assert.equal(h.requests.length, 4, 'Expired responses must be fetched again');
  now = initial;
  assert.equal(await h.headway(leg), 444);
  assert.equal(h.requests.length, 6, 'A backwards clock change expires cached data too');
  for (let id = 2000; id < 2016; ++id) await h.headway({ ...leg, routeId: String(id) });
  assert.equal(h.requests.length, 22);
  assert.equal(await h.headway(leg), 444);
  assert.equal(h.requests.length, 24, 'A large set of viewed routes evicts older timetable data');
}
{
  const today = new Date(now + 3 * 3600000).toISOString().slice(0, 10);
  const active = { ServiceId: '174626', ServiceName: 'Праздничные дни' };
  const platform = { Id: stop.id, Name: 'УЛ. ГАЛСТЯНА', Longitude: stop.coordinates[0],
    Latitude: stop.coordinates[1], TransportType: 'bus',
    Routes: [{ Id: '1306', ShortName: '11', TransportType: 'bus', Direction: true, ...active }] };
  const h = deferredHarness();
  const routes = h.load(stop);
  const timetable = h.headway({ ...leg, boardingTime: Date.parse(today + 'T11:31:00+03:00') });
  assert.equal(h.requests.length, 2);
  h.responses[1](Response.json([...plan, departure('11:31:00', active, true)]));
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(h.requests.length, 2, 'The stop card and service discovery share the platform request');
  h.responses[0](Response.json(platform));
  await waitForRequests(h, 3);
  h.responses[2](Response.json([frequency(active, 620)]));
  assert.equal((await routes).routes[0].number, '11');
  assert.equal(await timetable, 620);
  assert.equal((await h.load(stop)).routes.length, 1);
  assert.equal(h.requests.length, 3);
}
console.log('Stop frequency OK: schedules, intervals, LRU/TTL, concurrent consumers, handoff, retry and cancellation');
