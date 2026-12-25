(function (root) {
  "use strict";

  const key = "sloi-saved-places";
  const roles = Object.freeze({ home: "Дом", work: "Работа", favorite: "Закладка" });
  const palette = Object.freeze(["#3272dc", "#7852ce", "#c33d8c", "#d33948", "#ce6417", "#ad7913", "#25824d", "#008586"]);
  const categoryColors = [...palette.slice(1), palette[0]];
  const limit = 200;
  const clean = (text, max) => typeof text === "string" ? text.trim().replace(/\s+/g, " ").slice(0, max).replace(/[\uD800-\uDBFF]$/, "") : "";
  const valid = (lat, lon) => Number.isFinite(lat) && Math.abs(lat) <= 85 && Number.isFinite(lon) && Math.abs(lon) <= 180;
  const coordinates = ({ latitude, longitude }) => [latitude, longitude].map(n => Number(n.toFixed(6))).join(", ");
  const samePoint = (a, b) => a && b && Math.abs(a.latitude - b.latitude) < .000005 && Math.abs(a.longitude - b.longitude) < .000005;
  const idPattern = /^[a-zA-Z0-9_-]{1,48}$/;
  const fold = text => text.toLowerCase().replace(/ё/g, "е");
  const newId = () => root.crypto?.randomUUID?.() || ("p" + Date.now().toString(36) + Math.random().toString(36).slice(2));
  function normalize(value, groups) {
    if (!value || typeof value.id !== "string" || !idPattern.test(value.id) || !Object.hasOwn(roles, value.role)
      || !valid(value.latitude, value.longitude)) return null;
    const address = clean(value.address, 240);
    const name = value.role === "favorite" ? clean(value.name, 80) : roles[value.role];
    if (!name) return null;
    const categoryId = groups.some(group => group.id === value.categoryId) ? value.categoryId : "";
    const marker = root.SloiBookmarkStyle?.normalize(value.marker);
    return { id: value.id, role: value.role, name, address, latitude: value.latitude, longitude: value.longitude,
      categoryId, pinned: value.pinned === true, ...(marker ? { marker } : {}) };
  }

  const copy = item => ({ ...item, ...(item.marker ? { marker: { ...item.marker } } : {}) });

  function mapPreferences(value, defaultColor) {
    return {
      color: palette.includes(value?.color) ? value.color : defaultColor,
      visible: typeof value?.visible === "boolean" ? value.visible : true,
    };
  }

  function nextCategoryColor(groups, uncategorized) {
    const usage = new Map(categoryColors.map(color => [color, 0]));
    for (const { color } of [uncategorized, ...groups]) {
      if (usage.has(color)) usage.set(color, usage.get(color) + 1);
    }
    return categoryColors.reduce((best, color) => usage.get(color) < usage.get(best) ? color : best);
  }

  function create({ storage, onChange } = {}) {
    let entries = [], groups = [];
    let uncategorized = mapPreferences(null, palette[0]);
    let enabled = true;
    let loadError = false;
    try {
      const raw = storage?.getItem(key);
      if (raw != null) {
        if (typeof raw !== "string" || raw.length > 256 * 1024) throw new Error();
        const data = JSON.parse(raw);
        if (data?.version !== 1 || !Array.isArray(data.places) || data.places.length > limit) throw new Error();
        // Old version-1 collections may lack categories, pin flags or map preferences.
        uncategorized = mapPreferences(data.uncategorized, palette[0]);
        enabled = data.mapEnabled !== false;
        for (const group of Array.isArray(data.categories) ? data.categories : []) {
          const name = clean(group?.name, 48);
          if (groups.length < limit && name && typeof group.id === "string" && idPattern.test(group.id) && !groups.some(g => g.id === group.id)) {
            groups.push({ id: group.id, name, ...mapPreferences(group) });
          }
        }
        for (const group of groups) {
          if (!group.color) group.color = nextCategoryColor(groups, uncategorized);
        }
        for (const value of data.places) {
          const item = normalize(value, groups);
          if (!item || entries.some(e => e.id === item.id || (item.role !== "favorite" && item.role === e.role))) continue;
          entries.push(item);
        }
      }
    } catch (_) { loadError = true; }

    function commit({ places = entries, categories = groups, ungrouped = uncategorized, mapEnabled = enabled }) {
      if (loadError) throw new Error("Не удалось прочитать сохранённые места");
      if (places.length > limit) throw new Error("Сохранено 200 мест. Удалите одно из них");
      if (!storage) throw new Error("Хранилище мест недоступно");
      try { storage.setItem(key, JSON.stringify({ version: 1, places, categories, uncategorized: ungrouped, mapEnabled })); }
      catch (_) { throw new Error("Не удалось сохранить изменения на устройстве"); }
      entries = places;
      groups = categories;
      uncategorized = ungrouped;
      enabled = mapEnabled;
      try { onChange?.(); } catch (_) { /* The write has already succeeded. */ }
    }

    function categories() {
      return groups.map(({ id, name }) => ({ id, name }));
    }
    function mapCategories() {
      return [...groups.map(group => ({ ...group })), { id: "", name: "Без категории", ...uncategorized }];
    }
    function setMapEnabled(value) {
      if (typeof value !== "boolean") throw new Error("Проверьте видимость слоя закладок");
      if (value !== enabled) commit({ mapEnabled: value });
      return enabled;
    }
    function setAllMapCategories(visible) {
      if (typeof visible !== "boolean") throw new Error("Проверьте видимость категорий");
      if (uncategorized.visible === visible && groups.every(group => group.visible === visible)) return;
      commit({ categories: groups.map(group => ({ ...group, visible })), ungrouped: { ...uncategorized, visible } });
    }
    function setMapCategory(id, options = {}) {
      const group = id === "" ? uncategorized : groups.find(group => group.id === id);
      if (!group) throw new Error("Категория не найдена");
      if (!options || typeof options !== "object" || Array.isArray(options)) throw new Error("Проверьте настройки категории");
      const color = Object.hasOwn(options, "color") ? options.color : group.color;
      const visible = Object.hasOwn(options, "visible") ? options.visible : group.visible;
      if (!palette.includes(color)) throw new Error("Проверьте цвет категории");
      if (typeof visible !== "boolean") throw new Error("Проверьте видимость категории");
      const updated = { ...group, color, visible };
      if (color !== group.color || visible !== group.visible) {
        if (id === "") commit({ ungrouped: updated });
        else commit({ categories: groups.map(candidate => candidate === group ? updated : candidate) });
      }
      return id === "" ? { id, name: "Без категории", ...updated } : { ...updated };
    }
    function categoryName(value, except) {
      const name = clean(value, 48);
      if (!name) throw new Error("Введите название категории");
      if (["все категории", "без категории"].includes(fold(name))
        || groups.some(g => g.id !== except && fold(g.name) === fold(name))) throw new Error("Это название уже занято");
      return name;
    }
    function createCategory(name) {
      if (groups.length >= limit) throw new Error("Сохранено 200 категорий. Удалите одну из них");
      const id = newId();
      const cleanedName = categoryName(name);
      const group = { id, name: cleanedName, color: nextCategoryColor(groups, uncategorized), visible: true };
      commit({ categories: [...groups, group] });
      return { id, name: cleanedName };
    }
    function renameCategory(id, name) {
      if (!groups.some(group => group.id === id)) throw new Error("Категория не найдена");
      const cleanedName = categoryName(name, id);
      commit({ categories: groups.map(group => group.id === id ? { ...group, name: cleanedName } : group) });
      return { id, name: cleanedName };
    }
    function removeCategory(id) {
      if (!groups.some(group => group.id === id)) return;
      commit({ places: entries.map(item => item.categoryId === id ? { ...item, categoryId: "" } : item),
        categories: groups.filter(group => group.id !== id) });
    }
    function setPinned(id, pinned) {
      const old = entries.find(item => item.id === id);
      if (!old) throw new Error("Место не найдено");
      if (typeof pinned !== "boolean") throw new Error("Проверьте настройку закрепления");
      const updated = { ...old, pinned };
      commit({ places: entries.map(item => item.id === id ? updated : item) });
      return copy(updated);
    }

    function list() {
      const rank = { home: 0, work: 1, favorite: 2 };
      return entries.map(copy).sort((a, b) => rank[a.role] - rank[b.role]);
    }
    function find(point) {
      const entry = entries.find(item => item.id === point?.id && samePoint(item, point))
        || entries.find(item => samePoint(item, point));
      return entry ? copy(entry) : null;
    }
    function matching(query) {
      const tokens = fold(clean(query, 160)).match(/[\p{L}\p{N}]+/gu) || [];
      if (!tokens.length) return [];
      const names = new Map(groups.map(group => [group.id, group.name]));
      return list().filter(item => {
        const words = fold([item.name, item.address, names.get(item.categoryId)].join(" ")).match(/[\p{L}\p{N}]+/gu) || [];
        return tokens.every(token => words.some(word => word.startsWith(token)));
      }).slice(0, 5);
    }
    function save(value, { replaceRole = false } = {}) {
      const old = value.id ? entries.find(item => item.id === value.id) : find(value);
      const id = old?.id || newId();
      const categoryId = value.categoryId ?? old?.categoryId ?? "";
      if (categoryId !== "" && !groups.some(group => group.id === categoryId)) throw new Error("Категория не найдена");
      const marker = Object.hasOwn(value, "marker") ? value.marker : old?.marker;
      const item = normalize({ ...value, id, categoryId, pinned: value.pinned ?? old?.pinned, marker }, groups);
      if (!item) throw new Error("Проверьте название и координаты");
      const conflict = item.role !== "favorite" && entries.find(e => e.role === item.role && e.id !== id);
      if (conflict && !replaceRole) throw new Error("Этот адрес уже задан");
      commit({ places: [item, ...entries.filter(e => e.id !== id && e !== conflict)] });
      return copy(item);
    }
    function remove(id) {
      const next = entries.filter(item => item.id !== id);
      if (next.length !== entries.length) commit({ places: next });
    }
    return Object.freeze({ list, find, matching, save, remove, loadError, setPinned,
      categories, createCategory, renameCategory, removeCategory,
      mapCategories, setMapCategory, setAllMapCategories, mapEnabled: () => enabled, setMapEnabled });
  }

  function point(lat, lon, label = "") {
    if (!/^[+-]?\d{1,3}(?:\.\d+)?$/.test(lat) || !/^[+-]?\d{1,3}(?:\.\d+)?$/.test(lon)) return null;
    const latitude = Number(lat), longitude = Number(lon);
    return valid(latitude, longitude) ? { latitude, longitude, name: clean(label, 160) || "Точка на карте" } : null;
  }
  function parseCoordinates(text) {
    if (typeof text !== "string" || text.length > 1024) return null;
    const value = text.trim();
    const pair = value.match(/^([+-]?\d{1,3}(?:\.\d+)?)\s*[,;]\s*([+-]?\d{1,3}(?:\.\d+)?)(?:\s*\(([^()]+)\))?$/)
      || value.match(/^([+-]?\d{1,3}\.\d+)\s+([+-]?\d{1,3}\.\d+)$/);
    if (pair) return point(pair[1], pair[2], pair[3]);
    try {
      const url = new URL(value);
      if (url.protocol === "geo:") {
        const q = url.searchParams.get("q");
        if (q) return q.match(/^[+-]?\d+(\.\d+)?,/) ? parseCoordinates(q) : null;
        const [lat, lon] = url.pathname.split(";")[0].split(",");
        return point(lat, lon);
      }
      if (url.protocol !== "https:" || !/^(www\.)?openstreetmap\.org$/.test(url.hostname)) return null;
      if (url.searchParams.has("mlat")) return point(url.searchParams.get("mlat"), url.searchParams.get("mlon"));
      const hash = url.hash.match(/^#map=\d+(?:\.\d+)?\/(-?\d+(?:\.\d+)?)\/(-?\d+(?:\.\d+)?)(?:$|[&/])/);
      if (hash) return point(hash[1], hash[2]);
    } catch (_) { /* Regular search text. */ }
    return null;
  }
  function geoIntent(uri) {
    if (typeof uri !== "string" || uri.length > 1024 || !/^geo:/i.test(uri)) return null;
    const place = parseCoordinates(uri);
    if (place) return { place };
    try {
      const query = clean(new URL(uri).searchParams.get("q"), 120);
      if (query && !/^[+-]?\d+(?:\.\d+)?,/.test(query)) return { query };
    } catch (_) {}
    return null;
  }
  function permalink(place) {
    const [lat, lon] = coordinates(place).split(", ");
    return "https://www.openstreetmap.org/?mlat=" + lat + "&mlon=" + lon + "#map=17/" + lat + "/" + lon;
  }
  root.SloiSavedPlaces = Object.freeze({ create, coordinates, samePoint, roles, palette, parseCoordinates, geoIntent, permalink });
})(typeof window !== "undefined" ? window : globalThis);
