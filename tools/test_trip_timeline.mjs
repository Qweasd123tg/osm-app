import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const host = {};
vm.runInNewContext(fs.readFileSync(new URL("../app/src/main/assets/trip-timeline.js", import.meta.url), "utf8"), host);
const { segments } = host.SloiTripTimeline;
const walk = seconds => ({ mode: "walk", duration: seconds });
const ride = (number, duration, waitSeconds) =>
  ({ mode: "transit", type: "bus", routeNumber: number, duration, waitSeconds });
const weights = route => Array.from(segments(route), part => [part.kind, part.seconds]);

const direct = { duration: 2160, legs: [walk(120), walk(240), ride("39", 1080, 540), walk(180)] };
const expected = [["walk", 360], ["wait", 540], ["transit", 1080], ["walk", 180]];
assert.deepEqual(weights(direct), expected);
assert.equal(direct.legs[0].duration, 120, "Merging access legs must not modify the cached journey");
assert.equal(segments(direct)[2].leg, direct.legs[2]);

const transfer = { duration: 2520, legs: [
  walk(330), ride("45", 420, 300), { ...walk(120), waitAfter: 510 }, ride("26", 600, 510), walk(240),
] };
assert.deepEqual(weights(transfer), [
  ["walk", 330], ["wait", 300], ["transit", 420], ["walk", 120],
  ["wait", 510], ["transit", 600], ["walk", 240],
], "Place each wait once, after its walk and before boarding");
assert.deepEqual(weights({ legs: [walk(0), ride("45", 300, 0), ride("26", 420)] }),
  [["transit", 300], ["transit", 420]]);
assert.deepEqual(weights({ legs: [ride("45", 300, 5)] }), [["wait", 5], ["transit", 300]]);
assert.deepEqual(weights({ duration: 500, legs: [ride("3", 400)] }), [["transit", 400], ["other", 100]]);
assert.deepEqual(weights({ local: true, transfers: 1, transferDuration: 180, legs: [ride("1", 60, 75), ride("2", 120)] }),
  [["transit", 60], ["transfer", 180], ["transit", 120]]);
assert.deepEqual(weights({ legs: [walk(0), walk(NaN)] }), []);
console.log("Timeline OK: proportional seconds, multiple walks, platform waits, transfers, offline and unknown time");
