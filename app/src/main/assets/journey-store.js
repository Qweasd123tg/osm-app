(function (root) {
  "use strict";

  const MAX_ENTRY = 2 * 1024 * 1024, MAX_BYTES = 6 * MAX_ENTRY, MAX_COUNT = 32;
  const MAX_AGE = 7 * 86400000;
  const validKey = key => typeof key === "string" && key.length > 0 && key.length <= 2048;
  const fresh = (row, now) => Number.isSafeInteger(row?.savedAt) && Number.isSafeInteger(row.expiresAt)
    && row.savedAt <= now && now < row.expiresAt && row.expiresAt - row.savedAt <= MAX_AGE;
  function validRoutes(routes) {
    if (!Array.isArray(routes) || !routes.length) return false;
    for (const route of routes) if (!route || Object.getPrototypeOf(route) !== Object.prototype) return false;
    return true;
  }

  // Load this same asset lazily as a worker. Geometry serialization, parsing
  // and UTF-8 size accounting stay off the map thread.
  if (typeof window !== "undefined") {
    const url = root.document?.currentScript?.src || "journey-store.js";
    let worker, idle, sequence = 0;
    const waiting = new Map();
    function stop() {
      clearTimeout(idle);
      worker?.terminate();
      worker = null;
      for (const finish of waiting.values()) finish(null);
    }
    function call(action, key, value) {
      return new Promise(resolve => {
        clearTimeout(idle);
        const id = ++sequence;
        const timer = setTimeout(stop, 3000);
        const finish = result => {
          clearTimeout(timer);
          waiting.delete(id);
          resolve(result);
          if (worker && !waiting.size) idle = setTimeout(stop, 30000);
        };
        waiting.set(id, finish);
        try {
          if (!worker) {
            worker = new Worker(url);
            worker.onmessage = ({ data }) => waiting.get(data.id)?.(data.result);
            worker.onerror = worker.onmessageerror = stop;
          }
          worker.postMessage({ id, action, key, value });
        } catch (_) { finish(null); }
      });
    }
    root.SloiJourneyStore = Object.freeze({
      async get(key) { return validKey(key) ? call("get", key) : null; },
      async remove(key, before) { return validKey(key) && await call("remove", key, before) === true; },
      async put(key, value) {
        if (!validKey(key) || !fresh(value, Date.now())) return false;
        const { routes, savedAt, expiresAt } = value;
        return await call("put", key, { routes, savedAt, expiresAt }) === true;
      },
      async count() { return await call("count") ?? 0; },
      async clear() { return await call("clear") === true; },
    });
    return;
  }

  let connection;
  function open() {
    if (connection) return connection;
    connection = new Promise((resolve, reject) => {
      const request = indexedDB.open("sloi-journey-store", 1);
      let expired = false;
      const fail = () => { expired = true; clearTimeout(timer); reject(); };
      const timer = setTimeout(fail, 900);
      request.onerror = request.onblocked = fail;
      request.onupgradeneeded = () => {
        request.result.createObjectStore("directory", { keyPath: "key" });
        request.result.createObjectStore("journeys");
      };
      request.onsuccess = () => {
        clearTimeout(timer);
        const db = request.result;
        if (expired) { db.close(); return; }
        db.onversionchange = db.onclose = () => { db.close(); connection = null; };
        resolve(db);
      };
    }).catch(error => { connection = null; throw error; });
    return connection;
  }

  const validRow = row => validKey(row?.key) && fresh(row, Date.now())
    && Number.isInteger(row.bytes) && row.bytes > 0 && row.bytes <= MAX_ENTRY;

  async function run({ action, key, value }) {
    let bytes;
    if (action === "put") {
      const { routes, savedAt, expiresAt } = value;
      if (!validRoutes(routes)) return false;
      const serialized = JSON.stringify({ routes, savedAt, expiresAt });
      // The UTF-8 byte length cannot be smaller than the UTF-16 length.
      // Reject oversized entries before allocating their encoded buffer.
      if (serialized.length > MAX_ENTRY) return false;
      bytes = new TextEncoder().encode(serialized);
      if (bytes.length > MAX_ENTRY || !fresh(value, Date.now())) return false;
    }
    const db = await open();
    return new Promise((resolve, reject) => {
      // Serialize writes, eviction and deletion of corrupt entries in a
      // single transaction, including when two tabs share the same cache.
      const tx = db.transaction(["directory", "journeys"], "readwrite");
      const directory = tx.objectStore("directory"), journeys = tx.objectStore("journeys");
      let result = null;
      tx.oncomplete = () => resolve(result);
      tx.onabort = () => reject(tx.error);
      const remove = id => { directory.delete(id); journeys.delete(id); };
      if (action === "clear") {
        directory.clear(); journeys.clear(); result = true;
      } else if (action === "remove") {
        const entry = directory.get(key);
        entry.onsuccess = () => {
          if (entry.result?.savedAt <= value) remove(key);
          result = true;
        };
      } else if (action === "get") {
        const entry = directory.get(key);
        entry.onsuccess = () => {
          const row = entry.result;
          if (!row) return;
          if (!validRow(row)) { remove(key); return; }
          const read = journeys.get(key);
          read.onsuccess = () => {
            const data = read.result;
            if (data instanceof Uint8Array && data.length === row.bytes) {
              try {
                const item = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(data));
                if (item.savedAt === row.savedAt && item.expiresAt === row.expiresAt
                    && fresh(item, Date.now()) && validRoutes(item.routes)) { result = item; return; }
              } catch (_) { /* Drop only this damaged entry. */ }
            }
            remove(key);
          };
        };
      } else {
        // Only the small directory is scanned, never other journeys' geometry.
        const list = directory.getAll();
        list.onsuccess = () => {
          const rows = list.result;
          if (bytes) {
            const old = rows.findIndex(row => row.key === key);
            if (old >= 0 && validRow(rows[old]) && rows[old].savedAt > value.savedAt) { result = false; return; }
            if (old >= 0) rows.splice(old, 1);
            rows.unshift({ key, savedAt: value.savedAt, expiresAt: value.expiresAt, bytes: bytes.length });
            directory.put(rows[0]); journeys.put(bytes, key);
          }
          let count = 0, size = 0;
          for (const row of rows.sort((a, b) => b.savedAt - a.savedAt)) {
            if (!validRow(row) || count >= MAX_COUNT || size + row.bytes > MAX_BYTES) remove(row.key);
            else { count++; size += row.bytes; if (row.key === key) result = true; }
          }
          if (!bytes) result = count;
        };
      }
    });
  }

  root.onmessage = async ({ data }) => {
    let result = null;
    try { result = await run(data); } catch (_) { /* Caching must never prevent planning. */ }
    root.postMessage({ id: data.id, result });
  };
})(globalThis);
