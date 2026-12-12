(function (root) {
  "use strict";

  const key = "sloi-search-history";
  const clean = value => typeof value === "string" ? value.trim().replace(/\s+/g, " ").slice(0, 160) : "";
  const fold = value => value.toLocaleLowerCase("ru");
  const limit = 30;

  function normalize(value) {
    if (!value || !["query", "place", "transport"].includes(value.kind)) return null;
    const query = clean(value.query), title = clean(value.title) || query;
    if (!title || !query) return null;
    const entry = { kind: value.kind, query, title };
    if (value.kind === "place") {
      const { latitude, longitude } = value;
      if (![latitude, longitude].every(Number.isFinite) || Math.abs(latitude) > 85 || Math.abs(longitude) > 180) return null;
      entry.latitude = latitude; entry.longitude = longitude;
      if (["metro_station", "bus_stop"].includes(value.placeKind)) {
        entry.placeKind = value.placeKind;
        entry.placeId = clean(value.placeId);
      }
    }
    if (value.kind === "transport" && ["bus", "tram", "trolley"].includes(value.transportType)) {
      entry.transportType = value.transportType;
      if (/^\d{1,12}$/.test(value.routeId) && /^[\p{L}\p{N}][\p{L}\p{N} .-]{0,11}$/u.test(value.number || "")) {
        entry.routeId = String(value.routeId); entry.number = value.number;
        if (/^[1-9]\d{0,15}$/.test(value.stopId)) entry.stopId = String(value.stopId);
        if ([1, 2].includes(Number(value.direction))) entry.direction = Number(value.direction);
      }
    }
    return entry;
  }

  function identity(entry) {
    return entry.kind === "place" ? `place:${entry.latitude},${entry.longitude}:${fold(entry.title)}`
      : entry.routeId ? `route:${entry.transportType}:${entry.routeId}` : `${entry.kind}:${fold(entry.query)}`;
  }

  function create({ storage } = {}) {
    let entries = [];
    try {
      const raw = storage?.getItem(key);
      const parsed = typeof raw === "string" && raw.length <= 65536 ? JSON.parse(raw) : [];
      if (Array.isArray(parsed)) {
        const seen = new Set();
        for (const value of parsed.slice(0, 120)) {
          const entry = normalize(value);
          if (!entry || seen.has(identity(entry))) continue;
          seen.add(identity(entry)); entries.push(entry);
          if (entries.length === limit) break;
        }
      }
    } catch (_) { /* Corrupt or unavailable storage must not block searching. */ }
    const persist = () => { try { storage?.setItem(key, JSON.stringify(entries)); } catch (_) {} };
    return Object.freeze({
      list: () => entries.map(entry => ({ ...entry })),
      remember(value, submittedQuery) {
        const entry = normalize(value);
        if (!entry) return;
        // Choosing a result replaces its plain submitted query with the useful
        // place/transport entry rather than occupying two history rows.
        entries = [entry, ...entries.filter(old => identity(old) !== identity(entry)
          && !(entry.kind !== "query" && old.kind === "query" && [fold(entry.query), fold(clean(submittedQuery))].includes(fold(old.query))))].slice(0, limit);
        persist();
      },
      remove(value) {
        const item = normalize(value);
        if (!item) return;
        entries = entries.filter(entry => identity(entry) !== identity(item));
        persist();
      },
      clear() { entries = []; persist(); },
    });
  }

  root.SloiSearchHistory = Object.freeze({ create });
})(typeof window !== "undefined" ? window : globalThis);
