(function (root) {
  "use strict";

  const providers = new Map();
  const MAX_BYTES = 4 * 1024 * 1024;
  const MAX_POINTS = 80000;
  const MAX_ROAD_ALTERNATIVES = 5;
  const TRANSPORT_TYPES = Object.freeze(["bus", "tram", "trolley", "subway"]);
  const canonicalTransport = value => ({ trolleybus: "trolley", metro: "subway" }[value] || value);
  function transportTypes(value) {
    if (value == null) return [...TRANSPORT_TYPES];
    if (!Array.isArray(value) || value.some(type => !TRANSPORT_TYPES.includes(type))) throw new Error("Выберите доступный вид транспорта");
    const selected = TRANSPORT_TYPES.filter(type => value.includes(type));
    if (!selected.length) throw new Error("Выберите хотя бы один вид транспорта");
    return selected;
  }
  let nextRoadRequest = 0;
  const aborted = () => Object.assign(new Error("Построение отменено"), { name: "AbortError" });
  const check = signal => { if (signal?.aborted) throw aborted(); };
  const number = value => typeof value === "number" && Number.isFinite(value) && value >= 0;
  const coordinate = value => Array.isArray(value) && value.length === 2
    && value.every(n => typeof n === "number" && Number.isFinite(n))
    && Math.abs(value[0]) <= 180 && Math.abs(value[1]) <= 85;

  function line(points, copy = true) {
    if (!Array.isArray(points) || points.length < 2 || points.length > MAX_POINTS || !points.every(coordinate)) {
      throw new Error("Сервис вернул некорректную геометрию маршрута");
    }
    return { type: "LineString", coordinates: copy ? points.map(p => [...p]) : points };
  }

  function registerProvider(provider) {
    if (!provider || typeof provider.id !== "string" || !Array.isArray(provider.modes)
      || !provider.modes.length || provider.modes.some(mode => !["walk", "bicycle", "transit"].includes(mode))
      || (provider.preferences != null && (!Array.isArray(provider.preferences) || provider.preferences.some(value => !["directOnly", "transportTypes", "departureTime", "localOnly"].includes(value))))
      || typeof provider.plan !== "function" || providers.has(provider.id)) throw new Error("Некорректный источник маршрутов");
    providers.set(provider.id, Object.freeze({ ...provider, modes: Object.freeze([...provider.modes]), preferences: Object.freeze([...(provider.preferences || [])]) }));
  }

  async function readJson(url, signal, timeout = 20000) {
    check(signal);
    const controller = new AbortController();
    const abort = () => controller.abort();
    signal?.addEventListener("abort", abort, { once: true });
    let timedOut = false;
    const timer = setTimeout(() => { timedOut = true; controller.abort(); }, timeout);
    try {
      const response = await root.fetch(url, { signal: controller.signal, credentials: "omit", redirect: "error", headers: { Accept: "application/json" } });
      if (!response.ok) throw Object.assign(new Error(response.status === 429 ? "Сервис маршрутов занят. Повторите чуть позже." : `Маршруты недоступны: HTTP ${response.status}`), { status: response.status });
      if (Number(response.headers.get("content-length")) > MAX_BYTES) {
        await response.body?.cancel().catch(() => {});
        throw new Error("Маршрут слишком большой");
      }
      const reader = response.body?.getReader();
      if (!reader) throw new Error("Сервис маршрутов не передал данные");
      const decoder = new TextDecoder(); let bytes = 0, text = "";
      try {
        while (true) {
          check(signal);
          const chunk = await reader.read();
          if (chunk.done) break;
          bytes += chunk.value.byteLength;
          if (bytes > MAX_BYTES) throw new Error("Маршрут слишком большой");
          text += decoder.decode(chunk.value, { stream: true });
        }
        text += decoder.decode();
      } catch (error) { await reader.cancel().catch(() => {}); throw error; }
      finally { reader.releaseLock(); }
      check(signal);
      return JSON.parse(text);
    } catch (error) {
      if (signal?.aborted) throw aborted();
      if (timedOut) throw new Error("Сервис маршрутов не ответил. Повторите попытку.");
      if (error instanceof SyntaxError) throw new Error("Сервис вернул повреждённый маршрут");
      if (error?.name === "TypeError" || error?.name === "NetworkError") throw new Error("Сервис маршрутов недоступен. Проверьте соединение и повторите попытку.");
      throw error;
    } finally { clearTimeout(timer); signal?.removeEventListener("abort", abort); }
  }

  function wait(ms, signal) {
    check(signal);
    if (ms <= 0) return Promise.resolve();
    return new Promise((resolve, reject) => {
      const abort = () => { clearTimeout(timer); signal?.removeEventListener("abort", abort); reject(aborted()); };
      const timer = setTimeout(() => { signal?.removeEventListener("abort", abort); resolve(); }, ms);
      signal?.addEventListener("abort", abort, { once: true });
    });
  }

  async function roadPlan({ from, to, mode, signal }) {
    // The public FOSSGIS service allows at most one request per second.
    const previousSlot = nextRoadRequest;
    const start = Math.max(Date.now(), nextRoadRequest);
    nextRoadRequest = start + 1050;
    try { await wait(start - Date.now(), signal); }
    catch (error) {
      // Cancelling a pending mode change must not consume a request slot.
      if (nextRoadRequest === start + 1050) nextRoadRequest = previousSlot;
      throw error;
    }
    check(signal);
    const profile = mode === "walk" ? "foot" : "bike";
    const url = new URL(`https://routing.openstreetmap.de/routed-${profile}/route/v1/${profile}/${from.join(",")};${to.join(",")}`);
    url.search = new URLSearchParams({ overview: "full", geometries: "geojson", steps: "true", alternatives: "true" }).toString();
    const payload = await readJson(url.href, signal);
    if (payload?.code === "NoRoute" || payload?.code === "NoSegment") throw new Error("Между этими точками маршрут не найден");
    if (payload?.code !== "Ok" || !Array.isArray(payload.routes)) throw new Error("Сервис не смог построить маршрут");
    return payload.routes.slice(0, MAX_ROAD_ALTERNATIVES).map(route => {
      if (!number(route.distance) || !number(route.duration) || route.geometry?.type !== "LineString") throw new Error("Сервис вернул некорректный маршрут");
      const geometry = line(route.geometry.coordinates);
      return { provider: "osrm", mode, distance: route.distance, duration: route.duration, geometry,
        cues: root.SloiRoadCues?.fromOSRM(route) || [],
        legs: [{ mode, distance: route.distance, duration: route.duration, geometry, label: mode === "walk" ? "Пешком" : "На велосипеде", stops: [] }],
        attribution: [{ title: "© OpenStreetMap", url: "https://www.openstreetmap.org/copyright" },
          { title: "OSRM / FOSSGIS", url: "https://routing.openstreetmap.de/about.html" },
          { title: "Исправить карту", url: `https://www.openstreetmap.org/fixthemap?lat=${from[1]}&lon=${from[0]}` }],
      };
    });
  }

  const transitNames = { subwaytransfer: "Переход в метро", walk: "Пешком", pathwaytransfer: "Переход", transfer: "Пересадка", bus: "Автобус", tram: "Трамвай", trolley: "Троллейбус", trolleybus: "Троллейбус", subway: "Метро" };
  function transitTime(value) {
    if (typeof value !== "string" || !/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:?\d\d)?$/.test(value)) return null;
    // The city wrapper returns its local Petersburg timestamps without an
    // offset. Interpret those in the same zone as its requested startTime,
    // independently of the phone's own timezone.
    const timestamp = Date.parse(/(?:Z|[+-]\d\d:?\d\d)$/.test(value) ? value : `${value}+03:00`);
    return Number.isFinite(timestamp) ? timestamp : null;
  }
  function normalizeTrip(route) {
    if (!number(route?.sumTime) || !number(route.sumDistance) || !Array.isArray(route.stages) || !route.stages.length) throw new Error("Сервис вернул некорректную поездку");
    let points = 0;
    const legs = route.stages.map(stage => {
      if (!number(stage?.time) || !number(stage.distance) || !Array.isArray(stage.path)) throw new Error("Сервис вернул некорректный участок поездки");
      points += stage.path.length;
      if (points > MAX_POINTS) throw new Error("Маршрут слишком большой");
      // These coordinates are already owned by the normalized trip.
      // StopSpurs only removes points from the validated path.
      const geometry = line(stage.path.map(point => [point?.longitude, point?.latitude]), false);
      const stops = (Array.isArray(stage.stops) ? stage.stops : []).slice(0, 500).filter(Boolean).map(stop => ({
        id: stop.stopID == null ? "" : String(stop.stopID).slice(0, 64),
        name: String(stop.stopName || "Остановка").slice(0, 200), coordinates: [stop.stopLongitude, stop.stopLatitude],
      })).filter(stop => coordinate(stop.coordinates));
      const mode = ["walk", "pathwaytransfer", "transfer", "subwaytransfer"].includes(stage.type) ? "walk" : "transit";
      const type = canonicalTransport(String(stage.type || "transit"));
      if (mode === "transit" && ["bus", "tram", "trolley"].includes(type)) {
        geometry.coordinates = root.SloiStopSpurs.clean(geometry.coordinates, stops.slice(1, -1).map(stop => stop.coordinates));
      }
      const routeNumber = stage.routeNumber == null ? "" : String(stage.routeNumber).slice(0, 40);
      const routeId = ["string", "number"].includes(typeof stage.routeID) ? String(stage.routeID).slice(0, 64) : "";
      return { mode, type, routeNumber, routeId, distance: stage.distance, duration: stage.time,
        ...(number(stage.waitTime) && stage.waitTime > 0 && stage.waitTime <= route.sumTime
          ? { waitAfter: stage.waitTime } : {}),
        geometry, stops, label: `${transitNames[canonicalTransport(stage.type)] || "Транспорт"}${routeNumber ? ` ${routeNumber}` : ""}` };
    });
    const vehicleLegs = legs.filter(leg => leg.mode === "transit").length;
    const reportedTransfers = Number.isInteger(route.numTransfers) && route.numTransfers >= 0 ? route.numTransfers : 0;
    const transfers = Math.max(Math.max(0, vehicleLegs - 1), reportedTransfers);
    // This API has no documented interlining/stay-on-vehicle marker. Separate
    // vehicle stages therefore count as separate boardings, even with equal
    // route numbers; claiming a direct journey would otherwise be unsafe.
    const departureTime = transitTime(route.startTime), endTime = transitTime(route.endTime);
    const arrivalTime = departureTime !== null && endTime !== null && endTime >= departureTime ? endTime : null;
    return { provider: "spb-transit", mode: "transit", distance: route.sumDistance, duration: route.sumTime,
      walkingDistance: legs.reduce((sum, leg) => sum + (leg.mode === "walk" ? leg.distance : 0), 0),
      geometry: { type: "MultiLineString", coordinates: legs.map(leg => leg.geometry.coordinates) }, legs,
      transfers, departureTime, arrivalTime,
      attribution: [{ title: "Транспорт Санкт-Петербурга", url: "https://transport.orgp.spb.ru/" }],
    };
  }

  // The portal includes waits AFTER stages in sumTime, but starts its clock
  // when the passenger should leave home. Leaving at requestedAt instead
  // puts that extra time at the first boarding, after walking to the stop.
  function boardingSchedule(route, requestedAt) {
    const start = route.departureTime;
    const delay = (start - requestedAt) / 1000;
    const initial = number(start) && number(delay) && delay < 86400 ? delay : null;
    if (initial === null && !route.legs.some(leg => leg.waitAfter)) return route;
    const accounted = route.legs.reduce((sum, leg) => sum + leg.duration + (leg.waitAfter || 0), 0);
    const complete = Math.abs(accounted - route.duration) <= 1;
    let elapsed = 0, wait = initial, total = 0;
    const legs = route.legs.map(leg => {
      let result = leg;
      if (leg.mode === "transit") {
        result = { ...leg };
        if (number(wait)) {
          result.waitSeconds = wait;
          total += wait;
        }
        if (initial !== null && complete) result.boardingTime = start + Math.round(elapsed * 1000);
        wait = complete && initial !== null ? 0 : null;
      }
      elapsed += leg.duration + (leg.waitAfter || 0);
      if (leg.waitAfter) wait = (wait || 0) + leg.waitAfter;
      return result;
    });
    return { ...route, legs, duration: route.duration + (initial || 0),
      waitSeconds: complete && initial !== null ? total : null };
  }

  function ordered(routes, sort) {
    if (!["duration", "walk", "transfers"].includes(sort)) return routes.slice();
    const metric = sort === "walk" ? "walkingDistance" : sort;
    return routes.slice().sort((a, b) => a[metric] - b[metric] || a.duration - b.duration
      || a.transfers - b.transfers || a.walkingDistance - b.walkingDistance);
  }

  function normalizeTransit(payload, { directOnly = false, transportTypes: requestedTypes } = {}) {
    const allowedTypes = transportTypes(requestedTypes);
    const allTypes = allowedTypes.length === TRANSPORT_TYPES.length;
    const routes = [];
    let invalid = null, accepted = 0;
    if (payload?.success !== true || !Array.isArray(payload.result)) {
      throw new Error("Городской портал не вернул расписание. Повторите попытку.");
    }
    for (const item of payload.result) {
      let route;
      try { route = normalizeTrip(item); }
      catch (error) { invalid ??= error; continue; }
      accepted++;
      const rides = route.legs.filter(leg => leg.mode === "transit");
      if (!rides.length || (directOnly && route.transfers > 0)) continue;
      if (!allTypes && !rides.every(leg => allowedTypes.includes(leg.type))) continue;
      routes.push(route);
    }
    if (routes.length) return routes;
    if (!accepted && invalid) throw invalid;
    let message = "На это время поездка общественным транспортом не найдена";
    if (accepted && !allTypes) message = `Среди вариантов сервиса нет поездки с выбранными видами транспорта${directOnly ? " без пересадок" : ""}`;
    else if (accepted && directOnly) message = "Среди вариантов сервиса нет маршрута без пересадок";
    throw Object.assign(new Error(message), { name: "NoJourneyError" });
  }

  function metroGeometryForResponse(signal) {
    // Departures in one batch often use the same section of rail. Share
    // that exact calculation within the response, keeping route geometries
    // independent and allowing subsequent responses to retry a failed read.
    const paths = new Map();
    return async leg => {
      check(signal);
      const coordinates = leg.geometry.coordinates;
      const stops = leg.stops.map(stop => stop.coordinates);
      const key = JSON.stringify([leg.routeId, leg.routeNumber, leg.distance, coordinates, stops]);
      const previous = paths.get(key);
      if (previous) {
        const geometry = await previous;
        check(signal);
        return geometry && { ...geometry, coordinates: geometry.coordinates.map(point => [...point]) };
      }
      const calculation = root.SloiMetro.journeyGeometry({ lineId: leg.routeId, routeNumber: leg.routeNumber, coordinates,
        stops, distance: leg.distance, signal });
      paths.set(key, calculation);
      return calculation;
    };
  }

  async function detailMetroGeometry(route, signal, geometryForLeg) {
    if (typeof root.SloiMetro?.journeyGeometry !== "function") return route;
    const metroLegs = route.legs.filter(leg => leg.type === "subway");
    if (!metroLegs.length || metroLegs.length > 12) return route;
    const details = await Promise.all(metroLegs.map(async leg => {
      try {
        return await geometryForLeg(leg);
      } catch (error) {
        check(signal);
        if (error?.name === "AbortError") throw error;
        // Geometry from the planner remains usable when the local supplement
        // is missing or damaged.
        return null;
      }
    }));
    check(signal);
    const byLeg = new Map(metroLegs.map((leg, i) => [leg, details[i]]));
    let points = route.legs.reduce((count, leg) => count + leg.geometry.coordinates.length, 0), changed = false;
    const legs = route.legs.map(leg => {
      const geometry = byLeg.get(leg);
      if (!geometry) return leg;
      const added = geometry.coordinates.length - leg.geometry.coordinates.length;
      if (points + added > MAX_POINTS) return leg;
      points += added; changed = true;
      return { ...leg, geometry };
    });
    if (!changed) return route;
    return { ...route, legs, geometry: { type: "MultiLineString", coordinates: legs.map(leg => leg.geometry.coordinates) },
      attribution: route.attribution.some(item => item.url === "https://www.openstreetmap.org/copyright")
        ? route.attribution : [...route.attribution, { title: "© OpenStreetMap contributors", url: "https://www.openstreetmap.org/copyright" }] };
  }

  function detailMetroJourneys(routes, signal) {
    const geometryForLeg = metroGeometryForResponse(signal);
    return Promise.all(routes.map(route => detailMetroGeometry(route, signal, geometryForLeg)));
  }

  function petersburgTime(date = new Date()) {
    const parts = new Intl.DateTimeFormat("sv-SE", { timeZone: "Europe/Moscow", year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23" }).formatToParts(date);
    const field = type => parts.find(part => part.type === type).value;
    return `${field("year")}-${field("month")}-${field("day")}T${field("hour")}:${field("minute")}:${field("second")}+03:00`;
  }

  function departureInfo(value, now = new Date()) {
    const current = petersburgTime(now);
    if (value == null || value === "") return { startTime: current, tomorrow: false };
    if (typeof value !== "string" || !/^(?:[01]\d|2[0-3]):[0-5]\d$/.test(value)) throw new Error("Укажите время отправления в формате ЧЧ:ММ");
    const minute = current.slice(11, 16);
    if (value === minute) return { startTime: current, tomorrow: false };
    const tomorrow = value < minute;
    const date = tomorrow ? petersburgTime(new Date(now.getTime() + 86400000)) : current;
    return { startTime: date.slice(0, 11) + value + ":00+03:00", tomorrow };
  }

  // Both sources use the same cancellable pedestrian graph. Run them in
  // sequence and never combine journeys from different package editions.
  async function localTransitPlan(input, networkError, partial) {
    const { signal, preferences: { transportTypes: types } } = input;
    const graph = root.SloiLocalRouting?.revision, catalog = root.SloiTransitCatalog?.revision;
    const surface = types.some(type => type !== "subway");
    const sources = [];
    if (types.includes("subway") && root.SloiOfflineMetro) sources.push(root.SloiOfflineMetro);
    if (surface && root.SloiTransitCatalog?.available() && root.SloiOfflineTransit) sources.push(root.SloiOfflineTransit);
    // Start the shared local file read while metro access paths are checked.
    // Pedestrian requests themselves must remain sequential.
    if (sources.length > 1) root.SloiTransitCatalog.index?.(signal).catch(() => {});
    const results = [];
    let failure;
    for (const source of sources) {
      check(signal);
      try { results.push(...await source.plan(input)); }
      catch (error) {
        if (error.name === "AbortError") throw error;
        failure = error;
      }
      check(signal);
      if (catalog !== root.SloiTransitCatalog?.revision || graph !== root.SloiLocalRouting?.revision) {
        throw new Error("Пакет изменился. Постройте маршрут ещё раз");
      }
    }
    if (results.length) {
      if (failure) partial?.();
      // Without a timetable, saving a minute is a poor reason to send
      // someone through a transfer. This affects the default order only.
      const cost = r => r.duration + (r.transfers || 0) * 300;
      return results.sort((a, b) => cost(a) - cost(b) || a.walkingDistance - b.walkingDistance);
    }
    if (networkError || failure) throw networkError || failure;
    if (surface && !root.SloiTransitCatalog?.available()) {
      throw new Error("Для расчёта поездки нужен интернет или пакет наземного транспорта");
    }
    throw new Error(graph ? "По схеме метро подходящая поездка не найдена"
      : "Выберите станции метро или скачайте пакет города для пеших подходов");
  }

  function reuse(kind, input, load) {
    return root.SloiJourneyCache ? root.SloiJourneyCache.run(kind, input, load) : load();
  }

  async function offlinePlan(input, networkError) {
    try { return await reuse("local", input, partial => localTransitPlan(input, networkError, partial)); }
    catch (error) {
      check(input.signal);
      if (error.name === "AbortError") throw error;
      // A previous path can still be useful without GTFS or connectivity.
      // Never report an old departure or override an empty timetable.
      const saved = await root.SloiJourneyCache?.offlinePath(input);
      if (saved) return saved;
      throw error;
    }
  }

  async function transitPlan(input) {
    const { signal, preferences } = input;
    if (preferences.localOnly || root.navigator?.onLine === false) return offlinePlan(input);
    if (preferences.departureTime) departureInfo(preferences.departureTime);
    try { return await scheduledPlan(input); }
    catch (error) {
      check(signal);
      // An empty timetable is different from a network outage. Never imply
      // that a night service exists solely because the line is on the map.
      if (error.name === "NoJourneyError" || error.name === "AbortError") throw error;
      return offlinePlan(input, error);
    }
  }

  async function scheduledPlan(input) {
    const { from, to, signal, preferences, offerAlternatives } = input;
    const startTime = departureInfo(preferences?.departureTime).startTime;
    const requestedAt = Date.parse(startTime);
    const allowed = transportTypes(preferences?.transportTypes);
    const surface = allowed.filter(type => type !== "subway");
    const mixed = surface.length > 0 && allowed.includes("subway");
    // The city ranks each combination independently. Even a represented
    // mode can have additional trips when requested separately.
    const asked = new Set();
    async function request(types, taskSignal = signal) {
      check(taskSignal);
      const key = types.join(",");
      const timeout = asked.size ? 9000 : 20000;
      asked.add(key);
      try {
        const trips = await reuse("schedule", { ...input, signal: taskSignal,
          preferences: { ...preferences, transportTypes: types },
          departureSlot: preferences.departureTime ? startTime.slice(0, 16) : "" },
          () => fetchTrips(types, taskSignal, timeout));
        // Never write the relative wait back to the cached timetable.
        return trips.map(trip => boardingSchedule(trip, requestedAt));
      } catch (error) {
        if (taskSignal?.aborted) asked.delete(key);
        throw error;
      }
    }
    async function fetchTrips(types, signal, timeout) {
      if (root.navigator?.onLine === false) throw new Error("Нет соединения с городским порталом");
      const url = new URL("https://transport.orgp.spb.ru/transit-api-otp/routes");
      url.search = new URLSearchParams({ fromLat: from[1], fromLon: from[0], toLat: to[1], toLon: to[0],
        transports: types.join(","), startTime }).toString();
      const payload = await readJson(url.href, signal, timeout);
      const routes = normalizeTransit(payload, { ...preferences, transportTypes: types });
      return detailMetroJourneys(routes, signal);
    }

    const basic = ["tram", "trolley", "bus", "subway"].filter(type => allowed.includes(type)).map(type => [type]);
    let stopped = false, failures = 0, partial = false;
    async function collect(subsets, { signal: taskSignal = signal, onBatch, onError } = {}) {
      check(taskSignal);
      const queue = subsets.filter(types => !asked.has(types.join(",")));
      const results = [];
      async function worker() {
        while (queue.length && !stopped) {
          check(taskSignal);
          const types = queue.shift();
          let trips;
          try { trips = await request(types, taskSignal); }
          catch (error) {
            check(taskSignal);
            if (error.name === "AbortError") throw error;
            if (error.name === "NoJourneyError") { failures = 0; continue; }
            partial = true;
            onError?.();
            if (++failures >= 2 || error.status === 429 || root.navigator?.onLine === false) stopped = true;
            continue;
          }
          check(taskSignal);
          failures = 0;
          results.push(...trips);
          await onBatch?.(trips);
        }
      }
      await Promise.all([worker(), worker()]);
      check(taskSignal);
      return results;
    }
    let routes;
    try { routes = await request(allowed); }
    catch (error) {
      if (error.name !== "NoJourneyError" || allowed.length === 1) throw error;
      if (preferences.directOnly && mixed) {
        try { routes = await request(surface); }
        catch (extra) { if (extra.name !== "NoJourneyError") throw extra; }
      }
      // A mixed response may have contained only transfers or walking.
      if (!routes && offerAlternatives) routes = await collect(basic);
      if (!routes?.length) {
        if (partial) throw new Error("Не удалось проверить все виды транспорта. Повторите попытку.");
        throw error;
      }
    }
    if (offerAlternatives && allowed.length > 1) {
      const usesMetro = route => route.legs.some(leg => leg.type === "subway");
      if (mixed && surface.length > 1 && routes.every(usesMetro)) basic.unshift(surface);
      // Only an explicit request for the complete list asks for the remaining
      // pairs/triples. Four supported modes give at most 15 non-empty subsets.
      const combinations = [];
      for (let mask = 1; mask < (1 << allowed.length) - 1; mask++) {
        const types = allowed.filter((_, i) => mask & (1 << i));
        if (types.length > 1) combinations.push(types);
      }
      combinations.sort((a, b) => a.length - b.length);
      offerAlternatives((onBatch, { all = false, onError, signal: taskSignal = signal } = {}) => {
        if (partial) onError?.();
        return collect(all ? combinations : basic, { signal: taskSignal, onBatch, onError });
      });
    }
    return routes;
  }

  async function plan(request) {
    if (!request || !coordinate(request.from) || !coordinate(request.to)) throw new Error("Выберите начало и конец маршрута");
    check(request.signal);
    const provider = [...providers.values()].find(item => item.modes.includes(request.mode));
    if (!provider) throw new Error("Этот способ передвижения недоступен");
    const preferences = { directOnly: request.mode === "transit" && request.preferences?.directOnly === true };
    if (request.mode === "transit") {
      preferences.transportTypes = transportTypes(request.preferences?.transportTypes);
      preferences.localOnly = request.preferences?.localOnly === true;
      if (preferences.localOnly && !provider.preferences.includes("localOnly")) throw new Error("Источник маршрутов недоступен без сети");
    }
    if (request.mode === "transit" && request.preferences?.departureTime != null) {
      if (!provider.preferences.includes("departureTime")) throw new Error("Источник маршрутов не поддерживает выбор времени");
      preferences.departureTime = request.preferences.departureTime;
    }
    if (preferences.directOnly && !provider.preferences?.includes("directOnly")) throw new Error("Источник маршрутов не поддерживает поездки без пересадок");
    if (request.mode === "transit" && preferences.transportTypes.length !== TRANSPORT_TYPES.length && !provider.preferences?.includes("transportTypes")) throw new Error("Источник маршрутов не поддерживает выбор вида транспорта");
    const result = await provider.plan({ ...request, preferences, from: [...request.from], to: [...request.to] });
    check(request.signal);
    if (!Array.isArray(result) || !result.length) throw new Error("Маршрут не найден");
    return result;
  }

  registerProvider({ id: "osrm", modes: ["walk", "bicycle"],
    plan(input) {
      const local = root.navigator?.onLine === false && root.SloiLocalRouting?.reachable?.(input);
      return reuse(local ? "local" : "road", input,
        () => root.SloiLocalRouting ? root.SloiLocalRouting.plan(input, roadPlan) : roadPlan(input));
    } });
  registerProvider({ id: "spb-transit", modes: ["transit"], preferences: ["directOnly", "transportTypes", "departureTime", "localOnly"], plan: transitPlan });
  root.SloiRouting = Object.freeze({ plan, ordered, registerProvider, listProviders: () => [...providers.values()].map(({ id, modes }) => ({ id, modes: [...modes] })), normalizeTransit, petersburgTime, departureInfo, detailMetroJourneys });
})(typeof window !== "undefined" ? window : globalThis);
