(function (root) {
  "use strict";

  const clamp = (value, min, max) => Math.max(min, Math.min(max, value));
  const point = (touch) => ({ id: touch.identifier, x: touch.clientX, y: touch.clientY });
  const distance = (a, b) => Math.hypot(b.x - a.x, b.y - a.y);
  const angle = (a, b) => Math.atan2(b.y - a.y, b.x - a.x) * 180 / Math.PI;
  const angleDelta = (value) => ((value + 180) % 360 + 360) % 360 - 180;
  const rotationSensitivity = .85;

  function install(map, { onActiveChange = () => {} } = {}) {
    const surface = map.getCanvasContainer();
    const canvas = map.getCanvas();
    const templatePoint = map.project(map.getCenter());
    const mapPoints = (points) => points.map(({ x, y }) => {
      const result = templatePoint.clone(); result.x = x; result.y = y; return result;
    });
    // Use MapLibre's incremental rotation, including its direction and vector
    // bookkeeping. 4.7.1 exports the handler, but has no public sensitivity
    // option. This one override changes only its 25px activation distance to
    // 4px; below-threshold movement is still discarded by the stock handler.
    // https://github.com/maplibre/maplibre-gl-js/blob/v4.7.1/src/ui/handler/two_fingers_touch.ts
    class TouchRotate extends root.maplibregl.TwoFingersTouchRotateHandler {
      _isBelowThreshold(vector) {
        this._minDiameter = Math.min(this._minDiameter, vector.mag());
        const threshold = 4 / (Math.PI * Math.max(1, this._minDiameter)) * 360;
        return Math.abs(vector.angleWith(this._startVector) * 180 / Math.PI) < threshold;
      }
    }
    const initial = {
      pitch: map.touchPitch.isEnabled(),
      zoomRotate: map.touchZoomRotate.isEnabled(),
      cooperative: map.cooperativeGestures?.isEnabled(),
      surfaceTouchAction: surface.style.touchAction,
      canvasTouchAction: canvas.style.touchAction,
    };
    map.touchPitch.disable();
    map.touchZoomRotate.disable();
    map.cooperativeGestures?.disable();
    // Disabling the built-in pair handlers removes their CSS touch-action rule.
    // Keep browser scrolling/zooming from stealing this full-screen map gesture.
    surface.style.touchAction = "none";
    canvas.style.touchAction = "none";

    let pair = null;
    let captured = false;
    let blocked = false;
    let restorePan = false;
    let disposed = false;
    let cameraFrame = null;
    let pendingCamera = null;

    function cameraPose() {
      return pendingCamera?.pose || { zoom: map.getZoom(), bearing: map.getBearing(), pitch: map.getPitch() };
    }

    function commitCamera() {
      if (!pendingCamera) return;
      const { pose, event } = pendingCamera;
      pendingCamera = null;
      map.jumpTo(pose, { originalEvent: event });
    }

    function finishCamera(apply = true) {
      if (cameraFrame !== null) root.cancelAnimationFrame(cameraFrame);
      cameraFrame = null;
      if (apply) commitCamera();
      else pendingCamera = null;
    }

    function midpoint([a, b]) {
      const { left, top, width, height } = pair.bounds;
      return {
        x: ((a.x + b.x) / 2 - left) * map.transform.width / width,
        y: ((a.y + b.y) / 2 - top) * map.transform.height / height,
      };
    }

    function updateCamera(pose, event, previous, points) {
      const current = cameraPose();
      if (pose.zoom === current.zoom && pose.pitch === current.pitch
        && !angleDelta(pose.bearing - current.bearing)) return;
      let transform = pendingCamera?.transform;
      // After pinch activation, float32 touch coordinates can produce tiny
      // zoom deltas on a pure turn. Ignore span noise only for the pivot.
      if (pose.zoom !== current.zoom && Math.abs(distance(...points) - distance(...previous)) > .001) {
        // Only scaling follows the fingers. Project from the queued pose, not
        // the last paint, so turns, tilts and world limits survive a burst.
        transform ??= map.transform.clone();
        if (pendingCamera) Object.assign(transform, current);
        const anchor = transform.pointLocation(midpoint(previous));
        transform.zoom = pose.zoom;
        transform.bearing = pose.bearing;
        transform.setLocationAtPoint(anchor, midpoint(points));
        pose.center = transform.center;
        pose.zoom = transform.zoom;
      }
      pendingCamera = { pose, event, transform };
      if (cameraFrame !== null) return;
      // Respond to the first sample immediately. When input outruns the
      // display, combine subsequent samples into the next camera update.
      // Register before jumpTo so its scheduled render sees the final pose.
      cameraFrame = root.requestAnimationFrame(() => {
        cameraFrame = null;
        commitCamera();
      });
      commitCamera();
    }

    function blockPair() {
      // Apply the last valid pair before rejecting the remaining contacts.
      finishCamera();
      blocked = true;
      pair = null;
    }

    function suppress(event) {
      if (event.cancelable) event.preventDefault();
      event.stopImmediatePropagation();
    }

    function capture() {
      if (captured) return;
      captured = true;
      onActiveChange(true);
      restorePan = map.dragPan.isEnabled();
      map.stop(); // End a one-finger drag before it can become a pair pan.
      map.dragPan.disable();
    }

    function reset(notify = true) {
      const wasCaptured = captured;
      finishCamera(notify !== false);
      if (captured) {
        map.stop();
        if (restorePan) map.dragPan.enable();
      }
      pair = null;
      captured = false;
      blocked = false;
      restorePan = false;
      if (wasCaptured && notify) onActiveChange(false);
    }

    function startPair(touches, event) {
      const points = Array.from(touches, point);
      if (distance(...points) < 1) return;
      const rotate = new TouchRotate();
      const zoom = new root.maplibregl.TwoFingersTouchZoomHandler();
      rotate.enable({ around: "center" });
      zoom.enable({ around: "center" });
      rotate.touchstart(event, mapPoints(points), Array.from(touches));
      zoom.touchstart(event, mapPoints(points), Array.from(touches));
      pair = {
        rotate, zoom,
        bounds: canvas.getBoundingClientRect(),
        points,
        previous: points,
        distance: Math.max(1, distance(...points)),
        angle: angle(...points),
        pitch: map.getPitch(),
        pitchOriginY: (points[0].y + points[1].y) / 2,
        pitchDistance: Math.max(1, distance(...points)),
        pitchAngle: angle(...points),
        verticalTravel: 0,
        verticalSamples: 0,
        mode: null,
      };
    }

    function touchStart(event) {
      const count = event.touches.length;
      if (!captured && count < 2) return;
      capture();
      suppress(event);
      if (blocked) { pair = null; return; }
      if (count !== 2) {
        blockPair();
      } else if (!blocked && !pair) {
        startPair(event.touches, event);
      }
    }

    function touchMove(event) {
      const count = event.touches.length;
      if (!captured && count < 2) return;
      capture();
      suppress(event);
      if (blocked) { pair = null; return; }
      if (count !== 2) {
        blockPair();
        return;
      }
      if (!pair) { startPair(event.touches, event); return; }
      const touches = Array.from(event.touches, point);
      const points = pair.points.map((start) => touches.find((touch) => touch.id === start.id));
      if (points.some((touch) => !touch)) {
        blockPair();
        return;
      }
      updatePair(points, event);
    }

    function updatePair(points, event, finalSample = false) {
      // A coincident sample has no scale or angle. Feeding zero distance to the
      // SDK would poison its next ratio with Infinity; keep the last valid pair.
      if (distance(...points) < 1) return;
      const mapTouches = points.map(({ id }) => ({ identifier: id }));
      const projected = mapPoints(points);
      // The stock SDK handlers run independently on the same contacts. A
      // pinch can turn at any moment, and a turn can change scale immediately.
      const rotationChange = (pair.rotate.touchmove(event, projected, mapTouches)?.bearingDelta || 0) * rotationSensitivity;
      const zoomChange = pair.zoom.touchmove(event, projected, mapTouches)?.zoomDelta || 0;
      const delta = points.map((touch, index) => ({
        x: touch.x - pair.points[index].x,
        y: touch.y - pair.points[index].y,
      }));
      const previous = pair.previous;
      const step = points.map((touch, index) => ({
        x: touch.x - pair.previous[index].x,
        y: touch.y - pair.previous[index].y,
      }));
      pair.previous = points;
      const dy = (delta[0].y + delta[1].y) / 2;
      const dx = (delta[0].x + delta[1].x) / 2;
      const lengths = delta.map((value) => Math.hypot(value.x, value.y));
      const separation = Math.max(1, distance(...points));
      const rotation = angleDelta(angle(...points) - pair.angle);
      const radialTravel = Math.abs(separation - pair.distance);
      const angularTravel = Math.min(separation, pair.distance) * Math.abs(rotation) * Math.PI / 180;
      const coherentVertical = (moves, ratio) => moves[0].y * moves[1].y > 0
        && moves.every(move => Math.abs(move.y) > Math.abs(move.x) * 1.2)
        && Math.min(...moves.map(move => Math.abs(move.y))) > Math.max(...moves.map(move => Math.abs(move.y))) * ratio;
      if (!pair.mode) {
        // Recognise the movement, not the initial finger alignment or a 100ms
        // deadline. A naturally staggered second finger can still join a tilt.
        const togetherVertically = delta[0].y * delta[1].y > 0
          && Math.min(...lengths) > 3
          && Math.abs(dy) >= 6 && Math.abs(dy) > Math.abs(dx) * 1.2
          && (coherentVertical(step, .5) || coherentVertical(delta, .75))
          && radialTravel < 6 && angularTravel < 6;
        if (togetherVertically) pair.mode = "pitch";
        else if (pair.zoom.isActive() || pair.rotate.isActive()) pair.mode = "transform";
      }
      if (pair.mode === "transform") {
        const travel = (step[0].y + step[1].y) / 2;
        if (!pair.verticalSamples || travel * pair.verticalTravel < 0) {
          pair.pitchDistance = Math.max(1, distance(...previous));
          pair.pitchAngle = angle(...previous);
          pair.verticalSamples = 0;
          pair.verticalTravel = 0;
        }
        const stableSpan = Math.abs(separation - pair.pitchDistance) < 6;
        const stableAngle = Math.min(separation, pair.pitchDistance)
          * Math.abs(angleDelta(angle(...points) - pair.pitchAngle)) * Math.PI / 180 < 6;
        if (coherentVertical(step, .5) && stableSpan && stableAngle) {
          pair.verticalSamples++;
          pair.verticalTravel += travel;
        } else { pair.verticalSamples = 0; pair.verticalTravel = 0; }
        // A leading finger may already have started the SDK transform. Once
        // both fingers move vertically together, let them tilt without lifting
        // or undoing the scale/rotation the user has already made.
        if (!finalSample && pair.verticalSamples >= 2 && Math.abs(pair.verticalTravel) >= 8) {
          pair.mode = "pitch"; pair.pitch = cameraPose().pitch;
          pair.pitchOriginY = (points[0].y + points[1].y) / 2 - pair.verticalTravel;
          pair.pitchDistance = separation; pair.pitchAngle = angle(...points);
        }
      }
      // A deliberate tilt stays a tilt until the fingers also start changing
      // their span or angle. That transition keeps the current camera pose.
      const pitchSpanChange = Math.abs(separation - pair.pitchDistance);
      const pitchAngleChange = Math.min(separation, pair.pitchDistance)
        * Math.abs(angleDelta(angle(...points) - pair.pitchAngle)) * Math.PI / 180;
      if (!finalSample && pair.mode === "pitch" && (pitchSpanChange > 12 || pitchAngleChange > 12)) {
        pair.mode = "transform"; pair.verticalSamples = 0; pair.verticalTravel = 0;
      }
      if (pair.mode === "pitch") {
        const pitchTravel = (points[0].y + points[1].y) / 2 - pair.pitchOriginY;
        updateCamera({ ...cameraPose(), pitch: clamp(pair.pitch - pitchTravel * .45, map.getMinPitch(), map.getMaxPitch()) }, event);
      } else if (pair.mode === "transform" && (zoomChange || rotationChange)) {
        const current = cameraPose();
        const zoom = clamp(current.zoom + zoomChange, map.getMinZoom(), map.getMaxZoom());
        updateCamera({ ...current, zoom, bearing: current.bearing + rotationChange }, event, previous, points);
      }
    }

    function touchEnd(event) {
      if (!captured) return;
      suppress(event);
      // Android may predict/resample touchmove beyond the last actual sample.
      // Pointer-up includes the real final coordinates for both the remaining
      // and released fingers; reconcile before discarding the captured pair.
      // Only near-simultaneous releases can correct the first raw sample.
      const completing = pair && (!blocked || event.timeStamp - pair.releasedAt <= 100);
      if (completing) {
        const ended = pair.releasePoints || new Map();
        const released = pair.releasedIds || new Set();
        for (const touch of Array.from(event.touches, point)) if (!released.has(touch.id)) ended.set(touch.id, touch);
        for (const touch of Array.from(event.changedTouches || [], point)) if (!released.has(touch.id)) {
          ended.set(touch.id, touch); released.add(touch.id);
        }
        pair.releasePoints = ended; pair.releasedIds = released;
        const points = pair.points.map(start => ended.get(start.id));
        if (points.every(Boolean)) updatePair(points, event, true);
      }
      // The last end sample can correct the queued pose. Publish it before
      // persisting the camera or recording a staged release.
      finishCamera();
      // Never let a surviving finger resume an old native drag. A new one-finger
      // gesture starts only after the entire captured gesture has been released.
      if (event.touches.length === 0) reset();
      else {
        blocked = true;
        // The surviving touch can still contain a predicted position. Retain
        // only the final correction until its own raw changedTouch arrives.
        // Any new start/move discards this snapshot and stays fully blocked.
        if (completing) pair.releasedAt = event.timeStamp;
        else pair = null;
      }
    }

    function touchCancel(event) {
      if (captured) suppress(event);
      reset();
    }

    const listeners = [["touchstart", touchStart], ["touchmove", touchMove],
      ["touchend", touchEnd], ["touchcancel", touchCancel]];
    for (const [name, listener] of listeners) surface.addEventListener(name, listener, { capture: true, passive: false });
    root.addEventListener("blur", reset);
    root.addEventListener("pagehide", reset);

    function dispose(removed = false) {
      if (disposed) return;
      disposed = true;
      reset(!removed);
      for (const [name, listener] of listeners) surface.removeEventListener(name, listener, true);
      root.removeEventListener("blur", reset);
      root.removeEventListener("pagehide", reset);
      if (initial.pitch) map.touchPitch.enable();
      if (initial.zoomRotate) map.touchZoomRotate.enable();
      if (initial.cooperative) map.cooperativeGestures.enable();
      surface.style.touchAction = initial.surfaceTouchAction;
      canvas.style.touchAction = initial.canvasTouchAction;
      map.off("movestart", onExternalMove);
      map.off("remove", onRemove);
    }
    // An explicit camera update may supersede a pending sample. Own jumpTo
    // events arrive after commitCamera clears the queue.
    function onExternalMove() { if (pendingCamera) finishCamera(false); }
    function onRemove() { dispose(true); }
    map.on("movestart", onExternalMove);
    map.on("remove", onRemove);
    return dispose;
  }

  root.SloiMapGestures = Object.freeze({ install });
})(typeof window !== "undefined" ? window : globalThis);
