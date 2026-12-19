(function (root) {
  "use strict";

  const key = "sloi-layer-distances";
  const choices = [0, 50, 100, 150, 200, 250, 300, 500, 750, 1000, 1500, 2000, 3000, 5000, 10000, 20000, -1];
  const names = new Map([
    ["spb-live", "Транспорт сейчас"], ["spb-bus", "Линии транспорта"],
    ["spb-stops", "Остановки"], ["spb-metro", "Метро"], ["journey", "Маршрут А → Б"],
    ["bookmarks", "Закладки"], ["buildings", "3D-здания"], ["shadows", "Тени"],
    ["wind", "Ветер"], ["skate", "Покрытие для скейта"],
  ]);
  const valid = id => typeof id === "string" && (names.has(id) || /^custom-[a-z0-9-]{1,60}$/.test(id));
  // These overlays have a bounded working set. A preference can
  // shorten the draw distance, never force unbounded geometry or field work.
  const limits = new Map([["buildings", 250], ["shadows", 500], ["wind", 2000]]);
  function selectable(id, distance) {
    return choices.includes(distance) && (!limits.has(id) || (distance >= 0 && distance <= limits.get(id)));
  }
  function label(value) {
    if (value === 0) return "Авто";
    if (value === -1) return "Не скрывать";
    return value < 1000 ? value + " м" : String(value / 1000).replace(".", ",") + " км";
  }

  function create({ storage }) {
    const ranges = new Map(), listeners = new Map();
    let meters = 0, overview = null;
    try {
      const raw = JSON.parse(storage.getItem(key));
      if (raw?.version === 1 && raw.ranges && typeof raw.ranges === "object" && !Array.isArray(raw.ranges)) {
        for (const [id, value] of Object.entries(raw.ranges)) {
          if (valid(id) && value && selectable(id, value) && ranges.size < 32) ranges.set(id, value);
        }
      }
    } catch (_) { /* Missing or unreadable preferences keep each layer's native defaults. */ }

    const value = id => ranges.get(id) || 0;
    // Undefined lets the module keep its own detail levels in automatic mode.
    function visible(id) {
      const limit = value(id);
      return limit ? id === overview || limit === -1 || meters <= limit : undefined;
    }
    function subscribe(id, callback) {
      if (!listeners.has(id)) listeners.set(id, new Set());
      const set = listeners.get(id);
      set.add(callback);
      return () => { set.delete(callback); if (!set.size) listeners.delete(id); };
    }
    function notify(id) {
      for (const listener of listeners.get(id) || []) listener(visible(id));
    }
    // "Show on map" must not fit a collection to an empty map. A tagged fit
    // grants only its own layer a temporary exception, never stored on disk.
    function beginMove(id) {
      const next = value(id) > 0 ? id : null;
      if (next === overview) return;
      const last = overview;
      overview = next;
      if (last && meters > value(last)) notify(last);
      if (next && meters > value(next)) notify(next);
    }
    function update(scale) {
      if (!Number.isFinite(scale) || scale <= 0 || scale === meters) return;
      const last = meters;
      meters = scale;
      // On a pan or zoom only a threshold crossing can touch the style.
      for (const [id, limit] of ranges) {
        if (id !== overview && limit > 0 && (last <= limit) !== (meters <= limit)) notify(id);
      }
    }
    function set(id, next) {
      if (!valid(id) || !selectable(id, next)) throw new Error("Проверьте дальность показа");
      if (value(id) === next) return;
      const entries = new Map(ranges);
      if (!next) entries.delete(id);
      else entries.set(id, next);
      try {
        storage.setItem(key, JSON.stringify({ version: 1, ranges: Object.fromEntries(entries) }));
      } catch (_) { throw new Error("Не удалось сохранить дальность показа"); }
      if (!next) ranges.delete(id); else ranges.set(id, next);
      if (id === overview) overview = null;
      notify(id);
    }

    // MapLibre retains the original zoom thresholds for text, entrances
    // and transitions. Only the primary symbol can appear earlier on request.
    function bindSource(map, id, localId, specs) {
      if (!names.has(id)) return () => {};
      const route = id === "spb-bus";
      const captured = specs.map(spec => ({ spec, layer: map.getLayer(spec.id) }));
      function apply() {
        for (const { spec, layer } of captured) {
          if (!layer || map.getLayer(spec.id) !== layer) continue;
          const point = spec.type === "symbol" || spec.type === "circle";
          const stop = point && route;
          const allowed = visible(id) !== false && (!stop || visible("spb-stops") !== false);
          const marker = point && !spec.id.endsWith("-label") && localId !== "entrances";
          if (marker && spec.minzoom) {
            const manual = value(stop ? "spb-stops" : id) !== 0;
            const minZoom = manual ? 0 : spec.minzoom;
            if ((layer.minzoom || 0) !== minZoom) map.setLayerZoomRange(spec.id, minZoom, spec.maxzoom ?? 24);
          }
          const visibility = allowed ? "visible" : "none";
          if ((map.getLayoutProperty(spec.id, "visibility") || "visible") !== visibility) {
            map.setLayoutProperty(spec.id, "visibility", visibility);
          }
        }
      }
      apply();
      const release = subscribe(id, apply);
      const stops = route && subscribe("spb-stops", apply);
      return () => { release(); if (stops) stops(); };
    }

    function control(id, title = names.get(id)) {
      const field = document.createElement("label");
      field.className = "distance-setting";
      const name = document.createElement("span");
      name.textContent = title;
      const select = document.createElement("select");
      select.dataset.layerDistance = id;
      select.setAttribute("aria-label", "Скрывать при отдалении · " + (names.get(id) || title));
      for (const choice of choices) if (selectable(id, choice)) select.append(new Option(label(choice), String(choice)));
      select.value = String(value(id));
      const problem = document.createElement("span");
      problem.className = "is-error"; problem.setAttribute("role", "alert"); problem.hidden = true;
      select.addEventListener("change", () => {
        problem.hidden = true;
        try {
          set(id, Number(select.value));
          for (const other of document.querySelectorAll("[data-layer-distance]")) {
            if (other.dataset.layerDistance === id) other.value = select.value;
          }
        } catch (error) {
          select.value = String(value(id));
          problem.textContent = error.message; problem.hidden = false;
        }
      });
      field.append(name, select, problem);
      return field;
    }

    return Object.freeze({ value, visible, set, update, beginMove, subscribe, bindSource, control,
      inOverview: id => overview === id,
      render(container, available = () => true) {
        container.replaceChildren(...[...names].filter(([id]) => available(id)).map(([id, title]) => control(id, title)));
      },
      supports: valid });
  }
  root.SloiLayerDistances = Object.freeze({ create });
})(typeof window !== "undefined" ? window : globalThis);
