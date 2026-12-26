(function (root) {
  "use strict";

  const metersPerLatitude = 111195;
  const maxConnectorMeters = 20;
  const maxJoinMeters = 2.5;
  const maxBranchVertices = 8;
  const maxBranchDeviation = .75;
  const maxStopOffset = .7;
  const stopCellMeters = .125;
  const lookupCellMeters = 1.5;
  const samePoint = (a, b) => a[0] === b[0] && a[1] === b[1];
  const length = ([x, y]) => Math.hypot(x, y);
  const dot = (a, b) => a[0] * b[0] + a[1] * b[1];
  const alignment = (a, b) => dot(a, b) / (length(a) * length(b));

  function stopIndex(stopCoordinates) {
    const rows = new Map();
    const latitudeScale = metersPerLatitude / stopCellMeters;
    for (const stop of stopCoordinates) {
      const y = Math.floor(stop[1] * latitudeScale);
      let row = rows.get(y);
      if (!row) {
        const latitude = (y + .5) / latitudeScale;
        row = { longitudeScale: latitudeScale * Math.cos(latitude * Math.PI / 180), cells: new Map() };
        rows.set(y, row);
      }
      const x = Math.floor(stop[0] * row.longitudeScale);
      // One representative per 12.5 cm square suffices: even with rounded
      // coordinates, a platform within 0.5 m remains within the 0.7 m limit.
      if (!row.cells.has(x)) row.cells.set(x, stop);
    }

    // Index the small set of representatives into every 1.5 m query cell
    // which can intersect their tolerance circles. A route vertex needs
    // only two map lookups. Even crowded cells contain a bounded number
    // of distinct fine-cell representatives.
    const lookup = new Map();
    const scale = metersPerLatitude / lookupCellMeters;
    const margin = maxStopOffset / lookupCellMeters + 1e-6;
    for (const row of rows.values()) for (const stop of row.cells.values()) {
      const y = stop[1] * scale;
      for (let cy = Math.floor(y - margin); cy <= Math.floor(y + margin); cy++) {
        let cellRow = lookup.get(cy);
        if (!cellRow) {
          const latitude = (cy + .5) / scale;
          cellRow = { longitudeScale: scale * Math.cos(latitude * Math.PI / 180), cells: new Map() };
          lookup.set(cy, cellRow);
        }
        const x = stop[0] * cellRow.longitudeScale;
        for (let cx = Math.floor(x - margin); cx <= Math.floor(x + margin); cx++) {
          const cell = cellRow.cells.get(cx);
          if (cell) cell.push(stop);
          else cellRow.cells.set(cx, [stop]);
        }
      }
    }
    return point => {
      const row = lookup.get(Math.floor(point[1] * scale));
      const cell = row?.cells.get(Math.floor(point[0] * row.longitudeScale));
      if (!cell) return false;
      const longitudeScale = row.longitudeScale * lookupCellMeters;
      return cell.some(stop => Math.hypot((point[0] - stop[0]) * longitudeScale,
        (point[1] - stop[1]) * metersPerLatitude) <= maxStopOffset);
    };
  }

  function straightBranch(samples, chord, chordLength) {
    let previous = 0;
    for (const point of samples) {
      // Adjacent shapes can carry two versions of the platform vertex.
      // A sub-quarter-metre difference at the tip is rounding noise.
      if (previous === 0 && length(point) <= .25) continue;
      const along = dot(point, chord) / chordLength;
      const sideways = Math.abs(point[0] * chord[1] - point[1] * chord[0]) / chordLength;
      if (along < previous || along > chordLength || sideways > maxBranchDeviation) return false;
      previous = along;
    }
    return true;
  }

  function findSpur(points, index, earliest, nearStop) {
    const platform = points[index];
    const metersPerLongitude = metersPerLatitude * Math.cos(platform[1] * Math.PI / 180);
    const vector = (from, to) => [
      (to[0] - from[0]) * metersPerLongitude,
      (to[1] - from[1]) * metersPerLatitude,
    ];

    // The common case is a through-travel stop on the street centreline.
    // Only look for multi-point branches around plausible turning tips;
    // permit the two near-identical vertices at a rounded platform join.
    const incomingTip = vector(platform, points[index - 1]);
    const outgoingTip = vector(platform, points[index + 1]);
    if (length(incomingTip) >= .15 && length(outgoingTip) >= .15
      && alignment(incomingTip, outgoingTip) < -.95) return null;

    function branches(step) {
      const candidates = [];
      const samples = [];
      let previous = platform, travelled = 0;
      for (let d = 1; d <= maxBranchVertices; d++) {
        const i = index + step * d;
        if (i < Math.max(1, earliest) || i >= points.length - 1) break;
        const point = points[i];
        travelled += length(vector(previous, point));
        if (travelled > maxConnectorMeters) break;
        previous = point;
        const chord = vector(platform, point);
        const chordLength = length(chord);
        if (chordLength >= .5 && straightBranch(samples, chord, chordLength)) {
          const road = step < 0 ? vector(points[i - 1], point) : vector(point, points[i + 1]);
          // The branch must leave a continuing street sideways and not
          // mistake a sampled point within the connector for the street.
          if (Math.abs(alignment(road, chord)) <= .65) candidates.push({ i, chord, chordLength, road });
        }
        // Never cut through another confirmed stop along this branch.
        if (chordLength > 2 * maxStopOffset && nearStop(point)) break;
        samples.push(chord);
      }
      return candidates;
    }

    const inbound = branches(-1);
    if (!inbound.length) return null;
    const outbound = branches(1);
    let best = null;
    for (const a of inbound) for (const b of outbound) {
      const shorterLeg = Math.min(a.chordLength, b.chordLength);
      if (length(vector(points[a.i], points[b.i])) > Math.min(maxJoinMeters, .4 * shorterLeg)
        || alignment(a.chord, b.chord) < .9 || alignment(a.road, b.road) < .75) continue;
      // Prefer the shortest matching section, preserving genuine road geometry.
      if (!best || b.i - a.i < best.end - best.start) best = { start: a.i, end: b.i };
    }
    return best;
  }

  function clean(coordinates, stopCoordinates) {
    if (!stopCoordinates.length || coordinates.length < 5) return coordinates;
    const nearStop = stopIndex(stopCoordinates);
    const points = coordinates.filter((point, index) => index === 0 || !samePoint(point, coordinates[index - 1]));
    const result = [];
    const append = point => {
      if (!result.length || !samePoint(point, result.at(-1))) result.push(point);
    };
    let keptFrom = 0;
    for (let i = 2; i < points.length - 2; i++) {
      if (!nearStop(points[i])) continue;
      const spur = findSpur(points, i, keptFrom, nearStop);
      if (!spur) continue;
      for (let j = keptFrom; j <= spur.start; j++) append(points[j]);
      keptFrom = spur.end;
      i = spur.end;
    }
    for (let i = keptFrom; i < points.length; i++) append(points[i]);
    return result.length < 2 || result.length === coordinates.length ? coordinates : result;
  }

  root.SloiStopSpurs = Object.freeze({ clean });
})(typeof window !== "undefined" ? window : globalThis);
