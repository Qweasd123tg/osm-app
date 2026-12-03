(function (root) {
  "use strict";

  const metersPerLatitude = 111195;
  const maxConnectorMeters = 20;
  const maxJoinMeters = 2.5;
  const key = ([longitude, latitude]) => longitude + "," + latitude;
  const samePoint = (a, b) => a[0] === b[0] && a[1] === b[1];
  const length = ([x, y]) => Math.hypot(x, y);
  const alignment = (a, b) => (a[0] * b[0] + a[1] * b[1]) / (length(a) * length(b));

  function isStopSpur(before, approach, platform, departure, after) {
    const metersPerLongitude = metersPerLatitude * Math.cos(platform[1] * Math.PI / 180);
    const vector = (from, to) => [
      (to[0] - from[0]) * metersPerLongitude,
      (to[1] - from[1]) * metersPerLatitude,
    ];
    const access = vector(approach, platform);
    const back = vector(departure, platform);
    const accessLength = length(access);
    const returnLength = length(back);
    const shorterLeg = Math.min(accessLength, returnLength);
    if (shorterLeg < .5 || Math.max(accessLength, returnLength) > maxConnectorMeters) return false;
    if (length(vector(approach, departure)) > Math.min(maxJoinMeters, .4 * shorterLeg)) return false;
    if (alignment(access, back) < .9) return false;

    // The platform is beside a continuing road or track. A turn or reversal
    // changes its tangent, even when the shape doubles back through a stop.
    const inbound = vector(before, approach);
    const outbound = vector(departure, after);
    return alignment(inbound, outbound) >= .75
      && Math.abs(alignment(inbound, access)) <= .65
      && Math.abs(alignment(outbound, back)) <= .65;
  }

  function clean(coordinates, stopCoordinates) {
    if (!stopCoordinates.length || coordinates.length < 5) return coordinates;
    const stops = new Set(stopCoordinates.map(key));
    const points = coordinates.filter((point, index) => index === 0 || !samePoint(point, coordinates[index - 1]));
    const result = [];
    for (let i = 0; i < points.length; i++) {
      const point = points[i];
      if (i > 1 && i < points.length - 2 && stops.has(key(point))
        && isStopSpur(points[i - 2], points[i - 1], point, points[i + 1], points[i + 2])) continue;
      if (!result.length || !samePoint(point, result.at(-1))) result.push(point);
    }
    return result.length < 2 || result.length === coordinates.length ? coordinates : result;
  }

  root.SloiStopSpurs = Object.freeze({ clean });
})(typeof window !== "undefined" ? window : globalThis);
