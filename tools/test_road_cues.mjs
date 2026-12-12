import assert from "node:assert/strict";
import "../app/src/main/assets/road-cues.js";

const { fromOSRM, next } = globalThis.SloiRoadCues;
const step = (distance, type, modifier, exit) => ({ distance, maneuver: { type, modifier, exit } });
const route = (...steps) => ({ legs: [{ steps }] });
const arrive = step(0, "arrive");
const cues = fromOSRM(route(
  step(120.5, "depart"), step(12, "notification"), step(20, "turn", "left"),
  step(10, "fork", "slight right"), step(4, "continue", "straight"),
  step(30, "roundabout", "right", 3), step(8, "exit roundabout"), step(5, "turn", "uturn"), arrive
));
assert.deepEqual(cues.map(c => c.at), [132.5, 152.5, 162.5, 166.5, 196.5, 204.5, 209.5]);
assert.deepEqual(cues.map(c => c.icon), ["left", "right", "straight", "roundabout", "roundabout", "uturn", "arrive"]);
assert.deepEqual(next(cues, 100), { at: 132.5, distance: 32.5, text: "Поверните налево", icon: "left" });
assert.equal(next(cues, 132.5).distance, 0);
assert.equal(next(cues, 133).text, "На развилке держитесь правее");
assert.equal(next(cues, 166.5).text, "На круге — 3-й съезд");
assert.equal(next(cues, 209.5).icon, "arrive");
assert.equal(next(cues, 210), null);
assert.equal(next(cues, NaN), null);
assert.equal(next([], 0), null);
assert.equal("distance" in cues[0], false);

const multi = fromOSRM({ legs: [
  { steps: [step(40, "depart"), arrive] },
  { steps: [step(20, "depart"), step(5, "off ramp", "sharp left"), arrive] },
] });
assert.deepEqual(multi.map(c => [c.at, c.icon]), [[60, "left"], [65, "arrive"]]);
for (const raw of [null, {}, { legs: [null] }, { legs: [{ steps: {} }] }, route(null, arrive)]) {
  assert.deepEqual(fromOSRM(raw), []);
}
for (const bad of [-1, NaN, Infinity, "1", null]) {
  assert.deepEqual(fromOSRM(route(step(bad, "turn", "left"), arrive)), []);
}
assert.deepEqual(fromOSRM(route({ distance: 5 }, step(3, "turn"), step(1, "turn", "<b>left</b>"),
  step(1, "unknown", "right"), arrive)), [{ at: 10, icon: "arrive", text: "Конец маршрута" }]);
assert.equal(fromOSRM(route(step(2, "rotary", "left", "<b>")))[0].text, "Въезд на круг");
console.log("Road cues OK");
