(function (root) {
  "use strict";

  const { palette } = root.SloiSavedPlaces;
  const colorNames = ["Синий", "Фиолетовый", "Розовый", "Красный", "Оранжевый", "Золотой", "Зелёный", "Бирюзовый"];
  const source = "bookmarks";
  const points = "bookmark-pins", labels = "bookmark-names";
  const clusters = "bookmark-groups", numbers = "bookmark-counts";

  // Only the location, short name and marker key go to MapLibre. A trip is
  // represented by its destination. Planning it is an explicit tap action.
  function collect(places, trips) {
    const enabled = places.mapEnabled() && !places.loadError;
    const groups = new Map(places.mapCategories().map(group => [group.id, { ...group, count: 0 }]));
    const items = new Map(), features = [];
    function add(item, symbol, point) {
      const group = groups.get(item.categoryId) || groups.get("");
      group.count++;
      if (!enabled || !group.visible) return;
      const key = (symbol === "route" ? "trip:" : "place:") + item.id;
      const color = item.marker?.color || group.color;
      const tone = palette.indexOf(color);
      const coordinates = [point.longitude, point.latitude];
      const letters = Array.from(item.name);
      const name = letters.length > 30 ? letters.slice(0, 29).join("") + "…" : item.name;
      // Only controlled names and hex digits enter the map's sprite keys.
      const custom = item.marker?.text;
      const mark = custom ? "text-" + Array.from(custom, ch => ch.codePointAt(0).toString(16)).join("_") : item.marker?.icon ? "icon-" + item.marker.icon : symbol;
      const icon = "bookmark-" + mark + "-" + tone;
      features.push({ type: "Feature", geometry: { type: "Point", coordinates },
        properties: { key, name, tone, icon } });
      items.set(key, { item, symbol, group, coordinates });
    }
    for (const place of places.list()) add(place, place.role, place);
    for (const trip of trips.list()) add(trip, "route", trip.to);
    return { enabled, groups, items, data: { type: "FeatureCollection", features } };
  }

  // Render once per distinct appearance, not once per bookmark or map frame.
  // Android's own font fallback draws compound emoji without network glyphs.
  function ensureIcon(map, id, symbol, color, marker) {
    if (map.hasImage(id)) return;
    const style = root.SloiBookmarkStyle;
    const scale = 3, size = 32, label = marker?.text;
    const canvas = document.createElement("canvas");
    const ctx = canvas.getContext("2d");
    const font = '600 15px Roboto, "Noto Sans", system-ui, sans-serif';
    ctx.font = font;
    const width = label ? Math.max(size, Math.min(64, Math.ceil(ctx.measureText(label).width) + 16)) : size;
    canvas.width = width * scale;
    canvas.height = size * scale;
    ctx.scale(scale, scale);
    ctx.beginPath();
    ctx.arc(16, 16, 14, Math.PI / 2, Math.PI * 1.5);
    ctx.arc(width - 16, 16, 14, Math.PI * 1.5, Math.PI / 2);
    ctx.closePath();
    ctx.fillStyle = color;
    ctx.fill();
    ctx.fillStyle = style.ink(color);
    if (label) {
      ctx.font = font;
      ctx.textAlign = "center";
      ctx.textBaseline = "middle";
      ctx.fillText(label, width / 2, size / 2 + .5, width - 10);
    } else {
      const svg = style.glyph(marker, symbol);
      const box = svg.viewBox.baseVal;
      ctx.translate(7, 7);
      ctx.scale(18 / box.width, 18 / box.height);
      ctx.translate(-box.x, -box.y);
      for (const path of svg.querySelectorAll("path")) ctx.fill(new Path2D(path.getAttribute("d")));
    }
    map.addImage(id, ctx.getImageData(0, 0, canvas.width, canvas.height), { pixelRatio: scale });
  }

  const single = ["!", ["has", "point_count"]];
  const cluster = ["has", "point_count"];
  const text = { "text-font": ["Noto Sans Bold"], "text-pitch-alignment": "viewport", "text-rotation-alignment": "viewport" };
  function namePaint(theme) {
    return { "text-color": theme === "dark" ? "#f5f6fa" : "#26324a",
      "text-halo-color": theme === "dark" ? "#191f28" : "#ffffff", "text-halo-width": 1.7 };
  }

  function addLayers(map, data, theme, before) {
    // Cluster the filtered data, never the full collection. Hidden locations
    // must not affect a count, its center, the camera fit, or a subsequent tap.
    const max = Math.floor(map.getMaxZoom());
    map.addSource(source, { type: "geojson", data, maxzoom: max + 1,
      cluster: true, clusterRadius: 30, clusterMaxZoom: max,
      clusterProperties: { low: ["min", ["get", "tone"]], high: ["max", ["get", "tone"]] } });
    const tone = ["at", ["to-number", ["get", "low"]], ["literal", palette]];
    map.addLayer({ id: clusters, source, type: "circle", filter: cluster,
      paint: { "circle-radius": ["step", ["get", "point_count"], 13, 100, 16],
        "circle-pitch-alignment": "viewport", "circle-pitch-scale": "viewport",
        "circle-color": ["case", ["==", ["get", "low"], ["get", "high"]], ["to-color", tone], "#455672"],
        "circle-stroke-width": 0 } }, before);
    map.addLayer({ id: numbers, source, type: "symbol", filter: cluster,
      layout: { ...text, "text-field": ["to-string", ["get", "point_count"]], "text-size": 12,
        "text-allow-overlap": true, "text-padding": 8 }, paint: { "text-color": "#fff" } }, before);
    map.addLayer({ id: labels, source, type: "symbol", filter: single, minzoom: 13,
      layout: { ...text, "text-field": ["get", "name"], "text-size": 12, "text-max-width": 10,
        "text-variable-anchor": ["top", "bottom", "left", "right"], "text-radial-offset": 1.75,
        "text-padding": 3, "text-line-height": 1.1 }, paint: namePaint(theme) }, before);
    map.addLayer({ id: points, source, type: "symbol", filter: single,
      layout: { "icon-image": ["get", "icon"], "icon-padding": 1, "icon-allow-overlap": true,
        "icon-pitch-alignment": "viewport", "icon-rotation-alignment": "viewport" } }, before);
  }

  function setVisibility(map, allowed) {
    if (!map?.getSource(source)) return;
    const visibility = allowed ? "visible" : "none";
    for (const id of [points, labels, clusters, numbers]) {
      if ((map.getLayoutProperty(id, "visibility") || "visible") !== visibility) {
        map.setLayoutProperty(id, "visibility", visibility);
      }
    }
  }

  const customSprites = new WeakMap();
  function renderMap(map, snapshot, theme, before, allowed) {
    const { data, items } = snapshot;
    const current = map.getSource(source);
    if (!current && !items.size) return;
    const sprites = customSprites.get(map) || { allocated: new Set(), pending: false };
    const active = new Set();
    for (const { properties } of data.features) {
      const { symbol, item: { marker } } = items.get(properties.key);
      ensureIcon(map, properties.icon, symbol, palette[properties.tone], marker);
      if (marker?.icon || marker?.text) {
        active.add(properties.icon);
        sprites.allocated.add(properties.icon);
      }
    }
    if (!current) addLayers(map, data, theme, before);
    else current.setData(data);
    // Defer eviction while the worker may still draw the previous snapshot.
    // Keep the small set of built-in role sprites shared between categories.
    sprites.active = active;
    customSprites.set(map, sprites);
    if (!sprites.pending && sprites.allocated.size > active.size) {
      sprites.pending = true;
      map.once("idle", () => {
        sprites.pending = false;
        for (const id of sprites.allocated) {
          if (sprites.active.has(id)) continue;
          if (map.hasImage(id)) map.removeImage(id);
          sprites.allocated.delete(id);
        }
      });
    }
    setVisibility(map, allowed);
  }

  function fit(map, items) {
    const bounds = new root.maplibregl.LngLatBounds();
    for (const { coordinates } of items.values()) bounds.extend(coordinates);
    const area = root.SloiMapCamera.panelViewport(map.getCanvas(), null, 28);
    const padding = area ? { left: area.left, top: area.top, right: map.getCanvas().clientWidth - area.right,
      bottom: map.getCanvas().clientHeight - area.bottom } : 36;
    return root.SloiMapCamera.fitBounds(map, bounds, { padding, maxZoom: 16.5, eventData: { sloiOverview: source } });
  }

  function node(tag, className, text) {
    const el = document.createElement(tag);
    el.className = className;
    if (text) el.textContent = text;
    if (tag === "button") el.type = "button";
    return el;
  }

  function install({ places, trips, distances, detail, controls, createSwitch, onFit, onManage, onOpen, onGroup, onHaptic }) {
    let snapshot = collect(places, trips), map, theme, before, expanded;
    const visible = () => snapshot.items.size > 0 && distances.visible(source) !== false;
    const list = node("div", "bookmark-categories-map");
    const header = node("div", "bookmark-map-heading");
    const heading = node("h2", "section-label", "Категории");
    const all = node("button", "text-action");
    const allSelected = () => [...list.children].every(row => snapshot.groups.get(row.dataset.bookmarkCategory)?.visible);
    all.addEventListener("click", () => change(() => places.setAllMapCategories(!allSelected())));
    header.append(heading, all);
    const view = node("button", "primary-button bookmark-fit", "Показать выбранные");
    const manage = node("button", "text-action bookmark-manage", "Мои закладки");
    const status = node("p", "module-status is-error");
    const sheetStatus = status.cloneNode();
    sheetStatus.classList.add("bookmark-layer-status");
    controls[0].closest(".extension-row").append(sheetStatus);
    for (const notice of [status, sheetStatus]) notice.setAttribute("role", "alert");
    view.prepend(root.SloiIcons.create("map"));
    view.addEventListener("click", () => {
      if (!map || !snapshot.items.size) return;
      onFit();
      fit(map, snapshot.items);
    });
    manage.addEventListener("click", () => onManage(!list.childElementCount));
    detail.append(header, list, status, view, manage);

    function error(message) {
      for (const notice of [status, sheetStatus]) {
        notice.hidden = !message;
        notice.textContent = message || "";
      }
    }
    function change(commit) {
      try { commit(); }
      catch (err) {
        error(err.message);
        syncControls();
        return false;
      }
      error("");
      onHaptic();
      return true;
    }
    function syncControls() {
      for (const control of controls) {
        control.checked = snapshot.enabled;
        control.disabled = places.loadError;
      }
      all.hidden = list.childElementCount < 2;
      all.disabled = !snapshot.enabled;
      all.textContent = allSelected() ? "Снять все" : "Выбрать все";
      for (const row of list.children) {
        const group = snapshot.groups.get(row.dataset.bookmarkCategory);
        if (!group) continue;
        const toggle = row.querySelector("input");
        toggle.checked = group.visible;
        toggle.disabled = !snapshot.enabled;
        const trigger = row.querySelector(".bookmark-color");
        trigger.style.setProperty("--bookmark-color", group.color);
        trigger.setAttribute("aria-label", "Цвет «" + group.name + "» — " + colorNames[palette.indexOf(group.color)]);
      }
      view.hidden = !snapshot.items.size;
    }
    function closePalette(focus = false) {
      if (!expanded) return false;
      const { trigger, colors } = expanded;
      trigger.setAttribute("aria-expanded", "false");
      colors.remove();
      expanded = null;
      if (focus) trigger.focus({ preventScroll: true });
      return true;
    }
    function openPalette(trigger, id) {
      const same = expanded?.trigger === trigger;
      closePalette();
      if (same) return;
      const group = snapshot.groups.get(id);
      const colors = node("div", "bookmark-palette");
      colors.setAttribute("role", "group");
      colors.setAttribute("aria-label", "Цвет категории «" + group.name + "»");
      palette.forEach((color, i) => {
        const choice = node("button", "bookmark-swatch");
        choice.setAttribute("aria-label", colorNames[i]);
        choice.setAttribute("aria-pressed", String(color === group.color));
        choice.style.setProperty("--bookmark-color", color);
        if (color === group.color) choice.append(root.SloiIcons.create("check"));
        choice.addEventListener("click", () => {
          if (change(() => places.setMapCategory(id, { color }))) closePalette(true);
        });
        colors.append(choice);
      });
      expanded = { trigger, colors };
      trigger.setAttribute("aria-expanded", "true");
      trigger.parentElement.append(colors);
      colors.scrollIntoView({ block: "nearest" });
    }
    function showSettings() {
      closePalette();
      const rows = [];
      for (const group of snapshot.groups.values()) {
        if (!group.id && !group.count && snapshot.groups.size > 1) continue;
        const row = node("div", "bookmark-map-row");
        row.dataset.bookmarkCategory = group.id;
        const trigger = node("button", "bookmark-color");
        const badge = node("span", "bookmark-chip");
        badge.append(root.SloiIcons.create("bookmark"));
        const name = node("span", "bookmark-group-name", group.name);
        name.dir = "auto";
        trigger.setAttribute("aria-expanded", "false");
        trigger.append(badge, name, node("span", "bookmark-total", String(group.count)));
        trigger.addEventListener("click", () => openPalette(trigger, group.id));
        const { label } = createSwitch("Показывать «" + group.name + "»", visible =>
          change(() => places.setMapCategory(group.id, { visible })));
        row.append(trigger, label);
        rows.push(row);
      }
      const empty = snapshot.groups.size === 1 && !snapshot.groups.get("").count;
      heading.textContent = empty ? "Пока нет закладок" : "Категории";
      manage.textContent = empty ? "Добавить место" : "Мои закладки";
      list.replaceChildren(...(empty ? [] : rows));
      error(places.loadError ? "Не удалось прочитать сохранённые места" :
        trips.loadError ? "Не удалось прочитать сохранённые маршруты" : "");
      syncControls();
    }
    function refresh() {
      const previous = snapshot;
      snapshot = collect(places, trips);
      syncControls();
      if (map && JSON.stringify(snapshot.data) !== JSON.stringify(previous.data)) renderMap(map, snapshot, theme, before, visible());
    }
    async function activate(feature, current) {
      const { key, cluster_id, point_count } = feature.properties;
      if (key) {
        const record = snapshot.items.get(key);
        if (record) onOpen(record);
        return;
      }
      // Coincident bookmarks (e.g. a place and a trip there) may never
      // separate at the maximum zoom. Give them an explicit choice list.
      const previous = snapshot, src = map.getSource(source);
      try {
        const zoom = await src.getClusterExpansionZoom(cluster_id);
        if (previous !== snapshot || !visible() || !current()) return;
        if (zoom <= map.getMaxZoom() && zoom > map.getZoom()) {
          map.easeTo({ center: feature.geometry.coordinates, zoom: Math.min(map.getMaxZoom(), zoom + .3),
            duration: root.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 350 },
            distances.inOverview("bookmarks") ? { sloiOverview: "bookmarks" } : {});
          return;
        }
        const leaves = await src.getClusterLeaves(cluster_id, point_count, 0);
        if (previous !== snapshot || !visible() || !current()) return;
        const records = leaves.map(leaf => snapshot.items.get(leaf.properties.key)).filter(Boolean);
        if (records.length) onGroup(records, feature.geometry.coordinates);
      } catch (_) { /* Replaced source. A tap on the previous cluster is obsolete. */ }
    }
    syncControls();
    error("");
    return Object.freeze({
      setEnabled: enabled => change(() => places.setMapEnabled(enabled)),
      active: () => snapshot.items.size > 0,
      showSettings, back: () => closePalette(true), refresh, activate,
      hit: feature => feature.source === source && visible(),
      attach(target, mode, anchor) {
        map = target; theme = mode; before = anchor;
        renderMap(map, snapshot, theme, before, visible());
        const unsubscribe = distances.subscribe(source, () => setVisibility(map, visible()));
        map.once("remove", unsubscribe);
      },
      setTheme(mode) {
        if (theme === mode) return;
        theme = mode;
        if (map?.getLayer(labels)) {
          for (const [property, value] of Object.entries(namePaint(theme))) map.setPaintProperty(labels, property, value);
        }
      },
    });
  }
  root.SloiBookmarkLayer = Object.freeze({ install, collect });
})(typeof window !== "undefined" ? window : globalThis);
