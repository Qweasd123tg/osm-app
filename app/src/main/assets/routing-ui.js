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
  const distance = meters => meters < 1000 ? `${Math.round(meters)} м` : `${(meters / 1000).toFixed(1).replace(".", ",")} км`;
  const node = (tag, className, text) => { const element = document.createElement(tag); if (className) element.className = className; if (text) element.textContent = text; return element; };
  const iconPaths = {
    walk: '<circle cx="13" cy="4" r="2"/><path d="m10 9 3-2 3 5 4 1M13 7l-2 7-5 6m5-6 5 6M10 9l-4 3"/>',
    bicycle: '<circle cx="5.5" cy="16.5" r="4"/><circle cx="18.5" cy="16.5" r="4"/><path d="m5.5 16.5 5-9 8 9M5.5 16.5h9L9 6H6m8-2h3l2 4"/>',
    train: '<rect x="5" y="3" width="14" height="17" rx="4"/><path d="M5 11h14M12 3v8M9 20l-2 2m8-2 2 2M8 16h1m6 0h1"/>',
    ferry: '<path d="M3 15 12 11l9 4-4 5H7ZM7 13V6h10v7M10 6V3h4v3M2 22l4-1 6 1 6-1 4 1"/>',
    pin: '<path d="M19 10c0 5-7 11-7 11S5 15 5 10a7 7 0 1 1 14 0Z"/><circle cx="12" cy="10" r="2.5"/>',
    swap: '<path d="M8 20V4m-4 4 4-4 4 4m4-4v16m-4-4 4 4 4-4"/>',
    fit: '<path d="M9 4H4v5m11-5h5v5m0 6v5h-5m-6 0H4v-5"/><circle cx="12" cy="12" r="3"/>',
  };
  const uiIcons = { pin: "place", locate: "target", close: "close", home: "home", work: "work", favorite: "bookmark", route: "route", refresh: "refresh" };
  function icon(kind) {
    const transport = ["bus", "tram", "trolley", "subway", "walk", "bicycle", "train"].includes(kind)
      ? root.SloiTransportSymbols?.create(kind === "subway" ? "metro-plain" : kind, "routing-icon") : null;
    if (transport) return transport;
    if (uiIcons[kind] && root.SloiIcons) {
      const svg = root.SloiIcons.create(uiIcons[kind]); svg.setAttribute("class", "routing-icon"); return svg;
    }
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("class", "routing-icon"); svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("fill", "none"); svg.setAttribute("stroke", "currentColor"); svg.setAttribute("stroke-width", "1.8");
    svg.setAttribute("stroke-linecap", "round"); svg.setAttribute("stroke-linejoin", "round");
    svg.setAttribute("aria-hidden", "true"); svg.setAttribute("focusable", "false");
    svg.innerHTML = iconPaths[kind] || iconPaths.pin;
    return svg;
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

  function routeViewport(canvas, panel) {
    const frame = canvas.getBoundingClientRect();
    // offsetTop gives the final position during the sheet's entrance animation.
    let area = { left: 0, top: 0, right: frame.width, bottom: Math.min(frame.height, panel.offsetTop - frame.top) };
    const size = box => (box.right - box.left) * (box.bottom - box.top);
    const usable = box => box.right - box.left >= 32 && box.bottom - box.top >= 32;
    for (const control of document.querySelectorAll(".bottom-nav, .connection.is-visible, .map-toolbar:not([hidden]), .map-actions, .topbar, .map-scale, .maplibregl-ctrl-attrib")) {
      const rect = control.getBoundingClientRect();
      if (!rect.width || !rect.height || root.getComputedStyle(control).visibility === "hidden") continue;
      const left = rect.left - frame.left, right = rect.right - frame.left;
      const top = rect.top - frame.top, bottom = rect.bottom - frame.top;
      if (right <= area.left || left >= area.right || bottom <= area.top || top >= area.bottom) continue;
      // A side button on a short screen can cost less width than height.
      const available = [{ ...area, top: bottom }, { ...area, bottom: top },
        { ...area, left: right }, { ...area, right: left }].filter(usable);
      if (!available.length) return null;
      area = available.reduce((largest, box) => size(box) > size(largest) ? box : largest);
    }
    if (!usable(area)) return null;
    const margin = Math.min(20, (area.right - area.left) / 8, (area.bottom - area.top) / 8);
    return { left: area.left + margin, top: area.top + margin, right: area.right - margin, bottom: area.bottom - margin };
  }

  function fitRoute(map, panel, route, from, to) {
    const bounds = routeBounds(route.geometry, from, to);
    if (!bounds) return;
    const canvas = root.SloiMapCamera.syncCanvas(map);
    const area = routeViewport(canvas, panel);
    if (!area) return;
    // Leave room for a station name below the last stop, even on a short screen.
    const height = area.bottom - area.top;
    const stationInset = route.legs.some(leg => leg.type === "subway" && leg.stops?.length)
      ? Math.min(27, height / 8, Math.max(0, height - 24)) : 0;
    root.SloiMapCamera.fitBounds(map, bounds, {
      padding: { left: area.left, top: area.top, right: canvas.clientWidth - area.right,
        bottom: canvas.clientHeight - area.bottom + stationInset },
      maxZoom: 17, eventData: { sloiRouteFit: true },
    });
  }

  function install(options) {
    const map = options?.map;
    if (!map || !root.SloiRouting || typeof options.searchPlaces !== "function") throw new Error("Построение маршрутов недоступно");
    let disposed = false, opened = false, active = null, generation = 0, mode = "walk", selectedRoute = null, source = null;
    let fromPlace = null, toPlace = null, useLocation = true, opener = null, fitOnReady = true, externalDestinationKey = null, picking = null;
    let routePoints = null, fitCamera = null, stopMarker = null, focusedStop = null;
    const cameraPosition = () => [...map.getCenter().toArray(), map.getZoom(), map.getBearing(), map.getPitch()];
    const panel = node("section", "routing-panel"); panel.id = "routing-panel"; panel.hidden = true;
    panel.setAttribute("role", "region"); panel.setAttribute("aria-labelledby", "routing-title");
    const header = node("header", "routing-header");
    const title = node("h2", "", "Маршрут"); title.id = "routing-title"; title.tabIndex = -1;
    const close = iconButton("routing-close", "close", "Закрыть маршрут");
    const fit = iconButton("routing-fit", "fit", "Показать весь маршрут"); fit.hidden = true;
    fit.addEventListener("click", () => {
      clearFocusedStop();
      if (selectedRoute && routePoints) fitRoute(map, panel, selectedRoute, ...routePoints);
    });
    const headerActions = node("div", "routing-header-actions"); headerActions.append(fit, close);
    header.append(title, headerActions);
    root.SloiSheetMotion?.bind(panel, [header], closePanel, () => opened && !picking);
    const form = node("form", "routing-form"); form.id = "routing-form";
    const inputs = {}, mapButtons = {};
    const endpointGroup = node("div", "routing-endpoints");
    const endpointFields = node("div", "routing-endpoint-fields");
    const swap = iconButton("routing-swap", "swap", "Поменять местами");
    endpointGroup.append(endpointFields, swap); form.append(endpointGroup);
    const placeFor = key => key === "from" ? fromPlace : toPlace;
    const draftMarkers = new Map(), nameRequests = new Map();
    function cancelPlaceName(key) { nameRequests.get(key)?.abort(); nameRequests.delete(key); }
    function updateDraftMarkers() {
      swap.disabled = !toPlace || !(fromPlace || useLocation && routePoints);
      for (const [key, point] of [["from", useLocation ? routePoints?.[0] : coordinates(fromPlace)], ["to", coordinates(toPlace)]]) {
        if (!point || (!opened && !picking && !selectedRoute)) { draftMarkers.get(key)?.remove(); draftMarkers.delete(key); continue; }
        let marker = draftMarkers.get(key);
        if (!marker) {
          const element = node("div", "routing-draft-marker", key === "from" ? "А" : "Б");
          element.dataset.endpoint = key; element.setAttribute("aria-label", key === "from" ? "Начало маршрута" : "Конец маршрута");
          marker = new root.maplibregl.Marker({ element, anchor: "center" }).setLngLat(point).addTo(map);
          draftMarkers.set(key, marker);
        } else marker.setLngLat(point);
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
        if (label) { place.name = label; inputs[key].value = label; }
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
          if (!useLocation) {
            abort(); cancelPlaceName("from"); fromPlace = null; useLocation = true; clearResults();
          }
          input.value = "Моё место"; stopSearch(); setStatus();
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
    const searchMessage = node("p", "routing-search-status"); searchMessage.setAttribute("role", "status");
    const results = node("div", "routing-results routing-options");
    results.setAttribute("role", "group"); results.setAttribute("aria-label", "Варианты маршрута");
    const modes = node("div", "routing-modes"); modes.setAttribute("role", "group"); modes.setAttribute("aria-label", "Способ передвижения");
    const parameters = node("details", "routing-parameters"); parameters.hidden = true;
    const parameterTitle = node("summary", "", "Параметры");
    const departureRow = node("div", "routing-departure");
    const departureLabel = node("label", "", "Выезд, МСК");
    const departure = node("input"); departure.type = "time"; departure.id = "routing-departure";
    departureLabel.htmlFor = departure.id;
    const nowButton = node("button", "routing-now", "Сейчас"); nowButton.type = "button";
    nowButton.setAttribute("aria-label", "Выехать сейчас");
    const refreshDeparture = () => {
      const choice = departure.value;
      const tomorrow = choice && root.SloiRouting.departureInfo(choice).tomorrow;
      parameterTitle.textContent = choice ? `Параметры · ${tomorrow ? "завтра " : ""}${choice}` : "Параметры";
      departureLabel.textContent = tomorrow ? "Завтра, МСК" : "Выезд, МСК";
      nowButton.setAttribute("aria-pressed", String(!choice));
    };
    refreshDeparture();
    departureRow.append(departureLabel, departure, nowButton);
    parameters.append(parameterTitle, departureRow);
    const directLabel = node("label", "routing-preference");
    const directOnly = node("input"); directOnly.id = "routing-direct-only"; directOnly.type = "checkbox";
    directLabel.append(directOnly, node("span", "", "Без пересадок")); parameters.append(directLabel);
    const preferencesChanged = () => { abort(); clearResults(); setStatus(); };
    departure.addEventListener("change", () => { refreshDeparture(); preferencesChanged(); });
    nowButton.addEventListener("click", () => {
      if (!departure.value) return;
      departure.value = ""; refreshDeparture(); preferencesChanged();
    });
    parameters.addEventListener("toggle", refreshDeparture);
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
    for (const [key, text] of [["walk", "Пешком"], ["bicycle", "Велосипед"], ["transit", "Транспорт"]]) {
      const button = node("button"); button.type = "button"; button.dataset.mode = key;
      button.append(icon(key === "transit" ? "bus" : key), node("span", "", text));
      button.setAttribute("aria-pressed", String(key === mode));
      button.addEventListener("click", () => {
        if (mode === key) return;
        abort(); mode = key; clearResults(); parameters.hidden = mode !== "transit";
        for (const item of modes.children) item.setAttribute("aria-pressed", String(item === button));
        setStatus();
      }); modes.append(button);
    }
    const actions = node("div", "routing-actions");
    const submit = node("button", "routing-submit", "Построить"); submit.type = "submit";
    submit.setAttribute("form", form.id);
    const cancel = node("button", "routing-cancel", "Отменить"); cancel.type = "button"; cancel.hidden = true;
    actions.append(submit, cancel); form.append(suggestions, searchMessage, results, modes);
    const status = node("p", "routing-status"); status.setAttribute("role", "status");
    const details = node("div", "routing-details");
    const attribution = node("div", "routing-attribution");
    form.append(details, parameters, status, actions);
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
      abort(); stopSearch(); setStatus();
      picking = key; opened = false; panel.hidden = true; chip.hidden = true;
      document.activeElement?.blur?.();
      pickerTitle.textContent = key === "from" ? "Начало маршрута" : "Конец маршрута";
      document.body.classList.add("is-picking-route");
      target.hidden = false; picker.hidden = false; positionTarget(); updateDraftMarkers();
      pickConfirm.focus({ preventScroll: true });
    }
    function finishPicking(confirm) {
      if (!picking) return;
      const key = picking;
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
      mapButtons[key].focus({ preventScroll: true });
    }
    function hidePicker() {
      picking = null; picker.hidden = true; target.hidden = true;
      document.body.classList.remove("is-picking-route");
    }
    pickConfirm.addEventListener("click", () => finishPicking(true));
    pickCancel.addEventListener("click", () => finishPicking(false));
    map.on("resize", positionTarget);

    function abort() {
      generation++; active?.abort(); active = null;
      submit.disabled = false; cancel.hidden = true;
    }
    function setStatus(message = "", type = "", key = null) {
      status.textContent = message;
      status.dataset.type = type;
      const anchor = key ? suggestions : actions;
      if (status.nextElementSibling !== anchor) form.insertBefore(status, anchor);
      const refresh = !!selectedRoute && !message;
      actions.hidden = refresh;
      if (refresh) {
        if (submit.parentNode !== headerActions) {
          submit.setAttribute("aria-label", "Обновить маршрут");
          submit.replaceChildren(icon("refresh"));
          headerActions.insertBefore(submit, fit);
        }
      } else {
        if (submit.parentNode !== actions) actions.prepend(submit);
        submit.removeAttribute("aria-label");
        submit.textContent = type === "pending" ? "Строим…" : type === "failure" ? "Повторить" : "Построить";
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
      const other = swapKey(key), coincident = samePoint(point, coordinates(placeFor(other)));
      const previous = coordinates(placeFor(key));
      const changed = !previous || previous.some((value, index) => value !== point[index]) || coincident;
      if (changed) abort();
      cancelPlaceName(key);
      if (key === "from") { fromPlace = place; useLocation = false; } else toPlace = place;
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
      const origin = fromPlace || (useLocation && routePoints && {
        name: "Моё место", longitude: routePoints[0][0], latitude: routePoints[0][1],
      });
      if (!origin || !toPlace) return;
      abort(); stopSearch(); cancelPlaceName("from"); cancelPlaceName("to");
      fromPlace = toPlace; toPlace = origin; useLocation = false;
      inputs.from.value = placeName(fromPlace); inputs.to.value = placeName(toPlace);
      clearResults(); setStatus();
    });

    let searchField = null, searchQuery = "", searchLoading = false, searchError = false, highlighted = -1;
    let remotePlaces = [], matches = [];
    function stopSearch() {
      searchField = null; searchQuery = ""; remotePlaces = []; matches = []; highlighted = -1;
      searchLoading = false; searchError = false; search.cancel();
      suggestions.replaceChildren(); searchMessage.textContent = "";
      for (const input of Object.values(inputs)) {
        input.setAttribute("aria-expanded", "false"); input.removeAttribute("aria-activedescendant");
      }
    }
    function selectSuggestion(place) {
      const key = searchField;
      if (!key || !setEndpoint(key, place)) return;
      const other = swapKey(key);
      stopSearch();
      if (!placeFor(other) && !(other === "from" && useLocation)) inputs[other].focus({ preventScroll: true });
      else submit.focus({ preventScroll: true });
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
      const remote = [];
      for (const place of remotePlaces) {
        const point = coordinates(place)?.join(",");
        if (!point || seen.has(point)) continue;
        seen.add(point);
        const name = placeName(place), address = place.display_name || "";
        const symbol = place.kind === "metro_station" ? "subway" : place.kind === "bus_stop" ? "bus" : "pin";
        remote.push({ place, icon: symbol, subtitle: address.startsWith(`${name}, `) ? address.slice(name.length + 2) : address === name ? "" : address });
      }
      const previous = matches[highlighted]?.place;
      const identity = place => place?.id || `${coordinates(place)?.join(",")}:${placeName(place)}`;
      matches = [...local, ...remote].slice(0, 7);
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
        button.addEventListener("click", () => selectSuggestion(match.place));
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
    const search = root.SloiSearch.create({ places: options.searchPlaces, providers: () => options.placeProviders || [],
      debounceMs: 130,
      contextKey: () => { const centre = map.getCenter(); return `${root.SloiOfflinePlacesRevision || ""}|${centre.lng.toFixed(2)},${centre.lat.toFixed(2)},${Math.round(map.getZoom())}`; },
      onResults(value) { remotePlaces = [...value.transport, ...value.places]; renderSuggestions(); },
      onLoading(loading) { searchLoading = loading; renderSearchMessage(); },
      onError(_error, provider) {
        if (provider === "places") { searchError = true; renderSearchMessage(); }
      },
    });
    for (const [key, input] of Object.entries(inputs)) {
      const hasPoint = () => placeFor(key) || key === "from" && useLocation;
      input.addEventListener("focus", () => {
        stopSearch(); searchField = key; searchQuery = hasPoint() ? "" : input.value.trim();
        search.input(searchQuery);
        if (hasPoint()) input.select();
        positionPanel();
      });
      input.addEventListener("blur", event => {
        if (!suggestions.contains(event.relatedTarget)) stopSearch();
        positionPanel();
      });
      input.addEventListener("input", () => {
        abort(); cancelPlaceName(key);
        if (key === "from") { fromPlace = null; useLocation = false; } else toPlace = null;
        clearResults(); setStatus();
        searchField = key; searchQuery = input.value.trim(); remotePlaces = []; highlighted = -1; searchError = false;
        search.input(searchQuery);
      });
      input.addEventListener("compositionstart", () => search.compositionStart());
      input.addEventListener("compositionend", () => {
        searchQuery = input.value.trim(); if (searchField === key) search.compositionEnd(searchQuery);
        else { search.compositionEnd(""); stopSearch(); }
      });
      input.addEventListener("keydown", event => {
        if (event.isComposing || searchField !== key) return;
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
        features.push({ type: "Feature", properties: { kind: "stop", name: stop.name, routeColor: legColor(leg),
          metro: leg.type === "subway" }, geometry: { type: "Point", coordinates: stop.coordinates } });
      }
      for (const [index, point] of [from, to].entries()) features.push({ type: "Feature", properties: { kind: "endpoint", number: index + 1 }, geometry: { type: "Point", coordinates: point } });
      return { type: "FeatureCollection", features };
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
      map.addSource(SOURCE, { type: "geojson", data: empty(), tolerance: 0 }); source = map.getSource(SOURCE);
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
      map.addLayer({ id: LAYERS[3], type: "circle", source: SOURCE, minzoom: 15, filter: ["==", ["get", "kind"], "stop"], paint: { "circle-color": "#ffffff", "circle-radius": 4, "circle-stroke-color": ["get", "routeColor"], "circle-stroke-width": 2 } }, beforePoints);
      // Reserve the footprint of the DOM badges in MapLibre's label collision index.
      map.addLayer({ id: LAYERS[4], type: "symbol", source: SOURCE, filter: ["==", ["get", "kind"], "endpoint"],
        layout: { "text-field": ["match", ["get", "number"], 1, "А", "Б"], "text-size": 13,
          "text-font": ["Noto Sans Bold"], "text-padding": 11, "text-allow-overlap": true,
          "text-ignore-placement": false, "text-pitch-alignment": "viewport", "text-rotation-alignment": "viewport" },
        paint: { "text-color": "#fff" } }, beforePoints);
      const metro = ["==", ["get", "metro"], true];
      const beforeVehicles = map.getLayer("transport-icons-anchor") ? "transport-icons-anchor" : LAYERS[3];
      map.addLayer({ id: LAYERS[5], type: "circle", source: SOURCE, minzoom: 8.75, maxzoom: 15, filter: metro,
        paint: { "circle-color": "#fff", "circle-radius": ["interpolate", ["linear"], ["zoom"], 9, 2.3, 14, 4],
          "circle-stroke-width": 2, "circle-stroke-color": ["get", "routeColor"], "circle-pitch-alignment": "viewport" } }, beforeVehicles);
      map.addLayer({ id: LAYERS[6], type: "symbol", source: SOURCE, minzoom: 9.5, maxzoom: 15, filter: metro,
        layout: { "text-field": ["get", "name"], "text-font": ["Noto Sans Bold"],
          "text-size": ["interpolate", ["linear"], ["zoom"], 9.5, 11, 13, 12.5], "text-padding": 3,
          "text-variable-anchor": ["right", "left", "bottom", "top"], "text-radial-offset": 1.6,
          "text-pitch-alignment": "viewport", "text-rotation-alignment": "viewport", "text-max-width": 10 },
        paint: stationPaint() }, beforeVehicles);
    }

    function showRoute(route, from, to, shouldFit) {
      const hadRoute = Boolean(selectedRoute);
      ensureSource(); source.setData(routeFeatures(route, from, to)); selectedRoute = route; routePoints = [from, to]; updateDraftMarkers();
      resume.replaceChildren(icon(legIcon({ mode: route.mode, type: "bus" })), node("span", "", `${route.local ? "≈ " : ""}${duration(route.duration)} · ${distance(route.distance)}`));
      resume.setAttribute("aria-label", `Открыть маршрут, ${duration(route.duration)}, ${distance(route.distance)}`);
      fit.hidden = false; panel.classList.add("has-route");
      chip.hidden = opened;
      attribution.replaceChildren();
      for (const item of route.attribution) { const link = node("a", "", item.title); link.href = item.url; link.target = "_blank"; link.rel = "noopener noreferrer"; attribution.append(link); }
      renderSteps(route);
      if (shouldFit) fitRoute(map, panel, route, from, to);
      if (!hadRoute) options.onRouteChange?.(true);
    }

    function renderRoutes(routes, from, to) {
      results.replaceChildren();
      routes.forEach((route, index) => {
        const button = node("button", "routing-option"); button.type = "button";
        button.setAttribute("aria-pressed", String(index === 0));
        const top = node("span", "routing-option-top"); top.append(node("strong", "", (route.local ? "≈ " : "") + duration(route.duration)));
        if (Number.isFinite(route.arrivalTime)) top.append(node("span", "routing-option-arrival", `К ${arrival.format(route.arrivalTime)}`));
        const meta = node("span", "routing-option-meta", [distance(route.distance),
          route.mode === "transit" ? transferLabel(route.transfers) : "", route.local ? "Офлайн" : ""].filter(Boolean).join(" · "));
        const legs = node("span", "routing-option-legs");
        legs.setAttribute("aria-label", route.legs.map(leg => leg.label).join(" → "));
        const summaryLegs = [];
        for (const leg of route.legs) {
          const previous = summaryLegs.at(-1);
          if (leg.mode === "walk" && previous?.mode === "walk") previous.duration += leg.duration;
          else summaryLegs.push({ ...leg });
        }
        summaryLegs.slice(0, 3).forEach((leg, legIndex) => {
          if (legIndex) legs.append(node("span", "routing-leg-separator", "›"));
          const badge = node("span", "routing-leg-badge");
          const badgeLabel = route.mode === "transit" && leg.mode === "walk" ? duration(leg.duration) : leg.routeNumber || leg.label;
          badge.append(icon(legIcon(leg)), node("span", "", badgeLabel));
          badge.style.setProperty("--route-color", legColor(leg));
          badge.setAttribute("aria-label", leg.label); legs.append(badge);
        });
        if (summaryLegs.length > 3) {
          const more = node("span", "routing-leg-more", `+${summaryLegs.length - 3}`);
          more.setAttribute("aria-label", `Ещё участков: ${summaryLegs.length - 3}`); legs.append(more);
        }
        button.append(top, meta, legs);
        button.addEventListener("click", () => {
          if (disposed || !opened || button.parentNode !== results) return;
          for (const row of results.querySelectorAll(".routing-option")) row.setAttribute("aria-pressed", String(row === button));
          showRoute(route, from, to, true);
        }); results.append(button);
      });
      results.scrollLeft = 0;
      form.scrollTop = 0;
      showRoute(routes[0], from, to, fitOnReady);
    }

    function clearFocusedStop() {
      stopMarker?.remove(); stopMarker = null;
      focusedStop?.setAttribute("aria-pressed", "false"); focusedStop = null;
    }

    function focusStop(stop, row, color) {
      if (disposed || !opened || !row.isConnected) return;
      const canvas = root.SloiMapCamera.syncCanvas(map), area = routeViewport(canvas, panel);
      if (!area) return;
      clearFocusedStop();
      focusedStop = row; row.setAttribute("aria-pressed", "true");
      const pin = node("div", "transport-route-stop-pin routing-stop-pin");
      pin.style.setProperty("--route-color", color); pin.setAttribute("aria-hidden", "true");
      stopMarker = new root.maplibregl.Marker({ element: pin }).setLngLat(stop.coordinates).addTo(map);
      map.easeTo({ center: stop.coordinates, zoom: Math.max(map.getZoom(), 16),
        offset: [(area.left + area.right - canvas.clientWidth) / 2, (area.top + area.bottom - canvas.clientHeight) / 2],
        duration: root.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 400 });
    }

    function stopList(leg) {
      const group = node("details", "routing-stop-list");
      group.append(node("summary", "", (leg.type === "subway" ? "Станции" : "Остановки") + " · " + leg.stops.length));
      const rows = node("div", "routing-stop-rows");
      const color = legColor(leg);
      group.append(rows);
      // Populate only the legs the user expands. Opening the itinerary alone
      // should not create hundreds of stop buttons for long journeys.
      const populate = () => {
        if (rows.childElementCount) return;
        const fragment = document.createDocumentFragment();
        for (const stop of leg.stops) {
          const row = node("button", "routing-stop", stop.name);
          row.type = "button"; row.setAttribute("aria-pressed", "false");
          row.addEventListener("click", () => focusStop(stop, row, color));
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

    function renderSteps(route) {
      clearFocusedStop();
      const expanded = details.querySelector(".routing-itinerary")?.open === true;
      details.replaceChildren();
      if (route.local) {
        const gaps = [];
        if (route.startGap >= 10) gaps.push("До начала пути " + distance(route.startGap));
        if (route.endGap >= 10) gaps.push("От конца пути до цели " + distance(route.endGap));
        if (gaps.length) details.append(node("div", "routing-local-note", gaps.join(" · ")));
        if (route.drawbridge) details.append(node("div", "routing-local-note", "На пути разводной мост. Уточните время разводки."));
      }
      if (route.mode !== "transit") return;
      const disclosure = node("details", "routing-itinerary"); disclosure.open = expanded;
      const summary = node("summary"); summary.append(icon("route"), node("span", "", "Поездка по шагам")); disclosure.append(summary);
      const list = node("ol", "routing-steps");
      for (const leg of route.legs) {
        const step = node("li"); step.style.setProperty("--route-color", legColor(leg));
        const copy = node("div", "routing-step-copy");
        copy.append(node("strong", "", leg.label));
        if (leg.stops.length > 1) copy.append(node("span", "", `${leg.stops[0].name} → ${leg.stops.at(-1).name}`));
        else if (leg.stops.length === 1) copy.append(node("span", "", leg.stops[0].name));
        else if (leg.distance > 0) copy.append(node("span", "", distance(leg.distance)));
        if (leg.mode === "transit" && leg.stops.length > 1) copy.append(stopList(leg));
        step.append(icon(legIcon(leg)), copy, node("span", "routing-step-time", duration(leg.duration)));
        list.append(step);
      }
      disclosure.append(list); details.append(disclosure);
      disclosure.addEventListener("toggle", () => {
        if (!disclosure.open && focusedStop && disclosure.contains(focusedStop)) clearFocusedStop();
      });
      summary.addEventListener("click", () => {
        // The disclosure controller changes height in the document click
        // handler. Reveal the first two steps once expansion has settled.
        root.requestAnimationFrame(async () => {
          if (!disclosure.open || disclosure.dataset.disclosureMotion === "closing") return;
          try { await Promise.all(disclosure.getAnimations().map(animation => animation.finished)); }
          catch (_) { return; }
          if (!opened || !disclosure.isConnected || !disclosure.open) return;
          const step = list.children[Math.min(1, list.children.length - 1)];
          const cutOff = (step?.getBoundingClientRect().bottom || 0) - form.getBoundingClientRect().bottom;
          if (cutOff > 0) form.scrollBy({ top: cutOff + 4, behavior: "instant" });
        });
      });
    }

    function clearResults() {
      clearFocusedStop();
      const hadRoute = Boolean(selectedRoute);
      results.replaceChildren(); details.replaceChildren(); attribution.replaceChildren();
      selectedRoute = null; routePoints = null; chip.hidden = true; fit.hidden = true; panel.classList.remove("has-route");
      if (source && map.getSource(SOURCE) === source) source.setData(empty());
      updateDraftMarkers();
      if (hadRoute) options.onRouteChange?.(false);
    }

    form.addEventListener("submit", async event => {
      event.preventDefault(); if (active) return;
      abort(); stopSearch();
      const destination = coordinates(toPlace);
      if (!destination) {
        setStatus("Выберите, куда ехать: из поиска или на карте.", "invalid", "to"); inputs.to.focus(); return;
      }
      if (!useLocation && !coordinates(fromPlace)) {
        setStatus("Укажите начало маршрута из поиска, с карты или по GPS.", "invalid", "from"); inputs.from.focus(); return;
      }
      const chosenTypes = [...transportChoices].filter(([, input]) => input.checked).map(([type]) => type);
      if (mode === "transit" && !chosenTypes.length) {
        setStatus("Выберите хотя бы один вид транспорта", "invalid"); parameters.open = true;
        transportChoices.get("bus").focus(); return;
      }
      if (Object.values(inputs).includes(document.activeElement)) document.activeElement.blur();
      // A new route takes ownership of the camera until the user moves the map.
      const request = active = new AbortController(), current = generation;
      fitOnReady = true;
      fitCamera = cameraPosition();
      const requestMode = mode, preferences = { directOnly: mode === "transit" && directOnly.checked };
      if (mode === "transit") {
        refreshDeparture();
        preferences.transportTypes = chosenTypes;
        if (departure.value) preferences.departureTime = departure.value;
      }
      submit.disabled = true; cancel.hidden = false; setStatus(useLocation ? "Определяем местоположение…" : "Строю маршрут…", "pending");
      let locating = useLocation;
      try {
        let origin = coordinates(fromPlace);
        if (useLocation) {
          const position = await options.getCurrentPosition();
          if (request.signal.aborted || current !== generation) return;
          origin = coordinates(position?.coords ? [position.coords.longitude, position.coords.latitude] : position);
          if (!origin) throw new Error("Не удалось определить местоположение");
        }
        locating = false;
        if (samePoint(origin, destination)) {
          setStatus("Начало и конец совпадают. Выберите другую точку.", "invalid", useLocation ? "from" : "to");
          return;
        }
        setStatus("Строю маршрут…", "pending");
        const routes = await root.SloiRouting.plan({ from: origin, to: destination, mode: requestMode, preferences, signal: request.signal });
        if (disposed || !opened || request.signal.aborted || current !== generation) return;
        active = null; renderRoutes(routes, origin, destination); setStatus();
      } catch (error) {
        if (current === generation && !request.signal.aborted) {
          const message = error?.message || "Не удалось построить маршрут";
          if (locating) {
            setStatus(`${message.replace(/[.!?]+$/, "")}. Можно выбрать начало на карте.`, "failure", "from");
          } else {
            setStatus(message, "failure");
          }
        }
      } finally {
        if (current === generation) { active = null; submit.disabled = false; cancel.hidden = true; }
      }
    });
    cancel.addEventListener("click", () => { abort(); setStatus(); submit.focus({ preventScroll: true }); });

    function closePanel() {
      if (!opened && !picking) return;
      clearFocusedStop();
      const wasPending = Boolean(active);
      abort(); cancelPlaceName("from"); cancelPlaceName("to"); stopSearch(); hidePicker(); opened = false; panel.hidden = true; positionPanel();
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
      focus?.focus({ preventScroll: true });
    }
    function open() {
      if (disposed || opened || picking) return;
      const destination = destinationFromMap();
      if (destination.place && destination.key !== externalDestinationKey) setEndpoint("to", destination.place);
      externalDestinationKey = destination.key;
      openPanel(selectedRoute ? title : toPlace ? submit : inputs.to);
    }
    function openForPlace(place, key = "to") {
      if (disposed || !Object.hasOwn(inputs, key) || !setEndpoint(key, place)) return false;
      externalDestinationKey = destinationFromMap().key;
      form.scrollTop = 0;
      openPanel(title);
      return true;
    }
    function clear() {
      abort(); clearResults(); setStatus();
    }
    function keydown(event) {
      if (!opened && !picking) return;
      if (event.key === "Escape" && !event.isComposing) { event.preventDefault(); event.stopImmediatePropagation(); back(); }
    }
    function back() {
      if (picking) { finishPicking(false); return true; }
      if (!opened) return false;
      if (searchField && document.activeElement === inputs[searchField]) title.focus({ preventScroll: true });
      else closePanel();
      return true;
    }
    close.addEventListener("click", closePanel);
    resume.addEventListener("click", () => { if (!disposed && !opened && !picking) openPanel(title); });
    clearButton.addEventListener("click", clear);
    document.addEventListener("keydown", keydown, true);
    const manualMove = () => { if (active) fitOnReady = false; };
    function cameraMoved(event) {
      // A keyboard or orientation resize emits a move event even when the
      // camera is unchanged. Preserve fitting when only the canvas size moved.
      if (!active || !fitOnReady) return;
      const current = cameraPosition();
      if (event.sloiRouteFit) fitCamera = current;
      else if (current.some((value, index) => Math.abs(value - fitCamera[index]) > 1e-8)) manualMove();
    }
    map.on("move", cameraMoved);
    const canvas = map.getCanvas();
    canvas.addEventListener("pointerdown", manualMove, { passive: true });
    canvas.addEventListener("wheel", manualMove, { passive: true });
    function dispose(mapRemoved = false) {
      if (disposed) return;
      closePanel(); disposed = true; abort(); search.dispose();
      cancelPlaceName("from"); cancelPlaceName("to");
      for (const marker of draftMarkers.values()) marker.remove(); draftMarkers.clear();
      if (!mapRemoved) {
        for (const id of [...LAYERS].reverse()) if (map.getLayer(id)?.source === SOURCE) map.removeLayer(id);
        if (source && map.getSource(SOURCE) === source) map.removeSource(SOURCE);
      }
      document.removeEventListener("keydown", keydown, true); map.off("remove", onRemove);
      map.off("move", cameraMoved); map.off("resize", positionTarget);
      canvas.removeEventListener("pointerdown", manualMove); canvas.removeEventListener("wheel", manualMove);
      viewport?.removeEventListener("resize", positionPanel); viewport?.removeEventListener("scroll", positionPanel);
      panel.remove(); chip.remove(); picker.remove(); target.remove();
      if (selectedRoute) { selectedRoute = null; options.onRouteChange?.(false); }
    }
    const onRemove = () => dispose(true); map.on("remove", onRemove);
    function invalidateSearchData() {
      if (!opened || !searchField) return;
      remotePlaces = []; searchError = false; search.input(searchQuery);
    }
    const isOpen = () => opened || picking !== null;
    const isActive = () => isOpen() || selectedRoute !== null;
    return Object.freeze({ open, openForPlace, isOpen, isActive, isPicking: () => picking !== null, back, close: closePanel, clear, dispose, invalidateSearchData, updateTheme });
  }
  root.SloiRoutingUI = Object.freeze({ install, duration, distance });
})(typeof window !== "undefined" ? window : globalThis);
