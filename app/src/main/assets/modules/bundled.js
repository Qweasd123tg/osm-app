(function (root) {
  "use strict";

  const ORIGIN = "https://transport.orgp.spb.ru";
  const MAX_BYTES = 2 * 1024 * 1024;
  const ROUTE_MODULE = "spb-bus";
  const GEOMETRY_PATH = "/api/visary/stop/byRoute";
  const TYPES = Object.freeze({
    bus: { label: "Автобус", color: "#1a73f0" },
    tram: { label: "Трамвай", color: "#eb5a2b" },
    trolley: { label: "Троллейбус", color: "#c48900" },
  });
  const typeAliases = Object.freeze({
    автобус: "bus", bus: "bus", а: "bus",
    трамвай: "tram", tram: "tram", т: "tram",
    троллейбус: "trolley", trolleybus: "trolley", trolley: "trolley", тб: "trolley",
  });
  const lookalikes = Object.freeze(Object.fromEntries([..."ABCEHKMOPTXY"].map((letter, index) => [letter, "АВСЕНКМОРТХУ"[index]])));
  const cache = new Map();
  const received = new WeakMap();
  let previewRoute = null, cacheEpoch = 0, worker = null, sequence = 0, idleTimer;
  const waiting = new Map();
  function stopWorker() {
    clearTimeout(idleTimer);
    worker?.terminate();
    worker = null;
    for (const finish of waiting.values()) finish(null);
  }

  function cacheRequest(action, fields = {}, signal) {
    if (!root.Worker) return Promise.resolve(null);
    return new Promise(resolve => {
      clearTimeout(idleTimer);
      const request = ++sequence;
      const timer = setTimeout(stopWorker, 3000);
      const cancel = () => {
        waiting.get(request)?.(null);
        worker?.postMessage({ action: "cancel", request });
      };
      signal?.addEventListener("abort", cancel, { once: true });
      waiting.set(request, value => {
        clearTimeout(timer);
        signal?.removeEventListener("abort", cancel);
        waiting.delete(request);
        resolve(value);
      });
      try {
        if (!worker) {
          worker = new root.Worker("route-cache.js");
          worker.onmessage = ({ data }) => {
            waiting.get(data.request)?.(data.value);
            if (!waiting.size) idleTimer = setTimeout(stopWorker, 30000);
          };
          worker.onerror = stopWorker;
        }
        worker.postMessage({ action, request, ...fields });
      } catch (_) { stopWorker(); }
    });
  }

  const catalogAvailable = () => root.SloiTransitCatalog?.available() === true;
  const catalogRevision = () => root.SloiTransitCatalog?.revision;
  const directories = new WeakMap();
  const compareNumbers = new Intl.Collator("ru", { numeric: true, sensitivity: "base" });

  function stopDirectory(index) {
    if (directories.has(index)) return directories.get(index);
    const platforms = new Map();
    for (const { id, type, number, directions } of index.routes) {
      for (const direction of directions) for (const stopId of direction.stops) {
        if (!platforms.has(stopId)) {
          const [name, lon, lat] = index.stops[stopId];
          platforms.set(stopId, { id: stopId, name, type, coordinates: [lon, lat], routes: new Map() });
        }
        const routes = platforms.get(stopId).routes;
        const existing = routes.get(id);
        if (!existing) routes.set(id, { id, type, number, direction: direction.id });
        else if (existing.direction !== direction.id) delete existing.direction;
      }
    }
    directories.set(index, platforms);
    return platforms;
  }

  async function catalogStopRoutes(stop, { signal } = {}) {
    if (signal) aborted(signal);
    const index = catalogAvailable() && await root.SloiTransitCatalog.index(signal);
    if (!index || !root.SloiStopRoutes) return { kind: "missing" };
    const platforms = stopDirectory(index);
    const result = root.SloiStopRoutes.matchPlatforms(stop, platforms.values());
    if (result.kind !== "matched") return result;
    const { routes, ...platform } = result.platform;
    return { kind: "routes", platform, routes: [...routes.values()].sort((a, b) =>
      compareNumbers.compare(a.number, b.number) || a.type.localeCompare(b.type)) };
  }

  async function savedStopRoutes({ id, name, coordinates }, { signal } = {}) {
    if (signal) aborted(signal);
    if (catalogAvailable()) {
      const local = await catalogStopRoutes({ id, name, coordinates }, { signal });
      if (local.kind !== "missing") return local;
    }
    const epoch = cacheEpoch;
    const result = await cacheRequest("stop", { stop: { id, name, coordinates } }, signal);
    if (signal) aborted(signal);
    return result && epoch === cacheEpoch ? result : { kind: "missing" };
  }

  async function clearRouteCache() {
    cacheEpoch++;
    cache.clear();
    return await cacheRequest("clear") === true;
  }
  async function cachedRouteCount() { return (await cacheRequest("list"))?.length ?? 0; }
  const savedLabel = time => "Схема от " + new Date(time).toLocaleDateString("ru-RU");

  const cacheTtl = 5 * 60 * 1000;
  const networkMessage = "Источник транспорта недоступен. Проверьте сеть и доверие к сертификату портала.";

  function aborted(signal) {
    if (signal.aborted) { const error = new Error("Загрузка отменена"); error.name = "AbortError"; throw error; }
  }

  async function requestJson(path, body, signal) {
    aborted(signal);
    const url = new URL(path, ORIGIN);
    if (url.protocol !== "https:" || url.origin !== ORIGIN) throw new Error("Недопустимый источник транспорта");
    const epoch = cacheEpoch;
    const key = url.href + "|" + (body || "");
    const existing = cache.get(key);
    if (existing && Date.now() - existing.time < cacheTtl) {
      cache.delete(key); cache.set(key, existing);
      return existing.value;
    }
    cache.delete(key);
    if (root.navigator?.onLine === false) throw new Error("Нет сети для загрузки транспорта");
    const controller = new AbortController();
    const cancel = () => controller.abort();
    signal.addEventListener("abort", cancel, { once: true });
    const timer = setTimeout(cancel, 16000);
    try {
      let response;
      try {
        response = await root.fetch(url.href, {
          method: body === null ? "GET" : "POST",
          headers: body === null ? { Accept: "application/json" } : { Accept: "application/json", "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8" },
          ...(body === null ? {} : { body }),
          credentials: "omit", redirect: "error", signal: controller.signal,
        });
      } catch (error) { aborted(signal); throw new Error(networkMessage); }
      aborted(signal);
      if (response.status === 204 || (response.status === 404 && url.pathname === GEOMETRY_PATH)) return null;
      if (!response.ok) throw new Error(`${networkMessage} HTTP ${response.status}.`);
      const declared = Number(response.headers.get("content-length"));
      if (declared > MAX_BYTES) {
        if (response.body) await response.body.cancel().catch(() => {});
        throw new Error("Ответ транспорта превышает лимит 2 МиБ");
      }
      if (!response.body || typeof response.body.getReader !== "function") throw new Error("Потоковая загрузка транспорта недоступна");
      const reader = response.body.getReader();
      const decoder = new TextDecoder("utf-8", { fatal: true });
      let length = 0, text = "";
      try {
        while (true) {
          aborted(signal);
          const part = await reader.read();
          if (part.done) break;
          length += part.value.byteLength;
          if (length > MAX_BYTES) throw new Error("Ответ транспорта превышает лимит 2 МиБ");
          text += decoder.decode(part.value, { stream: true });
        }
        text += decoder.decode();
      } catch (error) {
        await reader.cancel().catch(() => {});
        aborted(signal);
        if (controller.signal.aborted) throw new Error(networkMessage);
        throw error;
      } finally { reader.releaseLock(); }
      aborted(signal);
      let value;
      try { value = JSON.parse(text); } catch (_) { throw new Error("Источник транспорта вернул повреждённый JSON"); }
      const time = Date.now();
      if (url.pathname === GEOMETRY_PATH && value && typeof value === "object") received.set(value, { time, epoch });
      const rows = url.pathname === GEOMETRY_PATH ? value?.Directions : Array.isArray(value) ? value : value?.Items;
      if (epoch === cacheEpoch && Array.isArray(rows) && rows.length) cache.set(key, { time, value });
      while (cache.size > 4) cache.delete(cache.keys().next().value);
      return value;
    } finally {
      clearTimeout(timer);
      signal.removeEventListener("abort", cancel);
    }
  }

  function numeric(value) {
    if (typeof value !== "number" && !(typeof value === "string" && value.trim())) return null;
    const number = Number(value);
    return Number.isFinite(number) ? number : null;
  }

  function lonLat(longitude, latitude) {
    const lon = numeric(longitude), lat = numeric(latitude);
    return lon !== null && lat !== null && Math.abs(lon) <= 180 && Math.abs(lat) <= 85 ? [lon, lat] : null;
  }

  const samePoint = (a, b) => a[0] === b[0] && a[1] === b[1];
  const stopPosition = (item, prefix) => lonLat(item[`${prefix}Longitude`], item[`${prefix}Latitude`]);
  const orderedItems = direction => Array.isArray(direction?.Items) ? direction.Items
    .filter(item => item && numeric(item.Order) !== null)
    .sort((a, b) => numeric(a.Order) - numeric(b.Order)) : [];

  function directionStops(items) {
    const stops = [];
    for (const item of items) {
      for (const prefix of ["StartStop", "FinishStop"]) {
        const coordinates = stopPosition(item, prefix);
        if (!coordinates) continue;
        const id = routeId(item[`${prefix}Id`]);
        const previous = stops.at(-1);
        if (previous && (id && previous.id ? id === previous.id : samePoint(coordinates, previous.coordinates))) continue;
        const name = typeof item[`${prefix}Name`] === "string"
          ? item[`${prefix}Name`].trim().replace(/\s+/gu, " ").slice(0, 240) : "";
        stops.push({ id, name: name || "Остановка", coordinates });
      }
    }
    return stops;
  }

  function closeShapePoint(a, b) {
    if (samePoint(a, b)) return true;
    const latitudeMeters = 111195;
    const longitudeMeters = latitudeMeters * Math.cos((a[1] + b[1]) * Math.PI / 360);
    return Math.hypot((a[0] - b[0]) * longitudeMeters, (a[1] - b[1]) * latitudeMeters) <= .8;
  }

  function isStopHandoff(previous, next, end, begin) {
    const id = routeId(previous.FinishStopId);
    if (!id || id !== routeId(next.StartStopId)) return false;
    const finish = stopPosition(previous, "FinishStop");
    const start = stopPosition(next, "StartStop");
    if (!finish || !start) return false;
    if (samePoint(end, begin) && samePoint(finish, end) && samePoint(start, end)) return true;
    // Independently rounded Shape/stop coordinates can describe one platform.
    // Only permit this at consecutive intervals with a confirmed stop identity
    // and mutually agreeing endpoints and stop positions.
    if (numeric(next.Order) !== numeric(previous.Order) + 1) return false;
    return closeShapePoint(end, begin) && closeShapePoint(finish, start)
      && closeShapePoint(end, finish) && closeShapePoint(begin, start)
      && closeShapePoint(end, start) && closeShapePoint(begin, finish);
  }

  function shapeCoordinates(shape) {
    if (typeof shape !== "string" || !shape.trim()) return null;
    const points = shape.split(",").map((pair) => {
      const values = pair.trim().split(/\s+/);
      return values.length === 2 ? lonLat(values[0], values[1]) : null;
    });
    if (points.length < 2 || !points.every(Boolean)) return null;
    const distinct = points.filter(([x, y], index) => index === 0
      || x !== points[index - 1][0] || y !== points[index - 1][1]);
    if (distinct.length < 2) return null;
    const latitudeMeters = 111195;
    const longitudeMeters = latitudeMeters * Math.cos(distinct[0][1] * Math.PI / 180);
    const meters = (a, b) => [(b[0] - a[0]) * longitudeMeters, (b[1] - a[1]) * latitudeMeters];
    const clean = [distinct[0]];
    for (let index = 1; index < distinct.length - 1; index++) {
      const point = distinct[index], next = distinct[index + 1], previous = clean.at(-1);
      // Drop sub-metre sampling spikes near a neighboring vertex. Preserve
      // every segment endpoint, normal street corners, and real U-turn paths.
      const [x, y] = meters(previous, point), [dx, dy] = meters(previous, next);
      const squared = dx * dx + dy * dy;
      const fraction = squared ? Math.max(0, Math.min(1, (x * dx + y * dy) / squared)) : 0;
      if (squared && Math.min(Math.hypot(x, y), Math.hypot(dx - x, dy - y)) <= 2
        && Math.hypot(x - fraction * dx, y - fraction * dy) <= 1) {
        // Keep the next endpoint so the error bound cannot accumulate over a run.
        clean.push(next);
        index++;
      } else clean.push(point);
    }
    if (clean.at(-1) !== distinct.at(-1)) clean.push(distinct.at(-1));
    return clean;
  }

  function parseRoute(payload, direction, routeName, includeStops, type = "bus") {
    if (!payload || !Array.isArray(payload.Directions)) throw new Error("Источник транспорта вернул несовместимый маршрут");
    const directions = payload.Directions.filter((item) => item && numeric(item.Direction) === direction);
    if (directions.length !== 1 || !Array.isArray(directions[0].Items)) throw new Error("Выбранное направление маршрута недоступно");
    const items = orderedItems(directions[0]);
    const parts = [], stops = new Map();
    let part = null, previous = null;
    for (const item of items) {
      const coordinates = shapeCoordinates(item.Shape);
      if (coordinates) {
        const end = part?.coordinates.at(-1), start = coordinates[0];
        const handoff = end && isStopHandoff(previous, item, end, start);
        // Use a single vertex where shapes share a point or a confirmed
        // platform. Keep the previous endpoint to avoid accumulating offsets
        // and preserve separate stretches wherever continuity is uncertain.
        if (end && (samePoint(end, start) || handoff)) {
          if (handoff) part.stopHandoffs.push(end);
          const first = samePoint(end, coordinates[1]) ? 2 : 1;
          for (let i = first; i < coordinates.length; i++) part.coordinates.push(coordinates[i]);
        } else {
          part = { coordinates, stopHandoffs: [], order: numeric(item.Order) };
          parts.push(part);
        }
      } else part = null;
      previous = item;
      if (!includeStops) continue;
      for (const prefix of ["StartStop", "FinishStop"]) {
        const position = stopPosition(item, prefix);
        if (!position) continue;
        const id = routeId(item[`${prefix}Id`]);
        const stopId = /^[1-9]\d{0,14}$/.test(id) ? id : "";
        const key = id || position.join(",");
        if (stops.has(key)) continue;
        const name = String(item[`${prefix}Name`] || "Остановка");
        stops.set(key, { type: "Feature", properties: {
          name, label: root.SloiStopRoutes?.displayName?.(name) || name, kind: "stop", route: routeName, transportType: type,
          ...(stopId ? { stopId } : {}),
        }, geometry: { type: "Point", coordinates: position } });
      }
    }
    if (!parts.length) throw new Error("Для выбранного направления нет геометрии маршрута");
    const lines = parts.map(({ coordinates, stopHandoffs, order }) => ({
      type: "Feature",
      properties: { name: `${TYPES[type].label} ${routeName}`, route: routeName, transportType: type, kind: "route", order },
      geometry: { type: "LineString", coordinates: root.SloiStopSpurs.clean(coordinates, stopHandoffs) },
    }));
    return { type: "FeatureCollection", features: lines.concat([...stops.values()]) };
  }

  function routeNumber(value) {
    const number = typeof value === "string" || Number.isFinite(value) ? String(value).trim() : "";
    return number.length <= 12 && !/[\x00-\x1f\x7f]/u.test(number) ? number : "";
  }

  function normalizeRouteNumber(value) {
    return routeNumber(value).normalize("NFKC").toUpperCase().replace(/[\s\u200B]+/gu, "")
      .replace(/[‐‑‒–—]/gu, "-").replace(/[ABCEHKMOPTXY]/g, letter => lookalikes[letter]);
  }

  function routeId(value) {
    const id = typeof value === "string" || Number.isFinite(value) ? String(value).trim() : "";
    return id.length <= 128 && !/[\x00-\x1f\x7f]/u.test(id) ? id : "";
  }

  function routeQuery(query) {
    const input = String(query || "").trim();
    const prefix = /^(автобус|трамвай|троллейбус|bus|tram|trolleybus|trolley|тб|а|т)(?=[\s№:\d])[:\s]*/iu.exec(input);
    const type = prefix && typeAliases[prefix[1].toLowerCase()];
    const raw = routeNumber(input.slice(prefix?.[0].length || 0).replace(/^№\s*/u, ""));
    const number = normalizeRouteNumber(raw);
    if (/^А\.?$/u.test(number) && (!type || type === "tram")) return { number, types: ["tram"] };
    if (!/^(?:[A-ZА-ЯЁ]{1,2}-)?\d{1,4}(?:[./-]?[A-ZА-ЯЁ0-9]{1,4})?\.?$/u.test(number)) return null;
    return { number, types: type ? [type] : Object.keys(TYPES) };
  }

  async function catalogMatches(number, types, signal) {
    const index = await root.SloiTransitCatalog.index(signal);
    if (!index) return [];
    const matches = [];
    for (const route of index.routes) {
      const key = normalizeRouteNumber(route.number);
      if (!types.includes(route.type) || !key.startsWith(number)) continue;
      const { stops, id: direction } = route.directions[0];
      const destination = [index.stops[stops[0]][0], index.stops[stops.at(-1)][0]].join(" — ");
      matches.push({ id: route.id, type: route.type, name: route.number, key, destination, direction });
    }
    return matches;
  }

  async function catalogNumbers(type, signal) {
    if (!catalogAvailable()) return [];
    const index = await root.SloiTransitCatalog.index(signal);
    if (!index) return [];
    return [...new Set(index.routes.filter(route => route.type === type).map(route => route.number))]
      .sort(compareNumbers.compare);
  }

  async function hasCatalogMatch(query, signal) {
    const parsed = routeQuery(query);
    if (!parsed || !catalogAvailable()) return false;
    return (await catalogMatches(parsed.number, parsed.types, signal)).some(route => route.key === parsed.number);
  }

  async function lookupRoutes(number, types, signal) {
    const letterOnly = /^А\.?$/u.test(number);
    if (letterOnly && !types.includes("tram")) return [];
    // The portal's main search returns all modes together. Its broad text
    // matching hides the letter-only tram А behind street and stop names.
    const response = letterOnly
      ? await requestJson("/api/visary/operator/route", new URLSearchParams({
        skip: "0", take: "50", transportTypes: "tram", routeShortName: number, desc: "false",
      }).toString(), signal)
      : await requestJson(`/api/visary/content/search?${new URLSearchParams({ text: number })}`, null, signal);
    aborted(signal);
    const rows = response === null ? [] : Array.isArray(response) ? response : response?.Items;
    if (!Array.isArray(rows)) throw new Error("Источник транспорта вернул несовместимый список маршрутов");
    const matches = [], seen = new Set();
    for (const item of rows) {
      if (!letterOnly && item?.Entity !== "route") continue;
      const id = routeId(item?.Id), name = routeNumber(letterOnly ? item?.ShortName : item?.Title);
      const key = normalizeRouteNumber(name);
      if (!id || !key.startsWith(number)) continue;
      let details = item;
      if (!letterOnly) {
        if (typeof item.Data !== "string") continue;
        try { details = JSON.parse(item.Data); } catch (_) { continue; }
      }
      const type = details?.TransportType;
      if (!types.includes(type)) continue;
      const identity = `${type}:${id}`;
      if (seen.has(identity)) continue;
      seen.add(identity);
      matches.push({ id, type, name, key, destination: details.LongName || "Санкт-Петербург" });
    }
    return matches;
  }

  function suggestions(matches, number) {
    matches.sort((a, b) => Number(b.key === number) - Number(a.key === number) || a.key.localeCompare(b.key, "ru", { numeric: true }));
    return matches.slice(0, 6).map(({ id, type, name, destination, savedAt, direction = 1 }) => ({
      id: `${ROUTE_MODULE}:${type}:${id}`, moduleId: ROUTE_MODULE, transportType: type, title: `${TYPES[type].label} ${name}`,
      subtitle: savedAt ? savedLabel(savedAt) : String(destination).slice(0, 160),
      ...(savedAt ? { savedAt } : {}),
      settings: { route: name, routeId: id, transportType: type, direction, color: TYPES[type].color },
    }));
  }

  async function searchRoutes(query, { signal, onPartial } = {}) {
    const parsed = routeQuery(query);
    if (!parsed) return [];
    signal ??= new AbortController().signal;
    aborted(signal);
    const { number, types } = parsed, epoch = cacheEpoch;
    if (catalogAvailable()) {
      const local = await catalogMatches(number, types, signal);
      aborted(signal);
      if (local.length) return suggestions(local, number);
    }
    const online = root.navigator?.onLine === false ? { error: new Error("Нет сети для поиска маршрутов") }
      : lookupRoutes(number, types, signal).then(matches => ({ matches }), error => ({ error }));
    const rows = await cacheRequest("list");
    aborted(signal);
    const saved = (rows || []).map(row => ({ ...row, name: row.number, key: normalizeRouteNumber(row.number) }))
      .filter(row => types.includes(row.type) && row.key.startsWith(number) && epoch === cacheEpoch);
    if (saved.length) onPartial?.(suggestions(saved, number));
    const { matches, error } = await online;
    aborted(signal);
    if (error) {
      if (!saved.length || epoch !== cacheEpoch) throw error;
      if (!onPartial) return suggestions(saved, number);
      error.hasSavedRoutes = true;
      throw error;
    }
    const fresh = new Set(matches.map(row => row.type + ":" + row.id));
    const extra = saved.filter(row => epoch === cacheEpoch && !fresh.has(row.type + ":" + row.id));
    return suggestions(matches.concat(extra), number);
  }

  const fetchRoute = (id, signal) => requestJson(`${GEOMETRY_PATH}?routeId=${encodeURIComponent(id)}`, null, signal);

  function matchRoute(payload, type, number, id) {
    return !!payload && routeId(payload.RouteId) === id && payload.TransportType === type
      && normalizeRouteNumber(payload.Number) === number;
  }

  async function catalogRoute(type, number, id, signal) {
    const payload = await root.SloiTransitCatalog.route(id, signal);
    aborted(signal);
    if (!matchRoute(payload, type, number, id)) return null;
    try {
      const view = routeView(payload, type, id);
      const time = root.SloiTransitCatalog.savedAt;
      if (time) view.savedAt = time;
      return { payload, name: view.number, view, revision: catalogRevision() };
    } catch (_) { return null; }
  }

  async function exactRoute(type, number, id, signal, useCatalog = true) {
    if (useCatalog && catalogAvailable()) {
      const local = await catalogRoute(type, number, id, signal);
      if (local) return local;
    }
    const payload = await fetchRoute(id, signal);
    aborted(signal);
    if (!payload) throw new Error(`Маршрут ${number} недоступен`);
    if (!matchRoute(payload, type, number, id)) throw new Error("Источник транспорта вернул другой маршрут");
    return { payload, name: routeNumber(payload.Number) };
  }

  async function loadRoute(selection, { signal, preview = true } = {}) {
    signal ??= new AbortController().signal;
    const type = selection?.type, id = routeId(selection?.id), number = normalizeRouteNumber(selection?.number);
    if (!Object.hasOwn(TYPES, type) || !id || !number) throw new Error("Маршрут не указан");
    const epoch = cacheEpoch, revision = catalogRevision();
    const controller = new AbortController();
    const cancel = () => controller.abort();
    aborted(signal);
    signal.addEventListener("abort", cancel, { once: true });
    let timer;
    try {
      if (catalogAvailable()) {
        const packaged = await catalogRoute(type, number, id, signal);
        if (packaged) {
          if (preview) previewRoute = packaged;
          return packaged.view;
        }
      }
      // Avoid the portal timeout in a tunnel. A fast live response wins,
      // while a saved scheme can be opened even with a stalled connection.
      const local = cacheRequest("get", { type, id }).then(row =>
        row && epoch === cacheEpoch && matchRoute(row.payload, type, number, id) ? row : null);
      const online = exactRoute(type, number, id, controller.signal, false)
        .then(route => ({ route, view: routeView(route.payload, type, id) }))
        .catch(error => ({ error }));
      const result = await Promise.race([online, local.then(row => {
        if (!row || controller.signal.aborted) return online;
        if (root.navigator?.onLine === false) return { route: row };
        return new Promise(resolve => { timer = setTimeout(() => resolve({ route: row }), 1200); });
      })]);
      aborted(signal);
      const route = result.route || await local;
      aborted(signal);
      if (!route || (route.savedAt && epoch !== cacheEpoch)) throw result.error || new Error("Маршрут недоступен");
      const view = result.view || routeView(route.payload, type, id);
      if (route.savedAt) view.savedAt = route.savedAt;
      else if (root.navigator?.onLine === false) view.savedAt = received.get(route.payload)?.time;
      if (preview) previewRoute = { payload: route.payload, name: view.number, revision };
      return view;
    } finally {
      clearTimeout(timer);
      signal.removeEventListener("abort", cancel);
      cancel();
    }
  }

  function routeView(payload, type, id) {
    const name = routeNumber(payload.Number);
    if (!Array.isArray(payload.Directions)) throw new Error("Источник транспорта вернул несовместимый маршрут");
    const directions = [];
    for (const directionId of [1, 2]) {
      const matches = payload.Directions.filter(item => numeric(item?.Direction) === directionId);
      const items = orderedItems(matches.length === 1 ? matches[0] : null);
      if (items.some(item => shapeCoordinates(item.Shape))) directions.push({ id: directionId, stops: directionStops(items) });
    }
    if (!directions.length) {
      // Do not pin an unusable 200 response across explicit retries.
      for (const [key, entry] of cache) if (entry.value === payload) cache.delete(key);
      throw new Error("Направления маршрута недоступны");
    }
    return { id, number: name, type, color: TYPES[type].color, circular: payload.Circular === true, directions };
  }

  async function resolveRoute(type, number, savedId, signal) {
    if (catalogAvailable()) {
      const matches = (await catalogMatches(number, [type], signal)).filter(item => item.key === number);
      const choice = matches.find(item => item.id === savedId) || (matches.length === 1 ? matches[0] : null);
      if (choice) {
        const local = await catalogRoute(type, number, choice.id, signal);
        if (local) return local;
      } else if (matches.length && !savedId) {
        throw new Error(`У номера ${number} несколько вариантов. Выберите нужный через поиск.`);
      }
    }
    // Search returns a provider ID. Check its identity against the current
    // settings before trusting it, including after a manual edit or restore.
    if (savedId) {
      const payload = await fetchRoute(savedId, signal);
      if (matchRoute(payload, type, number, savedId)) {
        return { payload, name: routeNumber(payload.Number) };
      }
    }
    const matches = (await lookupRoutes(number, [type], signal)).filter(item => item.key === number);
    if (!matches.length) throw new Error(`Маршрут ${number} не найден`);
    const chosen = matches.find(item => item.id === savedId) || (matches.length === 1 ? matches[0] : null);
    if (!chosen) throw new Error(`У номера ${number} несколько вариантов. Выберите нужный через поиск.`);
    const payload = await fetchRoute(chosen.id, signal);
    if (payload && (payload.TransportType != null && payload.TransportType !== type
      || payload.Number != null && normalizeRouteNumber(payload.Number) !== number
      || payload.RouteId != null && routeId(payload.RouteId) !== chosen.id)) {
      throw new Error("Источник транспорта вернул другой маршрут");
    }
    return { payload, name: chosen.name };
  }

  function register(host) {
    host.register({ id: ROUTE_MODULE, apiVersion: 1, version: "1.3.0", title: "Маршруты Петербурга",
      description: "Линии и остановки автобусов, трамваев и троллейбусов по данным городского портала транспорта.",
      capabilities: ["geojson"], defaults: { route: "3", routeId: "", transportType: "bus", direction: 1, stops: true, color: "#7054aa" },
    }, async (ctx) => {
      const route = normalizeRouteNumber(ctx.settings.route);
      const { transportType, direction, stops, color } = ctx.settings;
      if (!route || !Object.hasOwn(TYPES, transportType) || ![1, 2].includes(direction)) throw new Error("Укажите номер маршрута, вид транспорта и направление");
      const id = routeId(ctx.settings.routeId);
      const selected = ctx.preview && previewRoute?.revision === catalogRevision() && matchRoute(previewRoute?.payload, transportType, route, id) ? previewRoute : null;
      const load = ctx.preview ? exactRoute : resolveRoute;
      const { payload, name } = selected || await load(transportType, route, id, ctx.signal);
      aborted(ctx.signal);
      const geometry = parseRoute(payload, direction, name, stops, transportType);
      // Preserve the line colour while giving small captions more contrast
      // against the matching light or dark text halo.
      if (stops && /^#[a-f\d]{6}$/i.test(color)) {
        const dark = root.document?.documentElement?.dataset?.theme === "dark";
        const labelColor = color.replace(/[a-f\d]{2}/gi, hex => {
          const channel = parseInt(hex, 16);
          return Math.round(dark ? channel * .58 + 255 * .42 : channel * .72).toString(16).padStart(2, "0");
        });
        for (const feature of geometry.features) if (feature.properties.kind === "stop") feature.properties.labelColor = labelColor;
      }
      ctx.setGeoJson("route", geometry, {
        color, opacity: .95, geometryTolerance: 0,
        pointMinZoom: 15, pointIcon: transportType, pointIconBackground: "rounded", pointIconSize: .7,
        pointLabel: "label", pointLabelMinZoom: 15.5, pointLabelStyle: "text", pointLabelColorProperty: "labelColor",
      });
      const source = received.get(payload);
      if (selected && source?.epoch === cacheEpoch && !source.saved) {
        source.saved = true;
        void cacheRequest("save", { payload, savedAt: source.time }).then(ok => { source.saved = !!ok; });
      }
      if (stops) return root.SloiBusStops?.showRouteStops?.(host, geometry.features);
    });
    return host;
  }

  const controls = Object.freeze({
    [ROUTE_MODULE]: Object.freeze([
      { key: "transportType", label: "Вид транспорта", type: "select", options: Object.entries(TYPES).map(([value, { label }]) => ({ value, label })) },
      { key: "route", label: "Номер маршрута", type: "text", maxLength: 12 },
      { key: "direction", label: "Направление", type: "select", options: [{ value: 1, label: "Туда" }, { value: 2, label: "Обратно" }] },
      { key: "stops", label: "Показывать остановки", type: "checkbox" },
    ]),
  });
  const searchProviders = Object.freeze([Object.freeze({ moduleId: ROUTE_MODULE, search: searchRoutes })]);
  function releaseRoute() { previewRoute = null; }
  root.SloiBundledModules = Object.freeze({ register, controls, parseRoute, loadRoute, searchProviders,
    normalizeRouteNumber, releaseRoute, clearRouteCache, cachedRouteCount, savedStopRoutes, catalogStopRoutes, catalogNumbers, hasCatalogMatch, savedLabel });
})(typeof window !== "undefined" ? window : globalThis);
