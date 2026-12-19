(function (root) {
  "use strict";
  // Local vector symbols stay crisp in the Android WebView, offline and at any density.
  const paths = {
    search: "M11 18a7 7 0 1 0 0-14 7 7 0 0 0 0 14Zm5-2 5 5",
    close: "M6 6l12 12M6 18 18 6",
    back: "M20 12H4m7-7-7 7 7 7",
    edit: "m15 5 4 4M4 20l4.5-.9L21 6.5 17.5 3 5 15.5Z",
    bookmark: "M6 5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v16l-6-4-6 4Z",
    home: "m3 10 9-7 9 7v9a2 2 0 0 1-2 2h-4v-7H9v7H5a2 2 0 0 1-2-2Z",
    work: "M4 7h16a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2ZM8 7V5a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2M2 12a29 29 0 0 0 20 0m-10 0v3",
    history: "M4 8a9 9 0 1 1-.5 7M3 4v5h5m4-2v5l3.5 2",
    place: "M19.5 10c0 5.2-7.5 12-7.5 12S4.5 15.2 4.5 10a7.5 7.5 0 0 1 15 0ZM12 13a3 3 0 1 0 0-6 3 3 0 0 0 0 6Z",
    map: "m3 6 6-3 6 3 6-3v15l-6 3-6-3-6 3ZM9 3v15m6-12v15",
    target: "M20 12a8 8 0 1 1-16 0 8 8 0 0 1 16 0ZM12 1v3m0 16v3M1 12h3m16 0h3m-8 0a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z",
    route: "M5.5 21a2.5 2.5 0 1 1 0-5 2.5 2.5 0 0 1 0 5ZM8 18.5h9a3.25 3.25 0 1 0 0-6.5H8a3.25 3.25 0 0 1 0-6.5h12M17 2l3.5 3.5L17 9",
    from: "M4 21v-9a6 6 0 0 1 6-6h10M16 2l4 4-4 4M2 21h4",
    direction: "M8 15v-3a2 2 0 0 1 2-2h6m-3-3 3 3-3 3M10.6 2.9a2 2 0 0 1 2.8 0l7.7 7.7a2 2 0 0 1 0 2.8l-7.7 7.7a2 2 0 0 1-2.8 0l-7.7-7.7a2 2 0 0 1 0-2.8Z",
    share: "M8 11l8-5M8 13l8 5M8 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0Zm13-7a3 3 0 1 1-6 0 3 3 0 0 1 6 0Zm0 14a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z",
    copy: "M10 8h9a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-9a2 2 0 0 1-2-2v-9a2 2 0 0 1 2-2ZM3 15V5a2 2 0 0 1 2-2h10",
    check: "m4 12 5 5L20 6",
    download: "M12 3v12m-5-5 5 5 5-5M4 16v3a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-3",
    refresh: "M20 9a8.5 8.5 0 0 0-15-2L3 10m0-6v6h6m-5 5a8.5 8.5 0 0 0 15 2l2-3m0 6v-6h-6",
    trash: "M3.5 6h17M9 6V3h6v3M5.5 6l.9 13a2 2 0 0 0 2 2h7.2a2 2 0 0 0 2-2l.9-13M10 10v7m4-7v7",
    layers: "m2 7 10-5 10 5-10 5-10-5Zm1 5 9 4.5 9-4.5M3 17l9 4.5 9-4.5",
    ruler: "M3 7h18v10H3zM7 7v5m5-5v3m5-3v5",
    buildings: "M3 21h18M5 21V4a1 1 0 0 1 1-1h7a1 1 0 0 1 1 1v17m0-11h5a1 1 0 0 1 1 1v10M8 7h.5m2.5 0h.5M8 11h.5m2.5 0h.5M8 15h.5m2.5 0h.5",
    shadows: "M12 3a9 9 0 1 1 0 18 9 9 0 0 1 0-18Zm0 0v18m0-13 3.5-3.5M12 12l6-6m-6 10 8-8m-8 12 9-9m-5 9 4-4",
    power: "M6 7h12a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2h2Zm17 4v4M6 11v4m4-4v4",
    add: "M12 4v16m-8-8h16",
    skate: "M2 10q1.5 3 5 3h10q3.5 0 5-3M7 19a1.7 1.7 0 1 0 0-3.4A1.7 1.7 0 1 0 7 19Zm10 0a1.7 1.7 0 1 0 0-3.4 1.7 1.7 0 1 0 0 3.4ZM9 7h6m-3-3v6",
    wind: "M3 8h10a2.5 2.5 0 1 0-2.5-2.5M2 12h17a2.5 2.5 0 1 0-2.5-2.5M4 16h10a2.5 2.5 0 1 1-2.5 2.5",
    next: "m9 5 7 7-7 7",
    water: "M19.5 14a7.5 7.5 0 0 1-15 0C4.5 9.8 12 2 12 2s7.5 7.8 7.5 12ZM8 14c0 2 1 3.4 3 4",
    stop: "M6 3h12a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2ZM12 16v6m-4 0h8M8 7h8v5H8z",
  };

  const pathFor = name => paths[name === "favorite" ? "bookmark" : name] || paths.place;
  function create(name) {
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    const path = document.createElementNS(svg.namespaceURI, "path");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("aria-hidden", "true");
    svg.setAttribute("class", "ui-icon");
    path.setAttribute("d", pathFor(name));
    path.setAttribute("fill", "none");
    path.setAttribute("stroke", "currentColor");
    path.setAttribute("stroke-width", "1.85");
    path.setAttribute("stroke-linecap", "round");
    path.setAttribute("stroke-linejoin", "round");
    svg.append(path);
    return svg;
  }
  root.SloiIcons = Object.freeze({ create, pathFor });
})(typeof window !== "undefined" ? window : globalThis);
