(function (root) {
  "use strict";

  const clean = (value) => String(value || "").trim().replace(/\s+/g, " ").slice(0, 160);
  const abortError = () => Object.assign(new Error("Поиск отменён"), { name: "AbortError" });
  const check = (signal) => { if (signal?.aborted) throw abortError(); };

  const words = text => text.toLowerCase().replace(/ё/g, "е").match(/[\p{L}\p{N}]+/gu) || [];
  function normalizePhoton(payload, query = "") {
    if (!payload || !Array.isArray(payload.features)) throw new Error("Поиск вернул повреждённые данные");
    const places = [], seen = new Set(), slots = [], addresses = [], stops = [];
    const tokens = root.SloiTransitSearch?.explicit(query) ? [] : words(query.toLowerCase()
      .replace(/(^|\s)пр-к?т(?=[.,\s]|$)/gu, " проспект ")
      .replace(/(^|[\s,])(?:д|дом)\.?\s*(?=\d)/gu, " "));
    for (const feature of payload.features) {
      const coordinates = feature?.geometry?.coordinates, p = feature?.properties;
      if (feature?.geometry?.type !== "Point" || !Array.isArray(coordinates) || coordinates.length !== 2 || !p) continue;
      const [longitude, latitude] = coordinates;
      if (![longitude, latitude].every((n) => typeof n === "number" && Number.isFinite(n)) || Math.abs(longitude) > 180 || Math.abs(latitude) > 85) continue;
      const field = (key) => typeof p[key] === "string" ? p[key].trim() : "";
      const address = `${field("street")}${field("housenumber") ? " " + field("housenumber") : ""}`.trim();
      const name = field("name") || address || field("city");
      if (!name) continue;
      const display_name = [...new Set([name, address, ...["district", "city", "state", "country"].map(field)].filter(Boolean))].join(", ");
      const identity = `${display_name}|${longitude}|${latitude}`;
      if (seen.has(identity)) continue;
      const place = { name, display_name, latitude, longitude };
      seen.add(identity); places.push(place);
      // Only exchange matching addresses and stops. Keep every other Photon rank intact.
      if (tokens.length) {
        const key = field("osm_key"), value = field("osm_value"), type = field("type");
        if (key === "public_transport" || /^(bus_stop|tram_stop|halt|station|subway_entrance|bus_station|platform)$/.test(value)) {
          slots.push(places.length - 1); stops.push(place);
        } else if (type === "street" || type === "house" || (!type && (key === "highway" || (!field("name") && address)))) {
          const parts = words(display_name);
          if (tokens.every(token => parts.some(part => /^\d+$/.test(token) ? part === token : part.startsWith(token)))) {
            slots.push(places.length - 1); addresses.push(place);
          }
        }
      }
      if (places.length === 6) break;
    }
    const ranked = addresses.concat(stops);
    slots.forEach((slot, i) => { places[slot] = ranked[i]; });
    return places;
  }

  async function webPlaces(query, { signal, center, zoom } = {}) {
    check(signal);
    const url = new URL("https://photon.komoot.io/api/");
    url.search = new URLSearchParams({ q: clean(query), limit: "6" }).toString();
    if (Array.isArray(center) && center.length === 2 && center.every(Number.isFinite) && Math.abs(center[0]) <= 180 && Math.abs(center[1]) <= 85) {
      url.searchParams.set("lon", center[0]); url.searchParams.set("lat", center[1]);
      // Photon requires an integer and uses 0..18 for its location bias.
      const biasZoom = Math.round(Math.max(0, Math.min(18, typeof zoom === "number" && Number.isFinite(zoom) ? zoom : 12)));
      url.searchParams.set("zoom", biasZoom);
    }
    const controller = new AbortController(), cancel = () => controller.abort();
    signal?.addEventListener("abort", cancel, { once: true });
    const timer = setTimeout(cancel, 8000);
    try {
      const response = await root.fetch(url.href, { signal: controller.signal, credentials: "omit", redirect: "error", headers: { Accept: "application/json", "Accept-Language": "ru,en;q=0.7" } });
      if (!response.ok) throw new Error(response.status === 429 ? "Поиск занят. Повторите чуть позже." : `Поиск недоступен: HTTP ${response.status}`);
      if (Number(response.headers.get("content-length")) > 512 * 1024) throw new Error("Ответ поиска слишком большой");
      const reader = response.body?.getReader();
      if (!reader) throw new Error("Поток поиска недоступен");
      const decoder = new TextDecoder(); let length = 0, text = "";
      try {
        while (true) {
          check(signal); const part = await reader.read(); if (part.done) break;
          length += part.value.byteLength;
          if (length > 512 * 1024) throw new Error("Ответ поиска слишком большой");
          text += decoder.decode(part.value, { stream: true });
        }
        text += decoder.decode();
      } catch (error) { await reader.cancel().catch(() => {}); throw error; }
      finally { reader.releaseLock(); }
      check(signal);
      return normalizePhoton(JSON.parse(text), clean(query));
    } finally { clearTimeout(timer); signal?.removeEventListener("abort", cancel); }
  }

  // Replacing a pressed DOM button, even with an identical one, cancels its
  // click in WebView. Buffer only the latest update for the current query.
  function holdResults(list, render) {
    const events = new AbortController(), { signal } = events;
    let pressed = null;
    function reset() {
      clearTimeout(pressed?.timer);
      pressed = null;
    }
    function release() {
      const latest = pressed?.latest;
      reset();
      if (latest) render(latest);
    }
    list.addEventListener("pointerdown", event => {
      if (!event.isPrimary || event.button !== 0 || !event.target.closest("button")) return;
      pressed = { pointer: event.pointerId, latest: pressed?.latest };
    }, { signal });
    list.addEventListener("click", release, { signal });
    root.addEventListener("pointercancel", event => {
      if (pressed?.pointer === event.pointerId) release();
    }, { capture: true, signal });
    root.addEventListener("pointerup", event => {
      const held = pressed;
      if (held?.pointer !== event.pointerId) return;
      // Touch compatibility clicks may follow pointerup later. A drag away
      // from the list must also eventually release the buffered results.
      held.timer = setTimeout(() => { if (held === pressed) release(); }, 350);
    }, { capture: true, signal });
    root.addEventListener("blur", release, { signal });
    return {
      defer(value) {
        if (!pressed) return false;
        pressed.latest = value;
        return true;
      },
      latest: () => pressed?.latest,
      reset,
      dispose() { reset(); events.abort(); },
    };
  }

  // Only completed geocoder hits cross UI boundaries. A source change
  // replaces the map so a late reply cannot repopulate the new catalogue.
  function createPlaceCache(sourceKey = () => "") {
    let version, entries;
    return () => {
      const next = JSON.stringify([root.navigator?.onLine, sourceKey()]);
      if (next !== version) { entries?.clear(); version = next; entries = new Map(); }
      return entries;
    };
  }

  const valid = entry => entry && Date.now() - entry.at < 5 * 60 * 1000;
  function remember(cache, key, value) {
    cache.delete(key); cache.set(key, { ...value, at: Date.now() });
    while (cache.size > 32) cache.delete(cache.keys().next().value);
  }
  function read(cache, key) {
    const entry = cache.get(key);
    cache.delete(key);
    if (!valid(entry)) return null;
    cache.set(key, entry);
    return entry;
  }

  function create(options) {
    if (typeof options?.places !== "function") throw new Error("Источник поиска не задан");
    let timer = null, mergeTimer = null, controller = null, sequence = 0, composing = false, disposed = false;
    const geocoder = options.placeCache || createPlaceCache();
    const local = new Map();
    let placesCache;
    const fold = value => clean(value).toLocaleLowerCase().replace(/ё/g, "е");
    const context = () => String(options.contextKey?.() || "");
    const keyFor = (query, location) => `${location}\n${fold(query)}`;
    const emit = (value) => options.onResults?.(value);
    function cached(query, location) {
      const current = geocoder();
      if (placesCache !== current) { local.clear(); placesCache = current; }
      const key = keyFor(query, location), own = read(local, key);
      // Main search can suppress geocoding for an exact line number, while
      // an endpoint field searches for an address. Never share those decisions.
      const address = !root.SloiTransitSearch?.explicit(query) && !/^(?:geo:|https?:)/i.test(query)
        && (!/\d/.test(query) || /\p{L}{3}/u.test(query));
      const hit = address ? read(placesCache, key) : own;
      return { address, places: query.length < 2 ? [] : hit?.places || null, transport: own?.transport || new Map() };
    }
    function preview(query, location, providers, entry) {
      const result = { query, places: entry?.places || [], transport: providers.flatMap(provider => entry?.transport.get(provider.moduleId) || []) };
      if (entry.places !== null || !entry.address) return result;
      const tokens = fold(query).match(/[\p{L}\p{N}]+/gu) || [];
      if (!tokens.length || query.length < 2) return result;
      const seen = new Set();
      // Only already received, text-matching places are useful as instant
      // suggestions. Never relabel an unrelated old query as a new result.
      for (const candidate of [...placesCache.values()].reverse()) {
        if (candidate.context !== location || !valid(candidate) || !candidate.places) continue;
        for (const place of candidate.places) {
          const words = fold(place.display_name || place.name).match(/[\p{L}\p{N}]+/gu) || [];
          if (!tokens.every(token => words.some(word => /^\d+$/.test(token) ? word === token : word.startsWith(token)))) continue;
          const identity = `${place.longitude}|${place.latitude}|${place.display_name || place.name}`;
          if (seen.has(identity)) continue;
          seen.add(identity); result.places.push(place);
          if (result.places.length === 6) return result;
        }
      }
      return result;
    }
    function cancel() {
      sequence++; clearTimeout(timer); timer = null;
      clearTimeout(mergeTimer); mergeTimer = null;
      controller?.abort(); controller = null;
      options.onLoading?.(false);
    }
    async function run(query, preferAddress) {
      if (disposed || composing) return;
      const generation = sequence, active = controller = new AbortController();
      const providers = options.providers?.() || [], location = context(), key = keyFor(query, location);
      const entry = cached(query, location), source = placesCache;
      function current() {
        if (disposed || generation !== sequence || active.signal.aborted) return false;
        if (source === geocoder()) return true;
        cancel(); return false;
      }
      // A provider can show its local copy while checking the network. These
      // transitory hits belong to one search, never to the fresh-response LRU.
      const partial = new Map();
      let waitingForAddress = preferAddress && entry.places === null;
      function update() {
        const value = preview(query, location, providers, partial.size
          ? { ...entry, transport: new Map([...partial, ...entry.transport]) } : entry);
        // The bundled stops often finish one frame before the local street
        // index. Don't put a station under a finger about to tap an address.
        if (waitingForAddress && value.transport.length && !value.places.length) {
          mergeTimer ??= setTimeout(releaseTransport, 180);
          return;
        }
        emit(value);
      }
      function releaseTransport() {
        if (!current()) return;
        clearTimeout(mergeTimer); mergeTimer = null; waitingForAddress = false;
        update();
      }
      const jobs = [];
      const loadPlaces = () => Promise.resolve().then(() => options.places(query, { signal: active.signal })).then(places => {
        if (!current()) return;
        entry.places = Array.isArray(places) ? places.slice(0, 6) : [];
        if (entry.places.length) {
          if (entry.address) remember(source, key, { context: location, places: entry.places });
          else remember(local, key, entry);
        }
      }).catch(error => { if (current() && error?.name !== "AbortError") options.onError?.(error, "places"); })
        .finally(releaseTransport);
      const localFirst = entry.places === null && options.localFirst?.(query);
      if (entry.places === null && !localFirst) jobs.push(loadPlaces());
      for (const provider of providers) if (!entry.transport.has(provider.moduleId)) jobs.push(Promise.resolve().then(() => provider.search(query, {
        signal: active.signal,
        onPartial(items) {
          if (!current() || controller !== active || !Array.isArray(items) || entry.transport.has(provider.moduleId)) return;
          partial.set(provider.moduleId, items.slice(0, 6)); update();
        },
      })).then(items => {
        if (!current()) return;
        partial.delete(provider.moduleId);
        entry.transport.set(provider.moduleId, Array.isArray(items) ? items.slice(0, 6) : []);
        remember(local, key, { transport: entry.transport,
          places: !entry.address && entry.places?.length ? entry.places : null });
        update();
      }).catch(error => { if (current() && error?.name !== "AbortError") options.onError?.(error, provider.moduleId); }));
      options.onLoading?.(jobs.length > 0 || !!localFirst); update();
      await Promise.all(jobs);
      if (!current()) return;
      if (localFirst) {
        if (providers.some(p => entry.transport.get(p.moduleId)?.length)) {
          entry.places = []; update();
        } else {
          await loadPlaces();
          if (!current()) return;
        }
      }
      controller = null; options.onLoading?.(false);
    }
    function input(value, immediate = false) {
      const query = clean(value); cancel();
      if (disposed || composing) return;
      const shortTransportQuery = /^(?:\d|[аa])$/iu.test(query) && (options.providers?.() || []).length > 0;
      if (query.length < 2 && !shortTransportQuery) { emit({ query, places: [], transport: [] }); return; }
      const providers = options.providers?.() || [], location = context(), entry = cached(query, location);
      const missing = entry.places === null || providers.some(provider => !entry.transport.has(provider.moduleId));
      options.onLoading?.(missing);
      const preferAddress = !!root.SloiOfflinePlacesRevision && query.length >= 2 &&
        entry?.places == null && !root.SloiTransitSearch?.explicit(query);
      const instant = preview(query, location, providers, entry);
      if (preferAddress && !instant.places.length) instant.transport = [];
      emit(instant);
      if (!missing) return;
      if (immediate) return run(query, preferAddress);
      const delay = options.debounceMs ?? 180;
      const offline = preferAddress && root.navigator?.onLine === false;
      timer = setTimeout(() => { timer = null; void run(query, preferAddress); }, offline ? Math.min(delay, 55) : delay);
    }
    return Object.freeze({ input, submit: (value) => input(value, true), cancel,
      compositionStart() { composing = true; cancel(); },
      compositionEnd(value) { composing = false; input(value); },
      dispose() { disposed = true; cancel(); local.clear(); if (!options.placeCache) placesCache?.clear(); placesCache = null; },
    });
  }

  root.SloiSearch = Object.freeze({ create, createPlaceCache, webPlaces, normalizePhoton, holdResults });
})(typeof window !== "undefined" ? window : globalThis);
