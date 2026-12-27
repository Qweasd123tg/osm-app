// node tools/benchmark_stop_names.mjs
// Host-side computation benchmark. Requires Node.js and Rust.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { performance } from "node:perf_hooks";
import { fileURLToPath } from "node:url";

const root = new URL("../", import.meta.url);
const assets = new URL("app/src/main/assets/", root);
const catalogue = new URL("modules/bus-stops-spb.json", assets);
const catalogueBytes = readFileSync(catalogue);
const stops = JSON.parse(catalogueBytes.toString("utf8")).stops;
const samples = 24;
const repetitions = 8;
const zooms = [15.5, 16, 16.5, 17, 17.5, 18, 18.5];
let seed = 0x536c6f69;
function random() {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    return seed / 0x100000000;
}

// Use actual stops as representative pan targets throughout the catalogue.
// 390x844 logical pixels for the real MapLibre tile size of 512 pixels.
// Convert longitude to metres at the centre and latitude through Mercator.
const queries = [];
const width = 390;
const height = 844;
const earthCircumference = 40075016.686;
const areas = [];
for (let index = 0; index < 210; index++) {
    const [, , lon, lat] = stops[Math.floor(random() * stops.length)];
    const zoom = zooms[index % zooms.length];
    const longitudeSpan = 360 * width / (512 * Math.pow(2, zoom));
    const latitudeScale = Math.cos(lat * Math.PI / 180);
    const latitudeSpan = longitudeSpan * height / width * latitudeScale;
    const west = lon + longitudeSpan * (random() - 0.5) * 0.7 - longitudeSpan / 2;
    const south = lat + latitudeSpan * (random() - 0.5) * 0.7 - latitudeSpan / 2;
    const east = west + longitudeSpan;
    const north = south + latitudeSpan;
    queries.push([zoom, [west, south, east, north]]);
    const metresPerDegree = earthCircumference / 360;
    areas.push(longitudeSpan * latitudeScale * metresPerDegree * latitudeSpan * metresPerDegree / 1e6);
}
const views = queries.map(([zoom, [west, south, east, north]]) => ({
    zoom, bounds: [[west, south], [east, north]],
}));

// Execute the same production module in the host JS realm to avoid benchmark
// overhead from cross-realm VM calls. Every preparation gets a fresh cache.
const moduleSource = readFileSync(new URL("stop-names.js", assets), "utf8");
const createApi = new Function("window", moduleSource + "\nreturn window.SloiBusStops;");
async function prepareJs() {
    // Supplying the raw local catalogue excludes filesystem access and I/O
    // latency. The real stream read, UTF-8 decode, validation and index remain.
    const response = new Response(catalogueBytes);
    const api = createApi({ fetch: async () => response });
    const signal = new AbortController().signal;
    const start = performance.now();
    const rows = await api.catalog({ signal });
    api.forView(rows, { zoom: 16, bounds: [[29, 59], [29, 59]] });
    return { api, rows, elapsed: performance.now() - start };
}

// All Rust measurements come from inside the release-mode example, after
// warmups. Process startup, compilation and report serialization are excluded.
const rustResult = spawnSync("cargo", [
    "run", "--release", "--locked", "--quiet", "--manifest-path",
    fileURLToPath(new URL("native/layers/Cargo.toml", root)),
    "--example", "stop_bench", "--", fileURLToPath(catalogue),
], {
    cwd: fileURLToPath(root),
    input: JSON.stringify([queries, samples, repetitions]),
    encoding: "utf8",
    maxBuffer: 64 * 1024 * 1024,
});
if (rustResult.error) throw rustResult.error;
assert.equal(rustResult.status, 0, rustResult.stderr || "Rust benchmark failed");
const rust = JSON.parse(rustResult.stdout);

for (let index = 0; index < 3; index++) await prepareJs();
const preparation = [];
for (let index = 0; index < samples; index++) preparation.push((await prepareJs()).elapsed);
const { api, rows } = await prepareJs();
const answers = views.map(view => api.forView(rows, view));
assert.deepEqual(rust.answers, answers, "Benchmark must exercise equivalent queries and output");
const counts = answers.map(answer => answer.features.length);
const totalFeatures = counts.reduce((sum, count) => sum + count, 0);
const totalBytes = answers.reduce((sum, item) => sum + Buffer.byteLength(JSON.stringify(item)), 0);
assert.equal(rust.totalBytes, repetitions * totalBytes, "The UTF-8 output sizes must match");

const encoder = new TextEncoder();
let sink;
function batchObjects() {
    let count = 0;
    for (let repeat = 0; repeat < repetitions; repeat++) {
        for (const view of views) {
            sink = api.forView(rows, view);
            count += sink.features.length;
        }
    }
    return count;
}

function batchBytes() {
    let count = 0;
    for (let repeat = 0; repeat < repetitions; repeat++) {
        for (const view of views) {
            sink = encoder.encode(JSON.stringify(api.forView(rows, view)));
            count += sink.length;
        }
    }
    return count;
}

for (let index = 0; index < 5; index++) {
    batchObjects();
    batchBytes();
}
const objectMs = [], byteMs = [];
function measure(batch, timings, expected) {
    const start = performance.now();
    const count = batch();
    timings.push(performance.now() - start);
    assert.equal(count, expected);
}
const objectBatch = () => measure(batchObjects, objectMs, repetitions * totalFeatures);
const byteBatch = () => measure(batchBytes, byteMs, repetitions * totalBytes);
for (let index = 0; index < samples; index++) {
    // Alternate modes to limit the impact of transient GC and system load.
    if (index % 2 === 0) {
        objectBatch();
        byteBatch();
    } else {
        byteBatch();
        objectBatch();
    }
}
assert.ok(sink instanceof Uint8Array || sink.type === "FeatureCollection");

function stats(values) {
    const sorted = [...values].sort((a, b) => a - b);
    const middle = sorted.length / 2;
    return {
        median: sorted.length % 2 ? sorted[Math.floor(middle)] : (sorted[middle - 1] + sorted[middle]) / 2,
        p95: sorted[Math.ceil(sorted.length * 0.95) - 1],
    };
}
function print(name, values, count) {
    const { median, p95 } = stats(values);
    const batchTiming = `${median.toFixed(3)} / ${p95.toFixed(3)} ms`;
    const perQuery = count
        ? `   (${(median * 1000 / count).toFixed(3)} / ${(p95 * 1000 / count).toFixed(3)} µs/query)`
        : "";
    console.log(`${name.padEnd(29)} ${batchTiming}${perQuery}`);
}
const queriesPerBatch = queries.length * repetitions;
console.log(`${stops.length} stops, ${queries.length} viewports, z15.5–18.5, ${width}×${height} logical px`);
console.log(`Areas: ${Math.min(...areas).toFixed(3)}–${Math.max(...areas).toFixed(3)} km²; features: ${Math.min(...counts)}–${Math.max(...counts)}, mean ${(totalFeatures / queries.length).toFixed(1)}; mean output ${Math.round(totalBytes / queries.length)} UTF-8 bytes`);
console.log(`${samples} warmed samples of ${queriesPerBatch} queries, median / p95 of batch time`);
print("JS preparation", preparation);
print("Rust preparation", rust.prepMs);
print("JS query (objects)", objectMs, queriesPerBatch);
print("JS query (UTF-8 GeoJSON)", byteMs, queriesPerBatch);
print("Rust query (UTF-8 GeoJSON)", rust.batchMs, queriesPerBatch);
console.log(`UTF-8 median speedup: ${(stats(byteMs).median / stats(rust.batchMs).median).toFixed(2)}×; versus JS object-only ${(stats(objectMs).median / stats(rust.batchMs).median).toFixed(2)}×`);
console.log("Host timings exclude JNI, Android transport, IPC, MapLibre rendering and JS parsing of native results. The full production layer can also skip rebuilding captions when the visible rows are unchanged.");
