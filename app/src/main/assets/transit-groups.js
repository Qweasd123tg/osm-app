(function (root) {
  "use strict";

  const latitudeScale = 111195;
  const longitudeScale = latitude => latitudeScale * Math.cos(latitude * Math.PI / 180);
  const meters = (a, b, scale) => Math.hypot((a[0] - b[0]) * scale, (a[1] - b[1]) * latitudeScale);

  function sameStop(a, b) {
    if (a.id && b.id) return a.id === b.id;
    const name = stop => stop.name?.trim().replace(/\s+/g, " ").toLowerCase();
    return !!name(a) && name(a) !== "остановка" && name(a) === name(b)
      && meters(a.coordinates, b.coordinates, longitudeScale(a.coordinates[1])) <= 10;
  }

  function measure(points, cache) {
    if (cache.has(points)) return cache.get(points);
    const scale = longitudeScale(points[0][1]);
    const lengths = new Float64Array(points.length);
    for (let i = 1; i < points.length; ++i) {
      lengths[i] = lengths[i - 1] + meters(points[i - 1], points[i], scale);
    }
    cache.set(points, lengths);
    return lengths;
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

  function samePath(a, b, tolerance, cache) {
    if (!a || !b || a.length < 2 || b.length < 2) return false;
    const scale = longitudeScale(a[0][1]);
    if (meters(a[0], b[0], scale) > tolerance || meters(a.at(-1), b.at(-1), scale) > tolerance) return false;
    const da = measure(a, cache), db = measure(b, cache);
    const length = Math.min(da.at(-1), db.at(-1));
    if (!length) return da.at(-1) === db.at(-1);
    if (Math.abs(da.at(-1) - db.at(-1)) > Math.max(2, Math.min(2 * tolerance, length * .05))) return false;
    // Short connectors can fit entirely inside the tolerance, even in reverse.
    if (meters(a[0], b[0], scale) > meters(a[0], b.at(-1), scale)
      && meters(a.at(-1), b.at(-1), scale) > meters(a.at(-1), b[0], scale)) return false;
    return follows(a, b, da, db, scale, tolerance) && follows(b, a, db, da, scale, tolerance);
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

  // A group contains concrete trips, never a product of per-leg alternatives.
  // Exact duplicate removal is separate from approximate path equivalence.
  function group(routes) {
    const groups = [], seen = new Set(), cache = new WeakMap();
    for (const route of routes.flat()) {
      const key = JSON.stringify([route.departureTime, route.arrivalTime, route.duration, route.distance,
        route.transfers, route.legs.map(leg => [leg.mode, leg.type, leg.routeId, leg.routeNumber,
          leg.duration, leg.waitSeconds, leg.boardingTime, leg.distance, leg.stops, leg.geometry?.coordinates])]);
      if (seen.has(key)) continue;
      seen.add(key);
      const match = groups.find(group => group.every(previous => sameJourney(previous, route, cache)));
      if (match) match.push(route);
      else groups.push([route]);
    }
    return groups;
  }

  root.SloiTransitGroups = Object.freeze({ group });
})(typeof window !== "undefined" ? window : globalThis);
