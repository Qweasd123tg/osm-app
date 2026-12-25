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

// The schedule is tied to the projected arrival at the platform, not to
// elapsed wall time alone. Walking at the planned speed keeps the same wait.
const now = Date.parse("2026-12-25T12:00:00+03:00");
const at = seconds => now + seconds * 1000;
const timed = structuredClone(scheduled);
timed.legs[2].boardingTime = at(1100);
timed.arrivalTime = at(1420);
const live = create(timed);
s = live.update(fix(0), at(0));
near(s.nextBoarding.walkSeconds, 80);
near(s.nextBoarding.waitSeconds, 1020);
near(s.remainingSeconds, 1420);
assert.equal(s.arrivalTime, at(1420));
s = live.update(fix(50), at(40));
near(s.nextBoarding.walkSeconds, 40);
near(s.nextBoarding.waitSeconds, 1020);
near(s.remainingSeconds, 1380);
// An early arrival gives a longer wait. Losing time on the way reduces it.
near(live.estimate(s, at(20)).nextBoarding.waitSeconds, 1040);
near(live.estimate(s, at(70)).nextBoarding.waitSeconds, 990);
s = live.update(fix(100), at(80));
assert.ok(s.atPlatform);
near(s.nextBoarding.walkSeconds, 0);
near(s.nextBoarding.waitSeconds, 1020);
// No GPS fix: the countdown on the platform still advances by wall time.
near(live.estimate(s, at(140)).nextBoarding.waitSeconds, 960);
near(live.estimate(s, at(140)).remainingSeconds, 1280);
assert.equal(live.estimate(s, at(140)).arrivalTime, at(1420));
const late = live.estimate(s, at(1101));
assert.equal(late.nextBoarding.status, "check");
assert.equal(late.nextBoarding.waitSeconds, null);
assert.equal(late.remainingSeconds, null);
assert.equal(late.arrivalTime, null);
// A subsequent fix on the ride lets us resume the estimate. The elapsed
// waiting time is not charged again.
s = live.update(fix(400), at(1160));
assert.equal(s.nextBoarding, null);
near(s.remainingSeconds, 260);
assert.equal(s.arrivalTime, at(1420));

// At a transfer, estimate the connection from the actual walking progress.
const connection = structuredClone(timed);
const second = leg([xy(1100, 100), xy(1600, 100)], 500, 180, [xy(1100, 100), xy(1600, 100)]);
second.waitSeconds = 180;
second.boardingTime = at(1600);
connection.legs.push(second);
connection.duration += 360;
connection.arrivalTime = at(1780);
const transferTracker = create(connection);
s = transferTracker.update(fix(400), at(1160));
near(s.nextBoarding.approachSeconds, 260);
near(s.nextBoarding.walkSeconds, 120);
near(s.nextBoarding.waitSeconds, 180);
assert.equal(s.nextBoarding.legIndex, 4);
s = transferTracker.update(fix(1100, 50), at(1360));
near(s.nextBoarding.walkSeconds, 60);
near(s.nextBoarding.waitSeconds, 180);
assert.equal(s.arrivalTime, at(1780));
const risk = transferTracker.estimate(s, at(1550));
assert.equal(risk.nextBoarding.status, "check");
assert.equal(risk.nextBoarding.waitSeconds, null);
assert.equal(risk.arrivalTime, null);
const off = transferTracker.update(fix(1500, 600), at(1400));
assert.equal(off.nextBoarding.status, "uncertain");
assert.equal(off.nextBoarding.waitSeconds, null);
const unknown = create(trip).update(fix(50), at(40));
assert.equal(unknown.nextBoarding.status, "unknown");
assert.equal(unknown.nextBoarding.plannedWait, null);
assert.equal(unknown.arrivalTime, null);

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
