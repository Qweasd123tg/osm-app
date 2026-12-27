import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";
import { nativeMapStyle } from "./prepare_native_map_style.mjs";

const assets = new URL("../app/src/main/assets/", import.meta.url);
const context = vm.createContext({
  window: { location: { href: "https://appassets.androidplatform.net/assets/index.html" } },
  URL,
});
for (const filename of ["building-info.js", "basemap.js", "layer-settings.js"]) {
  vm.runInContext(readFileSync(new URL(filename, assets), "utf8"), context, { filename });
}
const app = readFileSync(new URL("app.js", assets), "utf8");
const plain = value => JSON.parse(JSON.stringify(value));
const fragment = (start, end) => {
  const a = app.indexOf(start);
  assert.ok(a >= 0, start);
  const b = app.indexOf(end, a);
  assert.ok(b > a, end);
  return app.slice(a, b);
};

for (const theme of ["light", "dark"]) {
  const web = plain(context.window.SloiBasemap.createStyle(theme));
  const expected = web.layers.filter(layer => layer.metadata["sloi:basemap-theme"] === theme);
  const state = context.window.SloiLayerSettings.normalizeState({ basemap: theme });
  const footprint = expected.find(layer => layer.id === `base-${theme}:building`);
  const native = nativeMapStyle(theme);
  assert.equal(native.version, 8);
  assert.equal(native.sprite, "asset://vendor/ofm-sprite");
  assert.deepEqual(native.sources, web.sources);
  assert.equal(native.glyphs, web.glyphs);
  assert.deepEqual(native.light, web.light);
  assert.equal(native.layers.length, expected.length + 1);
  assert.equal(new Set(native.layers.map(layer => layer.id)).size, native.layers.length);
  assert.ok(native.layers.every(layer => layer.layout.visibility === "visible"));
  assert.ok(native.layers.every(layer => !layer.source || Object.hasOwn(native.sources, layer.source)));

  // Use the app's own functions and layer-construction expression to verify
  // that the prototype has the same clipped physical heights, filter,
  // initial opacity, lighting and building footprint.
  let webVolumes;
  Object.assign(context, {
    state,
    offlineBasemap: { isUsingStreets: () => false },
    buildingAlpha: () => state.buildingOpacity,
    map: { addLayer(layer) { webVolumes = plain(layer); } },
    setPaintIfChanged(id, property, value) {
      assert.equal(id, footprint.id);
      footprint.paint[property] = plain(value);
    },
  });
  vm.runInContext(fragment("function buildingColors()", "\nfunction buildingScale()"), context);
  vm.runInContext(fragment(
    'map.addLayer({\n      id: "basemap-volumes"',
    "\n    map.addLayer({\n      id: \"buildings-flat\"",
  ), context);
  vm.runInContext("const alpha = state.buildingOpacity; " + fragment(
    'setPaintIfChanged("base-" + state.basemap + ":building"',
    '\n  setPaintIfChanged("ground-shadows"',
  ), vm.createContext({
    state,
    setPaintIfChanged: context.setPaintIfChanged,
  }));
  assert.deepEqual(native.layers.find(layer => layer.id === "basemap-volumes"), webVolumes);
  assert.deepEqual(native.layers.find(layer => layer.id === footprint.id), footprint);

  // Preserve every layer's other properties. Only the basemap volume has
  // been added. No off-theme source, texture or different text field is used.
  const actual = native.layers.filter(layer => layer.id !== "basemap-volumes");
  assert.deepEqual(actual.toSorted((a, b) => a.id.localeCompare(b.id)), expected.toSorted((a, b) => a.id.localeCompare(b.id)));

  // Replay the application ordering with the inactive theme and empty map
  // overlays removed. House-number placement sees the roofs beneath it.
  const order = expected.map(layer => layer.id).concat([
    "basemap-volumes", "building-numbers", "transport-icons-anchor",
  ]);
  context.map = {
    getLayersOrder: () => order.slice(),
    moveLayer(id, before) {
      order.splice(order.indexOf(id), 1);
      order.splice(order.indexOf(before), 0, id);
    },
  };
  vm.runInContext(fragment(
    "for (const id of map.getLayersOrder()) {\n      if (/^base-",
    "\n    // Saved locations",
  ), context);
  context.buildingInfo = { baseNumberLayers: [`base-${theme}:housenumber`] };
  vm.runInContext(fragment(
    "for (const id of buildingInfo.baseNumberLayers) map.moveLayer(",
    "\n    mapReady = true;",
  ), context);
  assert.deepEqual(native.layers.map(layer => layer.id),
    order.filter(id => id !== "building-numbers" && id !== "transport-icons-anchor"));
}
console.log("Native style matches both WebView basemap themes and vector building geometry");
