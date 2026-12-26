(function (root) {
  "use strict";

  // Only the top grip or title owns this gesture. The map, text fields,
  // scrollers and horizontal route cards keep their own pointer streams.
  function bind(panel, handles, dismiss, enabled = () => true, onDrag) {
    const mobile = matchMedia("(max-width: 799px)");
    const reduce = matchMedia("(prefers-reduced-motion: reduce)");
    const layers = panel.id === "layers-sheet";
    let drag, rebound;
    function move(distance) {
      if (drag && !drag.started && distance > drag.initialOffset) {
        drag.started = true;
        onDrag?.();
      }
      panel.classList.add("is-dragging");
      if (layers) panel.style.setProperty("--sheet-drag", distance + "px");
      else panel.style.translate = "0 " + distance + "px";
    }
    function resetDrag() {
      drag = null;
      panel.classList.remove("is-dragging");
      panel.style.removeProperty(layers ? "--sheet-drag" : "translate");
    }
    function displacement(event) {
      const dy = event.clientY - drag.y;
      if (drag.distance === drag.initialOffset && (dy < 6 || dy < Math.abs(event.clientX - drag.x))) return drag.initialOffset;
      return Math.min(drag.height, Math.max(0, drag.initialOffset + dy));
    }
    function finish(event) {
      if (!drag || event.pointerId !== drag.id) return;
      // Android may coalesce the last move of a quick flick. Use the release
      // position for both a completed swipe and a return to the starting point.
      if (event.type === "pointerup") drag.distance = displacement(event);
      const last = drag;
      if (panel.hidden || panel.inert || !enabled()) { resetDrag(); return; }
      const travelled = Math.max(0, last.distance - last.initialOffset);
      const velocity = travelled / Math.max(1, event.timeStamp - last.start);
      const shouldDismiss = event.type === "pointerup" && (travelled >= Math.min(last.height * .24, 96)
        || (travelled > 34 && velocity > .55));
      if (layers && (last.distance || panel.classList.contains("is-dragging"))) {
        // The CSS transform becomes the start of the close or rebound, so
        // releasing never flashes the original unshifted sheet first.
        move(last.distance);
        void getComputedStyle(panel).transform;
        resetDrag();
        if (shouldDismiss) dismiss();
        return;
      }
      if (shouldDismiss) {
        move(last.distance);
        dismiss();
        resetDrag();
        return;
      }
      resetDrag();
      if (last.distance && !reduce.matches && panel.animate) {
        rebound = panel.animate([{ translate: "0 " + last.distance + "px" }, { translate: "0 0" }],
          { duration: 180, easing: "cubic-bezier(.2,.85,.25,1)" });
      }
    }
    for (const handle of handles) {
      handle.classList.add("sheet-grip");
      handle.addEventListener("pointerdown", event => {
        if (drag || !event.isPrimary || event.button !== 0 || !mobile.matches || !enabled()
          || event.target.closest("input,button,select,a,textarea,summary,label")) return;
        rebound?.cancel();
        const initialOffset = layers ? Math.max(0, new DOMMatrixReadOnly(getComputedStyle(panel).transform).m42) : 0;
        handle.setPointerCapture(event.pointerId);
        drag = { id: event.pointerId, start: event.timeStamp, y: event.clientY, x: event.clientX,
          distance: initialOffset, height: panel.offsetHeight, initialOffset };
        if (initialOffset) move(initialOffset);
      });
      handle.addEventListener("pointermove", event => {
        if (!drag || drag.id !== event.pointerId) return;
        const distance = displacement(event);
        if (distance === drag.distance) return;
        drag.distance = distance;
        move(distance);
      });
      for (const type of ["pointerup", "pointercancel", "lostpointercapture"]) handle.addEventListener(type, finish);
    }
    if (layers) {
      const cancel = () => { if (drag && !enabled()) resetDrag(); };
      new MutationObserver(cancel).observe(panel, { attributes: true, attributeFilter: ["inert", "hidden", "class"] });
      mobile.addEventListener?.("change", () => { if (!mobile.matches && drag) resetDrag(); });
      document.addEventListener("visibilitychange", () => { if (document.hidden && drag) resetDrag(); });
    }
  }
  root.SloiSheetMotion = Object.freeze({ bind });
})(window);
