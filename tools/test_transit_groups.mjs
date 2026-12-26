import assert from "node:assert/strict";
import "../app/src/main/assets/transit-groups.js";

const { distinct, group, groupDistinct, createTripIndex } = globalThis.SloiTransitGroups;
const point = (x, y = 0) => [30 + x / 55600, 60 + y / 111195];
const line = (...coordinates) => ({ type: "LineString", coordinates });
const stops = ["A", "B", "C"].map((name, i) => ({ name, id: String(i + 1), coordinates: point(i * 500) }));
const bus = (routeNumber, props = {}) => ({
  mode: "transit", type: "bus", routeNumber, routeId: "bus-" + routeNumber, stops,
  geometry: line(point(0), point(500), point(1000)), ...props,
});
const walk = { mode: "walk", type: "walk", geometry: line(point(-100), point(0)), stops: [] };
const trip = (...legs) => ({ departureTime: 1000, arrivalTime: 2000, transfers: 0, legs: [walk, ...legs] });
const a = trip(bus("24"));
const b = trip(bus("27", { geometry: line(point(0), point(250, 12), point(500), point(500), point(1000)) }));
const c = trip(bus("191"));
const other = trip(bus("7", { type: "trolley" }));
const later = { ...a, departureTime: 1100 };
const slower = { ...a, arrivalTime: 2100 };
const unique = distinct([a, other, b, structuredClone(a), later, slower, c]);
assert.deepEqual(unique, [a, other, b, later, slower, c]);
assert.ok(unique.every((route, i) => route === [a, other, b, later, slower, c][i]));
assert.deepEqual(distinct([[a, b], [structuredClone(a), c]]), [a, b, c]);
assert.deepEqual(distinct([]), []);
const board = { ...a, legs: [walk, { ...a.legs[1], boardingTime: 500, waitSeconds: 50 }] };
const lateBoard = { ...board, legs: [walk, { ...board.legs[1], boardingTime: 520, waitSeconds: 70 }] };
assert.deepEqual(distinct([board, lateBoard]), [board, lateBoard]);
const duplicate = structuredClone(board);
board.legs[1].headwaySeconds = 600;
assert.deepEqual(distinct([board, duplicate]), [board]);
assert.equal(distinct([board, duplicate])[0], board, "Prefer the first trip after headway is attached");
const otherGeometry = structuredClone(board);
otherGeometry.legs[1].geometry.coordinates[1] = point(500, 1);
assert.deepEqual(distinct([board, otherGeometry]), [board, otherGeometry]);
const index = createTripIndex();
const batches = [[a, board, structuredClone(a)], [duplicate, lateBoard, otherGeometry], [later, structuredClone(a), b]];
const incremental = batches.flatMap(batch => index.add(batch));
assert.deepEqual(incremental, distinct(batches));
assert.equal(incremental[1], board);
let keyReads = 0;
const accepted = { ...a, get departureTime() { keyReads++; return 123; } };
const incrementalIndex = createTripIndex();
assert.equal(incrementalIndex.add([accepted])[0], accepted);
assert.equal(incrementalIndex.add([later])[0], later);
assert.equal(keyReads, 1, "An earlier departure is keyed once per calculation");
const grouped = group([a, other, b, structuredClone(a), later, slower, c]);
assert.deepEqual(grouped, [[a, b, later, slower, c], [other]]);
assert.equal(grouped[0][0], a);
assert.deepEqual(group(grouped.flat()), grouped);
assert.deepEqual(group(grouped), grouped);
assert.deepEqual(group([]), []);
assert.equal(group([a, trip(bus("27", { routeId: "bus-24" }))])[0].length, 2);

const separate = (first, second) => assert.deepEqual(group([first, second]), [[first], [second]]);
separate(a, trip(bus("27", { stops: [stops[0], { ...stops[1], id: "9" }, stops[2]] })));
separate(a, trip(bus("27", { stops: [...stops].reverse() })));
separate(a, trip(bus("27", { stops: [stops[0], stops[2]] })));
separate(a, { ...b, transfers: 1 });
separate(a, { ...b, legs: [{ ...walk, geometry: line(point(-100), point(-70, 20), point(0)) }, bus("27")] });
const detour = trip(bus("27", { geometry: line(point(0), point(150, 31), point(300), point(1000)) }));
separate(a, detour);
separate(detour, a);

const anonymous = (offset, name = " b ") => trip(bus("27", { stops: [
  stops[0], { name, coordinates: point(500, offset) }, stops[2],
] }));
assert.deepEqual(group([a, anonymous(3)]), [[a, anonymous(3)]]);
separate(a, anonymous(20));
separate(a, anonymous(0, "X"));
const bare = (...points) => trip(bus("8", { stops: [], geometry: line(...points) }));
const straight = bare(point(0), point(1000));
const dense = bare(point(0), point(200), point(1000));
assert.deepEqual(group([straight, dense]), [[straight, dense]]);
// A subsequent grouping sees an in-place geometry edit even if the previous
// near-equivalence verdict and lengths were cached. It also sees the undo.
dense.legs[1].geometry.coordinates[1][1] += 20 / 111195;
separate(straight, dense);
dense.legs[1].geometry.coordinates[1] = point(200);
assert.deepEqual(group([straight, dense]), [[straight, dense]]);
separate(straight, bare(point(0), point(500, 10), point(1000)));
separate(straight, bare(point(1000), point(0)));
separate(bare(point(0), point(1)), bare(point(1), point(0)));

const transfer = { ...walk, type: "transfer" };
const connection = (first, second, middle = transfer) => ({ ...trip(bus(first), middle, bus(second)), transfers: 1 });
const first = connection("24", "100"), second = connection("27", "101");
assert.deepEqual(group([first, second]), [[first, second]]);
// Approximate equivalence is not transitive. A new trip must still match
// every member of a group, including after the ordering changes.
const shifted = offset => trip(bus("24", { geometry: line(point(0), point(500, offset), point(1000)) }));
const middle = shifted(10), high = shifted(20);
assert.deepEqual(group([a, middle, high]), [[a, middle], [high]]);
assert.deepEqual(group([high, middle, a]), [[high, middle], [a]]);
const manyDepartures = base => Array.from({ length: 40 }, (_, i) => ({
  ...structuredClone(base), departureTime: 10000 + i * 1000,
}));
const repeated = manyDepartures(a);
const near = [...repeated, middle, high];
assert.deepEqual(groupDistinct(distinct(near)), [[...repeated, middle], [high]]);
const repeatedHigh = manyDepartures(high);
assert.deepEqual(group([...repeatedHigh, middle, a]), [[...repeatedHigh, middle], [a]]);
// Verify the small set of unique shapes bounds the expensive path checks.
// The forty departures intentionally own independent coordinate arrays.
const originalHypot = Math.hypot;
let measurements = 0;
try {
  Math.hypot = (...args) => {
    measurements++;
    return originalHypot(...args);
  };
  assert.deepEqual(group(repeated), [repeated]);
} finally {
  Math.hypot = originalHypot;
}
assert.ok(measurements < repeated.length * 24, "Identical shapes should not be checked pairwise");
const editedPath = repeated.at(-1).legs[1].geometry.coordinates;
editedPath[1][1] += 30 / 111195;
assert.deepEqual(group(repeated), [repeated.slice(0, -1), [repeated.at(-1)]]);
editedPath[1] = point(500);
assert.deepEqual(group(repeated), [repeated]);

// Independently decoded copies of long, almost identical paths should
// share their measurements and proximity results while retaining every
// departure. An in-place edit must only invalidate the changed copy.
const longPath = offset => Array.from({ length: 600 }, (_, i) => point(i * 4, offset * Math.sin(i * Math.PI / 599)));
const longTrips = Array.from({ length: 60 }, (_, i) => ({
  ...trip(bus("24", { geometry: { type: "LineString", coordinates: longPath(i % 3 * 5) } })),
  departureTime: 30000 + i * 1000,
}));
measurements = 0;
try {
  Math.hypot = (...args) => { measurements++; return originalHypot(...args); };
  assert.deepEqual(groupDistinct(longTrips), [longTrips]);
} finally {
  Math.hypot = originalHypot;
}
assert.ok(measurements < 30000, "Only distinct long paths need a complete proximity comparison");
const lastPath = longTrips.at(-1).legs[1].geometry.coordinates;
const previousValue = lastPath[300][1];
lastPath[300][1] += 40 / 111195;
assert.deepEqual(groupDistinct(longTrips), [longTrips.slice(0, -1), [longTrips.at(-1)]]);
assert.equal(longTrips.at(-4).legs[1].geometry.coordinates[300][1], previousValue);
lastPath[300][1] = previousValue;
assert.deepEqual(groupDistinct(longTrips), [longTrips]);
// Even a forced hash collision must not merge distinct tracks.
const collideA = bare(point(0), point(500, 0), point(1000));
const collideB = bare(point(0), point(500, 30), point(1000));
const originalImul = Math.imul;
try {
  Math.imul = () => 0;
  assert.deepEqual(groupDistinct([collideA, collideB]), [[collideA], [collideB]]);
} finally { Math.imul = originalImul; }
separate(first, connection("24", "100", { ...walk, type: "subwaytransfer" }));
separate(first, connection("27", "101", { ...transfer, geometry: line(point(-100), point(-60, 30), point(0)) }));
console.log("Transit grouping tests passed");
