(function (root) {
  "use strict";

  const fold = value => value.toLowerCase().replace(/ё/g, "е")
    .replace(/(?:^|\s)пр[-.]?(?:т|кт)(?=$|[\s.])/gu, " проспект ")
    .replace(/(?:^|\s)ул\.(?=\s|$)/gu, " улица ")
    .replace(/[^\p{L}\p{N}]+/gu, " ").trim();
  const words = name => fold(name).split(" ");
  const abort = () => Object.assign(new Error("Поиск отменён"), { name: "AbortError" });
  const distance = (a, b) => Math.hypot((a.longitude - b.lng) * .5, a.latitude - b.lat);
  function match(item, tokens, full) {
    if (item.normal === full) return 0;
    if (item.normal.startsWith(full)) return 1;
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
          return { normal, words: normal.split(" "), place: { id, name, longitude, latitude, kind: "bus_stop", ...(index ? { stopId: id } : {}),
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
        if (result.some(other => other.kind === hit.place.kind && fold(other.name) === hit.normal
          && distance(other, { lng: hit.place.longitude, lat: hit.place.latitude }) < .00059)) continue;
        const place = { ...hit.place };
        if (place.kind === "bus_stop" && place.stopId && root.SloiStopRoutes?.displayName) {
          place.name = root.SloiStopRoutes.displayName(place.name);
          place.display_name = place.name + ", " + place.subtitle;
        }
        if (place.kind === "bus_stop" && nearby) {
          const meters = Math.round(hit.distance * 111200);
          place.subtitle = "Остановка · " + (meters < 1000 ? meters + " м" : (meters / 1000).toFixed(1).replace(".", ",") + " км") + " от центра карты";
          place.display_name = place.name + ", " + place.subtitle;
        }
        result.push(place);
        if (result.length === (prefix ? 6 : 3)) break;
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
