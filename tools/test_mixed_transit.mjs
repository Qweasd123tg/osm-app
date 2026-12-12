import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const assets = new URL("../app/src/main/assets/", import.meta.url);
const requests = [];
const window = { navigator: { onLine: false }, fetch: async path => {
  requests.push(path);
  assert.equal(path, "modules/metro-spb.json");
  return new Response(fs.readFileSync(new URL(path, assets)));
} };
const context = vm.createContext({ window, AbortController, TextDecoder, setTimeout, clearTimeout });
for (const module of ["stop-spurs", "modules/metro", "offline-metro", "offline-transit", "modules/routing"]) {
  vm.runInContext(fs.readFileSync(new URL(module + ".js", assets), "utf8"), context, { filename: module + ".js" });
}

const stations = await window.SloiMetro.stationIndex();
const station = name => stations.find(s => s.name === name);
const hub = station("Звёздная");
const entrance = hub.entrances.find(e => e.entranceType === "entrance").coordinates;
const exit = hub.entrances.find(e => e.entranceType === "exit").coordinates;
const terminal = station("Невский проспект").coordinates;
const platform = [entrance[0] - .0012, entrance[1] - .0004];
const origin = [platform[0] - .036, platform[1]];
const stops = { 1: ["Начальная", ...origin], 2: ["У метро", ...platform] };
const line = { id: "24", type: "bus", number: "24", directions: [
  { id: 1, stops: ["1", "2"], seconds: [0, 360] },
  { id: 2, stops: ["2", "1"], seconds: [0, 380] },
] };
window.SloiTransitCatalog = {
  available: () => true, revision: 1, index: async () => ({ routes: [line], stops }),
  route: async id => ({
    RouteId: +id, Number: line.number, TransportType: line.type,
    Directions: line.directions.map(d => ({ Direction: d.id, Items: [{
      Order: 1, StartStopId: +d.stops[0], FinishStopId: +d.stops[1],
      Shape: d.stops.map(key => stops[key].slice(1).join(" ")).join(","),
    }] })),
  }),
};

const same = (a, b) => a[0] === b[0] && a[1] === b[1];
const corner = [platform[0], entrance[1] + .0001];
const path = (a, b) => ({ mode: "walk", distance: 150, duration: 110, startGap: 1, endGap: 2,
  geometry: { type: "LineString", coordinates: [a, corner, b] } });
async function walk(a, b) {
  if ((same(a, platform) && same(b, entrance)) || (same(a, exit) && same(b, platform))) return path(a, b);
  throw Error("Нет прохода");
}
const local = window.SloiLocalRouting = { revision: "graph", walk };
const plan = (reverse = false, preferences = {}, signal) => window.SloiRouting.plan({
  mode: "transit", from: reverse ? terminal : origin, to: reverse ? origin : terminal,
  preferences: { transportTypes: ["bus", "subway"], ...preferences }, signal,
});
const unavailable = promise => assert.rejects(promise, error => error.name === "NoJourneyError"
  || (error.name === "Error" && /не найден|нет подходящ|пакет города/iu.test(error.message)));

for (const reverse of [false, true]) {
  const expected = reverse ? "subway,walk,bus" : "bus,walk,subway";
  const trips = await plan(reverse);
  const trip = trips.find(t => t.legs.map(l => l.type).join() === expected);
  assert.ok(trip, expected);
  assert.ok(trip.local && trip.estimatedDuration);
  assert.equal(trip.transfers, 1);
  assert.equal(trip.walkingDistance, 150);
  assert.equal(trip.duration, trip.legs.reduce((total, leg) => total + leg.duration, trip.transferDuration ?? 0));
  const [bus, crossing, metro] = reverse ? [...trip.legs].reverse() : trip.legs;
  assert.equal(bus.duration, reverse ? 380 : 360);
  assert.equal(crossing.duration, 110);
  assert.deepEqual(structuredClone(crossing.geometry.coordinates),
    structuredClone(reverse ? [exit, corner, platform] : [platform, corner, entrance]));
  assert.equal(metro.stops.at(reverse ? -1 : 0).name, hub.name);
  assert.equal(metro.stops.at(reverse ? 0 : -1).name, "Невский проспект");
  assert.ok(!metro.stops.some(s => s.name === "Фрунзенская"), "Closed station is not a passenger stop");
  assert.equal(trip.geometry.coordinates.length, 3, "No fictitious street-to-platform connector");
  await unavailable(plan(reverse, { directOnly: true }));
  for (const type of ["bus", "subway"]) await unavailable(plan(reverse, { transportTypes: [type] }));
}

await unavailable(window.SloiRouting.plan({
  mode: "transit", from: origin, to: station("Фрунзенская").coordinates,
  preferences: { transportTypes: ["bus", "subway"] },
}));
local.revision = null;
local.walk = async () => null;
await unavailable(plan());
local.revision = "graph";
local.walk = async () => { throw Error("Нет прохода"); };
await unavailable(plan());
// A surface stop over the station pin still needs a path to a real door.
stops[2] = ["Над платформой", ...hub.coordinates];
await unavailable(plan());
stops[2] = ["У метро", ...platform];
local.walk = async (a, b) => ({ ...path(a, b), endGap: 110 });
await unavailable(plan());

// Even an otherwise routable path cannot reverse a one-way vestibule.
local.walk = async (a, b) => {
  if ((same(a, platform) && same(b, exit)) || (same(a, entrance) && same(b, platform))) return path(a, b);
  throw Error("Нет прохода");
};
await unavailable(plan());
await unavailable(plan(true));
local.walk = walk;
stops[2][0] = "У метро (только высадка)";
await unavailable(plan(true));
stops[2][0] = "У метро (только посадка)";
await unavailable(plan());
stops[2][0] = "У метро";

const cancellation = new AbortController();
local.walk = async (a, b) => { cancellation.abort(); return path(a, b); };
await assert.rejects(plan(false, {}, cancellation.signal), { name: "AbortError" });
await assert.rejects(plan(true, {}, cancellation.signal), { name: "AbortError" });
assert.ok(requests.every(path => path === "modules/metro-spb.json"));
console.log("Mixed offline trips OK: bus, verified one-way metro access, reverse, filters, closures and cancellation");
