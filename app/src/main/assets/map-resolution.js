(function (root) {
  "use strict";

  // Measure displayed camera updates, not pointer sampling or background
  // transport renders. One reduction per slow movement, full detail at rest.
  function install(map, touching, now = () => root.performance.now()) {
    let moved = false, reduced = false, queued = null, wantReduced = false;
    let last = null, samples = 0, slow = 0, quiet = null;
    const canvas = map.getCanvas();
    const moving = () => touching() || map.isMoving();

    function watchPause() {
      // A finger can stay down after the last movement. This includes the
      // frame which triggers the switch, even if no more events follow.
      if (quiet !== null) root.clearTimeout(quiet);
      quiet = root.setTimeout(settle, 200);
    }
    function apply() {
      queued = null;
      const lower = wantReduced && moving();
      if (lower === reduced) return;
      const { width, height } = map.transform;
      const full = map._getClampedPixelRatio(width, height);
      if (lower && (full < 1.5 || width < 1 || height < 1)) return;
      const ratio = lower ? Math.max(1.25, full * .72) : full;
      // MapLibre 4.7.1: setPixelRatio calls resize(), which can stop an
      // animation and fires synthetic camera events. Only resize the WebGL
      // buffer here, in its render task before drawing. Keep the CSS size,
      // projection, source DPR and user-selected quality unchanged.
      canvas.width = Math.floor(width * ratio);
      canvas.height = Math.floor(height * ratio);
      map.painter.resize(width, height, ratio);
      reduced = lower;
      if (lower) watchPause();
    }

    function request(lower) {
      wantReduced = lower;
      if (queued === null && lower !== reduced) queued = map._requestRenderFrame(apply);
    }
    function resetSamples() {
      moved = false;
      last = null;
      samples = slow = 0;
      if (quiet !== null) root.clearTimeout(quiet);
      quiet = null;
    }
    function settle() {
      resetSamples();
      request(false);
    }
    function resize() {
      // A real resize has already restored the nominal drawing buffer.
      resetSamples();
      reduced = wantReduced = false;
    }
    function move() { moved = true; }
    function end() { if (!touching()) settle(); }
    function render() {
      if (!moved) return;
      moved = false;
      if (!moving()) return;
      if (reduced || wantReduced) {
        if (reduced) watchPause();
        return;
      }
      if (map.getPixelRatio() < 1.5) return;
      const time = now(), dt = last === null ? 0 : time - last;
      last = time;
      if (dt <= 0 || dt > 150) { samples = slow = 0; return; }
      if (dt > 23) slow++;
      if (++samples === 5) {
        if (slow >= 3) request(true);
        samples = slow = 0;
      }
    }
    map.on("move", move);
    map.on("moveend", end);
    map.on("render", render);
    map.on("resize", resize);
    map.once("remove", () => {
      resetSamples();
      if (queued !== null) map._cancelRenderFrame(queued);
      map.off("move", move);
      map.off("moveend", end);
      map.off("render", render);
      map.off("resize", resize);
    });
    return { settle };
  }
  root.SloiMapResolution = Object.freeze({ install });
})(typeof window !== "undefined" ? window : globalThis);
