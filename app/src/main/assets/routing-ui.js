(function (root) {
  "use strict";
  const SOURCE = "route-plan-source";
  const LAYERS = ["route-plan-casing", "route-plan-line", "route-plan-walk", "route-plan-stops", "route-plan-endpoints",
    "route-plan-metro-stops", "route-plan-metro-labels"];
  const empty = () => ({ type: "FeatureCollection", features: [] });
  function coordinates(place) {
    const values = Array.isArray(place) ? place : [place?.longitude ?? place?.lon, place?.latitude ?? place?.lat];
    if (values.length !== 2 || values.some(value => typeof value !== "number" && !(typeof value === "string" && value.trim()))) return null;
    const pair = values.map(Number);
    return pair.every(Number.isFinite) && Math.abs(pair[0]) <= 180 && Math.abs(pair[1]) <= 85 ? pair : null;
  }
  const swapKey = key => key === "from" ? "to" : "from";
  const placeName = place => String(place?.name || place?.display_name || "").trim().slice(0, 160) || "Точка на карте";
  const samePoint = (a, b) => a && b && a.every((coordinate, index) => Math.abs(coordinate - b[index]) < 0.00001);
  const fold = value => String(value || "").trim().toLocaleLowerCase("ru").replace(/ё/g, "е");
  const arrival = new Intl.DateTimeFormat("ru-RU", { timeZone: "Europe/Moscow", hour: "2-digit", minute: "2-digit" });
  const duration = seconds => { const minutes = Math.max(1, Math.ceil(seconds / 60)); return minutes < 60 ? `${minutes} мин` : `${Math.floor(minutes / 60)} ч${minutes % 60 ? ` ${minutes % 60} мин` : ""}`; };
  function waiting(seconds) {
    if (!seconds) return "без ожидания";
    if (seconds < 60) return "ждать < 1 мин";
    return "ждать " + duration(Math.round(seconds / 60) * 60);
  }
  const distance = meters => meters < 1000 ? `${Math.round(meters)} м` : `${(meters / 1000).toFixed(1).replace(".", ",")} км`;
  const node = (tag, className, text) => { const element = document.createElement(tag); if (className) element.className = className; if (text) element.textContent = text; return element; };
  function icon(kind, filled = true) {
    return root.SloiRouteSymbols.create(kind, "routing-icon", filled) || root.SloiRouteSymbols.create("pin");
  }
  function iconButton(className, kind, label) {
    const button = node("button", className); button.type = "button";
    button.title = label; button.setAttribute("aria-label", label); button.append(icon(kind));
    return button;
  }
  const legIcon = leg => leg.mode !== "transit" ? leg.mode : ({ trolleybus: "trolley", rail: "train", metro: "subway" }[leg.type] || leg.type);
  const routeColors = Object.freeze({
    walk: "#23b34b", bicycle: "#168a85", bus: "#1a73f0", tram: "#eb5a2b",
    trolley: "#e9a300", subway: "#9b4db2", transit: "#1a73f0",
  });
  function legColor(leg) {
    if (leg.type === "subway") {
      const lines = root.SloiMetro?.lines || [];
      const line = lines.find(item => item.id === leg.routeId) || lines.find(item => item.id === leg.routeNumber);
      if (line) return line.color;
    }
    return routeColors[leg.mode === "transit" ? legIcon(leg) : leg.mode] || routeColors.transit;
  }
  const transferLabel = transfers => {
    if (transfers === 0) return "Без пересадок";
    const last = transfers % 10, lastTwo = transfers % 100;
    return `${transfers} ${lastTwo >= 11 && lastTwo <= 14 ? "пересадок" : last === 1 ? "пересадка" : last >= 2 && last <= 4 ? "пересадки" : "пересадок"}`;
  };

  function routeFeatures(route, from, to) {
    const features = route.legs.map(leg => ({
      type: "Feature", geometry: leg.geometry,
      properties: {
        kind: leg.mode, transportType: leg.type || leg.mode, routeColor: legColor(leg),
        walkConnector: route.mode === "transit" && leg.mode === "walk",
      },
    }));
    const seen = new Set();
    for (const leg of route.legs) for (const stop of leg.stops || []) {
      const key = stop.coordinates.join(","); if (seen.has(key)) continue; seen.add(key);
      features.push({ type: "Feature", id: seen.size, properties: { kind: "stop", name: stop.name, routeColor: legColor(leg),
        transportType: leg.type, metro: leg.type === "subway" }, geometry: { type: "Point", coordinates: stop.coordinates } });
    }
    for (const [index, point] of [from, to].entries()) features.push({ type: "Feature", properties: { kind: "endpoint", number: index + 1 }, geometry: { type: "Point", coordinates: point } });
    return { type: "FeatureCollection", features };
  }

  const equalPoint = (a, b) => a === b || (a.length === 2 && b.length === 2 && a[0] === b[0] && a[1] === b[1]);
  function equalGeometry(a, b) {
    if (a === b) return true;
    if (a.type !== b.type) return false;
    if (a.type === "Point") return equalPoint(a.coordinates, b.coordinates);
    if (a.type !== "LineString") return false;
    const points = a.coordinates, other = b.coordinates;
    if (points === other) return true;
    return points.length === other.length && points.every((point, index) => equalPoint(point, other[index]));
  }

  function equalRouteData(a, b) {
    return a.features.length === b.features.length && a.features.every((feature, index) => {
      const other = b.features[index];
      const keys = Object.keys(feature.properties);
      return feature.id === other.id
        && keys.length === Object.keys(other.properties).length
        && keys.every(key => Object.hasOwn(other.properties, key) && feature.properties[key] === other.properties[key])
        && equalGeometry(feature.geometry, other.geometry);
    });
  }

  // A grouped departure may change the timetable and vehicle filter while
  // leaving every map feature identical. The route paths and stops of an
  // accepted trip are fixed. Confirm their exact coordinates and properties
  // before retaining MapLibre's tiles and stop feature state.
  function createRouteRenderer(map) {
    let submittedSource = null, submitted = null;
    const invalidate = () => { submittedSource = submitted = null; };
    function publish(source, route, from, to, resetStates) {
      const next = routeFeatures(route, from, to);
      if (source === submittedSource && equalRouteData(next, submitted)) return;
      invalidate();
      if (resetStates) map.removeFeatureState({ source: SOURCE });
      submittedSource = source; submitted = next;
      try { source.setData(next); }
      catch (error) { invalidate(); throw error; }
    }
    return Object.freeze({ publish, invalidate });
  }

  // A run selector can contain hundreds of departures. The selected trip's
  // headway changes independently of these fixed option labels and order.
  function createRunSelector(onChange) {
    let select = null, previous = null;
    function render(route, group) {
      if (!previous || previous.length !== group.length || previous.some((item, i) => item !== group[i])) {
        const choices = group.slice();
        const control = node("select", "routing-run-select");
        control.setAttribute("aria-label", "Выбрать рейс для этого пути");
        for (const other of choices) {
          const vehicles = other.legs.filter(leg => leg.mode === "transit");
          const boarding = vehicles[0].boardingTime;
          const line = vehicles.map(leg => leg.label).join(" → ");
          const text = [line, boarding && arrival.format(boarding), duration(other.duration)].filter(Boolean).join(" · ");
          control.append(new Option(text, String(control.length), false, route === other));
        }
        control.addEventListener("change", () => onChange(choices[control.selectedIndex], control));
        select = control;
        previous = choices;
      } else {
        select.selectedIndex = Math.max(0, group.indexOf(route));
      }
      return select;
    }
    return Object.freeze({ render, clear() { select = previous = null; } });
  }

  function routeBounds(geometry, from, to) {
    const lines = geometry?.type === "LineString" ? [geometry.coordinates]
      : geometry?.type === "MultiLineString" && Array.isArray(geometry.coordinates) ? geometry.coordinates : [];
    let west = Infinity, south = Infinity, east = -Infinity, north = -Infinity;
    function include(point) {
      if (!Array.isArray(point) || point.length !== 2) return;
      const [lon, lat] = point;
      if (!Number.isFinite(lon) || !Number.isFinite(lat) || Math.abs(lon) > 180 || Math.abs(lat) > 85) return;
      west = Math.min(west, point[0]); east = Math.max(east, point[0]);
      south = Math.min(south, point[1]); north = Math.max(north, point[1]);
    }
    for (const line of lines) if (Array.isArray(line)) for (const point of line) include(point);
    if (!Number.isFinite(west) || west === east && south === north) return null;
    // A provider may snap the line to the street some distance from an A/B pin.
    include(from); include(to);
    return [[west, south], [east, north]];
  }

  function fitRoute(map, panel, route, from, to, duration = 450) {
    const bounds = routeBounds(route.geometry, from, to);
    if (!bounds) return;
    const canvas = root.SloiMapCamera.syncCanvas(map);
    const area = root.SloiMapCamera.panelViewport(canvas, panel);
    if (!area) return;
    // Leave room for a station name below the last stop, even on a short screen.
    const height = area.bottom - area.top;
    const stationInset = route.legs.some(leg => leg.type === "subway" && leg.stops?.length)
      ? Math.min(27, height / 8, Math.max(0, height - 24)) : 0;
    root.SloiMapCamera.fitBounds(map, bounds, {
      padding: { left: area.left, top: area.top, right: canvas.clientWidth - area.right,
        bottom: canvas.clientHeight - area.bottom + stationInset },
      maxZoom: 17, duration, eventData: { sloiRouteFit: true },
    });
  }

  // Offer a shortcut when no received vehicle is visible in the usable map.
  function installVehicleLocator(map, panel, distances, available, beforeFocus) {
    const button = node("button", "routing-vehicle-locator");
    button.type = "button"; button.hidden = true;
    const number = node("span"), arrow = icon("straight");
    document.body.append(button);
    let positions = [], target = null, frame = 0;
    const hide = () => { target = null; button.hidden = true; };
    function locate() {
      frame = 0;
      if (!positions.length || !available() || map.isMoving()) return hide();
      const canvas = map.getCanvas(), area = root.SloiMapCamera.panelViewport(canvas, panel);
      if (!area || area.right - area.left < 142 || area.bottom - area.top < 92) return hide();
      const x = (area.left + area.right) / 2, y = (area.top + area.bottom) / 2;
      const layerVisible = distances?.visible("spb-live") !== false;
      let nearest = Infinity, angle;
      target = null;
      for (const vehicle of positions) {
        const point = map.project(vehicle.coordinates);
        if (layerVisible && point.x >= area.left && point.x <= area.right && point.y >= area.top && point.y <= area.bottom) return hide();
        const distance = Math.hypot(point.x - x, point.y - y);
        if (distance < nearest) {
          nearest = distance;
          target = vehicle;
          angle = Math.atan2(point.x - x, y - point.y);
        }
      }
      if (!target) return hide();
      if (button.dataset.type !== target.type) {
        button.dataset.type = target.type;
        button.replaceChildren(icon(target.type), number, arrow);
      }
      const name = root.SloiLiveTransport.types[target.type].name.toLocaleLowerCase("ru");
      button.setAttribute("aria-label", `Показать ${name} ${target.number} на карте`);
      number.textContent = target.number;
      arrow.style.transform = `rotate(${angle}rad)`;
      const rect = canvas.getBoundingClientRect();
      button.hidden = false;
      // On the walk to the stop, keep the dashed connector visible. Only
      // check corners when the map is at rest and the shortcut is needed.
      const width = button.offsetWidth, height = button.offsetHeight;
      const corners = [[area.left, area.bottom - height], [area.right - width, area.bottom - height],
        [area.right - width, area.top], [area.left, area.top]];
      const [left, top] = corners.find(([px, py]) => !map.queryRenderedFeatures(
        [[px - 6, py - 6], [px + width + 6, py + height + 6]], { layers: LAYERS.slice(0, 5) }).length) || corners[0];
      button.style.left = Math.round(rect.left + left) + "px";
      button.style.top = Math.round(rect.top + top) + "px";
    }
    function schedule() {
      if (!positions.length || !available()) { hide(); return; }
      if (!frame) frame = root.requestAnimationFrame(locate);
    }
    button.addEventListener("click", () => {
      if (!target || !available()) return;
      const canvas = root.SloiMapCamera.syncCanvas(map), area = root.SloiMapCamera.panelViewport(canvas, panel);
      if (!area || !target) return;
      const center = map.unproject([(area.left + area.right) / 2, (area.top + area.bottom) / 2]);
      const [lon, lat] = target.coordinates;
      const range = distances?.value("spb-live");
      const latitude = Math.sign(lat) === Math.sign(center.lat) ? Math.min(Math.abs(lat), Math.abs(center.lat)) : 0;
      // The scale also changes slightly when the sheet offsets the fit center.
      const rangeZoom = range > 0 ? Math.log2(root.SloiMapCamera.scaleMeters(latitude, 0) / range) + .02 : 0;
      const minZoom = Math.max(root.SloiLiveTransport.previewMinZoom, rangeZoom);
      const maxZoom = Math.max(12, map.getZoom(), minZoom);
      beforeFocus();
      const fitted = root.SloiMapCamera.fitBounds(map, [[Math.min(center.lng, lon), Math.min(center.lat, lat)],
        [Math.max(center.lng, lon), Math.max(center.lat, lat)]], {
        padding: { left: area.left + 16, top: area.top + 16, right: canvas.clientWidth - area.right + 16,
          bottom: canvas.clientHeight - area.bottom + 16 },
        minZoom, maxZoom, duration: 370,
      });
      // A short screen may not fit both ends without zooming out past
      // the threshold at which the selected vehicle itself disappears.
      if (!fitted) map.easeTo({ center: [lon, lat], zoom: maxZoom,
        offset: [(area.left + area.right - canvas.clientWidth) / 2, (area.top + area.bottom - canvas.clientHeight) / 2],
        duration: root.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 370 });
    });
    const observer = new ResizeObserver(schedule);
    const releaseRange = distances?.subscribe("spb-live", schedule);
    function setPositions(next) {
      if (!!positions.length !== !!next.length) {
        if (next.length) {
          observer.observe(panel);
          map.on("movestart", hide); map.on("moveend", schedule);
        } else {
          observer.disconnect();
          map.off("movestart", hide); map.off("moveend", schedule);
        }
      }
      positions = next;
      schedule();
    }
    return { setPositions, schedule, hide, dispose() {
      releaseRange?.(); setPositions([]); root.cancelAnimationFrame(frame); button.remove();
    } };
  }

  function install(options) {
    const map = options?.map;
    if (!map || !root.SloiRouting || typeof options.searchPlaces !== "function") throw new Error("Построение маршрутов недоступно");
    const routeRenderer = createRouteRenderer(map);
    let disposed = false, opened = false, active = null, generation = 0, mode = "walk", selectedRoute = null, source = null;
    let fromPlace = null, toPlace = null, useLocation = true, opener = null, fitOnReady = true, externalDestinationKey = null, picking = null;
    let routePoints = null, fitCamera = null, stopMarker = null, focusedStop = null;
    let alternatives = [], extraRequest = null, selectedGroup = null;
    let tripIndex = null, sortedTrips = null;
    let returnToPlace = null;
    let planTimer = null, pausedForInput = false;
    let positionRequest = null, lastFix = null, locationProblem = "";
    try {
      const savedMode = options.modeStorage?.getItem("sloi-route-mode");
      if (["walk", "bicycle", "transit"].includes(savedMode)) mode = savedMode;
    } catch (_) { /* A disabled preference store must not block routing. */ }
    let preferredMode = mode, filtersBeforeBookmark = null;
    let cameraTarget = null, layoutFrame = 0;
    const cameraPosition = () => [...map.getCenter().toArray(), map.getZoom(), map.getBearing(), map.getPitch()];
    const panel = node("section", "routing-panel"); panel.id = "routing-panel"; panel.hidden = true;
    panel.setAttribute("role", "region"); panel.setAttribute("aria-labelledby", "routing-title");
    const header = node("header", "routing-header");
    const grip = node("div", "routing-grip");
    grip.setAttribute("aria-hidden", "true");
    const title = node("h2", "", "Маршрут"); title.id = "routing-title"; title.tabIndex = -1;
    const pageNumber = node("span", "routing-page"); pageNumber.hidden = true;
    pageNumber.setAttribute("aria-live", "polite");
    const heading = node("div", "routing-heading"); heading.append(title, pageNumber);
    const allTrips = node("button", "routing-all", "Все варианты");
    allTrips.type = "button"; allTrips.hidden = true;
    allTrips.setAttribute("aria-haspopup", "dialog");
    const tripCount = node("span", "routing-all-count");
    allTrips.prepend(icon("list")); allTrips.append(tripCount); heading.append(allTrips);
    const close = iconButton("routing-close", "close", "Закрыть маршрут");
    const fit = iconButton("routing-fit", "fit", "Показать весь маршрут"); fit.hidden = true;
    function showOverview(duration) {
      if (!selectedRoute || !routePoints || !opened || panel.inert) return;
      cameraTarget = "route";
      fitRoute(map, panel, selectedRoute, ...routePoints, duration);
    }
    fit.addEventListener("click", () => {
      clearFocusedStop();
      showOverview();
    });
    const save = iconButton("routing-save", "bookmark_add", "Сохранить маршрут"); save.hidden = true;
    const headerActions = node("div", "routing-header-actions"); headerActions.append(save, fit, close);
    header.append(grip, heading, headerActions);
    root.SloiSheetMotion?.bind(panel, [header], closePanel, () => opened && !picking, pauseCamera);
    const form = node("form", "routing-form"); form.id = "routing-form";
    const inputs = {}, mapButtons = {};
    const endpointGroup = node("div", "routing-endpoints");
    const endpointFields = node("div", "routing-endpoint-fields");
    const swap = iconButton("routing-swap", "swap", "Поменять местами");
    endpointGroup.append(endpointFields, swap); form.append(endpointGroup);
    const placeFor = key => key === "from" ? fromPlace : toPlace;
    const recentFix = () => lastFix && Date.now() < lastFix.expires ? lastFix.point : null;
    const gpsOrigin = () => routePoints?.[0] || recentFix();
    function resetLocation() {
      positionRequest = null; lastFix = null; locationProblem = "";
    }
    async function resolveLocation() {
      // One location lookup can serve several quick changes of mode. Never
      // persist it, reuse it after closing the editor or turn it into a watch.
      const lookup = positionRequest ??= Promise.resolve().then(() => options.getCurrentPosition());
      try {
        const position = await lookup;
        const point = coordinates(position?.coords ? [position.coords.longitude, position.coords.latitude] : position);
        if (!point) throw new Error("Не удалось определить местоположение");
        if (positionRequest === lookup) {
          const now = Date.now(), at = Number(position.timestamp) || now;
          lastFix = { point, expires: Math.min(at, now) + 30000 };
        }
        return point;
      } finally { if (positionRequest === lookup) positionRequest = null; }
    }
    const draftMarkers = new Map(), nameRequests = new Map();
    const beyondRange = () => options.distances?.visible("journey") === false;
    function applyRouteRange() {
      if (!source || map.getSource(SOURCE) !== source) return;
      const hidden = beyondRange();
      for (const id of LAYERS) {
        if (map.getLayer(id)?.source !== SOURCE) continue;
        const visibility = hidden ? "none" : "visible";
        if ((map.getLayoutProperty(id, "visibility") || "visible") !== visibility) map.setLayoutProperty(id, "visibility", visibility);
      }
      // While editing, A and B are input handles, even beyond the route's range.
      for (const marker of draftMarkers.values()) marker.getElement().hidden = Boolean(hidden && selectedRoute && !picking);
    }
    const releaseRouteRange = options.distances?.subscribe("journey", applyRouteRange);
    function cancelPlaceName(key) { nameRequests.get(key)?.abort(); nameRequests.delete(key); }
    function updateDraftMarkers() {
      const origin = useLocation ? gpsOrigin() : coordinates(fromPlace);
      swap.disabled = !toPlace || !origin;
      for (const [key, point] of [["from", origin], ["to", coordinates(toPlace)]]) {
        if (!point || (!opened && !picking && !selectedRoute)) { draftMarkers.get(key)?.remove(); draftMarkers.delete(key); continue; }
        let marker = draftMarkers.get(key);
        if (!marker) {
          const element = node("div", "routing-draft-marker", key === "from" ? "А" : "Б");
          element.dataset.endpoint = key; element.setAttribute("aria-label", key === "from" ? "Начало маршрута" : "Конец маршрута");
          marker = new root.maplibregl.Marker({ element, anchor: "center" }).setLngLat(point).addTo(map);
          draftMarkers.set(key, marker);
        } else marker.setLngLat(point);
        marker.getElement().hidden = Boolean(selectedRoute && !picking && beyondRange());
      }
    }
    async function resolvePickedName(key, place) {
      cancelPlaceName(key);
      if (typeof root.SloiPlaceNames?.resolve !== "function") return;
      const controller = new AbortController(); nameRequests.set(key, controller);
      try {
        const named = await root.SloiPlaceNames.resolve({ latitude: place.latitude, longitude: place.longitude }, { signal: controller.signal });
        if (disposed || controller.signal.aborted || nameRequests.get(key) !== controller || (key === "from" ? fromPlace : toPlace) !== place) return;
        const label = String(named?.name || named?.display_name || "").trim().slice(0, 200);
        if (label) {
          place.name = label;
          const input = inputs[key];
          if (document.activeElement === input && !input.value) input.placeholder = label;
          else input.value = label;
        }
      } catch (_) { /* A name is optional: the exact confirmed point stays valid. */ }
      finally { if (nameRequests.get(key) === controller) nameRequests.delete(key); }
    }
    for (const [key, label] of [["from", "Откуда"], ["to", "Куда"]]) {
      const row = node("div", "routing-field");
      const fieldLabel = node("label", "routing-field-label", key === "from" ? "А" : "Б"); fieldLabel.htmlFor = `routing-${key}`;
      fieldLabel.dataset.endpoint = key; fieldLabel.setAttribute("aria-hidden", "true");
      const input = node("input"); input.id = `routing-${key}`; input.type = "search"; input.autocomplete = "off"; input.maxLength = 160; input.placeholder = label;
      input.setAttribute("aria-label", label); input.setAttribute("role", "combobox");
      input.setAttribute("aria-autocomplete", "list"); input.setAttribute("aria-controls", "routing-suggestions"); input.setAttribute("aria-expanded", "false");
      input.enterKeyHint = "search";
      row.append(fieldLabel, input); inputs[key] = input;
      const fieldActions = node("div", "routing-field-actions");
      if (key === "from") {
        const locate = iconButton("routing-origin", "locate", "Использовать моё местоположение");
        locate.addEventListener("click", () => {
          if (useLocation && active) return;
          abort(); resetLocation(); cancelPlaceName("from"); fromPlace = null; useLocation = true; clearResults();
          input.value = "Моё место"; stopSearch(); setStatus();
          autoPlan();
        });
        fieldActions.append(locate);
      }
      const pick = iconButton("routing-map-point", "pin", key === "from" ? "Выбрать начало на карте" : "Выбрать конец на карте");
      pick.addEventListener("click", () => beginPicking(key)); mapButtons[key] = pick;
      fieldActions.append(pick); row.append(fieldActions);
      endpointFields.append(row);
    }
    const suggestions = node("div", "routing-suggestions"); suggestions.id = "routing-suggestions";
    suggestions.setAttribute("role", "listbox"); suggestions.setAttribute("aria-label", "Результаты поиска");
    // Blurring a point on mousedown collapses the suggestions before mouseup.
    // WebView then sends the click to the form instead of the pressed control.
    const editingControl = event => Object.values(inputs).includes(document.activeElement)
      && event.target.closest("button, summary") && !suggestions.contains(event.target);
    panel.addEventListener("mousedown", event => {
      if (event.button === 0 && editingControl(event)) event.preventDefault();
    });
    panel.addEventListener("click", event => {
      if (editingControl(event)) document.activeElement.blur();
    }, true);
    const searchMessage = node("p", "routing-search-status"); searchMessage.setAttribute("role", "status");
    const results = node("div", "routing-results routing-options");
    results.setAttribute("role", "group"); results.setAttribute("aria-label", "Варианты маршрута");
    // Let the WebView own inertia and snapping. A swipe only previews a route.
    // Starting navigation (and a location watch) always requires a tap.
    const previews = new WeakMap();
    const tripCards = new WeakMap();
    const cardGroups = new WeakMap();
    let expandTrips = null, partialTrips = false, fullRequested = false, railDirty = false;
    const tripList = root.SloiTripList?.install({
      onClose: closeTrips,
      onChoose(route) {
        closeTrips();
        const card = tripCards.get(route);
        if (!card || card.parentNode !== results) return;
        cancelPreview();
        previews.get(card)?.(route);
        card.focus({ preventScroll: true });
        card.scrollIntoView({ block: "nearest", inline: "center" });
      },
    });
    function closeTrips() {
      tripList?.close();
      flushTrips();
    }
    function flushTrips() {
      if (railDirty && routePoints && !guide.isActive() && opened) {
        renderRoutes(alternatives, ...routePoints, { additional: true });
      }
    }
    // The rail and "All trips" use the same ordering. Each accepted batch
    // replaces the input array. A busy/status change only needs new labels.
    function orderedTrips() {
      if (sortedTrips?.source !== alternatives || sortedTrips.sort !== sort.value) {
        sortedTrips = { source: alternatives, sort: sort.value, values: root.SloiRouting.ordered(alternatives, sort.value) };
      }
      return sortedTrips.values;
    }
    function updateTrips(prepare = false) {
      if (tripCount.textContent !== String(alternatives.length)) tripCount.textContent = alternatives.length;
      if (!tripList || (!prepare && !tripList.isOpen())) return;
      tripList.update(orderedTrips(), {
        busy: !!extraRequest, partial: partialTrips,
      });
    }
    allTrips.addEventListener("click", () => {
      if (!tripList || !alternatives.length || guide.isActive()) return;
      if (browsing) finishSwipe();
      flushTrips();
      // Publish an up-to-date list before opening the modal. A previously
      // opened list may still contain an older batch or sorting order.
      updateTrips(true);
      tripList.open(allTrips);
      if (expandTrips && !fullRequested) {
        fullRequested = true;
        if (!extraRequest) void collectTrips();
      }
      updateTrips();
    });
    let previewTimer = 0, previewPending = false, browsing = false, touchingRail = false, pendingAlternatives = null;
    function cancelPreview() {
      clearTimeout(previewTimer); previewPending = false; browsing = false; touchingRail = false;
      pendingAlternatives = null;
    }
    function indicateCard(current) {
      const count = results.childElementCount;
      pageNumber.hidden = count < 2;
      if (count > 1) {
        const position = [...results.children].indexOf(current) + 1;
        pageNumber.textContent = position + " / " + count;
        pageNumber.setAttribute("aria-label", "Вариант " + position + " из " + count);
      }
    }
    function previewCard(card) {
      if (!opened || active || disposed || guide.isActive() || !selectedRoute || card?.parentNode !== results
          || card.getAttribute("aria-pressed") === "true") return;
      previews.get(card)?.();
    }
    function finishSwipe() {
      if (touchingRail) return;
      const changed = previewPending, addMore = pendingAlternatives;
      cancelPreview();
      if (changed && results.childElementCount > 1 && results.clientWidth) {
        // Full-width cards share a single stride, including the first and last.
        const stride = results.firstElementChild.getBoundingClientRect().width + parseFloat(getComputedStyle(results).columnGap);
        const index = Math.max(0, Math.min(results.childElementCount - 1, Math.round(results.scrollLeft / stride)));
        previewCard(results.children[index]);
      }
      addMore?.();
    }
    // Recentring a restored card, a resize and the optional second response
    // can also emit scroll. Only browsing the rail should change the route.
    const browse = () => { clearTimeout(previewTimer); browsing = true; };
    function whenIdle() {
      clearTimeout(previewTimer);
      if (browsing && !touchingRail) previewTimer = setTimeout(finishSwipe, 140);
    }
    // WebView emits pointercancel as soon as it owns the native scroll.
    // A busy map can delay the first scroll event past the debounce. Keep
    // the gesture alive until the last finger actually leaves the rail.
    results.addEventListener("touchstart", () => { touchingRail = true; browse(); }, { passive: true });
    function releaseRail(event) {
      if (event.targetTouches.length) return;
      touchingRail = false; whenIdle();
    }
    results.addEventListener("touchend", releaseRail, { passive: true });
    results.addEventListener("touchcancel", releaseRail, { passive: true });
    results.addEventListener("pointerdown", browse, { passive: true });
    results.addEventListener("pointerup", whenIdle, { passive: true });
    results.addEventListener("pointercancel", whenIdle, { passive: true });
    results.addEventListener("wheel", () => { browse(); whenIdle(); }, { passive: true });
    results.addEventListener("scroll", () => {
      if (!browsing || !opened || guide.isActive() || results.childElementCount < 2) return;
      previewPending = true;
      whenIdle();
    }, { passive: true });
    results.addEventListener("scrollend", finishSwipe);
    results.addEventListener("keydown", event => {
      const card = event.target.closest(".routing-option");
      if (!card || event.altKey || event.metaKey || event.ctrlKey) return;
      const target = { ArrowLeft: card.previousElementSibling, ArrowRight: card.nextElementSibling,
        Home: results.firstElementChild, End: results.lastElementChild }[event.key];
      if (!target) return;
      event.preventDefault();
      const append = pendingAlternatives;
      cancelPreview();
      target.focus({ preventScroll: true });
      target.scrollIntoView({ block: "nearest", inline: "center" });
      previewCard(target);
      append?.();
    });
    const modes = node("div", "routing-modes"); modes.setAttribute("role", "group"); modes.setAttribute("aria-label", "Способ передвижения");
    const controls = node("div", "routing-controls");
    const filters = node("div", "routing-filters");
    const parameters = node("details", "routing-parameters"); parameters.hidden = mode !== "transit";
    const parameterTitle = node("summary");
    const parameterText = node("span");
    parameterTitle.append(icon("filters"), parameterText);
    const sorting = node("label", "routing-order");
    const sort = node("select"); sort.id = "routing-sort";
    sort.setAttribute("aria-label", "Сортировка");
    for (const [value, text] of [["recommended", "По умолчанию"], ["walk", "Меньше пешком"],
      ["duration", "Быстрее"], ["transfers", "Меньше пересадок"]]) {
      const choice = node("option", "", text); choice.value = value; sort.append(choice);
    }
    const sortingText = node("span");
    sortingText.setAttribute("aria-hidden", "true");
    sorting.append(icon("sort"), sortingText, sort);
    filters.append(parameters, sorting);
    controls.append(modes, filters);
    sort.addEventListener("change", () => {
      refreshDeparture(); refreshBookmark();
      if (!active && routePoints && alternatives.length) {
        renderRoutes(alternatives, ...routePoints, { fit: true });
      }
    });
    const departureRow = node("div", "routing-departure");
    const departureLabel = node("label", "", "Выезд, МСК");
    const departure = node("input"); departure.type = "time"; departure.id = "routing-departure";
    departureLabel.htmlFor = departure.id;
    const nowButton = node("button", "routing-now", "Сейчас"); nowButton.type = "button";
    nowButton.setAttribute("aria-label", "Выехать сейчас");
    const localLabel = node("label", "routing-preference");
    const localOnly = node("input"); localOnly.id = "routing-local-only"; localOnly.type = "checkbox";
    localLabel.append(localOnly, node("span", "", "Без сети"));
    const refreshDeparture = () => {
      const choice = localOnly.checked ? "" : departure.value;
      departureRow.hidden = localOnly.checked;
      const tomorrow = choice && root.SloiRouting.departureInfo(choice).tomorrow;
      const time = choice && (tomorrow ? "завтра " : "") + choice;
      parameterText.textContent = choice || (localOnly.checked ? "Без сети" : "Фильтры");
      parameterTitle.setAttribute("aria-label", ["Фильтры транспорта", time,
        localOnly.checked && "Без сети", directOnly.checked && "Без пересадок"].filter(Boolean).join(", "));
      parameterTitle.classList.toggle("is-filtered", !!choice || localOnly.checked || directOnly.checked
        || [...transportChoices.values()].some(input => !input.checked));
      sorting.classList.toggle("is-filtered", sort.value !== "recommended");
      sortingText.textContent = { recommended: "Порядок", duration: "Быстрее", transfers: "Пересадки", walk: "Пешком ↓" }[sort.value];
      sorting.title = "Сортировка · " + sort.selectedOptions[0].textContent;
      departureLabel.textContent = tomorrow ? "Завтра, МСК" : "Выезд, МСК";
      nowButton.setAttribute("aria-pressed", String(!choice));
    };
    departureRow.append(departureLabel, departure, nowButton);
    parameters.append(parameterTitle, departureRow);
    const directLabel = node("label", "routing-preference");
    const directOnly = node("input"); directOnly.id = "routing-direct-only"; directOnly.type = "checkbox";
    directLabel.append(directOnly, node("span", "", "Без пересадок"));
    const preferencesRow = node("div", "routing-preferences");
    preferencesRow.append(directLabel, localLabel); parameters.append(preferencesRow);
    const preferencesChanged = () => {
      refreshDeparture(); abort(); clearResults(true); setStatus();
      autoPlan(320);
    };
    localOnly.addEventListener("change", preferencesChanged);
    departure.addEventListener("change", preferencesChanged);
    nowButton.addEventListener("click", () => {
      if (!departure.value) return;
      departure.value = ""; preferencesChanged();
    });
    function updateParameterView() {
      refreshDeparture();
      if (!opened || parameters.hidden || guide.isActive()) return;
      if (!parameters.open) {
        form.scrollTop = 0;
        if (cameraTarget === "route" && !active) showOverview(240);
        return;
      }
      const reveal = () => {
        if (opened && parameters.open && !parameters.hidden && !guide.isActive()) {
          form.scrollTop += controls.getBoundingClientRect().top - form.getBoundingClientRect().top;
        }
      };
      const animation = parameters.getAnimations()[0];
      if (animation) animation.finished.then(reveal).catch(() => {});
      else reveal();
    }
    let handledParameterOpen = null;
    parameterTitle.addEventListener("click", event => {
      if (event.defaultPrevented || event.button > 0 || !root.matchMedia("(prefers-reduced-motion: reduce)").matches) return;
      // A native details toggle is dispatched asynchronously. With reduced
      // motion, finish the scroll in the same click so a following filter
      // tap cannot race a delayed reveal.
      event.preventDefault();
      root.SloiDisclosure.setOpen(parameters, !parameters.open, { animate: false });
      handledParameterOpen = parameters.open;
      updateParameterView();
    });
    parameters.addEventListener("toggle", () => {
      const handled = handledParameterOpen === parameters.open;
      handledParameterOpen = null;
      if (!handled) updateParameterView();
    });
    directOnly.addEventListener("change", preferencesChanged);
    const transportChoices = new Map();
    const transportTypes = node("fieldset", "routing-transport-types");
    transportTypes.append(node("legend", "", "Виды транспорта"));
    const transportOptions = node("div", "routing-transport-options");
    for (const [type, label] of [["bus", "Автобус"], ["subway", "Метро"], ["tram", "Трамвай"], ["trolley", "Троллейбус"]]) {
      const choice = node("label", "routing-transport-type");
      const input = node("input"); input.type = "checkbox"; input.checked = true; input.value = type;
      input.id = `routing-transport-${type}`; input.addEventListener("change", preferencesChanged);
      choice.append(input, icon(type), node("span", "", label)); transportOptions.append(choice);
      transportChoices.set(type, input);
    }
    transportTypes.append(transportOptions); parameters.append(transportTypes);
    refreshDeparture();
    for (const [key, text] of [["walk", "Пешком"], ["bicycle", "Велосипед"], ["transit", "Транспорт"]]) {
      const button = node("button"); button.type = "button"; button.dataset.mode = key;
      button.setAttribute("aria-label", text);
      button.append(icon(key === "transit" ? "bus" : key), node("span", "", text));
      if (key === "bicycle") button.append(node("span", "routing-mode-short", "Вело"));
      button.setAttribute("aria-pressed", String(key === mode));
      button.addEventListener("click", () => {
        if (mode === key) return;
        abort(); clearResults(); applyMode(key); preferredMode = mode;
        try { options.modeStorage?.setItem("sloi-route-mode", mode); } catch (_) {}
        setStatus();
        autoPlan(180);
      }); modes.append(button);
    }
    function applyMode(value) {
      mode = value;
      for (const item of modes.children) item.setAttribute("aria-pressed", String(item.dataset.mode === mode));
      parameters.hidden = mode !== "transit";
      if (parameters.open) root.SloiDisclosure.setOpen(parameters, false, { animate: false });
    }
    function readFilters() {
      return { directOnly: directOnly.checked, localOnly: localOnly.checked, sort: sort.value,
        transportTypes: [...transportChoices].filter(([, input]) => input.checked).map(([type]) => type) };
    }
    function applyFilters(prefs) {
      for (const [type, input] of transportChoices) input.checked = prefs.transportTypes?.includes(type) ?? true;
      directOnly.checked = prefs.directOnly === true;
      localOnly.checked = prefs.localOnly === true;
      sort.value = prefs.sort || "recommended";
      departure.value = ""; refreshDeparture();
    }
    const actions = node("div", "routing-actions");
    const submit = node("button", "routing-submit", "Построить"); submit.type = "submit";
    submit.setAttribute("form", form.id);
    const cancel = node("button", "routing-cancel", "Отменить"); cancel.type = "button"; cancel.hidden = true;
    const status = node("p", "routing-status"); status.setAttribute("role", "status");
    actions.append(status, submit, cancel); actions.hidden = true;
    const details = node("div", "routing-details");
    let timetableRequest;
    const intervalUnavailable = new WeakSet();
    const attribution = node("div", "routing-attribution");
    form.append(suggestions, searchMessage, controls, results, actions, details);
    const chip = node("div", "routing-chip"); chip.hidden = true;
    const resume = node("button", "routing-resume"); resume.type = "button";
    const clearButton = iconButton("routing-clear", "close", "Убрать маршрут");
    chip.append(resume, clearButton); panel.append(header, form, attribution);
    const picker = node("section", "routing-picker"); picker.id = "routing-picker"; picker.hidden = true;
    picker.setAttribute("role", "region"); picker.setAttribute("aria-labelledby", "routing-picker-title");
    const pickerTitle = node("strong"); pickerTitle.id = "routing-picker-title";
    const pickerActions = node("div", "routing-picker-actions");
    const pickCancel = node("button", "routing-picker-cancel", "Отмена"); pickCancel.type = "button";
    const pickConfirm = node("button", "routing-picker-confirm", "Выбрать точку"); pickConfirm.type = "button";
    pickerActions.append(pickCancel, pickConfirm); picker.append(pickerTitle, pickerActions);
    const target = node("div", "routing-picker-target"); target.hidden = true; target.setAttribute("aria-hidden", "true"); target.append(icon("locate"));
    document.body.append(panel, chip, target, picker);

    const guide = root.SloiRouteNavigator.install({
      map, panel, header, form, attribution, node, icon, iconButton, legIcon, legColor, duration, distance,
      clock: arrival, buildLegList, clearStop: clearFocusedStop,
      mapArea: canvas => root.SloiMapCamera.panelViewport(canvas, panel), onFit: () => fit.click(), onBack: leaveGuidance,
      onFinish() { discardJourney(); closePanel(); },
      onReplan(point) {
        guide.stop();
        setEndpoint("from", { name: "Моё место", longitude: point[0], latitude: point[1] });
        // Keep the GPS origin dynamic when this journey is bookmarked.
        useLocation = true; fromPlace = null;
        lastFix = { point, expires: Date.now() + 30000 }; locationProblem = "";
        updateDraftMarkers(); autoPlan(0);
      },
    });
    function leaveGuidance() {
      guide.stop();
      syncVehicles();
      const current = results.querySelector('[aria-pressed="true"]');
      current?.focus({ preventScroll: true });
      current?.scrollIntoView({ block: "nearest", inline: "center" });
      showOverview();
    }
    function draft() {
      if (!toPlace || (!fromPlace && !useLocation)) return null;
      const point = place => ({ name: placeName(place), longitude: coordinates(place)[0], latitude: coordinates(place)[1] });
      const preferences = readFilters();
      if (mode !== "transit") preferences.directOnly = preferences.localOnly = false;
      return { from: useLocation ? null : point(fromPlace), to: point(toPlace), mode, preferences };
    }
    function refreshBookmark() {
      const trip = draft();
      save.hidden = !trip || !options.bookmarks || (mode === "transit" && !trip.preferences.transportTypes.length);
      const saved = !save.hidden && !!options.bookmarks.find(trip);
      if (save.classList.contains("is-saved") !== saved) {
        save.classList.toggle("is-saved", saved);
        save.replaceChildren(icon(saved ? "bookmark" : "bookmark_add"));
      }
      save.title = saved ? "Изменить закладку маршрута" : "Сохранить маршрут";
      save.setAttribute("aria-label", save.title);
    }
    save.addEventListener("click", () => { if (!save.hidden) options.bookmarks.edit(draft(), save); });

    // Android WebView resizes the whole page on IME open. Mobile browsers can
    // instead leave layout fixed and resize only the visible viewport.
    const viewport = root.visualViewport;
    function positionPanel() {
      const inset = Math.abs(viewport?.scale - 1) < .01 ? Math.round(root.innerHeight - viewport.height - viewport.offsetTop) : 0;
      const keyboard = opened && Object.values(inputs).includes(document.activeElement) && inset > 80;
      panel.classList.toggle("is-keyboard-inset", keyboard);
      if (keyboard) {
        panel.style.setProperty("--route-keyboard-inset", `${inset + 8}px`);
        panel.style.setProperty("--route-visible-height", `${Math.floor(viewport.height)}px`);
      } else {
        panel.style.removeProperty("--route-keyboard-inset");
        panel.style.removeProperty("--route-visible-height");
      }
    }
    viewport?.addEventListener("resize", positionPanel);
    viewport?.addEventListener("scroll", positionPanel);
    function positionTarget() {
      if (!picking) return;
      const rect = map.getCanvas().getBoundingClientRect();
      target.style.left = `${rect.left + rect.width / 2}px`;
      target.style.top = `${rect.top + rect.height / 2}px`;
    }
    function beginPicking(key) {
      if (disposed || !opened) return;
      cameraTarget = null;
      let release;
      const finished = new Promise(resolve => { release = resolve; });
      picking = { key, finished, release };
      const append = pendingAlternatives;
      cancelPreview();
      if (append) finished.then(append);
      stopSearch();
      opened = false; panel.hidden = true; chip.hidden = true;
      document.activeElement?.blur?.();
      pickerTitle.textContent = key === "from" ? "Начало маршрута" : "Конец маршрута";
      document.body.classList.add("is-picking-route");
      target.hidden = false; picker.hidden = false; positionTarget(); updateDraftMarkers();
      pickConfirm.focus({ preventScroll: true });
    }
    function finishPicking(confirm) {
      if (!picking) return;
      const { key } = picking;
      if (confirm) {
        // The geographic camera centre can differ from the physical canvas
        // centre after a padded route fit. Choose exactly under the crosshair.
        const canvas = map.getCanvas();
        const point = map.unproject([canvas.clientWidth / 2, canvas.clientHeight / 2]);
        const longitude = ((point.lng + 180) % 360 + 360) % 360 - 180;
        const latitude = point.lat;
        const place = { name: "Точка на карте", longitude, latitude };
        setEndpoint(key, place);
        if (placeFor(key) === place) resolvePickedName(key, place);
      }
      hidePicker();
      opened = true; panel.hidden = false; updateDraftMarkers();
      locator.schedule();
      mapButtons[key].focus({ preventScroll: true });
      if (confirm) autoPlan();
      else if (pausedForInput) {
        pausedForInput = false;
        autoPlan(120, fitOnReady);
      }
    }
    function hidePicker() {
      const previous = picking;
      picking = null; picker.hidden = true; target.hidden = true;
      document.body.classList.remove("is-picking-route");
      previous?.release();
    }
    async function waitForPicker() {
      while (picking) await picking.finished;
    }
    pickConfirm.addEventListener("click", () => finishPicking(true));
    pickCancel.addEventListener("click", () => finishPicking(false));
    map.on("resize", positionTarget);

    function abort() {
      cancelPreview();
      clearTimeout(planTimer); planTimer = null; pausedForInput = false;
      generation++; active?.abort(); active = null;
      extraRequest?.abort(); extraRequest = null;
      fullRequested = false;
      results.removeAttribute("aria-busy");
      if (tripList?.isOpen()) tripList.close();
      submit.disabled = false; cancel.hidden = true;
      form.removeAttribute("aria-busy");
    }
    function setStatus(message = "", type = "", key = null) {
      refreshBookmark();
      status.textContent = message;
      status.dataset.type = type;
      const refresh = !!selectedRoute && !message;
      // Ordinary edits start a plan. An action is only needed for a retry,
      // an explicitly cancelled plan or a manual refresh of an existing one.
      actions.hidden = refresh || (!message && !draft());
      submit.hidden = type === "pending" || type === "invalid";
      actions.dataset.type = type;
      if (refresh) {
        if (submit.parentNode !== headerActions) {
          submit.setAttribute("aria-label", "Обновить маршрут");
          submit.replaceChildren(icon("refresh"));
          headerActions.insertBefore(submit, fit);
        }
      } else {
        if (submit.parentNode !== actions) actions.insertBefore(submit, cancel);
        submit.removeAttribute("aria-label");
        submit.textContent = type === "failure" ? "Повторить" : "Построить";
      }
      for (const [field, input] of Object.entries(inputs)) {
        if (field === key) {
          input.setAttribute("aria-invalid", "true");
          input.setAttribute("aria-describedby", status.id);
        } else {
          input.removeAttribute("aria-invalid");
          input.removeAttribute("aria-describedby");
        }
      }
    }
    status.id = "routing-status";
    function setEndpoint(key, place) {
      const point = coordinates(place);
      if (!point) return false;
      guide.stop();
      const other = swapKey(key), coincident = samePoint(point, coordinates(placeFor(other)));
      const previous = coordinates(placeFor(key));
      const changed = !previous || previous.some((value, index) => value !== point[index]) || coincident;
      if (changed) abort();
      cancelPlaceName(key);
      if (key === "from") { resetLocation(); fromPlace = place; useLocation = false; } else toPlace = place;
      inputs[key].value = placeName(place);
      if (coincident) {
        cancelPlaceName(other);
        if (other === "from") { fromPlace = null; useLocation = true; } else toPlace = null;
        inputs[other].value = other === "from" ? "Моё место" : "";
      }
      if (changed) clearResults();
      else updateDraftMarkers();
      if (!active) setStatus();
      return true;
    }
    swap.addEventListener("click", () => {
      const fix = useLocation && gpsOrigin();
      const origin = fromPlace || (fix && {
        name: "Моё место", kind: "gps", longitude: fix[0], latitude: fix[1],
      });
      if (!origin || !toPlace) return;
      abort(); stopSearch(); cancelPlaceName("from"); cancelPlaceName("to");
      fromPlace = toPlace; toPlace = origin; useLocation = false;
      inputs.from.value = placeName(fromPlace); inputs.to.value = placeName(toPlace);
      resetLocation(); clearResults(); setStatus(); autoPlan();
    });

    let searchField = null, searchQuery = "", searchLoading = false, searchError = false, highlighted = -1;
    const locator = installVehicleLocator(map, panel, options.distances,
      () => !disposed && opened && !!selectedRoute && !searchField && !picking && !panel.hidden,
      () => { guide.untether(); clearFocusedStop(); cameraTarget = null; });
    let remotePlaces = [], matches = [];
    const suggestionPress = root.SloiSearch.holdResults(suggestions, applySuggestions);
    function clearSuggestions() {
      remotePlaces = []; matches = []; highlighted = -1;
      suggestions.replaceChildren();
      for (const input of Object.values(inputs)) {
        input.setAttribute("aria-expanded", "false"); input.removeAttribute("aria-activedescendant");
      }
    }
    function stopSearch() {
      suggestionPress.reset();
      searchField = null; searchQuery = "";
      clearSuggestions(); locator.schedule();
      searchLoading = false; searchError = false; search.cancel();
      searchMessage.textContent = "";
    }
    function selectSuggestion(place) {
      const key = searchField;
      if (!key || !setEndpoint(key, place)) return;
      const other = swapKey(key);
      // Only an explicitly chosen search result belongs in the shared history.
      // Never add a GPS fix, an unconfirmed query or a picked map coordinate.
      if (searchQuery && remotePlaces.includes(place)) options.onSearchChoice?.(place, searchQuery);
      stopSearch();
      if (!placeFor(other) && !(other === "from" && useLocation)) inputs[other].focus({ preventScroll: true });
      else { title.focus({ preventScroll: true }); autoPlan(); }
    }
    function updateHighlight(index) {
      highlighted = index;
      const input = inputs[searchField];
      if (!input) return;
      const buttons = [...suggestions.children];
      buttons.forEach((button, i) => button.setAttribute("aria-selected", String(i === index)));
      if (buttons[index]) {
        input.setAttribute("aria-activedescendant", buttons[index].id);
        buttons[index].scrollIntoView({ block: "nearest", inline: "nearest" });
      } else input.removeAttribute("aria-activedescendant");
    }
    function renderSuggestions() {
      if (!opened || !searchField) return;
      const query = fold(searchQuery);
      const tokens = query.match(/[\p{L}\p{N}]+/gu) || [];
      const saved = (options.getSavedPlaces?.() || []).filter(place => {
        if (!coordinates(place)) return false;
        const words = fold(`${place.name || ""} ${place.address || ""}`).match(/[\p{L}\p{N}]+/gu) || [];
        return tokens.every(token => words.some(word => word.startsWith(token)));
      }).slice(0, 4);
      const local = saved.map(place => ({
        place, icon: ["home", "work"].includes(place.role) ? place.role : "favorite", subtitle: place.address || "",
      }));
      const seen = new Set(saved.map(place => coordinates(place).join(",")));
      if (!query && local.length < 4) {
        const other = coordinates(placeFor(swapKey(searchField)));
        for (const place of options.getRecentPlaces?.() || []) {
          const point = coordinates(place);
          if (!point || seen.has(point.join(",")) || samePoint(point, other)) continue;
          seen.add(point.join(","));
          local.push({ place, icon: "history" });
          if (local.length === 4) break;
        }
      }
      const remote = [];
      for (const place of remotePlaces) {
        const point = coordinates(place)?.join(",");
        if (!point || seen.has(point)) continue;
        seen.add(point);
        const name = placeName(place), address = place.display_name || "";
        const symbol = place.kind === "metro_station" ? "subway" : place.kind === "bus_stop" ? place.transportType || "bus" : "pin";
        remote.push({ place, icon: symbol, subtitle: address.startsWith(`${name}, `) ? address.slice(name.length + 2) : address === name ? "" : address });
      }
      const previous = matches[highlighted]?.place;
      const identity = place => place?.id || `${coordinates(place)?.join(",")}:${placeName(place)}`;
      const next = [...local, ...remote].slice(0, 7);
      // Providers can publish identical previews several times. Preserve the
      // actual buttons and scroll position if nothing selectable has changed.
      if (next.length && next.length === matches.length && next.every(({ place, icon, subtitle }, i) => {
        const old = matches[i];
        return old.icon === icon && old.subtitle === subtitle && old.place.id === place.id
          && placeName(old.place) === placeName(place) && coordinates(old.place).join(",") === coordinates(place).join(",");
      })) {
        updateHighlight(highlighted);
        renderSearchMessage();
        return;
      }
      matches = next;
      suggestions.replaceChildren();
      matches.forEach((match, index) => {
        const button = node("button", "routing-suggestion");
        button.type = "button"; button.tabIndex = -1; button.id = `routing-match-${index}`;
        button.setAttribute("role", "option");
        const copy = node("span", "routing-suggestion-copy");
        copy.append(node("strong", "", placeName(match.place)));
        if (match.subtitle) copy.append(node("span", "", match.subtitle));
        button.append(icon(match.icon), copy);
        button.addEventListener("mousedown", event => event.preventDefault());
        button.addEventListener("click", () => {
          if (button.parentNode === suggestions) selectSuggestion(match.place);
        });
        suggestions.append(button);
      });
      inputs[searchField].setAttribute("aria-expanded", String(matches.length > 0));
      updateHighlight(previous ? matches.findIndex(match => identity(match.place) === identity(previous)) : -1);
      renderSearchMessage();
    }
    function renderSearchMessage() {
      if (!opened || !searchField) return;
      searchMessage.textContent = matches.length || searchQuery.length < 2 ? ""
        : searchLoading ? "Ищем места…" : searchError ? "Поиск недоступен. Можно выбрать точку на карте." : "Ничего не найдено";
    }
    function applySuggestions(value) {
      remotePlaces = root.SloiTransitSearch.explicit(value.query)
        ? [...value.transport, ...value.places] : [...value.places, ...value.transport];
      renderSuggestions();
    }
    const search = root.SloiSearch.create({ places: options.searchPlaces, providers: () => options.placeProviders || [],
      localFirst: root.SloiTransitSearch.localPlace,
      debounceMs: 130,
      ...options.placeSearchOptions,
      onResults(value) { if (!suggestionPress.defer(value)) applySuggestions(value); },
      onLoading(loading) { searchLoading = loading; renderSearchMessage(); },
      onError(_error, provider) {
        if (provider === "places") { searchError = true; renderSearchMessage(); }
      },
    });
    for (const [key, input] of Object.entries(inputs)) {
      const hasPoint = () => placeFor(key) || key === "from" && useLocation;
      const hint = input.placeholder;
      input.addEventListener("focus", () => {
        // The user may be about to replace the default GPS origin. Do not
        // prompt for location while they are choosing a fixed starting point.
        if (planTimer !== null) { abort(); pausedForInput = true; setStatus(); }
        stopSearch(); searchField = key; locator.hide(); searchQuery = hasPoint() ? "" : input.value.trim();
        search.input(searchQuery);
        if (hasPoint()) {
          // Selecting all on Android opens a floating copy toolbar over the
          // other address. Keep the point until the first edit, including IME.
          if (root.matchMedia("(pointer: coarse)").matches) {
            input.placeholder = input.value;
            input.value = "";
          } else input.select();
        }
        positionPanel();
      });
      input.addEventListener("blur", event => {
        if (!input.value && hasPoint()) input.value = placeFor(key) ? placeName(placeFor(key)) : "Моё место";
        input.placeholder = hint;
        if (!suggestions.contains(event.relatedTarget)) stopSearch();
        positionPanel();
        if (pausedForInput) queueMicrotask(() => {
          if (!pausedForInput || searchField || picking) return;
          pausedForInput = false; autoPlan();
        });
      });
      input.addEventListener("input", event => {
        suggestionPress.reset();
        input.placeholder = hint;
        abort(); cancelPlaceName(key);
        if (key === "from") { resetLocation(); fromPlace = null; useLocation = false; } else toPlace = null;
        clearResults(); setStatus();
        clearSuggestions();
        searchField = key; searchQuery = input.value.trim(); searchError = false;
        search.input(searchQuery);
        if (event.isComposing) searchMessage.textContent = "";
      });
      input.addEventListener("compositionstart", () => search.compositionStart());
      input.addEventListener("compositionend", () => {
        searchQuery = input.value.trim(); if (searchField === key) search.compositionEnd(searchQuery);
        else { search.compositionEnd(""); stopSearch(); }
      });
      input.addEventListener("keydown", event => {
        if (event.isComposing || searchField !== key) return;
        if (!input.value && hasPoint() && (event.key === "Backspace" || event.key === "Delete")) {
          event.preventDefault();
          input.dispatchEvent(new Event("input", { bubbles: true }));
          return;
        }
        if ((event.key === "ArrowDown" || event.key === "ArrowUp") && matches.length) {
          event.preventDefault();
          const direction = event.key === "ArrowDown" ? 1 : -1;
          updateHighlight(highlighted < 0 ? (direction > 0 ? 0 : matches.length - 1) : (highlighted + direction + matches.length) % matches.length);
        }
        if (event.key === "Enter" && (highlighted >= 0 || !hasPoint())) {
          event.preventDefault();
          const candidate = matches[highlighted] || matches[0];
          if (candidate) selectSuggestion(candidate.place);
          else { searchError = false; search.submit(searchQuery); }
        }
      });
    }

    // The journey and the city catalogue use separate stop IDs and can
    // disagree by a few metres. Suppress rings matched by platform or overlapping a sign,
    // including changes of zoom, metro entrances or disabled stop layers.
    const signLayers = ["module-spb-bus:route-point-icon",
      "module-spb-metro:stations-point-icon", "module-spb-metro:entrances-point-icon"];
    const ringLayers = [LAYERS[3], LAYERS[5]];
    const ringSources = new Set([SOURCE, ...signLayers.map(id => id.replace(/-point-icon$/, "-source"))]);
    let ringsPending = false, ringsMayBeCovered = false;
    function visibleAtZoom(id, zoom) {
      const layer = map.getLayer(id);
      return layer && zoom >= (layer.minzoom ?? 0) && zoom < (layer.maxzoom ?? 24)
        && map.getLayoutProperty(id, "visibility") !== "none";
    }
    function queueStopRings(event) {
      if (ringsPending || selectedRoute?.mode !== "transit" || map.isMoving()
          || (event.sourceId && !ringSources.has(event.sourceId))) return;
      const zoom = map.getZoom();
      const signsVisible = signLayers.some(id => visibleAtZoom(id, zoom));
      // Without any competing signs, style changes and tile arrivals cannot
      // affect uncovered rings. A moveend will check the final camera.
      if (signsVisible ? !ringLayers.some(id => visibleAtZoom(id, zoom)) : !ringsMayBeCovered) return;
      ringsPending = true;
      map.once("render", syncStopRings);
    }
    function syncStopRings() {
      ringsPending = false;
      if (disposed || selectedRoute?.mode !== "transit" || !source || map.getSource(SOURCE) !== source || map.isMoving()) return;
      const zoom = map.getZoom();
      const layers = signLayers.filter(id => visibleAtZoom(id, zoom));
      const signs = layers.length ? map.queryRenderedFeatures({ layers }) : [];
      if (!signs.length) {
        // Clear stale states even for rings outside the current viewport.
        if (ringsMayBeCovered) map.removeFeatureState({ source: SOURCE });
        ringsMayBeCovered = false;
        return;
      }
      const visibleRings = ringLayers.filter(id => visibleAtZoom(id, zoom));
      if (!visibleRings.length) return;
      const stops = map.queryRenderedFeatures({ layers: visibleRings });
      if (!stops.length) return;
      const matched = root.SloiStopRoutes.signedJourneyStops(signs, stops);
      const pixels = signs.map(f => map.project(f.geometry.coordinates));
      for (const stop of stops) {
        const point = map.project(stop.geometry.coordinates);
        const covered = matched.has(stop) || pixels.some(sign => point.dist(sign) <= 13);
        if (covered) ringsMayBeCovered = true;
        if (covered !== !!stop.state?.covered) map.setFeatureState({ source: SOURCE, id: stop.id }, { covered });
      }
    }

    function stationPaint() {
      const dark = document.documentElement.dataset.theme === "dark";
      return { "text-color": dark ? "#d8e7ff" : "#213b60", "text-halo-color": dark ? "#1d232b" : "#f7f8fa",
        "text-halo-width": 1.7 };
    }

    function updateTheme() {
      if (!source || map.getSource(SOURCE) !== source || !map.getLayer(LAYERS[6])) return;
      for (const [property, value] of Object.entries(stationPaint())) map.setPaintProperty(LAYERS[6], property, value);
    }

    function ensureSource() {
      if (source && map.getSource(SOURCE) === source) return;
      if (map.getSource(SOURCE) || LAYERS.some(id => map.getLayer(id))) throw new Error("Слой маршрута уже занят");
      // Match the camera limit. Overzooming a z18 tile also magnifies its
      // rounded vertices, even with simplification disabled.
      map.addSource(SOURCE, { type: "geojson", data: empty(), tolerance: 0, maxzoom: 19 });
      source = map.getSource(SOURCE);
      const beforePoints = map.getLayer("selected-location") ? "selected-location" : undefined;
      const beforeLines = options.lineAnchor && map.getLayer(options.lineAnchor) ? options.lineAnchor : beforePoints;
      const isLine = ["==", ["geometry-type"], "LineString"];
      const walkConnector = ["==", ["get", "walkConnector"], true];
      const solidRoute = ["all", isLine, ["!", walkConnector]];
      const roundedLine = { "line-cap": "round", "line-join": "round" };
      const lineColor = ["get", "routeColor"];
      map.addLayer({
        id: LAYERS[0], type: "line", source: SOURCE, filter: solidRoute, layout: roundedLine,
        paint: { "line-color": "#10191f", "line-width": 6.5, "line-opacity": .75 },
      }, beforeLines);
      map.addLayer({
        id: LAYERS[1], type: "line", source: SOURCE, filter: solidRoute, layout: roundedLine,
        paint: { "line-color": lineColor, "line-width": 5 },
      }, beforeLines);
      map.addLayer({
        id: LAYERS[2], type: "line", source: SOURCE, filter: ["all", isLine, walkConnector], layout: roundedLine,
        paint: { "line-color": lineColor, "line-width": 4, "line-dasharray": [1, 1.4] },
      }, beforeLines);
      const ringOpacity = ["case", ["boolean", ["feature-state", "covered"], false], 0, 1];
      const ring = { "circle-color": "#ffffff", "circle-stroke-color": ["get", "routeColor"], "circle-stroke-width": 2,
        "circle-opacity": ringOpacity, "circle-stroke-opacity": ringOpacity, "circle-pitch-alignment": "viewport" };
      map.addLayer({ id: LAYERS[3], type: "circle", source: SOURCE, minzoom: 15,
        filter: ["==", ["get", "kind"], "stop"], paint: { ...ring, "circle-radius": 4 } }, beforePoints);
      // Reserve the footprint of the DOM badges in MapLibre's label collision index.
      map.addLayer({ id: LAYERS[4], type: "symbol", source: SOURCE, filter: ["==", ["get", "kind"], "endpoint"],
        layout: { "text-field": ["match", ["get", "number"], 1, "А", "Б"], "text-size": 13,
          "text-font": ["Noto Sans Bold"], "text-padding": 11, "text-allow-overlap": true,
          "text-ignore-placement": false, "text-pitch-alignment": "viewport", "text-rotation-alignment": "viewport" },
        paint: { "text-color": "#fff" } }, beforePoints);
      const metro = ["==", ["get", "metro"], true];
      const beforeVehicles = map.getLayer("transport-icons-anchor") ? "transport-icons-anchor" : LAYERS[3];
      map.addLayer({ id: LAYERS[5], type: "circle", source: SOURCE, minzoom: 8.75, maxzoom: 15, filter: metro,
        paint: { ...ring, "circle-radius": ["interpolate", ["linear"], ["zoom"], 9, 2.3, 14, 4] } }, beforeVehicles);
      map.addLayer({ id: LAYERS[6], type: "symbol", source: SOURCE, minzoom: 9.5, maxzoom: 15, filter: metro,
        layout: { "text-field": ["get", "name"], "text-font": ["Noto Sans Bold"],
          "text-size": ["interpolate", ["linear"], ["zoom"], 9.5, 11, 13, 12.5], "text-padding": 3,
          "text-variable-anchor": ["right", "left", "bottom", "top"], "text-radial-offset": 1.6,
          "text-pitch-alignment": "viewport", "text-rotation-alignment": "viewport", "text-max-width": 10 },
        paint: stationPaint() }, beforeVehicles);
      if (beyondRange()) applyRouteRange();
    }

    function syncVehicles(guiding = guide.isActive()) {
      // One card can represent several interchangeable services. Once the
      // user sets off, follow only the actual journey, including transfers.
      const active = selectedRoute?.mode === "transit" && !localOnly.checked;
      options.onJourneyChange?.(active ? (guiding ? [selectedRoute] : selectedGroup) : []);
    }
    function showRoute(route, from, to, group, guiding = false) {
      // Starting the displayed route changes the live vehicle filter, but
      // does not change the geometry or invalidate an in-flight timetable.
      if (guiding && route === selectedRoute && from === routePoints?.[0] && to === routePoints?.[1]
          && source && map.getSource(SOURCE) === source) {
        selectedGroup = group;
        clearFocusedStop();
        if (timetableRequest?.signal.aborted || route.legs.some(leg => intervalUnavailable.has(leg))) renderSteps(route);
        syncVehicles(true);
        return;
      }
      const hadRoute = Boolean(selectedRoute);
      selectedGroup = group;
      ensureSource();
      routeRenderer.publish(source, route, from, to, selectedRoute?.mode === "transit");
      selectedRoute = route; routePoints = [from, to]; updateDraftMarkers();
      const primaryLeg = route.legs.find(leg => leg.mode === "transit") || route.legs[0];
      resume.replaceChildren(icon(legIcon(primaryLeg)), node("span", "", `${route.local ? "≈ " : ""}${duration(route.duration)} · ${distance(route.distance)}`));
      resume.setAttribute("aria-label", `Открыть маршрут, ${duration(route.duration)}, ${distance(route.distance)}`);
      fit.hidden = false; panel.classList.add("has-route");
      chip.hidden = opened;
      attribution.replaceChildren();
      for (const item of route.attribution) { const link = node("a", "", item.title); link.href = item.url; link.target = "_blank"; link.rel = "noopener noreferrer"; attribution.append(link); }
      renderSteps(route);
      syncVehicles(guiding);
      if (!hadRoute) options.onRouteChange?.(true);
    }

    function drawCard(button, route, group) {
      const top = node("span", "routing-option-top");
      top.append(node("strong", "", (route.local ? "≈ " : "") + duration(route.duration)));
      if (route.mode === "transit") top.append(node("span", "routing-option-distance", distance(route.distance)));
      if (Number.isFinite(route.arrivalTime)) top.append(node("span", "routing-option-arrival", "К " + arrival.format(route.arrivalTime)));
      const start = node("span", "routing-start", "В путь"); start.prepend(icon("start")); top.append(start);
      const meta = node("span", "routing-option-meta", [
        route.mode === "transit" ? distance(route.walkingDistance) + " пешком" : distance(route.distance),
        route.mode === "transit" ? transferLabel(route.transfers) : route.local ? "Офлайн" : "",
        Number.isFinite(route.waitSeconds) && (route.transfers || !route.waitSeconds) ? waiting(route.waitSeconds) : "",
      ].filter(Boolean).join(" · "));
      const legs = node("span", "routing-option-legs");
      const summary = [];
      for (const [index, leg] of route.legs.entries()) {
        const last = summary.at(-1);
        if (leg.mode === "walk" && last?.mode === "walk") last.duration += leg.duration;
        else summary.push({ ...leg, index });
      }
      // A through ride and a connection are different choices. Never imply
      // that independent combinations of two different legs exist.
      const changed = summary.filter(leg => leg.mode === "transit" &&
        group.some(peer => peer.legs[leg.index].routeNumber !== leg.routeNumber));
      const rides = summary.filter(leg => leg.mode === "transit");
      const shown = summary.length > 3 ? rides.slice(0, 3) : summary;
      const titles = [];
      for (const leg of shown) {
        if (legs.childElementCount) legs.append(node("span", "routing-leg-separator", "›"));
        if (leg.mode === "transit" && leg.waitSeconds > 0) {
          const pause = node("span", "routing-wait-badge");
          const amount = waiting(leg.waitSeconds);
          pause.title = amount + " на остановке";
          pause.append(icon("wait"));
          if (rides.length === 1) pause.append(node("span", "routing-wait-label", "ждать "));
          pause.append(node("span", "", amount.replace(/^ждать /, "")));
          legs.append(pause, node("span", "routing-leg-separator", "›"));
        }
        const badge = node("span", "routing-leg-badge");
        badge.dataset.leg = leg.mode;
        const numbers = changed.length === 1 && changed[0] === leg
          ? [...new Set(group.map(peer => peer.legs[leg.index].routeNumber).filter(Boolean))] : [];
        const allNumbers = numbers.length > 1 ? numbers.join(", ") : "";
        const text = numbers.slice(0, 3).join(", ") + (numbers.length > 3 ? " +" + (numbers.length - 3) : "");
        const badgeLabel = route.mode === "transit" && leg.mode === "walk" ? duration(leg.duration) : text || leg.routeNumber || leg.label;
        badge.append(icon(legIcon(leg)), node("span", "", badgeLabel));
        badge.style.setProperty("--route-color", legColor(leg));
        const label = allNumbers ? leg.label.replace(leg.routeNumber, allNumbers) : leg.label;
        badge.setAttribute("aria-label", label);
        titles.push(label); legs.append(badge);
      }
      if (rides.length > 3) legs.append(node("span", "routing-leg-more", "+" + (rides.length - 3)));
      if (group.length > 1 && changed.length !== 1) legs.append(node("span", "routing-leg-more", "ещё " + (group.length - 1)));
      legs.setAttribute("aria-label", titles.join(" → "));
      const timeline = root.SloiTripTimeline.create(route);
      button.setAttribute("aria-label", ["Начать навигацию", ...titles, duration(route.duration),
        top.querySelector(".routing-option-distance")?.textContent, timeline?.getAttribute("aria-label"),
        meta.textContent, top.querySelector(".routing-option-arrival")?.textContent].filter(Boolean).join(", "));
      button.replaceChildren(top, meta, ...(timeline ? [timeline] : []), legs);
    }

    function renderRoutes(routes, from, to, { fit = fitOnReady, additional = false } = {}) {
      cancelPreview();
      railDirty = false;
      alternatives = routes;
      allTrips.hidden = !tripList || routes[0]?.mode !== "transit";
      updateTrips();
      const groups = routes[0]?.mode === "transit"
        ? root.SloiTransitGroups.groupDistinct(orderedTrips()) : routes.map(route => [route]);
      const hadFocus = results.contains(document.activeElement);
      const buttons = groups.map(group => {
        // A supplemental response often only appends a card. Preserve the
        // buttons (and touch targets) of every unchanged group.
        const previous = additional && tripCards.get(group[0]);
        const previousGroup = previous && cardGroups.get(previous);
        if (previousGroup?.length === group.length && previous.parentNode === results
          && group.every((item, i) => item === previousGroup[i])) return previous;
        let route = additional && group.includes(selectedRoute) ? selectedRoute : group[0];
        const button = node("button", "routing-option"); button.type = "button";
        cardGroups.set(button, group);
        for (const run of group) tripCards.set(run, button);
        button.setAttribute("aria-pressed", String(additional ? selectedRoute === route : group === groups[0]));
        drawCard(button, route, group);
        function choose(value, guiding = guide.isActive()) {
          if (route !== value) drawCard(button, value, group);
          route = value;
          const current = results.querySelector('[aria-pressed="true"]');
          if (current !== button) {
            current?.setAttribute("aria-pressed", "false");
            button.setAttribute("aria-pressed", "true");
          }
          indicateCard(button);
          showRoute(route, from, to, group, guiding);
        }
        previews.set(button, (value = route, fit = true) => {
          choose(value);
          if (fit) showOverview(280);
        });
        button.addEventListener("click", () => {
          if (disposed || !opened || button.parentNode !== results || guide.isActive()) return;
          abort(); choose(route, true); setStatus();
          try {
            if (parameters.open) root.SloiDisclosure.setOpen(parameters, false, { animate: false });
            guide.start(group, route, placeName(toPlace), choose);
            showOverview();
          } catch (error) {
            guide.stop(); syncVehicles();
            setStatus(error.message || "Не удалось начать навигацию", "failure");
          }
        });
        return button;
      });
      if (additional) {
        const keep = new Set(buttons);
        for (const previous of [...results.children]) if (!keep.has(previous)) previous.remove();
        let cursor = results.firstElementChild;
        for (const button of buttons) {
          if (button !== cursor) results.insertBefore(button, cursor);
          cursor = button.nextElementSibling;
        }
      } else results.replaceChildren(...buttons);
      buttons.forEach((card, index) => {
        const position = groups.length > 1 && !allTrips.hidden ? (index + 1) + " / " + groups.length : "";
        if (card.dataset.position !== position) card.dataset.position = position;
      });
      indicateCard(results.querySelector('[aria-pressed="true"]'));
      if (additional) {
        // Extra results must not move the map, jump to the
        // first card, or reset the selected result while the user is reading.
        const group = groups.find(group => group.includes(selectedRoute)) || [selectedRoute];
        const changed = group.length !== selectedGroup.length || group.some((route, i) => route !== selectedGroup[i]);
        selectedGroup = group;
        if (changed) {
          const focused = details.contains(document.activeElement);
          // Keep the selected departure's existing timetable request alive.
          const first = details.querySelector(".routing-boarding");
          const choice = first?.querySelector(".routing-run-select, .routing-boarding-line");
          if (choice && selectedGroup.length > 1 && selectedRoute.legs.find(leg => leg.mode === "transit")?.boardingTime) {
            choice.replaceWith(runSelector(selectedRoute));
          }
          if (focused) details.querySelector(".routing-run-select")?.focus({ preventScroll: true });
          syncVehicles();
        }
        const current = results.querySelector('[aria-pressed="true"]');
        if (hadFocus) current?.focus({ preventScroll: true });
        if (current) results.scrollLeft = current.offsetLeft - results.firstElementChild.offsetLeft;
        return;
      }
      // A result may arrive between two taps on the transport filters.
      // Leave the disclosure and its scroll position under the user's control.
      results.scrollLeft = 0;
      if (!parameters.open) form.scrollTop = 0;
      showRoute(groups[0][0], from, to, groups[0]);
      // The idle form is shorter than the loading form. Measure after moving
      // the submit action into the header, so the route uses all free space.
      setStatus();
      if (fit) showOverview();
    }

    function clearFocusedStop() {
      if (cameraTarget === "stop") cameraTarget = null;
      stopMarker?.remove(); stopMarker = null;
      focusedStop?.setAttribute("aria-pressed", "false"); focusedStop = null;
    }

    function centerStop(duration) {
      const canvas = root.SloiMapCamera.syncCanvas(map), area = root.SloiMapCamera.panelViewport(canvas, panel);
      if (!area || !stopMarker) return;
      cameraTarget = "stop";
      map.easeTo({ center: stopMarker.getLngLat(), zoom: Math.max(map.getZoom(), 16),
        offset: [(area.left + area.right - canvas.clientWidth) / 2, (area.top + area.bottom - canvas.clientHeight) / 2],
        duration: root.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : duration });
    }

    function focusStop(stop, row, leg) {
      if (disposed || !opened || !row.isConnected) return;
      guide.untether();
      clearFocusedStop();
      focusedStop = row; row.setAttribute("aria-pressed", "true");
      const pin = node("div", "transport-route-stop-pin routing-stop-pin has-symbol");
      const color = legColor(leg);
      pin.style.color = root.SloiVehicleMarkers?.foreground?.(color) || "#fff";
      pin.append(icon(legIcon(leg)));
      pin.style.setProperty("--route-color", color); pin.setAttribute("aria-hidden", "true");
      stopMarker = new root.maplibregl.Marker({ element: pin }).setLngLat(stop.coordinates).addTo(map);
      centerStop(400);
    }

    function stopList(leg) {
      const group = node("details", "routing-stop-list");
      const toggler = node("summary", "", (leg.type === "subway" ? "Станции" : "Остановки") + " · " + leg.stops.length);
      toggler.append(icon("expand"));
      group.append(toggler);
      const rows = node("div", "routing-stop-rows");
      group.append(rows);
      // Populate only the legs the user expands. Opening the itinerary alone
      // should not create hundreds of stop buttons for long journeys.
      const populate = () => {
        if (rows.childElementCount) return;
        const fragment = document.createDocumentFragment();
        for (const stop of leg.stops) {
          const row = node("button", "routing-stop", root.SloiStopRoutes.displayName(stop.name));
          row.type = "button"; row.setAttribute("aria-pressed", "false");
          row.addEventListener("click", () => focusStop(stop, row, leg));
          fragment.append(row);
        }
        rows.append(fragment);
      };
      group.firstElementChild.addEventListener("click", populate, { once: true });
      group.addEventListener("toggle", () => {
        if (group.open) populate();
        else if (focusedStop && group.contains(focusedStop)) clearFocusedStop();
      });
      return group;
    }

    const hasBoardingTime = leg => Number.isFinite(leg.boardingTime) || Number.isFinite(leg.waitSeconds);
    const intervalLabel = seconds => seconds
      ? "интервал ≈ " + Math.max(1, Math.round(seconds / 60)) + " мин"
      : "интервал неизвестен";

    const runs = createRunSelector((route, select) => {
      if (!route || !details.contains(select)) return;
      const card = results.querySelector('[aria-pressed="true"]');
      // Switching between runs with equivalent geometry preserves the
      // map position, including a user's manually chosen view.
      previews.get(card)?.(route, false);
      details.querySelector(".routing-run-select")?.focus({ preventScroll: true });
    });
    const runSelector = route => runs.render(route, selectedGroup);

    function timetableLine(leg, pending) {
      const time = node("span", "routing-boarding-info");
      const summary = node("span", "routing-boarding-summary");
      if (Number.isFinite(leg.boardingTime)) {
        summary.append(node("strong", "routing-boarding-clock", "Посадка в " + arrival.format(leg.boardingTime)));
      }
      if (Number.isFinite(leg.waitSeconds)) {
        summary.append(node("span", "routing-step-wait", (summary.childElementCount ? " · " : "") + waiting(leg.waitSeconds)));
      }
      if (!summary.childElementCount) summary.textContent = "Время посадки неизвестно";
      time.append(summary);
      if (pending || leg.headwaySeconds) {
        const interval = node("span", "routing-boarding-interval");
        interval.setAttribute("role", "status");
        interval.textContent = leg.headwaySeconds || intervalUnavailable.has(leg)
          ? intervalLabel(leg.headwaySeconds) : "интервал уточняется";
        time.append(node("span", "routing-time-separator", " · "), interval);
      }
      return time;
    }

    const canLoadInterval = (leg, rideIndex) => rideIndex < 6 && leg.boardingTime
      && leg.type !== "subway" && leg.stops[0]?.id;
    function updateHeadway(container, seconds) {
      const interval = container?.querySelector(".routing-boarding-interval");
      if (interval) interval.textContent = intervalLabel(seconds);
    }

    function showBoardings(route) {
      const request = timetableRequest = new AbortController();
      const rides = route.legs.filter(leg => leg.mode === "transit");
      let approach = 0, rideIndex = 0;
      for (const leg of route.legs) {
        if (leg.mode !== "transit") { approach += leg.duration; continue; }
        const index = rideIndex++, walkSeconds = approach;
        approach = 0;
        if (!hasBoardingTime(leg)) continue;
        const canChoose = index === 0 && selectedGroup.length > 1 && leg.boardingTime;
        const canRequest = canLoadInterval(leg, index);
        const row = node("div", "routing-boarding");
        const stop = root.SloiStopRoutes.displayName(leg.stops[0]?.name);
        const heading = canChoose ? runSelector(route) : node("strong", "routing-boarding-line", leg.label);
        const time = timetableLine(leg, canRequest);
        row.style.setProperty("--route-color", legColor(leg));
        const line = node("div", "routing-boarding-heading");
        line.append(heading);
        if (leg.duration > 0) line.append(node("span", "routing-step-time", duration(leg.duration)));
        row.append(icon(legIcon(leg)), line);
        if (stop) {
          const name = node("span", "routing-boarding-stop", stop);
          name.title = stop;
          row.append(name);
        }
        if (walkSeconds > 0 && Number.isFinite(leg.waitSeconds) && Number.isFinite(leg.boardingTime)) {
          const atStop = arrival.format(leg.boardingTime - leg.waitSeconds * 1000);
          const approachTime = (index ? "Переход " : "Пешком ") + duration(walkSeconds);
          row.append(node("span", "routing-approach", approachTime + " · на остановке в " + atStop));
        }
        row.append(time);
        details.append(row);
        if (!canRequest || leg.headwaySeconds) continue;
        function applyInterval(seconds) {
          if (request.signal.aborted || selectedRoute !== route) return;
          if (seconds) leg.headwaySeconds = seconds;
          else intervalUnavailable.add(leg);
          updateHeadway(time, seconds);
          const guideTime = panel.querySelector(`.guide-stops [data-boarding="${index}"]`);
          updateHeadway(guideTime, seconds);
        }
        root.SloiStopRoutes.headway(leg, request.signal).then(applyInterval).catch(() => applyInterval(null));
      }
      const surface = rides.some(leg => leg.type !== "subway");
      const availability = Number.isFinite(route.waitSeconds) ? "По расписанию, МСК." : "Нет полных данных об ожидании.";
      const note = availability + (surface ? " Возможны задержки. Часть машин не передаёт координаты."
        : " Фактическое время может отличаться.");
      details.append(node("div", "routing-local-note", note));
    }

    function renderSteps(route) {
      clearFocusedStop();
      timetableRequest?.abort();
      details.replaceChildren();
      if (route.provider === "spb-transit" && !route.local) showBoardings(route);
      if (route.local && route.mode === "transit") {
        details.append(node("div", "routing-local-note", route.cachedPath ? "Сохранённый путь · без расписания" : "Офлайн · без учёта ожидания"));
      }
      if (route.local) {
        const gaps = [];
        if (route.startGap >= 10) gaps.push("До начала пути " + distance(route.startGap));
        if (route.endGap >= 10) gaps.push("От конца пути до цели " + distance(route.endGap));
        if (gaps.length) details.append(node("div", "routing-local-note", gaps.join(" · ")));
        if (route.drawbridge) details.append(node("div", "routing-local-note", "На пути разводной мост. Уточните время разводки."));
      }
    }

    function buildLegList(route) {
      const list = node("ol", "routing-steps");
      let rideIndex = 0;
      for (const leg of route.legs) {
        const step = node("li"); step.style.setProperty("--route-color", legColor(leg));
        const copy = node("div", "routing-step-copy");
        const line = node("div", "routing-boarding-heading");
        line.append(node("strong", "", leg.label));
        if (leg.duration > 0) line.append(node("span", "routing-step-time", duration(leg.duration)));
        copy.append(line);
        if (leg.mode === "transit") {
          if (hasBoardingTime(leg)) {
            const time = timetableLine(leg, canLoadInterval(leg, rideIndex));
            time.dataset.boarding = String(rideIndex);
            copy.append(time);
          }
          rideIndex++;
        }
        const label = stop => root.SloiStopRoutes.displayName(stop.name);
        if (leg.stops.length > 1) copy.append(node("span", "routing-step-path", label(leg.stops[0]) + " → " + label(leg.stops.at(-1))));
        else if (leg.stops.length === 1) copy.append(node("span", "routing-step-path", label(leg.stops[0])));
        else if (leg.distance > 0) copy.append(node("span", "routing-step-path", distance(leg.distance)));
        if (leg.mode === "transit" && leg.stops.length > 1) copy.append(stopList(leg));
        step.append(icon(legIcon(leg)), copy);
        list.append(step);
      }
      return list;
    }

    function clearResults(keepFilterPosition = false) {
      timetableRequest?.abort();
      // Between two filter taps the previous card and its source/notes must
      // vacate their content without moving the controls under the finger.
      if (keepFilterPosition && selectedRoute) {
        const card = results.getBoundingClientRect().height;
        const footer = attribution.getBoundingClientRect().height;
        const notes = details.getBoundingClientRect().height;
        panel.style.setProperty("--pending-card", card + "px");
        panel.style.setProperty("--pending-footer", footer + "px");
        panel.style.setProperty("--pending-notes", notes ? `calc(${notes}px + var(--route-gap))` : "0px");
      } else if (!keepFilterPosition) {
        for (const name of ["card", "footer", "notes"]) panel.style.removeProperty("--pending-" + name);
      }
      cancelPreview(); pageNumber.hidden = true; allTrips.hidden = true; cameraTarget = null;
      guide.stop(); alternatives = []; selectedGroup = null;
      runs.clear(); routeRenderer.invalidate();
      tripIndex = sortedTrips = null;
      railDirty = false; expandTrips = null;
      tripList?.update([]);
      clearFocusedStop();
      const hadRoute = Boolean(selectedRoute);
      if (selectedRoute?.mode === "transit" && map.getSource(SOURCE) === source) map.removeFeatureState({ source: SOURCE });
      ringsMayBeCovered = false;
      results.replaceChildren(); details.replaceChildren(); attribution.replaceChildren();
      selectedRoute = null; routePoints = null; chip.hidden = true; fit.hidden = true; panel.classList.remove("has-route");
      if (source && map.getSource(SOURCE) === source) source.setData(empty());
      updateDraftMarkers();
      if (hadRoute) { syncVehicles(); options.onRouteChange?.(false); }
    }

    // Only a confirmed point is a destination. Keystrokes, reverse geocoding,
    // sorting and opening a blank editor never initiate a route or a GPS fix.
    function autoPlan(delay = 120, fit = true) {
      if (!selectedRoute && !active && toPlace && (fromPlace || useLocation)) beginPlan(true, delay, fit);
    }
    form.addEventListener("submit", event => { event.preventDefault(); beginPlan(false, 0); });
    function beginPlan(automatic, delay, fit = true) {
      if (active || !opened || disposed || picking || guide.isActive()) return;
      abort(); stopSearch();
      const destination = coordinates(toPlace);
      if (!destination) {
        setStatus("Выберите, куда ехать: из поиска или на карте.", "invalid", "to"); inputs.to.focus(); return;
      }
      if (!useLocation && !coordinates(fromPlace)) {
        setStatus("Укажите начало маршрута из поиска, с карты или по GPS.", "invalid", "from"); inputs.from.focus(); return;
      }
      const chosenTypes = readFilters().transportTypes;
      if (mode === "transit" && !chosenTypes.length) {
        setStatus("Выберите хотя бы один вид транспорта", "invalid"); parameters.open = true;
        if (!automatic) transportChoices.get("bus").focus();
        return;
      }
      if (automatic && useLocation && locationProblem) {
        setStatus(locationProblem, "failure", "from"); return;
      }
      if (!automatic && useLocation) resetLocation();
      if (Object.values(inputs).includes(document.activeElement)) document.activeElement.blur();
      // Take ownership before the delay, so panning even during debounce wins.
      if (fit) map.stop();
      const request = active = new AbortController(), current = generation;
      fitOnReady = fit;
      fitCamera = cameraPosition();
      const requestMode = mode, preferences = { directOnly: mode === "transit" && directOnly.checked };
      if (mode === "transit") {
        refreshDeparture();
        preferences.transportTypes = chosenTypes;
        if (localOnly.checked) preferences.localOnly = true;
        else if (departure.value) preferences.departureTime = departure.value;
      }
      const origin = useLocation ? recentFix() : coordinates(fromPlace);
      submit.disabled = true; cancel.hidden = false;
      form.setAttribute("aria-busy", "true");
      setStatus(origin ? "Строю маршрут…" : "Определяем местоположение…", "pending");
      const run = () => {
        planTimer = null;
        if (active === request) void calculate(request, current, origin, destination, requestMode, preferences, !automatic);
      };
      if (delay) planTimer = setTimeout(run, delay);
      else run();
    }
    // Keep the expansion function with the selected journey. A user can
    // stop browsing and resume via the chip without redoing completed queries.
    async function collectTrips() {
      if (active || extraRequest || !expandTrips || !opened || guide.isActive()) return;
      const request = extraRequest = new AbortController(), epoch = generation;
      const valid = () => canApplyPlan(request, epoch) && !guide.isActive();
      results.setAttribute("aria-busy", "true");
      const onError = () => { if (valid()) partialTrips = true; };
      const merge = async more => {
        if (picking) await waitForPicker();
        if (!valid()) return;
        const added = tripIndex.add(more);
        if (!added.length) return;
        alternatives = alternatives.concat(added);
        railDirty = true;
        // Keep the carousel intact under a finger or modal and render once
        // on return, preserving the chosen departure and camera.
        if (tripList?.isOpen()) updateTrips();
        else if (browsing) pendingAlternatives = flushTrips;
        else flushTrips();
      };
      try {
        const opts = { signal: request.signal, onError };
        await expandTrips(merge, opts);
        if (valid() && fullRequested) await expandTrips(merge, { ...opts, all: true });
      } catch (_) { onError(); }
      finally {
        if (extraRequest === request) {
          extraRequest = null;
          results.removeAttribute("aria-busy");
          updateTrips();
        }
      }
    }
    const canApplyPlan = (request, current) => opened && !disposed && !request.signal.aborted && current === generation;
    async function calculate(request, current, origin, destination, requestMode, preferences, refresh) {
      let locating = !origin;
      try {
        // The picker can be cancelled without changing the journey. Keep work
        // already in flight, and defer new work and map updates during selection.
        if (picking) await waitForPicker();
        if (!canApplyPlan(request, current)) return;
        if (locating) {
          origin = await resolveLocation();
          if (picking) await waitForPicker();
          if (!canApplyPlan(request, current)) return;
          updateDraftMarkers();
          setStatus("Строю маршрут…", "pending");
        }
        locating = false;
        if (samePoint(origin, destination)) {
          setStatus("Начало и конец совпадают. Выберите другую точку.", "invalid", useLocation ? "from" : "to");
          return;
        }
        let expand;
        const routes = await root.SloiRouting.plan({ from: origin, to: destination, mode: requestMode, preferences,
          refresh, dynamicLocation: useLocation || fromPlace?.kind === "gps" || toPlace?.kind === "gps",
          signal: request.signal, offerAlternatives: fetchMore => { expand = fetchMore; } });
        if (picking) await waitForPicker();
        if (!canApplyPlan(request, current)) return;
        active = null;
        partialTrips = false;
        tripIndex = requestMode === "transit" ? root.SloiTransitGroups.createTripIndex() : null;
        const initial = tripIndex ? tripIndex.add(routes) : routes;
        renderRoutes(initial, origin, destination);
        expandTrips = expand;
        fullRequested = false;
        if (expandTrips) void collectTrips();
      } catch (error) {
        if (picking) await waitForPicker();
        if (canApplyPlan(request, current)) {
          if (error?.name === "NoJourneyError") clearResults();
          const message = error?.message || "Не удалось построить маршрут";
          if (locating) {
            locationProblem = `${message.replace(/[.!?]+$/, "")}. Можно выбрать начало на карте.`;
            setStatus(locationProblem, "failure", "from");
          } else {
            setStatus(message, "failure");
          }
        }
      } finally {
        if (current === generation) {
          active = null; submit.disabled = false; cancel.hidden = true; form.removeAttribute("aria-busy");
        }
      }
    }
    cancel.addEventListener("click", () => { abort(); setStatus(); submit.focus({ preventScroll: true }); });

    function closePanel() {
      if (!opened && !picking) return;
      timetableRequest?.abort();
      returnToPlace = null;
      resetLocation();
      if (guide.isActive()) { guide.stop(); syncVehicles(); }
      clearFocusedStop();
      cameraTarget = null;
      const wasPending = Boolean(active);
      abort(); cancelPlaceName("from"); cancelPlaceName("to"); stopSearch(); hidePicker(); opened = false; panel.hidden = true; positionPanel();
      locator.hide();
      if (wasPending) setStatus();
      chip.hidden = !selectedRoute; updateDraftMarkers();
      options.onClose?.();
      opener?.focus?.({ preventScroll: true });
    }
    function destinationFromMap() {
      const destination = options.getDestination?.();
      const point = coordinates(destination);
      return { place: point ? destination : null, key: point ? `${point.join(",")}:${placeName(destination)}` : null };
    }
    function openPanel(focus) {
      if (!opened) {
        opener = document.activeElement;
        options.onOpen?.();
      }
      hidePicker(); stopSearch();
      if (mode === "transit") refreshDeparture();
      if (!fromPlace && useLocation) inputs.from.value = "Моё место";
      opened = true; panel.hidden = false; chip.hidden = true; updateDraftMarkers();
      if (selectedRoute && timetableRequest?.signal.aborted) renderSteps(selectedRoute);
      locator.schedule();
      refreshBookmark();
      focus?.focus({ preventScroll: true });
    }
    function open() {
      if (disposed || opened || picking) return;
      const destination = destinationFromMap();
      if (destination.place && destination.key !== externalDestinationKey) setEndpoint("to", destination.place);
      externalDestinationKey = destination.key;
      openPanel(toPlace ? title : inputs.to);
      autoPlan();
    }
    function openForPlace(place, key = "to", restore = null) {
      if (disposed || !Object.hasOwn(inputs, key) || !setEndpoint(key, place)) return false;
      returnToPlace = restore;
      externalDestinationKey = destinationFromMap().key;
      form.scrollTop = 0;
      openPanel(toPlace ? title : inputs.to);
      autoPlan();
      return true;
    }
    function openTo(place, restore) {
      if (disposed || !coordinates(place)) return false;
      discardJourney();
      return openForPlace(place, "to", restore);
    }
    function openSaved(trip) {
      if (disposed || !coordinates(trip?.to) || (trip.from && !coordinates(trip.from))) return false;
      returnToPlace = null; resetLocation();
      clear(); cancelPlaceName("from"); cancelPlaceName("to"); stopSearch();
      // A saved journey can e.g. allow only buses. Keep such restrictions
      // scoped to it, even if another bookmark is opened before dismissal.
      filtersBeforeBookmark ??= readFilters();
      fromPlace = trip.from ? { ...trip.from } : null; toPlace = { ...trip.to }; useLocation = !fromPlace;
      externalDestinationKey = destinationFromMap().key;
      inputs.from.value = useLocation ? "Моё место" : placeName(fromPlace);
      inputs.to.value = placeName(toPlace);
      applyMode(["walk", "bicycle", "transit"].includes(trip.mode) ? trip.mode : "walk");
      applyFilters(trip.preferences || {});
      openPanel(title); form.scrollTop = 0;
      autoPlan(0);
      return true;
    }
    function clear() {
      abort(); clearResults(); setStatus();
    }
    function discardJourney() {
      stopSearch(); cancelPlaceName("from"); cancelPlaceName("to"); resetLocation();
      fromPlace = null; toPlace = null; useLocation = true;
      inputs.from.value = "Моё место"; inputs.to.value = "";
      // The pin can still be selected on the map after the journey ends.
      externalDestinationKey = destinationFromMap().key;
      applyMode(preferredMode);
      applyFilters(filtersBeforeBookmark ?? readFilters());
      filtersBeforeBookmark = null;
      clear();
    }
    function keydown(event) {
      if ((!opened && !picking) || panel.inert || event.defaultPrevented) return;
      if (event.key === "Escape" && !event.isComposing) { event.preventDefault(); event.stopImmediatePropagation(); back(); }
    }
    function back() {
      if (tripList?.isOpen()) { closeTrips(); return true; }
      if (options.bookmarks?.back()) return true;
      if (guide.isActive()) { guide.back(); return true; }
      if (picking) { finishPicking(false); return true; }
      if (!opened) return false;
      if (searchField && document.activeElement === inputs[searchField] && (!returnToPlace || searchQuery)) {
        title.focus({ preventScroll: true });
        return true;
      }
      if (!parameters.hidden && parameters.open && parameters.dataset.disclosureMotion !== "closing") {
        root.SloiDisclosure.setOpen(parameters, false);
        parameterTitle.focus({ preventScroll: true });
        return true;
      }
      const restore = returnToPlace;
      if (restore) discardJourney();
      closePanel();
      restore?.();
      return true;
    }
    close.addEventListener("click", closePanel);
    resume.addEventListener("click", () => { if (!disposed && !opened && !picking) openPanel(title); });
    clearButton.addEventListener("click", discardJourney);
    document.addEventListener("keydown", keydown, true);
    const manualMove = () => {
      const append = pendingAlternatives;
      cancelPreview(); cameraTarget = null;
      if (active || pausedForInput) fitOnReady = false;
      append?.();
    };
    function cameraMoved(event) {
      if (event.originalEvent?.type && event.originalEvent.type !== "resize") {
        manualMove(); guide.untether();
        return;
      }
      if (event.sloiGuidance) cameraTarget = null;
      // A keyboard or orientation resize emits a move event even when the
      // camera is unchanged. Preserve fitting when only the canvas size moved.
      if (!(active || pausedForInput) || !fitOnReady) return;
      const current = cameraPosition();
      if (event.sloiRouteFit) fitCamera = current;
      else if (current.some((value, index) => Math.abs(value - fitCamera[index]) > 1e-8)) manualMove();
    }
    function pauseCamera() {
      if (!opened && !picking) return;
      root.cancelAnimationFrame(layoutFrame);
      if (cameraTarget && map.isMoving()) map.stop();
      manualMove();
    }
    function reflow() {
      if (browsing) finishSwipe();
      root.cancelAnimationFrame(layoutFrame);
      if (!opened || !selectedRoute) return;
      layoutFrame = root.requestAnimationFrame(() => {
        if (!opened || !selectedRoute || active || picking || searchField || disposed || panel.inert) return;
        if (!guide.isActive()) {
          const card = results.querySelector('[aria-pressed="true"]');
          if (card) results.scrollLeft += card.getBoundingClientRect().left - results.getBoundingClientRect().left
            - (results.clientWidth - card.offsetWidth) / 2;
        }
        if (cameraTarget === "route") showOverview(0);
        else if (cameraTarget === "stop") centerStop(0);
      });
    }
    function routeSourceFailed(event) {
      // Cancelling a tile during a pan does not invalidate its source data.
      if (event.sourceId === SOURCE && !event.tile && !event.coord) routeRenderer.invalidate();
    }
    for (const event of ["sourcedata", "styledata", "moveend"]) map.on(event, queueStopRings);
    for (const event of ["error", "dataabort"]) map.on(event, routeSourceFailed);
    map.on("move", cameraMoved);
    map.on("resize", reflow);
    function dispose(mapRemoved = false) {
      if (disposed) return;
      releaseRouteRange?.();
      closePanel(); disposed = true; abort(); tripList?.dispose(); search.dispose(); suggestionPress.dispose(); guide.dispose(); locator.dispose();
      cancelPlaceName("from"); cancelPlaceName("to");
      for (const marker of draftMarkers.values()) marker.remove(); draftMarkers.clear();
      if (!mapRemoved) {
        for (const id of [...LAYERS].reverse()) if (map.getLayer(id)?.source === SOURCE) map.removeLayer(id);
        if (source && map.getSource(SOURCE) === source) map.removeSource(SOURCE);
      }
      document.removeEventListener("keydown", keydown, true); map.off("remove", onRemove);
      for (const event of ["sourcedata", "styledata", "moveend"]) map.off(event, queueStopRings);
      for (const event of ["error", "dataabort"]) map.off(event, routeSourceFailed);
      runs.clear(); routeRenderer.invalidate();
      map.off("render", syncStopRings);
      map.off("move", cameraMoved); map.off("resize", positionTarget);
      map.off("resize", reflow); root.cancelAnimationFrame(layoutFrame);
      viewport?.removeEventListener("resize", positionPanel); viewport?.removeEventListener("scroll", positionPanel);
      panel.remove(); chip.remove(); picker.remove(); target.remove();
      if (selectedRoute) {
        selectedRoute = null; selectedGroup = null;
        syncVehicles(); options.onRouteChange?.(false);
      }
    }
    const onRemove = () => dispose(true); map.on("remove", onRemove);
    function invalidateSearchData() {
      if (!opened || !searchField) return;
      remotePlaces = []; searchError = false; search.input(searchQuery);
    }
    const isOpen = () => opened || picking !== null;
    const isActive = () => isOpen() || selectedRoute !== null;
    return Object.freeze({ open, openForPlace, openTo, openSaved, refreshBookmark, pauseCamera, lastMode: () => preferredMode, isOpen, isActive, isGuiding: guide.isActive,
      setJourneyPositions(positions) { if (!disposed) locator.setPositions(positions); },
      isPicking: () => picking !== null, back, close: closePanel, clear: discardJourney, dispose, invalidateSearchData, updateTheme });
  }
  root.SloiRoutingUI = Object.freeze({ install, duration, distance, legColor, legIcon, icon, createRouteRenderer, createRunSelector });
})(typeof window !== "undefined" ? window : globalThis);
