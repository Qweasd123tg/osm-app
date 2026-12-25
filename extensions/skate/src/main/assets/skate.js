(function (root) {
  "use strict";

  const storageKey = "sloi-skate-segments";
  const limits = Object.freeze({ segments: 256, points: 128, layerPoints: 50000, note: 180, bytes: 512 * 1024 });
  const kinds = { sidewalk: "Тротуар", road: "Проезжая часть" };
  const qualities = {
    smooth: { label: "Ровное", color: "#208b61" },
    rough: { label: "Шероховатое", color: "#c66c13" },
    bad: { label: "Плохое", color: "#d84963" },
  };
  const lineLayers = Object.freeze(Object.keys(kinds).map(kind => `module-skate:${kind}-line`));
  const lineWidth = ["interpolate", ["linear"], ["zoom"], 12, 2.5, 17, 4, 22, 6];
  const roadDash = [2, 1.35];
  const overlaySource = "sloi-skate-editor";
  const overlayLine = overlaySource + "-line";
  const overlayCasing = overlaySource + "-casing";
  const overlayPoints = overlaySource + "-points";
  const guides = overlaySource + "-guides";
  const invalidIdCharacter = /[^A-Za-z0-9_-]/;
  const manifest = {
    id: "skate", title: "Покрытие для скейта", version: "1.2.0", apiVersion: 1,
    description: "Личные отметки о покрытии тротуаров и проезжей части.",
    capabilities: ["geojson"],
  };

  function validPoint(point) {
    return Array.isArray(point) && point.length === 2 &&
      Number.isFinite(point[0]) && Math.abs(point[0]) <= 180 &&
      Number.isFinite(point[1]) && Math.abs(point[1]) <= 85;
  }

  function samePoint(first, second) {
    return first[1] === second[1] && (first[0] === second[0] || Math.abs(first[0] - second[0]) === 360);
  }

  function validSegment(segment) {
    return segment && typeof segment.id === "string" && segment.id.length >= 1 && segment.id.length <= 64 &&
      !invalidIdCharacter.test(segment.id) &&
      typeof segment.kind === "string" && Object.hasOwn(kinds, segment.kind) &&
      typeof segment.quality === "string" && Object.hasOwn(qualities, segment.quality) &&
      typeof segment.note === "string" && segment.note.length <= limits.note &&
      Number.isSafeInteger(segment.updatedAt) && segment.updatedAt >= 0 &&
      Array.isArray(segment.points) && segment.points.length >= 2 && segment.points.length <= limits.points &&
      segment.points.every((point, index, points) => validPoint(point) && (!index || !samePoint(point, points[index - 1])));
  }

  function storedSegment({ id, kind, quality, points, note, updatedAt }) {
    const geometry = Object.freeze(points.map(point => Object.freeze([...point])));
    return Object.freeze({ id, kind, quality, points: geometry, note, updatedAt });
  }

  class EditConflict extends Error {
    constructor(previous) {
      super(previous ? "Участок изменён в другом окне" : "Участок удалён в другом окне");
    }
  }

  function createStore(storage) {
    let segments = Object.freeze([]), snapshot, readError = "";
    const get = id => segments.find(segment => segment.id === id);

    function reload() {
      try {
        const raw = storage.getItem(storageKey);
        if (raw === snapshot && raw !== undefined) {
          const recovered = Boolean(readError);
          readError = "";
          return recovered;
        }
        let next = [];
        if (raw !== null) {
          if (typeof raw !== "string" || new TextEncoder().encode(raw).length > limits.bytes) throw new Error();
          const data = JSON.parse(raw);
          if (data?.version !== 1 || !Array.isArray(data.segments) || data.segments.length > limits.segments ||
            !data.segments.every(validSegment) || new Set(data.segments.map(segment => segment.id)).size !== data.segments.length) {
            throw new Error();
          }
          next = data.segments.map(storedSegment);
        }
        segments = Object.freeze(next);
        snapshot = raw;
        readError = "";
        return true;
      } catch (_) {
        const changed = !readError;
        readError = "Не удалось прочитать сохранённые участки";
        return changed;
      }
    }

    function checkCurrent(id, expected) {
      reload();
      if (readError) throw new Error(readError);
      const previous = get(id);
      const opened = expected ? storedSegment(expected) : undefined;
      if (JSON.stringify(previous) !== JSON.stringify(opened)) throw new EditConflict(previous);
    }

    function replace(next) {
      if (next.length > limits.segments) throw new Error(`Можно сохранить до ${limits.segments} участков`);
      const value = JSON.stringify({ version: 1, segments: next });
      if (new TextEncoder().encode(value).length > limits.bytes) throw new Error("Хранилище участков заполнено");
      try {
        if (typeof storage.compareAndSetItem === "function") {
          if (!storage.compareAndSetItem(storageKey, snapshot, value)) return false;
        } else storage.setItem(storageKey, value);
      } catch (_) { throw new Error("Не удалось сохранить изменения. Повторите попытку"); }
      segments = Object.freeze(next);
      snapshot = value;
      return true;
    }

    function change(id, expected, prepare) {
      for (let attempt = 0; attempt < 3; attempt++) {
        checkCurrent(id, expected);
        if (replace(prepare(segments.filter(segment => segment.id !== id)))) return;
      }
      reload();
      throw new Error("Список участков изменился. Повторите попытку");
    }

    reload();
    return Object.freeze({
      get readError() { return readError; },
      list: () => segments, get, reload,
      save(segment, expected = get(segment.id)) {
        if (!validSegment(segment)) throw new Error("Проверьте точки и состояние покрытия");
        change(segment.id, expected, others => {
          const next = [...others, storedSegment(segment)];
          checkLayerBudget(next, segment.kind);
          return next;
        });
      },
      remove(id, expected = get(id)) { change(id, expected, others => others); },
    });
  }

  const collection = features => ({ type: "FeatureCollection", features });
  const feature = (type, coordinates, properties) => ({ type: "Feature", geometry: { type, coordinates }, properties });
  const turnNear = (longitude, near) => longitude + Math.round((near - longitude) / 360) * 360;

  function lineFeature(points, properties) {
    // Split at the antimeridian so GeoJSON draws the short connection on both world copies.
    const parts = [[points[0]]];
    for (let index = 1; index < points.length; index++) {
      const point = points[index], current = parts.at(-1), previous = current.at(-1);
      const delta = point[0] - previous[0];
      if (Math.abs(delta) === 360) {
        current.push([previous[0], point[1]]);
        continue;
      }
      if (Math.abs(delta) <= 180) {
        current.push(point);
        continue;
      }
      const east = point[0] < previous[0];
      const edge = east ? 180 : -180;
      const near = turnNear(point[0], previous[0]);
      const fraction = (edge - previous[0]) / (near - previous[0]);
      const lat = previous[1] + (point[1] - previous[1]) * fraction;
      if (fraction > 0) current.push([edge, lat]);
      const other = [-edge, lat];
      parts.push(fraction < 1 ? [other, point] : [other]);
    }
    const lines = parts.filter(line => line.length >= 2);
    return lines.length === 1 ? feature("LineString", lines[0], properties)
      : feature("MultiLineString", lines, properties);
  }

  function checkLayerBudget(segments, kind) {
    let count = 0;
    for (const segment of segments) {
      if (segment.kind !== kind) continue;
      const { type, coordinates } = lineFeature(segment.points, {}).geometry;
      count += type === "LineString" ? coordinates.length : coordinates.reduce((sum, line) => sum + line.length, 0);
      if (count > limits.layerPoints) throw new Error("Слишком много точек для показа на карте. Упростите участок");
    }
  }

  function lineData(segments, kind, exclude) {
    return collection(segments.filter(segment => segment.kind === kind && segment.id !== exclude).map(segment =>
      lineFeature(segment.points, { skateId: segment.id, color: qualities[segment.quality].color })));
  }

  function lengthLabel(points) {
    const radians = Math.PI / 180;
    let meters = 0;
    for (let index = 1; index < points.length; index++) {
      const [lon, lat] = points[index], [previousLon, previousLat] = points[index - 1];
      const a = Math.sin((lat - previousLat) * radians / 2) ** 2 +
        Math.cos(lat * radians) * Math.cos(previousLat * radians) * Math.sin((lon - previousLon) * radians / 2) ** 2;
      meters += 12742000 * Math.asin(Math.sqrt(Math.min(1, a)));
    }
    if (meters < 1) return "меньше 1 м";
    if (meters < 1000) return `${Math.round(meters)} м`;
    return `${(meters / 1000).toLocaleString("ru-RU", { maximumFractionDigits: 1 })} км`;
  }

  function distanceToLine(map, event, points) {
    if (!event.point || !event.lngLat) return 0;
    let distance = Infinity;
    let start = map.project([turnNear(points[0][0], event.lngLat.lng), points[0][1]]);
    for (const [lon, lat] of points.slice(1)) {
      const end = map.project([turnNear(lon, event.lngLat.lng), lat]);
      const dx = end.x - start.x, dy = end.y - start.y, length = dx * dx + dy * dy;
      const t = length ? Math.min(1, Math.max(0, ((event.point.x - start.x) * dx + (event.point.y - start.y) * dy) / length)) : 0;
      distance = Math.min(distance, Math.hypot(event.point.x - start.x - dx * t, event.point.y - start.y - dy * t));
      start = end;
    }
    return distance;
  }

  const skateGeometry = (() => {
    const roads = new Set(["road", "motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential", "living_street", "minor", "service", "track", "busway", "bus_guideway", "raceway"]);
    const walks = new Set(["path", "footway", "pedestrian", "steps", "sidewalk", "cycleway", "bridleway", "corridor", "crossing"]);
    const radians = Math.PI / 180;
    const previewReach = 140;
    const refineReach = 10000;
    const queryMargin = 280;
    const maxJoins = 512;
    const jointTolerance = 0.4;
    const history = new WeakMap();
    const wrap = lng => lng >= -180 && lng <= 180 ? lng : ((lng + 180) % 360 + 360) % 360 - 180;
    const mercatorY = lat => Math.asinh(Math.tan(lat * radians));
    const subtract = (a, b) => [a[0] - b[0], a[1] - b[1]];
    const dot = (a, b) => a[0] * b[0] + a[1] * b[1];
    const cross = (a, b) => a[0] * b[1] - a[1] * b[0];
    const distance = (a, b) => Math.hypot(a[0] - b[0], a[1] - b[1]);
    const clamp = (t, low, high) => Math.max(low, Math.min(high, t));
    const mix = (a, b, t) => t <= 0 ? a : t >= 1 ? b : [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t];
    const valid = point => Array.isArray(point) && Number.isFinite(point[0]) && Number.isFinite(point[1]) && Math.abs(point[1]) <= 85;
    const position = (p, a, b) => {
      const edge = subtract(b, a);
      const length = dot(edge, edge);
      return length ? clamp(dot(subtract(p, a), edge) / length, 0, 1) : 0;
    };

    function plane(center) {
      const scale = 6371008.8 * Math.cos(center.lat * radians);
      const scaleX = scale * radians;
      const originY = mercatorY(center.lat);
      return {
        toLocal(coord) {
          const x = wrap(coord[0] - center.lng) * scaleX;
          return [x, (mercatorY(coord[1]) - originY) * scale, wrap(coord[0]), coord[1]];
        },
        toMap(p) {
          return [center.lng + p[0] / scaleX, p[3] ?? Math.atan(Math.sinh(p[1] / scale + originY)) / radians];
        },
        toGeo(p) {
          const coord = this.toMap(p);
          return [p[2] ?? wrap(coord[0]), coord[1]];
        },
      };
    }

    function describe(feature) {
      const p = feature.properties || {};
      const type = String(p.class || p.highway || "");
      const subtype = String(p.subclass || p.highway || "");
      const kind = walks.has(type) || (roads.has(type) && walks.has(subtype)) ? "walkway" :
        roads.has(type.replace(/_link$/, "")) ? "road" : null;
      if (!kind) return null;
      const level = Number(p.layer ?? p.level ?? 0) || 0;
      const flagged = value => value === true || value === "yes" || value === 1 || value === "1";
      const structure = p.brunnel || (flagged(p.bridge) ? "bridge" : flagged(p.tunnel) ? "tunnel" : "");
      return { kind, type, subtype, grade: `${structure}:${level}`, id: feature.id, name: p.name || p.ref || "" };
    }

    // During refinement scan the corridor between the two touches, instead
    // of discarding the first half of a long road as the camera moves.
    function searchBounds(anchor = [0, 0], margin = queryMargin) {
      return {
        left: Math.min(0, anchor[0]) - margin, right: Math.max(0, anchor[0]) + margin,
        bottom: Math.min(0, anchor[1]) - margin, top: Math.max(0, anchor[1]) + margin,
      };
    }

    function contains(bounds, node, margin = 0) {
      return node[0] >= bounds.left - margin && node[0] <= bounds.right + margin &&
        node[1] >= bounds.bottom - margin && node[1] <= bounds.top + margin;
    }

    function partBounds(nodes) {
      const bounds = { left: Infinity, right: -Infinity, bottom: Infinity, top: -Infinity };
      for (const [x, y] of nodes) {
        bounds.left = Math.min(bounds.left, x);
        bounds.right = Math.max(bounds.right, x);
        bounds.bottom = Math.min(bounds.bottom, y);
        bounds.top = Math.max(bounds.top, y);
      }
      return bounds;
    }

    function localParts(features, frame, bounds, matchingTags) {
      const parts = [];
      for (const feature of features) {
        const geometry = feature?.geometry;
        const lines = geometry?.type === "LineString" ? [geometry.coordinates] : geometry?.type === "MultiLineString" ? geometry.coordinates : null;
        if (!Array.isArray(lines)) continue;
        const tags = describe(feature);
        if (!tags || (matchingTags && continuation(matchingTags, tags) < 0)) continue;
        for (const line of lines) {
          if (!Array.isArray(line)) continue;
          let nodes = [], previous;
          const append = () => {
            if (nodes.length > 1) parts.push({ nodes, tags, bounds: partBounds(nodes) });
            nodes = [];
          };
          for (const coord of line) {
            const next = valid(coord) ? frame.toLocal(coord) : null;
            // Drop distant fragments and the false chord on the opposite world copy.
            if (previous && next && Math.abs(next[0] - previous[0]) < 1000000 &&
                Math.min(previous[0], next[0]) <= bounds.right && Math.max(previous[0], next[0]) >= bounds.left &&
                Math.min(previous[1], next[1]) <= bounds.top && Math.max(previous[1], next[1]) >= bounds.bottom) {
              if (!nodes.length) nodes.push(previous);
              if (distance(nodes.at(-1), next) > 0.005) nodes.push(next);
            } else {
              append();
            }
            previous = next;
          }
          append();
        }
      }
      return parts;
    }

    // Index the part envelopes once per tile snapshot. Searching the next
    // join on a long street must not scan thousands of unrelated roads.
    function partIndex(parts) {
      function build(entries) {
        const bounds = { left: Infinity, right: -Infinity, bottom: Infinity, top: -Infinity };
        for (const entry of entries) {
          const box = entry.part.bounds;
          bounds.left = Math.min(bounds.left, box.left);
          bounds.right = Math.max(bounds.right, box.right);
          bounds.bottom = Math.min(bounds.bottom, box.bottom);
          bounds.top = Math.max(bounds.top, box.top);
        }
        if (entries.length <= 12) return { bounds, entries };
        const horizontal = bounds.right - bounds.left >= bounds.top - bounds.bottom;
        const center = ({ part: { bounds: box } }) => horizontal ? box.left + box.right : box.bottom + box.top;
        entries.sort((a, b) => center(a) - center(b));
        const middle = entries.length >> 1;
        return { bounds, left: build(entries.slice(0, middle)), right: build(entries.slice(middle)) };
      }
      const tree = build(parts.map((part, order) => ({ part, order })));
      return (point, margin) => {
        const found = [];
        function visit(node) {
          if (!contains(node.bounds, point, margin)) return;
          if (node.entries) {
            for (const entry of node.entries) {
              if (contains(entry.part.bounds, point, margin)) found.push(entry);
            }
          } else {
            visit(node.left);
            visit(node.right);
          }
        }
        visit(tree);
        // Preserve the source order when two equally close paths tie.
        return found.sort((a, b) => a.order - b.order).map(entry => entry.part);
      };
    }

    function nearest(nodes, point, map, frame, pixels, metres) {
      let best;
      for (let i = 1; i < nodes.length; i++) {
        const a = nodes[i - 1], b = nodes[i];
        if (distance(mix(a, b, position([0, 0], a, b)), [0, 0]) > metres) continue;
        // Keep projection endpoints near the touch even when a long edge exits
        // the visible ground plane at high pitch.
        const span = metres * 3 / distance(a, b);
        const middle = position([0, 0], a, b);
        const pn = mix(a, b, middle - span), qn = mix(a, b, middle + span);
        const p = map.project(frame.toMap(pn)), q = map.project(frame.toMap(qn));
        const first = [p.x, p.y], last = [q.x, q.y];
        const onScreen = mix(first, last, position(point, first, last));
        const screenDistance = distance(point, onScreen);
        if (!Number.isFinite(screenDistance) || screenDistance > pixels || (best && screenDistance > best.pixels)) continue;
        // A screen-space fraction is not the same as a ground-space fraction at pitch.
        const ll = map.unproject(onScreen);
        if (!Number.isFinite(ll.lng) || !Number.isFinite(ll.lat) || Math.abs(ll.lat) > 85) continue;
        const t = position(frame.toLocal([ll.lng, ll.lat]), a, b);
        const node = mix(a, b, t);
        const ground = Math.hypot(node[0], node[1]);
        if (ground <= metres && (!best || screenDistance < best.pixels || ground < best.ground)) {
          best = { i, t, node, pixels: screenDistance, ground };
        }
      }
      return best;
    }

    function continuation(tags, next) {
      const sameId = Boolean(tags.id && tags.id === next.id);
      const sameName = tags.name && tags.name === next.name;
      if (tags.kind !== next.kind || tags.grade !== next.grade ||
          (tags.type !== next.type && !sameId && !sameName) ||
          (tags.subtype && next.subtype && tags.subtype !== next.subtype) ||
          (tags.name && next.name && tags.name !== next.name)) return -1;
      return sameId ? 2 : sameName ? 1 : 0;
    }

    function joinAt(nodes, search, used, tags, bounds) {
      const tail = nodes.at(-1), prior = nodes.at(-2);
      if (!contains(bounds, tail)) return null;
      const tangent = subtract(tail, prior), tangentLength = Math.hypot(...tangent);
      let best, competing;
      for (const part of search(tail, 0.6)) {
        if (used.has(part)) continue;
        const identity = continuation(tags, part.tags);
        if (identity < 0) continue;
        const tolerance = identity === 2 ? 0.6 : jointTolerance;
        if (!contains(part.bounds, tail, tolerance)) continue;
        let candidate;
        for (let i = 1; i < part.nodes.length; i++) {
          const a = part.nodes[i - 1], b = part.nodes[i];
          const edge = subtract(b, a), length = Math.hypot(...edge);
          const t = position(tail, a, b), hit = mix(a, b, t);
          const gap = distance(tail, hit);
          if (gap > tolerance) continue;
          const cosine = dot(tangent, edge) / tangentLength / length;
          const forward = cosine > 0;
          const angle = Math.abs(cosine);
          const ahead = (forward ? 1 - t : t) * length;
          if (ahead < 0.05) continue;
          const behind = (forward ? t : 1 - t) * length;
          const back = behind > 0.05 ? (forward ? a : b) : part.nodes[forward ? i - 2 : i + 1];
          if (back) {
            const backLength = distance(hit, back);
            const probe = Math.min(3, tangentLength, backLength);
            const incoming = mix(prior, tail, 1 - probe / tangentLength);
            const overlap = mix(hit, back, probe / backLength);
            if (distance(incoming, overlap) > tolerance || (angle < 0.35 && probe < 1)) continue;
          } else if (gap > jointTolerance || angle < (identity === 2 ? 0.55 : 0.82)) continue;
          const score = gap + (1 - angle) * 2 - identity * 0.5;
          if (!candidate || score < candidate.score) {
            candidate = { part, score, index: forward ? i : i - 1, step: forward ? 1 : -1 };
          }
        }
        if (candidate && (!best || candidate.score < best.score)) {
          competing = best;
          best = candidate;
        } else if (candidate && (!competing || candidate.score < competing.score)) competing = candidate;
      }
      if (best && competing && competing.score - best.score < 0.2) {
        // Buffered copies can end at different distances. Two genuinely different
        // continuations at the same junction are ambiguous without a useful ID.
        const direction = result => {
          const edge = subtract(result.part.nodes[result.index], tail);
          const length = Math.hypot(...edge);
          return [edge[0] / length, edge[1] / length];
        };
        if (dot(direction(best), direction(competing)) < 0.97) return null;
      }
      return best;
    }

    function extend(seed, search, bounds) {
      const nodes = [...seed.nodes];
      const used = new Set([seed]);
      const tags = { ...seed.tags };
      for (let side = 0; side < 2; side++) {
        for (let count = 0; count < maxJoins; count++) {
          const match = joinAt(nodes, search, used, tags, bounds);
          if (!match) break;
          const next = match.part.nodes;
          for (let i = match.index; i >= 0 && i < next.length; i += match.step) {
            if (distance(nodes.at(-1), next[i]) > 0.005) nodes.push(next[i]);
          }
          // Once an unnamed seed joins a named street, keep that name in
          // both directions and during later map movement.
          tags.name ||= match.part.tags.name;
          used.add(match.part);
        }
        nodes.reverse();
      }
      return { nodes, used, tags };
    }

    function lengths(nodes) {
      const meters = [0];
      for (let i = 1; i < nodes.length; i++) meters.push(meters.at(-1) + distance(nodes[i - 1], nodes[i]));
      return meters;
    }

    function arcPosition(hit, meters) {
      return meters[hit.i - 1] + hit.t * (meters[hit.i] - meters[hit.i - 1]);
    }

    function locate(nodes, point) {
      let best;
      for (let i = 1; i < nodes.length; i++) {
        const t = position(point, nodes[i - 1], nodes[i]);
        const node = mix(nodes[i - 1], nodes[i], t);
        const gap = distance(point, node);
        if (!best || gap < best.gap) best = { i, t, node, gap };
      }
      return best;
    }

    function sharedJunction(original, alternative, firstTouch, anchor) {
      const reach = 0.55;
      let junction, closest = reach;
      for (let i = 1; i < original.length; i++) {
        const a = original[i - 1], b = original[i];
        if (distance(anchor, mix(a, b, position(anchor, a, b))) > reach) continue;
        const edge = subtract(b, a), length = distance(a, b);
        for (let j = 1; j < alternative.length; j++) {
          const c = alternative[j - 1], d = alternative[j];
          if (distance(firstTouch, mix(c, d, position(firstTouch, c, d))) > closest) continue;
          const other = subtract(d, c), otherLength = distance(c, d);
          const determinant = cross(edge, other);
          if (Math.abs(determinant) < length * otherLength * 0.42) continue;
          const relative = subtract(c, a);
          const along = cross(relative, other) / determinant, across = cross(relative, edge) / determinant;
          const slop = jointTolerance / length, otherSlop = jointTolerance / otherLength;
          if (along < -slop || along > 1 + slop || across < -otherSlop || across > 1 + otherSlop) continue;
          const onOriginal = mix(a, b, along), onAlternative = mix(c, d, across);
          if (Math.min(distance(onOriginal, a), distance(onOriginal, b), distance(onAlternative, c), distance(onAlternative, d)) > jointTolerance ||
              distance(onOriginal, onAlternative) > jointTolerance || distance(onOriginal, anchor) > reach ||
              distance(onOriginal, firstTouch) > reach) continue;
          const gap = distance(onAlternative, firstTouch);
          if (gap <= closest) {
            closest = gap;
            junction = onAlternative;
          }
        }
      }
      return junction;
    }

    function intersections(chain, parts, meters, anchor) {
      let low = Math.max(0, anchor - previewReach);
      let high = Math.min(meters.at(-1), anchor + previewReach);
      let onJunction = false;
      for (const part of parts) {
        if (chain.used.has(part) || part.tags.kind !== chain.tags.kind || part.tags.grade !== chain.tags.grade) continue;
        for (let i = 1; i < chain.nodes.length; i++) {
          if (meters[i] < low || meters[i - 1] > high) continue;
          const a = chain.nodes[i - 1], b = chain.nodes[i];
          const edge = subtract(b, a), length = meters[i] - meters[i - 1];
          for (let j = 1; j < part.nodes.length; j++) {
            const c = part.nodes[j - 1], d = part.nodes[j];
            const other = subtract(d, c), otherLength = Math.hypot(...other);
            const determinant = cross(edge, other);
            if (Math.abs(determinant) < length * otherLength * 0.42) continue;
            const relative = subtract(c, a);
            const along = cross(relative, other) / determinant;
            const across = cross(relative, edge) / determinant;
            const alongSlop = jointTolerance / length, acrossSlop = jointTolerance / otherLength;
            if (along < -alongSlop || along > 1 + alongSlop || across < -acrossSlop || across > 1 + acrossSlop) continue;
            const t = clamp(along, 0, 1), hit = mix(a, b, t);
            const adjacent = t * length <= jointTolerance ? chain.nodes[i - 2] :
              (1 - t) * length <= jointTolerance ? chain.nodes[i + 1] : null;
            if (adjacent) {
              const reaches = [c, d].some(end => {
                const probe = Math.min(2, distance(end, hit), distance(adjacent, hit));
                if (probe < 0.5) return false;
                const branch = mix(hit, end, probe / distance(hit, end));
                return distance(branch, mix(hit, adjacent, probe / distance(hit, adjacent))) <= jointTolerance;
              });
              if (reaches) continue;
            }
            const cut = meters[i - 1] + t * length;
            if (cut < anchor - jointTolerance) low = Math.max(low, cut);
            else if (cut > anchor + jointTolerance) high = Math.min(high, cut);
            else onJunction = true;
          }
        }
      }
      if (onJunction) {
        if (anchor - low > high - anchor) high = anchor;
        else low = anchor;
      }
      return [low, high];
    }

    function simplify(nodes, tolerance) {
      const keep = new Set([0, nodes.length - 1]);
      const stack = [[0, nodes.length - 1]];
      while (stack.length) {
        const [first, last] = stack.pop();
        const a = nodes[first], b = nodes[last];
        let furthest = -1, max = tolerance;
        for (let i = first + 1; i < last; i++) {
          const p = nodes[i], gap = distance(p, mix(a, b, position(p, a, b)));
          if (gap > max) {
            furthest = i;
            max = gap;
          }
        }
        if (furthest < 0) continue;
        keep.add(furthest);
        stack.push([first, furthest], [furthest, last]);
      }
      return nodes.filter((_, i) => keep.has(i));
    }

    function section(nodes, meters, start, end, frame) {
      if (Math.abs(end - start) < 0.75) return null;
      const low = Math.min(start, end), high = Math.max(start, end);
      let clipped = [];
      for (let i = 1; i < nodes.length && meters[i - 1] <= high; i++) {
        const from = meters[i - 1], to = meters[i];
        if (to < low) continue;
        if (!clipped.length) clipped.push(mix(nodes[i - 1], nodes[i], (low - from) / (to - from)));
        const next = mix(nodes[i - 1], nodes[i], (high - from) / (to - from));
        if (distance(clipped.at(-1), next) > 0.005) clipped.push(next);
      }
      if (clipped.length > 128) {
        const original = clipped;
        for (const tolerance of [0.12, 0.25, 0.5]) {
          clipped = simplify(original, tolerance);
          if (clipped.length <= 128) break;
        }
      }
      if (clipped.length > 128 || clipped.length < 2) return null;
      if (start > end) clipped.reverse();
      return clipped.map(node => frame.toGeo(node));
    }

    function pick(map, point, features, { mode = "auto", previous, maxPixels = 24, maxMeters = 14 } = {}) {
      if (!point || !Number.isFinite(point.x) || !Number.isFinite(point.y)) return null;
      const touch = [point.x, point.y];
      const center = map.unproject(touch);
      if (!Number.isFinite(center.lng) || !Number.isFinite(center.lat) || Math.abs(center.lat) > 85) return null;
      const prior = previous && history.get(previous);
      if (previous && (!prior || (mode !== "auto" && mode !== prior.tags.kind))) return null;
      const frame = plane(center);
      const anchorPoint = prior ? frame.toLocal(previous.anchor) : undefined;
      if (anchorPoint && Math.hypot(anchorPoint[0], anchorPoint[1]) > refineReach + maxMeters) return null;
      const bounds = searchBounds(anchorPoint, queryMargin + maxMeters);
      const parts = localParts(features || [], frame, bounds);
      const search = partIndex(parts);
      let best, bestPart;
      for (const part of search([0, 0], maxMeters)) {
        if (part.tags.kind !== (prior?.tags.kind ?? mode) && (prior || mode !== "auto")) continue;
        const hit = nearest(part.nodes, touch, map, frame, maxPixels, maxMeters);
        if (!hit || (best && (hit.pixels > best.pixels || (hit.pixels === best.pixels && hit.ground >= best.ground)))) continue;
        best = hit;
        bestPart = part;
      }
      const seed = prior ? { nodes: prior.coordinates.map(coord => frame.toLocal(coord)), tags: prior.tags } : bestPart;
      if (!seed) return null;
      let chain = extend(seed, search, bounds);
      let selected = nearest(chain.nodes, touch, map, frame, maxPixels, maxMeters);
      let anchor = previous?.anchor;
      if (prior?.firstTouch && bestPart?.tags.grade === prior.tags.grade &&
          (!selected || (best.pixels < selected.pixels && best.ground + 0.5 < selected.ground))) {
        const junction = sharedJunction(seed.nodes, bestPart.nodes, frame.toLocal(prior.firstTouch), frame.toLocal(anchor));
        if (junction) {
          chain = extend(bestPart, search, bounds);
          selected = nearest(chain.nodes, touch, map, frame, maxPixels, maxMeters);
          anchor = frame.toGeo(junction);
        }
      }
      if (!selected || (prior && best && selected.pixels > best.pixels + 0.8 && selected.ground > best.ground + 0.5)) return null;
      anchor ??= frame.toGeo(selected.node);
      const meters = lengths(chain.nodes);
      const at = arcPosition(selected, meters);
      const origin = prior && locate(chain.nodes, frame.toLocal(anchor));
      const start = origin && arcPosition(origin, meters);
      if (prior && Math.abs(start - at) > refineReach) return null;
      const [low, high] = prior ? [start, at] : intersections(chain, parts, meters, at);
      const coordinates = section(chain.nodes, meters, low, high, frame);
      if (!coordinates) return null;
      if (prior) coordinates[0] = anchor;
      const result = { coordinates, anchor, kind: seed.tags.kind };
      history.set(result, {
        coordinates: chain.nodes.map(node => frame.toGeo(node)), tags: chain.tags,
        firstTouch: prior ? null : [center.lng, center.lat],
      });
      return result;
    }

    // A tile may leave the viewport before the second tap. Retain the
    // connected road already seen so that moving the map along it does not
    // lose the first endpoint. Only the current draft owns this geometry.
    function remember(previous, features) {
      const prior = history.get(previous);
      if (!prior || !features.length) return;
      const [lng, lat] = previous.anchor;
      const frame = plane({ lng, lat });
      const bounds = searchBounds(undefined, refineReach + queryMargin);
      const parts = localParts(features, frame, bounds, prior.tags);
      const seed = { nodes: prior.coordinates.map(coord => frame.toLocal(coord)), tags: prior.tags };
      const chain = extend(seed, partIndex(parts), bounds);
      if (chain.used.size <= 1) return;
      // Preserve detail for the 128 stored vertices, while bounding the
      // transient chain accumulated from many tiles during panning.
      const nodes = chain.nodes.length > 2048 ? simplify(chain.nodes, 0.12) : chain.nodes;
      if (nodes.length <= 8192) {
        prior.coordinates = nodes.map(node => frame.toGeo(node));
        prior.tags = chain.tags;
      }
    }

    // The editor previews the same transportation classes the picker accepts.
    // Keep rail, ferry and area geometries out even when they share the tile.
    const type = ["coalesce", ["get", "class"], ["get", "highway"], ""];
    const classes = [...walks, ...roads, ...Array.from(roads, value => value + "_link")];
    const filter = ["all", ["==", ["geometry-type"], "LineString"],
      ["in", type, ["literal", classes]]];
    return { pick, remember, filter };
  })();

  function install({ map, host, storage, begin, finish }) {
    const document = root.document;
    const store = createStore(storage);
    let published = null, context = null, surface = null, detail = null, list = null, addButton = null;
    let restoreTapZoom = false;
    let roadDirty = false, roadTimer;

    function node(tag, className, content = "") {
      const element = document.createElement(tag);
      element.className = className;
      element.textContent = content;
      return element;
    }

    function button(label, action, className = "secondary-button") {
      const result = node("button", className, label);
      result.type = "button";
      result.dataset.skateAction = action;
      return result;
    }

    function swatch(label, color, kind) {
      const result = node("span", "skate-swatch", label);
      result.style.setProperty("--skate-color", color);
      if (kind) result.dataset.kind = kind;
      return result;
    }

    function summary(segment) {
      const { label, color } = qualities[segment.quality];
      return swatch(`${kinds[segment.kind]} · ${label.toLowerCase()} · ${lengthLabel(segment.points)}`, color, segment.kind);
    }

    function updateSaved() {
      const active = context;
      if (!active || active.signal.aborted) return;
      const exclude = surface?.mode === "edit" ? surface.original?.id || null : null;
      const segments = store.list();
      if (published?.segments === segments && published.exclude === exclude) return;
      try {
        for (const kind of Object.keys(kinds)) {
          active.setGeoJson(kind, lineData(segments, kind, exclude), { colorProperty: "color", opacity: .96, geometryTolerance: .1 });
          const line = `module-skate:${kind}-line`;
          map.setPaintProperty(line, "line-width", lineWidth);
          if (kind === "road") map.setPaintProperty(line, "line-dasharray", roadDash);
        }
        published = { segments, exclude };
      } catch (error) {
        if (!active.signal.aborted) active.reportError(error.message);
      }
    }

    function overlayData() {
      const segment = surface.segment;
      const { points, quality } = segment;
      const color = qualities[quality]?.color || "#4672c7";
      const features = points.length >= 2 ? [lineFeature(points, { color })] : [];
      if (surface.mode === "edit" && surface.stage === "points") {
        const snap = surface.snapped;
        const marks = points.length >= 2 ? [points[0], points.at(-1)] : [];
        marks.forEach(point => features.push(feature("Point", point, { color, anchor: false })));
        if (snap && !surface.refined) {
          features.push(feature("Point", snap.anchor, { color: "#22364f", anchor: true }));
        }
      }
      return collection(features);
    }

    function updateGuides() {
      const choosing = surface.mode === "edit" && surface.stage === "points";
      if (!choosing || !map.getSource("openmaptiles")) {
        if (map.getLayer(guides)) map.removeLayer(guides);
        return;
      }
      // Reuse the on-device vector tiles. No parallel GeoJSON copy or network
      // query is needed while panning, even in a dense pedestrian area.
      const opacity = surface.snapped ? .28 : .58;
      if (map.getLayer(guides)) {
        if (map.getPaintProperty(guides, "line-opacity") !== opacity) map.setPaintProperty(guides, "line-opacity", opacity);
        return;
      }
      map.addLayer({
        id: guides, type: "line", source: "openmaptiles", "source-layer": "transportation",
        minzoom: 14, filter: skateGeometry.filter,
        layout: { "line-cap": "round", "line-join": "round" },
        paint: {
          "line-color": getComputedStyle(document.documentElement).getPropertyValue("--accent").trim() || "#4672c7",
          "line-width": ["interpolate", ["linear"], ["zoom"], 14, 1, 17, 2.5, 20, 4],
          "line-opacity": opacity,
        },
      }, map.getLayer("module-anchor") ? "module-anchor" : overlayCasing);
    }

    function updateOverlay() {
      if (!surface) return;
      const source = map.getSource(overlaySource);
      if (!source && !map.getStyle()) return;
      const data = overlayData();
      if (source) source.setData(data);
      else {
        map.addSource(overlaySource, { type: "geojson", data, tolerance: .1 });
        const filter = ["==", ["geometry-type"], "LineString"];
        const layout = { "line-cap": "round", "line-join": "round" };
        const before = map.getLayer("route-points-anchor") ? "route-points-anchor" : undefined;
        map.addLayer({ id: overlayCasing, source: overlaySource, type: "line", filter, layout,
          paint: { "line-color": "#ffffff", "line-width": 9, "line-opacity": .9 } }, before);
        map.addLayer({ id: overlayLine, source: overlaySource, type: "line", filter, layout,
          paint: { "line-color": ["get", "color"], "line-width": 5.5 } }, before);
        map.addLayer({ id: overlayPoints, source: overlaySource, type: "circle", filter: ["==", ["geometry-type"], "Point"],
          paint: { "circle-color": ["get", "color"], "circle-radius": ["case", ["==", ["get", "anchor"], true], 6, 4],
            "circle-stroke-color": "#ffffff", "circle-stroke-width": 1.75, "circle-pitch-alignment": "viewport" } }, before);
      }
      updateGuides();
      map.setPaintProperty(overlayLine, "line-dasharray", surface.segment.kind === "road" && !surface.snapped ? roadDash : null);
    }

    function panelActions(...buttons) {
      const actions = node("div", "skate-panel-actions");
      actions.append(...buttons);
      return actions;
    }

    function options(group, caption, values, active) {
      const area = node("fieldset", "skate-panel-field");
      area.append(node("legend", "", caption));
      const choices = node("div", "skate-choices");
      for (const [value, label, color] of values) {
        const field = node("label", "skate-choice");
        const input = document.createElement("input");
        input.type = "radio";
        input.name = group;
        input.value = value;
        input.checked = active === value;
        field.append(input, color ? swatch(label, color) : node("span", "", label));
        choices.append(field);
      }
      area.append(choices);
      return area;
    }

    function updateTapZoom() {
      const choosing = surface?.mode === "edit" && surface.stage === "points" && !surface.confirm;
      if (choosing && map.doubleClickZoom?.isEnabled()) {
        restoreTapZoom = true;
        map.doubleClickZoom.disable();
      } else if (!choosing && restoreTapZoom) {
        restoreTapZoom = false;
        map.doubleClickZoom.enable();
      }
    }

    function render() {
      updateTapZoom();
      const { mode, stage, segment, original, history, confirm, conflict, snapped } = surface;
      const title = confirm === "delete" ? "Удалить участок?" : confirm ? "Сбросить изменения?"
        : mode === "view" ? "Покрытие для скейта" : original ? "Правка участка" : "Новый участок";
      const heading = node("h2", "", title);
      heading.id = "skate-panel-title";
      const closeButton = button("×", "close", "skate-close");
      closeButton.setAttribute("aria-label", "Закрыть");
      const header = node("header", "skate-panel-head");
      header.append(heading, closeButton);
      panel.dataset.skateStage = confirm || (mode === "view" ? "view" : stage);
      panel.replaceChildren(header);
      if (confirm) {
        panel.append(panelActions(button("Назад", "cancel-confirm"),
          button(confirm === "delete" ? "Удалить" : "Сбросить", "confirm", "skate-danger")));
        if (confirm === "delete" && conflict) panel.querySelector('[data-skate-action="confirm"]').disabled = true;
      } else if (mode === "view") {
        panel.append(summary(segment));
        if (segment.note) panel.append(node("p", "skate-note", segment.note));
        panel.append(panelActions(button("Изменить", "edit", "primary-button")));
      } else if (stage === "points") {
        const guidance = node("p", "skate-guidance", pointHint());
        const progress = node("p", "skate-progress", pointProgress());
        progress.setAttribute("role", "status");
        const undo = button("Отменить", "undo");
        undo.disabled = !history.length;
        const next = button("Далее", "details", "primary-button");
        next.disabled = segment.points.length < 2;
        const reset = button("Очистить", "reset");
        reset.hidden = segment.points.length === 0;
        panel.append(progress, guidance, panelActions(undo, reset, next));
      } else {
        const noteLabel = node("label", "skate-note-field", "Заметка");
        const note = document.createElement("textarea");
        note.name = "note";
        note.rows = 1;
        note.maxLength = limits.note;
        note.value = segment.note;
        noteLabel.append(note);
        const kindField = snapped
          ? node("p", "skate-progress", pointProgress())
          : options("kind", "Где", Object.entries(kinds), segment.kind);
        panel.append(kindField,
          options("quality", "Покрытие", Object.entries(qualities).map(([value, { label, color }]) => [value, label, color]), segment.quality),
          noteLabel);
        const save = conflict ? button("Сохранить копию", "copy", "primary-button") : button("Сохранить", "save", "primary-button");
        save.disabled = !segment.quality;
        const remove = button("Удалить", "delete", "skate-danger");
        remove.hidden = !original || conflict;
        panel.append(panelActions(button("Границы", "points"), remove, save));
      }
      const problem = node("p", "skate-problem", surface.error || "");
      problem.setAttribute("role", "alert");
      problem.hidden = !surface.error;
      panel.append(problem);
    }

    function showError(message = "") {
      surface.error = message;
      const problem = panel.querySelector(".skate-problem");
      problem.textContent = message;
      problem.hidden = !message;
    }

    function pointHint() {
      if (!surface.snapped) return surface.segment.points.length
        ? "Коснитесь дороги или тротуара, чтобы заменить участок"
        : "Коснитесь дороги или тротуара на карте";
      return surface.refined
        ? "Коснитесь выбранной линии, чтобы сдвинуть конец"
        : "Коснитесь второго конца. Для длинного участка можно сдвинуть карту";
    }

    function pointProgress() {
      const { points, kind } = surface.segment;
      if (points.length < 2) return "";
      const length = lengthLabel(points);
      return surface.snapped ? `${kinds[kind]} · ${length}` : length;
    }

    function updatePointControls() {
      panel.querySelector(".skate-guidance").textContent = pointHint();
      panel.querySelector(".skate-progress").textContent = pointProgress();
      panel.querySelector('[data-skate-action="undo"]').disabled = !surface.history.length;
      panel.querySelector('[data-skate-action="reset"]').hidden = !surface.segment.points.length;
      panel.querySelector('[data-skate-action="details"]').disabled = surface.segment.points.length < 2;
      showError();
      updateOverlay();
      queueRoadRefresh();
    }

    function rememberPoints() {
      const { snapped, refined, segment, history } = surface;
      if (history.length >= limits.points) history.shift();
      history.push({ snapped, refined, points: segment.points, kind: segment.kind });
    }

    function resetPoints() {
      surface.segment.points = [];
      surface.snapped = null;
      surface.refined = false;
    }

    function roadFeatures() {
      return map.getSource("openmaptiles")
        ? map.querySourceFeatures("openmaptiles", { sourceLayer: "transportation" }) : [];
    }

    function choosingRoad() {
      return surface?.mode === "edit" && surface.stage === "points" && surface.snapped && !surface.confirm;
    }

    function clearRoadRefresh() {
      clearTimeout(roadTimer);
      roadTimer = undefined;
      roadDirty = false;
    }

    function rememberRoad() {
      const refresh = roadDirty && choosingRoad();
      clearRoadRefresh();
      if (refresh) skateGeometry.remember(surface.snapped, roadFeatures());
    }

    function queueRoadRefresh() {
      if (!choosingRoad()) return;
      roadDirty = true;
      // Retain newly loaded tiles even during continuous dragging. Idle
      // can be emitted for unrelated animated layers, so only scan once
      // per actual road-source or camera change.
      if (roadTimer === undefined) roadTimer = setTimeout(rememberRoad, 120);
    }

    function roadSourceChanged(event) {
      if (event.sourceId === "openmaptiles" && event.sourceDataType !== "idle" && event.sourceDataType !== "visibility") {
        queueRoadRefresh();
      }
    }

    function mapSelection(event) {
      const { snapped, segment } = surface;
      const features = roadFeatures();
      const selection = skateGeometry.pick(map, event.point, features, { previous: snapped });
      if (!selection) {
        showError(snapped ? "Не удалось соединить точки по той же линии. Продвиньтесь вдоль неё или сократите участок до 10 км"
          : "Линия не найдена. Приблизьте карту и коснитесь дороги или тротуара");
        return;
      }
      const points = selection.coordinates.reduce((track, position) => {
        const point = position.map(coordinate => Math.round(coordinate * 1e6) / 1e6);
        if (!track.length || !samePoint(point, track.at(-1))) track.push(point);
        return track;
      }, []);
      if (points.length < 2 || points.some(point => !validPoint(point))) {
        showError("Выберите точки дальше друг от друга");
        return;
      }
      if (points.length > limits.points) {
        showError("Уточните границы более короткого участка");
        return;
      }
      rememberPoints();
      surface.snapped = selection;
      surface.refined = Boolean(snapped);
      segment.points = points;
      segment.kind = selection.kind === "road" ? "road" : "sidewalk";
      updatePointControls();
    }

    function updateList() {
      if (!list) return;
      addButton.disabled = Boolean(store.readError) || store.list().length >= limits.segments;
      if (store.readError) {
        list.replaceChildren(node("p", "skate-problem", store.readError));
        return;
      }
      const segments = [...store.list()].sort((a, b) => b.updatedAt - a.updatedAt);
      const entries = segments.map(segment => {
        const row = button("", "locate", "skate-list-row");
        row.dataset.skateId = segment.id;
        row.append(summary(segment));
        if (segment.note) row.append(node("span", "skate-list-note", segment.note));
        return row;
      });
      if (!entries.length) entries.push(node("p", "skate-empty", "Сохранённых участков пока нет"));
      if (segments.length >= limits.segments) entries.unshift(node("p", "skate-empty", `Сохранено максимальное число участков (${limits.segments})`));
      list.replaceChildren(...entries);
    }

    function mount(detailNode) {
      if (!detailNode || detail === detailNode) return;
      detail = detailNode;
      const container = node("section", "skate-settings");
      addButton = button("Отметить участок", "add", "primary-button");
      addButton.dataset.skateAdd = "";
      addButton.addEventListener("click", add);
      const legend = node("div", "skate-legend");
      legend.setAttribute("aria-label", "Легенда покрытия");
      for (const { label, color } of Object.values(qualities)) legend.append(swatch(label, color));
      for (const [kind, label] of Object.entries(kinds)) legend.append(swatch(label, "var(--muted)", kind));
      list = node("div", "skate-list");
      list.addEventListener("click", event => {
        const segment = store.get(event.target.closest("[data-skate-id]")?.dataset.skateId);
        if (segment) view(segment, true);
      });
      container.append(addButton, legend, list);
      detail.append(container);
      updateList();
    }

    function fit(segment) {
      const [first] = segment.points;
      let western = first[0], southern = first[1], eastern = first[0], northern = first[1], near = first[0];
      for (const [lon, lat] of segment.points) {
        near = turnNear(lon, near);
        western = Math.min(western, near); eastern = Math.max(eastern, near);
        southern = Math.min(southern, lat); northern = Math.max(northern, lat);
      }
      const padding = { top: 28, bottom: 28, left: 24, right: 24 };
      const frame = map.getCanvas().getBoundingClientRect(), card = panel.getBoundingClientRect();
      if (card.width < frame.width * .62 && card.right >= frame.right - 48) {
        padding.right = Math.ceil(frame.right - card.left) + 16;
      } else {
        padding.bottom = Math.ceil(frame.bottom - card.top) + 16;
      }
      const eventData = { sloiOverview: "skate" };
      if (!root.SloiMapCamera.fitBounds(map, [[western, southern], [eastern, northern]], { padding, maxZoom: 19, eventData })) {
        map.easeTo({ center: [(western + eastern) / 2, (southern + northern) / 2], zoom: Math.max(map.getZoom(), 17) }, eventData);
      }
    }

    function open(next) {
      const wasOpen = Boolean(surface);
      if (!wasOpen && begin?.() === false) return false;
      surface = next;
      panel.hidden = false;
      panel.inert = false;
      render();
      updateOverlay();
      updateSaved();
      panel.focus({ preventScroll: true });
      return true;
    }

    function view(segment, locate) {
      if (open({ mode: "view", segment }) && locate) fit(segment);
    }

    function edit(original) {
      const segment = original ? { ...original } : { id: "", kind: "sidewalk", quality: "", note: "", points: [] };
      return open({ mode: "edit", stage: original ? "details" : "points", original, segment, history: [] });
    }

    function add() {
      refreshStorage();
      if (surface || store.readError || store.list().length >= limits.segments) return false;
      return edit(null);
    }

    function close() {
      if (!surface) return;
      const wasEditing = surface.mode === "edit";
      surface = null;
      clearRoadRefresh();
      updateTapZoom();
      panel.hidden = true;
      panel.inert = false;
      panel.replaceChildren();
      for (const id of [overlayPoints, overlayLine, overlayCasing, guides]) if (map.getLayer(id)) map.removeLayer(id);
      if (map.getSource(overlaySource)) map.removeSource(overlaySource);
      if (wasEditing) updateSaved();
      finish?.();
    }

    function back() {
      if (!surface) return false;
      if (surface.pending) return true;
      if (surface.confirm) {
        surface.confirm = null;
        render();
        panel.focus({ preventScroll: true });
      } else {
        const { segment, original } = surface;
        const dirty = surface.mode === "edit" && (original
          ? segment.kind !== original.kind || segment.quality !== original.quality ||
            segment.note !== original.note || segment.points !== original.points
          : segment.points.length > 0);
        if (dirty) {
          surface.confirm = "discard";
          surface.error = "";
          render();
          panel.querySelector('[data-skate-action="cancel-confirm"]').focus({ preventScroll: true });
        } else close();
      }
      return true;
    }

    function makeId() {
      let id;
      do {
        id = root.crypto?.randomUUID?.() || `skate-${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`;
      } while (store.get(id));
      return id;
    }

    function refreshStorage() {
      if (!store.reload()) return;
      updateList();
      updateSaved();
    }

    function mutate(operation, done) {
      const current = surface;
      if (current.pending) return;
      current.pending = true;
      panel.inert = true;
      const run = () => { if (surface === current) operation(); };
      const settle = error => {
        updateList();
        if (surface !== current) { updateSaved(); return; }
        current.pending = false;
        panel.inert = false;
        if (!error) { done(); return; }
        updateSaved();
        if (error instanceof EditConflict) {
          current.conflict = true;
          current.error = error.message;
          render();
          panel.focus({ preventScroll: true });
        } else showError(error.message);
      };
      const locks = root.navigator?.locks;
      if (typeof locks?.request === "function") {
        // Web Locks serialize the read, conflict check and write across browser tabs of this origin.
        try { locks.request(storageKey, run).then(() => settle(), settle); }
        catch (error) { settle(error); }
      } else {
        try { run(); }
        catch (error) { settle(error); return; }
        settle();
      }
    }

    function save(copy = false) {
      const current = surface;
      let id;
      mutate(() => {
        id = copy || !current.segment.id ? makeId() : current.segment.id;
        store.save({ ...current.segment, id, updatedAt: Date.now(), note: current.segment.note.trim() },
          copy ? null : current.original || null);
      }, () => view(store.get(id), false));
    }

    function act(event) {
      if (!surface) return;
      const action = event.target.closest("[data-skate-action]")?.dataset.skateAction;
      switch (action) {
        case "close":
        case "cancel-confirm": back(); break;
        case "edit": edit(surface.segment); break;
        case "details":
        case "points":
          surface.stage = action;
          surface.error = "";
          render();
          updateOverlay();
          queueRoadRefresh();
          panel.focus({ preventScroll: true });
          break;
        case "undo": {
          const { points, kind, ...state } = surface.history.pop();
          Object.assign(surface, state);
          surface.segment.points = points;
          surface.segment.kind = kind;
          updatePointControls();
          break;
        }
        case "reset":
          rememberPoints();
          resetPoints();
          updatePointControls();
          break;
        case "save": save(); break;
        case "copy": save(true); break;
        case "delete":
          surface.confirm = "delete";
          surface.error = "";
          render();
          panel.querySelector('[data-skate-action="cancel-confirm"]').focus({ preventScroll: true });
          break;
        case "confirm":
          if (surface.confirm === "delete") {
            if (!surface.conflict) mutate(() => store.remove(surface.segment.id, surface.original), close);
          } else close();
          break;
      }
    }

    function tap(event, features = []) {
      if (surface?.mode === "edit") {
        if (surface.confirm || surface.pending || surface.stage !== "points") return true;
        mapSelection(event);
        return true;
      }
      const ids = new Set(features.filter(item => lineLayers.includes(item.layer?.id)).map(item => item.properties?.skateId));
      let best = null, nearest = Infinity;
      for (const id of ids) {
        const segment = store.get(id);
        if (!segment) continue;
        const distance = distanceToLine(map, event, segment.points);
        if (distance < nearest) { best = segment; nearest = distance; }
      }
      if (best) { view(best, false); return true; }
      if (surface) { close(); return true; }
      return false;
    }

    const panel = node("section", "skate-panel");
    panel.hidden = true;
    panel.tabIndex = -1;
    panel.setAttribute("aria-labelledby", "skate-panel-title");
    panel.addEventListener("click", act);
    panel.addEventListener("input", event => {
      if (surface?.mode === "edit" && event.target.name === "note") surface.segment.note = event.target.value;
    });
    panel.addEventListener("change", event => {
      if (surface?.mode !== "edit") return;
      const { name, value } = event.target;
      if (name === "kind" && Object.hasOwn(kinds, value)) surface.segment.kind = value;
      else if (name === "quality" && Object.hasOwn(qualities, value)) {
        surface.segment.quality = value;
        panel.querySelector('[data-skate-action="save"], [data-skate-action="copy"]').disabled = false;
      } else return;
      showError();
      updateOverlay();
    });
    host.register(manifest, activeContext => {
      context = activeContext;
      published = null;
      updateSaved();
      if (!activeContext.signal.aborted && store.readError) activeContext.reportWarning(store.readError);
      return () => { if (context === activeContext) context = published = null; };
    });
    document.body.append(panel);
    function incoming(event) {
      if (event.key === storageKey || event.key === null) refreshStorage();
    }
    root.addEventListener("storage", incoming);
    map.on("style.load", updateOverlay);
    map.on("style.load", queueRoadRefresh);
    map.on("moveend", queueRoadRefresh);
    map.on("sourcedata", roadSourceChanged);
    map.on("idle", rememberRoad);
    function dispose() {
      root.removeEventListener("storage", incoming);
      map.off("style.load", updateOverlay);
      map.off("style.load", queueRoadRefresh);
      map.off("moveend", queueRoadRefresh);
      map.off("sourcedata", roadSourceChanged);
      map.off("idle", rememberRoad);
      close();
      panel.remove();
    }
    return Object.freeze({ mount, add, active: () => Boolean(surface), back, close, tap, dispose });
  }

  root.SloiSkate = Object.freeze({
    install, lineLayers, createStore, pickGeometry: skateGeometry.pick, rememberGeometry: skateGeometry.remember,
  });
})(typeof window !== "undefined" ? window : globalThis);
