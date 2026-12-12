import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const context = vm.createContext({ URL });
vm.runInContext(fs.readFileSync(new URL('../app/src/main/assets/saved-places.js', import.meta.url), 'utf8'), context);
const { create, parseCoordinates, permalink, geoIntent } = context.SloiSavedPlaces;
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
