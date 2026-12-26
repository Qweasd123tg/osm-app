(function (root) {
  "use strict";

  const endpoint = "https://transport.orgp.spb.ru/api/visary/stop";
  const nearbyMeters = 70, exactMeters = 35, directMeters = 75;
  const pageSize = 50, maxBytes = 1024 * 1024, cacheTtl = 5 * 60 * 1000;
  const types = Object.freeze({
    bus: "Автобус",
    tram: "Трамвай",
    trolley: "Троллейбус",
  });
  const collator = new Intl.Collator("ru", { numeric: true, sensitivity: "base" });
  const stopCache = new Map();
  const scheduleCache = new Map();
  const pendingData = new Map();
  const dataError = () => new Error("Портал вернул повреждённые данные остановки");
  const cancelled = () => Object.assign(new Error("Загрузка отменена"), { name: "AbortError" });
  const check = signal => { if (signal?.aborted) throw cancelled(); };
  const clean = (value, limit) => typeof value === "string"
    ? value.replace(/[\u0000-\u001f\u007f]/gu, " ").trim().replace(/\s+/gu, " ").slice(0, limit) : "";
  const knownType = value => typeof value === "string" && Object.hasOwn(types, value);

  // Keep the source text for identification and boarding restrictions.
  // The city feed also has all-caps labels and double-quoted terminal names.
  function displayName(value) {
    const original = clean(value, 240);
    let name = original.replace(/^конечная станция\s+["«]?(.+?)["»]?(\s*\(.*\))?$/iu, "$1$2");
    if (!/[а-яё]/u.test(name)) {
      name = name.replace(/[А-ЯЁ]+/gu, (word, i) => {
        if (word === "ЦПКИО") return "ЦПКиО";
        if ((word === "АЛ" || word === "БОЛ") && name[i + word.length] === ".") return word[0] + word.slice(1).toLowerCase();
        if (/^(?:УЛ|ПР|ПЛ|ПЕР|НАБ|Ш|ПРОСП|СТ|Д|КОРП|ПОС|ИМ)$/u.test(word) && name[i + word.length] === ".") {
          return i ? word.toLowerCase() : word[0] + word.slice(1).toLowerCase();
        }
        if (/^(?:И|НА|У|К|ПО|ДО|НЕТ|ВЫСАДКА|ПОСАДКА|ВЫСАДКИ|ПОСАДКИ|УГОЛ|УЛИЦА|ПЛОЩАДЬ|ПРОСПЕКТ|СТАНЦИЯ|МЕТРО)$/u.test(word) && i) {
          return word.toLowerCase();
        }
        return word.length < 4 ? word : word[0] + word.slice(1).toLowerCase();
      });
    }
    return name.replace(/(^|,\s*)(?:ст\.|станция)\s+метро\s+["«]([^"»]+)["»]?/giu,
      (_, prefix, station) => prefix + (prefix ? "метро" : "Метро") + " «" + station[0].toUpperCase() + station.slice(1) + "»")
      .replace(/"([^"]+)(?:"|$)/gu, "«$1»") || original;
  }

  // Keep boarding restrictions on the actual stop rows, not the direction tabs.
  function terminalName(value) {
    const name = displayName(value);
    return name.replace(/[\s,–—-]*\(?(?:посадки[\sи/–—-]+высадки|высадки[\sи/–—-]+посадки)\s+нет\)?$/iu, "").trim() || name;
  }

  function idOf(value) {
    const id = Number.isSafeInteger(value) ? String(value) : value;
    return typeof id === "string" && /^[1-9]\d{0,15}$/u.test(id) ? id : "";
  }

  function validPosition(position) {
    return Array.isArray(position) && position.length === 2 && position.every(Number.isFinite)
      && Math.abs(position[0]) <= 180 && Math.abs(position[1]) <= 85;
  }

  function metersPerLongitude(latitude) {
    return 111320 * Math.cos(latitude * Math.PI / 180);
  }

  function distance(left, right) {
    return Math.hypot((left[0] - right[0]) * metersPerLongitude((left[1] + right[1]) / 2),
      (left[1] - right[1]) * 111320);
  }

  function nameKey(name) {
    const abbreviations = { ул: "улица", пр: "проспект", просп: "проспект", пл: "площадь", наб: "набережная", пер: "переулок", ст: "станция" };
    return clean(name, 240).normalize("NFKC").toLowerCase().replace(/ё/gu, "е")
      .replace(/пр\s*-\s*кт/gu, "проспект").replace(/ст\s*-\s*ция/gu, "станция")
      .split(/[^\p{L}\p{N}]+/u).filter(Boolean)
      .map(word => Object.hasOwn(abbreviations, word) ? abbreviations[word] : word)
      .sort().join(" ");
  }

  function platformOf(row) {
    const id = idOf(row?.Id);
    const name = clean(row?.Name, 240);
    const coordinates = [row?.Longitude, row?.Latitude];
    if (!id || !name || !validPosition(coordinates) || !knownType(row?.TransportType)) return null;
    return { id, name, coordinates, type: row.TransportType };
  }

  async function request(path, body, signal) {
    check(signal);
    const controller = new AbortController();
    const cancel = () => controller.abort();
    signal?.addEventListener("abort", cancel, { once: true });
    const timer = setTimeout(cancel, 8000);
    try {
      const response = await root.fetch(endpoint + path, {
        method: body ? "POST" : "GET", ...(body ? { body } : {}),
        headers: { Accept: "application/json" }, credentials: "omit", redirect: "error", signal: controller.signal,
      });
      check(signal);
      if (response.status === 204) return null;
      if (!response.ok) throw new Error(`Ошибка портала (HTTP ${response.status})`);
      if (Number(response.headers.get("content-length")) > maxBytes) {
        await response.body?.cancel().catch(() => {});
        throw dataError();
      }
      const reader = response.body?.getReader();
      if (!reader) throw dataError();
      const decoder = new TextDecoder("utf-8", { fatal: true });
      let size = 0, text = "";
      try {
        while (true) {
          check(signal);
          const { value, done } = await reader.read();
          if (done) break;
          size += value.byteLength;
          if (size > maxBytes) throw dataError();
          text += decoder.decode(value, { stream: true });
        }
        check(signal);
        return JSON.parse(text + decoder.decode());
      } catch (error) {
        await reader.cancel().catch(() => {});
        check(signal);
        if (controller.signal.aborted) throw error;
        throw dataError();
      } finally { reader.releaseLock(); }
    } catch (error) {
      check(signal);
      if (controller.signal.aborted) throw new Error("Портал не ответил вовремя");
      throw error;
    } finally {
      clearTimeout(timer);
      signal?.removeEventListener("abort", cancel);
    }
  }

  // Timetable clock values use Moscow time. The portal returns 24:00:00
  // as the right boundary of the last frequency period.
  function clockSeconds(value) {
    if (typeof value !== "string" || !/^\d{2}:[0-5]\d:[0-5]\d$/u.test(value)) return null;
    const [hour, minute, second] = value.split(":").map(Number);
    const seconds = hour * 3600 + minute * 60 + second;
    return seconds <= 86400 ? seconds : null;
  }

  function moscowDate(time) {
    return new Date(time + 3 * 3600000);
  }

  const numberKey = number => clean(String(number ?? ""), 48).normalize("NFKC").toUpperCase().replace(/\s+/gu, "");

  function subscribeData(path, entry, signal) {
    return new Promise((resolve, reject) => {
      entry.readers++;
      let settled = false;
      function finish(callback, value) {
        if (settled) return;
        settled = true;
        signal?.removeEventListener("abort", cancel);
        entry.readers--;
        callback(value);
        if (!entry.readers && pendingData.get(path) === entry) {
          // Changing itinerary cards aborts the previous view and immediately
          // opens the next. Let it subscribe to the same pending stop data.
          Promise.resolve().then(() => {
            if (!entry.readers && pendingData.get(path) === entry) {
              pendingData.delete(path);
              entry.controller.abort();
            }
          });
        }
      }
      const cancel = () => finish(reject, cancelled());
      entry.promise.then(data => finish(resolve, data), error => finish(reject, error));
      signal?.addEventListener("abort", cancel, { once: true });
      if (signal?.aborted) cancel();
    });
  }

  async function stopData(path, signal) {
    check(signal);
    const stopId = idOf(path.slice(1));
    const cache = stopId ? stopCache : scheduleCache;
    const saved = cache.get(path), now = Date.now();
    if (saved && now >= saved.time && now - saved.time < cacheTtl) {
      cache.delete(path);
      cache.set(path, saved);
      return saved.data;
    }
    cache.delete(path);
    let entry = pendingData.get(path);
    if (!entry) {
      entry = { controller: new AbortController(), readers: 0 };
      pendingData.set(path, entry);
      entry.promise = request(path, null, entry.controller.signal).then(data => {
        check(entry.controller.signal);
        if (data !== null) {
          const valid = stopId ? platformOf(data)?.id === stopId && Array.isArray(data.Routes) : Array.isArray(data);
          if (!valid) throw dataError();
          // Only the current request with interested readers may update the
          // cache. A late response after cancellation cannot overwrite it.
          if (entry.readers && pendingData.get(path) === entry) {
            cache.set(path, { time: Date.now(), data });
            while (cache.size > (stopId ? 50 : 16)) cache.delete(cache.keys().next().value);
          }
        }
        return data;
      }).finally(() => {
        if (pendingData.get(path) === entry) pendingData.delete(path);
      });
    }
    const data = await subscribeData(path, entry, signal);
    check(signal);
    return data;
  }

  function plansAt(rows, matchesRoute, seconds) {
    const plans = new Map();
    for (const row of rows) {
      if (!matchesRoute(row) || typeof row.Direction !== "boolean") continue;
      const service = idOf(row.ServiceId), departure = clockSeconds(row.Departure);
      if (!service || departure === null || departure >= 86400) continue;
      const key = service + ":" + row.Direction;
      if (!plans.has(key)) plans.set(key, { service, direction: row.Direction, times: new Set(), names: new Set() });
      const plan = plans.get(key);
      plan.times.add(departure);
      plan.names.add(clean(row.ServiceName, 80).toLowerCase());
    }
    // Allow a second of rounding when an itinerary has fractional walking
    // durations. Never select a service just because the next trip is close.
    return [...plans.values()].flatMap(plan => {
      const departures = [...plan.times].filter(departure => Math.abs(departure - seconds) <= 1);
      return departures.length === 1 ? [{ ...plan, departure: departures[0] }] : [];
    });
  }

  async function selectPlan(plans, stop, boarding, matchesRoute, signal) {
    if (plans.length <= 1) return plans[0];
    const today = moscowDate(Date.now());
    if (today.toISOString().slice(0, 10) === boarding.toISOString().slice(0, 10)) {
      // Actual service IDs can differ from the ordinary weekday timetable
      // on holidays. Prefer the portal's active service where it is known.
      try {
        const data = await stopData("/" + idOf(stop.id), signal);
        const platform = platformOf(data);
        if (platform?.id === idOf(stop.id) && Array.isArray(data.Routes)
          && validPosition(stop.coordinates) && distance(stop.coordinates, platform.coordinates) <= directMeters) {
          const activeRoutes = data.Routes.filter(row => matchesRoute(row, "Id", "ShortName")
            && idOf(row.ServiceId) && typeof row.Direction === "boolean");
          if (activeRoutes.length) {
            const active = plans.filter(plan => activeRoutes.some(row =>
              idOf(row.ServiceId) === plan.service && row.Direction === plan.direction));
            return active.length === 1 ? active[0] : null;
          }
        }
      } catch (_) { check(signal); }
    }
    // No calendar is exposed by the stop endpoint. When an exact departure
    // belongs to several ordinary schedules, select the matching day class.
    const weekdays = "будние дни", weekends = "выходные дни";
    if (!plans.every(plan => plan.names.size === 1 && (plan.names.has(weekdays) || plan.names.has(weekends)))) return null;
    const day = boarding.getUTCDay();
    const expected = day === 0 || day === 6 ? weekends : weekdays;
    const matching = plans.filter(plan => plan.names.has(expected));
    return matching.length === 1 ? matching[0] : null;
  }

  async function headway(leg, signal) {
    check(signal);
    const stop = leg?.stops?.[0], stopId = idOf(stop?.id), routeId = idOf(leg?.routeId);
    const number = numberKey(leg?.routeNumber);
    if (!knownType(leg?.type) || !stopId || !routeId || !number || !Number.isFinite(leg.boardingTime)
      || root.navigator?.onLine === false) return null;
    const boarding = moscowDate(leg.boardingTime);
    if (!Number.isFinite(boarding.getTime())) return null;
    const seconds = boarding.getUTCHours() * 3600 + boarding.getUTCMinutes() * 60
      + boarding.getUTCSeconds() + boarding.getUTCMilliseconds() / 1000;
    const matchesRoute = (row, idField = "RouteId", numberField = "RouteNumber") => idOf(row?.[idField]) === routeId
      && row.TransportType === leg.type && numberKey(row[numberField]) === number;
    const query = new URLSearchParams({ stopId, routeId });
    try {
      const rows = await stopData("/plan?" + query, signal);
      check(signal);
      if (!Array.isArray(rows)) return null;
      const plan = await selectPlan(plansAt(rows, matchesRoute, seconds), stop, boarding, matchesRoute, signal);
      check(signal);
      if (!plan) return null;
      query.set("direction", String(plan.direction));
      query.set("skip", "0");
      query.set("take", "9999");
      try {
        const frequency = await stopData("/frequency?" + query, signal);
        check(signal);
        const intervals = new Set();
        for (const row of Array.isArray(frequency) ? frequency : []) {
          if (!matchesRoute(row) || idOf(row.StopId) !== stopId || idOf(row.ServiceId) !== plan.service
            || (row.Direction != null && row.Direction !== plan.direction)) continue;
          const start = clockSeconds(row.StartTime), end = clockSeconds(row.EndTime);
          if (start !== null && end !== null && plan.departure >= start && plan.departure < end
            && Number.isFinite(row.HeadwaySecs) && row.HeadwaySecs > 0 && row.HeadwaySecs <= 86400) intervals.add(row.HeadwaySecs);
        }
        if (intervals.size) return intervals.size === 1 ? [...intervals][0] : null;
      } catch (_) { check(signal); }
      // A departure gap is useful where the portal has no frequency period.
      // Use the next departure of the very same service and direction only.
      const next = Math.min(...[...plan.times].filter(departure => departure > plan.departure));
      const gap = next - plan.departure;
      return gap > 0 && gap <= 3 * 3600 ? gap : null;
    } catch (_) {
      check(signal);
      return null;
    }
  }

  function routesOf(rows) {
    const routes = new Map();
    const variants = new Map();
    for (const row of rows) {
      const id = idOf(row?.Id);
      if (!id || !knownType(row?.TransportType)) continue;
      const number = clean(row.ShortName, 48);
      if (!/^[\p{L}\p{N}][\p{L}\p{N} .-]{0,11}$/u.test(number)) continue;
      const type = row.TransportType;
      const key = `${type}:${id}`;
      if (routes.has(key)) continue;
      const label = `${type}:${number.normalize("NFKC").toUpperCase().replace(/\s+/gu, "")}`;
      const destination = clean(row.LongName, 160);
      routes.set(key, { type, number, id, label, destination });
      variants.set(label, (variants.get(label) || 0) + 1);
    }
    return [...routes.values()]
      .map(({ type, number, id, label, destination }) => ({ type, number, id, ...(destination && variants.get(label) > 1 ? { destination } : {}) }))
      .sort((a, b) => collator.compare(a.number, b.number) || a.type.localeCompare(b.type));
  }

  async function byId(id, coordinates, signal) {
    const data = await stopData("/" + id, signal);
    check(signal);
    if (!data) return { kind: "missing" };
    const platform = platformOf(data);
    if (distance(coordinates, platform.coordinates) > directMeters) return { kind: "missing" };
    return { kind: "routes", platform, routes: routesOf(data.Routes) };
  }

  async function load({ id, name, coordinates }, { signal } = {}) {
    check(signal);
    if (!validPosition(coordinates)) return { kind: "missing" };
    const officialId = idOf(id);
    if (officialId) return byId(officialId, coordinates, signal);
    const [longitude, latitude] = coordinates;
    const dx = nearbyMeters / metersPerLongitude(latitude), dy = nearbyMeters / 111320;
    const decimal = value => value.toFixed(6).replace(".", ",");
    const body = new URLSearchParams({
      skip: "0", take: String(pageSize), topLeftLat: decimal(latitude + dy), topLeftLon: decimal(longitude - dx),
      bottomRightLat: decimal(latitude - dy), bottomRightLon: decimal(longitude + dx),
    });
    const rows = await request("/all", body, signal);
    if (rows === null) return { kind: "missing" };
    if (!Array.isArray(rows) || rows.length > pageSize) throw dataError();
    const result = matchPlatforms({ name, coordinates }, rows.map(platformOf), rows.length < pageSize);
    return result.kind === "matched" ? byId(result.platform.id, coordinates, signal) : result;
  }

  // The portal and the offline directory must resolve opposite platforms in
  // exactly the same way. A direct platform ID never falls back to a namesake.
  function matchPlatforms({ id, name, coordinates }, candidates, complete = true) {
    if (!validPosition(coordinates)) return { kind: "missing" };
    const officialId = idOf(id);
    const platforms = new Map();
    for (const platform of candidates) {
      if (!platform || (officialId && officialId !== platform.id)) continue;
      // A latitude difference alone can rule out distant platforms, without
      // computing a longitude scale or a hypotenuse for each catalog row.
      const limit = officialId ? directMeters : nearbyMeters;
      if (Math.abs(coordinates[1] - platform.coordinates[1]) * 111320 > limit) continue;
      const meters = distance(coordinates, platform.coordinates);
      if (officialId) {
        if (meters <= directMeters) return { kind: "matched", platform };
      } else if (meters <= nearbyMeters) platforms.set(platform.id, { ...platform, distance: meters });
    }
    const nearby = [...platforms.values()].sort((a, b) => a.distance - b.distance || collator.compare(a.id, b.id));
    if (!nearby.length) return { kind: "missing" };
    const key = nameKey(name);
    const exact = key ? nearby.filter(platform => nameKey(platform.name) === key) : [];
    const close = exact.filter(platform => platform.distance <= exactMeters);
    if (complete && close.length === 1) return { kind: "matched", platform: close[0] };
    return { kind: "choose", platforms: exact.length ? exact : nearby };
  }

  // OSM and the timetable use different IDs. A line can replace only the
  // closest matching sign, never an entire group of opposite platforms.
  function matchedSigns(rows, routeStops) {
    const matches = [], bands = new Map();
    for (const stop of routeStops) {
      // This snapshot contains road signs. A tram island can share their
      // name even when boarding requires crossing the street.
      if (stop.properties.transportType === "tram") continue;
      const point = stop.geometry.coordinates, key = nameKey(stop.properties.name);
      if (!key) continue;
      const match = { stop, point, key, best: Infinity, second: Infinity };
      matches.push(match);
      // Index the short line, then visit the city snapshot just once. Include
      // both sides of each band boundary within the 25 m matching distance.
      for (let band = Math.floor((point[1] - .00025) * 1000); band <= (point[1] + .00025) * 1000; band++) {
        if (!bands.has(band)) bands.set(band, []);
        bands.get(band).push(match);
      }
    }
    if (!matches.length) return [];
    for (const row of rows) {
      const nearby = bands.get(Math.floor(row[3] * 1000));
      if (!nearby) continue;
      let rowKey;
      for (const match of nearby) {
        const { point, key, best } = match;
        if (Math.abs(row[3] - point[1]) > .00025 || Math.abs(row[2] - point[0]) > .0005) continue;
        const meters = distance(point, [row[2], row[3]]);
        if (meters > 25 || (rowKey ??= nameKey(row[1])) !== key) continue;
        if (meters < best) { match.second = best; match.best = meters; match.nearest = row[0]; }
        else match.second = Math.min(match.second, meters);
      }
    }
    return matches.filter(m => m.nearest && m.second - m.best > 2);
  }

  function coveredStopIds(rows, routeStops) {
    return new Set(matchedSigns(rows, routeStops).map(m => m.nearest));
  }

  function signedJourneyStops(signs, stops) {
    const rows = signs.filter(f => f.properties.kind === "bus_stop" || f.properties.kind === "stop")
      .map(f => [f, f.properties.name, ...f.geometry.coordinates]);
    return new Set(matchedSigns(rows, stops.filter(f => !f.properties.metro)).map(m => m.stop));
  }

  root.SloiStopRoutes = Object.freeze({ load, headway, types, matchPlatforms, platformOf, displayName, terminalName, coveredStopIds, signedJourneyStops });
})(typeof window !== "undefined" ? window : globalThis);
