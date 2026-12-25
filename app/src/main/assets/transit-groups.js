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
    return !!name(a) && name(a) !== "остановка" && name(a) === name(b)
      && meters(a.coordinates, b.coordinates, longitudeScale(a.coordinates[1])) <= 10;
  }

  function geometryState(points, cache) {
    if (cache.has(points)) return cache.get(points);
    let state = geometryMemo.get(points);
    // Validate once per grouping operation. A caller may edit a coordinate
    // in place, and cached lengths and path comparisons must then be replaced.
    if (state?.values.length === points.length * 2 && points.every((point, i) =>
      point[0] === state.values[i * 2] && point[1] === state.values[i * 2 + 1])) {
      cache.set(points, state);
      return state;
    }
    const values = new Float64Array(points.length * 2);
    for (let i = 0; i < points.length; i++) {
      values[i * 2] = points[i][0];
      values[i * 2 + 1] = points[i][1];
    }
    state = { values, lengths: null, matches: new WeakMap() };
    geometryMemo.set(points, state);
    cache.set(points, state);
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
  function distinct(routes) {
    const unique = [], buckets = new Map(), cache = new WeakMap();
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

  // Keep groups in the order of their first trip, and compare only groups
  // whose leg types, stop counts and transfers could possibly match.
  function group(routes) {
    const groups = [], buckets = new Map(), cache = new WeakMap();
    for (const route of distinct(routes)) {
      const key = JSON.stringify([route.transfers, route.legs.map(leg => [leg.mode, leg.type, leg.stops?.length || 0])]);
      let candidates = buckets.get(key);
      if (!candidates) buckets.set(key, candidates = []);
      const match = candidates.find(group => group.every(previous => sameJourney(previous, route, cache)));
      if (match) match.push(route);
      else {
        const newGroup = [route];
        candidates.push(newGroup);
        groups.push(newGroup);
      }
    }
    return groups;
  }

  root.SloiTransitGroups = Object.freeze({ distinct, group });
})(typeof window !== "undefined" ? window : globalThis);
