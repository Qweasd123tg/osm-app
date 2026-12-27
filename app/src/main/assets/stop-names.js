(function (root) {
  "use strict";
  const MIN_ZOOM = 15.5, MAX_BYTES = 512 * 1024;
  const MAX_VISIBLE = 512;
  const CELL_SCALE = 100; // Hundredths of a degree in the immutable city catalogue.
  const EMPTY = () => ({ type: "FeatureCollection", features: [] });
  let cached = null, cachedCells = null;
  const aborted = () => Object.assign(new Error("Загрузка отменена"), { name: "AbortError" });
  const stopsVisible = view => Number.isFinite(view?.zoom) && view.zoom >= MIN_ZOOM;
  function validate(data) {
    if (data?.version !== 1 || data.license !== "ODbL-1.0" || !Array.isArray(data.stops) || data.stops.length > 8000) throw new Error("Данные остановок повреждены");
    const seen = new Set();
    for (const row of data.stops) {
      if (!Array.isArray(row) || row.length !== 4 || typeof row[0] !== "string" || !/^\d{1,20}$/.test(row[0]) || seen.has(row[0])
        || typeof row[1] !== "string" || !row[1].trim() || row[1].length > 240 || /[\x00-\x1f]/.test(row[1])
        || !Number.isFinite(row[2]) || !Number.isFinite(row[3]) || row[2] < 29 || row[2] > 32 || row[3] < 59 || row[3] > 61) throw new Error("Данные остановок повреждены");
      seen.add(row[0]);
    }
    return data.stops;
  }
  async function load(signal) {
    if (signal.aborted) throw aborted();
    if (cached) return cached;
    const response = await root.fetch("modules/bus-stops-spb.json", { signal, credentials: "omit", redirect: "error" });
    if (!response.ok) throw new Error("Не удалось открыть остановки");
    if (Number(response.headers.get("content-length")) > MAX_BYTES) { await response.body?.cancel().catch(() => {}); throw new Error("Данные остановок слишком большие"); }
    const reader = response.body?.getReader();
    if (!reader) throw new Error("Чтение остановок недоступно");
    const decoder = new TextDecoder("utf-8", { fatal: true }); let bytes = 0, text = "";
    try {
      while (true) {
        if (signal.aborted) throw aborted();
        const part = await reader.read(); if (part.done) break;
        bytes += part.value.byteLength;
        if (bytes > MAX_BYTES) throw new Error("Данные остановок слишком большие");
        text += decoder.decode(part.value, { stream: true });
      }
      text += decoder.decode();
      if (signal.aborted) throw aborted();
      cached = validate(JSON.parse(text));
      cachedCells = null;
      return cached;
    } catch (error) { await reader.cancel().catch(() => {}); throw error; }
    finally { reader.releaseLock(); }
  }
  const cellKey = (col, row) => col * 65536 + row;
  function indexCells(stops) {
    const cells = new Map();
    for (let i = 0; i < stops.length; i++) {
      const key = cellKey(Math.floor(stops[i][2] * CELL_SCALE), Math.floor(stops[i][3] * CELL_SCALE));
      if (!cells.has(key)) cells.set(key, []);
      cells.get(key).push(i);
    }
    return cells;
  }
  function visibleStops(stops, view) {
    const bounds = view?.bounds;
    if (!stopsVisible(view) || !Array.isArray(bounds) || bounds.length !== 2 || !bounds.flat().every(Number.isFinite)) return null;
    const [[west, south], [east, north]] = bounds;
    const contains = row => row[2] >= west && row[2] <= east && row[3] >= south && row[3] <= north;
    // Only the loaded catalogue is immutable. Stand-alone queries retain
    // their original semantics for callers supplying their own arrays.
    if (stops !== cached) return stops.filter(contains);
    // Clamp to the bounds enforced when loading the catalogue. There is no
    // longitude wrapping in this local data set.
    const left = Math.max(29 * CELL_SCALE, Math.floor(west * CELL_SCALE));
    const right = Math.min(32 * CELL_SCALE, Math.floor(east * CELL_SCALE));
    const bottom = Math.max(59 * CELL_SCALE, Math.floor(south * CELL_SCALE));
    const top = Math.min(61 * CELL_SCALE, Math.floor(north * CELL_SCALE));
    if (left > right || bottom > top) return [];
    const cells = cachedCells ??= indexCells(stops);
    const cellCount = (right - left + 1) * (top - bottom + 1);
    // A city-wide view would visit thousands of mostly empty cells and then
    // sort the results. A single linear scan is cheaper in that case.
    if (cellCount >= cells.size / 4) return stops.filter(contains);
    const indices = [];
    for (let col = left; col <= right; col++) for (let row = bottom; row <= top; row++) {
      const bucket = cells.get(cellKey(col, row));
      if (bucket) for (const i of bucket) if (contains(stops[i])) indices.push(i);
    }
    // Preserve the snapshot order. It decides which of overlapping captions
    // wins and which points survive the visible-feature budget.
    if (indices.length > stops.length / 4) return stops.filter(contains);
    indices.sort((a, b) => a - b);
    return indices.map(i => stops[i]);
  }
  function forView(stops, view) {
    return captionsFor(visibleStops(stops, view), view?.zoom < 17);
  }
  const stopLabel = name => name.replace(/^станция метро\s+[«"]?(.+?)[»"]?$/iu, "м. $1");
  const stopFeature = ([id, name, lon, lat], label) => ({
    type: "Feature", id: "osm-" + id, properties: { kind: "bus_stop", name, label },
    geometry: { type: "Point", coordinates: [lon, lat] },
  });
  function captionsFor(rows, groupPlatforms) {
    if (!rows?.length) return EMPTY();
    const features = [], captions = new Map();
    for (const row of rows) {
      const [, name, lon, lat] = row;
      const label = stopLabel(name);
      // Opposite platforms can share a single name at intermediate zooms.
      if (groupPlatforms) {
        const key = label.toLowerCase(), nearby = captions.get(key) || [];
        if (nearby.some(([x, y]) => Math.hypot((x - lon) * .5, y - lat) < .0012)) continue;
        nearby.push([lon, lat]);
        captions.set(key, nearby);
      }
      features.push(stopFeature(row, label));
      if (features.length === MAX_VISIBLE) break;
    }
    return { type: "FeatureCollection", features };
  }

  // Share numeric rows once. Rust returns catalogue indices in draw order
  // so camera events need neither Android IPC nor JSON serialization.
  function createIndex(wasm, rows) {
    const offset = wasm.input(rows.length);
    if (!offset) throw new Error("Некорректный размер каталога остановок");
    const points = new Float64Array(wasm.memory.buffer, offset, rows.length * 3);
    const groups = new Map(), features = new Array(rows.length);
    for (let i = 0; i < rows.length; i++) {
      const row = rows[i], key = stopLabel(row[1]).toLowerCase();
      if (!groups.has(key)) groups.set(key, groups.size);
      points[3 * i] = row[2];
      points[3 * i + 1] = row[3];
      points[3 * i + 2] = groups.get(key);
    }
    if (!wasm.initialize()) throw new Error("Не удалось подготовить индекс остановок");
    return function query(zoom, west, south, east, north) {
      const count = wasm.query(zoom, west, south, east, north);
      if (!count) return EMPTY();
      const ids = new Uint32Array(wasm.memory.buffer, wasm.result(), count);
      const visible = new Array(count);
      for (let i = 0; i < count; i++) {
        const id = ids[i];
        visible[i] = features[id] ??= stopFeature(rows[id], stopLabel(rows[id][1]));
      }
      return { type: "FeatureCollection", features: visible };
    };
  }

  async function loadIndex(signal) {
    try {
      const response = await root.fetch("stop-index.wasm", {signal, credentials:"omit", redirect:"error"});
      if (!response.ok) return null;
      const bytes = await response.arrayBuffer();
      if (signal.aborted || bytes.byteLength > 256 * 1024) return null;
      return (await root.WebAssembly.instantiate(bytes)).instance.exports;
    } catch (_) { return null; }
  }

  function install(map, theme, touching = () => false) {
    const id = "stop-names";
    const hiddenBy = new Set();
    let request, lastRows, lastGrouped, last = "", disposed = false;
    let deferred = false, query;
    const colors = mode => ({
      "text-color": mode === "dark" ? "#aac3d6" : "#425f76",
      "text-halo-color": mode === "dark" ? "#1d232b" : "#f7f8fa",
    });
    map.addSource(id, { type: "geojson", data: EMPTY() });
    map.addLayer({ id, type: "symbol", source: id, minzoom: MIN_ZOOM, layout: {
      "text-field": ["get", "label"], "text-font": ["Noto Sans Regular"],
      "text-size": 12, "text-max-width": 12, "text-padding": 5,
      "text-pitch-alignment": "viewport", "text-rotation-alignment": "viewport",
    }, paint: { ...colors(theme), "text-halo-width": 1.5 } }, "route-lines-anchor");
    function render(data) {
      const key = data.features.map(f => f.id).join("|");
      if (key === last) return;
      last = key;
      map.getSource(id).setData(data);
    }
    function clear() {
      request?.abort();
      request = null;
      deferred = false;
      lastRows = null;
      if (last) render(EMPTY());
    }
    async function update() {
      if (disposed) return;
      const zoom = map.getZoom();
      if (hiddenBy.size || zoom < MIN_ZOOM) return clear();
      // MapLibre emits moveend on every jumpTo in a two-finger gesture.
      // Keep existing labels until the final camera can be queried once.
      if (touching()) {
        deferred = true;
        return;
      }
      deferred = false;
      const bounds = map.getBounds().toArray();
      const [[west, south], [east, north]] = bounds;
      if (east < 29 || west > 32 || north < 59 || south > 61) return clear();
      if (query) {
        try { render(query(zoom, west, south, east, north)); return; }
        catch (error) { query = null; console.warn("Falling back to JS stop names", error); }
      }
      if (request) return;
      if (cached && (query === null || !root.WebAssembly)) {
        const rows = visibleStops(cached, { zoom, bounds }), grouped = zoom < 17;
        if (!rows?.length) return clear();
        // A pinch can emit moveend for each touch sample. The catalogue
        // is immutable, so compare row identities before building GeoJSON.
        if (grouped === lastGrouped && rows.length === lastRows?.length
          && rows.every((row, i) => row === lastRows[i])) return;
        lastRows = rows;
        lastGrouped = grouped;
        render(captionsFor(rows, grouped));
        return;
      }
      const controller = request = new AbortController();
      try {
        const [rows, wasm] = await Promise.all([load(controller.signal),
          root.WebAssembly ? loadIndex(controller.signal) : null]);
        if (disposed || request !== controller) return;
        request = null;
        query = null;
        if (wasm && rows.length) {
          try { query = createIndex(wasm, rows); }
          catch (error) { console.warn("Stop index unavailable", error); }
        }
        update();
      } catch (error) {
        if (!controller.signal.aborted) console.warn("Stop names unavailable", error);
      } finally {
        if (request === controller) request = null;
      }
    }
    map.on("moveend", update);
    map.once("remove", () => { disposed = true; request?.abort(); map.off("moveend", update); });
    update();
    return {
      settle() { if (deferred) return update(); },
      setTheme(mode) {
        if (mode === theme || disposed) return;
        theme = mode;
        for (const [key, value] of Object.entries(colors(mode))) map.setPaintProperty(id, key, value);
      },
      hideFor(reason, hide) {
        const wasHidden = hiddenBy.size > 0;
        if (hide) hiddenBy.add(reason);
        else hiddenBy.delete(reason);
        if (disposed || wasHidden === (hiddenBy.size > 0)) return;
        map.setLayoutProperty(id, "visibility", hiddenBy.size ? "none" : "visible");
        update();
      },
    };
  }
  root.SloiBusStops = Object.freeze({ install, validate, forView, createIndex, catalog: ({ signal }) => load(signal) });
})(typeof window !== "undefined" ? window : globalThis);
