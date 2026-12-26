(function (root) {
  "use strict";

  const latitudeScale = 111195;
  const longitudeScale = latitude => latitudeScale * Math.cos(latitude * Math.PI / 180);
  const meters = (a, b, scale) => Math.hypot((a[0] - b[0]) * scale, (a[1] - b[1]) * latitudeScale);
  // Route responses are added and sorted repeatedly. Keep geometry work
  // associated with its coordinate array, so discarded routes are collectible.
  const geometryMemo = new WeakMap();

  function sameStop(a, b) {
    if (a.id && b.id) return a.id === b.id;
    const name = stop => stop.name?.trim().replace(/\s+/g, " ").toLowerCase();
    const first = name(a);
    return !!first && first !== "остановка" && first === name(b)
      && meters(a.coordinates, b.coordinates, longitudeScale(a.coordinates[1])) <= 10;
  }

  function geometryState(points, cache) {
    if (cache.points.has(points)) return cache.points.get(points);
    let state = geometryMemo.get(points);
    // Validate once per grouping operation. A caller may edit a coordinate
    // in place, and cached lengths and path comparisons must then be replaced.
    if (!(state?.values.length === points.length * 2 && points.every((point, i) =>
      point[0] === state.values[i * 2] && point[1] === state.values[i * 2 + 1]))) {
      const values = new Float64Array(points.length * 2);
      for (let i = 0; i < points.length; i++) {
        values[i * 2] = points[i][0];
        values[i * 2 + 1] = points[i][1];
      }
      state = { values, lengths: null, matches: new WeakMap() };
    }
    // Equivalent copies of a path can share measurements and comparison
    // results. The hash only locates candidates, then every coordinate is
    // checked. Each original array remains independent and is validated
    // again the next time it is grouped.
    const hash = geometryHash(state);
    let candidates = cache.paths.get(hash);
    if (!candidates) cache.paths.set(hash, candidates = []);
    const exact = candidates.find(candidate => candidate === state || equalCoordinates(candidate.values, state.values));
    if (exact) state = exact;
    else candidates.push(state);
    geometryMemo.set(points, state);
    cache.points.set(points, state);
    return state;
  }

  function measure(points, state) {
    if (state.lengths) return state.lengths;
    const scale = longitudeScale(points[0][1]);
    const lengths = new Float64Array(points.length);
    for (let i = 1; i < points.length; ++i) {
      lengths[i] = lengths[i - 1] + meters(points[i - 1], points[i], scale);
    }
    return state.lengths = lengths;
  }

  function geometryHash(state) {
    if (state.hash !== undefined) return state.hash;
    // Reuse the existing coordinate snapshot. A changed point produces a
    // new state, so the exact-shape hash cannot outlive an in-place edit.
    const words = new Uint32Array(state.values.buffer);
    let hash = 2166136261;
    for (let i = 0; i < words.length; ++i) hash = Math.imul(hash ^ words[i], 16777619);
    return state.hash = hash;
  }

  function equalCoordinates(a, b) {
    if (a === b) return true;
    if (a.length !== b.length) return false;
    for (let i = 0; i < a.length; ++i) if (a[i] !== b[i]) return false;
    return true;
  }

  // At equal fractions of distance along each line, the difference vector is
  // linear between consecutive vertices. Check the vertices of BOTH lines so
  // even a short detour between sparse points is visible. Each pass is linear.
  function follows(a, b, da, db, scale, tolerance) {
    const ratio = db.at(-1) / da.at(-1);
    let j = 1;
    for (let i = 1; i < a.length - 1; ++i) {
      const target = da[i] * ratio;
      while (j < b.length - 1 && db[j] < target) ++j;
      const start = b[j - 1], end = b[j];
      const fraction = (target - db[j - 1]) / (db[j] - db[j - 1] || 1);
      const x = start[0] + fraction * (end[0] - start[0]);
      const y = start[1] + fraction * (end[1] - start[1]);
      if (Math.hypot((a[i][0] - x) * scale, (a[i][1] - y) * latitudeScale) > tolerance) return false;
    }
    return true;
  }

  function comparePaths(a, b, tolerance, stateA, stateB) {
    const scale = longitudeScale(a[0][1]);
    const da = measure(a, stateA), db = measure(b, stateB);
    const length = Math.min(da.at(-1), db.at(-1));
    if (!length) return da.at(-1) === db.at(-1);
    if (Math.abs(da.at(-1) - db.at(-1)) > Math.max(2, Math.min(2 * tolerance, length * .05))) return false;
    // Short connectors can fit entirely inside the tolerance, even in reverse.
    if (meters(a[0], b[0], scale) > meters(a[0], b.at(-1), scale)
      && meters(a.at(-1), b.at(-1), scale) > meters(a.at(-1), b[0], scale)) return false;
    return follows(a, b, da, db, scale, tolerance) && follows(b, a, db, da, scale, tolerance);
  }

  function samePath(a, b, tolerance, cache) {
    if (!a || !b || a.length < 2 || b.length < 2) return false;
    if (a === b) return true;
    const scale = longitudeScale(a[0][1]);
    // Most unrelated paths can be rejected without measuring or storing them.
    if (meters(a[0], b[0], scale) > tolerance || meters(a.at(-1), b.at(-1), scale) > tolerance) return false;
    const stateA = geometryState(a, cache), stateB = geometryState(b, cache);
    if (stateA === stateB) return true;
    let matches = stateA.matches.get(stateB);
    if (!matches) stateA.matches.set(stateB, matches = new Map());
    if (!matches.has(tolerance)) matches.set(tolerance, comparePaths(a, b, tolerance, stateA, stateB));
    return matches.get(tolerance);
  }

  function sameJourney(a, b, cache) {
    return a.transfers === b.transfers && a.legs.length === b.legs.length && a.legs.every((leg, index) => {
      const other = b.legs[index];
      if (leg.mode !== other.mode || leg.type !== other.type) return false;
      const stops = leg.stops || [], peers = other.stops || [];
      if (stops.length !== peers.length || !stops.every((stop, i) => sameStop(stop, peers[i]))) return false;
      // Different surveys of the same street can drift by a lane or more.
      // Without a stop sequence, require a much closer match.
      const tolerance = leg.mode === "walk" ? 5 : stops.length >= 2 ? 16 : 2;
      return samePath(leg.geometry?.coordinates, other.geometry?.coordinates, tolerance, cache);
    });
  }

  function journeyKey(route) {
    return JSON.stringify([route.departureTime, route.arrivalTime, route.duration, route.distance,
      route.transfers, route.legs.map(leg => [leg.mode, leg.type, leg.routeId, leg.routeNumber,
        leg.duration, leg.waitSeconds, leg.boardingTime, leg.distance])]);
  }

  function encoded(value, cache) {
    if (!value || typeof value !== "object") return JSON.stringify(value) ?? "null";
    if (!cache.has(value)) cache.set(value, JSON.stringify(value) ?? "null");
    return cache.get(value);
  }

  function equalData(a, b, cache) {
    return a === b || encoded(a, cache) === encoded(b, cache);
  }

  // Preserve the first concrete trip and its object identity. Only compare
  // stop and path data when all the smaller trip fields already match.
  function createTripIndex() {
    const buckets = new Map(), cache = new WeakMap();
    // An index belongs to one calculation. Timings, stops and paths are
    // fixed once accepted; attaching a headway does not change identity.
    function add(routes) {
      const unique = [];
      for (const route of routes.flat()) {
        const key = journeyKey(route);
        let candidates = buckets.get(key);
        if (!candidates) buckets.set(key, candidates = []);
        if (candidates.some(previous => previous === route || previous.legs.every((leg, i) => {
          const other = route.legs[i];
          return equalData(leg.stops, other.stops, cache)
            && equalData(leg.geometry?.coordinates, other.geometry?.coordinates, cache);
        }))) continue;
        candidates.push(route);
        unique.push(route);
      }
      return unique;
    }
    return Object.freeze({ add });
  }

  const distinct = routes => createTripIndex().add(routes);

  // Keep groups in the order of their first trip, and compare only groups
  // whose leg types, stop counts and transfers could possibly match.
  function groupDistinct(routes) {
    const groups = [], buckets = new Map(), cache = { points: new WeakMap(), paths: new Map() };
    const ids = new Map(), dataIds = new WeakMap();
    const pathIds = new WeakMap();
    let nextPathId = 0;
    function exactStopId(value) {
      const object = value && typeof value === "object";
      if (object && dataIds.has(value)) return dataIds.get(value);
      const encoded = JSON.stringify(value);
      let id = ids.get(encoded);
      if (id === undefined) {
        id = ids.size;
        ids.set(encoded, id);
      }
      if (object) dataIds.set(value, id);
      return id;
    }
    function exactPathId(points) {
      // A path without two points could not have matched any other member.
      const state = geometryState(points, cache);
      if (pathIds.has(state)) return pathIds.get(state);
      const id = nextPathId++;
      pathIds.set(state, id);
      return id;
    }
    const shape = route => JSON.stringify(route.legs.map(leg => [
      exactStopId(leg.stops), exactPathId(leg.geometry.coordinates),
    ]));
    for (const route of routes) {
      const key = JSON.stringify([route.transfers, route.legs.map(leg => [leg.mode, leg.type, leg.stops?.length || 0])]);
      let candidates = buckets.get(key);
      if (!candidates) buckets.set(key, candidates = []);
      // Stop and path proximity is not transitive. Keep a representative of
      // every distinct shape in a group, including near-parallel paths.
      // Departures with identical stops and coordinates need only one check
      // against that shape, but their individual trips remain in the group.
      const match = candidates.find(candidate => candidate.shapes.every(previous => sameJourney(previous, route, cache)));
      if (!match) {
        const trips = [route];
        candidates.push({ trips, shapes: [route], keys: null });
        groups.push(trips);
        continue;
      }
      match.trips.push(route);
      // Small groups are cheap to compare directly. Only start encoding
      // geometry when the number of pairwise comparisons begins to grow.
      if (!match.keys && match.shapes.length < 8) {
        match.shapes.push(route);
        continue;
      }
      if (!match.keys) {
        match.keys = new Set();
        match.shapes = match.shapes.filter(previous => {
          const key = shape(previous);
          if (match.keys.has(key)) return false;
          match.keys.add(key);
          return true;
        });
      }
      const routeShape = shape(route);
      if (!match.keys.has(routeShape)) {
        match.keys.add(routeShape);
        match.shapes.push(route);
      }
    }
    return groups;
  }

  const group = routes => groupDistinct(distinct(routes));

  root.SloiTransitGroups = Object.freeze({ distinct, group, groupDistinct, createTripIndex });
})(typeof window !== "undefined" ? window : globalThis);
