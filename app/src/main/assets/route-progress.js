(function (root) {
  "use strict";

  const LAT = 111195;
  const clamp = value => Math.max(0, Math.min(1, value));
  const valid = (lon, lat) => Number.isFinite(lon) && Number.isFinite(lat) && Math.abs(lon) <= 180 && Math.abs(lat) <= 90;

  function groupBlocks(blocks) {
    // Short routes already have few bounding boxes to check. On longer
    // routes, each group covers up to 1024 consecutive segments.
    if (blocks.length < 64) return [{ blocks }];
    const groups = [];
    for (let i = 0; i < blocks.length; i += 32) {
      const batch = blocks.slice(i, i + 32);
      const bounds = { ...batch[0], end: batch.at(-1).end };
      for (const block of batch) {
        bounds.left = Math.min(bounds.left, block.left);
        bounds.right = Math.max(bounds.right, block.right);
        bounds.bottom = Math.min(bounds.bottom, block.bottom);
        bounds.top = Math.max(bounds.top, block.top);
      }
      groups.push({ blocks: batch, bounds });
    }
    return groups;
  }

  function create(route) {
    const [lon, lat] = route.legs[0].geometry.coordinates[0];
    // City-scale local metres. Store one cumulative length per vertex and a
    // bounding box per 32 segments; no per-segment allocations during GPS updates.
    const LON = LAT * Math.cos(lat * Math.PI / 180);
    const legs = [], legByIndex = new Map();
    const timed = route.legs.some(leg => leg.mode === "transit" && Number.isFinite(leg.boardingTime));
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
        seconds += (leg.duration || 0) + (leg.waitSeconds || 0);
        return;
      }
      const distance = leg.distance > 0 ? leg.distance : span;
      const duration = leg.duration || 0;
      const wait = leg.waitSeconds || 0;
      seconds += wait;
      legs.push({ points, along, groups: groupBlocks(blocks), index, span, distance, duration, start: length, wait,
        before: total, elapsed: seconds, stops: leg.stops || [] });
      legByIndex.set(index, legs.at(-1));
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
      function canReach(area) {
        if (along[area.end] < minimum) return false;
        const gapX = Math.max(0, area.left - x, x - area.right) * LON;
        const gapY = Math.max(0, area.bottom - y, y - area.top) * LAT;
        const limit = Math.min(radius, best.score);
        return !(gapX * gapX + gapY * gapY > limit * limit);
      }
      // A group can be skipped only when every enclosed block is outside
      // the search threshold. Preserve the original segment order and ties.
      for (const group of leg.groups) {
        if (group.bounds && !canReach(group.bounds)) continue;
        for (const block of group.blocks) {
          if (!canReach(block)) continue;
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

    // Re-evaluate the schedule against the last spatial fix. The predicted
    // platform arrival is now + remaining travel, so the walk is never
    // subtracted twice from the wait. Future waits absorb changes to the
    // approach only until the corresponding scheduled departure is passed.
    function estimate(state, now = Date.now()) {
      if (state?.state === "arrived") return { remainingSeconds: 0, arrivalTime: null, nextBoarding: null };
      const index = state?.legIndex ?? 0, fraction = state?.legFraction ?? 0;
      const atPlatform = state?.atPlatform ?? (route.legs[index].mode === "transit");
      const positioned = !state || state.state === "on-route";
      const projected = state && legByIndex.get(index);
      const elapsed = projected ? projected.elapsed - (atPlatform ? projected.wait : 0) + fraction * projected.duration : 0;
      const nominal = Math.max(0, duration * (1 - (seconds ? elapsed / seconds : state?.progress || 0)));
      let remaining = 0, walkSeconds = 0, nextBoarding = null, reliable = positioned;
      for (let i = index; i < route.legs.length; i++) {
        const leg = route.legs[i];
        const boarding = leg.mode === "transit" && (i !== index || atPlatform);
        if (boarding) {
          const boardingTime = Number.isFinite(leg.boardingTime) ? leg.boardingTime : null;
          const plannedWait = Number.isFinite(leg.waitSeconds) ? Math.max(0, leg.waitSeconds) : null;
          const slack = boardingTime === null ? null : (boardingTime - now) / 1000 - remaining;
          const canPredict = reliable && slack !== null;
          const waitSeconds = canPredict && slack >= 0 ? slack : null;
          if (!nextBoarding) {
            const status = !positioned ? "uncertain" : boardingTime === null ? "unknown" : slack < 0 ? "check" : "expected";
            nextBoarding = { legIndex: i, boardingTime, approachSeconds: remaining, walkSeconds,
              waitSeconds, plannedWait, status };
          }
          if (waitSeconds === null) reliable = false;
          remaining += waitSeconds ?? plannedWait ?? 0;
        }
        const untraveled = i === index && !boarding ? 1 - fraction : 1;
        const travel = (leg.duration || 0) * untraveled;
        remaining += travel;
        if (leg.mode === "walk") walkSeconds += travel;
      }
      return { remainingSeconds: timed ? reliable ? remaining : null : nominal,
        arrivalTime: timed && reliable ? now + remaining * 1000 : null, nextBoarding };
    }

    function snapshot(state, position, now) {
      const leg = current?.leg || legs[0], offset = current?.offset || 0;
      const fraction = clamp(offset / leg.span);
      const progress = clamp((leg.before + fraction * leg.distance) / total);
      const legRemaining = (1 - fraction) * leg.distance;
      // A wait belongs to the platform. Moving along the ride must not
      // gradually consume time already spent waiting for that vehicle.
      const atPlatform = offset <= 10 && route.legs[leg.index].mode === "transit";
      const offsets = stopOffsets(leg);
      const nextStopIndex = offsets.findIndex(value => value > offset + 6);
      const nextStopMeters = nextStopIndex < 0 ? null : (offsets[nextStopIndex] - offset) * leg.distance / leg.span;
      const spatial = { state, position, legIndex: leg.index, legFraction: fraction, legRemaining, progress,
        remaining: (1 - progress) * total, atPlatform, nextStopIndex, nextStopMeters };
      return { ...spatial, ...estimate(spatial, now) };
    }

    function update({ longitude: x, latitude: y, accuracy } = {}, now = Date.now()) {
      if (!valid(x, y)) return snapshot("uncertain", current ? [current.x, current.y] : [lon, lat], now);
      if (!Number.isFinite(accuracy) || accuracy < 0 || accuracy > 50) return snapshot("uncertain", [x, y], now);
      const best = { score: Infinity };
      const previous = current?.at ?? (Math.hypot((x - lon) * LON, (y - lat) * LAT) < 20 ? 0 : null);
      for (const leg of legs) project(leg, x, y, best, previous, Math.max(30, accuracy * 1.5));
      if (!best.leg) return snapshot("off-route", [x, y], now);
      const finishRadius = Math.min(15, length / 3);
      const endGap = Math.hypot((x - end[0]) * LON, (y - end[1]) * LAT);
      // A projection beyond the end of the line clamps to the endpoint.
      // Do not advance to 100% while the fix is still outside the arrival area.
      if (best.at >= length && endGap > finishRadius) {
        return snapshot(endGap > finishRadius + accuracy ? "off-route" : "uncertain", [x, y], now);
      }
      if (length - best.at <= finishRadius && endGap <= finishRadius) {
        if (accuracy > 20) return snapshot("uncertain", [x, y], now);
        const leg = legs.at(-1);
        current = { leg, offset: leg.span, at: length, x: end[0], y: end[1] };
        return snapshot("arrived", [...end], now);
      }
      // Hysteresis suppresses small backwards jumps at stops and leg joins.
      const change = best.at - (current?.at ?? 0);
      if (!current || change >= Math.min(4, accuracy * .25) || change < -Math.max(10, accuracy)) current = best;
      return snapshot("on-route", [current.x, current.y], now);
    }
    return { total, update, estimate };
  }

  root.SloiRouteProgress = Object.freeze({ create });
})(typeof window !== "undefined" ? window : globalThis);
