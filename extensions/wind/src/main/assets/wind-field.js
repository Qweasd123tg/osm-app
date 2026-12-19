(function (root) {
  "use strict";

  // The solver runs once per district and wind direction, never per animation
  // frame. Coordinates are east and south, metres from the centre of the grid.
  const metre = 111320;
  const levels = [0, 3.5, 7, 13, 21, 33, 51, 81, 125];
  const n = levels.length - 1;
  const centres = levels.slice(0, -1).map((z, i) => (z + levels[i + 1]) / 2);
  const rads = Math.PI / 180;
  const wrap = x => x - 360 * Math.round(x / 360);
  const offset = (from, to) => wrap(to - from);

  function grid(lng, lat, width, height, budget = 180) {
    const cell = Math.max(1.25, Math.max(width, height) / budget);
    return { lng: wrap(lng), lat, cell, dx: cell / (metre * Math.cos(lat * rads)), dy: cell / metre,
      width: Math.max(12, Math.ceil(width / cell)), height: Math.max(12, Math.ceil(height / cell)) };
  }
  function locate(g, lng, lat) {
    return [g.width / 2 + offset(g.lng, lng) / g.dx, g.height / 2 + (g.lat - lat) / g.dy];
  }
  function position(g, x, y) {
    return [g.lng + (x - g.width / 2) * g.dx, g.lat - (y - g.height / 2) * g.dy];
  }
  function vector(from) {
    const a = from * rads; // The meteorological azimuth is the upwind direction.
    return [-Math.sin(a), Math.cos(a)];
  }
  function bearing(east, south) {
    return (360 + Math.atan2(east, -south) / rads) % 360;
  }

  // Even/odd scan conversion treats courtyards as air. Union building parts
  // vertically, so a bridge or an arch need not block the ground layer.
  function raster(g, footprints) {
    const { width: w, height: h } = g;
    const solid = new Uint8Array(w * h), roofs = new Float32Array(w * h);
    const rows = Array.from({ length: h }, () => []);
    let blocks = 0;
    for (const { rings, top, base = 0 } of footprints) {
      let bits = 0;
      for (let z = 0; z < n; z++) if (centres[z] >= base && centres[z] < top) bits |= 1 << z;
      if (!bits) continue;
      let start = h, stop = 0;
      for (const ring of rings) {
        if (ring.length < 3) continue;
        let [x0, y0] = locate(g, ...ring.at(-1));
        for (const vertex of ring) {
          const [x1, y1] = locate(g, ...vertex);
          const a = Math.max(0, Math.ceil(Math.min(y0, y1) - .5));
          const b = Math.min(h, Math.ceil(Math.max(y0, y1) - .5));
          if (a < b) {
            start = Math.min(start, a); stop = Math.max(stop, b);
            const slope = (x1 - x0) / (y1 - y0);
            for (let y = a; y < b; y++) rows[y].push(x0 + (y + .5 - y0) * slope);
          }
          x0 = x1; y0 = y1;
        }
      }
      for (let y = start; y < stop; y++) {
        const xs = rows[y].sort((a, b) => a - b);
        for (let j = 1; j < xs.length; j += 2) {
          const a = Math.max(0, Math.ceil(xs[j - 1] - .5)), b = Math.min(w, Math.ceil(xs[j] - .5));
          for (let x = a; x < b; x++) {
            const p = y * w + x;
            if (!solid[p]) blocks++;
            solid[p] |= bits;
            if (bits & 1) roofs[p] = Math.max(roofs[p], Math.min(top, 90));
          }
        }
        xs.length = 0;
      }
    }
    return { grid: g, solid, roofs, blocks };
  }

  // Propagate a decaying shelter height downwind in a single upwind sweep.
  // A four-height wake is a modelling choice, not a wind-tunnel calibration.
  function shelter(g, roofs, u, v) {
    const { width: w, height: h } = g;
    const wake = new Float32Array(w * h);
    const xMajor = Math.abs(u) >= Math.abs(v);
    const sx = u >= 0 ? 1 : -1, sy = v >= 0 ? w : -w;
    const stride = xMajor ? sx : sy, cross = xMajor ? sy : sx;
    const forward = Math.max(Math.abs(u), Math.abs(v));
    const mix = Math.min(Math.abs(u), Math.abs(v)) / forward;
    const decay = .25 * g.cell / forward;
    const length = xMajor ? w : h, breadth = xMajor ? h : w;
    const first = (sx > 0 ? 0 : w - 1) + (sy > 0 ? 0 : (h - 1) * w);
    for (let i = 1; i < length; i++) {
      let p = first + i * stride;
      for (let j = 0; j < breadth; j++, p += cross) {
        const a = p - stride, b = j ? a - cross : a;
        wake[p] = Math.max(0, (1 - mix) * Math.max(roofs[a], wake[a]) + mix * Math.max(roofs[b], wake[b]) - decay);
      }
    }
    return wake;
  }

  // Approximate the mean field using a staggered, mass-consistent diagnostic
  // projection. Face flux is zero at solid walls. A coarse vertical grid lets
  // air pass over roofs. Only the pedestrian slice travels back to the map.
  function solve(scene, from, iterations = 28) {
    const { grid: g, solid, roofs, blocks } = scene;
    const { width: w, height: h } = g;
    const size = w * h, length = size * n;
    const [u, v] = vector(from);
    const east = new Float32Array(size), south = new Float32Array(size);
    const result = { grid: g, east, south, blocks };
    if (!blocks) { east.fill(u); south.fill(v); return result; }
    const wake = shelter(g, roofs, u, v);
    const speed = new Float32Array(length), pressure = new Float32Array(length);
    const rhs = new Float32Array(length), inverse = new Float32Array(length);
    const up = new Float32Array(n), down = new Float32Array(n);
    for (let z = 0; z < n; z++) {
      const above = centres[z], dz = levels[z + 1] - levels[z];
      const slope = g.cell * g.cell / dz;
      up[z] = slope / (z < n - 1 ? centres[z + 1] - above : dz / 2);
      down[z] = z ? slope / (above - centres[z - 1]) : 0;
      // Neutral log profile, normalised to unobstructed flow at 1.75 m.
      const ambient = Math.log1p(above / .5) / Math.log1p(centres[0] / .5);
      const bit = 1 << z;
      for (let p = 0; p < size; p++) {
        if (solid[p] & bit) continue;
        const shelter = wake[p] > above ? 1 - Math.sqrt(above / wake[p]) : 0;
        speed[z * size + p] = ambient * (1 - .85 * shelter);
      }
    }
    // At a solid neighbour both the entering face speed and the pressure
    // gradient vanish. The outer halo has fixed zero pressure.
    for (let z = 0; z < n; z++) {
      for (let y = 1; y < h - 1; y++) {
        let i = z * size + y * w + 1;
        for (let x = 1; x < w - 1; x++, i++) {
          const s = speed[i];
          if (!s) continue;
          const a = speed[i - 1], b = speed[i + 1], c = speed[i - w], d = speed[i + w];
          const count = (a > 0) + (b > 0) + (c > 0) + (d > 0)
            + (z && speed[i - size] ? down[z] : 0) + (z === n - 1 || speed[i + size] ? up[z] : 0);
          if (!count) continue;
          rhs[i] = .5 * (u * ((a ? s + a : 0) - (b ? s + b : 0)) +
            v * ((c ? s + c : 0) - (d ? s + d : 0)));
          inverse[i] = 1 / count;
        }
      }
    }
    // A fixed upper bound on SOR work is important on slower phones. The
    // residual is not guaranteed to vanish and the result is qualitative.
    for (let sweep = 0; sweep < iterations; sweep++) {
      for (let z = 0; z < n; z++) {
        const below = down[z], above = z === n - 1 ? 0 : up[z];
        for (let y = 1; y < h - 1; y++) {
          let i = z * size + y * w + 1;
          for (let x = 1; x < w - 1; x++, i++) {
            const inv = inverse[i];
            if (!inv) continue;
            let sum = rhs[i] + pressure[i - 1] + pressure[i + 1] + pressure[i - w] + pressure[i + w];
            if (below) sum += below * pressure[i - size];
            if (above) sum += above * pressure[i + size];
            pressure[i] += 1.65 * (sum * inv - pressure[i]);
          }
        }
      }
    }
    for (let y = 1; y < h - 1; y++) {
      for (let i = y * w + 1; i < (y + 1) * w - 1; i++) {
        const s = speed[i];
        if (!s) { east[i] = south[i] = NaN; continue; }
        const x = .5 * ((speed[i - 1] ? .5 * (s + speed[i - 1]) * u + pressure[i - 1] - pressure[i] : 0) +
          (speed[i + 1] ? .5 * (s + speed[i + 1]) * u + pressure[i] - pressure[i + 1] : 0));
        const z = .5 * ((speed[i - w] ? .5 * (s + speed[i - w]) * v + pressure[i - w] - pressure[i] : 0) +
          (speed[i + w] ? .5 * (s + speed[i + w]) * v + pressure[i] - pressure[i + w] : 0));
        const limit = Math.max(1, Math.hypot(x, z) / 2);
        east[i] = x / limit; south[i] = z / limit;
      }
    }
    return result;
  }

  function sample(field, x, y) {
    const { width, height } = field.grid;
    if (x < 1.5 || x >= width - 1.5 || y < 1.5 || y >= height - 1.5) return null;
    if (!Number.isFinite(field.east[Math.floor(y) * width + Math.floor(x)])) return { blocked: true };
    const i = Math.floor(x - .5), j = Math.floor(y - .5);
    const tx = x - .5 - i, ty = y - .5 - j;
    let a = 0, b = 0, weight = 0;
    for (let k = 0; k < 4; k++) {
      const index = (j + (k >> 1)) * width + i + (k & 1);
      if (!Number.isFinite(field.east[index])) continue;
      const f = (k & 1 ? tx : 1 - tx) * (k & 2 ? ty : 1 - ty);
      a += f * field.east[index]; b += f * field.south[index]; weight += f;
    }
    return { u: a / weight, v: b / weight, ratio: Math.hypot(a, b) / weight };
  }

  root.SloiWindField = Object.freeze({ grid, locate, position, vector, bearing, raster, solve, sample });
  if (typeof WorkerGlobalScope !== "undefined" && root instanceof WorkerGlobalScope) {
    let scene;
    root.onmessage = ({ data }) => {
      const start = performance.now();
      if (data.grid) scene = raster(data.grid, data.footprints);
      const field = solve(scene, data.from, data.economy ? 18 : 28);
      root.postMessage({ id: data.id, field, elapsed: performance.now() - start },
        [field.east.buffer, field.south.buffer]);
    };
  }
})(globalThis);
