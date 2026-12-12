(function (root) {
  "use strict";

  const base = "https://appassets.androidplatform.net/transit-pack/";
  const numericId = id => typeof id === "string" && /^[1-9]\d{0,15}$/.test(id);
  const cache = new Map(), pending = new Map();
  let version = "", revision = 0, savedAt = 0;
  const cancelled = () => Object.assign(new Error("Загрузка отменена"), { name: "AbortError" });

  function update(record) {
    const next = typeof record?.version === "string" && /^[a-z0-9-]+$/.test(record.version) ? record.version : "";
    savedAt = next && Number.isFinite(record.savedAt) ? record.savedAt : 0;
    if (next === version) return;
    version = next;
    revision++;
    for (const job of pending.values()) job.controller.abort();
    pending.clear();
    cache.clear();
  }

  function validIndex(value) {
    const { routes, stops } = value || {};
    if (!Array.isArray(routes) || !routes.length || !stops || typeof stops !== "object" || Array.isArray(stops)) return false;
    const ids = new Set();
    for (const stop of Object.values(stops)) {
      if (!Array.isArray(stop) || typeof stop[0] !== "string" || !Number.isFinite(stop[1]) || !Number.isFinite(stop[2])
        || Math.abs(stop[1]) > 180 || Math.abs(stop[2]) > 85) return false;
    }
    for (const route of routes) {
      if (!numericId(route?.id) || ids.has(route.id) || !["bus", "tram", "trolley"].includes(route.type)
        || typeof route.number !== "string" || !route.number.trim() || !Array.isArray(route.directions) || !route.directions.length) return false;
      ids.add(route.id);
      for (const direction of route.directions) {
        if (![1, 2].includes(direction?.id) || !Array.isArray(direction.stops) || direction.stops.length < 2
          || !direction.stops.every(id => typeof id === "string" && Object.hasOwn(stops, id))) return false;
      }
    }
    return true;
  }

  function validRoute(value, id) {
    return String(value?.RouteId) === id && ["bus", "tram", "trolley"].includes(value.TransportType)
      && typeof value.Number === "string" && Array.isArray(value.Directions) && value.Directions.length > 0
      && value.Directions.every(d => [1, 2].includes(d?.Direction) && Array.isArray(d.Items) && d.Items.length
        && d.Items.every(item => Number.isFinite(item?.Order) && typeof item.Shape === "string" && item.Shape.includes(",")));
  }

  async function read(key, job) {
    const { controller, epoch } = job;
    const timer = setTimeout(() => controller.abort(), 6000);
    try {
      const response = await root.fetch(base + version + "/" + key + ".json", {
        credentials: "omit", redirect: "error", cache: "no-store", signal: controller.signal,
      });
      if (!response.ok || Number(response.headers.get("content-length")) > 8 * 1024 * 1024) return null;
      const value = await response.json();
      if (epoch !== revision || controller.signal.aborted) return null;
      if (key === "index" ? !validIndex(value) : !validRoute(value, key)) return null;
      cache.set(key, value);
      // Keep the directory resident; only the most recent geometries stay decoded.
      if (cache.size > 12 + Number(cache.has("index"))) {
        for (const id of cache.keys()) if (id !== "index") { cache.delete(id); break; }
      }
      return value;
    } catch (_) {
      // An absent or corrupt local file is a miss, never a negative cache entry.
      return null;
    } finally {
      clearTimeout(timer);
      if (pending.get(key) === job) pending.delete(key);
    }
  }

  async function get(key, signal) {
    if (signal?.aborted) throw cancelled();
    if (!version || (key !== "index" && !numericId(key))) return null;
    if (cache.has(key)) {
      const value = cache.get(key);
      cache.delete(key); cache.set(key, value);
      return value;
    }
    let job = pending.get(key);
    if (!job) {
      job = { controller: new AbortController(), epoch: revision };
      pending.set(key, job);
      job.promise = read(key, job);
    }
    // A cancelled search must not cancel the same read for a journey planner.
    let abort;
    try {
      const result = signal ? await Promise.race([job.promise, new Promise((_, reject) => {
        abort = () => reject(cancelled());
        signal.addEventListener("abort", abort, { once: true });
      })]) : await job.promise;
      if (signal?.aborted) throw cancelled();
      return job.epoch === revision ? result : null;
    } finally {
      signal?.removeEventListener("abort", abort);
    }
  }

  root.SloiTransitCatalog = Object.freeze({
    update, available: () => Boolean(version), index: signal => get("index", signal),
    route: (id, signal) => get(numericId(String(id)) ? String(id) : "", signal),
    get revision() { return revision; }, get version() { return version; }, get savedAt() { return savedAt; },
  });
})(typeof window !== "undefined" ? window : globalThis);
