(function (root) {
  "use strict";

  const field = root.SloiWindField;
  const band = value => value < .66 ? 0 : value < 1.14 ? 1 : 2;
  const id = "wind-traces";
  const stride = 11;
  const quad = [[0,-1], [1,-1], [0,1], [0,1], [1,-1], [1,1]];

  // Both shaft and arrowhead live in the same Mercator plane as the streets.
  // The vertex shader animates them without a per-frame GeoJSON upload.
  const vertex = `
    precision highp float;
    attribute vec4 a_pose; // local ground position and unit tangent
    attribute vec4 a_run;  // clearance on both sides, flow ratio, random phase
    attribute vec3 a_quad; // quad corner and zoom subdivision
    uniform mat4 u_matrix;
    uniform vec4 u_time;   // seconds, background speed, grid scale, subdivision opacity
    uniform float u_motion;
    uniform float u_centre;
    varying vec4 v_arrow;
    void main() {
      float velocity = clamp(u_time.y * a_run.z, 0., 18.);
      float phase = fract(a_run.w + u_time.x * clamp(.045 * velocity, .08, .74));
      float t = mix(.5, phase, u_motion);
      float alpha = min(1., 7. * min(t, 1. - t)) * mix(1., u_time.w, a_quad.z);
      float back = min(a_run.x / u_time.z, 22.);
      float ahead = min(a_run.y / u_time.z, 22.);
      float len = min(back + ahead, 18. + .84 * velocity);
      float tail = mix(-back, ahead - len, t);
      float x = mix(-3., len + 3., a_quad.x);
      float y = a_quad.y * 7.;
      vec2 along = a_pose.zw;
      vec2 right = vec2(-along.y, along.x);
      vec2 ground = a_pose.xy + ((tail + x) * along + y * right) * u_time.z;
      gl_Position = u_matrix * vec4(ground, 0., 1.);
      // In perspective the projected grid is denser at the far end of
      // the street. Gradually thin out the fine grid towards the horizon.
      float depth = gl_Position.w / u_centre;
      alpha *= (1. - a_quad.z * smoothstep(1., 1.46, depth)) * (1. - .55 * smoothstep(1.38, 2.45, depth));
      v_arrow = vec4(x, y, len, .95 * alpha * smoothstep(6., 12., len));
    }`;
  const fragment = `
    precision mediump float;
    uniform vec3 u_color;
    uniform vec4 u_halo;
    varying vec4 v_arrow;
    void main() {
      vec2 p = v_arrow.xy;
      float len = v_arrow.z;
      float shaft = length(p - vec2(clamp(p.x, 0., len), 0.));
      vec2 q = vec2(len - p.x, abs(p.y));
      vec2 corner = vec2(5.1, 3.65) * min(1., len / 12.);
      float head = length(q - corner * clamp(dot(q, corner) / dot(corner, corner), 0., 1.));
      float d = min(shaft, head);
      float line = 1. - smoothstep(.42, 1.58, d);
      float halo = u_halo.a * (1. - smoothstep(1.18, 2.35, d));
      float a = v_arrow.w * mix(halo, 1., line);
      if (a < .01) discard;
      gl_FragColor = vec4(mix(u_halo.rgb, u_color, line) * a, a);
    }`;

  const colors = {
    dark: [[.41,.88,.76], [.5,.74,1], [1,.7,.42]],
    light: [[0,.49,.47], [.13,.39,.73], [.74,.34,.08]],
  };
  function program(gl) {
    const object = gl.createProgram();
    for (const [type, source] of [[gl.VERTEX_SHADER, vertex], [gl.FRAGMENT_SHADER, fragment]]) {
      const shader = gl.createShader(type);
      gl.shaderSource(shader, source); gl.compileShader(shader);
      if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) {
        const log = gl.getShaderInfoLog(shader);
        gl.deleteShader(shader); gl.deleteProgram(object);
        throw new Error(log || "Ошибка отрисовки ветра");
      }
      gl.attachShader(object, shader); gl.deleteShader(shader);
    }
    gl.bindAttribLocation(object, 0, "a_pose"); gl.bindAttribLocation(object, 1, "a_run");
    gl.bindAttribLocation(object, 2, "a_quad");
    gl.linkProgram(object);
    if (!gl.getProgramParameter(object, gl.LINK_STATUS)) {
      const log = gl.getProgramInfoLog(object); gl.deleteProgram(object);
      throw new Error(log || "Не удалось подготовить слой ветра");
    }
    const locations = {};
    for (const name of ["u_matrix", "u_time", "u_motion", "u_color", "u_halo", "u_centre"]) {
      locations[name] = gl.getUniformLocation(object, name);
    }
    return { object, locations, buffer: gl.createBuffer(), vao: gl.createVertexArray?.() };
  }
  function layout(gl, gpu) {
    gl.bindBuffer(gl.ARRAY_BUFFER, gpu.buffer);
    for (const [i, size] of [[0,4],[1,4],[2,3]]) {
      gl.enableVertexAttribArray(i);
      gl.vertexAttribPointer(i, size, gl.FLOAT, false, stride * 4, i * 16);
    }
  }

  const mercator = p => root.maplibregl.MercatorCoordinate.fromLngLat(p);
  function extent(map) {
    const b = map.getBounds(), nw = mercator(b.getNorthWest()), se = mercator(b.getSouthEast());
    return { west: nw.x, east: se.x, north: nw.y, south: se.y };
  }
  function contains(a, b) {
    return b.west >= a.west && b.north >= a.north && b.east <= a.east && b.south <= a.south;
  }
  function random(x, y) {
    let n = Math.imul((x * 1073741824) | 0, 1597334677) ^ Math.imul((y * 1073741824) | 0, 3812015801);
    n = Math.imul(n ^ (n >>> 16), 2246822519);
    return ((n ^ (n >>> 13)) >>> 0) / 4294967296;
  }

  // Coarse points are an exact subset of the next zoom. A padded ground mesh
  // stays unchanged through short pans. Newly exposed areas get the district
  // wind until the next building solution arrives.
  function mesh(map, bounds, level, flow, direction, economy) {
    const size = 512 * 2 ** level;
    const step = economy ? 40 : 32, margin = step * 3 / size;
    const cover = { west: bounds.west - margin, north: bounds.north - margin,
      east: bounds.east + margin, south: bounds.south + margin };
    const origin = mercator(map.getCenter());
    const [u, v] = field.vector(direction);
    const rows = [[], [], []];
    const g = flow?.grid;
    const wrap = g ? Math.round(origin.x - (g.lng + 180) / 360) : 0;
    const maxRow = Math.ceil(cover.south * size / step);
    const maxCol = Math.ceil(cover.east * size / step);
    for (let j = Math.floor(cover.north * size / step); j <= maxRow; j++) {
      for (let i = Math.floor(cover.west * size / step); i <= maxCol; i++) {
        const ax = (i + .5 * (j & 1)) * step / size, ay = j * step / size;
        const fine = ((i - Math.floor(j / 2)) & 1) || (j & 1);
        const phase = random(ax, ay);
        const x = ax + (phase - .5) * 8 / size, y = ay + (random(ay, ax) - .5) * 8 / size;
        let dx = u, dy = v, ratio = 1, back = 22, ahead = 22;
        if (flow?.blocks) {
          const lat = Math.atan(Math.sinh((.5 - y) * 2 * Math.PI)) * 180 / Math.PI;
          const metresPerUnit = 40075016.69 * Math.cos(lat * Math.PI / 180) / size;
          const [a,b] = field.locate(g, (x - wrap) * 360 - 180, lat);
          const sample = field.sample(flow, a, b);
          if (sample?.blocked || sample?.ratio < .08) continue;
          if (sample) {
            ratio = sample.ratio;
            dx = sample.u / ratio; dy = sample.v / ratio;
            // Clip each motion interval against actual walls, including in
            // the flat map where the renderer has no building depth buffer.
            const increment = Math.max(1.5, g.cell * .42 / metresPerUnit);
            for (let k = increment; k <= 22 + increment; k += increment) {
              const d = Math.min(k, 22) * metresPerUnit / g.cell;
              if (back === 22 && field.sample(flow, a - d*dx, b - d*dy)?.blocked) back = Math.max(0, k - increment);
              if (ahead === 22 && field.sample(flow, a + d*dx, b + d*dy)?.blocked) ahead = Math.max(0, k - increment);
              if (k >= 22 || (ahead < 22 && back < 22)) break;
            }
          }
        }
        if (back + ahead < 6) continue;
        const row = rows[band(ratio)];
        const px = (x - origin.x) * size, py = (y - origin.y) * size;
        for (const [cx,cy] of quad) row.push(px, py, dx, dy, back, ahead, ratio, phase, cx, cy, fine);
      }
    }
    return { origin, cover, size, level, lengths: rows.map(row => row.length / stride),
      data: new Float32Array(rows[0].concat(rows[1], rows[2])) };
  }

  // Shift the double-precision map transform to a local origin before
  // uploading floats. Absolute Mercator floats jitter noticeably at zoom 19.
  function localMatrix(matrix, geometry) {
    const m = new Float32Array(16);
    const { x, y } = geometry.origin;
    for (let i = 0; i < 4; i++) {
      m[i] = matrix[i] / geometry.size;
      m[4+i] = matrix[4+i] / geometry.size;
      m[12+i] = matrix[12+i] + x * matrix[i] + y * matrix[i+4];
    }
    return m;
  }
  function create(map, covered) {
    let gpu, geometry, flow = null, row = null, paused = false, economy = false, hidden = false;
    const reduced = root.matchMedia("(prefers-reduced-motion: reduce)");
    let timer = 0, alive = true;
    const repaint = () => { if (alive) map.triggerRepaint(); };
    function cancel() { root.clearTimeout(timer); timer = 0; }
    function restore() { gpu = null; geometry = null; repaint(); }
    const layer = {
      id, type: "custom", renderingMode: "3d",
      render(gl, matrix) {
        if (!alive || !row || hidden || document.hidden || !covered()) return;
        if (!gpu) gpu = program(gl);
        const bounds = extent(map);
        const zoom = map.getZoom();
        let level = Math.floor(zoom);
        // Bounded even on a tablet at maximum tilt or when fitting the world.
        while ((bounds.east-bounds.west) * (bounds.south-bounds.north) * (16 * 2**level)**2 > 3200) --level;
        if (!geometry || geometry.level !== level || !contains(geometry.cover, bounds)) {
          geometry = mesh(map, bounds, level, flow, row.from, economy);
          gl.bindBuffer(gl.ARRAY_BUFFER, gpu.buffer);
          gl.bufferData(gl.ARRAY_BUFFER, geometry.data, gl.DYNAMIC_DRAW);
        }
        const moving = !economy && !reduced.matches && !paused;
        const palette = document.documentElement.dataset.theme === "dark" ? colors.dark : colors.light;
        const l = gpu.locations;
        gl.useProgram(gpu.object);
        if (gpu.vao) gl.bindVertexArray(gpu.vao);
        layout(gl, gpu);
        gl.depthMask(false);
        gl.uniformMatrix4fv(l.u_matrix, false, localMatrix(matrix, geometry));
        const center = mercator(map.getCenter());
        gl.uniform1f(l.u_centre, matrix[15] + center.x * matrix[3] + center.y * matrix[7]);
        const mix = Math.max(0, Math.min(1, (zoom - level - .15) / .82));
        const unit = 2 ** (level - zoom) * (1 + .2 * (map.getPitch() / 60) ** 2);
        gl.uniform4f(l.u_time, performance.now() / 1000, row.speed, unit, mix * mix * (3 - 2 * mix));
        gl.uniform1f(l.u_motion, moving ? 1 : 0);
        const bg = palette === colors.dark ? .08 : 1;
        gl.uniform4f(l.u_halo, bg, bg, bg, .56);
        let start = 0;
        for (let i = 0; i < 3; i++) {
          const count = geometry.lengths[i];
          if (count) {
            gl.uniform3fv(l.u_color, palette[i]);
            gl.drawArrays(gl.TRIANGLES, start, count);
            start += count;
          }
        }
        gl.depthMask(true);
        if (gpu.vao) gl.bindVertexArray(null);
        else for (let i = 0; i < 3; i++) gl.disableVertexAttribArray(i);
        gl.bindBuffer(gl.ARRAY_BUFFER, null);
        if (moving && !timer && start && !map.isMoving()) {
          timer = root.setTimeout(() => { timer = 0; repaint(); }, 65);
        }
      },
      onRemove(_, gl) {
        if (!gpu || gl.isContextLost()) return;
        gl.deleteBuffer(gpu.buffer); gl.deleteProgram(gpu.object);
        if (gpu.vao) gl.deleteVertexArray(gpu.vao);
        gpu = null;
      },
    };
    const order = map.getLayersOrder(), index = order.indexOf("module-anchor");
    map.addLayer(layer, index >= 0 ? order[index + 1] : undefined);
    map.on("webglcontextrestored", restore);
    reduced.addEventListener("change", repaint);
    function clear() {
      cancel(); flow = row = geometry = null; repaint();
    }
    return {
      clear,
      pause(value, hide = false) {
        if (value === paused && hide === hidden) return;
        paused = value; hidden = hide; cancel(); repaint();
      },
      paint(next, weather, lowPower) {
        if (!weather || weather.speed < .25) { clear(); return; }
        if (flow !== next || economy !== lowPower || row?.from !== weather.from) geometry = null;
        row = weather; economy = lowPower; flow = next;
        repaint();
      },
      destroy() {
        alive = false; cancel();
        map.off("webglcontextrestored", restore);
        reduced.removeEventListener("change", repaint);
        if (map.getLayer(id)) map.removeLayer(id);
      },
    };
  }
  root.SloiWindRender = Object.freeze({ create, band, mesh, localMatrix });
})(window);
