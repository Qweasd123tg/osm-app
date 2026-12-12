(function (root) {
  "use strict";

  const fold = value => value.toLowerCase().replace(/ё/g, "е")
    .replace(/(?:^|[^\p{L}\p{N}])(?:пр[-.]?(?:т|кт)|пр\.|просп\.)(?=$|[^\p{L}\p{N}])/gu, " проспект ")
    .replace(/(?:^|\s)ул\.(?=\s|$)/gu, " улица ")
    .replace(/[^\p{L}\p{N}]+/gu, " ").trim();
  const words = name => fold(name).split(" ");
  const abort = () => Object.assign(new Error("Поиск отменён"), { name: "AbortError" });
  const distance = (a, b) => Math.hypot((a.longitude - b.lng) * .5, a.latitude - b.lat);
  const collator = new Intl.Collator("ru", { numeric: true });
  const shortType = { bus: "А", tram: "Т", trolley: "Тб" };
  const stopName = value => root.SloiStopRoutes?.displayName?.(value) || value;

  // Enrich only the handful of hits, without building a reverse index for
  // every platform. Opposite sides of the street often share the same name.
  function services(index, places) {
    const hits = new Map(places.filter(p => p.stopId).map(p => [p.stopId, {
      place: p, routes: new Map(), next: new Set(), types: new Set(),
    }]));
    if (!hits.size || !index) return;
    for (const route of index.routes) for (const { stops } of route.directions) {
      for (let i = 0; i < stops.length; i++) {
        const hit = hits.get(stops[i]);
        if (!hit) continue;
        hit.routes.set(route.type + ":" + route.number, route);
        hit.types.add(route.type);
        if (i + 1 < stops.length) hit.next.add(stopName(index.stops[stops[i + 1]][0]));
      }
    }
    for (const { place, routes, next, types } of hits.values()) {
      if (!routes.size) continue;
      const oneMode = types.size === 1;
      if (oneMode) place.transportType = types.values().next().value;
      const sorted = [...routes.values()].sort((a, b) => collator.compare(a.number, b.number));
      const labels = sorted.slice(0, 4).map(r => oneMode ? r.number : shortType[r.type] + " " + r.number);
      const numbers = labels.join(", ") + (sorted.length > labels.length ? " +" + (sorted.length - labels.length) : "");
      const toward = next.size === 1 ? next.values().next().value : "";
      const info = numbers + (toward && toward !== place.name ? " → " + toward : "");
      place.subtitle = [info, place.distanceLabel].filter(Boolean).join(" · ");
      place.display_name = place.name + ", " + place.subtitle;
    }
  }
  function match(item, tokens, full) {
    if (item.normal === full || item.short === full) return 0;
    if (item.normal.startsWith(full) || item.short?.startsWith(full)) return 1;
    if (!tokens.every(token => item.words.some(word => word.startsWith(token)))) return Infinity;
    return tokens.every(token => item.words.includes(token)) ? 2 : 3;
  }

  function create({ getCenter, getZoom, metro = root.SloiMetro, stops = root.SloiBusStops } = {}) {
    let metroIndex, stopIndex, stopRevision;
    async function stations(signal) {
      if (!metroIndex) {
        const items = await metro.stationIndex({ signal });
        if (signal.aborted) throw abort();
        metroIndex = items.map(station => {
          const [longitude, latitude] = station.coordinates;
          const line = station.lines.length > 1 ? "Линии " + station.lines.map(l => l.id).join(", ")
            : station.lines[0].id + " · " + station.lines[0].name;
          const subtitle = "Метро · " + line + (station.notes.length ? " · " + station.notes.join(", ") : "");
          const place = { id: station.id, name: station.name, subtitle, display_name: station.name + ", " + subtitle,
            latitude, longitude, kind: "metro_station", lines: station.lines, entrances: station.entrances };
          return { place, normal: fold(station.name), words: words([station.name, ...station.aliases].join(" ")) };
        });
      }
      return metroIndex;
    }
    async function platforms(signal) {
      const catalog = root.SloiTransitCatalog;
      const revision = catalog?.revision;
      if (!stopIndex || stopRevision !== revision) {
        const index = catalog?.available() && await catalog.index(signal);
        const items = index ? Object.entries(index.stops).map(([id, fields]) => [id, ...fields]) : await stops.catalog({ signal });
        if (signal.aborted) throw abort();
        if (revision !== catalog?.revision) throw abort();
        const updated = items.map(([id, name, longitude, latitude]) => {
          const normal = fold(name);
          const short = normal.replace(/^(?:конечная станция )?(?:ст|станция) метро /u, "").replace(/ (высадка|посадка)$/u, "");
          return { normal, short, words: normal.split(" "), place: { id, name, longitude, latitude, kind: "bus_stop", ...(index ? { stopId: id } : {}),
            subtitle: "Остановка · Санкт-Петербург", display_name: name + ", Остановка · Санкт-Петербург" } };
        });
        if (catalog?.available() && !index) return updated;
        stopIndex = updated; stopRevision = revision;
      }
      return stopIndex;
    }
    async function search(text, { signal = new AbortController().signal } = {}) {
      if (signal.aborted) throw abort();
      const query = fold(text);
      const prefix = query.match(/^(станция метро|ст м|метро|м|остановка|ост)\s+/u)?.[1] || "";
      const explicitStop = prefix.startsWith("ост");
      const explicitMetro = prefix && !explicitStop;
      const full = prefix ? query.slice(prefix.length + 1) : query;
      if (full.length < 2 || !/\p{L}/u.test(full) || /^(?:метро|остановка|станция метро)$/u.test(full)
        || /^(?:автобус|троллейбус|трамвай)\s+\d/u.test(full)) return [];
      const center = getCenter?.() || { lng: 30.31, lat: 59.94 };
      const nearby = center.lng >= 28.5 && center.lng <= 32.5 && center.lat >= 58.5 && center.lat <= 61.5;
      // A downloaded city must not displace local addresses while travelling.
      if (!prefix && !nearby && getZoom?.() >= 7) return [];
      const tokens = full.split(" ");
      const sources = [];
      if (!explicitStop && metro?.stationIndex) sources.push(stations(signal));
      if (!explicitMetro && (explicitStop || full.length >= 3) && (stops?.catalog || root.SloiTransitCatalog?.available())) sources.push(platforms(signal));
      const settled = await Promise.allSettled(sources);
      if (signal.aborted) throw abort();
      const available = settled.filter(result => result.status === "fulfilled");
      if (!available.length && settled.length) throw settled[0].reason;
      const hits = [];
      for (const { value } of available) for (const item of value) {
        const rank = match(item, tokens, full);
        if (rank === Infinity) continue;
        hits.push({ ...item, rank, distance: distance(item.place, center) });
      }
      hits.sort((a, b) => a.rank - b.rank || Number(b.place.kind === "metro_station") - Number(a.place.kind === "metro_station")
        || a.distance - b.distance || a.place.name.localeCompare(b.place.name, "ru"));
      const result = [];
      for (const hit of hits) {
        if (!hit.place.stopId && result.some(other => other.kind === hit.place.kind && fold(other.name) === hit.normal
          && distance(other, { lng: hit.place.longitude, lat: hit.place.latitude }) < .00059)) continue;
        const place = { ...hit.place };
        if (place.stopId) {
          place.name = stopName(place.name);
          place.display_name = place.name + ", " + place.subtitle;
        }
        if (place.kind === "bus_stop" && nearby) {
          const meters = Math.round(hit.distance * 111200);
          place.distanceLabel = meters < 1000 ? meters + " м" : (meters / 1000).toFixed(1).replace(".", ",") + " км";
          place.subtitle = "Остановка · " + place.distanceLabel + " от центра карты";
          place.display_name = place.name + ", " + place.subtitle;
        }
        result.push(place);
        if (result.length === (prefix ? 6 : 3)) break;
      }
      if (result.some(place => place.stopId)) {
        const index = await root.SloiTransitCatalog.index(signal);
        if (signal.aborted || stopRevision !== root.SloiTransitCatalog.revision) throw abort();
        services(index, result);
      }
      return result;
    }
    async function station(id, signal) {
      return (await stations(signal)).find(row => row.place.id === id)?.place;
    }
    return Object.freeze({ moduleId: "spb-local-transit", search, station });
  }
  // A street or house can also be the name of a stop. Explicit transport
  // requests keep their own priority, including a bare route number.
  function explicit(text) {
    const query = fold(String(text || ""));
    return /^(?:остановка|ост|метро|станция метро|ст м|м|автобус|трамвай|троллейбус)(?:\s|$)/u.test(query)
      || /^(?:маршрут )?\d{1,4}[а-яa-z]?$/u.test(query);
  }
  // A named stop or station can be resolved by the local transport module.
  // Bare street names still need address results, even if a stop matches.
  function localPlace(text) {
    return /^(?:остановка|ост|метро|станция метро|ст м|м)\s+.{2}/u.test(fold(String(text || "")));
  }
  root.SloiTransitSearch = Object.freeze({ create, explicit, localPlace });
})(typeof window !== "undefined" ? window : globalThis);
