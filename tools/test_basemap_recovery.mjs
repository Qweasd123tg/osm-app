import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

const code = fs.readFileSync(new URL('../app/src/main/assets/basemap-recovery.js', import.meta.url), 'utf8');
const ONLINE_URL = 'https://tiles.openfreemap.org/planet';
const TILE_URL = `${ONLINE_URL}/20261122_124456_pt/14/9572/4764.pbf`;
const LOCAL_URL = `https://appassets.androidplatform.net/basemap/p-${'a'.repeat(32)}/tilejson.json`;
const SOURCE = 'openmaptiles';

function events() {
  const handlers = new Map();
  function add(type, handler) {
    if (!handlers.has(type)) handlers.set(type, new Set());
    handlers.get(type).add(handler);
  }
  function remove(type, handler) { handlers.get(type)?.delete(handler); }
  return {
    on: add, off: remove, addEventListener: add, removeEventListener: remove,
    emit(type, event = {}) { for (const handler of [...(handlers.get(type) || [])]) handler(event); },
    size() { return [...handlers.values()].reduce((count, list) => count + list.size, 0); },
  };
}

function harness({ onReload = () => {}, online = true } = {}) {
  let now = 0, sequence = 0;
  const timers = new Map(), reloads = [], warnings = [];
  const document = { ...events(), hidden: false };
  const window = {
    ...events(), document, navigator: { onLine: online },
    setTimeout(callback, delay) {
      const id = ++sequence;
      timers.set(id, { callback, due: now + delay });
      assert(timers.size <= 2, 'At most one retry and one warning may be scheduled');
      return id;
    },
    clearTimeout(id) { timers.delete(id); },
  };
  const cache = {
    _tiles: { a: { state: 'loaded' }, b: { state: 'loaded' } },
    getRenderableIds() {
      return Object.keys(this._tiles).filter(key => ['loaded', 'reloading', 'expired'].includes(this._tiles[key].state));
    },
  };
  const map = {
    ...events(), style: { sourceCaches: { [SOURCE]: cache } },
    bounds: [[30.32, 59.92], [30.34, 59.94]],
    getBounds() { return { toArray: () => this.bounds }; },
    getSource(id) { assert.equal(id, SOURCE); return this.source; },
    isSourceLoaded(id) { assert.equal(id, SOURCE); return true; },
    isMoving() { return false; },
  };
  function makeSource(url) {
    return {
      url, ready: true,
      serialize() { return { url: this.url }; },
      loaded() { return this.ready; },
      setUrl(next) {
        this.url = next;
        this.ready = false;
        map.emit('sourcedataloading', { sourceId: SOURCE });
        reloads.push({ time: now, source: this, url: next });
        onReload(api);
      },
    };
  }
  function fail(error = { status: 503, url: TILE_URL }, event = { sourceId: SOURCE }, partial = false) {
    if (!partial) cache._tiles.a.state = 'errored';
    cache._tiles.b.state = 'errored';
    map.emit('error', { ...event, tile: cache._tiles.b, error });
  }
  function succeed() {
    map.source.ready = true;
    cache._tiles.a.state = 'loaded';
    cache._tiles.b.state = 'loaded';
    map.emit('sourcedata', { sourceId: SOURCE });
    map.emit('idle');
  }
  function advance(ms) {
    const target = now + ms;
    for (;;) {
      const next = [...timers].sort((a, b) => a[1].due - b[1].due)[0];
      if (!next || next[1].due > target) break;
      now = next[1].due;
      timers.delete(next[0]);
      next[1].callback();
    }
    now = target;
  }
  function hide(hidden) { document.hidden = hidden; document.emit('visibilitychange'); }
  function setNetwork(online) { window.navigator.onLine = online; window.emit(online ? 'online' : 'offline'); }
  map.source = makeSource(ONLINE_URL);
  vm.runInNewContext(code, { window, URL });
  const dispose = window.SloiBasemapRecovery.install({ map, document, onStatusChange: message => warnings.push(message) });
  const api = { map, document, window, reloads, timers, warnings, cache, dispose, makeSource, fail, succeed, advance, hide, setNetwork };
  return api;
}

// Source events and transport animation can wake a settled basemap many
// times. Preserve silent 404 detection without sorting tiles on every event.
{
  const h = harness();
  let queries = 0, bounds = 0, copies = 0;
  const getBounds = h.map.getBounds.bind(h.map);
  h.map.getBounds = () => { bounds++; return getBounds(); };
  const serialize = h.map.source.serialize.bind(h.map.source);
  h.map.source.serialize = () => { copies++; return serialize(); };
  const renderable = h.cache.getRenderableIds;
  h.cache.getRenderableIds = function () { queries++; return renderable.call(this); };
  for (let i = 0; i < 300; i++) {
    h.map.emit('movestart');
    h.map.emit('moveend');
    h.map.emit('sourcedata', { sourceId: SOURCE, tile: h.cache._tiles.a });
    h.map.emit('idle');
  }
  assert.equal(queries, 0);
  assert.equal(bounds, 0, 'A healthy map has no retry budget to track');
  assert.equal(copies, 0, 'Camera events must not serialize unchanged source options');
  assert.equal(h.timers.size, 0);
  h.cache._tiles.a.state = h.cache._tiles.b.state = 'errored';
  h.map.emit('idle');
  h.advance(1200);
  assert.deepEqual(h.warnings, ['Подложка недоступна']);
  h.succeed();
  assert.deepEqual(h.warnings, ['Подложка недоступна', '']);
  h.dispose();
}

// A partial retry needs to preserve the healthy tile and skip a replaced
// tile, even if the key was reused for a different failing request.
{
  const h = harness();
  const healthy = h.cache._tiles.a;
  const removed = [];
  let updates = 0;
  Object.assign(h.cache, { transform: {}, terrain: {},
    _removeTile(key) { removed.push(key); delete this._tiles[key]; },
    update(transform, terrain) {
      assert.equal(transform, this.transform); assert.equal(terrain, this.terrain);
      assert.equal(this._tiles.a, healthy);
      this._tiles.b = { state:'loading' }; updates++;
    },
  });
  const partial = () => h.fail(undefined, undefined, true);
  partial();
  h.cache._tiles.b = { state:'errored' };
  h.advance(2000);
  assert.deepEqual(removed, []);
  h.fail({ status:403, url:TILE_URL }, undefined, true);
  h.advance(60000);
  assert.equal(updates, 0);
  partial();
  h.map.emit('movestart'); h.advance(5000);
  assert.equal(updates, 0);
  h.map.emit('moveend');
  h.map.emit('sourcedata', { sourceId:SOURCE, tile:healthy });
  for (const delay of [2000,6000,15000]) {
    h.advance(delay - 1);
    const count = updates;
    h.advance(1);
    assert.equal(updates, count + 1);
    partial();
  }
  h.advance(90000);
  assert.deepEqual(removed, ['b','b','b']);
  assert.equal(h.reloads.length, 0);
  assert.deepEqual(h.warnings, []);
  h.succeed(); partial(); h.hide(true);
  h.advance(60000);
  h.hide(false); h.setNetwork(false); h.advance(60000);
  h.setNetwork(true); h.map.source.setUrl(LOCAL_URL); h.advance(60000);
  assert.equal(updates, 3);
  h.dispose();
}

{
  const h = harness({ onReload: fixture => fixture.succeed() });
  h.fail();
  h.fail();
  h.advance(1999);
  assert.equal(h.reloads.length, 0);
  h.advance(1);
  assert.deepEqual(h.reloads, [{ time: 2000, source: h.map.source, url: ONLINE_URL }]);
  h.advance(60000);
  assert.equal(h.reloads.length, 1);
  h.fail({ name: 'TypeError', message: 'Failed to fetch' });
  h.advance(2000);
  assert.equal(h.reloads.length, 2, 'A later outage receives a fresh budget');
  h.dispose();
}

{
  const h = harness({ onReload: fixture => fixture.fail() });
  h.fail();
  h.advance(60000);
  assert.deepEqual(h.reloads.map(reload => reload.time), [2000, 8000, 23000]);
  h.map.emit('movestart');
  h.map.emit('moveend');
  h.fail();
  h.advance(60000);
  assert.equal(h.reloads.length, 3, 'A no-op movement cannot restart the budget');
  h.map.emit('movestart');
  h.map.bounds = [[30.34, 59.92], [30.36, 59.94]];
  h.map.emit('moveend');
  h.advance(2000);
  assert.equal(h.reloads.length, 4, 'A new viewport receives a fresh budget');
  h.dispose();
}

{
  const h = harness({ onReload: fixture => fixture.succeed() });
  h.fail();
  h.hide(true);
  h.advance(60000);
  assert.equal(h.reloads.length, 0);
  h.setNetwork(false);
  h.hide(false);
  h.advance(60000);
  assert.equal(h.reloads.length, 0);
  h.setNetwork(true);
  h.advance(2000);
  assert.equal(h.reloads.length, 1);

  h.fail();
  h.map.emit('movestart');
  h.advance(60000);
  assert.equal(h.reloads.length, 1);
  h.map.emit('moveend');
  h.succeed();
  h.advance(2000);
  assert.equal(h.reloads.length, 1, 'Fresh tiles can finish before a pending retry');
  h.dispose();
}

{
  const h = harness();
  h.fail();
  h.map.source.url = LOCAL_URL;
  h.map.emit('sourcedataloading', { sourceId: SOURCE });
  assert([...h.timers.values()].every(timer => timer.due === 1200), 'Source switching cancels the online retry; only an independent outage confirmation may remain');
  h.fail();
  h.advance(2000);
  assert.equal(h.reloads.length, 0, 'An offline package must never be refreshed by this helper');
  h.map.source = h.makeSource(ONLINE_URL);
  h.fail();
  h.map.source = h.makeSource(ONLINE_URL);
  h.advance(2000);
  assert.equal(h.reloads.length, 0, 'A pending retry must not touch a replacement source');
  h.fail();
  h.map.source.setUrl(ONLINE_URL);
  h.advance(2000);
  assert.equal(h.reloads.length, 1, 'A manual same-URL reload supersedes the pending retry');
  h.fail();
  h.map.emit('remove');
  h.advance(60000);
  assert.equal(h.reloads.length, 1);
  assert.equal(h.map.size() + h.document.size() + h.window.size() + h.timers.size, 0);
  h.dispose();
}

{
  const h = harness();
  for (const error of [{ status: 404, url: TILE_URL }, { status: 403, url: TILE_URL },
    { name: 'SyntaxError', message: 'Unexpected end of JSON input' },
    { name: 'AbortError', message: 'Failed to fetch' },
    { status: 503, url: `${ONLINE_URL}/../fonts/font.pbf` }, { status: 503, url: LOCAL_URL }]) h.fail(error);
  h.fail({ status: 503, url: TILE_URL }, { sourceId: 'spb-live' });
  h.fail({ status: 503, url: 'https://tiles.openfreemap.org.example/planet' }, {});
  h.fail({ name: 'TypeError', message: 'Failed to fetch' }, {});
  h.advance(60000);
  assert.equal(h.reloads.length, 0, 'Scoped recovery must ignore permanent and unrelated errors');

  h.fail({ status: 429, url: TILE_URL }, {});
  h.advance(2000);
  assert.equal(h.reloads.length, 1, 'A precise CDN URL can identify a tile error without a source ID');
  h.dispose();
}

{
  const h = harness({ onReload: fixture => fixture.fail(), online: false });
  h.fail();
  h.advance(60000);
  assert.equal(h.reloads.length, 0);
  h.setNetwork(true);
  h.advance(60000);
  assert.equal(h.reloads.length, 3);
  h.setNetwork(true);
  h.advance(60000);
  assert.equal(h.reloads.length, 3);
  h.setNetwork(false);
  h.setNetwork(true);
  h.advance(2000);
  assert.equal(h.reloads.length, 4, 'A real offline→online transition permits another recovery');
  h.dispose();
}

{
  const h = harness();
  h.cache._tiles.a.state = 'loaded';
  h.fail(undefined, undefined, true);
  h.advance(60000);
  assert.equal(h.reloads.length, 0, 'A partial outage must never reload away a usable tile');
  h.cache._tiles.a.state = 'errored';
  h.fail();
  h.advance(1000);
  h.cache._tiles.a.state = 'loaded';
  h.map.emit('sourcedata', { sourceId: SOURCE });
  h.advance(60000);
  assert.equal(h.reloads.length, 0, 'A recovered tile cancels a pending full source reload');
  h.dispose();
}

{
  const h = harness();
  h.cache._tiles.a.state = 'loading';
  h.fail(undefined, undefined, true);
  h.advance(500);
  assert.deepEqual(h.warnings, [], 'One failed request during initial loading must not show an outage');
  h.cache._tiles.a.state = 'errored';
  h.fail();
  h.advance(1199);
  assert.deepEqual(h.warnings, []);
  h.advance(1);
  assert.deepEqual(h.warnings, ['Подложка недоступна']);
  h.map.emit('sourcedata', { sourceId: 'spb-stops' });
  h.map.emit('idle');
  assert.deepEqual(h.warnings, ['Подложка недоступна'], 'An overlay or idle event must not clear an outage');
  h.cache._tiles.a.state = 'loaded';
  h.map.emit('sourcedata', { sourceId: SOURCE, tile: h.cache._tiles.a });
  assert.deepEqual(h.warnings, ['Подложка недоступна', ''], 'The first renderable basemap tile clears an outage immediately');
  h.fail(undefined, undefined, true);
  h.advance(1200);
  assert.deepEqual(h.warnings, ['Подложка недоступна', ''], 'A partial failure must not claim the map is unavailable');
  h.dispose();
}

{
  const h = harness();
  h.cache._tiles = {};
  h.map.emit('idle');
  h.map.emit('error', { error: { message: 'Failed to fetch font', url: 'https://tiles.openfreemap.org/fonts/Noto/0-255.pbf' } });
  h.map.emit('error', { sourceId: 'spb-stops', error: { message: 'Network request failed' } });
  h.advance(2000);
  assert.deepEqual(h.warnings, [], 'Missing initial tiles and unrelated CDN failures are not outages');
  h.map.emit('error', { sourceId: SOURCE, error: { status: 403, url: ONLINE_URL } });
  h.advance(1200);
  assert.deepEqual(h.warnings, ['Подложка недоступна'], 'A confirmed permanent metadata failure is still visible');
  h.setNetwork(false);
  assert.equal(h.warnings.at(-1), 'Нет сети');
  h.map.source.setUrl(LOCAL_URL);
  assert.equal(h.warnings.at(-1), '', 'The online outage does not carry over to the installed local basemap');
  h.map.emit('error', { sourceId: SOURCE, error: { status: 503, url: ONLINE_URL } });
  h.advance(60000);
  assert.equal(h.warnings.at(-1), '', 'A late online error cannot mark the installed package unavailable');
  h.dispose();
}

console.log('Basemap recovery OK: bounded retries, confirmed outages only, clears on usable tiles, source switches/connectivity and cleanup');
