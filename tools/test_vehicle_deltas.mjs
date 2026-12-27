import assert from "node:assert/strict";

// Exercise the actual source, timing, ownership and backpressure logic with
// a deterministic frame clock. The Chromium test uses the real map worker.
let now = 0, tick = null;
const events = new Map(), sources = new Map(), layers = new Map(), images = new Map();
const noop = () => {};
globalThis.window = {
  Path2D: class {}, SloiTransportSymbols: {},
  SloiVehicleMarkers: { types: ["bus"], foreground: () => "#ffffff", body: () => ({}), icon: () => ({}) },
  document: { createElement: noop, addEventListener: noop, removeEventListener: noop },
  performance: { now: () => now },
  requestAnimationFrame(callback) { tick = callback; return 1; },
  cancelAnimationFrame() { tick = null; },
};
for (const file of ["layer-runtime", "geojson-motion", "module-host"]) {
  await import(new URL("../app/src/main/assets/" + file + ".js", import.meta.url));
}
const map = {
  on(type, listener) { events.set(type, listener); },
  off(type) { events.delete(type); },
  getSource: id => sources.get(id), removeSource: id => sources.delete(id),
  addSource(id, {data}) {
    sources.set(id, { data, full: 0, patches: [], busy: false,
      loaded() { return !this.busy; },
      setData(frame) { this.full++; this.data = frame; },
      updateData(diff) { this.patches.push(diff); },
    });
  },
  getLayer: id => layers.get(id), addLayer: layer => layers.set(layer.id, layer), removeLayer: id => layers.delete(id),
  setPaintProperty: noop,
  getImage: id => images.get(id), hasImage: id => images.has(id),
  addImage: (id, image) => images.set(id, image), removeImage: id => images.delete(id),
};
const id = "module-spb-live:bus-source";
let watch = { vehicleId: "0", number: "45", type: "bus" };
let ctx, watched;
const host = new window.SloiModules.Host({ map, getWatchedVehicle: () => watch,
  onVehicleFrame(source, feature) { assert.equal(source, id); watched = feature; } });
host.register({ id: "spb-live", apiVersion: 1, version: "1", title: "Live", capabilities: ["geojson"] },
  context => { ctx = context; });
await host.enable("spb-live");
const fleet = (count, degree, lon, second) => ({ type: "FeatureCollection",
  features: Array.from({length:count}, (_, i) => ({
    type: "Feature", id: "bus:" + i,
    properties: { vehicleType: "bus", vehicleId: String(i), route: "45", heading: i === 1 ? degree : 0,
      observationTime: new Date(Date.UTC(2026, 11, 1, 12, 0, second)).toISOString() },
    geometry: { type: "Point", coordinates: [i === 0 ? lon : 30.32 + i / 10000, 59.91] },
  })),
});
const submit = (data, pointTransitionMs = 1000) => ctx.setGeoJson("bus", data,
  {pointMarker:"vehicle",pointType:"vehicleType",pointHeading:"heading",pointTransitionMs});
const step = time => { now = time; const task = tick; tick = null; task(); };
const fire = (type, details) => events.get(type)({ type, sourceId:id, ...details });

submit(fleet(1000, 350, 30.33, 0));
const source = sources.get(id);
assert.equal(source.full, 0, "addSource already supplied the initial data");
submit(fleet(1000, 10, 30.331, 10));
assert.equal(source.full, 1);
const originalSlice = Array.prototype.slice;
let frameCopies = 0;
try {
  Array.prototype.slice = function (...args) {
    if (this.length === 1000 && this[0]?.type === "Feature") frameCopies++;
    return originalSlice.apply(this, args);
  };
  step(250);
} finally { Array.prototype.slice = originalSlice; }
assert.equal(frameCopies, 0, "Intermediate patches must not copy the entire fleet");
assert.deepEqual(source.patches[0].update.map(change => change.id), ["bus:0","bus:1"]);
assert.deepEqual(source.patches[0].update[0].newGeometry, watched.geometry);
assert.ok(Math.abs(watched.geometry.coordinates[0]-30.33025)<1e-9);
assert.deepEqual(source.patches[0].update[1], {
  id:"bus:1", addOrUpdateProperties:[{key:"__moduleVehicleHeading",value:355}],
});
const bytes = data => Buffer.byteLength(JSON.stringify(data));
assert(bytes(source.patches[0]) * 100 < bytes(source.data));
console.log("Worker payload, 2 moving of 1000:", bytes(source.data), "→", bytes(source.patches[0]), "JSON bytes");
fire("dataabort", { tile: {}, coord: {} });
fire("error", { tile: {} });
assert.equal(source.full, 1, "Tile cancellations during a pan do not invalidate the source");
source.busy = true;
step(450);
assert.equal(tick, null, "Worker backpressure must also stop animation callbacks");
now = 750;
assert.equal(source.patches.length, 1);
source.busy = false; fire("sourcedata");
assert.equal(source.patches.length, 2);
assert.equal(typeof tick, "function", "The worker's ready event resumes the animation");
assert.ok(Math.abs(watched.geometry.coordinates[0]-30.33075)<1e-9);
fire("dataabort");
assert.equal(source.full, 2, "An aborted source update requires a full baseline");
assert.deepEqual(source.data.features[0].geometry, watched.geometry);
step(1000);
assert.equal(source.full, 3);
assert.equal(source.data.features[0].geometry.coordinates[0], 30.331);
assert.equal(source.data.features[1].properties.__moduleVehicleHeading, 10);

// Only unique ids permit partial worker updates.
const duplicate = fleet(1000, 20, 30.332, 20);
duplicate.features[2].id = "bus:3";
submit(duplicate);
step(1250);
assert.equal(source.patches.length, 2);
step(2000);
submit(fleet(1000, 30, 30.333, 30));
step(2250);
assert.equal(source.patches.length, 3);
const full = source.full;
fire("error");
assert.equal(source.full, full+1, "A rejected update is replayed in full");
assert.deepEqual(source.data.features[0].geometry, watched.geometry);
fire("error");
assert.equal(source.full, full+1, "A second error does not loop");
step(2500);
assert.equal(source.patches.length, 3);
assert.equal(source.full, full+2);
source.busy = true;
step(2750);
assert.equal(tick, null);
submit(fleet(0, 0, 0, 0));
assert.equal(source.data.features.length, 0, "Clear the layer immediately during backpressure");
source.busy = false; fire("sourcedata");
assert.equal(tick, null);
assert.equal(source.data.features.length, 0, "A late ready event must not resurrect a removed vehicle");

// Motion may be enabled on an existing, previously static source. Its first
// frame still has to replace the static feed, even when that frame is empty.
await host.disable("spb-live");
await host.enable("spb-live");
submit(fleet(10, 0, 30.33, 0), 0);
const legacy = sources.get(id);
delete legacy.updateData;
submit(fleet(0, 0, 0, 0));
assert.equal(legacy.data.features.length, 0);
submit(fleet(10, 0, 30.33, 0));
submit(fleet(10, 20, 30.331, 10));
step(3000);
assert.ok(Math.abs(legacy.data.features[0].geometry.coordinates[0] - 30.33025) < 1e-9);
step(3750);
assert.equal(legacy.data.features[1].properties.__moduleVehicleHeading, 20);

await host.disable("spb-live");
await host.enable("spb-live");
submit(fleet(10, 0, 30.33, 0));
const rejects = sources.get(id);
let attempts = 0;
rejects.updateData = () => { attempts++; throw new Error("Unsupported diff"); };
submit(fleet(10, 20, 30.331, 10));
step(4000);
assert.ok(Math.abs(rejects.data.features[0].geometry.coordinates[0] - 30.33025) < 1e-9);
step(4250);
assert.equal(rejects.data.features[1].properties.__moduleVehicleHeading, 10);
assert.equal(attempts, 1, "Fall back to snapshots after a synchronous rejection");

// One vehicle keeps its original clock, another begins turning midway.
// Switching the watch needs the current, interpolated feature, and must
// not reuse either the old watched index or the last full snapshot.
await host.disable("spb-live");
await host.enable("spb-live");
submit(fleet(10, 350, 30.33, 0));
const overlap = sources.get(id);
submit(fleet(10, 350, 30.331, 10));
step(4750);
const retained = watched;
assert.ok(Math.abs(retained.geometry.coordinates[0] - 30.3305) < 1e-9);
submit(fleet(10, 10, 30.331, 20));
watch = { ...watch, vehicleId: "1" };
step(5000);
assert.equal(watched.id, "bus:1");
assert.equal(watched.properties.__moduleVehicleHeading, 355);
assert.equal(watched.properties.heading, 10);
step(5250);
assert.equal(watched.properties.__moduleVehicleHeading, 0);
const completed = overlap.patches.at(-1).update.find(change => change.id === "bus:0");
assert.equal(completed.newGeometry.coordinates[0], 30.331, "A finished move publishes its endpoint");
step(5500);
assert.deepEqual(overlap.patches.at(-1).update.map(change => change.id), ["bus:1"]);
fire("error");
assert.equal(overlap.data.features[0].geometry.coordinates[0], 30.331);
assert.equal(overlap.data.features[1].properties.__moduleVehicleHeading, 5);
assert.ok(Math.abs(retained.geometry.coordinates[0] - 30.3305) < 1e-9);
step(5750);
assert.equal(watched.properties.__moduleVehicleHeading, 10);
assert.equal(tick, null);

// An extension may fill all available properties before host decoration.
// The fallback snapshot can turn the raw heading without adding a 65th key.
await host.disable("spb-live");
await host.enable("spb-live");
const crowded = (heading, second) => {
  const frame = fleet(10, heading, 30.33, second);
  const props = frame.features[1].properties;
  for (let i = Object.keys(props).length; i < 64; i++) props["field" + i] = i;
  return frame;
};
submit(crowded(0, 0));
submit(crowded(90, 10));
step(6250);
assert.equal(sources.get(id).patches.length, 0);
assert.equal(Object.keys(watched.properties).length, 64);
assert.equal(watched.properties.heading, 45);
assert.ok(!Object.hasOwn(watched.properties, "__moduleVehicleHeading"));

// Settings can cover the map while its live source is busy. The worker
// receives the latest queued full fix, and the watched marker follows it.
await host.disable("spb-live");
await host.enable("spb-live");
submit(fleet(10, 350, 30.33, 0));
const covered = sources.get(id);
submit(fleet(10, 10, 30.331, 10));
step(6500);
assert.equal(watched.properties.__moduleVehicleHeading, 355);
assert.equal(covered.patches.length, 1);
covered.busy = true;
step(6750);
assert.equal(tick, null);
const fullBefore = covered.full;
host.setMapOccluded(true);
assert.equal(host.get("spb-live").status, "ready");
assert.equal(sources.get(id), covered);
assert.equal(tick, null);
assert.equal(covered.full, fullBefore);
submit(fleet(10, 40, 30.332, 20));
submit(fleet(10, 60, 30.333, 30));
submit(fleet(10, 40, 30.332, 20));
assert.equal(tick, null);
host.setMapOccluded(false);
covered.busy = false;
fire("sourcedata");
assert.equal(covered.full, fullBefore+1);
assert.equal(covered.data.features[0].geometry.coordinates[0], 30.333);
assert.equal(watched.properties.__moduleVehicleHeading, 60);
assert.equal(covered.patches.length, 1);
assert.equal(tick, null);

submit(fleet(10, 80, 30.334, 40));
step(7000);
assert.equal(watched.properties.__moduleVehicleHeading, 65);
host.setMapOccluded(true);
assert.equal(covered.data.features[0].geometry.coordinates[0], 30.334);
assert.equal(watched.properties.__moduleVehicleHeading, 80);
assert.equal(tick, null);
const fullSettled = covered.full;
host.setMapOccluded(true);
assert.equal(covered.full, fullSettled);

// Settings stay open while a preview/reconfiguration rebuilds the module.
// The replacement source must also avoid animation until the map returns.
await host.refresh("spb-live");
submit(fleet(10, 0, 30.33, 0));
const replacement = sources.get(id);
submit(fleet(10, 20, 30.331, 10));
assert.equal(replacement.data.features[0].geometry.coordinates[0], 30.331);
assert.equal(watched.properties.__moduleVehicleHeading, 20);
assert.equal(tick, null);
host.setMapOccluded(false);
submit(fleet(10, 40, 30.332, 20));
step(7250);
assert.equal(watched.properties.__moduleVehicleHeading, 25);
host.dispose();
assert.equal(tick, null);
assert.equal(events.size, 0);
assert.equal(sources.size, 0);
assert.equal(images.size, 0);
