import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";

const prefix = "https://appassets.androidplatform.net/transit-pack/";
const respond = value => Response.json(value);
const requests = [];
let serve;
const window = { navigator: { onLine: true }, fetch: (url, options) => {
  requests.push(url);
  assert.equal(options.credentials, "omit");
  return serve(url, options);
} };
const context = vm.createContext({ window, AbortController, URL, URLSearchParams, TextDecoder, setTimeout, clearTimeout });
for (const file of ["transit-catalog", "stop-spurs", "stop-routes", "modules/bundled"]) {
  vm.runInContext(fs.readFileSync(new URL("../app/src/main/assets/" + file + ".js", import.meta.url), "utf8"), context);
}
const catalog = window.SloiTransitCatalog, api = window.SloiBundledModules;
let factory;
api.register({ register: (_, run) => { factory = run; } });
const search = api.searchProviders[0].search;
const route = (id, type, number) => ({ id, type, number, circular: false, directions: [{ id: 1, stops: ["11", "12"] }] });
const index = { stops: { 11: ["Парк", 30, 60], 12: ["Школа", 30.01, 60.01] },
  routes: [route("100", "bus", "451"), route("101", "tram", "45"), route("102", "bus", "45"),
    route("103", "trolley", "45"), route("104", "bus", "335А"), route("105", "tram", "А")] };
const payload = (id, type, number) => ({ RouteId: id, TransportType: type, Number: number, Circular: false,
  Directions: [{ Direction: 1, Items: [{ Order: 1, Shape: "30 60,30.01 60.01",
    StartStopId: "11", StartStopName: "Парк", StartStopLongitude: 30, StartStopLatitude: 60,
    FinishStopId: "12", FinishStopName: "Школа", FinishStopLongitude: 30.01, FinishStopLatitude: 60.01 }] }] });
const record = { version: "city-1", savedAt: 1780000000000 };
assert.equal(catalog.available(), false);
catalog.update({ version: "../x" });
assert.equal(await catalog.index(), null);
catalog.update(record);
assert.equal(catalog.available(), true);
assert.equal(await catalog.route("index"), null);
assert.equal(await catalog.route("../123"), null);
assert.equal(requests.length, 0);

let release;
serve = () => new Promise(resolve => { release = resolve; });
const abort = new AbortController();
const first = catalog.index(abort.signal), second = catalog.index();
abort.abort();
await assert.rejects(first, { name: "AbortError" });
release(respond(index));
assert.equal((await second).routes.length, 6);
assert.deepEqual(requests, [prefix + "city-1/index.json"]);
catalog.update(record);
assert.equal(await catalog.index(), await second);
assert.deepEqual(Array.from(await api.catalogNumbers("bus")), ["45", "335А", "451"]);
assert.deepEqual(Array.from(await search("45"), r => r.settings.route), ["45", "45", "45", "451"]);
for (const [query, id] of [["трамвай № 45","101"], ["а45","102"], ["тб45","103"], ["335a","104"], ["А","105"]]) {
  assert.equal((await search(query))[0].settings.routeId, id);
}
const local = await api.savedStopRoutes({ name: "Парк", coordinates: [30, 60] });
assert.equal(local.kind, "routes");
assert.equal(local.routes.length, 6);
assert.equal(local.routes[0].number, "45");
assert.equal(local.routes[0].direction, 1);
assert.equal((await api.catalogStopRoutes({ id: "11", coordinates: [30.1, 60] })).kind, "missing");
assert.equal(requests.length, 1);
serve = async () => respond(payload("101", "tram", "45"));
const selection = { id: "101", type: "tram", number: "45" };
const view = await api.loadRoute(selection);
assert.equal(view.savedAt, record.savedAt);
assert.equal(view.directions[0].stops.length, 2);
let geometry;
const ctx = { settings: { transportType: "tram", route: "45", routeId: "", stops: true, direction: 1 },
  signal: new AbortController().signal, setGeoJson: (_, data) => { geometry = data; } };
window.navigator.onLine = false;
await factory(ctx);
assert.equal(geometry.features.length, 3);
ctx.preview = true;
ctx.settings.routeId = "101";
await factory(ctx);
assert.equal(requests.length, 2);
assert.equal(requests[1], prefix + "city-1/101.json");

serve = () => new Promise(resolve => { release = resolve; });
const old = catalog.route("102");
catalog.update({ ...record, version: "city-2" });
release(respond(payload("102", "bus", "45")));
assert.equal(await old, null);
serve = async () => respond(payload("101", "tram", "45"));
await factory(ctx);
assert.equal(requests.at(-1), prefix + "city-2/101.json", "No geometry from an older preview");
serve = async () => respond({ stops: {}, routes: index.routes });
assert.equal(await catalog.index(), null);
serve = async () => respond(index);
assert.ok(await catalog.index(), "An invalid catalog must be recoverable");
window.navigator.onLine = true;
serve = async url => url.startsWith(prefix) ? respond(payload("102", "bus", "45"))
  : respond(payload("103", "trolley", "45"));
assert.equal((await api.loadRoute({ ...selection, id: "103", type: "trolley" })).type, "trolley");
assert.match(requests.at(-1), /stop\/byRoute\?routeId=103$/);
serve = async () => respond([]);
assert.equal((await search("987")).length, 0);
assert.match(requests.at(-1), /content\/search\?text=987$/);
catalog.update(null);
assert.equal(catalog.available(), false);
assert.equal(await catalog.index(), null);
assert.equal(await catalog.route("101"), null);

if (process.argv[2]) {
  const directory = process.argv[2];
  catalog.update(record);
  window.navigator.onLine = false;
  serve = async url => {
    assert.ok(url.startsWith(prefix + record.version + "/"));
    return new Response(fs.readFileSync(path.join(directory, path.basename(url))));
  };
  const data = await catalog.index();
  assert.ok(data);
  const positions = [], directionCount = data.routes.reduce((total, r) => total + r.directions.length, 0);
  for (const r of data.routes) {
    const matches = await search(r.number);
    const position = matches.findIndex(match => match.settings.routeId === r.id);
    assert.ok(position >= 0, r.type + " " + r.number + " ID " + r.id);
    assert.equal(matches[position].settings.direction, r.directions[0].id);
    positions.push(position + 1);
    const typed = await search(r.type + " №" + r.number);
    assert.ok(typed.some(m => m.settings.routeId === r.id), r.id);
    const stopId = r.directions[0].stops[0];
    const [name, lon, lat] = data.stops[stopId];
    const at = await api.savedStopRoutes({ id: stopId, name, coordinates: [lon, lat] });
    assert.ok(at.routes?.some(row => row.id === r.id), r.id);
    const current = await api.loadRoute(r);
    assert.equal(current.directions.length, r.directions.length, r.id);
    for (const d of r.directions) {
      assert.deepEqual(Array.from(current.directions.find(item => item.id === d.id).stops, stop => stop.id),
        Array.from(d.stops), r.id);
      const geo = api.parseRoute(await catalog.route(r.id), d.id, r.number, true, r.type);
      assert.ok(geo.features.some(f => f.geometry.type === "LineString"), r.id);
    }
  }
  console.log("Verified local pack", data.routes.length, "routes", directionCount, "directions", Object.keys(data.stops).length, "stops, worst exact match", Math.max(...positions));
}
console.log("Transit catalog OK: shared reads, cancellation, version changes, offline geometry, stops, search and fallback");
