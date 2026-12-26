import assert from "node:assert/strict";
import "../app/src/main/assets/stop-spurs.js";

const { clean } = globalThis.SloiStopSpurs;
const origin = [30.24, 59.91];
const latScale = 111195;
const lonScale = latScale * Math.cos(origin[1] * Math.PI / 180);
const point = (x, y) => Object.freeze([origin[0] + x / lonScale, origin[1] + y / latScale]);
const west = point(-30, 0), approach = point(0, 0), platform = point(0, 11);
const east = point(30, 0), exit = point(1, 0);
const original = Object.freeze([west, approach, platform, exit, east]);
const trimmed = [west, approach, exit, east];

assert.deepEqual(clean(original, [platform]), trimmed);
for (const delta of [.11, .5]) {
  const rounded = point(delta, 11);
  assert.deepEqual(clean(original, [rounded]), trimmed, "Tolerate a rounded stop position");
}
assert.strictEqual(clean(original, [point(.85, 11)]), original, "An unrelated stop must not remove geometry");
assert.strictEqual(clean(original, []), original);

const incoming1 = point(.15, 3), incoming2 = point(.05, 8.5);
const outgoing1 = point(.25, 8), outgoing2 = point(.6, 3.5);
const sampled = Object.freeze([west, approach, incoming1, incoming2, platform, outgoing1, outgoing2, exit, east]);
const stopPositions = Object.freeze([point(.2, 10.8)]);
assert.deepEqual(clean(sampled, stopPositions), trimmed, "Trim both sides of a straight sampled return");
assert.deepEqual(clean([west, approach, incoming1, incoming2, platform, exit, east], stopPositions), trimmed);
assert.deepEqual(clean([west, approach, platform, outgoing1, outgoing2, exit, east], stopPositions), trimmed);
for (const other of [point(.11, 11), point(0, 11.11), point(0, 10.89)]) {
  const split = [west, approach, incoming1, platform, other, outgoing1, exit, east];
  assert.deepEqual(clean(split, [platform]), trimmed, "Merge the rounded platform at a shape boundary");
  assert.deepEqual(clean(split, [other]), trimmed, "Both versions of the platform identify the same connector");
}

const duplicates = Object.freeze([west, west, approach, incoming1, incoming1, platform, platform, outgoing1, approach, approach, east]);
assert.deepEqual(clean(duplicates, [platform]), [west, approach, east]);
assert.deepEqual(clean([west, west, approach, east], [platform]), [west, west, approach, east], "Preserve the minimum input size contract");
assert.deepEqual(clean([west, west, approach, approach, east], [platform]), [west, approach, east]);

const roundedPlatform = point(0, 20.2);
const tooLong = Object.freeze([west, approach, roundedPlatform, approach, east]);
assert.strictEqual(clean(tooLong, [roundedPlatform]), tooLong, "Keep branches over 20 m");
const tooFarApart = Object.freeze([west, approach, platform, point(3, 0), east]);
assert.strictEqual(clean(tooFarApart, [platform]), tooFarApart, "Retain a stop bay with separate road joins");
const shortBranch = Object.freeze([west, approach, point(0, .4), approach, east]);
assert.strictEqual(clean(shortBranch, [point(0, .4)]), shortBranch);

const turn = Object.freeze([west, approach, incoming1, platform, outgoing1, approach, point(0, -20)]);
assert.strictEqual(clean(turn, [platform]), turn, "Keep a real turn");
const reverse = Object.freeze([west, approach, incoming1, platform, outgoing1, approach, west]);
assert.strictEqual(clean(reverse, [platform]), reverse, "Keep a real reversal");
const onward = Object.freeze([west, approach, incoming1, platform, point(0, 13), point(25, 13)]);
assert.strictEqual(clean(onward, [platform]), onward, "Keep travel beyond the stop");
const curved = Object.freeze([west, approach, point(3, 3.5), platform, point(3, 3.5), approach, east]);
assert.strictEqual(clean(curved, [platform]), curved, "Keep a bent connector even when it retraces itself");
const zigzag = Object.freeze([west, approach, point(0, 6), point(0, 4), platform, approach, east]);
assert.strictEqual(clean(zigzag, [platform]), zigzag, "Do not collapse a branch with a real reversal inside it");
assert.strictEqual(clean(sampled, [platform, incoming1]), sampled, "A second stop on the branch preserves its geometry");
const endpoints = Object.freeze([west, approach, incoming1, platform, outgoing1]);
assert.strictEqual(clean(endpoints, [platform]), endpoints, "Require a visible street on both sides");
const oversampled = Object.freeze([west, approach, ...Array.from({ length: 9 }, (_, i) => point(0, i + 1)), platform,
  approach, east]);
assert.strictEqual(clean(oversampled, [platform]), oversampled, "Limit the number of connector vertices");

const junction2 = point(50, 0), platform2 = point(50, 9), farEast = point(70, 0);
assert.deepEqual(clean([...sampled, junction2, platform2, junction2, farEast], [platform, platform2]),
  [...trimmed, junction2, farEast], "Clean consecutive independent stops");
assert.equal(clean(sampled, stopPositions).length, 4, "The frozen route and stop arrays remain valid after cleaning");

const manyPoints = Array.from({ length: 80000 }, (_, i) => point(i * .25, 0));
const manyStops = Array.from({ length: 500 }, (_, i) => manyPoints[i * 159]);
const start = performance.now();
assert.strictEqual(clean(manyPoints, manyStops), manyPoints);
const elapsed = performance.now() - start;
// Thousands of coincident stops still use one spatial cell and one bounded search.
assert.deepEqual(clean(sampled, Array.from({ length: 5000 }, () => platform)), trimmed);
console.log(`Stop spurs OK: rounded stops, sampled out-and-back links, real turns/bays, immutable input; 80k points / 500 stops in ${elapsed.toFixed(1)} ms`);
