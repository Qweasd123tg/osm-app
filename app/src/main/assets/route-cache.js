// Dedicated worker. Keep geometry validation, serialization and IndexedDB
// off the map thread. Number searches read only the small directory.
"use strict";

const MAX_COUNT = 40;
const MAX_BYTES = 12 * 1024 * 1024;
const MAX_ROUTE = 2 * 1024 * 1024;
const MAX_AGE = 30 * 86400000;
const types = ["bus", "tram", "trolley"];
const keyOf = (type, id) => type + ":" + id;
const validId = id => typeof id === "string" && /^[\w.-]{1,128}$/u.test(id);
const validNumber = value => typeof value === "string" && /^[\p{L}\d ./-]{1,12}$/u.test(value) && !!value.trim();
const validHeader = row => row && types.includes(row.type) && validId(row.id)
  && row.key === keyOf(row.type, row.id) && validNumber(row.number)
  && Number.isSafeInteger(row.bytes) && row.bytes > 0 && row.bytes <= MAX_ROUTE
  && Number.isSafeInteger(row.savedAt) && row.savedAt <= Date.now() && Date.now() - row.savedAt < MAX_AGE;

function number(value, limit) {
  const n = typeof value === "string" && value.trim() ? Number(value) : value;
  if (!Number.isFinite(n) || Math.abs(n) > limit) throw new Error("Invalid coordinate or order");
  return n;
}

function segment(item) {
  if (typeof item.Shape !== "string") throw new Error("Missing shape");
  const points = item.Shape.split(",").map(pair => {
    const xy = pair.trim().split(/\s+/);
    if (xy.length !== 2) throw new Error("Bad shape");
    return number(xy[0], 180) + " " + number(xy[1], 85);
  });
  if (!points.some(point => point !== points[0])) throw new Error("Empty shape");
  const clean = { Order: number(item.Order, 100000), Shape: points.join(",") };
  for (const prefix of ["StartStop", "FinishStop"]) {
    const id = String(item[prefix + "Id"] ?? "");
    const name = item[prefix + "Name"];
    if (!validId(id) || typeof name !== "string" || !name.trim()) throw new Error("Invalid stop");
    clean[prefix + "Id"] = id;
    clean[prefix + "Name"] = name.trim().replace(/\s+/gu, " ").slice(0, 240);
    clean[prefix + "Longitude"] = number(item[prefix + "Longitude"], 180);
    clean[prefix + "Latitude"] = number(item[prefix + "Latitude"], 85);
  }
  return clean;
}

// Never store an unfiltered portal response or a selection (which could
// include a boarding stop, direction or other user context).
function sanitize(payload) {
  const { TransportType, Directions } = payload;
  const RouteId = String(payload.RouteId ?? "").trim(), routeNumber = String(payload.Number ?? "").trim();
  if (!types.includes(TransportType) || !validId(RouteId) || !validNumber(routeNumber)
    || !Array.isArray(Directions) || !Directions.length || Directions.length > 2) throw new Error("Invalid route");
  const seen = new Set();
  const directions = Directions.map(dir => {
    const Direction = number(dir.Direction, 2);
    if (![1, 2].includes(Direction) || seen.has(Direction) || !Array.isArray(dir.Items)
      || !dir.Items.length || dir.Items.length > 512) throw new Error("Invalid direction");
    seen.add(Direction);
    return { Direction, Items: dir.Items.map(segment) };
  });
  return { TransportType, RouteId, Number: routeNumber, Circular: payload.Circular === true, Directions: directions };
}

let connection;
function open() {
  if (connection) return connection;
  connection = new Promise((resolve, reject) => {
    const request = indexedDB.open("sloi-route-cache", 1);
    request.onupgradeneeded = () => {
      request.result.createObjectStore("routes");
      request.result.createObjectStore("directory", { keyPath: "key" });
    };
    request.onsuccess = () => {
      const db = request.result;
      db.onversionchange = () => { db.close(); connection = null; };
      resolve(db);
    };
    request.onerror = request.onblocked = () => reject(new Error("Cache unavailable"));
  });
  return connection;
}

// Keep only public stop projections while this worker is alive. The first
// lookup reads one bounded route at a time. Subsequent lookups reuse the
// projection, never the user's stop query or coordinates.
const stopIndex = new Map();
const stopRequests = new Set();
const compareNumber = new Intl.Collator("ru", { numeric: true, sensitivity: "base" });
function indexStops(row, payload) {
  const platforms = new Map();
  for (const { Direction, Items } of payload.Directions) {
    for (const item of Items) {
      for (const prefix of ["StartStop", "FinishStop"]) {
        const platform = self.SloiStopRoutes.platformOf({
          Id: item[prefix + "Id"], Name: item[prefix + "Name"], TransportType: row.type,
          Longitude: item[prefix + "Longitude"], Latitude: item[prefix + "Latitude"],
        });
        if (!platform) continue;
        const existing = platforms.get(platform.id);
        if (!existing) platforms.set(platform.id, { platform, direction: Direction });
        else if (existing.direction !== Direction) delete existing.direction;
      }
    }
  }
  stopIndex.set(row.key, { savedAt: row.savedAt, platforms });
}

function stopResult(stop, rows) {
  const platforms = new Map();
  for (const row of rows) {
    const indexed = stopIndex.get(row.key);
    if (!indexed) continue;
    for (const { platform } of indexed.platforms.values()) {
      // The directory is newest first. Prefer the most recent platform name.
      if (!platforms.has(platform.id)) platforms.set(platform.id, platform);
    }
  }
  const result = self.SloiStopRoutes.matchPlatforms(stop, platforms.values());
  if (result.kind !== "matched") return result;
  const platform = platforms.get(result.platform.id);
  const routes = [];
  for (const { key, type, number, id } of rows) {
    const item = stopIndex.get(key)?.platforms.get(platform.id);
    // A reused or moved platform ID in an older scheme must also agree
    // with the tapped point, not just with the newest route's identifier.
    if (item && self.SloiStopRoutes.matchPlatforms({ id: platform.id, coordinates: stop.coordinates },
      [item.platform]).kind === "matched") {
      routes.push({ id, type, number, ...(item.direction ? { direction: item.direction } : {}) });
    }
  }
  routes.sort((a, b) => compareNumber.compare(a.number, b.number) || a.type.localeCompare(b.type));
  return { kind: "routes", platform, routes };
}

async function run({ action, request: token, type, id, payload, savedAt, stop }) {
  if (action === "stop") {
    if (!stopRequests.has(token)) return null;
    if (!self.SloiStopRoutes) importScripts("stop-routes.js");
  }
  let entry, json;
  if (action === "save") {
    const clean = sanitize(payload);
    json = JSON.stringify(clean);
    entry = { key: keyOf(clean.TransportType, clean.RouteId), type: clean.TransportType,
      id: clean.RouteId, number: clean.Number, savedAt, bytes: new TextEncoder().encode(json).length };
    if (!validHeader(entry)) return false;
  }
  const db = await open();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(["directory", "routes"], "readwrite");
    const directory = tx.objectStore("directory"), routes = tx.objectStore("routes");
    let result = true;
    tx.oncomplete = () => resolve(result);
    tx.onabort = () => reject(tx.error);
    if (action === "clear") { directory.clear(); routes.clear(); stopIndex.clear(); return; }
    const request = directory.getAll();
    request.onsuccess = () => {
      const rows = request.result;
      if (entry) {
        const previous = rows.find(row => row.key === entry.key);
        if (previous && validHeader(previous) && previous.savedAt >= entry.savedAt) return;
        if (previous) rows.splice(rows.indexOf(previous), 1);
        rows.unshift(entry);
        stopIndex.delete(entry.key);
        directory.put(entry);
        routes.put(json, entry.key);
      }
      const keep = [];
      let bytes = 0;
      function remove(row) { directory.delete(row.key); routes.delete(row.key); stopIndex.delete(row.key); }
      for (const row of rows.sort((a, b) => b.savedAt - a.savedAt)) {
        if (!validHeader(row) || keep.length >= MAX_COUNT || bytes + row.bytes > MAX_BYTES) remove(row);
        else { bytes += row.bytes; keep.push(row); }
      }
      // Another tab can replace or clear IndexedDB while this worker is idle.
      for (const [key, index] of stopIndex) {
        if (!keep.some(row => row.key === key && row.savedAt === index.savedAt)) stopIndex.delete(key);
      }
      if (action === "list") result = keep;
      if (action !== "get" && action !== "stop") return;
      result = null;
      const queue = action === "get" ? keep.filter(row => row.key === keyOf(type, id))
        : keep.filter(row => stopIndex.get(row.key)?.savedAt !== row.savedAt);
      function next() {
        if (action === "stop" && !stopRequests.has(token)) return;
        const row = queue.shift();
        if (!row) {
          if (action === "stop") result = stopResult(stop, keep);
          return;
        }
        const read = routes.get(row.key);
        read.onsuccess = () => {
          if (action === "stop" && !stopRequests.has(token)) return;
          try {
            if (typeof read.result !== "string" || read.result.length > MAX_ROUTE) throw new Error();
            const clean = sanitize(JSON.parse(read.result));
            if (clean.TransportType !== row.type || clean.RouteId !== row.id || clean.Number !== row.number) throw new Error();
            if (action === "get") result = { payload: clean, savedAt: row.savedAt };
            else indexStops(row, clean);
          } catch (_) { remove(row); }
          next();
        };
      }
      next();
    };
  });
}

// Serialize operations, including a clear issued while a write is pending.
let pending = Promise.resolve();
self.onmessage = ({ data }) => {
  if (data.action === "cancel") { stopRequests.delete(data.request); return; }
  if (data.action === "stop") stopRequests.add(data.request);
  pending = pending.then(() => run(data)).catch(() => null).then(value => {
    stopRequests.delete(data.request);
    self.postMessage({ request: data.request, value });
  });
};
