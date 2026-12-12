(function (root) {
  "use strict";

  const storageKey = "sloi-map-camera";
  const defaultCamera = Object.freeze({
    center: Object.freeze([0, 20]),
    zoom: 2,
    bearing: 0,
    pitch: 0,
  });

  function within(value, min, max) {
    return typeof value === "number" && Number.isFinite(value)
      && value >= min && value <= max;
  }

  function normalize(input) {
    try {
      if (!input || typeof input !== "object" || Array.isArray(input)) return null;
      const { center, zoom, bearing, pitch } = input;
      if (!Array.isArray(center) || center.length !== 2
        || !within(center[0], -180, 180) || !within(center[1], -85.051129, 85.051129)
        || !within(zoom, 1, 19) || !within(bearing, -180, 180)
        || !within(pitch, 0, 60)) return null;
      return { center: [center[0], center[1]], zoom, bearing, pitch };
    } catch (_) {
      return null;
    }
  }

  function load(storage) {
    try {
      return normalize(JSON.parse(storage.getItem(storageKey)));
    } catch (_) {
      return null;
    }
  }

  function clamp(value, min, max) {
    return typeof value === "number" && Number.isFinite(value)
      ? Math.max(min, Math.min(max, value))
      : value;
  }

  function save(storage, map) {
    try {
      const center = map.getCenter();
      const longitude = typeof center.lng === "number" && Number.isFinite(center.lng)
        && !within(center.lng, -180, 180)
        ? ((center.lng + 180) % 360 + 360) % 360 - 180
        : center.lng;
      const camera = normalize({
        center: [longitude, center.lat],
        zoom: clamp(map.getZoom(), 1, 19),
        bearing: map.getBearing(),
        pitch: clamp(map.getPitch(), 0, 60),
      });
      if (!camera) return false;
      storage.setItem(storageKey, JSON.stringify(camera));
      return true;
    } catch (_) {
      return false;
    }
  }

  // Ground distance across the fixed 100 CSS-pixel scale, independent of DPR.
  function scaleMeters(latitude, zoom) {
    return Math.cos(Math.max(-85, Math.min(85, latitude)) * Math.PI / 180) * 40075016.68557849 / (512 * 2 ** zoom) * 100;
  }

  // WebView can resize the page before MapLibre's ResizeObserver fires.
  // Measure panel padding and project the route against the same canvas size.
  function syncCanvas(map) {
    const canvas = map.getCanvas(), container = map.getContainer();
    if (canvas.clientWidth !== container.clientWidth || canvas.clientHeight !== container.clientHeight) map.resize();
    return canvas;
  }

  function panelViewport(canvas, panel) {
    const frame = canvas.getBoundingClientRect();
    // offsetTop gives the final position during the sheet's entrance animation.
    const side = root.getComputedStyle(panel).getPropertyValue("--route-side").trim() === "1";
    let area = side
      ? { left: panel.offsetLeft + panel.offsetWidth - frame.left, top: 0, right: frame.width, bottom: frame.height }
      : { left: 0, top: 0, right: frame.width, bottom: Math.min(frame.height, panel.offsetTop - frame.top) };
    const size = box => (box.right - box.left) * (box.bottom - box.top);
    const usable = box => box.right - box.left >= 32 && box.bottom - box.top >= 32;
    for (const control of root.document.querySelectorAll(".bottom-nav, .connection.is-visible, .map-toolbar:not([hidden]), .map-actions, .topbar, .map-scale, .maplibregl-ctrl-attrib")) {
      const rect = control.getBoundingClientRect();
      if (!rect.width || !rect.height || root.getComputedStyle(control).visibility === "hidden") continue;
      const left = rect.left - frame.left, right = rect.right - frame.left;
      const top = rect.top - frame.top, bottom = rect.bottom - frame.top;
      if (right <= area.left || left >= area.right || bottom <= area.top || top >= area.bottom) continue;
      // A side button on a short screen can cost less width than height.
      const available = [{ ...area, top: bottom }, { ...area, bottom: top },
        { ...area, left: right }, { ...area, right: left }].filter(usable);
      if (!available.length) return null;
      area = available.reduce((largest, box) => size(box) > size(largest) ? box : largest);
    }
    if (!usable(area)) return null;
    const margin = Math.min(20, (area.right - area.left) / 8, (area.bottom - area.top) / 8);
    return { left: area.left + margin, top: area.top + margin, right: area.right - margin, bottom: area.bottom - margin };
  }

  function fitBounds(map, bounds, { padding = 0, minZoom = map.getMinZoom(), maxZoom = map.getMaxZoom(), duration = 450, eventData } = {}) {
    let extent;
    try { extent = root.maplibregl.LngLatBounds.convert(bounds); }
    catch (_) { return false; }
    if (!extent || extent.isEmpty()) return false;
    const canvas = syncCanvas(map);
    const inset = key => Math.max(0, Number(typeof padding === "number" ? padding : padding?.[key]) || 0);
    const area = {
      left: inset("left"), top: inset("top"),
      right: canvas.clientWidth - inset("right"), bottom: canvas.clientHeight - inset("bottom"),
    };
    if (area.right - area.left < 24 || area.bottom - area.top < 24) return false;
    minZoom = Math.max(map.getMinZoom(), Math.min(minZoom, map.getMaxZoom()));
    maxZoom = Math.max(minZoom, Math.min(maxZoom, map.getMaxZoom()));
    const flat = map.cameraForBounds(extent, { maxZoom });
    if (!flat || !Number.isFinite(flat.zoom)) return false;
    const corners = [extent.getSouthWest(), extent.getNorthWest(), extent.getSouthEast(), extent.getNorthEast()];
    const midpoint = { x: (area.left + area.right) / 2, y: (area.top + area.bottom) / 2 };

    // cameraForBounds fits a flat rectangle. A scratch copy of MapLibre's
    // transform projects it with the live pitch, bearing and map padding.
    const transform = map.transform.clone();
    function atZoom(zoom) {
      transform.zoom = zoom;
      transform.center = flat.center;
      transform.setLocationAtPoint(flat.center, midpoint);
      const fits = corners.every(corner => {
        const point = transform.locationPoint(corner);
        return point.x >= area.left && point.x <= area.right && point.y >= area.top && point.y <= area.bottom;
      });
      return fits ? { center: transform.center, zoom: transform.zoom } : null;
    }
    let camera = atZoom(maxZoom);
    if (!camera) {
      let low = Math.max(minZoom, flat.zoom), high = maxZoom;
      camera = atZoom(low);
      // At the world limits the target cannot always be centered at minZoom.
      // Find the first fitting frame from the scale of the bounds.
      while (!camera && low > minZoom) {
        high = low;
        low = Math.max(minZoom, low - 1);
        camera = atZoom(low);
      }
      if (!camera) return false;
      for (let i = 0; i < 12; i++) {
        const zoom = (low + high) / 2, candidate = atZoom(zoom);
        if (candidate) { low = zoom; camera = candidate; }
        else high = zoom;
      }
    }
    if (root.matchMedia?.("(prefers-reduced-motion: reduce)").matches) duration = 0;
    map.easeTo({ ...camera, pitch: map.getPitch(), bearing: map.getBearing(), duration }, eventData);
    return true;
  }

  function createPitchController(initialPitch = 0) {
    let intent = Math.max(0, Math.min(60, Number(initialPitch) || 0));
    return {
      get intent() { return intent; },
      select(pitch) { intent = Math.max(0, Math.min(60, Number(pitch) || 0)); },
      update(next) {
        // Zoom and location never alter pitch. Only explicit camera/pitch input does.
        intent = Math.max(0, Math.min(60, Number(next.pitch) || 0));
        return { pitch: intent };
      },
    };
  }

  root.SloiMapCamera = Object.freeze({ defaultCamera, normalize, load, save, scaleMeters, syncCanvas, panelViewport, fitBounds, createPitchController });
})(typeof window !== "undefined" ? window : globalThis);
