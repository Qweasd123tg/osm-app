(function (root) {
  "use strict";

  const ORIGIN = "https://transport.orgp.spb.ru";
  const POLL_MS = 16000, MAX_BYTES = 2 * 1024 * 1024, MAX_ROWS = 5000, PAGE_LIMIT = 1000;
  // Give the second poll time to finish after one lost reply.
  const REQUEST_MS = 8000, HOLD_MS = 2 * POLL_MS + REQUEST_MS;
  const MIN_ZOOM = 12, PREVIEW_MIN_ZOOM = 8, MAX_AGE_MS = 5 * 60 * 1000, MAX_PRESET_ROUTES = 20, MAX_ROUTES_SETTING = 8192;
  const WATCH_MAX_AGE_MS = 60000;
  const COVERAGE_WEST = 29.3, COVERAGE_SOUTH = 59.45, COVERAGE_EAST = 31.4, COVERAGE_NORTH = 60.45;
  const TYPES = Object.freeze({
    bus: { name: "Автобус", prefix: "А", color: "#1a73f0", labelColor: "#436abd" },
    tram: { name: "Трамвай", prefix: "Т", color: "#eb5a2b", labelColor: "#eb5a2b" },
    trolley: { name: "Троллейбус", prefix: "Тб", color: "#c48900", labelColor: "#71a73d" },
  });
  const EMPTY = () => ({ type: "FeatureCollection", features: [] });
  const cancelled = () => Object.assign(new Error("Загрузка отменена"), { name: "AbortError" });
  function number(value) {
    if (typeof value === "string" && value.trim()) value = Number(value);
    return Number.isFinite(value) ? value : null;
  }
  function position(longitude, latitude) {
    const lon = number(longitude), lat = number(latitude);
    return lon !== null && lat !== null && Math.abs(lon) <= 180 && Math.abs(lat) <= 85 ? [lon, lat] : null;
  }
  function text(value, limit = 120) {
    if (typeof value === "number") return String(value).slice(0, limit);
    if (typeof value !== "string") return "";
    return (/\s/u.test(value) ? value.replace(/\s+/g, " ").trim() : value).slice(0, limit);
  }
  function vehicleNumber(value) {
    const result = text(value, 33);
    return result.length <= 32 && !/[\u0000-\u001f\u007f]/u.test(result) ? result : "";
  }
  function vehicleNumbers(row, type) {
    const label = vehicleNumber(row.VehicleLabel);
    const licence = vehicleNumber(row.LicencePlate);
    // The current city feed repeats the fleet number in LicencePlate for
    // electric transport. Preserve a separate value if the source has one.
    const fleetNumber = label || (type !== "bus" && /^\d+$/u.test(licence) ? licence : "");
    const plateNumber = licence && licence !== fleetNumber && licence.toUpperCase() !== fleetNumber.toUpperCase() ? licence : "";
    const numbers = {};
    if (fleetNumber) numbers.fleetNumber = fleetNumber;
    if (plateNumber) numbers.plateNumber = plateNumber;
    return numbers;
  }
  function vehicleDescription({ fleetNumber, plateNumber }, id) {
    const fleet = fleetNumber ? "Бортовой № " + fleetNumber : "";
    const plate = plateNumber ? "Госномер " + plateNumber : "";
    return fleet && plate ? fleet + " · " + plate : fleet || plate || "ID машины " + id;
  }
  const inside = (point, box) => point[0] >= box[0][0] && point[0] <= box[1][0] && point[1] >= box[0][1] && point[1] <= box[1][1];
  const inCoverage = ([lon, lat]) => lon >= COVERAGE_WEST && lon <= COVERAGE_EAST && lat >= COVERAGE_SOUTH && lat <= COVERAGE_NORTH;
  const hidden = () => root.document?.hidden === true;
  const routeKey = (type, route) => `${type}:${route.toLocaleLowerCase("ru")}`;
  function portalRouteId(value) {
    const id = String(value ?? "");
    return /^[1-9]\d{0,15}$/u.test(id) ? id : "";
  }
  const serviceKey = (type, number) => routeKey(type, root.SloiBundledModules?.normalizeRouteNumber?.(number) || number);
  const clockFormatter = new Intl.DateTimeFormat("ru-RU", { timeZone: "Europe/Moscow", hour: "2-digit", minute: "2-digit", second: "2-digit" });
  const retryMessage = "Не удалось обновить транспорт. Повторим автоматически.";
  class RetryableFeedError extends Error {}

  // A preset is a bounded list of typed route numbers. A bus and a tram with
  // the same number are independent selections; route destination is irrelevant.
  function normalizeRoutes(value) {
    if (value === null) return null;
    if (!Array.isArray(value) || value.length > MAX_PRESET_ROUTES) throw new Error(`В наборе должно быть не больше ${MAX_PRESET_ROUTES} маршрутов`);
    const seen = new Set();
    return Object.freeze(value.map(item => {
      if (!item || typeof item !== "object" || Array.isArray(item) || !Object.hasOwn(TYPES, item.type)
        || Object.keys(item).some(key => !["type", "number", "color"].includes(key))) throw new Error("Неверный вид транспорта в наборе");
      if (typeof item.number !== "string" || !item.number.trim() || item.number.trim().length > 12
        || /[\u0000-\u001f\u007f]/.test(item.number)) throw new Error("Номер маршрута должен содержать от 1 до 12 символов");
      if (typeof item.color !== "string" || !/^#[0-9a-fA-F]{6}$/.test(item.color)) throw new Error("Выберите цвет маршрута");
      const number = text(item.number, 12), key = routeKey(item.type, number);
      if (seen.has(key)) throw new Error("Этот маршрут уже добавлен в набор");
      seen.add(key);
      return Object.freeze({ type: item.type, number, color: item.color.toLowerCase() });
    }));
  }
  function parseRoutes(value) {
    if (value === "") return null;
    if (typeof value !== "string" || value.length > MAX_ROUTES_SETTING) throw new Error("Набор маршрутов повреждён");
    let routes;
    try { routes = JSON.parse(value); } catch (_) { throw new Error("Набор маршрутов повреждён"); }
    // Only the empty setting means legacy mode. A serialized null must not
    // accidentally expose every route after a malformed preset is restored.
    if (routes === null) throw new Error("Набор маршрутов повреждён");
    return normalizeRoutes(routes);
  }
  // The journey planner and imported timetables have their own identifiers.
  // Use service type and public number for a journey. A single line opened
  // from the city catalogue still uses its precise municipal RouteId.
  function journeyPreview(journeys, colors = []) {
    const presets = new Map(colors.map(item => [serviceKey(item.type, item.number), item.color]));
    const selected = new Map();
    for (const journey of journeys) for (const leg of journey.legs) {
      const type = leg.type === "trolleybus" ? "trolley" : leg.type;
      if (leg.mode !== "transit" || !Object.hasOwn(TYPES, type)) continue;
      const number = text(leg.routeNumber, 13);
      if (!number || number.length > 12 || /[\u0000-\u001f\u007f]/.test(number)) continue;
      const key = serviceKey(type, number);
      if (selected.has(key) || selected.size >= MAX_PRESET_ROUTES) continue;
      selected.set(key, { type, number, color: presets.get(key) || TYPES[type].color });
    }
    if (!selected.size) return null;
    return { enabled: true, settings: { route: "", previewRouteId: "", routes: JSON.stringify([...selected.values()]) } };
  }
  function viewport(view, minZoom = MIN_ZOOM, journey = false) {
    const bounds = view?.bounds;
    if (!Number.isFinite(view?.zoom) || !(view.distanceVisible ?? (view.zoom >= minZoom))
      || !Array.isArray(bounds) || bounds.length !== 2) return null;
    const west = number(bounds[0]?.[0]), south = number(bounds[0]?.[1]);
    const east = number(bounds[1]?.[0]), north = number(bounds[1]?.[1]);
    if ([west, south, east, north].some(value => value === null) || west >= east || south >= north) return null;
    const bottom = Math.max(COVERAGE_SOUTH, south), top = Math.min(COVERAGE_NORTH, north);
    if (bottom >= top) return null;
    let left = COVERAGE_WEST, right = COVERAGE_EAST;
    if (east - west < 360) {
      // MapLibre bounds can extend into another copy of the world. Intersect
      // the visible copies with the municipal feed's canonical coverage.
      const world = 360 * Math.floor((west + 180) / 360);
      left = COVERAGE_EAST;
      right = COVERAGE_WEST;
      for (const offset of [world, world + 360]) {
        const start = Math.max(COVERAGE_WEST, west - offset);
        const end = Math.min(COVERAGE_EAST, east - offset);
        if (start >= end) continue;
        left = Math.min(left, start);
        right = Math.max(right, end);
      }
      if (left >= right) return null;
    }
    const box = [[left, bottom], [right, top]];
    // Walking guidance can show less than a city block. Cover at least 8 km
    // across in Petersburg, so an approaching bus several stops away stays
    // available when switching from an overview to the walking approach.
    if (journey) {
      const x = (box[0][0] + box[1][0]) / 2, y = (box[0][1] + box[1][1]) / 2;
      const dx = Math.max(.074, (box[1][0] - box[0][0]) / 2);
      const dy = Math.max(.037, (box[1][1] - box[0][1]) / 2);
      return [[Math.max(COVERAGE_WEST, x - dx), Math.max(COVERAGE_SOUTH, y - dy)],
        [Math.min(COVERAGE_EAST, x + dx), Math.min(COVERAGE_NORTH, y + dy)]];
    }
    return box;
  }
  // A user-follow camera can move every second. Don't starve a slow GPS feed
  // by cancelling and restarting it for each small correction. Compare to the
  // actual request area, so many small movements still trigger a new query.
  function sameArea(previous, next) {
    if (!previous || !next) return false;
    return [0, 1].every(axis => {
      const margin = (previous[1][axis] - previous[0][axis]) * .12;
      return Math.abs(previous[0][axis] - next[0][axis]) <= margin
        && Math.abs(previous[1][axis] - next[1][axis]) <= margin;
    });
  }

  function quadrants([[west, south], [east, north]]) {
    const x = (west + east) / 2, y = (south + north) / 2;
    return [[[west, south], [x, y]], [[x, south], [east, y]],
      [[west, y], [x, north]], [[x, y], [east, north]]];
  }

  async function requestJson(bounds, types, signal, timeoutMs, byteLimit) {
    if (signal.aborted) throw cancelled();
    const bbox = [bounds[1][0], bounds[1][1], bounds[0][0], bounds[0][1]].map(value => value.toFixed(5)).join(",");
    const url = new URL("/api/visary/geometry/vehicle", ORIGIN);
    url.search = new URLSearchParams({ transport: types.join(","), bbox }).toString();
    const controller = new AbortController();
    const cancel = () => { clearTimeout(timer); controller.abort(); };
    const timer = setTimeout(cancel, timeoutMs);
    signal.addEventListener("abort", cancel, { once: true });
    try {
      let response;
      try {
        response = await root.fetch(url.href, { signal: controller.signal, credentials: "omit", redirect: "error", cache: "no-store", headers: { Accept: "application/json" } });
      } catch (error) {
        throw new RetryableFeedError("Источник транспорта недоступен. Проверьте соединение.", { cause: error });
      }
      if (controller.signal.aborted) throw cancelled();
      if (!response.ok) {
        response.body?.cancel().catch(() => {});
        const status = response.status;
        const message = `Источник транспорта: HTTP ${status}`;
        if (status === 408 || status === 425 || status === 429 || (status >= 500 && status <= 599)) throw new RetryableFeedError(message);
        throw new Error(message);
      }
      if (number(response.headers.get("content-length")) > byteLimit) {
        response.body?.cancel().catch(() => {});
        if (byteLimit < MAX_BYTES) return null;
        throw new Error("Ответ транспорта превышает 2 МиБ");
      }
      if (!response.body?.getReader) throw new Error("Потоковая загрузка транспорта недоступна");
      const reader = response.body.getReader(), decoder = new TextDecoder("utf-8", { fatal: true });
      let bytes = 0, body = "";
      try {
        while (true) {
          if (signal.aborted || controller.signal.aborted) throw cancelled();
          let part;
          try { part = await reader.read(); }
          catch (error) { throw new RetryableFeedError("Загрузка позиций транспорта прервана", { cause: error }); }
          if (controller.signal.aborted) throw cancelled();
          if (part.done) break;
          bytes += part.value.byteLength;
          if (bytes > byteLimit) {
            if (byteLimit < MAX_BYTES) { reader.cancel().catch(() => {}); return null; }
            throw new Error("Ответ транспорта превышает 2 МиБ");
          }
          body += decoder.decode(part.value, { stream: true });
        }
        body += decoder.decode();
      } catch (error) { reader.cancel().catch(() => {}); throw error; }
      finally { reader.releaseLock(); }
      if (controller.signal.aborted) throw cancelled();
      let data;
      try { data = JSON.parse(body); } catch (_) { throw new Error("Источник транспорта вернул повреждённый JSON"); }
      if (!Array.isArray(data) || data.length > MAX_ROWS) throw new Error("Источник транспорта вернул несовместимый список");
      const receivedAt = Date.now(), serverDate = Date.parse(response.headers.get("date") || "");
      return { data, bytes, receivedAt, referenceTime: Number.isFinite(serverDate) && Math.abs(serverDate - receivedAt) < 10 * 60 * 1000 ? serverDate : receivedAt };
    } catch (error) {
      if (signal.aborted) throw cancelled();
      if (controller.signal.aborted) throw new RetryableFeedError("Источник транспорта не ответил вовремя", { cause: error });
      throw error;
    } finally { clearTimeout(timer); signal.removeEventListener("abort", cancel); }
  }

  function clock(ms) {
    const date = new Date(ms);
    return Number.isFinite(date.getTime()) ? clockFormatter.format(date) : "Invalid Date";
  }
  function matchesFix(feature, route, routeId, point) {
    return feature.properties.route === route && feature.properties.routeId === routeId
      && feature.geometry.coordinates[0] === point[0] && feature.geometry.coordinates[1] === point[1];
  }
  function normalizeVehicles(payload, { bounds, types, displayTypes = types, route = "", routes = null, routeId = "",
    receivedAt, referenceTime = receivedAt, onStale, onExcluded, watchedVehicle, onWatchedObservation, retainedFixes },
    parsedTimes = new Map(), seen = new Map()) {
    if (!Array.isArray(payload) || payload.length > MAX_ROWS) throw new Error("Источник транспорта вернул несовместимый список");
    const selection = normalizeRoutes(routes), selected = selection === null ? null : new Map(selection.map(item => [serviceKey(item.type, item.number), item]));
    const previewColor = routeId && selection?.length === 1 ? selection[0].color : "";
    function parseTime(raw) {
      let parsed = parsedTimes.get(raw);
      if (parsed === undefined) {
        parsed = Date.parse(raw);
        parsedTimes.set(raw, parsed);
      }
      return parsed;
    }
    // The portal sometimes tags Moscow wall time as UTC. Infer one clock
    // for the response from *recent* samples only. A stale night feed may
    // lead UTC by 1–2 hours, without containing a single current vehicle.
    const moscowOffset = 3 * 3600000;
    const fresh = age => age >= -60000 && age <= MAX_AGE_MS;
    let local = 0, utc = 0;
    for (const item of payload) {
      const time = parseTime(typeof item?.DateTime === "string" ? item.DateTime : "");
      if (fresh(referenceTime - time)) utc++;
      else if (fresh(referenceTime - time + moscowOffset)) local++;
    }
    const inferredOffset = local > utc ? moscowOffset : 0;
    const result = Object.fromEntries(Object.keys(TYPES).map(type => [type, EMPTY()]));
    const wanted = text(route, 12).toLocaleLowerCase("ru");
    const routeSelections = new Map(), lowerRouteNames = new Map(), routeNames = new Map();
    function routeNameOf(raw) {
      let name = routeNames.get(raw);
      if (name === undefined) {
        name = text(raw, 12);
        routeNames.set(raw, name);
      }
      return name;
    }
    function selectedRoute(type, name) {
      if (!selected) return null;
      const key = `${type}:${name}`;
      let match = routeSelections.get(key);
      if (match === undefined) {
        match = selected.get(serviceKey(type, name)) || null;
        routeSelections.set(key, match);
      }
      return match;
    }
    function lowerRouteName(name) {
      let lower = lowerRouteNames.get(name);
      if (lower === undefined) {
        lower = name.toLocaleLowerCase("ru");
        lowerRouteNames.set(name, lower);
      }
      return lower;
    }
    // The displayed clock has only second precision. A busy response may
    // contain hundreds of distinct millisecond timestamps from the same
    // few seconds, so format each displayed second only once per response.
    const clockLabels = new Map();
    // ISO conversion is only worth caching if many fixes share timestamps.
    const observationLabels = parsedTimes.size < payload.length / 2 ? new Map() : null;
    function clockLabel(observed) {
      const second = Math.floor(observed / 1000);
      let label = clockLabels.get(second);
      if (label === undefined) {
        label = clock(observed);
        clockLabels.set(second, label);
      }
      return label;
    }
    function observationLabel(observed) {
      if (!observationLabels) return new Date(observed).toISOString();
      let label = observationLabels.get(observed);
      if (label === undefined) {
        label = new Date(observed).toISOString();
        observationLabels.set(observed, label);
      }
      return label;
    }
    let receivedTime, watchedObservation, watchNumber;
    for (const item of payload) {
      const type = item?.TransportType;
      if (!Object.hasOwn(TYPES, type) || !types.includes(type)) continue;
      const point = position(item.Location?.Longitude, item.Location?.Latitude);
      const id = text(item.VehicleId, 64), routeName = routeNameOf(item.RouteShortName);
      const reportedRoute = portalRouteId(item.RouteId);
      if (!point || !id || !routeName) continue;
      const chosen = selectedRoute(type, routeName);
      const inBounds = inside(point, bounds);
      const excluded = !displayTypes.includes(type) || !inBounds || (routeId ? reportedRoute !== routeId
        : selected !== null ? !chosen : wanted && lowerRouteName(routeName) !== wanted);
      const rawTimestamp = typeof item.DateTime === "string" ? item.DateTime.slice(0, 40) : "";
      const observed = parseTime(rawTimestamp), adjusted = observed - inferredOffset, age = referenceTime - adjusted;
      if (!Number.isFinite(observed) || !fresh(age)) { if (!excluded) onStale?.(); continue; }
      const identity = `${type}:${id}`;
      if (watchedVehicle?.vehicleId === id && watchedVehicle.type === type) {
        const matching = inBounds && age < WATCH_MAX_AGE_MS
          && (!watchedVehicle.routeId || watchedVehicle.routeId === reportedRoute)
          && (watchNumber ??= String(watchedVehicle.number).toLocaleLowerCase("ru")) === lowerRouteName(routeName);
        const position = matching ? {
          vehicleId: id, routeId: reportedRoute, type, number: routeName,
          ...vehicleNumbers(item, type), coordinates: point, observedAt: adjusted,
          expiresAt: receivedAt + Math.min(HOLD_MS, WATCH_MAX_AGE_MS - age),
          color: !excluded && (previewColor || chosen?.color) || TYPES[type].color,
        } : null;
        if (!watchedObservation || adjusted > watchedObservation.observedAt) watchedObservation = { observedAt: adjusted, position };
        else if (adjusted === watchedObservation.observedAt && (!position || !watchedObservation.position
          || !point.every((value, index) => value === watchedObservation.position.coordinates[index]))) watchedObservation.position = null;
      }
      if (excluded) { onExcluded?.(identity, adjusted); continue; }
      const previous = seen.get(identity);
      if (previous && previous.time >= adjusted) continue;
      const features = result[type].features, index = previous?.index ?? features.length;
      const retained = retainedFixes?.get(identity);
      // A matching observation is already accepted under this session's
      // filters and colors. Reuse its properties and original receipt time.
      // The merge step still decides whether the fix has expired.
      if (retained?.observed === adjusted && matchesFix(retained.feature, routeName, reportedRoute, point)) {
        features[index] = retained.feature;
        seen.set(identity, { time: adjusted, index });
        continue;
      }
      const confirmed = !inferredOffset;
      const timeStatus = confirmed ? `Позиция от ${clockLabel(observed)}`
        : `Время позиции не подтверждено${rawTimestamp ? ` (источник: ${rawTimestamp.slice(11, 19)})` : ""}`;
      const direction = number(item.Direction);
      const heading = direction !== null && direction >= 0 && direction < 360 ? direction : null;
      // The portal maps GPS 0/1 to forward/backward geometry directions 1/2.
      const routeDirection = number(item.RouteDirection);
      receivedTime ??= clock(receivedAt);
      const ageStatus = age > 60000 ? " · Позиция могла устареть" : "";
      const statusText = `${timeStatus} · Получено ${receivedTime}${ageStatus}${heading === null ? "" : ` · Курс ${Math.round(heading)}°`}`;
      const numbers = vehicleNumbers(item, type);
      features[index] = { type: "Feature", id: identity, properties: {
        kind: "vehicle", name: `${routeName} · ${TYPES[type].name}`, label: routeName, statusText,
        ...numbers, detail: vehicleDescription(numbers, id),
        color: previewColor || chosen?.color || TYPES[type].color, labelColor: previewColor || chosen?.color || TYPES[type].labelColor, vehicleType: type,
        // Layer properties only carry numeric values up to 1e12. Keep the
        // millisecond timestamp intact when reading a tapped map feature.
        heading, rawTimestamp, observationTime: observationLabel(adjusted), receivedAt: String(receivedAt),
        timeConfirmed: confirmed, route: routeName, vehicleId: id, routeId: reportedRoute,
        ...(routeDirection === 0 || routeDirection === 1 ? { routeDirection: routeDirection + 1 } : {}),
      }, geometry: { type: "Point", coordinates: point } };
      seen.set(identity, { time: adjusted, index });
    }
    if (watchedObservation) onWatchedObservation?.(watchedObservation);
    return result;
  }

  async function activateVehicles(ctx, { onJourneyPositions, getWatchedVehicle, onWatchedPosition }) {
    const routes = parseRoutes(ctx.settings.routes);
    const routeId = portalRouteId(ctx.settings.previewRouteId);
    if (ctx.settings.previewRouteId && !routeId) throw new Error("Маршрут не указан");
    const journey = ctx.preview && !routeId && routes?.length > 0;
    const preview = !!routeId || journey;
    const minZoom = preview ? PREVIEW_MIN_ZOOM : MIN_ZOOM;
    const viewArea = view => viewport(view, minZoom, journey);
    // A range limit hides the layer and suspends polling. A journey's
    // locator can still zoom to an in-area fix until its original expiry.
    const retainedArea = view => journey && view.distanceVisible === false
      ? viewArea({ ...view, distanceVisible: true }) : viewArea(view);
    const notify = journey ? onJourneyPositions : null;
    const types = Object.keys(TYPES).filter(type => routes === null ? ctx.settings[type] === true : routes.some(route => route.type === type));
    const route = routes === null ? text(ctx.settings.route, 12) : "";
    if (routes === null && (typeof ctx.settings.route !== "string" || ctx.settings.route.trim().length > 12)) throw new Error("Номер маршрута не должен быть длиннее 12 символов");
    let generation = 0, request = null, timer = null, disposed = false, requestedArea = null;
    let watchKey = "", watchPosition = null, watchObservationTime = -Infinity;
    const watchedKey = watch => watch ? JSON.stringify([watch.type, watch.vehicleId, watch.routeId, watch.number]) : "";
    function syncWatch(watch) {
      const next = watchedKey(watch);
      if (next === watchKey) return;
      watchKey = next;
      watchObservationTime = -Infinity;
      watchPosition = null;
    }
    function clearWatchPosition() {
      if (!watchPosition) return;
      watchPosition = null;
      onWatchedPosition?.(null);
    }
    function updateWatchObservation(observation) {
      if (observation.observedAt < watchObservationTime) return;
      // A repeated GPS fix cannot extend its original deadline. Conflicting
      // observations at the same time can still invalidate the marker.
      if (observation.observedAt === watchObservationTime) {
        if (!observation.position) clearWatchPosition();
        return;
      }
      watchObservationTime = observation.observedAt;
      if (!observation.position || observation.position.expiresAt <= Date.now()) return clearWatchPosition();
      watchPosition = observation.position;
      onWatchedPosition?.(watchPosition);
    }
    const rendered = new Map();
    const render = data => {
      for (const type of Object.keys(TYPES)) {
        const next = data[type].features, previous = rendered.get(type);
        // All feature objects are immutable snapshots here. An unchanged
        // mode does not need another validation, sprite pass or motion update.
        if (previous && previous.length === next.length && next.every((feature, i) => feature === previous[i])) continue;
        ctx.setGeoJson(type, data[type], {
          color: TYPES[type].color, colorProperty: "color", opacity: 1, pointMinZoom: minZoom, pointLabelMinZoom: preview ? 10 : minZoom + 1,
          pointRadius: 7, pointMarker: "vehicle", pointTransitionMs: POLL_MS, pointHeading: "heading", pointType: "vehicleType",
          pointLabel: "label", pointLabelStyle: "vehicle", pointLabelColorProperty: "labelColor",
        });
        rendered.set(type, next);
      }
    };
    // Session-local only: switching presets, previews or layers drops both maps.
    // Keep a bounded timestamp after expiry so replayed packets cannot revive a fix.
    const recent = new Map(), latest = new Map();
    const featureCosts = new WeakMap();
    let costBuffer;
    let expiryTimer = null, renderedEmpty = false;
    function forget() {
      clearTimeout(expiryTimer); expiryTimer = null;
      recent.clear(); latest.clear();
    }
    function clear() {
      forget();
      publish();
      clearWatchPosition();
    }
    function publish() {
      clearTimeout(expiryTimer); expiryTimer = null;
      const empty = recent.size === 0;
      if (empty && renderedEmpty) return;
      const data = Object.fromEntries(Object.keys(TYPES).map(type => [type, EMPTY()]));
      let deadline = Infinity;
      for (const entry of recent.values()) {
        const { feature, expires, held } = entry;
        if (held && !entry.heldFeature) entry.heldFeature = { ...feature, properties: { ...feature.properties,
          statusText: "Последняя позиция · " + feature.properties.statusText } };
        data[feature.properties.vehicleType].features.push(held ? entry.heldFeature : feature);
        deadline = Math.min(deadline, expires);
      }
      render(data);
      renderedEmpty = empty;
      if (notify) {
        const positions = [];
        for (const { feature, held } of recent.values()) {
          if (held) continue;
          const { vehicleType: type, route: number } = feature.properties;
          positions.push({ type, number, coordinates: feature.geometry.coordinates });
        }
        notify(positions);
      }
      // Polling may be waiting on a timeout or repeatedly cancelled by panning.
      if (recent.size) expiryTimer = setTimeout(() => {
        if (disposed || ctx.signal.aborted) return;
        try { prune(retainedArea(ctx.getView())); publish(); }
        catch (error) { fail(error); }
      }, Math.max(0, deadline - Date.now()));
    }
    function prune(bounds) {
      const now = Date.now(), before = recent.size;
      for (const [id, entry] of recent) {
        if (entry.expires <= now || !bounds || !inside(entry.feature.geometry.coordinates, bounds)) {
          recent.delete(id);
          if (entry.expires > now) latest.delete(id); // May enter the viewport again.
        }
      }
      return before !== recent.size;
    }
    function merge(bounds, data, response, partial = false, observations) {
      const next = new Set(), used = new Map();
      const now = Date.now();
      let changed = prune(bounds);
      // Never let retained rows push a valid current snapshot over the host's
      // limit. Reserve room for the marker, heading and label sprite metadata.
      const limit = (root.SloiModules?.limits.maxGeoJsonBytes ?? MAX_BYTES) - 1024;
      const encoder = recent.size + (response?.data.length || 0) > 800 ? new TextEncoder() : null;
      function cost(feature) {
        if (!encoder) return 0;
        let bytes = featureCosts.get(feature);
        if (bytes === undefined) {
          const serialized = JSON.stringify(feature);
          // Reuse a scratch buffer for the usual small records. The fallback
          // keeps the exact UTF-8 byte count even for unusually long records.
          const encoded = encoder.encodeInto?.(serialized, costBuffer ??= new Uint8Array(4096));
          bytes = (encoded?.read === serialized.length ? encoded.written : encoder.encode(serialized).length) + 384;
          featureCosts.set(feature, bytes);
        }
        return bytes;
      }
      for (const type of types) {
        for (const feature of data?.[type].features || []) {
          const { id, properties } = feature;
          const known = recent.get(id);
          const observed = observations.get(id).time;
          const previous = latest.get(id) ?? -Infinity;
          if (observed <= previous) {
            // Refitting the map can make two requests within one GPS tick.
            // A matching response confirms presence, not a new observation:
            // do not change the received time, position or expiry deadline.
            if (observed === previous && known && matchesFix(known.feature, properties.route, properties.routeId, feature.geometry.coordinates)) {
              const bytes = (used.get(type) || 0) + cost(known.feature);
              if (bytes <= limit) {
                used.set(type, bytes); next.add(id);
                if (known.held) { known.held = false; changed = true; }
              }
            }
            continue;
          }
          const bytes = (used.get(type) || 0) + cost(feature);
          if (bytes > limit) continue;
          latest.delete(id); latest.set(id, observed);
          const remaining = MAX_AGE_MS - (response.referenceTime - observed);
          const expires = Number(properties.receivedAt) + Math.min(HOLD_MS, remaining);
          if (expires <= now) continue;
          used.set(type, bytes);
          recent.set(id, { feature, observed, expires, held: false });
          next.add(id); changed = true;
        }
      }
      for (const [id, entry] of recent) {
        if (next.has(id)) continue;
        if (!partial && !entry.held) { entry.held = true; changed = true; }
        const type = entry.feature.properties.vehicleType;
        const bytes = (used.get(type) || 0) + cost(entry.feature);
        if (recent.size > MAX_ROWS || bytes > limit) { recent.delete(id); changed = true; }
        else used.set(type, bytes);
      }
      for (const id of latest.keys()) {
        if (latest.size <= MAX_ROWS) break;
        if (!recent.has(id)) latest.delete(id);
      }
      if (changed) publish();
    }
    const invalidate = () => { generation++; clearTimeout(timer); timer = null; request?.abort(); request = null; };
    const fail = error => {
      if (disposed || ctx.signal.aborted || error?.name === "AbortError") return;
      ctx.reportError(error?.message || "Источник позиций транспорта недоступен");
    };
    async function refresh(view = ctx.getView()) {
      invalidate();
      if (disposed || ctx.signal.aborted) return;
      const current = generation, bounds = viewArea(view);
      requestedArea = bounds;
      const watch = getWatchedVehicle?.();
      syncWatch(watch);
      // If a watch is active, its type can be obtained from the same poll
      // even when the currently displayed preset only contains other types.
      const requestTypes = [...types];
      if (watch && Object.hasOwn(TYPES, watch.type) && !requestTypes.includes(watch.type)) requestTypes.push(watch.type);
      if (watchPosition && (!bounds || !inside(watchPosition.coordinates, bounds))) {
        clearWatchPosition();
        watchObservationTime = -Infinity;
      } else if (watchPosition && watchPosition.expiresAt <= Date.now()) clearWatchPosition();
      if (journey && view.distanceVisible === false && !hidden() && root.navigator?.onLine !== false) {
        if (prune(retainedArea(view))) publish();
        ctx.reportWarning(null);
        return;
      }
      if (hidden() || !bounds || !requestTypes.length || root.navigator?.onLine === false) {
        clear();
        ctx.reportWarning(!hidden() && bounds && requestTypes.length && root.navigator?.onLine === false ? "Нет сети для обновления позиций" : null);
        return;
      }
      if (prune(bounds)) publish();
      const controller = new AbortController(); request = controller;
      const isCurrent = () => !disposed && !ctx.signal.aborted && current === generation && !hidden();
      const inView = () => isCurrent() && sameArea(bounds, viewArea(ctx.getView()));
      const started = Date.now();
      let stale = false;
      // A refinement overlaps the first page. Keep parsed source timestamps
      // for this poll only, independently of each page's clock correction.
      const parsedTimes = new Map();
      function accept(response, partial = false) {
        const currentBounds = viewArea(ctx.getView());
        const activeWatch = getWatchedVehicle?.();
        syncWatch(activeWatch);
        let observedWatch;
        const observations = new Map();
        const data = normalizeVehicles(response.data, { bounds: currentBounds, types: requestTypes, displayTypes: types, route, routes, routeId,
          watchedVehicle: activeWatch, onWatchedObservation(observation) { observedWatch = observation; },
          retainedFixes: recent, receivedAt: response.receivedAt, referenceTime: response.referenceTime, onStale: () => { stale = true; },
          onExcluded(id, observed) {
            if (recent.has(id) && observed > latest.get(id)) {
              latest.set(id, observed);
              recent.get(id).expires = 0;
            }
          } }, parsedTimes, observations);
        merge(currentBounds, data, response, partial, observations);
        // Publish the map frame before its watch marker so both can follow
        // the same interpolated position when the vehicle is visible.
        if (observedWatch) updateWatchObservation(observedWatch);
        ctx.reportWarning(stale && !recent.size ? "Нет свежих позиций в этой области" : null);
      }
      try {
        let response;
        try {
          response = await requestJson(bounds, requestTypes, controller.signal, REQUEST_MS, MAX_BYTES);
        } catch (error) {
          if (!inView() || controller.signal.aborted) return;
          if (!(error instanceof RetryableFeedError)) throw error;
          merge(bounds);
          ctx.reportWarning(retryMessage);
          return;
        }
        if (!isCurrent()) return;
        if (!inView()) { await refresh(); return; }
        accept(response);
        // The municipal endpoint truncates a busy area at 1,000 rows before
        // filtering by number. Display the first page immediately. Refine
        // only a saturated area, sequentially, within the same polling budget.
        if (response.data.length !== PAGE_LIMIT) return;
        let bytes = MAX_BYTES - response.bytes;
        for (const area of quadrants(bounds)) {
          const remaining = REQUEST_MS - (Date.now() - started);
          if (!inView() || remaining <= 0 || bytes <= 0) break;
          let page;
          try { page = await requestJson(area, requestTypes, controller.signal, remaining, bytes); }
          catch (error) {
            if (!inView() || error instanceof RetryableFeedError) break;
            throw error;
          }
          if (!inView() || !page || page.data.length > PAGE_LIMIT) break;
          bytes -= page.bytes;
          accept(page, true);
        }
      } finally {
        if (isCurrent()) {
          request = null; timer = setTimeout(() => { timer = null; refresh().catch(fail); }, POLL_MS);
        }
      }
    }
    const unsubscribe = ctx.onMove(view => {
      if ((request || timer !== null) && sameArea(requestedArea, viewArea(view))) return;
      return refresh(view);
    });
    const visibility = () => refresh().catch(fail);
    root.document?.addEventListener("visibilitychange", visibility);
    root.addEventListener?.("online", visibility);
    root.addEventListener?.("offline", visibility);
    function cleanup() {
      if (disposed) return;
      disposed = true; invalidate(); forget(); unsubscribe?.(); notify?.([]); clearWatchPosition();
      root.document?.removeEventListener("visibilitychange", visibility);
      root.removeEventListener?.("online", visibility);
      root.removeEventListener?.("offline", visibility);
      ctx.signal.removeEventListener("abort", cleanup);
    }
    ctx.signal.addEventListener("abort", cleanup, { once: true });
    clear();
    await refresh();
    return cleanup;
  }

  function register(host, { onJourneyPositions, getWatchedVehicle, onWatchedPosition } = {}) {
    host.register({ id: "spb-live", apiVersion: 1, version: "1.4.0", title: "Транспорт сейчас",
      description: "Позиции автобусов, трамваев и троллейбусов Петербурга. На выбранном маршруте машины видны и при отдалении.",
      capabilities: ["geojson"], defaults: { bus: true, tram: true, trolley: true, route: "", routes: "", previewRouteId: "" },
      transientSettings: ["previewRouteId"],
    }, ctx => activateVehicles(ctx, { onJourneyPositions, getWatchedVehicle, onWatchedPosition }));
  }
  const controls = Object.freeze({
    "spb-live": Object.freeze([
      { key: "bus", label: "Автобусы", type: "checkbox" }, { key: "tram", label: "Трамваи", type: "checkbox" }, { key: "trolley", label: "Троллейбусы", type: "checkbox" },
      { key: "route", label: "Номер маршрута", type: "text", maxLength: 12 },
    ]),
  });
  root.SloiLiveTransport = Object.freeze({ register, controls, normalizeVehicles, normalizeRoutes, parseRoutes, journeyPreview, inCoverage,
    types: TYPES, maxPresetRoutes: MAX_PRESET_ROUTES, previewMinZoom: PREVIEW_MIN_ZOOM, viewport, pollInterval: POLL_MS });
})(typeof window !== "undefined" ? window : globalThis);
