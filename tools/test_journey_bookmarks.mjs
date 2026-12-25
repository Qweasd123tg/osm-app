import assert from "node:assert/strict";
import "../app/src/main/assets/saved-places.js";
import "../app/src/main/assets/bookmark-style.js";
import "../app/src/main/assets/journey-bookmarks.js";

const { create } = globalThis.SloiJourneyBookmarks;
const key = "sloi-saved-journeys";
let raw = null, failWrite = false;
const storage = {
  getItem(k) { assert.equal(k, key); return raw; },
  setItem(k, text) {
    assert.equal(k, key);
    if (failWrite) throw new Error();
    assert.ok(Buffer.byteLength(text) <= 192 * 1024);
    raw = text;
  },
};
const from = { name: "Вокзал", longitude: 30.36, latitude: 59.93 };
const to = { name: "Площадь", longitude: 30.31, latitude: 59.94 };
const preferences = { sort: "walk", directOnly: true, transportTypes: ["tram", "bus"] };
const draft = { mode: "transit", from: null, to, preferences };
let store = create({ storage });
assert.equal(store.find(draft), null);
const saved = store.save({ ...draft, name: "  На   работу ", categoryId: "week", pinned: true,
  preferences: { ...preferences, departureTime: "13:10" }, location: from,
  geometry: new Array(1000).fill(from), to: { ...to, entrances: [from] } });
assert.equal(saved.name, "На работу");
assert.equal(saved.from, null);
assert.deepEqual(saved.to, to);
assert.deepEqual(saved.preferences, { ...preferences, transportTypes: ["bus", "tram"] });
assert.doesNotMatch(raw, /13:10|Вокзал|geometry|entrances|departureTime|location/);
store = create({ storage });
assert.deepEqual(store.list(), [saved]);
assert.deepEqual(store.find({ ...draft, to: { ...to, name: "Другое название" } }), saved);
assert.equal(store.find({ ...draft, from }), null);
const copy = store.list()[0];
copy.to.name = "Иное";
copy.preferences.transportTypes.pop();
assert.deepEqual(store.find(draft), saved);
const renamed = store.save({ ...draft, name: "Офис", preferences: { ...preferences, transportTypes: ["bus", "tram", "bus"] } });
assert.equal(renamed.id, saved.id);
assert.equal(renamed.pinned, true);
assert.equal(renamed.categoryId, "week");
assert.equal(store.list().length, 1);
assert.equal(store.setPinned(saved.id, false), true);
assert.equal(store.setPinned("missing", true), false);
store.reconcileCategories(new Set(["week"]));
assert.equal(store.find(draft).categoryId, "week");
store.reconcileCategories(new Set());
store = create({ storage });
assert.equal(store.find(draft).categoryId, "");
assert.equal(store.find(draft).pinned, false);
for (const change of [{ sort: "duration" }, { directOnly: false }, { transportTypes: ["bus"] }, { localOnly: true }]) {
  const alternate = { ...draft, preferences: { ...preferences, ...change } };
  assert.equal(store.find(alternate), null);
  store.save({ ...alternate, name: "Иначе" });
}
for (const mode of ["walk", "bicycle", "transit"]) {
  const there = store.save({ name: "Туда", from, to, mode });
  assert.equal(store.find({ from: to, to: from, mode }), null);
  const back = store.save({ name: "Назад", from: to, to: from, mode });
  assert.notEqual(there.id, back.id);
}
assert.equal(store.list().length, 11);
assert.equal(create({ storage }).find({ ...draft, preferences: { ...preferences, localOnly: true } }).preferences.localOnly, true);
for (const patch of [{ from: undefined }, { to: null }, { to: { ...to, longitude: 181 } },
  { mode: "car" }, { name: "   " }, { preferences: { sort: "unknown" } }, { preferences: { transportTypes: [] } }]) {
  assert.throws(() => store.save({ ...draft, name: "Тест", ...patch }));
}
const before = store.list();
failWrite = true;
assert.throws(() => store.setPinned(saved.id, true));
assert.throws(() => store.remove(saved.id));
assert.deepEqual(store.list(), before);
failWrite = false;
store.remove(saved.id);
assert.equal(create({ storage }).find(draft), null);
raw = JSON.stringify({ version: 1, journeys: [saved, null, { ...saved, id: "copy" }, { ...saved, to: null }] });
assert.deepEqual(create({ storage }).list(), [saved]);
for (const malformed of ["{", '{"version":2,"journeys":[]}', "я".repeat(100000)]) {
  raw = malformed;
  store = create({ storage });
  assert.equal(store.loadError, true);
  assert.throws(() => store.save(saved));
  assert.equal(raw, malformed);
}
raw = null;
store = create({ storage });
let count = 0;
assert.throws(() => {
  for (let i = 0; i < 300; ++i) {
    const long = "я".repeat(160);
    store.save({ name: long, mode: "walk", from: { ...from, name: long }, to: { ...to, latitude: i / 100, name: long } });
    ++count;
  }
}, /Нет места/);
assert.equal(create({ storage }).list().length, count);

raw = null;
store = create({ storage });
const marker = { text: "🚲БЦ", color: globalThis.SloiSavedPlaces.palette[2] };
const styled = store.save({ ...draft, name: "Прогулка", marker, categoryId: "week" });
assert.deepEqual(create({ storage }).find(draft).marker, marker);
styled.marker.text = "changed";
store.list()[0].marker.color = "changed";
assert.deepEqual(store.find(draft).marker, marker);
store.save({ ...draft, name: "Велопрогулка" });
store.setPinned(styled.id, true);
store.reconcileCategories(new Set());
assert.deepEqual(store.find(draft).marker, marker);
assert.equal(store.list().length, 1, "Style must not change route identity");
store.save({ ...draft, name: "Снова прогулка", marker: { icon: "bicycle", color: "invalid", extra: true } });
assert.deepEqual(create({ storage }).find(draft).marker, { icon: "bicycle" });
store.save({ ...draft, name: "По умолчанию", marker: undefined });
assert.equal(create({ storage }).find(draft).marker, undefined);
console.log("Journey bookmark storage tests passed");
