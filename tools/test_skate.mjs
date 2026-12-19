import assert from 'node:assert/strict';
import '../extensions/skate/src/main/assets/skate.js';

const { createStore, lineLayers } = globalThis.SloiSkate;
const key = 'sloi-skate-segments';
let disk = null, writeFails = false;
const storage = {
  getItem(name) { assert.equal(name, key); return disk; },
  setItem(name, value) {
    assert.equal(name, key);
    if (writeFails) throw new Error('disk full');
    disk = value;
  },
};
const segment = {
  id: 'test-1', kind: 'sidewalk', quality: 'rough',
  points: [[30.306756, 59.943883], [30.308, 59.9441], [30.3075, 59.9446]],
  note: 'Швы после поворота', updatedAt: 1797702123000,
};

assert.deepEqual(lineLayers, ['module-skate:sidewalk-line', 'module-skate:road-line']);
const store = createStore(storage);
assert.deepEqual(store.list(), []);
store.save(segment);
assert.deepEqual(createStore(storage).list(), [segment]);
const edited = { ...segment, kind: 'road', quality: 'bad', note: 'Новый асфальт', updatedAt: segment.updatedAt + 1 };
store.save(edited);
assert.deepEqual(store.list(), [edited]);

const intact = disk;
writeFails = true;
assert.throws(() => store.save(segment), /сохранить изменения/);
assert.throws(() => store.remove(edited.id), /сохранить изменения/);
assert.deepEqual(store.get(segment.id), edited);
assert.equal(disk, intact);
writeFails = false;

for (const patch of [
  { id: 'x'.repeat(65) }, { id: 'участок' }, { id: 'test-1\n' }, { kind: ['road'] }, { quality: 'smoothest' },
  { points: [[0, 86], [1, 1]] }, { points: [[181, 0], [1, 1]] }, { points: [[0, 0], [0, 0]] },
  { points: [[0, 0]] }, { points: Array.from({ length: 129 }, (_, i) => [i, 0]) },
  { points: [[0, 0], [1, 1, 1]] }, { note: 'я'.repeat(181) }, { updatedAt: NaN }, { updatedAt: -1 }, { updatedAt: 0.5 }, { updatedAt: Number.MAX_SAFE_INTEGER + 1 },
]) {
  assert.throws(() => store.save({ ...edited, ...patch }), /Проверьте точки/);
  assert.equal(disk, intact);
}
store.remove(edited.id);
assert.deepEqual(JSON.parse(disk), { version: 1, segments: [] });

for (const record of [
  '{ошибка',
  JSON.stringify({ version: 2, segments: [segment] }),
  JSON.stringify({ version: 1, segments: [segment, segment] }),
  JSON.stringify({ version: 1, segments: [{ ...segment, points: [] }] }),
]) {
  disk = record;
  const unreadable = createStore(storage);
  assert.ok(unreadable.readError);
  assert.throws(() => unreadable.save(segment), /прочитать сохранённые/);
  assert.equal(disk, record);
}

disk = JSON.stringify({ version: 1, segments: Array.from({ length: 256 }, (_, i) => ({ ...edited, id: String(i) })) });
const capped = createStore(storage);
assert.equal(capped.list().length, 256);
assert.throws(() => capped.save(segment), /256/);

const longPoints = Array.from({ length: 128 }, (_, i) => [30.000001 + (i * 0.001234567), 56.001908 + (i * 0.000086451)]);
const largeSegments = Array.from({ length: 90 }, (_, i) => ({ ...edited, id: String(i), points: longPoints, note: 'я'.repeat(180) }));
const value = JSON.stringify({ version: 1, segments: largeSegments });
assert.ok(Buffer.byteLength(value) < 512 * 1024);
disk = value;
const bytesCapped = createStore(storage);
for (let i = 90; i < 200; i++) {
  try { bytesCapped.save({ ...largeSegments[0], id: String(i) }); }
  catch (error) {
    assert.match(error.message, /Хранилище участков заполнено/);
    assert.equal(bytesCapped.list().length, i);
    assert.ok(Buffer.byteLength(disk) <= 512 * 1024);
    break;
  }
}
assert.ok(bytesCapped.list().length < 200);

const acrossDateLine = Array.from({ length: 128 }, (_, i) => [i % 2 ? -179 : 179, 0]);
const dense = Array.from({ length: 130 }, (_, i) => ({ ...segment, id: String(i), points: acrossDateLine }));
disk = JSON.stringify({ version: 1, segments: dense });
const layerCapped = createStore(storage);
assert.throws(() => layerCapped.save({ ...segment, points: acrossDateLine }), /Слишком много точек для показа/);
assert.equal(layerCapped.list().length, 130);
layerCapped.remove('0');
layerCapped.save({ ...segment, points: acrossDateLine });
assert.equal(layerCapped.list().length, 130);

disk = JSON.stringify({ version: 1, segments: [segment] });
const editorA = createStore(storage), editorB = createStore(storage);
const openedByB = editorB.get(segment.id);
editorA.save({ ...segment, note: 'Другая правка в ту же миллисекунду' });
assert.throws(() => editorB.save(edited, openedByB), /изменён в другом окне/);
assert.throws(() => editorB.remove(edited.id, openedByB), /изменён в другом окне/);
editorB.save({ ...edited, id: 'copy' }, null);
assert.equal(createStore(storage).get(segment.id).note, 'Другая правка в ту же миллисекунду');
const editorC = createStore(storage), openedByC = editorC.get(segment.id);
editorA.remove(segment.id);
assert.throws(() => editorC.save(edited, openedByC), /удалён в другом окне/);
assert.deepEqual(createStore(storage).list().map(item => item.id), ['copy']);

disk = JSON.stringify({ version: 1, segments: [segment] });
const concurrent = { ...segment, id: 'parallel-write' };
let casAttempts = 0;
const shared = createStore({
  getItem: storage.getItem,
  compareAndSetItem(name, expected, next) {
    assert.equal(name, key);
    if (++casAttempts === 1) disk = JSON.stringify({ version: 1, segments: [segment, concurrent] });
    if (expected !== disk) return false;
    disk = next;
    return true;
  },
});
shared.save(edited, segment);
assert.equal(casAttempts, 2);
assert.deepEqual(createStore(storage).list(), [concurrent, edited]);

disk = '{"version":1,"segments":[null]}';
assert.throws(() => shared.save(segment, edited), /прочитать сохранённые/);
assert.equal(disk, '{"version":1,"segments":[null]}');

console.log('Skate storage OK: validation, durable edits, geometry budget, failed writes, disjoint edits, and edit conflicts');
