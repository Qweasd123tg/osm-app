(function (root) {
  "use strict";

  const model = root.SloiWindField;
  const maxScale = 150;
  const RAD = Math.PI / 180;
  function footprint(feature, parts) {
    const geometry = feature.geometry, p = feature.properties || {};
    const top = Number(p.render_height ?? p.height ?? 10);
    const base = Number(p.render_min_height ?? p.min_height ?? 0);
    if (!(top > base) || p.hide_3d === true) return;
    if (geometry?.type === "Polygon") parts.push({ rings: geometry.coordinates, top, base });
    if (geometry?.type === "MultiPolygon") {
      for (const rings of geometry.coordinates) parts.push({ rings, top, base });
    }
  }

  // Obtain the same footprints used by the local city, shadow and vector
  // layers, including holes and the heights of building parts. Never initiate
  // a building download or a reverse geocoding request from the worker.
  function collect(map, localFeatures, grid) {
    const parts = [];
    const batches = localFeatures(grid);
    // Vector tiles can still cover the other side of a city-pack boundary.
    // Rasterisation unions overlapping parts rather than summing heights.
    if (map.getSource("openmaptiles")) {
      batches.push(map.querySourceFeatures("openmaptiles", { sourceLayer: "building" }));
    }
    for (const features of batches) {
      for (const feature of features) {
        if (parts.length >= 6000) return parts;
        footprint(feature, parts);
      }
    }
    return parts;
  }

  function roadNear(map, point) {
    if (!map.getSource("openmaptiles")) return null;
    const mx = 111320 * Math.cos(point.lat * RAD), my = 111320;
    const lines = map.querySourceFeatures("openmaptiles", { sourceLayer: "transportation_name" });
    let min = 30 * 30, best = null;
    for (const feature of lines) {
      const p = feature.properties;
      const name = p["name:ru"] || p.name || p.name_ru;
      if (!name || typeof name !== "string" || ["rail", "transit"].includes(p.class)) continue;
      const geometry = feature.geometry;
      const paths = geometry.type === "MultiLineString" ? geometry.coordinates :
        geometry.type === "LineString" ? [geometry.coordinates] : [];
      for (const path of paths) {
        for (let i = 1; i < path.length; i++) {
          const [a, b] = path[i - 1], [c, d] = path[i];
          const x = (a - point.lng) * mx, y = (point.lat - b) * my;
          const dx = (c - a) * mx, dy = (b - d) * my;
          const square = dx * dx + dy * dy;
          if (square < 1) continue;
          const t = Math.max(0, Math.min(1, -(x * dx + y * dy) / square));
          const distance = (x + dx * t) ** 2 + (y + dy * t) ** 2;
          if (distance < min) {
            min = distance;
            best = { name: name.slice(0, 110), u: dx / Math.sqrt(square), v: dy / Math.sqrt(square),
              lng: a + (c - a) * t, lat: b + (d - b) * t };
          }
        }
      }
    }
    return best;
  }

  function viewGrid(map, scale, economy) {
    const { lng, lat } = map.getCenter();
    const { clientWidth: w, clientHeight: h } = map.getCanvas();
    const bounds = map.getBounds();
    const width = (bounds.getEast() - bounds.getWest()) * 111320 * Math.cos(lat * RAD);
    const height = (bounds.getNorth() - bounds.getSouth()) * 111320;
    // A tilted screen sees farther above the centre. Offset the grid towards
    // that edge, while keeping the camera centre within the detailed region.
    const centre = bounds.getCenter(), reach = Math.max(w, h) * scale / 100 * 2.4;
    const cap = Math.min(1450, reach + 175);
    const x = width < cap ? centre.lng : lng;
    const y = height < cap ? centre.lat : lat;
    return model.grid(x, y, Math.min(cap, width + 175), Math.min(cap, height + 175), economy ? 116 : 180);
  }

  function create({ map, base, scale, economy, localFeatures, changed, covered }) {
    const renderer = root.SloiWindRender.create(map, covered);
    let worker = null, workerGrid = null, sequence = 0, pending = false, queued = null;
    let field = null, row = null, error = false, lastDirection, jobDirection;
    let revision = 0, lastRevision = -1;
    function invalidate() { revision++; }
    function clear() {
      sequence++;
      queued = row = field = workerGrid = null;
      pending = false;
      worker?.terminate(); worker = null;
      renderer.clear();
    }
    function fallback() {
      error = true; pending = false; queued = null;
      worker?.terminate(); worker = workerGrid = null;
      field = null;
      if (row && !map.isMoving()) renderer.paint(null, row, economy());
      changed();
    }
    function run(job) {
      try {
        if (!worker) {
          worker = new Worker(base + "wind-field.js");
          worker.onmessage = ({ data }) => {
            pending = false;
            if (queued) {
              const next = queued; queued = null;
              run(next);
              return;
            }
            if (sequence !== data.id || !row || map.isMoving()) return;
            field = data.field;
            lastDirection = jobDirection;
            renderer.paint(field, row, economy());
            changed();
          };
          worker.onerror = fallback;
        }
        const { id, grid, from } = job;
        const message = { id, from, economy: economy() };
        if (grid !== workerGrid) {
          message.grid = grid;
          message.footprints = collect(map, localFeatures, grid);
          workerGrid = grid;
        }
        pending = true;
        jobDirection = from;
        worker.postMessage(message);
      } catch (_) { fallback(); }
    }

    function paint(next) {
      const previousRow = row;
      row = next;
      if (!row || row.speed < .25 || scale() > maxScale || error) {
        clear();
        row = next;
        if (row) renderer.paint(null, row, economy());
        changed();
        return;
      }
      const g = viewGrid(map, scale(), economy());
      const known = field?.grid;
      const reusable = known && lastRevision === revision && Math.abs(known.cell - g.cell) < .1
        && Math.abs(known.width - g.width) < 3 && Math.abs(known.height - g.height) < 3
        && Math.abs(g.lng - known.lng) < 30 / 111320 / Math.cos(g.lat * RAD)
        && Math.abs(g.lat - known.lat) < 30 / 111320;
      if (reusable && lastDirection === row.from) {
        renderer.paint(field, row, economy());
        changed();
        return;
      }
      const previous = reusable && workerGrid;
      if (!previousRow || previousRow.from !== row.from) renderer.paint(null, row, economy());
      field = null;
      lastRevision = revision;
      const job = { id: ++sequence, grid: previous || g, from: row.from };
      if (pending) queued = job;
      else run(job);
      changed();
    }

    function reading(point, snap) {
      const location = point.wrap?.() || point;
      const road = scale() <= maxScale ? roadNear(map, location) : null;
      // Only the automatic first probe follows a nearby street. Explicit
      // taps always measure the actual point, including inside courtyards.
      if (snap && road) {
        const closest = { lng: road.lng + point.lng - location.lng, lat: road.lat };
        const a = map.project(point), b = map.project(closest);
        if (Math.hypot(a.x - b.x, a.y - b.y) < 75) point = closest;
      }
      const vector = field?.blocks ? model.sample(field, ...model.locate(field.grid, point.lng, point.lat)) : null;
      return { road, point, vector, pending, error, outside: field?.blocks && !vector, detail: scale() <= maxScale };
    }
    return {
      paint, clear, reading, invalidate, pause: renderer.pause,
      // Keep the last Mercator field while the camera is moving. A gesture
      // invalidates pending calculations, not the geometry under the finger.
      moving() { queued = null; sequence++; },
      destroy() { clear(); renderer.destroy(); },
    };
  }
  root.SloiWindOverlay = Object.freeze({ create, maxScale, roadNear, footprint, viewGrid });
})(window);
