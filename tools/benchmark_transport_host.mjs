// Run with Node, optionally passing a second checkout's app/src/main/assets.
// Add --motion to measure 300 intermediate frames after a fresh fix.
// This measures CPU work between the normalized feed and MapLibre's setData.
// Canvas drawing and worker/GPU time are deliberately outside the measurement.
import assert from "node:assert/strict";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

const motion = process.argv.includes("--motion");
const other = process.argv.slice(2).find(arg => arg !== "--motion");
const assets = other ? pathToFileURL(resolve(other) + "/")
  : new URL("../app/src/main/assets/", import.meta.url);
const noop = () => {};
const paint = new Proxy({
  measureText: text => ({ width: text.length * 7 }),
  getImageData: () => ({ width: 1, height: 1, data: new Uint8Array(4) }),
}, { get: (obj, key) => obj[key] ?? noop });
globalThis.document = { createElement: () => ({ getContext: () => paint }), addEventListener: noop, removeEventListener: noop };
globalThis.Path2D = class {};
for (const file of ["layer-runtime", "transport-symbols", "vehicle-markers", "geojson-motion",
  "module-host", "modules/live-transport"]) await import(new URL(file + ".js", assets));

const sources = new Map(), layers = new Map(), images = new Map();
let paintWrites = 0, uploads = 0, context, changes, patches = 0;
const map = {
  on: noop, off: noop,
  getSource: id => sources.get(id), removeSource: id => sources.delete(id),
  addSource(id, spec) { sources.set(id, { ...spec,
    setData(frame) { this.data = frame; uploads++; },
    updateData(diff) { changes = diff.update; patches++; },
  }); },
  getLayer: id => layers.get(id), removeLayer: id => layers.delete(id),
  addLayer(spec) { layers.set(spec.id, spec); },
  setPaintProperty(id, key, value) { layers.get(id).paint[key] = value; paintWrites++; },
  getImage: id => images.get(id), hasImage: id => images.has(id), removeImage: id => images.delete(id),
  addImage: (id, data) => images.set(id, data),
};
const host = new SloiModules.Host({ map });
host.register({ id: "spb-live", apiVersion: 1, version: "1", title: "Benchmark",
  capabilities: ["geojson"] }, ctx => { context = ctx; });
await host.enable("spb-live");
const options = {
  color: "#1a73f0", colorProperty: "color", opacity: 1, pointMinZoom: 12, pointLabelMinZoom: 13,
  pointRadius: 7, pointMarker: "vehicle", pointTransitionMs: 16000, pointHeading: "heading",
  pointType: "vehicleType", pointLabel: "label", pointLabelStyle: "vehicle", pointLabelColorProperty: "labelColor",
};
const count = 1000;
const times = [], cpuTimes = [];
const fixes = [];
for (let tick = 0; tick < 30; tick++) {
  const receivedAt = Date.UTC(2026, 9, 1) + tick * 16000;
  const stamp = new Date(receivedAt).toISOString();
  const rows = Array.from({ length: count }, (_, i) => ({
    VehicleId: 30000 + i, TransportType: "bus", RouteId: 200 + i % 80,
    RouteShortName: String(1 + i % 80), RouteDirection: i % 2, VehicleLabel: String(4000 + i),
    LicencePlate: "А" + (100 + i % 900) + "АА178", Direction: (i + tick) % 360, DateTime: stamp,
    Location: { Longitude: 30.31 + i / 10000 + tick / 100000, Latitude: 59.88 + i / 20000 },
  }));
  const data = SloiLiveTransport.normalizeVehicles(rows, { receivedAt, types: ["bus"], bounds: [[30, 59], [31, 60]] }).bus;
  if (motion && tick >= 28) fixes.push(data);
  const cpu = process.threadCpuUsage?.();
  const start = performance.now();
  context.setGeoJson("bus", data, options);
  if (tick >= 5) {
    times.push(performance.now() - start);
    if (cpu) {
      const elapsed = process.threadCpuUsage(cpu);
      cpuTimes.push((elapsed.user + elapsed.system) / 1000);
    }
  }
  else paintWrites = uploads = 0;
  const output = sources.get("module-spb-live:bus-source").data.features;
  assert.equal(output.length, count);
  assert.equal(output[0].properties.receivedAt, String(receivedAt));
  assert.equal(output[0].properties.__moduleVehicleHeading, tick);
  assert.equal(output.at(-1).properties.fleetNumber, "4999");
  assert.equal(output.at(-1).geometry.coordinates[0], rows.at(-1).Location.Longitude);
  assert.ok(images.has(output.at(-1).properties.__moduleLabelImage));
  assert.ok(!Object.hasOwn(data.features[0].properties, "__moduleColor"));
}
times.sort((a, b) => a - b);
cpuTimes.sort((a, b) => a - b);
const ms = quantile => +times[Math.ceil(times.length * quantile) - 1].toFixed(2);
const medianThreadCpuMs = cpuTimes.length ? +cpuTimes[Math.floor(cpuTimes.length / 2)].toFixed(2) : null;
console.log({ count, samples: times.length, medianMs: ms(.5), p90Ms: ms(.9), medianThreadCpuMs, uploads, paintWrites });
if (motion) {
  const original = globalThis.SloiGeoJsonMotion;
  let now = 0, tick;
  // Only the new instance receives the deterministic clock.
  globalThis.SloiGeoJsonMotion = { create(opts) {
    return original.create({ ...opts, now: () => now, cancelFrame: noop,
      requestFrame(callback) { tick = callback; return 1; } });
  } };
  for (const data of fixes) context.setGeoJson("moving", data, options);
  globalThis.SloiGeoJsonMotion = original;
  const step = () => { now += 40; const callback = tick; tick = null; callback(); };
  for (let i = 0; i < 60; i++) step();
  patches = uploads = 0;
  const cpu = process.threadCpuUsage?.();
  const start = performance.now();
  for (let i = 0; i < 300; i++) step();
  const elapsedMs = performance.now() - start;
  const used = cpu && process.threadCpuUsage(cpu);
  assert.equal(patches, 300);
  assert.equal(uploads, 0);
  assert.equal(changes.length, count);
  assert.ok(Math.abs(changes[0].addOrUpdateProperties[0].value - 28.9) < 1e-9);
  assert.ok(Math.abs(changes[0].newGeometry.coordinates[0] - 30.310289) < 1e-9);
  now = 15960; step();
  assert.equal(uploads, 1);
  assert.equal(tick, null);
  console.log({ count, patches, elapsedMs: +elapsedMs.toFixed(2),
    motionThreadCpuMs: used ? (used.user + used.system) / 1000 : null });
}
host.dispose();
