(function (root) {
  "use strict";

  function create(name) {
    const symbols = root.SloiRouteSymbols;
    return symbols.create(name === "stop" ? "station" : name, "ui-icon") ||
      symbols.create("place", "ui-icon");
  }

  root.SloiIcons = Object.freeze({ create });
})(typeof window !== "undefined" ? window : globalThis);
