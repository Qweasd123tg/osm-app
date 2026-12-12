(function (root) {
  "use strict";
  const MIN_ZOOM = 15, MAX_BYTES = 512 * 1024, OVERVIEW_CELL_PX = 32;
  const EMPTY = () => ({ type: "FeatureCollection", features: [] });
  let cached = null;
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
      cached = validate(JSON.parse(text)); return cached;
    } catch (error) { await reader.cancel().catch(() => {}); throw error; }
    finally { reader.releaseLock(); }
  }
  function thinOverview(stops, zoom) {
    // Anchor the Web Mercator grid to the world so a small pan keeps the
    // same stops in the cells already on screen.
    const cellsPerWorld = 512 * 2 ** zoom / OVERVIEW_CELL_PX;
    const cells = new Set();
    return stops.filter(([, , lon, lat]) => {
      const x = Math.floor((lon + 180) / 360 * cellsPerWorld);
      const y = Math.floor((.5 - Math.asinh(Math.tan(lat * Math.PI / 180)) / (2 * Math.PI)) * cellsPerWorld);
      const cell = `${x}:${y}`;
      if (cells.has(cell)) return false;
      cells.add(cell);
      return true;
    });
  }
  function forView(stops, view, covered) {
    const bounds = view?.bounds;
    if (!stopsVisible(view) || !Array.isArray(bounds) || bounds.length !== 2 || !bounds.flat().every(Number.isFinite)) return EMPTY();
    const [[west, south], [east, north]] = bounds;
    const visible = stops.filter(row => row[2] >= west && row[2] <= east && row[3] >= south && row[3] <= north);
    const labels = new Map();
    const captionFor = name => name.replace(/^станция метро\s+[«"]?(.+?)[»"]?$/iu, "м. $1");
    if (covered?.size && view.zoom < 17) {
      for (const [id, name, lon, lat] of visible) if (covered.has(id)) {
        const key = captionFor(name).toLowerCase();
        if (!labels.has(key)) labels.set(key, []);
        labels.get(key).push([lon, lat]);
      }
    }
    const dark = root.document?.documentElement?.dataset?.theme === "dark";
    const uncovered = visible.filter(row => !covered?.has(row[0]));
    const points = view.zoom < MIN_ZOOM ? thinOverview(uncovered, view.zoom) : uncovered;
    const features = points.slice(0, 512).map(([id, name, lon, lat]) => {
      // Keep both platforms tappable. At a distance give opposite platforms
      // one shared caption, retaining each full stop name in its details.
      const caption = captionFor(name);
      const key = caption.toLowerCase();
      const neighbours = labels.get(key) || [];
      const repeated = view.zoom < 17 && neighbours.some(([x, y]) => Math.hypot((x - lon) * .5, y - lat) < .0012);
      if (!repeated) { neighbours.push([lon, lat]); labels.set(key, neighbours); }
      return { type: "Feature", id: `osm-${id}`,
        properties: { kind: "bus_stop", name, label: repeated ? "" : caption,
          labelColor: dark ? "#aac3d6" : "#425f76", statusText: "Автобусная остановка" },
        geometry: { type: "Point", coordinates: [lon, lat] } };
    });
    return { type: "FeatureCollection", features };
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
    const render = data => {
      // Coordinates and names are immutable in this bundled snapshot. The same
      // ordered IDs need no worker upload, label rasterization or paint writes.
      const ids = data.features.map(feature => feature.id + (feature.properties.label ? "+" : "-")).join("|");
      if (ids === renderedIds) return;
      ctx.setGeoJson("stops", data, {
        color: "#64828c", opacity: 1, pointMinZoom: 15, pointLabelMinZoom: 15.5,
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
      render(forView(stops, view, route?.covered));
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
      if (!stopsVisible(view)) { render(EMPTY()); return; }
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
