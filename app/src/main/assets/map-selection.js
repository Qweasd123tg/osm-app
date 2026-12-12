(function (root) {
  "use strict";

  function addMarkerImages(map) {
    for (const gps of [false, true]) {
      const canvas = document.createElement("canvas");
      const scale = 3;
      canvas.width = 36 * scale; canvas.height = 42 * scale;
      const ctx = canvas.getContext("2d");
      ctx.scale(scale, scale);
      ctx.beginPath();
      if (gps) ctx.arc(18, 21, 8, 0, Math.PI * 2);
      else {
        ctx.moveTo(18, 40);
        ctx.bezierCurveTo(15, 35, 3.5, 25.8, 3.5, 17);
        ctx.arc(18, 17, 14.5, Math.PI, Math.PI * 2);
        ctx.bezierCurveTo(32.5, 25.8, 21, 35, 18, 40);
      }
      ctx.closePath();
      ctx.fillStyle = "#2866da"; ctx.strokeStyle = "white";
      ctx.lineWidth = gps ? 2.5 : 2.2; ctx.lineJoin = "round";
      ctx.shadowColor = "rgba(0,20,55,.36)"; ctx.shadowBlur = 2.8 * scale;
      ctx.shadowOffsetY = scale;
      ctx.fill(); ctx.shadowColor = "transparent"; ctx.stroke();
      ctx.beginPath();
      ctx.arc(18, gps ? 21 : 17, gps ? 15 : 5, 0, Math.PI * 2);
      ctx.fillStyle = gps ? "rgba(40,102,218,.17)" : "white"; ctx.fill();
      map.addImage(gps ? "location-fix" : "selected-pin", ctx.getImageData(0, 0, canvas.width, canvas.height), { pixelRatio: scale });
    }
  }

  function selectionLayer() {
    const gps = ["==", ["get", "kind"], "gps"];
    return { id: "selected-location", source: "selected-location", type: "symbol",
      layout: {
        "icon-image": ["case", gps, "location-fix", "selected-pin"],
        "icon-anchor": ["case", gps, "center", "bottom"],
        "icon-allow-overlap": true, "icon-ignore-placement": false,
        "icon-rotation-alignment": "viewport", "icon-pitch-alignment": "viewport",
        "icon-padding": 0,
      },
    };
  }

  // Android WebView does not consistently deliver contextmenu on long touch.
  // Observe only; a pan, pair gesture, or a platform cancellation owns the touch.
  function install(map, { enabled, canPick = () => true, onPick, movingTarget }) {
    const canvas = map.getCanvas();
    let hold = null, pressed = null;
    let timer;
    let consumed = false;
    function cancel() {
      clearTimeout(timer);
      hold = null; pressed = null;
    }
    function down(event) {
      cancel();
      consumed = false;
      if (event.target !== canvas || !event.isPrimary || event.button !== 0 || !enabled()) return;
      const rect = canvas.getBoundingClientRect();
      const { clientX: x, clientY: y, pointerId: id } = event;
      // A moving marker can pass out from under a stationary finger between
      // pointerdown and click. Preserve that hit only for this short tap.
      const point = [x - rect.left, y - rect.top];
      const target = movingTarget?.(point);
      if (target) pressed = { x, y, id, target, point, time: performance.now(), source: map.getSource(target.source) };
      if (event.pointerType === "mouse" || !canPick()) return;
      hold = { x, y, id };
      timer = setTimeout(() => {
        if (!hold || !enabled() || !canPick() || document.hidden || map.isMoving()) return;
        consumed = true;
        hold.recenter = onPick(map.unproject([x - rect.left, y - rect.top]), true);
      }, 510);
    }
    function move(event) {
      const start = hold || pressed;
      if (start && (start.id !== event.pointerId || Math.hypot(event.clientX - start.x, event.clientY - start.y) > 8)) cancel();
    }
    function context(event) {
      event.preventDefault();
      if (consumed || !enabled() || !canPick()) return;
      if (hold) {
        clearTimeout(timer);
        consumed = true;
        hold.recenter = onPick(event.lngLat, true);
        return;
      }
      cancel();
      consumed = event.originalEvent?.pointerType === "touch";
      onPick(event.lngLat);
    }
    function up(event) {
      const center = hold?.id === event.pointerId && hold.recenter;
      clearTimeout(timer); hold = null;
      if (consumed || pressed?.id !== event.pointerId) pressed = null;
      // MapLibre ends the one-finger gesture on touchend and stops the
      // camera. Let it finish before moving the selected point into view.
      if (center) root.requestAnimationFrame(() => { if (enabled()) center(); });
    }
    // A touch can synthesize mouse events *after* the recenter frame.
    // MapLibre stops the camera on mousedown, before the synthetic click.
    // A fresh pointerdown clears consumed, including for a real mouse drag.
    const mouseEvents = ["mousedown", "mouseup", "click"];
    function preventSyntheticMouse(event) {
      if (!consumed || event.target !== canvas) return;
      if (event.type === "click") consumed = false;
      event.preventDefault();
      event.stopImmediatePropagation();
    }
    // A button or search field can lose focus *because* the map was pressed.
    // Capturing its blur as a window blur would cancel the new long press.
    const blur = event => { if (event.target === root) cancel(); };
    const events = { pointerdown: down, pointermove: move, pointerup: up, pointercancel: cancel, blur, pagehide: cancel };
    for (const [type, listener] of Object.entries(events)) root.addEventListener(type, listener, { capture: true, passive: true });
    for (const type of mouseEvents) root.addEventListener(type, preventSyntheticMouse, true);
    map.on("contextmenu", context);
    map.once("remove", () => {
      cancel();
      for (const [type, listener] of Object.entries(events)) root.removeEventListener(type, listener, true);
      for (const type of mouseEvents) root.removeEventListener(type, preventSyntheticMouse, true);
      map.off("contextmenu", context);
    });
    function takeTarget(point) {
      const hit = pressed; pressed = null;
      if (!hit || !enabled() || performance.now() - hit.time > 800
        || Math.hypot(point.x - hit.point[0], point.y - hit.point[1]) > 8
        || !hit.source || map.getSource(hit.target.source) !== hit.source || !map.getLayer(hit.target.layer.id)) return null;
      return hit.target;
    }
    return Object.freeze({ consumed: () => consumed, takeTarget });
  }
  root.SloiMapSelection = Object.freeze({ addMarkerImages, selectionLayer, install });
})(typeof window !== "undefined" ? window : globalThis);
