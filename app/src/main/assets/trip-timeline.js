(function (root) {
  "use strict";

  // Use actual seconds as weights. The planned wait is already net of
  // walking. waitAfter is a provider field included in the next waitSeconds.
  function segments(route) {
    const result = [];
    const push = (kind, seconds, leg) => {
      if (!Number.isFinite(seconds) || seconds <= 0) return;
      const previous = result.at(-1);
      if (kind === "walk" && previous?.kind === kind) previous.seconds += seconds;
      else result.push({ kind, seconds, leg });
    };
    let rides = 0;
    for (const leg of route.legs) {
      if (leg.mode === "transit") {
        if (rides && route.transferDuration > 0 && route.transfers > 0) {
          push("transfer", route.transferDuration / route.transfers);
        }
        if (!route.local) push("wait", leg.waitSeconds);
        rides++;
      }
      push(leg.mode, leg.duration, leg);
    }
    // If a provider reports additional time without identifying its source,
    // keep it distinct from a scheduled wait rather than inventing one.
    const difference = route.duration - result.reduce((sum, part) => sum + part.seconds, 0);
    if (result.length && difference > 1) push("other", difference);
    return result;
  }

  const names = { walk: "Пешком", bicycle: "На велосипеде", wait: "Ожидание", transfer: "Переход", other: "Прочее время" };
  function create(route) {
    const parts = segments(route);
    if (!parts.length) return null;
    const ui = root.SloiRoutingUI;
    const line = document.createElement("span");
    line.className = "trip-timeline";
    if (route.mode !== "transit") line.classList.add("is-simple");
    line.setAttribute("role", "img");
    const labels = [];
    for (const { kind, seconds, leg } of parts) {
      const section = document.createElement("span");
      section.className = "trip-part";
      section.dataset.kind = kind;
      section.style.flexGrow = String(seconds);
      const label = names[kind] || leg.label;
      const minutes = seconds < 60 ? "<1" : String(Math.round(seconds / 60));
      section.title = label + " · " + minutes + " мин";
      labels.push(section.title);
      if (kind === "transit") section.style.setProperty("--trip-color", ui.legColor(leg));
      if (route.mode === "transit") {
        const content = document.createElement("span");
        content.className = "trip-part-label";
        const kindIcon = kind === "transit" ? ui.legIcon(leg) : kind === "transfer" ? "walk" : kind;
        if (kindIcon !== "other") content.append(ui.icon(kindIcon));
        if (kind === "transit" && leg.routeNumber) {
          const number = document.createElement("span");
          number.className = "trip-number";
          number.textContent = leg.routeNumber;
          content.append(number);
        }
        const value = document.createElement("span");
        value.className = "trip-minutes";
        value.textContent = minutes;
        content.append(value);
        section.append(content);
      }
      line.append(section);
    }
    line.setAttribute("aria-label", labels.join(", "));
    return line;
  }
  root.SloiTripTimeline = Object.freeze({ segments, create });
})(typeof window === "undefined" ? globalThis : window);
