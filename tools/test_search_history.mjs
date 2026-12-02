import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const context = vm.createContext({});
vm.runInContext(fs.readFileSync(new URL('../app/src/main/assets/search-history.js', import.meta.url), 'utf8'), context);
const { create } = context.SloiSearchHistory;
let saved = '[]';
const storage = { getItem: () => saved, setItem: (_key, value) => { saved = value; } };
const history = create({ storage });
history.remember({ kind: 'query', query: '  Невский   проспект  ' });
history.remember({ kind: 'query', query: 'невский проспект' });
assert.equal(history.list().length, 1);
history.remember({ kind: 'place', title: 'Невский проспект, 1', query: 'Невский проспект', latitude: 59.936, longitude: 30.315 });
assert.equal(history.list().length, 1, 'selection replaces its plain query');
assert.equal(create({ storage }).list()[0].latitude, 59.936, 'saved places can reopen offline');
history.remember({ kind: 'transport', title: 'Трамвай 45', query: 'трамвай 45', transportType: 'tram' });
assert.equal(history.list()[0].transportType, 'tram');
const snapshot = history.list(); snapshot[0].title = 'changed';
assert.equal(history.list()[0].title, 'Трамвай 45');
for (let n = 0; n < 35; n++) history.remember({ kind: 'query', query: `Поиск ${n}` });
assert.equal(history.list().length, 30);
assert.equal(create({ storage }).list().length, 30);
history.remember({ kind: 'place', title: 'bad', query: 'bad', latitude: NaN, longitude: 0 });
assert.equal(history.list().length, 30);
history.clear(); assert.equal(create({ storage }).list().length, 0);
for (const raw of ['broken', '{}', JSON.stringify([{ kind: 'place', query: 'x', latitude: 91, longitude: 0 }]), 'x'.repeat(65537)]) {
  assert.equal(create({ storage: { getItem: () => raw } }).list().length, 0);
}
const privateHistory = create({ storage: { getItem() { throw Error(); }, setItem() { throw Error(); } } });
privateHistory.remember({ kind: 'query', query: 'Работает' });
assert.equal(privateHistory.list().length, 1);
console.log('Search history OK: bounded persistence, result deduplication, offline places, invalid data and unavailable storage');
