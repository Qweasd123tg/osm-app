(function (root) {
  "use strict";

  // Only the top grip or title owns this gesture. The map, text fields,
  // scrollers and horizontal route cards keep their own pointer streams.
  function bind(panel, handles, dismiss, enabled = () => true) {
    const mobile = matchMedia("(max-width: 799px)");
    const reduce = matchMedia("(prefers-reduced-motion: reduce)");
    let drag, rebound;
    function displacement(event) {
      const dy = event.clientY - drag.y;
      if (!drag.distance && (dy < 6 || dy < Math.abs(event.clientX - drag.x))) return 0;
      return Math.min(drag.height, Math.max(0, dy));
    }
    function finish(event) {
      if (!drag || event.pointerId !== drag.id) return;
      // Android may coalesce the last move of a quick flick. Use the release
      // position for both a completed swipe and a return to the starting point.
      if (event.type === "pointerup") drag.distance = displacement(event);
      const last = drag;
      drag = null;
      panel.classList.remove("is-dragging");
      panel.style.removeProperty("translate");
      if (!last.distance || panel.hidden || panel.inert || !enabled()) return;
      const velocity = last.distance / Math.max(1, event.timeStamp - last.start);
      if (event.type === "pointerup" && (last.distance >= Math.min(last.height * .24, 96)
        || (last.distance > 34 && velocity > .55))) {
        dismiss();
      } else if (!reduce.matches && panel.animate) {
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
        handle.setPointerCapture(event.pointerId);
        drag = { id: event.pointerId, start: event.timeStamp, y: event.clientY, x: event.clientX,
          distance: 0, height: panel.offsetHeight };
      });
      handle.addEventListener("pointermove", event => {
        if (!drag || drag.id !== event.pointerId) return;
        const distance = displacement(event);
        if (distance === drag.distance) return;
        drag.distance = distance;
        panel.classList.add("is-dragging");
        panel.style.translate = "0 " + drag.distance + "px";
      });
      for (const type of ["pointerup", "pointercancel", "lostpointercapture"]) handle.addEventListener(type, finish);
    }
  }
  root.SloiSheetMotion = Object.freeze({ bind });
})(window);
