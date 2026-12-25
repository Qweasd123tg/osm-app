import assert from "node:assert/strict";
import "../app/src/main/assets/route-progress.js";

const { create } = globalThis.SloiRouteProgress;
const xy = (x, y = 0) => [30 + x / 55597.5, 60 + y / 111195];
function fix(x, y = 0, accuracy = 5) {
  const [longitude, latitude] = xy(x, y);
  return { longitude, latitude, accuracy };
}
const leg = (coordinates, distance, duration, stops = []) => ({
  mode: stops.length ? "transit" : "walk", type: stops.length ? "subway" : "walk",
  geometry: { type: "LineString", coordinates }, distance, duration,
  stops: stops.map((coordinates, index) => ({ name: String(index), coordinates })),
});
const near = (a, b, epsilon = .001) => assert.ok(Math.abs(a - b) < epsilon, a + " != " + b);

const trip = { legs: [
  leg([xy(0), xy(100)], 100, 80),
  leg([xy(100), xy(100)], 0, 0),
  leg([xy(100), xy(400), xy(400), xy(1100)], 1200, 200, [xy(100), xy(400, 10), xy(1100)]),
  leg([xy(1100), xy(1100, 100)], 100, 120),
] };
const original = structuredClone(trip);
const tracker = create(trip);
assert.equal(tracker.total, 1400);
let s = tracker.update(fix(500, 250));
assert.equal(s.state, "off-route");
assert.equal(s.progress, 0);
assert.equal(s.remainingSeconds, 400);
assert.deepEqual(s.position, xy(500, 250));
assert.equal(tracker.update({}).state, "uncertain");
s = tracker.update(fix(50, 7));
assert.equal(s.state, "on-route");
near(s.position[1], 60, 1e-10);
near(s.legRemaining, 50);
near(s.remaining, 1350);
near(s.remainingSeconds, 360);
assert.equal(s.nextStopIndex, -1);
assert.equal(s.nextStopMeters, null);
near(tracker.update(fix(46)).remaining, 1350);
s = tracker.update(fix(100));
assert.equal(s.legIndex, 2);
assert.equal(s.nextStopIndex, 1);
near(s.nextStopMeters, 360);
assert.equal(tracker.update(fix(96)).legIndex, 2);
s = tracker.update(fix(400));
near(s.legRemaining, 840);
near(s.remainingSeconds, 260);
assert.equal(s.nextStopIndex, 2);
near(s.nextStopMeters, 840);
near(tracker.update(fix(900, 200)).remaining, 940);
near(tracker.update(fix(1100, 100, 180)).remaining, 940);
s = tracker.update(fix(1100, 50)); // GPS returns after an underground section.
assert.equal(s.legIndex, 3);
near(s.remainingSeconds, 60);
near(s.remaining, 50);
for (const accuracy of [25, 100, NaN, -1]) {
  s = tracker.update(fix(1100, 100, accuracy));
  assert.equal(s.state, "uncertain");
  near(s.remaining, 50);
}
s = tracker.update(fix(1100, 125, 5));
assert.equal(s.state, "off-route");
near(s.remaining, 50);
s = tracker.update(fix(1100, 125, 30));
assert.equal(s.state, "uncertain");
near(s.remaining, 50);
s = tracker.update(fix(1100, 97));
assert.equal(s.state, "arrived");
assert.equal(s.remaining, 0);
assert.equal(s.remainingSeconds, 0);
assert.equal(s.progress, 1);
assert.deepEqual(trip, original);

const scheduled = structuredClone(trip);
scheduled.legs[2].waitSeconds = 1020;
scheduled.duration = 1420;
const withWait = create(scheduled);
near(withWait.update(fix(50)).remainingSeconds, 1380);
near(withWait.update(fix(100)).remainingSeconds, 1340);
near(withWait.update(fix(400)).remainingSeconds, 260);
near(withWait.update(fix(1100, 100)).remainingSeconds, 0);

// Approaching the first crossing with a noisy fix nearer the later branch
// must not skip the loop. On the second pass continue on the later branch.
const cross = create({ legs: [leg([xy(-100), xy(100), xy(0, 100), xy(0, -100)], 540, 300)] });
cross.update(fix(-30));
assert.ok(cross.update(fix(0, 6)).progress < .25);
cross.update(fix(85));
cross.update(fix(0, 85));
assert.ok(cross.update(fix(4, 0)).progress > .75);
const circle = create({ legs: [leg([xy(0), xy(100), xy(100, 100), xy(0, 100), xy(0)], 400, 100,
  [xy(0), xy(100), xy(0)])] });
assert.equal(circle.update(fix(0, 3)).progress, 0);
circle.update(fix(100));
circle.update(fix(100, 100));
near(circle.update(fix(0, 100)).nextStopMeters, 100);
assert.equal(circle.update(fix(0)).state, "arrived");

const short = create({ legs: [leg([xy(0), xy(10)], 10, 8)] });
assert.equal(short.update(fix(0)).state, "on-route");
assert.equal(short.update(fix(10)).state, "arrived");
assert.throws(() => create({ legs: [leg([xy(0), xy(0)], 0, 0)] }), /линии/);
const long = create({ legs: [leg(Array.from({ length: 80000 }, (_, i) => xy(i)), 79999, 8000,
  Array.from({ length: 500 }, (_, i) => xy(i * 160)))] });
for (let i = 0; i < 79999; i += 317) near(long.update(fix(i)).remaining, 79999 - i);
console.log("Route progress OK: fixes, transfers, stops, crossings, loops, arrival and 80k points");
