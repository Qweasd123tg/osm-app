(function (root) {
  "use strict";

  // Only the result of a particular planner is reusable. A GTFS fallback
  // must never displace a timetable after the network comes back.
  const DAY = 86400000;
  const STOP_SHAPE_VERSION = 2;
  const METRO_SHAPE_VERSION = 1;
  const memory = new Map();
  let generation = 0, expiry;
  function expireLocations() {
    clearTimeout(expiry);
    const now = Date.now();
    for (const [key, row] of memory) if (now < row.savedAt || row.expiresAt <= now) memory.delete(key);
    if (memory.size) expiry = setTimeout(expireLocations, memory.values().next().value.expiresAt - now);
  }
  const nonnegative = n => Number.isFinite(n) && n >= 0;
  const point = p => Array.isArray(p) && p.length === 2 && p.every(Number.isFinite)
    && Math.abs(p[0]) <= 180 && Math.abs(p[1]) <= 85;
  const validLink = item => typeof item?.title === "string" && typeof item.url === "string"
    && /^https:\/\/(?:www\.openstreetmap\.org|transport\.orgp\.spb\.ru|routing\.openstreetmap\.de)\//.test(item.url);
  const providers = { road: ["osrm"], local: ["city-offline", "spb-gtfs", "spb-metro-local"], schedule: ["spb-transit"] };
  function keyFor(kind, input) {
    const { mode, from, to, preferences: p } = input;
    const local = kind === "local";
    const version = local && mode === "transit" ? 2 : 1;
    return JSON.stringify([version, kind, mode, from, to, p.directOnly, p.transportTypes, p.localOnly,
      input.departureSlot || "", local && root.SloiLocalRouting?.revision,
      local && mode === "transit" && root.SloiTransitCatalog?.version]);
  }
  function check(signal) {
    if (signal?.aborted) throw Object.assign(new Error("Построение отменено"), { name: "AbortError" });
  }

  // The top-level geometry duplicates the paths of the legs. Keep the
  // latter only, then validate them before passing anything to the map.
  function restore(route, kind, { mode, preferences }) {
    if (route?.mode !== mode || !providers[kind].includes(route.provider) || !nonnegative(route.distance)
      || (kind === "local") !== (route.local === true) || route.drawbridge
      || (route.departureTime != null && !nonnegative(route.departureTime))
      || (route.arrivalTime != null && !nonnegative(route.arrivalTime))
      || !nonnegative(route.duration) || !Array.isArray(route.legs) || !route.legs.length
      || !Array.isArray(route.attribution) || !route.attribution.every(validLink)
      || (route.cues && (!Array.isArray(route.cues) || !route.cues.every(cue =>
        nonnegative(cue?.at) && typeof cue.text === "string" && typeof cue.icon === "string")))) return null;
    let points = 0, rides = 0;
    for (const leg of route.legs) {
      const path = leg?.geometry?.coordinates;
      if (leg?.geometry?.type !== "LineString" || leg.drawbridge || !Array.isArray(path) || path.length < 2
        || (points += path.length) > 80000 || !path.every(point)
        || !nonnegative(leg.distance) || !nonnegative(leg.duration) || typeof leg.label !== "string"
        || (leg.waitAfter != null && (!nonnegative(leg.waitAfter) || leg.waitAfter > route.duration))
        || !Array.isArray(leg.stops) || !leg.stops.every(s => typeof s?.name === "string" && point(s.coordinates))) return null;
      if (mode === "transit" && leg.mode === "transit") {
        if (!preferences.transportTypes.includes(leg.type) || typeof leg.routeNumber !== "string") return null;
        rides++;
      } else if (leg.mode !== (mode === "transit" ? "walk" : mode)) return null;
    }
    if (mode !== "transit") return route.legs.length === 1 ? { ...route, geometry: route.legs[0].geometry } : null;
    if (!rides || !Number.isInteger(route.transfers) || route.transfers < rides - 1
      || !nonnegative(route.walkingDistance) || (preferences.directOnly && route.transfers)) return null;
    // Older offline itineraries can stay on disk for a week. Repair only
    // their validated surface paths, keeping timetable and stop positions.
    const { stopShapeVersion, metroShapeVersion, ...restored } = route;
    const legs = stopShapeVersion === STOP_SHAPE_VERSION ? route.legs : route.legs.map(leg => {
      if (leg.mode !== "transit" || !["bus", "tram", "trolley"].includes(leg.type) || leg.stops.length < 3) return leg;
      const path = leg.geometry.coordinates;
      const coordinates = root.SloiStopSpurs.clean(path, leg.stops.slice(1, -1).map(s => s.coordinates));
      return coordinates === path ? leg : { ...leg, geometry: { ...leg.geometry, coordinates } };
    });
    return { ...restored, legs, geometry: { type: "MultiLineString", coordinates: legs.map(leg => leg.geometry.coordinates) } };
  }

  async function lookup(kind, input, offlinePath = false) {
    const key = keyFor(kind, input), epoch = generation;
    // An origin obtained from GPS (also after swapping the endpoints) is
    // never sent to persistent storage, even for a pinned journey.
    const row = input.dynamicLocation ? memory.get(key) : await root.SloiJourneyStore.get(key);
    check(input.signal);
    const now = Date.now();
    if (!row || epoch !== generation || now < row.savedAt || row.expiresAt <= now || key !== keyFor(kind, input)) return null;
    if (!offlinePath && kind === "schedule") {
      const lifetime = input.departureSlot ? 300000 : 45000;
      if (now - row.savedAt >= lifetime || row.routes.some(r => (r.arrivalTime != null && r.arrivalTime <= now)
        || (r.departureTime != null && r.departureTime < now))) return null;
    }
    let routes = row.routes.map(route => restore(route, kind, input));
    if (!routes.length || routes.some(route => !route)) return null;
    // Old timetable records may contain station-to-station chords. They
    // remain usable offline and can be detailed by the bundled rail graph.
    if (kind === "schedule" && root.SloiRouting?.detailMetroJourneys && row.routes.some(route =>
      route.metroShapeVersion !== METRO_SHAPE_VERSION && route.legs.some(leg => leg.type === "subway"))) {
      routes = await root.SloiRouting.detailMetroJourneys(routes, input.signal);
      check(input.signal);
      if (epoch !== generation || key !== keyFor(kind, input)) return null;
    }
    if (!offlinePath) return routes;
    return routes.map(route => ({ ...route, local: true, cachedPath: true, estimatedDuration: true,
      legs: route.legs.map(({ waitAfter, waitSeconds, boardingTime, headwaySeconds, ...leg }) => leg),
      departureTime: null, arrivalTime: null, waitSeconds: null,
      duration: route.legs.reduce((total, leg) => total + leg.duration, 0) }));
  }

  async function run(kind, input, load) {
    const epoch = generation, key = keyFor(kind, input);
    check(input.signal);
    if (!input.refresh) {
      const hit = await lookup(kind, input);
      check(input.signal);
      if (hit) return hit;
    }
    const started = Date.now();
    let routes, partial = false;
    try {
      routes = await load(() => { partial = true; });
    } catch (error) {
      // An authoritative empty timetable supersedes an earlier success,
      // even when its short refresh interval has not yet elapsed.
      if (kind === "schedule" && error.name === "NoJourneyError" && !input.signal?.aborted) {
        if (!input.dynamicLocation) void root.SloiJourneyStore.remove(key, started);
        else if (memory.get(key)?.savedAt <= started) memory.delete(key);
      }
      throw error;
    }
    check(input.signal);
    if (partial || !routes?.length || generation !== epoch || key !== keyFor(kind, input)
      || routes.some(route => !providers[kind].includes(route.provider) || route.drawbridge || route.legs.some(leg => leg.drawbridge))) return routes;
    const savedAt = Date.now();
    const ttl = input.dynamicLocation ? 30000 : input.departureSlot ? 300000 : kind === "local" ? 7 * DAY : DAY;
    const row = { savedAt, expiresAt: savedAt + ttl, routes: routes.map(({ geometry, ...route }) => {
      if (route.mode === "transit") route.stopShapeVersion = STOP_SHAPE_VERSION;
      if (kind === "schedule") route.metroShapeVersion = METRO_SHAPE_VERSION;
      return route;
    }) };
    if (input.dynamicLocation) {
      if (routes.reduce((n, r) => n + r.legs.reduce((m, l) => m + l.geometry.coordinates.length, 0), 0) > 24000) return routes;
      memory.delete(key);
      memory.set(key, row);
      // Keep one primary request, the optional surface query and four
      // single-mode alternatives for a journey from the current location.
      if (memory.size > 6) memory.delete(memory.keys().next().value);
      expireLocations();
    } else {
      // The worker serializes and commits in the background. Rendering the
      // first card and starting the search for alternatives never wait on it.
      void root.SloiJourneyStore.put(key, row);
    }
    return routes;
  }

  async function offlinePath(input) {
    if (input.preferences.localOnly || input.preferences.departureTime) return null;
    const types = input.preferences.transportTypes;
    // Independent timetable queries may have been saved for the combined
    // search, a direct surface fallback or smaller transport combinations.
    // The four supported modes give at most 15 distinct subsets.
    const queries = new Map();
    const add = subset => {
      if (subset.length) queries.set(subset.join(","), subset);
    };
    add(types);
    add(types.filter(type => type !== "subway"));
    for (const type of types) add([type]);
    for (let mask = 1; mask < (1 << types.length); mask++) {
      add(types.filter((_, index) => mask & (1 << index)));
    }
    const epoch = generation;
    check(input.signal);
    const accepted = [], seen = new Map();
    // Hash coordinates without building potentially megabyte-long JSON keys.
    // Compare the actual coordinates within each bucket because a hash
    // collision must never suppress a distinct route.
    const coordinate = new Float64Array(1), words = new Uint32Array(coordinate.buffer);
    function pathHash(path) {
      let hash = 2166136261;
      for (const p of path) {
        if (!p) {
          hash = Math.imul(hash ^ 0xffffffff, 16777619);
          continue;
        }
        // JSON encodes both signed zeroes as 0.
        coordinate[0] = p[0] || 0;
        hash = Math.imul(hash ^ words[0], 16777619);
        hash = Math.imul(hash ^ words[1], 16777619);
        coordinate[0] = p[1] || 0;
        hash = Math.imul(hash ^ words[0], 16777619);
        hash = Math.imul(hash ^ words[1], 16777619);
      }
      return hash;
    }
    function samePaths(a, b) {
      return a.legs.every((leg, i) => {
        const path = leg.geometry.coordinates, other = b.legs[i].geometry.coordinates;
        if (path === other) return true;
        if (path.length !== other.length) return false;
        for (let j = 0; j < path.length; ++j) {
          const point = path[j], peer = other[j];
          if (point !== peer && (!point || !peer || point[0] !== peer[0] || point[1] !== peer[1])) return false;
        }
        return true;
      });
    }
    function collect(answer, subset) {
      check(input.signal);
      if (epoch !== generation) return;
      for (const [index, route] of (answer || []).entries()) {
        // Different requests and departure times can describe the same
        // physical journey. With the timetable removed, retain one path
        // while preserving distinct numbers, stops and geometries.
        const key = JSON.stringify(route.legs.map(leg => {
          const path = leg.geometry.coordinates;
          return [leg.mode, leg.type, leg.routeId, leg.routeNumber, leg.stops, path.length, pathHash(path)];
        }));
        let candidates = seen.get(key);
        if (!candidates) seen.set(key, candidates = []);
        const previous = candidates.find(item => samePaths(item.route, route));
        if (previous) {
          if (subset < previous.subset || (subset === previous.subset && index < previous.index)) {
            Object.assign(previous, { route, subset, index });
          }
        } else {
          const item = { route, subset, index };
          candidates.push(item);
          accepted.push(item);
        }
      }
    }
    // Dispatch all reads as before, but consume each reply immediately.
    // The retained collection contains only unique paths. Results remain in
    // the original subset order even if a later cache read completes first.
    await Promise.all([...queries.values()].map(async (transportTypes, subset) => {
      const answer = await lookup("schedule", { ...input, preferences: { ...input.preferences, transportTypes } }, true);
      collect(answer, subset);
    }));
    check(input.signal);
    if (epoch !== generation) return null;
    return accepted.length ? accepted.sort((a, b) => a.subset - b.subset || a.index - b.index)
      .map(item => item.route) : null;
  }

  function clear() {
    generation++;
    memory.clear();
    clearTimeout(expiry);
    return root.SloiJourneyStore.clear();
  }
  root.SloiJourneyCache = Object.freeze({ run, offlinePath, clear });
})(typeof window !== "undefined" ? window : globalThis);
