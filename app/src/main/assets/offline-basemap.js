(function (root) {
  "use strict";
  const onlineUrl = "https://tiles.openfreemap.org/planet";
  // An offline first launch (or an unfinished city import) still needs a
  // vector source for existing style layers. Never start a network request
  // for that placeholder. Its minzoom is above the app's camera limit.
  const overviewUrl = "data:application/json," + encodeURIComponent(JSON.stringify({
    tilejson: "3.0.0", minzoom: 24, maxzoom: 24, tiles: ["data:application/x-protobuf;base64,"],
  }));
  function boundsOf(value) {
    if (!Array.isArray(value) || value.length !== 2 || value.some(point => !Array.isArray(point) || point.length !== 2)) return null;
    const [west, south, east, north] = value.flat();
    if (![west, south, east, north].every(Number.isFinite) || west < -180 || east > 180 || south < -85.05112878 || north > 85.05112878 || west >= east || south >= north) return null;
    return [[west, south], [east, north]];
  }
  function parseRecord(value) {
    try {
      const record = typeof value === "string" ? JSON.parse(value) : value;
      if (!record || record.status !== "installed" || !boundsOf(record.bounds)
        || !/^https:\/\/appassets\.androidplatform\.net\/basemap\/p-[a-f0-9]{32}\/tilejson\.json$/.test(record.tileJsonUrl)) return null;
      return { ...record, bounds: boundsOf(record.bounds) };
    } catch (_) { return null; }
  }
  function tileCoverage(record, zoom) {
    const [[west, south], [east, north]] = record.bounds;
    // The package stores complete tiles at every zoom, not a clipped image.
    // Use their real coverage so a small pan doesn't discard a ready area.
    const width = 2 ** Math.min(14, Math.max(0, Math.floor(Number(zoom) || 0)));
    const x = longitude => Math.max(0, Math.min(width - 1, Math.floor((longitude + 180) / 360 * width)));
    const y = latitude => {
      const radians = latitude * Math.PI / 180;
      return Math.max(0, Math.min(width - 1, Math.floor((1 - Math.log(Math.tan(radians) + 1 / Math.cos(radians)) / Math.PI) / 2 * width)));
    };
    const longitude = tile => tile / width * 360 - 180;
    const latitude = tile => Math.atan(Math.sinh(Math.PI * (1 - 2 * tile / width))) * 180 / Math.PI;
    return [[longitude(x(west)), latitude(y(south) + 1)], [longitude(x(east) + 1), latitude(y(north))]];
  }
  function contains(coverage, view) {
    const epsilon = 1e-7;
    return view[0][0] >= coverage[0][0] - epsilon && view[0][1] >= coverage[0][1] - epsilon
      && view[1][0] <= coverage[1][0] + epsilon && view[1][1] <= coverage[1][1] + epsilon;
  }
  function covers(record, bounds, zoom = 14) {
    const view = boundsOf(bounds);
    return Boolean(record && view && contains(tileCoverage(record, zoom), view));
  }
  function coverage(record, bounds, zoom = 14) {
    const view = boundsOf(bounds);
    if (!record || !view) return null;
    const area = tileCoverage(record, zoom);
    if (contains(area, view)) return "inside";
    return view[0][0] <= area[1][0] && view[1][0] >= area[0][0] && view[0][1] <= area[1][1] && view[1][1] >= area[0][1]
      ? "partial" : "outside";
  }
  function inventory(value) {
    const record = parseRecord(value);
    if (!record) return [];
    const rows = new Map();
    for (const item of [record, ...(Array.isArray(record.areas) ? record.areas : [])]) {
      const parsed = parseRecord(item);
      if (!parsed || rows.has(parsed.tileJsonUrl)) continue;
      const { areas, ...row } = parsed;
      // Derive the only acceptable delete/update id from the validated URL.
      row.id = row.tileJsonUrl.split("/")[4];
      row.name = String(row.name || "Область карты").trim().slice(0, 120);
      rows.set(row.tileJsonUrl, row);
    }
    return [...rows.values()];
  }

  function streetRecord(value) {
    const bounds = boundsOf(value?.bounds);
    return bounds && /^https:\/\/appassets\.androidplatform\.net\/city-map\/v1-[a-f0-9]{32}\/tilejson\.json$/.test(value.tileJsonUrl)
      ? { ...value, bounds } : null;
  }

  // A region may be smaller than the screen or share a few tiles with a
  // neighbour. Prefer the full view, then the one containing its centre.
  function bestArea(records, bounds, zoom, center) {
    const view = boundsOf(bounds);
    if (!view) return null;
    let best = null, score = -1;
    for (const record of records) {
      const area = tileCoverage(record, zoom);
      if (contains(area, view)) return { record, position: "inside" };
      const width = Math.min(view[1][0], area[1][0]) - Math.max(view[0][0], area[0][0]);
      const height = Math.min(view[1][1], area[1][1]) - Math.max(view[0][1], area[0][1]);
      if (width <= 0 || height <= 0) continue;
      const weight = width * height / ((view[1][0] - view[0][0]) * (view[1][1] - view[0][1]))
        + Number(!!center && contains(area, [center, center]));
      if (weight > score) { best = { record, position: "partial" }; score = weight; }
    }
    return best;
  }

  function install({ host, getMap, document, callbacks, formatBytes, onUseChange = () => {},
    onCoverage = () => {}, onAreaChanged = () => {}, onLocate = () => {}, onPreview = () => {} }) {
    const panel = document.getElementById("offline-basemap");
    const status = document.getElementById("offline-basemap-status");
    const download = document.getElementById("offline-basemap-download");
    const remove = document.getElementById("offline-basemap-delete");
    const locate = document.getElementById("offline-basemap-locate");
    const area = document.getElementById("offline-coverage");
    const field = document.getElementById("area-name");
    const list = document.getElementById("offline-areas");
    const progress = document.getElementById("offline-basemap-progress");
    const available = ["listOfflineBasemap", "downloadOfflineBasemap", "cancelOfflineBasemap", "deleteOfflineBasemap"].every(method => typeof host?.[method] === "function");
    const multiple = available && typeof host.deleteOfflineBasemapArea === "function" && !!field && !!list;
    let records = [], requestId = null, sequence = 0, error = "", deleting = false, canceling = false, usingOffline = false;
    let sourceIdentity = null, sourceUrl = onlineUrl, listeningMap = null, lastArea = null, bypass = null;
    let streets = null, useStreets = false, connectTimer;
    let draftBounds = null, wasAdding = false, confirmTimer, armed = null;
    const disconnected = () => root.navigator?.onLine === false;
    // Resolve the installed source before MapLibre can begin any online fetch.
    // The native getter reads only its in-memory committed snapshot.
    try { if (typeof host?.getOfflineBasemap === "function") records = inventory(host.getOfflineBasemap()); }
    catch (_) { /* Older hosts still support the asynchronous inventory. */ }
    try {
      if (typeof host?.getOfflinePlacesState === "function") streets = streetRecord(JSON.parse(host.getOfflinePlacesState()).streetMap);
    } catch (_) { /* Wait for the asynchronous inventory. */ }

    function setStreetMap(value) {
      const next = streetRecord(value);
      if (next?.tileJsonUrl === streets?.tileJsonUrl) return;
      streets = next;
      useStreets = false;
      refresh();
    }

    function insideCity(map) {
      const center = map.getCenter().toArray();
      return streets && map.getZoom() >= 8 && contains(streets.bounds, [center, center]);
    }

    function fallbackToCity() {
      if (usingOffline || useStreets || bypass || !getMap() || !insideCity(getMap())) return false;
      useStreets = true;
      refresh();
      return usingOffline;
    }

    function refresh() {
      const map = getMap(), source = map?.getSource("openmaptiles");
      if (!source || typeof source.setUrl !== "function") return;
      if (listeningMap !== map) {
        listeningMap = map;
        map.once("remove", () => {
          root.removeEventListener("online", online);
          root.removeEventListener("offline", connectivity);
          clearTimeout(confirmTimer);
          clearTimeout(connectTimer);
        });
      }
      const bounds = map.getBounds().toArray(), zoom = map.getZoom();
      const match = bestArea(records, bounds, zoom, map.getCenter()?.toArray());
      const position = match?.position || "outside";
      if (match) lastArea = match.record;
      else if (!records.includes(lastArea)) lastArea = records[0];
      const cityVisible = insideCity(map);
      if (!cityVisible) useStreets = false;
      if (bypass && (disconnected() || (bypass === "city" ? !cityVisible : match?.record.id !== bypass))) bypass = null;
      const cityOverlap = streets && zoom >= 8 && bounds[0][0] < streets.bounds[1][0] && bounds[1][0] > streets.bounds[0][0]
        && bounds[0][1] < streets.bounds[1][1] && bounds[1][1] > streets.bounds[0][1];
      // A detailed saved area wins. The city source fills larger views when
      // offline, even if one corner of a previously saved area is on screen.
      let chosen = position === "inside" && !bypass ? lastArea : null;
      if (!chosen && (useStreets || disconnected()) && (cityVisible || (!match && cityOverlap))) chosen = streets;
      if (!chosen && disconnected()) chosen = lastArea || streets;
      const url = chosen?.tileJsonUrl || (disconnected() ? overviewUrl : onlineUrl);
      const local = !!chosen;
      if (sourceIdentity !== source) { sourceIdentity = source; sourceUrl = source.serialize().url || onlineUrl; }
      const changed = usingOffline !== local || sourceUrl !== url;
      usingOffline = local;
      if (sourceUrl !== url) { sourceUrl = url; source.setUrl(url); }
      // A saved area needs no background. In city mode the detailed local
      // source is primary already, so only keep the coarse overview warm.
      onPreview(url === onlineUrl || chosen === streets ? streets : null, url === onlineUrl);
      if (changed) onUseChange(local);
      clearTimeout(connectTimer);
      if (!local && !bypass && cityVisible && !source.loaded?.()) {
        connectTimer = setTimeout(() => {
          if (!source.loaded?.() && sourceUrl === onlineUrl && !map.isMoving()) fallbackToCity();
        }, 3200);
      }
      onCoverage(disconnected() && local && zoom >= 8 && !cityOverlap && position === "outside");
      if (area) {
        const label = cityVisible && chosen === streets ? "Улицы из пакета города"
          : position === "inside" ? (records.length > 1 ? "На экране · " + match.record.name : "В сохранённой области")
          : position === "partial" ? "На границе сохранённой области" : "Вне сохранённой области";
        area.hidden = !records.length && !(cityVisible && chosen === streets);
        if (!area.hidden && area.textContent !== label) area.textContent = label;
      }
    }

    function focusArea(record = lastArea || records[0] || streets) {
      if (!record) return;
      if (bypass === record.id) bypass = null;
      if (record !== streets) lastArea = record;
      onLocate(record.bounds.map(point => [...point]));
    }

    function disarm() {
      clearTimeout(confirmTimer);
      if (!armed) return;
      armed.classList.remove("is-armed");
      armed.replaceChildren(root.SloiIcons.create("trash"));
      armed = null;
    }

    function renderList() {
      if (!multiple) return;
      disarm();
      const fragment = document.createDocumentFragment();
      for (const record of records) {
        const row = document.createElement("div");
        row.className = "offline-area";
        function button(action, title, icon, onClick) {
          const node = document.createElement("button");
          node.type = "button"; node.className = "area-" + action;
          node.setAttribute("aria-label", title + " · " + record.name);
          node.title = title; node.append(root.SloiIcons.create(icon));
          node.addEventListener("click", onClick); row.append(node);
          return node;
        }
        const show = button("open", "На карте", "map", () => focusArea(record));
        const name = document.createElement("span"), size = document.createElement("small");
        name.textContent = record.name;
        size.textContent = formatBytes(record.bytes);
        name.append(size); show.append(name);
        button("update", "Обновить", "refresh", () => startDownload(record));
        const erase = button("remove", "Удалить", "trash", () => {
          if (armed === erase) { disarm(); deleteArea(record); return; }
          disarm();
          armed = erase; armed.classList.add("is-armed"); armed.textContent = "Удалить?";
          confirmTimer = setTimeout(disarm, 4200);
        });
        fragment.append(row);
      }
      list.replaceChildren(fragment);
    }

    function prepare() {
      if (!multiple) return;
      disarm();
      // Freeze the map viewport while an IME shrinks the Android WebView.
      draftBounds = boundsOf(getMap()?.getBounds().toArray());
      refresh();
    }

    function render(message) {
      const hasArea = records.length > 0, busy = !!requestId || deleting;
      panel.dataset.status = requestId ? "downloading" : deleting ? "deleting" : error ? "error" : hasArea ? "installed" : "empty";
      const total = records.reduce((sum, record) => sum + (Number(record.bytes) || 0), 0);
      status.textContent = message || error || (hasArea ? "На устройстве · " + formatBytes(total) : available ? "Область на экране" : "Доступно в Android-приложении");
      const offline = available && disconnected();
      download.textContent = requestId ? "Отмена" : offline ? "Для загрузки нужна сеть"
        : hasArea && !multiple ? "Заменить область" : "Скачать область на экране";
      if (locate) locate.hidden = !hasArea || multiple;
      if (multiple) {
        field.hidden = offline && !field.value && !requestId; field.disabled = busy;
        for (const node of list.querySelectorAll(".area-update,.area-remove")) {
          node.disabled = busy || (offline && node.classList.contains("area-update"));
        }
      }
      download.disabled = !available || deleting || canceling || (offline && !requestId);
      remove.hidden = !hasArea || multiple;
      remove.disabled = busy;
      progress.style.visibility = requestId ? "visible" : "hidden";
      panel.setAttribute("aria-busy", String(busy));
    }

    function receive(value, complete) {
      const previous = records.map(record => record.id).join();
      records = inventory(value);
      const changed = records.map(record => record.id).join() !== previous;
      if (complete) {
        if (wasAdding && changed && field) field.value = "";
        requestId = null; deleting = false; canceling = false; error = ""; wasAdding = false;
      }
      if (changed) renderList();
      render(); refresh();
      if (changed) onAreaChanged();
    }

    Object.assign(callbacks, {
      onOfflineBasemap(value) { receive(value, false); },
      onOfflineBasemapChanged(value) { receive(value, true); },
      onOfflineBasemapProgress(id, phase, current, total) {
        if (!requestId || canceling || String(id) !== requestId) return;
        progress.max = Math.max(1, Number(total) || 1);
        if (Number(total) > 0) progress.value = Math.max(0, Number(current) || 0);
        else progress.removeAttribute("value");
        render(phase === "metadata" ? "Подключаюсь к источнику…" : phase === "install" || phase === "ready" ? "Сохраняю карту…" : "Загружено " + formatBytes(current));
      },
      onOfflineBasemapError(id, message) {
        if (id && String(id) !== requestId) return;
        requestId = null; deleting = false; canceling = false; error = String(message || "Не удалось скачать карту");
        render(); refresh();
      },
    });

    function startDownload(replace = null) {
      if (!available || requestId || deleting) return;
      disarm();
      const bounds = replace?.bounds || draftBounds || boundsOf(getMap()?.getBounds().toArray());
      if (!bounds) { error = "Приблизьте карту и выберите область"; render(); return; }
      let index = 1;
      while (records.some(record => record.name === "Область " + index)) index++;
      const name = replace?.name || (multiple ? field.value.trim() || "Область " + index : "Сохранённая область");
      error = ""; wasAdding = !replace;
      requestId = "basemap-" + Date.now() + "-" + (++sequence);
      const request = { requestId, bounds, name };
      if (replace) request.replaceId = replace.id;
      else if (multiple) request.keepExisting = true;
      progress.removeAttribute("value"); render("Подключаюсь к источнику…");
      try { host.downloadOfflineBasemap(JSON.stringify(request)); }
      catch (failure) { requestId = null; error = failure.message; render(); }
    }

    function deleteArea(record) {
      if (!available || requestId || deleting) return;
      deleting = true; error = ""; render("Удаляю карту…");
      try {
        if (multiple) host.deleteOfflineBasemapArea(record.id);
        else host.deleteOfflineBasemap();
      } catch (failure) { deleting = false; error = failure.message; render(); refresh(); }
    }

    download.addEventListener("click", () => {
      if (!requestId) { startDownload(); return; }
      canceling = true; error = "";
      try { host.cancelOfflineBasemap(); render("Отменяю загрузку…"); }
      catch (failure) { canceling = false; error = failure.message; render(); }
    });
    remove.addEventListener("click", () => { if (!multiple) deleteArea(); });
    locate?.addEventListener("click", () => focusArea());
    field?.addEventListener("keydown", event => { if (event.key === "Enter") field.blur(); });
    function connectivity() {
      if (!requestId && !deleting) render();
      refresh();
    }
    function online() { useStreets = false; connectivity(); }
    root.addEventListener("online", online);
    root.addEventListener("offline", connectivity);
    renderList(); render();
    if (available) {
      try { host.listOfflineBasemap(); }
      catch (failure) { error = failure.message; render(); }
    }

    function initialUrl(camera) {
      const center = camera?.center;
      const match = Array.isArray(center) && center.length === 2 &&
        records.find(record => contains(tileCoverage(record, camera.zoom), [center, center]));
      if (match) return match.tileJsonUrl;
      if (!disconnected()) return onlineUrl;
      if (streets && Array.isArray(center) && contains(streets.bounds, [center, center])) return streets.tileJsonUrl;
      return (records[0] || streets)?.tileJsonUrl || overviewUrl;
    }

    function tryOnline() {
      if (!usingOffline || disconnected()) return;
      useStreets = false;
      bypass = sourceUrl === streets?.tileJsonUrl ? "city" : lastArea?.id;
      refresh();
    }

    return Object.freeze({ refresh, prepare, initialUrl, focusArea, tryOnline, setStreetMap, fallbackToCity,
      focusCity: () => { if (streets) focusArea(streets); }, isUsingOffline: () => usingOffline,
      isUsingStreets: () => sourceUrl === streets?.tileJsonUrl,
      covers: bounds => records.some(record => covers(record, bounds)), hasArea: () => records.length > 0 });
  }
  root.SloiOfflineBasemap = Object.freeze({ install, covers, coverage, parseRecord });
})(typeof window !== "undefined" ? window : globalThis);
