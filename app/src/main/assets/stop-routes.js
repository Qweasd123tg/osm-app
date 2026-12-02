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
  const cache = new Map();
  const dataError = () => new Error("Портал вернул повреждённые данные остановки");
  const cancelled = () => Object.assign(new Error("Загрузка отменена"), { name: "AbortError" });
  const check = signal => { if (signal?.aborted) throw cancelled(); };
  const clean = (value, limit) => typeof value === "string"
    ? value.replace(/[\u0000-\u001f\u007f]/gu, " ").trim().replace(/\s+/gu, " ").slice(0, limit) : "";
  const knownType = value => typeof value === "string" && Object.hasOwn(types, value);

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

  function routesOf(rows) {
    const routes = new Map();
    for (const row of rows) {
      if (!idOf(row?.Id) || !knownType(row?.TransportType)) continue;
      const number = clean(row.ShortName, 48);
      if (!/^[\p{L}\p{N}][\p{L}\p{N} .-]{0,11}$/u.test(number)) continue;
      const type = row.TransportType;
      const key = `${type}:${number.normalize("NFKC").toUpperCase().replace(/\s+/gu, "")}`;
      if (!routes.has(key)) routes.set(key, { type, number });
    }
    return [...routes.values()].sort((a, b) => collator.compare(a.number, b.number) || a.type.localeCompare(b.type));
  }

  async function byId(id, coordinates, signal) {
    const saved = cache.get(id);
    let result = saved && Date.now() - saved.time < cacheTtl ? saved.result : null;
    if (result) {
      cache.delete(id); cache.set(id, saved);
    } else {
      cache.delete(id);
      const data = await request("/" + id, null, signal);
      if (!data) return { kind: "missing" };
      const platform = platformOf(data);
      if (!platform || platform.id !== id || !Array.isArray(data.Routes)) throw dataError();
      result = { kind: "routes", platform, routes: routesOf(data.Routes) };
      cache.set(id, { time: Date.now(), result });
      while (cache.size > 50) cache.delete(cache.keys().next().value);
    }
    if (distance(coordinates, result.platform.coordinates) > directMeters) return { kind: "missing" };
    return result;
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
    const platforms = new Map();
    for (const row of rows) {
      const platform = platformOf(row);
      if (!platform) continue;
      const meters = distance(coordinates, platform.coordinates);
      if (meters <= nearbyMeters) platforms.set(platform.id, { ...platform, distance: meters });
    }
    const nearby = [...platforms.values()].sort((a, b) => a.distance - b.distance || collator.compare(a.id, b.id));
    if (!nearby.length) return { kind: "missing" };
    const key = nameKey(name);
    const exact = key ? nearby.filter(platform => nameKey(platform.name) === key) : [];
    const close = exact.filter(platform => platform.distance <= exactMeters);
    if (rows.length < pageSize && close.length === 1) return byId(close[0].id, coordinates, signal);
    return { kind: "choose", platforms: exact.length ? exact : nearby };
  }

  root.SloiStopRoutes = Object.freeze({ load, types });
})(typeof window !== "undefined" ? window : globalThis);
