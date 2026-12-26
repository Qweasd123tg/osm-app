(function (root) {
  "use strict";
  const MIN_ZOOM = 15, LABEL_MIN_ZOOM = 15.5, MAX_BYTES = 512 * 1024;
  const MAX_VISIBLE = 512, OVERVIEW_SPACING_PX = 32;
  const CELL_SCALE = 100; // Hundredths of a degree in the immutable city catalogue.
  const EMPTY = () => ({ type: "FeatureCollection", features: [] });
  let cached = null, cachedCells = null;
  const overlays = new WeakMap();
  const aborted = () => Object.assign(new Error("Загрузка отменена"), { name: "AbortError" });
  const stopsVisible = view => Number.isFinite(view?.zoom) && (view.distanceVisible ?? (view.zoom >= MIN_ZOOM));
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
  function thinOverview(stops, zoom) {
    const worldPixels = 512 * 2 ** zoom;
    const projected = stops.map(row => {
      const [, , lon, lat] = row;
      const x = (lon + 180) / 360 * worldPixels;
      const y = (.5 - Math.asinh(Math.tan(lat * Math.PI / 180)) / (2 * Math.PI)) * worldPixels;
      return { row, x, y };
    });
    let spacing = OVERVIEW_SPACING_PX;
    while (true) {
      const cells = new Map(), points = [];
      const minimumSquared = spacing * spacing;
      // Coordinates are within the Mercator world. Leave space for either
      // adjacent row, so packing the two cell numbers never overlaps keys.
      const stride = Math.ceil(worldPixels / spacing) + 3;
      // Use world pixels so spacing is independent of the viewport origin.
      // Check the adjacent cells for markers just across a cell boundary.
      for (const { row, x, y } of projected) {
        const col = Math.floor(x / spacing), line = Math.floor(y / spacing);
        const cell = col * stride + line;
        let tooClose = false;
        for (let dx = -1; dx <= 1 && !tooClose; dx++) {
          const column = cell + dx * stride;
          for (let dy = -1; dy <= 1 && !tooClose; dy++) {
            const neighbours = cells.get(column + dy);
            if (!neighbours) continue;
            for (const point of neighbours) {
              if ((x - point.x) ** 2 + (y - point.y) ** 2 < minimumSquared) {
                tooClose = true;
                break;
              }
            }
          }
        }
        if (tooClose) continue;
        if (!cells.has(cell)) cells.set(cell, []);
        cells.get(cell).push({ x, y });
        points.push(row);
      }
      if (points.length <= MAX_VISIBLE) return points;
      // Increase spacing across the whole viewport when over budget.
      spacing *= Math.max(1.1, Math.sqrt(points.length / MAX_VISIBLE));
    }
  }
  function featuresForView(visible, view, covered) {
    const showLabels = view.zoom >= LABEL_MIN_ZOOM;
    const labels = new Map();
    const captionFor = name => name.replace(/^станция метро\s+[«"]?(.+?)[»"]?$/iu, "м. $1");
    if (showLabels && covered?.size && view.zoom < 17) {
      for (const [id, name, lon, lat] of visible) if (covered.has(id)) {
        const key = captionFor(name).toLowerCase();
        if (!labels.has(key)) labels.set(key, []);
        labels.get(key).push([lon, lat]);
      }
    }
    const labelColor = root.document?.documentElement?.dataset?.theme === "dark" ? "#aac3d6" : "#425f76";
    const uncovered = visible.filter(row => !covered?.has(row[0]));
    const points = view.zoom < MIN_ZOOM ? thinOverview(uncovered, view.zoom) : uncovered.slice(0, MAX_VISIBLE);
    const features = points.map(([id, name, lon, lat]) => {
      const properties = { kind: "bus_stop", name, statusText: "Автобусная остановка" };
      if (showLabels) {
        // Nearby platforms share a caption at intermediate detail. Both
        // retain their full names and can be selected separately.
        const caption = captionFor(name);
        const key = caption.toLowerCase();
        const neighbours = labels.get(key) || [];
        const repeated = view.zoom < 17 && neighbours.some(([x, y]) => Math.hypot((x - lon) * .5, y - lat) < .0012);
        if (!repeated) { neighbours.push([lon, lat]); labels.set(key, neighbours); }
        properties.label = repeated ? "" : caption;
        properties.labelColor = labelColor;
      }
      return { type: "Feature", id: `osm-${id}`,
        properties,
        geometry: { type: "Point", coordinates: [lon, lat] } };
    });
    return { type: "FeatureCollection", features };
  }
  function forView(stops, view, covered) {
    const visible = visibleStops(stops, view);
    return visible ? featuresForView(visible, view, covered) : EMPTY();
  }
  function showRouteStops(host, features) {
    const overlay = overlays.get(host);
    if (!overlay || !root.SloiStopRoutes?.coveredStopIds) return;
    const stops = features.filter(feature => feature.properties.kind === "stop");
    if (!stops.length) return;
    const route = overlay.route = { stops };
    overlay.redraw?.();
    return () => {
      if (overlay.route !== route) return;
      overlay.route = null;
      overlay.redraw?.();
    };
  }
  async function activate(ctx, overlay) {
    let generation = 0, request = null, disposed = false, renderedIds = null;
    let selection = null;
    const render = data => {
      // Names and coordinates are fixed. All captions use the same theme
      // color, which can change even when every stop stays in view.
      const tint = data.features[0]?.properties.labelColor || "";
      const ids = tint + "|" + data.features.map(feature => feature.id + (feature.properties.label ? "+" : "-")).join("|");
      if (ids === renderedIds) return;
      ctx.setGeoJson("stops", data, {
        color: "#64828c", opacity: 1, pointMinZoom: MIN_ZOOM, pointLabelMinZoom: LABEL_MIN_ZOOM,
        pointRadius: 4, pointLabel: "label", pointLabelStyle: "text", pointLabelColorProperty: "labelColor",
        pointIcon: "bus", pointIconBackground: "rounded", pointIconMinZoom: 15, pointIconSize: .64,
      });
      renderedIds = ids;
    };
    function draw(stops, view) {
      const route = view.routeVisible === false ? null : overlay.route;
      // Match once per direction, using the full snapshot so panning past
      // the edge of the viewport cannot transfer a match to another sign.
      if (route) route.covered ??= root.SloiStopRoutes.coveredStopIds(stops, route.stops);
      const visible = visibleStops(stops, view);
      if (!visible) { selection = null; render(EMPTY()); return; }
      // Street-scale rendering is constant within each label range. A small
      // pan with the same ordered stops does not need to rebuild features or
      // run caption deduplication. Overview spacing depends on exact zoom.
      const detail = view.zoom < MIN_ZOOM ? view.zoom : view.zoom < LABEL_MIN_ZOOM ? MIN_ZOOM : view.zoom < 17 ? LABEL_MIN_ZOOM : 17;
      const covered = route?.covered;
      const theme = root.document?.documentElement?.dataset?.theme;
      if (selection && selection.detail === detail && selection.covered === covered && selection.theme === theme
        && selection.visible.length === visible.length && visible.every((row, i) => row === selection.visible[i])) return;
      render(featuresForView(visible, view, covered));
      selection = { visible, detail, covered, theme };
    }
    function redraw() {
      if (!cached || disposed || ctx.signal.aborted) return;
      const view = ctx.getView();
      if (stopsVisible(view)) draw(cached, view);
    }
    overlay.redraw = redraw;
    async function update(view = ctx.getView()) {
      const current = ++generation; request?.abort(); request = null;
      if (disposed || ctx.signal.aborted) return;
      if (!stopsVisible(view)) { selection = null; render(EMPTY()); return; }
      if (cached) { draw(cached, view); return; }
      const controller = new AbortController(); request = controller;
      try {
        const stops = await load(controller.signal);
        if (!disposed && !ctx.signal.aborted && current === generation) draw(stops, view);
      } catch (error) {
        if (disposed || controller.signal.aborted || ctx.signal.aborted || current !== generation) return;
        throw error;
      } finally { if (request === controller) request = null; }
    }
    const unsubscribe = ctx.onMove(view => update(view));
    function cleanup() {
      if (disposed) return;
      disposed = true; generation++; request?.abort(); unsubscribe?.();
      if (overlay.redraw === redraw) overlay.redraw = null;
      ctx.signal.removeEventListener("abort", cleanup);
    }
    ctx.signal.addEventListener("abort", cleanup, { once: true });
    render(EMPTY()); await update(); return cleanup;
  }
  function register(host) {
    const overlay = { route: null, redraw: null };
    overlays.set(host, overlay);
    host.register({ id: "spb-stops", apiVersion: 1, version: "1.0.0", title: "Остановки Петербурга", description: "Автобусные остановки на ближнем масштабе. Работают без сети.", capabilities: ["geojson"], defaults: {} }, ctx => activate(ctx, overlay));
  }
  root.SloiBusStops = Object.freeze({ register, validate, forView, showRouteStops, catalog: ({ signal }) => load(signal) });
})(typeof window !== "undefined" ? window : globalThis);
