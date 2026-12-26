import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const ctx = vm.createContext({});
vm.runInContext(fs.readFileSync(new URL("../app/src/main/assets/layer-distances.js", import.meta.url), "utf8"), ctx);
const create = ctx.SloiLayerDistances.create;
let disk = null, full = false;
const storage = {
  getItem() { return disk; },
  setItem(k, v) {
    assert.equal(k, "sloi-layer-distances");
    if (full) throw new Error("full");
    disk = v;
  },
};
const ranges = create({ storage });
ranges.update(500);
assert.equal(ranges.visible("spb-live"), undefined);
assert.equal(disk, null);
const changes = [];
const stop = ranges.subscribe("spb-live", shown => changes.push(shown));
ranges.set("spb-live", 500);
ranges.update(490);
ranges.update(500);
assert.equal(ranges.visible("spb-live"), true);
for (const scale of [500.1,501,700,2000,NaN,-1]) ranges.update(scale);
assert.deepEqual(changes, [true, false], "No per-frame map style churn");
ranges.update(499);
assert.equal(ranges.visible("spb-live"), true);
ranges.set("spb-live", -1);
ranges.update(500000);
assert.equal(ranges.visible("spb-live"), true);
const copy = create({ storage });
copy.update(500000);
assert.equal(copy.visible("spb-live"), true);
ranges.set("spb-live", 0);
assert.equal(ranges.visible("spb-live"), undefined);
assert.deepEqual(JSON.parse(disk).ranges, {});
stop();
ranges.set("bookmarks", 1000);
assert.equal(ranges.visible("bookmarks"), false);
const beforeFit = disk;
ranges.beginMove("bookmarks");
assert.equal(ranges.visible("bookmarks"), true);
assert.equal(disk, beforeFit, "Showing a distant layer must not change the saved threshold");
ranges.update(250000);
assert.equal(ranges.visible("bookmarks"), true);
ranges.beginMove();
assert.equal(ranges.visible("bookmarks"), false);
const previous = disk;
full = true;
assert.throws(() => ranges.set("bookmarks", 500), /сохранить/);
assert.equal(ranges.value("bookmarks"), 1000);
assert.equal(previous, disk);
assert.throws(() => ranges.set("spb-metro", 502.3));
assert.throws(() => ranges.set("buildings", 300));
assert.throws(() => ranges.set("shadows", -1));
assert.throws(() => ranges.set("__proto__", 100));
full = false;
disk = '{"version":1,"ranges":{"unknown":200,"bookmarks":"200","spb-bus":1000,"spb-stops":500,"spb-live":300,"spb-metro":{},"__proto__":50}}';
const restored = create({ storage });
for (const id of ["bookmarks","unknown","spb-stops","spb-metro","__proto__"]) assert.equal(restored.visible(id), undefined);
assert.equal(restored.value("spb-bus"), 1000);
assert.equal(restored.value("spb-live"), 300);
assert.equal(restored.supports("spb-stops"), false);
assert.throws(() => restored.set("spb-stops", 500));
const specs = [
  {id:"route-line",type:"line"},
  {id:"route-point-icon",type:"symbol",minzoom:15,maxzoom:24},
  {id:"route-label",type:"symbol",minzoom:15.5},
];
const layers = new Map(specs.map(spec => [spec.id,{...spec}]));
const writes = [];
const map = {
  getLayer: id => layers.get(id),
  getLayoutProperty: (id,k) => layers.get(id)[k],
  setLayoutProperty(id,k,v) { layers.get(id)[k] = v; writes.push([id,k,v]); },
  setLayerZoomRange(id,min,max) { Object.assign(layers.get(id),{minzoom:min,maxzoom:max}); writes.push([id,min,max]); },
};
restored.update(900);
const release = restored.bindSource(map,"spb-bus","route",specs);
assert.equal(writes.length,1);
assert.equal(layers.get("route-point-icon").minzoom,0);
assert.equal(layers.get("route-line").visibility, undefined);
assert.equal(layers.get("route-point-icon").visibility, undefined);
assert.equal(layers.get("route-label").minzoom,15.5);
restored.update(450);
assert.equal(layers.get("route-point-icon").minzoom,0);
assert.equal(writes.length,1, "The removed stop threshold has no effect");
restored.update(1100);
assert.equal(layers.get("route-line").visibility,"none");
assert.equal(layers.get("route-point-icon").visibility,"none");
assert.equal(layers.get("route-label").visibility,"none");
restored.set("spb-bus",0);
assert.equal(layers.get("route-point-icon").minzoom,15);
assert.equal(layers.get("route-label").minzoom,15.5);
assert.equal(layers.get("route-point-icon").visibility,"visible");
assert.deepEqual(JSON.parse(disk).ranges, {"spb-live":300});
restored.set("spb-bus",1000);
assert.equal(layers.get("route-point-icon").minzoom,0);
assert.equal(layers.get("route-point-icon").visibility,"none");
layers.set("route-line",{visibility:"none"});
restored.update(100);
assert.equal(layers.get("route-line").visibility,"none","Do not change a new owner's layer");
release();
const count = writes.length;
restored.update(1600);
assert.equal(writes.length,count);
console.log("Layer ranges OK: boundary crossings, rollback, native defaults, captions, overlay ownership");
