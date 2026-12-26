import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const source = fs.readFileSync(new URL("../app/src/main/assets/route-progress.js", import.meta.url), "utf8");
const utc = Date.parse("2026-12-25T12:00:00Z");
const xy = (x, y = 0) => [30 + x / 55597.5, 60 + y / 111195];
const fix = ([x, y = 0, accuracy = 5]) => {
  const [longitude, latitude] = xy(x, y);
  return { longitude, latitude, accuracy };
};
const near = (a, b, epsilon = .001) => assert.ok(Math.abs(a - b) < epsilon, a + " != " + b);

// Densify known paths so crossings, repeated positions, and exact joints
// span multiple groups. A reference run can compare every result by using
// the original source or the same implementation with grouping disabled.
function dense(vertices, steps = 1100) {
  const points = [xy(...vertices[0])];
  for (let i = 1; i < vertices.length; i++) {
    const [a, b] = [vertices[i - 1], vertices[i]];
    for (let j = 1; j <= steps; j++) {
      points.push(xy(a[0] + (b[0] - a[0]) * j / steps, a[1] + (b[1] - a[1]) * j / steps));
    }
  }
  return points;
}
const leg = (coordinates, distance, duration, stops = []) => ({
  mode: stops.length ? "transit" : "walk", geometry: { type: "LineString", coordinates },
  distance, duration, stops: stops.map(coordinates => ({ coordinates })),
});
const fixtures = [
  {
    legs: [leg(dense([[0, 0], [16000, 0]], 16000), 16000, 1600,
      Array.from({ length: 80 }, (_, i) => xy(i * 200)))],
    fixes: Array.from({ length: 100 }, (_, i) => [i * 160, i % 3 - 1]),
  },
  {
    legs: [leg(dense([[-100, 0], [100, 0], [0, 100], [0, -100]]), 540, 300)],
    fixes: [[-30, 0], [0, 6], [85, 0], [0, 85], [4, 0], [0, -20], [0, -100]],
  },
  {
    legs: [leg(dense([[0, 0], [100, 0], [100, 100], [0, 100], [0, 0]]), 400, 100,
      [xy(0), xy(100), xy(0)])],
    fixes: [[0, 3], [100, 0], [100, 100], [0, 100], [0, 0]],
  },
  {
    legs: [
      leg(dense([[0, 0], [300, 0], [400, 0]]), 400, 100),
      leg([xy(400), xy(400)], 0, 0),
      leg(dense([[400, 0], [400, 0], [400, 100], [800, 100], [900, 0]]), 700, 150,
        [xy(400), xy(400, 100), xy(500, 100), xy(900)]),
    ],
    fixes: [[0, 0], [170, 4], [400, 0], [400, 100], [500, 100], [600, 100, 100], [850, 300], [900, 4]],
  },
];

function run(code, fixture) {
  let max = 0, squareRoots = 0;
  const arithmetic = Object.create(Math);
  arithmetic.max = (...values) => { max++; return Math.max(...values); };
  arithmetic.sqrt = value => { squareRoots++; return Math.sqrt(value); };
  const context = vm.createContext({ Math: arithmetic });
  vm.runInContext(code, context);
  const tracker = context.SloiRouteProgress.create({ legs: fixture.legs });
  max = 0; squareRoots = 0; // Focus on navigation, including lazy stop projection.
  const results = fixture.fixes.map((coordinates, i) => tracker.update(fix(coordinates), utc + i * 1000));
  return { max, squareRoots, results: JSON.parse(JSON.stringify(results)) };
}

const reference = source.replace("if (blocks.length < 64)", "if (true)");
assert.notEqual(reference, source, "The reference must use the ungrouped projection scan");
for (const fixture of fixtures) {
  const before = run(reference, fixture), after = run(source, fixture);
  assert.deepEqual(after.results, before.results);
  assert.equal(after.squareRoots, before.squareRoots, "The same candidate segments must be evaluated");
}
const before = run(reference, fixtures[0]), after = run(source, fixtures[0]);
assert(after.max < before.max / 4, "Long route must prune groups before scanning every block");
console.log("Route progress, exact parity on indexed fixtures with crossings, loops, duplicate points and leg joins");
console.log("Long route Math.max calls", before.max, "→", after.max);
const circle = run(source, fixtures[2]).results;
assert.equal(circle.at(-1).state, "arrived");
near(circle[3].nextStopMeters, 100);

const stops = Array.from({ length: 500 }, (_, i) => xy(i * 160));
const long = leg(Array.from({ length: 80000 }, (_, i) => xy(i)), 79999, 8000, stops);
const taken = run(source, { legs: [long], fixes: [[0, 0]] });
assert.equal(taken.results[0].nextStopIndex, 1);
near(taken.results[0].nextStopMeters, 160);
assert(taken.squareRoots < 350, "A first fix only projects the stops needed by the next-stop cue");
const stationary = run(source, { legs: [long], fixes: Array.from({ length: 100 }, () => [0, 0]) });
assert.equal(stationary.squareRoots, taken.squareRoots, "An identical spatial fix can reuse the projection");
const jumped = run(source, { legs: [long], fixes: [[0, 0], [69999, 0], [800, 0], [640, 0]] });
assert.deepEqual(jumped.results.map(result => result.nextStopIndex), [1, 438, 6, 5]);
near(jumped.results[2].nextStopMeters, 160);
const missed = leg(dense([[0, 0], [1000, 0]]), 1000, 100,
  [xy(0), xy(100, 500), xy(200), xy(200), xy(360), xy(1000)]);
const revisited = run(source, { legs: [missed], fixes: [[0, 0], [201, 0], [350, 0], [40, 0]] });
assert.deepEqual(revisited.results.map(result => result.nextStopIndex), [2, 4, 4, 2]);
console.log("Next-stop projection OK: partial scan, missing/duplicate stops, backwards movement, stationary reuse");

if (process.argv[2]) {
  const previous = fs.readFileSync(process.argv[2], "utf8");
  for (const fixture of [...fixtures,
    { legs: [long], fixes: [[0, 0], [0, 0], [69999, 0], [800, 0], [640, 0]] },
    { legs: [missed], fixes: [[0, 0], [201, 0], [350, 0], [40, 0]] },
  ]) {
    assert.deepEqual(run(source, fixture).results, run(previous, fixture).results);
  }
  console.log("Route progress matches the supplied baseline");
}
