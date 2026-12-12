(function (root) {
  "use strict";

  const minZoom = 16;
  const baseNumberLayers = Object.freeze(["base-light:housenumber", "base-dark:housenumber"]);
  const buildingLayers = new Set(["buildings-flat", "buildings-3d", "building-numbers", "base-light:building",
    "base-dark:building", "basemap-volumes", ...baseNumberLayers]);
  const isBuildingLayer = id => buildingLayers.has(id) || id.startsWith("viewport-buildings-") || id.startsWith("viewport-building-numbers-");
  const uses = Object.freeze({
    apartments: "Многоквартирный дом", residential: "Жилой дом", house: "Жилой дом",
    detached: "Жилой дом", semidetached_house: "Жилой дом", terrace: "Жилой дом",
    dormitory: "Общежитие", hotel: "Гостиница", commercial: "Коммерческое здание",
    office: "Офисное здание", retail: "Торговое здание", supermarket: "Супермаркет",
    school: "Школа", university: "Университет", kindergarten: "Детский сад",
    hospital: "Больница", civic: "Общественное здание", public: "Общественное здание",
    industrial: "Промышленное здание", warehouse: "Склад", garage: "Гараж",
    garages: "Гаражи", parking: "Паркинг", church: "Церковь", cathedral: "Собор",
    chapel: "Часовня", mosque: "Мечеть", synagogue: "Синагога", train_station: "Вокзал",
    stadium: "Стадион", sports_hall: "Спортивный зал", construction: "Строящееся здание",
  });
  const clean = (value, limit = 160) => typeof value === "string" || Number.isFinite(value)
    ? String(value).replace(/\s+/gu, " ").trim().slice(0, limit) : "";

  function numberPaint(theme) {
    return {
      "text-color": theme === "dark" ? "#bfc9d5" : "#4e5866",
      "text-halo-color": theme === "dark" ? "#242b33" : "#f0f2f4",
      "text-halo-width": 1.1,
      "text-opacity": ["interpolate", ["linear"], ["zoom"], minZoom, .72, 16.65, 1],
    };
  }

  function labelLayer(id, source, theme, base = false) {
    const field = base ? "housenumber" : "house_number";
    return {
      id, type: "symbol", source, ...(base ? { "source-layer": "housenumber" } : {}), minzoom: minZoom,
      filter: ["all", ["has", field], ["!=", ["to-string", ["get", field]], ""]],
      layout: {
        "text-field": ["to-string", ["get", field]], "text-font": ["Noto Sans Regular"],
        "text-size": ["interpolate", ["linear"], ["zoom"], minZoom, 11, 17.5, 12.5, 19, 14], "text-padding": 5,
        "text-pitch-alignment": "viewport", "text-rotation-alignment": "viewport", "text-allow-overlap": false,
      },
      paint: numberPaint(theme),
    };
  }

  function ringContains(ring, [x, y]) {
    let inside = false;
    for (let i = 0, j = ring.length - 1; i < ring.length; j = i++) {
      const [xi, yi] = ring[i], [xj, yj] = ring[j];
      if ((yi > y) !== (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside;
    }
    return inside;
  }

  function containedNumber(building, numbers) {
    const geometry = building.geometry;
    const polygons = geometry?.type === "MultiPolygon" ? geometry.coordinates
      : geometry?.type === "Polygon" ? [geometry.coordinates] : [];
    let west = Infinity, south = Infinity, east = -Infinity, north = -Infinity;
    for (const [outer] of polygons) for (const [longitude, latitude] of outer) {
      west = Math.min(west, longitude); east = Math.max(east, longitude);
      south = Math.min(south, latitude); north = Math.max(north, latitude);
    }
    const values = new Set();
    for (const feature of numbers) {
      if (feature.geometry?.type !== "Point") continue;
      const [longitude, latitude] = feature.geometry.coordinates;
      if (longitude < west || longitude > east || latitude < south || latitude > north) continue;
      const location = feature.geometry.coordinates;
      if (!polygons.some(([outer, ...holes]) => ringContains(outer, location) && !holes.some(hole => ringContains(hole, location)))) continue;
      const value = clean(feature.properties?.housenumber, 48);
      if (value) values.add(value);
      if (values.size > 1) return "";
    }
    return values.values().next().value || "";
  }

  function details(properties = {}, knownNumber = "") {
    const name = clean(properties.name), street = clean(properties.street);
    const number = clean(properties.house_number || properties.housenumber || knownNumber, 48);
    const address = street && number ? `${street}, ${number}` : "";
    const use = [properties.building_use, properties.building_type]
      .map(value => Object.hasOwn(uses, value) ? uses[value] : "").find(Boolean);
    const rows = [];
    if (name && address && address !== name) rows.push(address);
    if (name && number && !address) rows.push(`Номер дома: ${number}`);
    if (use && use !== name) rows.push(use);
    const levels = clean(properties.levels, 8);
    if (/^\d{1,3}(?:[.,]\d)?$/u.test(levels) && Number(levels.replace(",", ".")) > 0) rows.push(`Этажей: ${levels.replace(".", ",")}`);
    const height = Number(properties.height), taggedHeight = Number(properties.building_height);
    const measured = taggedHeight > 0 ? taggedHeight : properties.height_source === "height" && height < 180 ? height : 0;
    const estimate = properties.height_source === "levels" ? height : Number(properties.render_height);
    if (measured > 0 && Number.isFinite(measured)) rows.push(`Высота: ${Math.round(measured)} м`);
    else if (estimate > 0 && Number.isFinite(estimate)) rows.push(`Высота: ≈ ${Math.round(estimate)} м`);
    return { title: name || address || (number ? `Дом ${number}` : "Здание"), address, rows };
  }

  root.SloiBuildingInfo = Object.freeze({ labelLayer, numberPaint, containedNumber, details, isBuildingLayer, baseNumberLayers, minZoom });
})(typeof window !== "undefined" ? window : globalThis);
