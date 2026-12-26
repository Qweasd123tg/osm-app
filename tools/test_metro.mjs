import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const code = fs.readFileSync(new URL('../app/src/main/assets/modules/metro.js', import.meta.url), 'utf8');
const snapshotText = fs.readFileSync(new URL('../app/src/main/assets/modules/metro-spb.json', import.meta.url), 'utf8');
const snapshot = JSON.parse(snapshotText);
const deferred = () => { let resolve, reject; const promise = new Promise((a, b) => { resolve = a; reject = b; }); return { promise, resolve, reject }; };
function create(fetch, theme = 'light') {
  const document = { documentElement: { dataset: { theme } } };
  const sandbox = { fetch, document, AbortController, TextDecoder, setTimeout, clearTimeout, console };
  vm.createContext(sandbox); vm.runInContext(code, sandbox);
  return sandbox.SloiMetro;
}
const response = (data = snapshotText, headers = {}) => new Response(data, { status: 200, headers });
const plain = value => JSON.parse(JSON.stringify(value));

// Check the actual shipped snapshot, including current line extensions, closed
// stations and curved source geometry. No network fixture can mask missing data.
assert.equal(Buffer.byteLength(snapshotText) < 128 * 1024, true);
assert.equal(snapshot.license, 'ODbL-1.0');
assert.deepEqual(snapshot.lines.map(line => line.stations.length), [19, 18, 12, 9, 15, 2]);
assert.equal(snapshot.lines.reduce((sum, line) => sum + line.stations.length, 0), 75);
assert.deepEqual(snapshot.lines[5].stations.map(station => station.name), ['Путиловская', 'Юго-Западная']);
assert.equal(snapshot.lines[3].stations[0].name, 'Горный институт');
assert.equal(snapshot.lines[2].stations.filter(station => station.name === 'Зенит').length, 1);
const lomonosovskaya = snapshot.lines[2].stations.find(station => station.name === 'Ломоносовская');
const proletarskaya = snapshot.lines[2].stations.find(station => station.name === 'Пролетарская');
assert.notDeepEqual(lomonosovskaya.coordinates, proletarskaya.coordinates);
assert.deepEqual(snapshot.lines.flatMap(line => line.stations).filter(station => station.closed).map(station => station.name), ['Фрунзенская', 'Парк Победы']);
assert.equal(snapshot.entrances.length, 286);
assert.equal(snapshot.entrances.filter(entrance => entrance.ref !== undefined).length, 118);
assert.equal(snapshot.entrances.find(entrance => entrance.id === 'node:92715802').ref, '4');
assert.equal(snapshot.entrances.find(entrance => entrance.id === 'node:255154184').ref, '1');
assert.equal(snapshot.entrances.find(entrance => entrance.id === 'node:309943041').ref, undefined);
assert.equal(snapshot.entrances.find(entrance => entrance.id === 'node:268479754').entranceType, 'entrance');
assert.equal(snapshot.entrances.find(entrance => entrance.id === 'node:763045998').entranceType, 'exit');
for (const line of snapshot.lines) {
  assert.match(line.relationId, /^\d+$/);
  assert.equal(line.geometry.type, 'MultiLineString');
  assert.ok(line.geometry.coordinates.flat().length > line.stations.length * 3, `line ${line.id} must preserve geographic source bends`);
  assert.ok(line.geometry.coordinates.flat().every(point => point.length === 2 && point.every(Number.isFinite)));
}

let requests = 0;
const metro = create(async (url, options) => {
  requests++;
  assert.equal(url, 'modules/metro-spb.json');
  assert.equal(options.credentials, 'omit');
  assert.equal(options.redirect, 'error');
  return response();
});
let manifest, factory;
metro.register({ register(value, activate) { manifest = value; factory = activate; } });
assert.equal(manifest.id, 'spb-metro');
assert.deepEqual(plain(manifest.defaults), { entrances: true, selectedLine: '' });
assert.deepEqual(plain(manifest.transientSettings), ['selectedLine']);
const first = await metro.catalog();
assert.equal(requests, 1);
assert.equal(first.lines.length, 6);
assert.equal(first.lines.reduce((sum, line) => sum + line.stations.length, 0), 75, 'Individual stations remain in the line browser');
assert.equal(first.lines[0].stations[0].name, 'Девяткино');
assert.equal(first.lines[0].geometry, undefined, 'public UI catalog does not expose drawing payload');
assert.ok(Object.isFrozen(first) && Object.isFrozen(first.lines[0].stations[0].coordinates));
assert.equal(await metro.catalog(), first, 'one immutable cached catalog');
assert.equal(requests, 1);

async function activate(selectedLine = '', entrances = true, signal = new AbortController().signal) {
  const writes = [];
  await factory({ settings: { selectedLine, entrances }, signal, setGeoJson: (...args) => writes.push(args) });
  return writes;
}
let writes = await activate();
assert.deepEqual(writes.map(([id]) => id), ['lines', 'stations', 'entrances']);
assert.deepEqual(writes.map(([, data]) => data.features.length), [6, 66, 286]);
const overview = writes[1][1].features;
const transfers = overview.filter(feature => feature.id.startsWith('interchange-'));
assert.equal(transfers.length, 8);
const sennaya = transfers.find(feature => feature.id === 'interchange-sennaya');
assert.equal(sennaya.properties.label, 'Сенная площадь / Садовая / Спасская');
assert.equal(sennaya.properties.statusText, 'Пересадка · линии 2, 4, 5');
assert.equal(sennaya.properties.stationKeys, 'node:94857612,node:92580819,node:1109163153');
assert.ok(overview.every(feature => !['node:94857612', 'node:92580819', 'node:1109163153'].includes(feature.id)));
const institute = transfers.find(feature => feature.id === 'interchange-technological-institute');
assert.equal(institute.properties.label, 'Технологический институт');
assert.equal(institute.properties.stationKeys, 'technological-institute');
assert.equal(institute.properties.detail, 'Технологический институт 1 / Технологический институт 2');
assert.equal(transfers.find(feature => feature.id === 'interchange-kirovsky-zavod').properties.statusText, 'Пересадка · линии 1, 6');
assert.ok(overview.some(feature => feature.id === 'node:88833360'), 'Sportivnaya is a single station with two access points');
assert.equal(new Set(writes[0][1].features.map(item => item.properties.color)).size, 6);
assert.equal(writes[0][2].geometryTolerance, 0);
const edgeSet = parts => new Set(parts.flatMap(part => part.slice(1).flatMap((point, index) =>
  point.join(',') === part[index].join(',') ? [] : [[point.join(','), part[index].join(',')].sort().join('|')])));
let removedRings = 0;
for (const feature of writes[0][1].features) {
  const source = snapshot.lines.find(line => line.id === feature.properties.line).geometry.coordinates;
  const openParts = source.filter(part => part[0].join(',') !== part.at(-1).join(','));
  const rendered = feature.geometry.coordinates;
  removedRings += source.length - openParts.length;
  assert.ok(rendered.length < source.length, 'Station footprints are not railway paths');
  assert.deepEqual(edgeSet(rendered), edgeSet(openParts), 'Display preserves every open track edge and adds no shortcuts');
}
assert.equal(removedRings, 59);
assert.equal(writes[1][2].pointLabelStyle, 'text');
assert.equal(writes[1][2].pointLabelColorProperty, 'labelColor');
assert.equal(writes[1][2].pointIcon, 'metro-plain');
assert.equal(writes[1][2].pointMinZoom, 10);
assert.equal(writes[1][2].pointMaxZoom, 15, 'Street entrances replace the overview station markers');
assert.equal(writes[1][2].pointLabelMinZoom, 10);
assert.equal(writes[1][2].pointLabelMaxZoom, 15, 'Station text leaves with the overview marker');
assert.equal(writes[2][2].pointMinZoom, 15);
assert.equal(writes[2][2].pointIcon, 'metro-plain');
assert.equal(writes[2][2].pointIconSize, 1);
assert.equal(writes[2][2].color, '#005da8');
assert.equal(writes[2][2].pointLabel, 'label');
assert.equal(writes[2][2].pointLabelStyle, 'text');
assert.equal(writes[2][2].pointLabelMinZoom, 16);
assert.equal(writes[2][2].pointLabelPlacement, 'right');
const exits = writes[2][1].features;
const numberOne = exits.find(item => item.id === 'node:255154184').properties;
assert.equal(numberOne.label, '1');
assert.equal(numberOne.ref, '1');
assert.equal(numberOne.name, 'Вход/выход №1');
assert.equal(numberOne.detail, 'Московская');
assert.equal(numberOne.labelColor, '#253e58');
assert.equal(exits.find(item => item.id === 'node:268479754').properties.name, 'Вход №1');
assert.equal(exits.find(item => item.id === 'node:763045998').properties.name, 'Выход №5');
const unnumbered = exits.find(item => item.id === 'node:309943041').properties;
assert.equal(unnumbered.name, 'Улица Дыбенко');
assert.equal(unnumbered.label, undefined, 'A missing source ref cannot be shown as an ordinal number');
assert.match(unnumbered.statusText, /^Вход метро/);
assert.ok(exits.every(item => item.properties.label === snapshot.entrances.find(entrance => entrance.id === item.id).ref));
assert.equal(writes[1][1].features.find(item => item.properties.name === 'Парк Победы').properties.opacity, .5);
assert.equal(writes[0][1].features[5].properties.kind, 'metro_line');
writes = await activate('6', false);
assert.deepEqual(writes.map(([, data]) => data.features.length), [1, 2, 0]);
assert.equal(writes[1][2].pointMaxZoom, 24, 'Keep station icons at street level when entrances are hidden');
assert.equal(writes[1][2].pointLabelMaxZoom, 24);
assert.equal(writes[0][1].features[0].properties.color, '#8b5a35');
assert.ok(writes[1][1].features.every(item => item.properties.line === '6' && item.properties.color === '#8b5a35'));
writes = await activate('4');
assert.equal(writes[1][1].features.length, 9);
assert.ok(writes[2][1].features.every(item => item.properties.line === '4'));
assert.equal(writes[1][1].features.find(item => item.id === 'node:1109163153').properties.label, 'Спасская');
writes = await activate('1');
assert.equal(writes[1][1].features.find(item => item.id === 'node:1669571976').properties.label, 'Технологический институт 1');
assert.deepEqual(plain(writes[2][1].features.filter(item => item.properties.line === '2').map(item => item.id)), ['node:4189482911', 'node:4189482980']);
assert.ok(writes[2][1].features.filter(item => item.properties.line === '2').every(item => item.properties.statusText.endsWith('Линии 1, 2')));
assert.equal(requests, 1, 'switching lines stays offline and uses the single cached snapshot');
await assert.rejects(activate('7'), /Выберите линию/);
await assert.rejects(activate(1), /Выберите линию/);
await assert.rejects(activate('', 'yes'), /Некорректные настройки/);
const alreadyAborted = new AbortController(); alreadyAborted.abort();
await assert.rejects(activate('', true, alreadyAborted.signal), { name: 'AbortError' });
await assert.rejects(metro.catalog({ signal: alreadyAborted.signal }), { name: 'AbortError' });

{
  const night = create(async () => response(), 'dark');
  let activateNight, entrances;
  night.register({ register(_manifest, activate) { activateNight = activate; } });
  await activateNight({ settings: { selectedLine: '2', entrances: true }, signal: new AbortController().signal,
    setGeoJson(id, data, options) { if (id === 'entrances') entrances = { data, options }; } });
  assert.equal(entrances.options.color, '#326995');
  assert.equal(entrances.data.features.find(item => item.id === 'node:255154184').properties.labelColor, '#b5d2ff');
}

// Verify every station pair and both directions against the real snapshot.
// Terminals of lines 1, 3, 4 and the curved line 5 sections used to fail.
{
  const metres = (a, b) => 111195 * Math.hypot((b[0] - a[0]) * Math.cos(a[1] * Math.PI / 180), b[1] - a[1]);
  let pairs = 0;
  for (const line of snapshot.lines) {
    const stations = line.stations.map(station => station.coordinates);
    const trackVertices = new Set(line.geometry.coordinates
      .filter(part => part[0].join(",") !== part.at(-1).join(","))
      .flatMap(part => part.map(point => point.join(","))));
    for (let a = 0; a < stations.length; a++) for (let b = 0; b < stations.length; b++) {
      if (a === b) continue;
      const stops = stations.slice(Math.min(a, b), Math.max(a, b) + 1);
      if (a > b) stops.reverse();
      const distance = stops.reduce((sum, p, i) => sum + (i ? metres(stops[i - 1], p) : 0), 0);
      const label = line.id + " " + line.stations[a].name + " → " + line.stations[b].name;
      const geometry = await metro.journeyGeometry({ lineId: line.id, coordinates: [stops[0], stops.at(-1)], stops, distance });
      assert.ok(geometry?.coordinates.length > 2, label);
      assert.deepEqual(plain(geometry.coordinates[0]), stops[0], label);
      assert.deepEqual(plain(geometry.coordinates.at(-1)), stops.at(-1), label);
      assert.ok(geometry.coordinates.slice(2, -2).every(point => trackVertices.has(point.join(","))), label);
      pairs++;
    }
  }
  assert.equal(pairs, 1064);
}

// A small gap between geometry parts cannot be treated as a connected rail
// edge, even when their endpoints can be snapped within the station radius.
{
  const disconnected = structuredClone(snapshot);
  disconnected.lines[1].geometry.coordinates = [
    [[30.32, 59.85], [30.3201, 59.852], [30.32, 59.8549]],
    [[30.32, 59.8551], [30.3201, 59.858], [30.32, 59.86]],
  ];
  const reader = create(async () => response(JSON.stringify(disconnected)));
  const endpoints = [[30.32, 59.85], [30.32, 59.86]];
  assert.equal(await reader.journeyGeometry({ lineId: '2', coordinates: endpoints, stops: endpoints, distance: 1110 }), null);
}

// Concurrent consumers share the local read, but closing one UI or module must
// not cancel another consumer's read or allow a stale context to write layers.
{
  const waiting = deferred(); let calls = 0, networkSignal;
  const shared = create(async (_, options) => { calls++; networkSignal = options.signal; return waiting.promise; });
  const a = new AbortController(), b = new AbortController();
  const one = shared.catalog({ signal: a.signal }), two = shared.catalog({ signal: b.signal });
  a.abort();
  await assert.rejects(one, { name: 'AbortError' });
  assert.equal(networkSignal.aborted, false);
  waiting.resolve(response());
  assert.equal((await two).lines.length, 6);
  assert.equal(calls, 1);
}
{
  let firstSignal, calls = 0;
  const waiting = deferred();
  const retry = create(async (_, options) => {
    calls++;
    if (calls > 1) return response();
    firstSignal = options.signal;
    firstSignal.addEventListener('abort', () => waiting.reject(Object.assign(new Error('cancel'), { name: 'AbortError' })), { once: true });
    return waiting.promise;
  });
  const controller = new AbortController();
  const abandoned = retry.catalog({ signal: controller.signal }); controller.abort();
  await assert.rejects(abandoned, { name: 'AbortError' });
  assert.equal(firstSignal.aborted, true);
  assert.equal((await retry.catalog()).lines.length, 6);
  assert.equal(calls, 2, 'all-cancelled load permits a fresh retry');
}
{
  const waiting = deferred();
  const stale = create(async () => waiting.promise); let activateStale;
  stale.register({ register(_, factory) { activateStale = factory; } });
  const controller = new AbortController(); let written = false;
  const result = activateStale({ settings: { selectedLine: '', entrances: true }, signal: controller.signal, setGeoJson() { written = true; } });
  controller.abort(); waiting.resolve(response());
  await assert.rejects(result, { name: 'AbortError' });
  assert.equal(written, false);
}

// Corrupt/missing local resources fail explicitly and are not cached. Bound both
// declared and streamed bytes; reject invalid schema/coordinates before host use.
{
  let calls = 0;
  const retry = create(async () => ++calls === 1 ? new Response('', { status: 404 }) : response());
  await assert.rejects(retry.catalog(), /Данные метро повреждены/);
  assert.equal((await retry.catalog()).lines.length, 6);
}
for (const body of ['{', '{}', JSON.stringify({ ...snapshot, version: 9 }), JSON.stringify({ ...snapshot, lines: snapshot.lines.slice(1) })]) {
  const broken = create(async () => response(body));
  await assert.rejects(broken.catalog(), /Данные метро повреждены/);
}
{
  const broken = structuredClone(snapshot); broken.lines[0].stations[0].coordinates = [180, 0];
  await assert.rejects(create(async () => response(JSON.stringify(broken))).catalog(), /Данные метро повреждены/);
}
{
  const broken = structuredClone(snapshot); broken.entrances[0].stationId = 'unknown';
  await assert.rejects(create(async () => response(JSON.stringify(broken))).catalog(), /Данные метро повреждены/);
}
for (const ref of [null, 1, '', '<b>1</b>', '1\n2', '1234567890123']) {
  const broken = structuredClone(snapshot); broken.entrances[0].ref = ref;
  await assert.rejects(create(async () => response(JSON.stringify(broken))).catalog(), /Данные метро повреждены/);
}
{
  const broken = structuredClone(snapshot); broken.entrances[0].entranceType = 'constructor';
  await assert.rejects(create(async () => response(JSON.stringify(broken))).catalog(), /Данные метро повреждены/);
}
await assert.rejects(create(async () => response(' ', { 'content-length': String(256 * 1024 + 1) })).catalog(), /Данные метро повреждены/);
await assert.rejects(create(async () => response(' '.repeat(256 * 1024 + 1))).catalog(), /Данные метро повреждены/);
await assert.rejects(create(async () => { throw new TypeError('failed fetch'); }).catalog(), /Не удалось открыть данные метро/);
console.log('metro: six offline lines, 75 stations, 118 source entrance numbers, theme colors, disconnected track fallback, sharing and validation passed');
