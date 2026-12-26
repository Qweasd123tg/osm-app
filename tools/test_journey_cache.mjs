import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const source = fs.readFileSync(process.argv[2] || new URL("../app/src/main/assets/journey-cache.js", import.meta.url), "utf-8");
const spurs = fs.readFileSync(new URL("../app/src/main/assets/stop-spurs.js", import.meta.url), "utf-8");
const modes = ["bus", "tram", "trolley", "subway"];
const input = { from: [30.32, 59.85], to: [30.34, 59.86], mode: "transit",
  preferences: { directOnly: false, localOnly: false, transportTypes: modes } };

function makeRoute(origin, { shifted = false, stop = "Начало", number = "45", minusZero = false } = {}) {
  const coordinates = Array.from({ length: 4000 }, (_, i) =>
    [30.32 + i / 200000, 59.85 + i / 400000]);
  coordinates[0][0] = minusZero ? -0 : 0;
  if (shifted) coordinates.at(-2)[0] += .000001;
  return {
    origin, mode: "transit", provider: "spb-transit", duration: 600, distance: 2300,
    local: false, departureTime: 100, arrivalTime: 200, waitSeconds: 60, transfers: 0,
    walkingDistance: 0, attribution: [],
    legs: [{
      mode: "transit", type: "bus", routeId: "100", routeNumber: number, distance: 2300,
      duration: 540, label: "Автобус", waitAfter: 60, boardingTime: 100, headwaySeconds: 600,
      geometry: { type: "LineString", coordinates },
      stops: [{ id: "10", name: stop, coordinates: coordinates[0] }],
    }],
  };
}
function row(routes) {
  const savedAt = Date.now() - 1000;
  return { savedAt, expiresAt: savedAt + 60000, routes };
}
function harness(get, collide = false) {
  let keyChars = 0, keys = 0, clears = 0;
  const requests = [];
  const window = { SloiJourneyStore: {
    get(key) {
      const types = JSON.parse(key)[6];
      requests.push(types.join(","));
      return get(types);
    },
    clear() { clears++; return Promise.resolve(true); },
  } };
  const json = { parse: JSON.parse, stringify(value) {
    const serialized = JSON.stringify(value);
    if (Array.isArray(value?.[0])) {
      keys++;
      keyChars += serialized.length;
    }
    return serialized;
  } };
  vm.runInNewContext(spurs + "\n" + (collide ? "Math.imul = () => 0;\n" + source : source),
    { window, JSON: json, Date, setTimeout, clearTimeout });
  return { cache: window.SloiJourneyCache, requests, stats: () => ({ keys, keyChars, clears }) };
}

{
  const legacy = makeRoute("legacy");
  const west = [30.32, 59.85], join = [30.321, 59.85], east = [30.322, 59.85];
  const platform = [30.321, 59.850101];
  const shape = [west, join, [30.321, 59.8501], join, east];
  legacy.legs[0].geometry.coordinates = shape;
  legacy.legs[0].stops = [west, platform, east].map(coordinates => ({ name: "Остановка", coordinates }));
  const h = harness(types => types.length === 4 ? row([legacy]) : null);
  const [result] = await h.cache.offlinePath(input);
  assert.deepEqual(Array.from(result.legs[0].geometry.coordinates), [west, join, east]);
  assert.equal(result.geometry.coordinates[0], result.legs[0].geometry.coordinates);
  assert.deepEqual(result.legs[0].stops[1].coordinates, platform);
  assert.equal(legacy.legs[0].geometry.coordinates.length, 5, "Do not rewrite the old record");
}

for (const collide of [false, true]) {
  let completeFirst;
  const first = new Promise(resolve => { completeFirst = resolve; });
  const h = harness(types => {
    if (!types.includes("bus")) return null;
    if (types.length === 4) return first;
    if (types.join(",") === "bus,tram,trolley") return row([
      makeRoute("duplicate", { minusZero: true }),
      makeRoute("different-stop", { stop: "Площадь" }),
      makeRoute("different-number", { number: "46" }),
    ]);
    return row([makeRoute("other-duplicate")]);
  }, collide);
  const pending = h.cache.offlinePath(input);
  assert.equal(h.requests.length, 15, "all subset reads remain concurrent even if the first one stalls");
  // Ensure the surface-only and single-mode replies can arrive first. The
  // full-query itinerary is still chosen as the first physical path.
  await new Promise(resolve => setImmediate(resolve));
  completeFirst(row([makeRoute("first"), makeRoute("different-path", { shifted: true })]));
  const routes = await pending;
  assert.equal(routes.map(r => r.origin).join(","), "first,different-path,different-stop,different-number");
  assert.ok(routes.every(r => r.cachedPath && r.local && r.departureTime === null && r.arrivalTime === null
      && r.waitSeconds === null && r.duration === 540 && r.legs[0].headwaySeconds === undefined
      && r.geometry.coordinates[0] === r.legs[0].geometry.coordinates));
  const stats = h.stats();
  if (!process.argv[2]) assert.ok(stats.keyChars < 400 * stats.keys, "dedup keys have no full path strings");
  console.log(`${collide ? "Forced collision" : "Large paths"}: ${stats.keys} dedup keys, ${stats.keyChars} serialized characters`);
}

const empty = harness(() => null);
assert.equal(await empty.cache.offlinePath(input), null);
assert.equal(empty.requests.length, 15);

for (const cancel of ["abort", "clear"]) {
  let release;
  const result = new Promise(resolve => { release = resolve; });
  const h = harness(() => result);
  const controller = new AbortController();
  const pending = h.cache.offlinePath({ ...input, signal: controller.signal });
  const completed = pending.then(value => value, error => error.name);
  if (cancel === "abort") controller.abort();
  else await h.cache.clear();
  release(null);
  assert.equal(await completed, cancel === "clear" ? null : "AbortError");
}
console.log("Journey offline cache OK: collision-safe path equality, stable order, cancellation, 15 immediate reads");
