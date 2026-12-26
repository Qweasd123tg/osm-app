import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

let optionsCreated = 0;
const document = {
  createElement(tag) {
    assert.equal(tag, "select");
    let listener;
    return {
      options: [], selectedIndex: 0,
      setAttribute() {},
      append(option) {
        this.options.push(option);
        if (option.selected) this.selectedIndex = this.options.length - 1;
      },
      addEventListener(type, callback) { assert.equal(type, "change"); listener = callback; },
      change(index) { this.selectedIndex = index; listener(); },
      get length() { return this.options.length; },
    };
  },
};
function Option(text, value, defaultSelected, selected) {
  optionsCreated++;
  Object.assign(this, { text, value, defaultSelected, selected });
}
const host = { document, Option };
host.window = host;
const context = vm.createContext(host);
for (const file of ["routing-ui", "trip-list"]) {
  vm.runInContext(fs.readFileSync(new URL("../app/src/main/assets/" + file + ".js", import.meta.url), "utf8"), context);
}
const { createRouteRenderer, createRunSelector } = host.SloiRoutingUI;
const { createTripFilter } = host.SloiTripList;

const point = index => [30 + index / 100000, 60];
const coordinates = Array.from({ length: 16000 }, (_, index) => point(index + 2));
const stopData = Array.from({ length: 80 }, (_, index) => ({
  name: "Остановка " + index, id: String(index), coordinates: coordinates[index * 200],
}));
const from = point(0), to = point(16004);
const walk = (start, end) => ({ mode: "walk", duration: 120, label: "Пешком", stops: [],
  geometry: { type: "LineString", coordinates: [start, end] } });
const makeRoute = (number, path = coordinates, stops = stopData) => ({
  mode: "transit", duration: 2400 + number * 60, legs: [
    walk(from, path[0]),
    { mode: "transit", type: "bus", routeNumber: String(number), label: "Автобус " + number,
      duration: 2040, boardingTime: Date.UTC(2026, 11, 25, 12, number % 60),
      geometry: { type: "LineString", coordinates: path }, stops },
    walk(path.at(-1), to),
  ],
});
const original = makeRoute(1);
// Distinct coordinate arrays and stop records, as independent provider
// responses contain, can still describe precisely the same map features.
const secondPath = structuredClone(coordinates), secondStops = structuredClone(stopData);
const next = makeRoute(2, secondPath, secondStops);
let uploads = 0, bytes = 0, resets = 0, current;
const source = {
  setData(data) {
    uploads++;
    current = JSON.stringify(data);
    bytes += Buffer.byteLength(current);
  },
};
const renderer = createRouteRenderer({ removeFeatureState() { resets++; } });
renderer.publish(source, original, from, to, false);
const initial = current;
for (let index = 0; index < 40; index++) {
  renderer.publish(source, index % 2 ? original : next, [...from], [...to], true);
}
assert.equal(uploads, 1);
assert.equal(resets, 0, "Identical map data keeps existing stop feature-state");
assert.equal(current, initial);
console.log("Identical route map data over 41 selections (JSON payload):",
  Buffer.byteLength(initial) * 41, "→", bytes, "bytes, uploads 41 →", uploads);

renderer.invalidate();
renderer.publish(source, next, from, to, true);
assert.equal(uploads, 2, "Source recovery must publish even the same geometry again");
assert.equal(current, initial);
const differentPath = makeRoute(2, structuredClone(secondPath), secondStops);
differentPath.legs[1].geometry.coordinates[300][0] += 0.000001;
renderer.publish(source, differentPath, from, to, true);
assert.equal(uploads, 3, "A small difference in the intermediate path still requires an update");
renderer.publish(source, next, from, to, true);
assert.equal(uploads, 4);
assert.equal(current, initial);
const renamed = makeRoute(2, secondPath, structuredClone(secondStops));
renamed.legs[1].stops[13].name = "Платформа 1";
renderer.publish(source, renamed, from, to, true);
assert.equal(uploads, 5, "Changed stop labels must be published");
const reordered = makeRoute(2, secondPath, [...secondStops].reverse());
renderer.publish(source, reordered, from, to, true);
assert.equal(uploads, 6, "Stop feature ids depend on the rendered order");
const changedType = makeRoute(2, secondPath, reordered.legs[1].stops);
changedType.legs[1].type = "tram";
renderer.publish(source, changedType, from, to, true);
assert.equal(uploads, 7, "Transport colors and type are part of the displayed data");
renderer.publish(source, changedType, [from[0] + 0.000001, from[1]], to, true);
assert.equal(uploads, 8, "Changed endpoints must be published");
const replacement = { ...source };
renderer.publish(replacement, changedType, [from[0] + 0.000001, from[1]], to, true);
assert.equal(uploads, 9, "A replacement source gets its own upload");
assert.equal(resets, 8);
let fail = true;
const unreliable = { setData(data) {
  if (fail) throw new Error("Source unavailable");
  source.setData(data);
} };
assert.throws(() => renderer.publish(unreliable, next, from, to, true), /Source unavailable/);
fail = false;
renderer.publish(unreliable, next, from, to, true);
assert.equal(uploads, 10, "A failed publication is eligible for retry");

let chosen = null;
const picker = createRunSelector(route => { chosen = route; });
const group = Array.from({ length: 200 }, (_, index) => makeRoute(index + 10));
const select = picker.render(group[0], group);
for (let index = 1; index < 50; index++) {
  group[index].legs[1].headwaySeconds = 300;
  assert.equal(picker.render(group[index], group.slice()), select);
  assert.equal(select.selectedIndex, index);
}
assert.equal(optionsCreated, 200);
assert.equal(select.length, 200);
select.change(195);
assert.equal(chosen, group[195]);
console.log("Options created over 50 selections in a group of 200:", 50 * 200, "→", optionsCreated);

const extended = [...group, makeRoute(9001)];
const newSelect = picker.render(group[195], extended);
assert.notEqual(newSelect, select);
assert.equal(newSelect.length, 201);
assert.equal(newSelect.selectedIndex, 195);
assert.match(newSelect.options[200].text, /Автобус 9001/);
extended.reverse();
const reversed = picker.render(group[195], extended);
assert.notEqual(reversed, newSelect, "A changed order in an existing array needs fresh options");
reversed.change(0);
assert.equal(chosen, extended[0]);
assert.equal(reversed.options[0].value, "0");
picker.clear();
assert.notEqual(picker.render(extended[0], extended), reversed);
console.log("Journey rendering OK: exact map data, path/stop/endpoint changes, source retry, options, ordering, headway and selection");

const largeList = Array.from({ length: 1400 }, (_, index) => {
  const trip = makeRoute(index + 1000);
  if (index % 5 === 0) {
    trip.legs[1].type = "tram";
    trip.legs[1].label = "Трамвай " + trip.legs[1].routeNumber;
  }
  return trip;
});
const connection = makeRoute(45);
connection.legs.push({ mode: "transit", type: "tram", routeNumber: "26" });
largeList.push(connection);
const filter = createTripFilter();
for (const query of ["", "ав", "авт", "автобус", "автобус 1", "автобус 15", "автобус 150",
  "автобус 15", "15 автобус", "15 АВ", "трамвай", "трамвай 45", "45", "45 трамвай", "26 трамвай",
  "Трамвай 26!", "Трамвай 26", ""]) {
  // A fresh filter always evaluates the entire collection. Prefix refining
  // must produce the same route identities and ordering as that full scan.
  assert.deepEqual(filter.search(largeList, query), createTripFilter().search(largeList, query));
}
assert.ok(!filter.search(largeList, "трамвай 45").includes(connection),
  "Transport type and number must match the same leg");
assert.ok(filter.search(largeList, "трамвай 26").includes(connection));
const additional = makeRoute(4526);
additional.legs[1].type = "tram";
const newBatch = [...largeList, additional];
assert.equal(filter.search(newBatch, "трамвай 45").at(-1), additional,
  "Newly discovered trips are included even when the query is refined");

vm.runInContext(`let starts = 0;
  const originalStarts = String.prototype.startsWith;
  String.prototype.startsWith = function (prefix) {
    starts++;
    return originalStarts.call(this, prefix);
  };`, context);
filter.search(largeList, "автобус 15");
vm.runInContext("starts = 0", context);
const refined = filter.search(largeList, "автобус 150");
const narrowedCalls = vm.runInContext("starts", context);
vm.runInContext("starts = 0", context);
assert.deepEqual(refined, createTripFilter().search(largeList, "автобус 150"));
const fullCalls = vm.runInContext("starts", context);
assert.ok(narrowedCalls * 5 < fullCalls);
vm.runInContext("String.prototype.startsWith = originalStarts", context);
filter.clear();
assert.deepEqual(filter.search(largeList, "автобус 150"), refined);
console.log("Trip list search OK: prefix refinement, backtracking, new batches, same-leg matching;",
  "prefix checks", fullCalls, "→", narrowedCalls);
