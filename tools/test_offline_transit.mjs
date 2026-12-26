import assert from "node:assert/strict";
import "../app/src/main/assets/stop-spurs.js";
import "../app/src/main/assets/route-progress.js";
import "../app/src/main/assets/offline-transit.js";

const { plan } = globalThis.SloiOfflineTransit;
const xy = (x, y = 0) => [30 + x / 55597.5, 60 + y / 111195];
const a = xy(0), mid = xy(2000), b = xy(4000);
const stops = { "1": ["A", ...a], "2": ["Б", ...mid], "3": ["В", ...b], "4": ["Г", ...xy(2020, 80)] };
function line(id, type, ids, seconds) {
  return { id, type, number: id, directions: [{ id: 1, stops: ids.split(""), seconds }] };
}
function data(route) {
  return { RouteId: +route.id, Number: route.number, TransportType: route.type,
    Directions: route.directions.map(d => ({ Direction: d.id,
      Items: d.stops.slice(1).map((to, i) => {
        const from = d.stops[i], p = stops[from].slice(1), q = stops[to].slice(1);
        return { Order: i + 1, StartStopId: +from, FinishStopId: +to, Shape: [p, q].map(v => v.join(" ")).join(",") };
      }) })) };
}
const city = { routes: [], stops };
const catalog = globalThis.SloiTransitCatalog = { revision: 1, index: async () => city,
  route: async id => data(city.routes.find(r => r.id === id)) };
const local = globalThis.SloiLocalRouting = { revision: null, walk: async () => null };
const request = { from: a, to: b };
const direct = line("24", "bus", "123", [0, 420, 830]);
const parallel = line("27", "bus", "123", [0, 400, 810]);
const other = line("9", "trolley", "123");
city.routes = [direct, parallel, other];
const original = structuredClone(city);
const trips = await plan(request);
assert.deepEqual(city, original);
assert.deepEqual(trips.map(t => t.legs[0].routeNumber).sort(), ["24", "27", "9"]);
const trip = trips.find(t => t.legs[0].routeId === "24");
assert.equal(trip.provider, "spb-gtfs");
assert.equal(trip.local, true);
assert.equal(trip.transfers, 0);
assert.equal(trip.duration, 830);
assert.equal(trip.walkingDistance, 0);
assert.equal(trip.arrivalTime, null);
assert.equal(trip.departureTime, null);
assert.equal(trip.estimatedDuration, false);
assert.equal(trip.geometry.type, "MultiLineString");
assert.deepEqual(trip.geometry.coordinates, [[a, mid, b]]);
assert.deepEqual(trip.legs[0].stops.map(s => s.id), ["1", "2", "3"]);
assert.equal(trip.legs[0].label, "Автобус 24");
assert.equal(trips.find(t => t.legs[0].type === "trolley").estimatedDuration, true);
assert.equal(trips.find(t => t.legs[0].type === "trolley").duration, 800);
const tracker = SloiRouteProgress.create(trip);
assert.equal(tracker.update({ longitude: mid[0], latitude: mid[1], accuracy: 4 }).nextStopIndex, 2);
assert.equal((await plan({ ...request, preferences: { transportTypes: ["bus"], directOnly: true } })).length, 2);
await assert.rejects(plan({ ...request, preferences: { transportTypes: ["subway"] } }), /метро/);
await assert.rejects(plan({ from: b, to: a }), { name: "NoJourneyError" });
await assert.rejects(plan({ from: xy(-150), to: b }), /пакет города/);

for (const suffix of ["(посадки нет)", "ПОСАДКИ/ВЫСАДКИ НЕТ", "посадки-высадки нет", "высадки и посадки нет", "ВЫСАДКА"]) {
  stops["1"][0] = "Улица А " + suffix;
  await assert.rejects(plan(request), { name: "NoJourneyError" });
}
stops["1"][0] = "Улица А, посадка";
stops["3"][0] = "Улица В (ПОСАДКА)";
await assert.rejects(plan(request), { name: "NoJourneyError" });
stops["3"][0] = "Улица В, высадка - посадка";
assert.ok((await plan(request)).length > 0);
stops["3"][0] = "В";
stops["1"][0] = "A";
const moved = { from: xy(-100), to: xy(4100) };
let calls = 0, busy = false;
const walk = async (from, to) => {
  assert.equal(busy, false);
  busy = true;
  calls++;
  await Promise.resolve();
  busy = false;
  return { mode: "walk", distance: 120, duration: 90, startGap: 2, endGap: 3,
    geometry: { type: "LineString", coordinates: [from, [(from[0] + to[0]) / 2, from[1] - .0001], to] } };
};
local.walk = walk;
local.revision = "graph";
const approached = await plan(moved);
assert.equal(calls, 2, "Access walks are shared by all services on a platform");
assert.deepEqual(approached[0].legs.map(l => l.mode), ["walk", "transit", "walk"]);
assert.equal(approached[0].walkingDistance, 240);
assert.equal(approached[0].duration, approached[0].legs[1].duration + 180);
assert.equal(approached[0].legs[0].geometry.coordinates.length, 3);
assert.equal(approached[0].attribution.length, 2);
local.walk = async (...args) => ({ ...await walk(...args), endGap: 102 });
await assert.rejects(plan(moved), /пеший путь/);
local.walk = async () => { throw Error("Disconnected component"); };
await assert.rejects(plan(moved), /пеший путь/);

city.routes = [line("1", "bus", "12", [0, 310]), line("2", "tram", "23", [0, 270])];
const [change] = await plan(request);
assert.equal(change.transfers, 1);
assert.equal(change.duration, 580);
assert.equal(change.legs.length, 2);
assert.equal(change.legs[0].stops.at(-1).id, change.legs[1].stops[0].id);
await assert.rejects(plan({ ...request, preferences: { directOnly: true } }), /без пересадок/);
await assert.rejects(plan({ ...request, preferences: { transportTypes: ["bus"] } }), /пакете/);

// A direct bus must not hide a competitive tram-only journey. GTFS ride
// times exclude the wait, so the supposedly slower mode may arrive first.
const directBus = line("100", "bus", "13", [0, 480]);
const firstTram = line("9", "tram", "12", [0, 310]);
const secondTram = line("45", "tram", "23", [0, 290]);
city.routes = [directBus, firstTram, secondTram];
const numbers = journeys => journeys.map(t => t.legs.filter(l => l.mode === "transit").map(l => l.routeNumber).join(","));
assert.deepEqual(numbers(await plan(request)), ["100", "9,45"]);
assert.deepEqual(numbers(await plan({ ...request, preferences: { transportTypes: ["tram"] } })), ["9,45"]);
assert.deepEqual(numbers(await plan({ ...request, preferences: { directOnly: true } })), ["100"]);
// A faster direct tram does dominate the transfer within the same mode.
city.routes.push(line("25", "tram", "13", [0, 500]));
assert.deepEqual(numbers(await plan(request)), ["100", "25"]);
city.routes = [directBus, firstTram, line("45", "trolley", "23", [0, 290])];
assert.deepEqual(numbers(await plan(request)), ["100", "9,45"]);
// Cross-city detours still obey the existing time bounds.
city.routes = [directBus, firstTram, line("45", "tram", "23", [0, 1700])];
assert.deepEqual(numbers(await plan(request)), ["100"]);

city.routes = [line("1", "bus", "12", [0, 310]), line("2", "tram", "43", [0, 270])];
await assert.rejects(plan(request), /пеший путь/);
local.walk = walk;
const [crossing] = await plan(request);
assert.deepEqual(crossing.legs.map(l => l.type), ["bus", "walk", "tram"]);
assert.equal(crossing.duration, 670);
assert.equal(crossing.walkingDistance, 120);
local.walk = async (...args) => ({ ...await walk(...args), distance: 800 });
await assert.rejects(plan(request), { name: "NoJourneyError" });

// The nearest boarding and exit platforms have no viable footpath. Keep
// the same transfer and try the next stop at each end.
stops["5"] = ["Д", ...xy(180)];
stops["6"] = ["Е", ...xy(3820)];
stops["7"] = ["Ж", ...xy(55)];
stops["8"] = ["З", ...xy(3950)];
city.routes = [line("1", "bus", "752", [0, 70, 310]), line("2", "tram", "268", [0, 250, 320])];
local.walk = async (from, to) => to[0] === stops["7"][1] || from[0] === stops["8"][1]
  ? null : { ...await walk(from, to), drawbridge: true };
const [detour] = await plan(request);
assert.equal(detour.drawbridge, true);
assert.equal(detour.legs[1].stops[0].id, "5");
assert.equal(detour.legs[2].stops.at(-1).id, "6");

// Busy corridor with many operators sharing the same platforms. At
// an equal cost, retain the original order of routes and same-stop
// interchanges. Unrelated services across town do not need distances.
const corridor = Array.from({ length: 14 }, (_, i) => {
  const id = String(1000 + i);
  stops[id] = ["Остановка " + id, ...xy(1400 + i * 85)];
  return id;
});
const service = (id, type, path) => ({
  id: String(id), number: String(id), type, directions: [
    { id: 1, stops: path, seconds: path.map((_, i) => i * 60) },
  ],
});
city.routes = [
  ...Array.from({ length: 28 }, (_, i) => service(100 + i, "bus", ["1", ...corridor])),
  ...Array.from({ length: 28 }, (_, i) => service(200 + i, "tram", [...corridor, "3"])),
  ...Array.from({ length: 80 }, (_, i) => service(300 + i, "trolley", Array.from({ length: 12 }, (_, j) => {
    const id = String(2000 + i * 12 + j);
    stops[id] = ["Остановка " + id, ...xy(j * 100, 3200 + i * 100)];
    return id;
  }))),
];
local.walk = walk;
let distanceChecks = 0;
const hypot = Math.hypot;
try {
  Math.hypot = (...args) => { distanceChecks++; return hypot(...args); };
  const busyCorridor = await plan(request);
  assert.deepEqual(numbers(busyCorridor), Array.from({ length: 10 }, (_, i) => "100," + (200 + i)));
  assert.ok(busyCorridor.every(trip => trip.duration === 900 && trip.transfers === 1 && !trip.walkingDistance));
  assert.ok(busyCorridor.every(trip => trip.legs[0].stops.at(-1).id === trip.legs[1].stops[0].id));
  assert.ok(distanceChecks < 3000, "Shared platforms need a bounded number of distance calculations: " + distanceChecks);
} finally {
  Math.hypot = hypot;
}

city.routes = [direct, parallel];
const route = catalog.route;
catalog.route = async id => {
  const result = await route(id);
  if (id === "24") result.Directions[0].Items[0].StartStopId = 7;
  return result;
};
assert.deepEqual((await plan(request)).map(t => t.legs[0].routeNumber), ["27"]);
const abort = new AbortController();
abort.abort();
await assert.rejects(plan({ ...request, signal: abort.signal }), { name: "AbortError" });
catalog.route = async id => { catalog.revision++; return route(id); };
await assert.rejects(plan(request), /Пакет изменился/);
catalog.route = route;
local.walk = async (...args) => { local.revision = "new"; return walk(...args); };
await assert.rejects(plan(moved), /Пакет изменился/);
const duringWalk = new AbortController();
local.walk = async (...args) => { duringWalk.abort(); return walk(...args); };
await assert.rejects(plan({ ...moved, signal: duringWalk.signal }), { name: "AbortError" });
catalog.index = async () => null;
await assert.rejects(plan(request), /пакет транспорта/);
console.log("Offline transit OK: directions, relative times, alternatives, verified walks, transfers, navigation, cancellation and revisions");
