import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const context = vm.createContext({ URL });
vm.runInContext(fs.readFileSync(new URL('../app/src/main/assets/saved-places.js', import.meta.url), 'utf8'), context);
vm.runInContext(fs.readFileSync(new URL('../app/src/main/assets/bookmark-style.js', import.meta.url), 'utf8'), context);
const { create, parseCoordinates, permalink, geoIntent, palette } = context.SloiSavedPlaces;
const first = { latitude: 59.923456, longitude: 30.123456, name: 'Парк, вход 1', role: 'favorite', address: 'улица Примерная, 1' };
const other = { ...first, latitude: 60.01, name: 'Дом на улице' };
let disk = null, full = false;
const storage = { getItem: () => disk, setItem: (key, raw) => {
  assert.equal(key, 'sloi-saved-places');
  if (full) throw new Error('disk full');
  disk = raw;
} };
const places = create({ storage });
const initial = places.save(first);
const edited = places.save({ ...first, name: 'Прогулка' });
assert.equal(edited.id, initial.id);
assert.equal(places.list().length, 1);
assert.equal(places.find({ ...first, latitude: first.latitude - .0000003 }).name, 'Прогулка');
assert.equal(places.matching('ул при')[0].id, edited.id);
assert.equal(places.matching('  проГУЛ ')[0].id, edited.id);
assert.equal(places.matching('Нет здесь').length, 0);
places.list()[0].name = 'changed';
assert.equal(places.list()[0].name, 'Прогулка');
const home = places.save({ ...other, role: 'home' });
assert.equal(home.name, 'Дом');
assert.equal(places.list()[0].id, home.id);
assert.equal(create({ storage }).list().length, 2);
assert.throws(() => places.save({ ...first, latitude: 62, role: 'home' }));
assert.equal(places.list().length, 2);
const replaced = places.save({ ...other, latitude: 61, role: 'home' }, { replaceRole: true });
assert.equal(places.list().length, 2);
assert.equal(create({ storage }).list()[0].latitude, 61);
full = true;
assert.throws(() => places.remove(replaced.id));
assert.throws(() => places.save({ ...first, name: 'Утерянное' }));
assert.equal(places.list().length, 2);
assert.equal(places.find(first).name, 'Прогулка');
full = false;
places.remove(initial.id);
assert.equal(create({ storage }).list().length, 1);
for (const invalid of [null, '', '59.95', '91, 10', '42.5, 190', '1 2', 'Парк, 40', '55.1,30.0x',
  'geo:0,0?q=Парк', 'http://www.openstreetmap.org/?mlat=58&mlon=30',
  'https://example.org/?mlat=58&mlon=30','https://openstreetmap.org/?mlat=&mlon=30']) {
  assert.equal(parseCoordinates(invalid), null, String(invalid));
}
for (const good of ['59.923456 30.123456','59.923456; 30.123456', 'geo:59.923456,30.123456?z=15',
  'geo:0,0?q=59.923456,30.123456(%D0%9F%D0%B0%D1%80%D0%BA)', permalink(first),
  'https://openstreetmap.org/#map=16/59.923456/30.123456']) {
  const point = parseCoordinates(good);
  assert.equal(point?.latitude, first.latitude, good);
  assert.equal(point.longitude, first.longitude);
}
assert.equal(geoIntent('geo:0,0?q=Невский+проспект').query, 'Невский проспект');
assert.equal(geoIntent('geo:0,0?q=59.9,30.3(Парк)').place.name, 'Парк');
assert.equal(geoIntent('geo:0,0?q=920,30.3'), null);
assert.equal(geoIntent('mailto:hello'), null);
assert.equal(parseCoordinates('0, 0').longitude, 0);
assert.equal(parseCoordinates('-12.34, -65.43').latitude, -12.34);
assert.throws(() => places.save({ ...other, role: 'test' }));
assert.throws(() => places.save({ ...other, latitude: NaN }));
assert.throws(() => places.save({ ...other, longitude: 181 }));
for (let n = 1; n < 200; n++) places.save({ ...first, longitude: n / 100 });
assert.throws(() => places.save({ ...first, longitude: 25 }));
assert.equal(create({ storage }).list().length, 200);
disk = 'bad';
const damaged = create({ storage });
assert.equal(damaged.loadError, true); assert.equal(damaged.list().length, 0);
assert.throws(() => damaged.save(first));
assert.equal(disk, 'bad', 'Never overwrite an unreadable collection');
console.log('Saved places OK: edit, replace, disk failure, bounds, limits, geo and OSM links');

// Start with the exact on-disk shape used before categories and pinning.
disk = JSON.stringify({ version: 1, places: [
  { ...first, id: 'park' }, { ...other, id: 'home', role: 'home', name: 'Дом' },
] });
const oldDisk = disk;
const bookmarks = create({ storage });
assert.equal(bookmarks.list().length, 2);
assert.equal(bookmarks.find(first).categoryId, '');
assert.equal(bookmarks.find(other).pinned, false);
assert.equal(disk, oldDisk);
assert.throws(() => bookmarks.createCategory('  '));
assert.throws(() => bookmarks.createCategory('Без категории'));
const group = bookmarks.createCategory('  Зелёные   места ');
assert.equal(group.name, 'Зелёные места');
assert.throws(() => bookmarks.createCategory('зеленые места'));
const cafes = bookmarks.createCategory('Кафе');
bookmarks.categories()[0].name = 'Ошибка';
assert.equal(bookmarks.categories()[0].name, group.name);
assert.throws(() => bookmarks.renameCategory(cafes.id, group.name));
assert.throws(() => bookmarks.save({ ...first, categoryId: 'missing' }));
bookmarks.save({ ...first, categoryId: group.id, pinned: true });
bookmarks.save({ ...first, name: 'Сад' });
assert.equal(bookmarks.find(first).pinned, true);
assert.equal(bookmarks.matching('Зелен Сад')[0].id, 'park');
assert.equal(bookmarks.setPinned('home', true).pinned, true);
assert.throws(() => bookmarks.setPinned('missing', true));
assert.throws(() => bookmarks.setPinned('home', 'false'));
assert.equal(bookmarks.renameCategory(group.id, 'Выходные').id, group.id);
assert.equal(bookmarks.matching('Зелен').length, 0);
const restored = create({ storage });
assert.equal(restored.matching('выход')[0].categoryId, group.id);
assert.equal(restored.list()[0].name, 'Дом');
assert.ok(restored.list().every(item => item.pinned));
const snapshot = disk;
full = true;
assert.throws(() => restored.removeCategory(group.id));
assert.throws(() => restored.renameCategory(group.id, 'Новое'));
assert.throws(() => restored.createCategory('Категория'));
assert.throws(() => restored.setPinned('home', false));
assert.equal(restored.categories().length, 2);
assert.equal(restored.matching('выход')[0].categoryId, group.id);
assert.equal(restored.find(other).pinned, true);
assert.equal(disk, snapshot);
full = false;
restored.setPinned('home', false);
restored.removeCategory(group.id);
const after = create({ storage });
assert.equal(after.categories().length, 1);
assert.equal(after.categories()[0].id, cafes.id);
assert.equal(after.list().length, 2);
assert.equal(after.find(first).categoryId, '');
assert.equal(after.find(first).pinned, true);
assert.equal(after.find(other).pinned, false);
assert.equal(after.matching('выход').length, 0);
console.log('Bookmarks OK: old records, category filters, rename, pinning, reload and atomic removal');

assert.ok(Object.isFrozen(palette));
assert.deepEqual(Array.from(palette), ['#3272dc', '#7852ce', '#c33d8c', '#d33948', '#ce6417', '#ad7913', '#25824d', '#008586']);
const mapSnapshot = store => JSON.parse(JSON.stringify(store.mapCategories()));
const named = [
  { id: 'park-group', name: 'Парки' },
  { id: 'cafe-group', name: 'Кафе' },
];
const legacyDisk = JSON.stringify({ version: 1, categories: named, places: [
  { ...first, id: 'park', categoryId: 'park-group' },
  { ...other, id: 'home', categoryId: 'removed-group' },
] });
disk = legacyDisk;
let changes = 0;
let observed;
const map = create({ storage, onChange() {
  changes++;
  observed = mapSnapshot(map);
  throw new Error('observer failed');
} });
const defaults = [
  { ...named[0], color: palette[1], visible: true },
  { ...named[1], color: palette[2], visible: true },
  { id: '', name: 'Без категории', color: palette[0], visible: true },
];
assert.deepEqual(mapSnapshot(map), defaults);
assert.deepEqual(mapSnapshot(create({ storage })), defaults);
assert.equal(map.find(other).categoryId, '');
assert.deepEqual(JSON.parse(JSON.stringify(map.categories())), named);
map.mapCategories()[1].color = 'changed';
assert.deepEqual(mapSnapshot(map), defaults);
assert.equal(disk, legacyDisk);
assert.equal(changes, 0);

assert.throws(() => map.setMapCategory('removed-group', { visible: false }));
assert.throws(() => map.setMapCategory(named[0].id, null));
assert.throws(() => map.setMapCategory(named[0].id, { color: '#ffffff', visible: false }));
assert.throws(() => map.setMapCategory(named[0].id, { color: palette[4], visible: 'false' }));
assert.throws(() => map.setMapCategory('', { color: '#3272DC' }));
assert.deepEqual(mapSnapshot(map), defaults);
assert.equal(disk, legacyDisk);
assert.equal(changes, 0);

const updated = map.setMapCategory(named[0].id, { color: palette[4], visible: false });
assert.equal(updated.visible, false);
updated.visible = true;
assert.equal(changes, 1);
assert.deepEqual(observed, mapSnapshot(map));
assert.equal(map.mapCategories()[0].visible, false);
assert.equal(map.setMapCategory(named[0].id, { color: palette[5] }).visible, false);
assert.equal(map.setMapCategory('', { visible: false }).color, palette[0]);
assert.equal(map.setMapCategory('', { color: palette[7] }).visible, false);
assert.equal(changes, 4);
map.setMapCategory('', { color: palette[7], visible: false });
assert.equal(changes, 4);

const preferences = mapSnapshot(map);
const settingsDisk = disk;
full = true;
assert.throws(() => map.setMapCategory(named[0].id, { color: palette[2], visible: true }));
assert.throws(() => map.setMapCategory('', { visible: true }));
assert.deepEqual(mapSnapshot(map), preferences);
assert.equal(disk, settingsDisk);
assert.equal(changes, 4);
full = false;

const museum = map.createCategory('Музеи');
assert.deepEqual(Object.keys(museum), ['id', 'name']);
assert.equal(map.mapCategories()[2].color, palette[1]);
assert.equal(map.mapCategories()[2].visible, true);
map.renameCategory(named[0].id, 'Деревья');
map.save({ ...first, name: 'Лес' });
map.setPinned('park', true);
assert.equal(changes, 8);
const mapReloaded = create({ storage });
assert.deepEqual(mapSnapshot(mapReloaded), mapSnapshot(map));
assert.equal(mapReloaded.find(first).name, 'Лес');
assert.equal(mapReloaded.find(first).pinned, true);
assert.equal(mapReloaded.mapCategories()[0].name, 'Деревья');
assert.equal(mapReloaded.mapCategories()[0].color, palette[5]);
assert.equal(mapReloaded.mapCategories()[0].visible, false);
mapReloaded.removeCategory(named[0].id);
assert.deepEqual(mapSnapshot(create({ storage })), mapSnapshot(map).slice(1));
assert.equal(create({ storage }).find(first).categoryId, '');
assert.throws(() => mapReloaded.setMapCategory(named[0].id, { visible: true }));

disk = JSON.stringify({ version: 1, places: [], categories: [
  { ...named[0], color: 'red', visible: false },
  { ...named[1], color: palette[1], visible: 0 },
  { id: named[1].id, name: 'Дубликат', color: palette[4] },
  { id: '', name: 'Без категории', color: palette[4] },
], uncategorized: { color: null, visible: false } });
const invalidDisk = disk;
const normalized = create({ storage });
assert.equal(normalized.loadError, false);
assert.deepEqual(mapSnapshot(normalized), [
  { ...named[0], color: palette[2], visible: false },
  { ...named[1], color: palette[1], visible: true },
  { ...defaults[2], visible: false },
]);
assert.equal(disk, invalidDisk);

disk = JSON.stringify({ ...JSON.parse(invalidDisk), mapEnabled: 'false' });
const priorLayerDisk = disk;
const layerChanges = [];
const layer = create({ storage, onChange: () => layerChanges.push(layer.mapEnabled()) });
assert.equal(layer.mapEnabled(), true);
assert.throws(() => layer.setMapEnabled('false'));
assert.equal(layer.setMapEnabled(true), true);
assert.equal(disk, priorLayerDisk);
assert.deepEqual(layerChanges, []);
assert.equal(layer.setMapEnabled(false), false);
assert.equal(create({ storage }).mapEnabled(), false);
assert.deepEqual(mapSnapshot(layer), mapSnapshot(normalized));
assert.deepEqual(layerChanges, [false]);
const hiddenDisk = disk;
full = true;
assert.throws(() => layer.setMapEnabled(true));
assert.equal(layer.mapEnabled(), false);
assert.equal(disk, hiddenDisk);
assert.deepEqual(layerChanges, [false]);
full = false;
layer.setMapCategory('', { visible: true });
assert.equal(create({ storage }).mapEnabled(), false);
layer.setMapEnabled(true);
assert.equal(create({ storage }).mapEnabled(), true);
assert.deepEqual(layerChanges, [false, false, true]);
const categoryColors = mapSnapshot(layer).map(group => group.color);
full = true;
assert.throws(() => layer.setAllMapCategories(false));
assert.ok(layer.mapCategories().some(group => group.visible));
full = false;
layer.setAllMapCategories(false);
assert.equal(layerChanges.length, 4, 'All categories must update in one durable write');
assert.ok(create({ storage }).mapCategories().every(group => !group.visible));
assert.equal(layer.mapEnabled(), true);
layer.setAllMapCategories(true);
assert.deepEqual(mapSnapshot(create({ storage })).map(group => group.color), categoryColors);
assert.ok(layer.mapCategories().every(group => group.visible));

disk = 'bad';
assert.throws(() => create({ storage }).setMapCategory('', { visible: false }));
assert.throws(() => create({ storage }).setMapEnabled(false));
assert.equal(disk, 'bad');
console.log('Map bookmark settings OK: palette, read-only defaults, partial updates, layer visibility, reload and atomic writes');

disk = JSON.stringify({ version: 1, places: [{ ...first, id: 'park' }] });
const styled = create({ storage });
assert.equal(styled.find(first).marker, undefined);
const custom = { text: '🏠📌', color: palette[3] };
const styledPlace = styled.save({ ...first, marker: custom });
const markerOf = store => JSON.parse(JSON.stringify(store.find(first).marker));
assert.deepEqual(markerOf(create({ storage })), custom);
styledPlace.marker.text = 'changed';
styled.list()[0].marker.color = 'changed';
assert.deepEqual(markerOf(styled), custom);
styled.save({ ...first, name: 'Парк' });
styled.setPinned(styledPlace.id, true);
assert.deepEqual(markerOf(styled), custom);
styled.save({ ...first, marker: { icon: 'park', color: 'url(invalid)', extra: true } });
assert.deepEqual(markerOf(create({ storage })), { icon: 'park' });
styled.save({ ...first, marker: undefined });
assert.equal(create({ storage }).find(first).marker, undefined);
console.log('Bookmark style OK: glyph, text, color, reload, edit, defensive copy and reset');
