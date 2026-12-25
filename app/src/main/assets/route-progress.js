(function (root) {
  "use strict";

  const LAT = 111195;
  const clamp = value => Math.max(0, Math.min(1, value));
  const valid = (lon, lat) => Number.isFinite(lon) && Number.isFinite(lat) && Math.abs(lon) <= 180 && Math.abs(lat) <= 90;

  function create(route) {
    const [lon, lat] = route.legs[0].geometry.coordinates[0];
    // City-scale local metres. Store one cumulative length per vertex and a
    // bounding box per 32 segments; no per-segment allocations during GPS updates.
    const LON = LAT * Math.cos(lat * Math.PI / 180);
    const legs = [];
    let total = 0, length = 0, seconds = 0;
    route.legs.forEach((leg, index) => {
      const points = leg.geometry.coordinates, along = new Float64Array(points.length), blocks = [];
      for (let start = 0; start < points.length - 1; start += 32) {
        const end = Math.min(start + 32, points.length - 1);
        let left = points[start][0], right = left, bottom = points[start][1], top = bottom;
        for (let i = start + 1; i <= end; i++) {
          const [x, y] = points[i];
          left = Math.min(left, x); right = Math.max(right, x);
          bottom = Math.min(bottom, y); top = Math.max(top, y);
          along[i] = along[i - 1] + Math.hypot((x - points[i - 1][0]) * LON, (y - points[i - 1][1]) * LAT);
        }
        blocks.push({ start, end, left, right, bottom, top });
      }
      const span = along.at(-1);
      if (!span) {
        // Some station transfers consist of two identical points.
        seconds += leg.duration || 0;
        return;
      }
      const distance = leg.distance > 0 ? leg.distance : span;
      const duration = leg.duration || 0;
      const wait = leg.waitSeconds || 0;
      seconds += wait;
      legs.push({ points, along, blocks, index, span, distance, duration, start: length, wait,
        before: total, elapsed: seconds, stops: leg.stops || [] });
      total += distance; length += span; seconds += duration;
    });
    if (!legs.length) throw new Error("Нет линии для ведения по маршруту");
    const end = legs.at(-1).points.at(-1);
    const duration = route.duration > 0 ? route.duration : seconds;
    let current = null;

    // For a fix, prefer the nearby branch when two passages overlap. Cap
    // this bias so the first fix after a metro tunnel can skip the entire leg.
    function project(leg, x, y, best, previous, radius, minimum = 0) {
      const { points, along } = leg;
      for (const block of leg.blocks) {
        if (along[block.end] < minimum) continue;
        const gapX = Math.max(0, block.left - x, x - block.right) * LON;
        const gapY = Math.max(0, block.bottom - y, y - block.top) * LAT;
        const limit = Math.min(radius, best.score);
        if (gapX * gapX + gapY * gapY > limit * limit) continue;
        for (let i = block.start + 1; i <= block.end; i++) {
          const size = along[i] - along[i - 1];
          if (!size || along[i] < minimum) continue;
          const a = points[i - 1], b = points[i];
          const dx = (b[0] - a[0]) * LON, dy = (b[1] - a[1]) * LAT;
          const px = (x - a[0]) * LON, py = (y - a[1]) * LAT;
          const t = clamp((px * dx + py * dy) / (size * size));
          const offset = along[i - 1] + size * t;
          if (offset < minimum) continue;
          const gap = Math.sqrt((px - t * dx) ** 2 + (py - t * dy) ** 2);
          if (gap > radius) continue;
          const at = leg.start + offset;
          const jump = previous == null ? 0 : Math.abs(at - previous);
          const score = gap + (jump <= 100 ? jump * .12 : 16 - 400 / jump);
          // An exact joint belongs to the outgoing leg.
          if (score > best.score || (score === best.score && at !== best.at)) continue;
          best.leg = leg; best.score = score; best.at = at; best.offset = offset;
          best.x = a[0] + (b[0] - a[0]) * t; best.y = a[1] + (b[1] - a[1]) * t;
        }
      }
    }

    function stopOffsets(leg) {
      if (leg.offsets) return leg.offsets;
      const offsets = leg.offsets = new Float64Array(leg.stops.length);
      let minimum = 0;
      for (let i = 0; i < offsets.length; i++) {
        const [x, y] = leg.stops[i].coordinates;
        const last = leg.points.at(-1);
        // The terminus can repeat the departure platform on a circular line.
        if (i && i === offsets.length - 1 && Math.hypot((x - last[0]) * LON, (y - last[1]) * LAT) <= 30) {
          offsets[i] = leg.span;
        } else {
          const best = { score: Infinity };
          project(leg, x, y, best, null, 120, minimum);
          offsets[i] = best.offset ?? -1;
          if (best.leg) minimum = best.offset;
        }
      }
      return offsets;
    }

    function snapshot(state, position) {
      const leg = current?.leg || legs[0], offset = current?.offset || 0;
      const fraction = clamp(offset / leg.span);
      const progress = clamp((leg.before + fraction * leg.distance) / total);
      const legRemaining = (1 - fraction) * leg.distance;
      // A wait belongs to the platform. Moving along the ride must not
      // gradually consume time already spent waiting for that vehicle.
      const atPlatform = offset <= 10 && route.legs[leg.index].mode === "transit";
      let waiting = atPlatform ? leg.wait : 0;
      const boarding = route.legs[leg.index].boardingTime;
      if (atPlatform && boarding) waiting = Math.max(0, (boarding - Date.now()) / 1000);
      const elapsed = leg.elapsed - waiting + fraction * leg.duration;
      const remainingSeconds = state === "arrived" ? 0 : duration * (1 - (seconds ? elapsed / seconds : progress));
      const offsets = stopOffsets(leg);
      const nextStopIndex = offsets.findIndex(value => value > offset + 6);
      const nextStopMeters = nextStopIndex < 0 ? null : (offsets[nextStopIndex] - offset) * leg.distance / leg.span;
      return { state, position, legIndex: leg.index, legRemaining, progress, remaining: (1 - progress) * total,
        remainingSeconds, atPlatform, nextStopIndex, nextStopMeters };
    }

    function update({ longitude: x, latitude: y, accuracy } = {}) {
      if (!valid(x, y)) return snapshot("uncertain", current ? [current.x, current.y] : [lon, lat]);
      if (!Number.isFinite(accuracy) || accuracy < 0 || accuracy > 50) return snapshot("uncertain", [x, y]);
      const best = { score: Infinity };
      const previous = current?.at ?? (Math.hypot((x - lon) * LON, (y - lat) * LAT) < 20 ? 0 : null);
      for (const leg of legs) project(leg, x, y, best, previous, Math.max(30, accuracy * 1.5));
      if (!best.leg) return snapshot("off-route", [x, y]);
      const finishRadius = Math.min(15, length / 3);
      const endGap = Math.hypot((x - end[0]) * LON, (y - end[1]) * LAT);
      // A projection beyond the end of the line clamps to the endpoint.
      // Do not advance to 100% while the fix is still outside the arrival area.
      if (best.at >= length && endGap > finishRadius) {
        return snapshot(endGap > finishRadius + accuracy ? "off-route" : "uncertain", [x, y]);
      }
      if (length - best.at <= finishRadius && endGap <= finishRadius) {
        if (accuracy > 20) return snapshot("uncertain", [x, y]);
        const leg = legs.at(-1);
        current = { leg, offset: leg.span, at: length, x: end[0], y: end[1] };
        return snapshot("arrived", [...end]);
      }
      // Hysteresis suppresses small backwards jumps at stops and leg joins.
      const change = best.at - (current?.at ?? 0);
      if (!current || change >= Math.min(4, accuracy * .25) || change < -Math.max(10, accuracy)) current = best;
      return snapshot("on-route", [current.x, current.y]);
    }
    return { total, update };
  }

  root.SloiRouteProgress = Object.freeze({ create });
})(typeof window !== "undefined" ? window : globalThis);
