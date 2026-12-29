import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const context = vm.createContext({ TextEncoder });
for (const file of ["layer-runtime.js", "data-extension.js", "layer-library.js"]) {
  const path = new URL(`../app/src/main/assets/${file}`, import.meta.url);
  vm.runInContext(fs.readFileSync(path, "utf8"), context, { filename: file });
}

const api = context.SloiDataExtension;
const libraryApi = context.SloiLayerLibrary;
const runtime = context.SloiLayerRuntime;
const filename = "spb-drinking-water.sloi.json";
const sample = fs.readFileSync(new URL(`../app/src/main/assets/catalog/${filename}`, import.meta.url), "utf8");
const parsed = api.prepareImport(filename, sample);
const entry = libraryApi.normalizeEntry(parsed);
assert.equal(entry.id, "custom-extension-spb-drinking-water");
assert.equal(entry.extension.attribution, "© OpenStreetMap contributors");
assert.equal(entry.extension.license, "ODbL-1.0");
assert.equal(entry.extension.minZoom, 13);
assert.equal(entry.extension.filterEnabled, false);
const features = entry.data.features;
assert.ok(features.length >= 100);
assert.equal(new Set(features.map((feature) => feature.id)).size, features.length);
assert.ok(features.every((feature) => /^osm-node-\d+$/.test(feature.id) && feature.geometry.type === "Point"));
const filter = entry.extension.filter;
const matching = features.filter((feature) => feature.properties[filter.property] === filter.value);
assert.ok(matching.length > 0 && matching.length < features.length, "Фильтр меняет реальный пример");

const plain = api.prepareImport("мой.geojson", "\ufeff" + JSON.stringify(features[0]));
const plainEntry = libraryApi.normalizeEntry(plain);
assert.equal(plainEntry.name, "мой");
assert.equal(plainEntry.featureCount, 1);
assert.equal(plainEntry.extension, undefined);
assert.equal(api.prepareImport("provider-file.json", sample).id, entry.id);
assert.throws(() => api.prepareImport("пустой.sloi.json", "{}"), /версии/);
assert.throws(() => api.prepareImport(filename, '{'), /синтаксиса/);
assert.throws(() => api.prepareImport(filename, "ж".repeat(1024 * 1024 + 1)), /2 МиБ/);

function fromManifest(changes) {
  return api.prepareImport(filename, JSON.stringify({ ...JSON.parse(sample), ...changes }));
}
const rule = { label: "По тарифу", property: "fee", value: 1 };
const legacy = fromManifest({ revision: undefined, license: undefined, filter: rule });
assert.ok(!("revision" in legacy.extension));
assert.ok(!("revision" in libraryApi.normalizeEntry(legacy).extension));
assert.equal(fromManifest({ revision: 2147483647 }).extension.revision, 2147483647);
for (const revision of [null, 0, -1, 1.5, 2147483648, "1", true]) {
  assert.throws(() => fromManifest({ revision }), /Ревизия/);
  assert.throws(() => api.normalizeMetadata({ ...entry.extension, revision }), /Ревизия/);
}
for (const license of [undefined, null, "", " \t"]) {
  assert.throws(() => fromManifest({ revision: 1, license }), /Лицензия/);
  assert.throws(() => api.normalizeMetadata({ ...entry.extension, revision: 1, license }), /Лицензия/);
}
for (const id of ["./evil", "snake_case", "X11", "-foo", "e".repeat(45), "spb-"]) {
  assert.throws(() => fromManifest({ id }), /Идентификатор/);
}
assert.throws(() => fromManifest({ style: { minZoom: 20 } }), /Масштаб/);
assert.throws(() => fromManifest({ style: { minZoom: 12.5 } }), /Масштаб/);
assert.throws(() => fromManifest({ filter: { label: "Неверный", property: "constructor", value: "ok" } }), /поле GeoJSON/);
assert.throws(() => fromManifest({ filter: { label: "Неверный", property: "fee", value: ["get", "name"] } }), /поле GeoJSON/);
assert.throws(() => fromManifest({ filter: { label: "Неверный", property: "fee", value: "no", enabled: "yes" } }), /состояние фильтра/);
assert.throws(() => libraryApi.normalizeEntry({ ...entry, id: "custom-other" }), /не совпадает/);
assert.throws(() => libraryApi.normalizeEntry(fromManifest({ style: { color: "red" } })), /#rrggbb/);
assert.throws(() => libraryApi.normalizeEntry(fromManifest({ data: { type: "Point", coordinates: [190, 50] } })), /координата вне/);

const markup = '<img onerror="alert(1)" src=foo>&';
const injected = fromManifest({ attribution: markup, execute: "ignored", endpoint: "https://invalid.example/" });
assert.equal(injected.extension.attribution, markup);
assert.equal(api.attributionHtml(injected.extension), "&lt;img onerror=&quot;alert(1)&quot; src=foo&gt;&amp;");
assert.equal(injected.extension.endpoint, undefined);
assert.equal(injected.execute, undefined);
assert.equal(api.attributionHtml(undefined), undefined);

const hiddenPoint = features.find((feature) => feature.properties[filter.property] !== filter.value).geometry.coordinates;
assert.deepEqual([...api.nearestVisiblePoint(entry, hiddenPoint)], [...hiddenPoint]);
const filtered = { ...entry, extension: { ...entry.extension, filterEnabled: true } };
const visiblePoint = api.nearestVisiblePoint(filtered, hiddenPoint);
assert.ok(matching.some(({ geometry }) => geometry.coordinates.every((value, i) => value === visiblePoint[i])));
assert.equal(api.nearestVisiblePoint({
  ...filtered, extension: { ...filtered.extension, filter: { ...filter, value: true } },
}, hiddenPoint), null);

function checkFocus(type, coordinates, center, expected) {
  const { data } = libraryApi.normalizeEntry({ ...plainEntry, data: { type, coordinates } });
  const result = api.nearestVisiblePoint({ data }, center);
  assert.ok(result.every((value, i) => Math.abs(value - expected[i]) < 1e-8),
    `${type}: ${result}, ожидалось ${expected}`);
}
checkFocus("MultiPoint", [[0, 0], [179, 0]], [-179, 0], [179, 0]);
checkFocus("LineString", [[0, 60], [0, 60], [10, 60]], [4, 61], [4, 60]);
checkFocus("MultiLineString", [[[1, 0], [1, 1]], [[7, 4], [7, 7]]], [8, 6], [7, 6]);
const outer = [[0, 0], [10, 0], [10, 10], [0, 10], [0, 0]];
const hole = [[2, 2], [2, 8], [8, 8], [8, 2], [2, 2]];
checkFocus("Polygon", [outer, hole], [1, 6], [1, 6]);
checkFocus("Polygon", [outer, hole], [3, 5], [2, 5]);
checkFocus("MultiPolygon", [[outer], [outer.map(([x, y]) => [x + 20, y])]], [21, 11], [21, 10]);

const style = runtime.geoJsonStyle(entry.id, entry.color);
const layers = new Map(style.layers.map((layer) => [layer.id, { ...layer }]));
const writes = [];
const map = {
  getLayer: (id) => layers.get(id),
  getFilter: (id) => layers.get(id).filter,
  setLayerZoomRange(id, minZoom, maxZoom) {
    Object.assign(layers.get(id), { minzoom: minZoom, maxzoom: maxZoom });
    writes.push(["zoom", id]);
  },
  setFilter(id, expression) {
    layers.get(id).filter = expression;
    writes.push(["filter", id]);
  },
};
api.applyToMap(map, style.layers, entry.extension);
assert.equal(writes.length, 3, "На старте меняется только масштаб");
api.applyToMap(map, style.layers, { ...entry.extension, minZoom: 17, filterEnabled: true });
assert.equal(writes.length, 9);
for (const layer of style.layers) {
  assert.equal(layers.get(layer.id).minzoom, 17);
  const actual = layers.get(layer.id).filter;
  assert.equal(actual[0], "all");
  assert.equal(actual[1], layer.filter, "Остаётся исходное ограничение по геометрии");
  assert.deepEqual(JSON.parse(JSON.stringify(actual[2])), ["==", ["get", "Оплата"], "Бесплатно"]);
}
api.applyToMap(map, style.layers, { ...entry.extension, minZoom: 17, filterEnabled: true });
assert.equal(writes.length, 9, "Повтор без изменений не отправляет команды MapLibre");
api.applyToMap(map, style.layers, { ...entry.extension, minZoom: 17 });
for (const layer of style.layers) assert.equal(layers.get(layer.id).filter, layer.filter);
layers.clear();
api.applyToMap(map, style.layers, entry.extension);
assert.equal(writes.length, 12, "Выключенный слой не получает команд");

const records = new Map();
const database = {
  transaction() {
    const transaction = {
      abort() { queueMicrotask(() => transaction.onabort?.()); },
      objectStore() {
        const request = (action, finish = false) => {
          const result = {};
          queueMicrotask(() => {
            result.result = action();
            result.onsuccess?.();
            if (finish) transaction.oncomplete?.();
          });
          return result;
        };
        return {
          get: (id) => request(() => records.get(id)),
          getAll: () => request(() => [...records.values()]),
          put: (record) => request(() => records.set(record.id, record), true),
          delete: (id) => request(() => records.delete(id), true),
        };
      },
    };
    return transaction;
  },
};
const library = new libraryApi.Library();
library.database = database;
await library.put(plainEntry);
await library.put(parsed);
await library.updateExtensionSettings(entry.id, { minZoom: 16, filterEnabled: true });
await assert.rejects(library.put(parsed), /уже установлен/);
await assert.rejects(library.updateExtensionSettings(entry.id, { minZoom: -1, filterEnabled: true }), /Масштаб/);
await assert.rejects(library.updateExtensionSettings(plainEntry.id, { minZoom: 8, filterEnabled: false }), /нет настроек/);
const reopened = new libraryApi.Library();
reopened.database = database;
const { entries, warnings } = await reopened.load();
assert.equal(warnings.length, 0);
assert.equal(entries.length, 2);
const saved = entries.find((item) => item.id === entry.id);
assert.equal(saved.extension.minZoom, 16);
assert.equal(saved.extension.filterEnabled, true);
assert.equal(saved.featureCount, entry.featureCount);
await reopened.remove(entry.id);
assert.equal((await library.load()).entries.length, 1);
const first = fromManifest({ revision: 1, name: "Новые точки", attribution: "Новый источник", data: features[0],
  style: { minZoom: 9, color: "#abcdef" }, filter: { ...rule, label: "Другая подпись" } });
await assert.rejects(library.updatePackage(first, 0, () => true), /удалён/);
await reopened.put({ ...legacy, enabled: false, opacity: .35 });
assert.equal((await library.load()).entries.find((item) => item.id === entry.id).extension.minZoom, 13);
await library.updateExtensionSettings(entry.id, { minZoom: 18, filterEnabled: true });
await library.updateColor(entry.id, "#010203");
await assert.rejects(library.put(first), /уже установлен/);
const beforeUpdate = records.get(entry.id);
assert.equal(await library.updatePackage(first, 0), null);
assert.equal(await library.updatePackage(first, 0, () => false), null);
assert.equal(records.get(entry.id), beforeUpdate, "Отмена оставляет старую запись");
let prompt;
context.confirm = (message) => { prompt = message; return true; };
const updated = await library.updatePackage(first, 0, next => api.confirmUpdate(beforeUpdate, next));
for (const part of ["без ревизии", "ревизия 1", first.name, "Новый источник", "ODbL-1.0", "Объектов: 1", "Границы"]) {
  assert.ok(prompt.includes(part), part);
}
assert.equal(updated.featureCount, 1);
assert.equal(updated.name, first.name);
assert.equal(updated.extension.attribution, first.extension.attribution);
assert.equal(updated.extension.filter.label, first.extension.filter.label);
assert.equal(updated.extension.filterEnabled, true);
assert.equal(updated.extension.revision, 1);
assert.equal(updated.extension.minZoom, 18);
assert.equal(updated.enabled, false);
assert.equal(updated.opacity, .35);
assert.equal(updated.color, "#010203");
assert.deepEqual((await reopened.load()).entries.find(item => item.id === entry.id), updated);

const second = fromManifest({ revision: 2, filter: { ...rule, value: "1" } });
await assert.rejects(library.updatePackage(legacy, 1, () => true), /более новая/);
await assert.rejects(library.updatePackage(first, 1, () => true), /более новая/);
await assert.rejects(library.updatePackage(second, 0, () => true), /изменился/);
await assert.rejects(library.updatePackage({ ...second, data: null }, 1, () => true), /GeoJSON/);
assert.equal(records.get(entry.id), updated);
assert.equal((await library.updatePackage(second, 1, () => true)).extension.filterEnabled, false, "Тип значения изменился");
await assert.rejects(library.updatePackage(first, 2, () => true), /более новая/);
const changed = { ...rule, property: "other", value: "1", enabled: true };
assert.equal((await library.updatePackage(fromManifest({ revision: 3, filter: changed }), 2, () => true)).extension.filterEnabled, true);
assert.equal((await library.updatePackage(fromManifest({ revision: 4, filter: undefined }), 3, () => true)).extension.filterEnabled, false);

// An invalid row is invisible after restore. Reinstall only repairs the matching key.
records.set(entry.id, { ...entry, extension: { ...entry.extension, minZoom: 99 } });
assert.equal((await library.load()).warnings.length, 1);
await assert.rejects(library.put({ ...plainEntry, id: entry.id }), /уже установлен/);
for (let i = 0; i < 3; i += 1) await library.put({ ...plainEntry, id: `custom-fill-${i}` });
await assert.rejects(library.put({ ...plainEntry, id: "custom-extra" }), /не больше 5/);
await library.put(parsed);
assert.equal(records.size, 5);
assert.equal((await library.load()).warnings.length, 0);
await assert.rejects(library.put(parsed), /уже установлен/);
records.set(entry.id, { ...plainEntry, id: entry.id });
await assert.rejects(library.put(parsed), /уже установлен/);
await assert.rejects(library.updatePackage(first, 0, () => true), /изменился/);

const damaged = { ...entry, data: null };
records.set(entry.id, damaged);
for (const [id, record] of records) {
  if (id !== entry.id) records.set(id, { ...record, padding: "x".repeat(2 * 1024 * 1024) });
}
await assert.rejects(library.put(parsed), /8 МиБ/);
assert.equal(records.get(entry.id), damaged);
records.set(entry.id, legacy);
await assert.rejects(library.updatePackage(first, 0, () => true), /8 МиБ/);
assert.equal(records.get(entry.id), legacy);
records.set(entry.id, damaged);
await library.remove("custom-fill-2");
await library.put(parsed);
assert.equal(records.get(entry.id).featureCount, entry.featureCount);

// Exercise the pair linked from docs, including an update with no filter on either side.
records.clear();
function example(revision) {
  const file = `walk-${revision}.sloi.json`;
  return api.prepareImport(file, fs.readFileSync(new URL(`../docs/examples/${file}`, import.meta.url), "utf8"));
}
const walk = await library.put(example(1));
assert.equal(walk.featureCount, 2);
const walkUpdate = await library.updatePackage(example(2), walk.extension.revision, () => true);
assert.equal(records.size, 1);
assert.equal(walkUpdate.featureCount, 3);
assert.equal(walkUpdate.data.features[2].geometry.type, "Polygon");
assert.ok(walkUpdate.bounds[1][0] > walk.bounds[1][0]);

console.log("Data extension OK");
