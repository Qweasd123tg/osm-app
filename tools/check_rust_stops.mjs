// Run from the repository with Node.js and a host Rust toolchain:
// node tools/check_rust_stops.mjs
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const root = new URL("../", import.meta.url);
const assets = new URL("app/src/main/assets/", root);
const catalogue = new URL("modules/bus-stops-spb.json", assets);
const sandbox = { window: {} };
vm.runInNewContext(readFileSync(new URL("stop-names.js", assets), "utf8"), sandbox);
const api = sandbox.window.SloiBusStops;
const rows = api.validate(JSON.parse(readFileSync(catalogue, "utf8")));
const wasm = await WebAssembly.instantiate(readFileSync(new URL("stop-index.wasm", assets)));
const query = api.createIndex(wasm.instance.exports, rows);
const cases = [];

function add(name, zoom, west, south, east, north) {
    cases.push({ name, zoom, bounds: [west, south, east, north] });
}

function rectangle(name, zoom, lon, lat, halfWidth, halfHeight) {
    add(name, zoom, lon - halfWidth, lat - halfHeight, lon + halfWidth, lat + halfHeight);
}

const city = [29, 59, 32, 61];
const zooms = [9, 15.499999, 15.5, 16, 16.999999, 17, 17.000001, 19];
for (const zoom of zooms) {
    add("whole city and 512 feature budget", zoom, ...city);
    add("world", zoom, -180, -85, 180, 85);
    add("outside local coverage", zoom, 37.5, 55.5, 37.8, 55.8);
    add("inverted east/west", zoom, 30.51, 59.8, 30.12, 60.1);
    add("inverted north/south", zoom, 30, 60.1, 31, 59.8);
    add("local coverage boundary", zoom, 28.9, 58.9, 29.1, 59.1);
}

// The exact point and each inclusive edge, plus one narrow miss.
// Sample across the full catalogue so these also exercise many index cells.
for (let index = 0; index < rows.length; index += 73) {
    const [id, , lon, lat] = rows[index];
    for (const zoom of [16, 17]) {
        add(`point ${id}`, zoom, lon, lat, lon, lat);
        add(`west/south edge ${id}`, zoom, lon, lat, lon + 0.007, lat + 0.006);
        add(`east/north edge ${id}`, zoom, lon - 0.007, lat - 0.006, lon, lat);
        add(`just outside edge ${id}`, zoom, lon + 1e-10, lat - 0.006, lon + 0.007, lat);
    }
}

// Every existing metro label must retain the station name and abbreviation.
for (const [id, name, lon, lat] of rows) {
    if (/^станция метро\s/iu.test(name)) {
        add(`metro label ${id}`, 17, lon, lat, lon, lat);
    }
}

// Select nearby platforms by the actual catalogue. The transition at z17
// must restore both signs while retaining their original input ordering.
const byName = new Map();
for (const row of rows) {
    const label = row[1].replace(/^станция метро\s+[«"]?(.+?)[»"]?$/iu, "м. $1").toLowerCase();
    const sameName = byName.get(label);
    if (sameName) sameName.push(row);
    else byName.set(label, [row]);
}
let pairCases = 0;
for (const sameName of byName.values()) {
    let pair;
    for (let i = 0; i < sameName.length && !pair; i++) {
        const first = sameName[i];
        pair = sameName.slice(i + 1).map(second => [first, second]).find(([, second]) =>
            Math.hypot((first[2] - second[2]) * 0.5, first[3] - second[3]) < 0.0012);
    }
    if (!pair) continue;
    const [[first, , x1, y1], [second, , x2, y2]] = pair;
    const bounds = [Math.min(x1, x2) - 0.0001, Math.min(y1, y2) - 0.0001,
        Math.max(x1, x2) + 0.0001, Math.max(y1, y2) + 0.0001];
    add(`nearby platforms ${first}/${second}`, 16.999999, ...bounds);
    add(`separate platforms ${first}/${second}`, 17, ...bounds);
    pairCases++;
    if (pairCases === 48) break;
}
assert.ok(pairCases > 0, "The catalogue should exercise nearby platform grouping");

// Deterministic street-scale camera samples centred near actual stops.
// Vary viewport width, aspect ratio, zoom and pitch-like vertical coverage.
let state = 0x4d617073;
function random() {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
    return state / 0x100000000;
}
for (let index = 0; index < 320; index++) {
    const [, , lon, lat] = rows[Math.floor(random() * rows.length)];
    const zoom = zooms[index % zooms.length];
    const width = (0.003 + random() * 0.018) * Math.pow(2, 16 - Math.max(15.5, zoom));
    const height = width * (0.18 + random() * 1.2);
    rectangle(`camera sample ${index}`, zoom,
        lon + width * (random() - 0.5), lat + height * (random() - 0.5), width, height);
}

const result = spawnSync("cargo", [
    "run", "--locked", "--quiet", "--manifest-path",
    fileURLToPath(new URL("native/layers/Cargo.toml", root)),
    "--example", "stop_queries", "--", fileURLToPath(catalogue),
], {
    cwd: fileURLToPath(root),
    input: JSON.stringify(cases.map(({ zoom, bounds }) => [zoom, bounds])),
    encoding: "utf8",
    maxBuffer: 64 * 1024 * 1024,
});
if (result.error) throw result.error;
assert.equal(result.status, 0, result.stderr || "Rust query example failed");
const answers = result.stdout.trimEnd().split("\n");
assert.equal(answers.length, cases.length, "Rust must answer each query in order");
let totalFeatures = 0;
let emptyCases = 0;
let cappedCases = 0;
for (const [index, { name, zoom, bounds }] of cases.entries()) {
    const [west, south, east, north] = bounds;
    const view = { zoom, bounds: [[west, south], [east, north]] };
    // forView's result comes from a separate VM realm; round-trip it to
    // compare ordinary JS objects while retaining exact coordinate values.
    const expected = JSON.parse(JSON.stringify(api.forView(rows, view)));
    const actual = JSON.parse(answers[index]);
    assert.deepEqual(actual, expected, `${name}: ${JSON.stringify(view)}`);
    assert.deepEqual(JSON.parse(JSON.stringify(query(zoom, ...bounds))), expected, `Wasm: ${name}`);
    totalFeatures += actual.features.length;
    if (actual.features.length === 0) emptyCases++;
    if (actual.features.length === 512) cappedCases++;
}
assert.ok(emptyCases > 0 && cappedCases > 0, "Expected empty and capped views");
console.log(`Rust stop parity OK: ${rows.length} source stops, ${cases.length} camera queries, ${totalFeatures} ordered features, ${pairCases} nearby platform pairs, ${emptyCases} empty and ${cappedCases} capped views`);
