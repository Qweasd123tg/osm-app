import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const assets = new URL("../app/src/main/assets/", import.meta.url);
const data = fs.readFileSync(new URL("modules/metro-spb.json", assets));
let reads = 0;
const window = { navigator: { onLine: false }, fetch: async path => {
  assert.equal(path, "modules/metro-spb.json");
  reads++;
  return new Response(data);
} };
const context = vm.createContext({ window, AbortController, TextDecoder, setTimeout, clearTimeout });
for (const module of ["modules/metro", "offline-metro"]) {
  vm.runInContext(fs.readFileSync(new URL(module + ".js", assets), "utf8"), context);
}
const { plan } = window.SloiOfflineMetro;
const { lines } = await window.SloiMetro.catalog();
const directory = await window.SloiMetro.stationIndex();
const stations = lines.flatMap(l => l.stations);
const p = name => stations.find(s => s.name === name).coordinates;
const nevsky = p("Невский проспект"), kupchino = p("Купчино"), moskovskaya = p("Московская");
const direct = { from: nevsky, to: kupchino };
const [forward] = await plan(direct);
vm.runInContext(fs.readFileSync(new URL("modules/routing.js", assets), "utf8"), context);
const tripPlan = preferences => window.SloiRouting.plan({ ...direct, mode: "transit", preferences });
assert.equal((await tripPlan())[0].provider, "spb-metro-local");
window.navigator.onLine = true;
assert.equal((await tripPlan({ localOnly: true }))[0].provider, "spb-metro-local");
window.navigator.onLine = false;
window.SloiTransitCatalog = { available: () => true, revision: 1 };
window.SloiOfflineTransit = { plan: async () => [{ provider: "spb-gtfs", duration: 60 }] };
assert.deepEqual(Array.from(await tripPlan(), r => r.provider), ["spb-gtfs", "spb-metro-local"]);
assert.equal((await tripPlan({ transportTypes: ["bus"] })).length, 1);
assert.equal((await tripPlan({ transportTypes: ["subway"] }))[0].provider, "spb-metro-local");
window.SloiOfflineTransit.plan = async () => { throw new Error("Нет автобуса"); };
assert.equal((await tripPlan())[0].provider, "spb-metro-local");
window.SloiOfflineTransit.plan = async () => { window.SloiTransitCatalog.revision++; return []; };
await assert.rejects(tripPlan(), /Пакет изменился/);
delete window.SloiOfflineTransit;
delete window.SloiTransitCatalog;
assert.equal(forward.provider, "spb-metro-local");
assert.ok(forward.local && forward.estimatedDuration && forward.departureTime === null && forward.arrivalTime === null);
assert.equal(forward.walkingDistance, 0);
assert.equal(forward.transfers, 0);
assert.equal(forward.legs.length, 1);
const leg = forward.legs[0];
assert.equal(leg.type, "subway");
assert.equal(leg.routeId, "2");
const names = l => Array.from(l.stops, s => s.name);
const expected = ["Невский проспект", "Сенная площадь", "Технологический институт 2",
  "Московские ворота", "Электросила", "Московская", "Звёздная", "Купчино"];
assert.deepEqual(names(leg), expected);
assert.ok(leg.distance > 12000 && leg.distance < 16000);
assert.equal(leg.duration, Math.round(leg.distance / 10));
assert.ok(leg.geometry.coordinates.length > 40);
assert.deepEqual(leg.geometry.coordinates[0], nevsky);
assert.deepEqual(leg.geometry.coordinates.at(-1), kupchino);
assert.deepEqual(names((await plan({ from: moskovskaya, to: nevsky }))[0].legs[0]), expected.slice(0, 6).reverse());
assert.deepEqual(names((await plan({ from: kupchino, to: nevsky }))[0].legs[0]), expected.slice().reverse());
assert.equal((await plan({ ...direct, preferences: { transportTypes: ["bus"] } })).length, 0);
assert.equal((await plan({ from: p("Фрунзенская"), to: kupchino })).length, 0);
assert.equal((await plan({ from: nevsky, to: nevsky })).length, 0);

const change = { from: kupchino, to: p("Маяковская") };
const [trip] = await plan(change);
assert.equal(trip.transfers, 1);
assert.equal(trip.legs[0].stops.at(-1).name, "Невский проспект");
assert.equal(trip.legs[1].stops[0].name, "Гостиный двор");
assert.equal(trip.duration, trip.legs[0].duration + trip.legs[1].duration + trip.transferDuration);
assert.equal(trip.geometry.coordinates.length, 2, "No invented interchange geometry");
assert.equal((await plan({ ...change, preferences: { directOnly: true } })).length, 0);

for (const line of lines) {
  const from = line.stations[0].coordinates, to = line.stations[1].coordinates;
  const [sample] = await plan({ from, to, preferences: { directOnly: true } });
  assert.equal(sample?.legs[0].routeId, line.id);
}
const doors = directory.find(s => s.name === "Невский проспект").entrances;
const entrance = doors.find(e => e.entranceType === "entrance").coordinates;
const exit = directory.find(s => s.name === "Купчино").entrances.find(e => e.entranceType === "exit").coordinates;
assert.ok((await plan({ from: entrance, to: kupchino })).length);
assert.ok((await plan({ from: nevsky, to: exit })).length);
const street = [nevsky[0] - 0.005, nevsky[1] + 0.002];
assert.equal((await plan({ from: street, to: kupchino })).length, 0);
let walks = 0;
window.SloiLocalRouting = { walk: async (a, b) => {
  walks++;
  if (walks === 1) throw Error("Нет прохода");
  return { distance: 500, duration: 400, geometry: { type: "LineString", coordinates: [a, [a[0], b[1]], b] } };
} };
const [withWalk] = await plan({ from: street, to: kupchino });
assert.equal(withWalk.walkingDistance, 500);
assert.equal(withWalk.legs[0].mode, "walk");
assert.ok(doors.some(e => e.entranceType !== "exit" && e.coordinates === withWalk.legs[0].geometry.coordinates.at(-1)));
window.SloiLocalRouting.walk = async () => null;
assert.equal((await plan({ from: street, to: kupchino })).length, 0);
const controller = new AbortController();
window.SloiLocalRouting.walk = async () => { controller.abort(); return null; };
await assert.rejects(plan({ from: street, to: kupchino, signal: controller.signal }), { name: "AbortError" });
await assert.rejects(plan({ ...direct, signal: controller.signal }), { name: "AbortError" });
window.SloiMetro = { ...window.SloiMetro, journeyGeometry: async () => null };
assert.equal((await plan(direct)).length, 0);
assert.equal(reads, 1);
console.log("Offline metro OK: real snapshot, all six lines, reverse, closure, interchange, walk constraints and cancellation");
