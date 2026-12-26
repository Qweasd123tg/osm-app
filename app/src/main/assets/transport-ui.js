(function (root) {
  "use strict";
  const TYPES = Object.freeze({ bus: "Автобус", tram: "Трамвай", trolley: "Троллейбус" });
  const COLORS = ["#3974d5", "#bb4853", "#168a85", "#8253b0", "#b76c18"];
  function node(tag, className, text) {
    const element = document.createElement(tag);
    if (className) element.className = className;
    if (text !== undefined) element.textContent = text;
    return element;
  }
  function button(className, text, action) {
    const element = node("button", className, text); element.type = "button";
    if (text === "×" && root.SloiIcons) element.replaceChildren(root.SloiIcons.create("close"));
    if (action) element.addEventListener("click", action);
    return element;
  }
  function icon(type) {
    return root.SloiTransportSymbols.create(type) || root.SloiTransportSymbols.create("bus");
  }
  function grip(panel, dismiss, enabled, onDrag) {
    if (!root.SloiSheetMotion) return;
    const handle = node("div", "transport-grip");
    handle.setAttribute("aria-hidden", "true");
    // This strip only drags the sheet. A native fling here can consume
    // the first tap on the map controls immediately after dismissal.
    handle.addEventListener("touchstart", event => {
      if (event.cancelable) event.preventDefault();
    }, { passive: false });
    panel.prepend(handle);
    root.SloiSheetMotion.bind(panel, [handle], dismiss, enabled, onDrag);
  }
  function routeChip(route) {
    const chip = node("span", "transport-route-chip");
    chip.style.setProperty("--route-color", route.color);
    chip.setAttribute("aria-label", `${TYPES[route.type] || "Маршрут"} ${route.number}`);
    chip.append(icon(route.type), node("strong", "", route.number)); return chip;
  }
  function routePreview(routes) {
    const preview = node("span", "transport-route-preview");
    for (const route of routes) preview.append(routeChip(route));
    return preview;
  }

  function mapSpace(map, panel) {
    const camera = root.SloiMapCamera;
    if (!camera?.panelViewport) {
      const height = panel.getBoundingClientRect().height;
      return { padding: { top: 80, bottom: height + 24, left: 32, right: 32 }, offset: [0, -height / 2] };
    }
    const canvas = camera.syncCanvas(map), area = camera.panelViewport(canvas, panel);
    if (!area) return null;
    return {
      padding: { left: area.left, top: area.top, right: canvas.clientWidth - area.right, bottom: canvas.clientHeight - area.bottom },
      offset: [(area.left + area.right - canvas.clientWidth) / 2, (area.top + area.bottom - canvas.clientHeight) / 2],
    };
  }
  function fitMapBounds(map, panel, bounds, maxZoom, duration = 450, layer = "spb-bus") {
    const area = mapSpace(map, panel);
    if (!area) return;
    const options = { padding: area.padding, maxZoom, duration, eventData: { sloiOverview: layer } };
    if (root.SloiMapCamera?.fitBounds) root.SloiMapCamera.fitBounds(map, bounds, options);
    else map.fitBounds(bounds, { ...options, bearing: map.getBearing(), pitch: map.getPitch() });
  }
  function centerAt(map, panel, coordinates, duration = 400) {
    const area = mapSpace(map, panel);
    if (!area) return;
    map.easeTo({ center: coordinates, zoom: Math.max(map.getZoom(), 16.25), offset: area.offset,
      duration: root.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : duration });
  }

  function chevron() {
    const symbol = root.SloiRouteSymbols?.create("expand", "transport-route-chevron");
    if (symbol) return symbol;
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("aria-hidden", "true");
    const path = document.createElementNS(svg.namespaceURI, "path");
    path.setAttribute("d", "m7 10 5 5 5-5");
    path.setAttribute("fill", "none");
    path.setAttribute("stroke", "currentColor");
    path.setAttribute("stroke-width", "2");
    path.setAttribute("stroke-linecap", "round");
    path.setAttribute("stroke-linejoin", "round");
    svg.append(path);
    return svg;
  }

  function createRoutePanel(options, closeWorkspace) {
    const { map, host, presets } = options;
    let session = null;
    const panel = node("section", "transport-route-panel");
    panel.id = "transport-route-panel";
    panel.hidden = true;
    panel.setAttribute("aria-labelledby", "transport-route-title");
    const header = node("header", "transport-route-header");
    const summary = button("transport-route-summary", undefined, () => setCollapsed(!session.collapsed));
    summary.dataset.routeSummary = "";
    summary.setAttribute("aria-controls", "transport-route-body");
    const badge = node("span", "transport-route-badge");
    const title = node("span", "transport-route-title");
    title.id = "transport-route-title";
    const text = node("span", "transport-route-heading");
    const detail = node("span", "transport-route-destination");
    const saved = node("span", "transport-route-saved");
    text.append(title, detail, saved);
    summary.append(badge, text, chevron());
    const exit = button("transport-route-exit", "×", () => closeRoute());
    const closeSymbol = root.SloiRouteSymbols?.create("close", "transport-route-action-icon");
    if (closeSymbol) exit.replaceChildren(closeSymbol);
    exit.dataset.routeClose = "";
    exit.setAttribute("aria-label", "Убрать маршрут");
    header.append(summary, exit);
    const body = node("div", "transport-route-body");
    body.id = "transport-route-body";
    const directions = node("div", "transport-route-directions");
    directions.setAttribute("role", "group");
    directions.setAttribute("aria-label", "Направление маршрута");
    const stops = node("ol", "transport-route-stops");
    stops.setAttribute("aria-label", "Остановки по порядку");
    const feedback = node("div", "transport-route-feedback");
    feedback.setAttribute("role", "status");
    body.append(directions, stops, feedback);
    panel.append(header, body);
    grip(panel, () => setCollapsed(true), () => session && !session.collapsed, holdCamera);
    document.body.append(panel);

    function terminal(direction) {
      const name = direction?.stops.at(-1)?.name || "";
      return root.SloiStopRoutes.terminalName(name);
    }

    function updateHeader(current) {
      const route = current.route || current.selection;
      if (badge.dataset.type !== route.type) {
        badge.replaceChildren(root.SloiRouteSymbols?.create(route.type, "transport-route-type-icon") || icon(route.type));
        badge.dataset.type = route.type;
      }
      title.textContent = `${TYPES[route.type]} ${route.number}`;
      detail.textContent = current.route?.circular ? "Кольцевой маршрут"
        : current.route?.directions.length === 1 ? terminal(current.direction) : "";
      detail.hidden = !detail.textContent;
      saved.hidden = !route.savedAt;
      saved.textContent = route.savedAt ? root.SloiBundledModules.savedLabel(route.savedAt) : "";
      panel.style.setProperty("--route-color", current.route?.color || root.SloiLiveTransport.types[route.type].color);
    }

    function updateSummaryLabel() {
      const action = session?.collapsed ? "Развернуть" : "Свернуть";
      summary.setAttribute("aria-label", `${action}: ${title.textContent}${saved.hidden ? "" : ", " + saved.textContent}`);
    }

    let resizeAnimation;
    function holdCamera() {
      if (!session) return;
      session.fit = null;
      root.cancelAnimationFrame(reflowFrame);
      if (session.camera && map.isMoving()) map.stop();
    }
    function setCollapsed(collapsed) {
      if (!session) return;
      // Read the visible header before the grip releases its drag offset.
      // Only resize the card. A real viewport resize can still refit the line.
      if (session.collapsed != null && session.collapsed !== collapsed) holdCamera();
      const animate = session.collapsed != null && session.collapsed !== collapsed
        && !root.matchMedia("(prefers-reduced-motion: reduce)").matches;
      const previousTop = animate ? panel.getBoundingClientRect().top : 0;
      resizeAnimation?.cancel();
      if (!session.collapsed && collapsed) rememberScroll(session);
      session.collapsed = collapsed;
      panel.classList.toggle("is-collapsed", collapsed);
      body.hidden = collapsed;
      if (!collapsed) restoreScroll(session);
      summary.setAttribute("aria-expanded", String(!collapsed));
      updateSummaryLabel();
      summary.focus({ preventScroll: true });
      if (animate) {
        const shift = previousTop - panel.offsetTop;
        const inset = Math.max(0, Math.min(shift, panel.offsetHeight - header.offsetHeight));
        const shape = getComputedStyle(panel).borderRadius;
        resizeAnimation = panel.animate([
          { translate: "0 " + shift + "px", clipPath: "inset(0 0 " + inset + "px round " + shape + ")" },
          { translate: "0 0", clipPath: "inset(0 round " + shape + ")" },
        ], { duration: 200, easing: "cubic-bezier(.18,.82,.22,1)" });
      }
    }

    function focusStop(stop, row) {
      if (!session) return;
      session.fit = null;
      session.stopMarker?.remove();
      if (root.maplibregl?.Marker) {
        const pin = node("div", "transport-route-stop-pin has-symbol");
        pin.style.setProperty("--route-color", session.route.color);
        pin.style.color = root.SloiVehicleMarkers?.foreground?.(session.route.color) || "#fff";
        pin.append(icon(session.route.type));
        pin.setAttribute("aria-hidden", "true");
        session.stopMarker = new root.maplibregl.Marker({ element: pin }).setLngLat(stop.coordinates).addTo(map);
      }
      session.camera = null;
      if (options.onRouteStop) options.onRouteStop(stop);
      else {
        session.camera = { stop: stop.coordinates };
        centerAt(map, panel, stop.coordinates);
      }
      stops.querySelector('[aria-pressed="true"]')?.setAttribute("aria-pressed", "false");
      row.setAttribute("aria-pressed", "true");
    }

    function rememberScroll(current) {
      if (current.rendered && !current.collapsed) current.scroll.set(current.rendered, stops.scrollTop);
    }

    function restoreScroll(current) {
      if (!current.rendered || current.collapsed) return;
      const previous = current.scroll.get(current.rendered);
      const boarding = stops.querySelector(".is-boarding");
      if (previous !== undefined || !boarding) stops.scrollTop = previous ?? 0;
      else {
        const row = boarding.getBoundingClientRect(), list = stops.getBoundingClientRect();
        stops.scrollTop += row.top - list.top + (row.height - list.height) / 2;
      }
    }

    function render(current) {
      rememberScroll(current);
      const switched = current.rendered && current.rendered !== current.direction;
      const focused = document.activeElement?.dataset.routeDirection;
      updateHeader(current);
      updateSummaryLabel();
      directions.replaceChildren();
      directions.hidden = !(current.route?.directions.length > 1);
      if (!directions.hidden) {
        for (const direction of current.route.directions) {
          const buttonText = direction.id === 1 ? "Туда" : "Обратно";
          const control = button("transport-route-direction", undefined, () => {
            if (session !== current || current.direction === direction) return;
            current.camera = null;
            current.fit = () => true;
            current.stopMarker?.remove();
            current.stopMarker = null;
            showDirection(current, direction);
          });
          control.dataset.routeDirection = direction.id;
          control.setAttribute("aria-pressed", String(current.direction === direction));
          const check = root.SloiRouteSymbols?.create("check", "transport-route-direction-icon");
          control.append(node("strong", "", buttonText));
          if (check) control.append(check);
          control.append(node("span", "", terminal(direction)));
          directions.append(control);
        }
      }
      stops.replaceChildren();
      stops.hidden = !current.direction?.stops.length;
      const boarding = current.selection.stopId && current.direction?.stops.find(stop => stop.id === String(current.selection.stopId));
      for (const stop of current.direction?.stops || []) {
        const item = node("li", "");
        const row = button("transport-route-stop", undefined, () => focusStop(stop, row));
        row.dataset.routeStop = stop.id;
        if (stop === boarding) {
          row.classList.add("is-boarding");
          row.setAttribute("aria-label", `${stop.name}, остановка посадки`);
        }
        row.setAttribute("aria-pressed", "false");
        row.append(node("span", "transport-route-stop-dot"), node("span", "", root.SloiStopRoutes.displayName(stop.name)));
        item.append(row);
        stops.append(item);
      }
      current.rendered = current.direction;
      restoreScroll(current);
      if (switched && !root.matchMedia("(prefers-reduced-motion: reduce)").matches) {
        stops.animate([{ opacity: .45, translate: current.direction.id === 1 ? "-12px" : "12px" }, { opacity: 1, translate: "0" }],
          { duration: 180, easing: "ease-out" });
      }
      feedback.replaceChildren();
      feedback.hidden = !current.error && (current.direction || !current.loading);
      if (!feedback.hidden) {
        feedback.append(node("span", current.error ? "is-error" : "", current.error || "Загрузка маршрута…"));
        if (current.error) {
          const retry = button("transport-edit-link", "Повторить", () => {
            if (current.direction) showDirection(current, current.direction);
            else openRoute(current.selection, current.returnTo);
          });
          retry.dataset.routeRetry = "";
          feedback.append(retry);
        }
      }
      if (focused) directions.querySelector(`[data-route-direction="${focused}"]`)?.focus({ preventScroll: true });
    }

    let endpoints = [];
    function clearEndpoints() {
      map.off("move", refreshEndpoints);
      for (const { marker } of endpoints) marker.remove();
      endpoints = [];
    }
    function refreshEndpoints() {
      if (!endpoints.length) return;
      const visible = map.getZoom() < 15 && options.distances?.visible("spb-bus") !== false;
      endpoints[0].element.hidden = !visible;
      if (endpoints.length === 2) {
        const [a, b] = endpoints.map(point => map.project(point.coordinates));
        endpoints[1].element.hidden = !visible || Math.hypot(a.x - b.x, a.y - b.y) < 26;
      }
    }
    const releaseRange = options.distances?.subscribe("spb-bus", refreshEndpoints);
    function showEndpoints(current) {
      if (!root.maplibregl?.Marker) return;
      const list = current.direction.stops;
      if (list.length < 2) return;
      const first = list[0], last = list.at(-1);
      const loop = current.route.circular || (first.id && first.id === last.id);
      for (const stop of loop ? [first] : [first, last]) {
        const end = stop === last;
        const element = node("div", "transport-route-endpoint" + (end ? " is-end" : ""));
        element.setAttribute("aria-label", `${loop ? "Кольцевой маршрут" : end ? "Конец" : "Начало"}: ${stop.name}`);
        element.style.setProperty("--route-color", current.route.color);
        const marker = new root.maplibregl.Marker({ element }).setLngLat(stop.coordinates).addTo(map);
        endpoints.push({ marker, element, coordinates: stop.coordinates });
      }
      refreshEndpoints();
      map.on("move", refreshEndpoints);
    }

    async function showDirection(current, direction) {
      const request = {};
      clearEndpoints();
      current.directionRequest = request;
      current.direction = direction;
      current.error = "";
      render(current);
      const { id, number, type, color } = current.route;
      try {
        const snapshot = await host.setPreview("spb-bus", { enabled: true, settings: {
          route: number, routeId: id, transportType: type, direction: direction.id, stops: true, color,
        } });
        if (session !== current || current.directionRequest !== request) return false;
        if (snapshot.status === "error") throw new Error(snapshot.error || "Не удалось показать маршрут");
        if (type !== "bus") showEndpoints(current);
        if (!panel.inert && snapshot.bounds && current.fit?.()) {
          current.camera = { bounds: snapshot.bounds };
          updateHeight();
          fitMapBounds(map, panel, snapshot.bounds, 16);
        }
        current.fit = null;
        return true;
      } catch (error) {
        if (session === current && current.directionRequest === request) {
          current.error = error.message || "Не удалось показать маршрут";
          render(current);
        }
        return false;
      }
    }

    async function openRoute(selection, returnTo) {
      const type = selection?.type === "trolleybus" ? "trolley" : selection?.type;
      if (!Object.hasOwn(TYPES, type) || !selection?.id || !String(selection.number ?? "").trim()) return false;
      selection = { ...selection, type, number: String(selection.number).trim(), id: String(selection.id) };
      const opener = session?.opener || document.activeElement;
      session?.controller.abort();
      session?.stopMarker?.remove();
      clearEndpoints();
      root.SloiBundledModules.releaseRoute();
      closeWorkspace(false);
      const current = { selection, opener, returnTo, scroll: new Map(), controller: new AbortController(), loading: true };
      session = current;
      const fit = options.onOpenRoute?.(selection);
      if (session !== current) return false;
      current.fit = typeof fit === "function" ? fit : () => true;
      panel.hidden = false;
      document.body.classList.add("has-transport-route");
      render(current);
      setCollapsed(false);
      try {
        await Promise.all(["spb-bus", "spb-live"].map(id => host.setPreview(id, { enabled: false })));
        if (session !== current) return false;
        const route = await root.SloiBundledModules.loadRoute(selection, { signal: current.controller.signal });
        if (session !== current) return false;
        current.loading = false;
        current.route = route;
        const atStop = selection.stopId ? route.directions.filter(({ stops }) => stops.some(stop => stop.id === String(selection.stopId))) : [];
        const candidates = atStop.length ? atStop : route.directions;
        const direction = candidates.find(item => item.id === Number(selection.direction)) || candidates[0];
        const presetColor = presets.list().find(preset => preset.id === presets.activeId())?.routes.find(item => item.type === type
          && root.SloiBundledModules.normalizeRouteNumber(item.number) === root.SloiBundledModules.normalizeRouteNumber(route.number))?.color;
        if (presetColor) route.color = presetColor;
        updateLivePreview();
        return await showDirection(current, direction);
      } catch (error) {
        if (session === current) {
          current.loading = false;
          current.error = error.message || "Маршрут недоступен";
          render(current);
        }
        return false;
      }
    }

    function updateLivePreview() {
      const route = session?.route;
      if (!route) return;
      const { id, type, number, color } = route;
      const preview = root.navigator?.onLine === false ? { enabled: false } : {
        enabled: true, settings: { route: "", previewRouteId: id, routes: JSON.stringify([{ type, number, color }]) },
      };
      host.setPreview("spb-live", preview).catch(error => console.debug("Live route preview failed", error));
    }

    function closeRoute(restoreFocus = true) {
      if (!session) return false;
      resizeAnimation?.cancel();
      const { controller, opener, stopMarker } = session;
      session = null;
      controller.abort();
      stopMarker?.remove();
      clearEndpoints();
      root.SloiBundledModules.releaseRoute();
      panel.hidden = true;
      document.body.classList.remove("has-transport-route");
      for (const id of ["spb-bus", "spb-live"]) host.setPreview(id, null).catch(error => console.debug("Route preview reset", error));
      if (restoreFocus) {
        const target = opener?.isConnected && opener.tabIndex >= 0 && !opener.closest(".sheet, .settings-page, [hidden]")
          ? opener : document.getElementById("transport-open");
        target?.focus({ preventScroll: true });
      }
      return true;
    }

    function manualMove() {
      if (!session) return;
      session.fit = null;
      session.camera = null;
    }
    function onCameraMove(event) {
      if (event.originalEvent && event.originalEvent.type !== "resize") manualMove();
    }
    let reflowFrame = 0;
    function resizeRoute() {
      root.cancelAnimationFrame(reflowFrame);
      if (!session?.camera || panel.inert) return;
      const owner = session.camera;
      reflowFrame = root.requestAnimationFrame(() => {
        if (session?.camera !== owner || panel.inert) return;
        updateHeight();
        if (owner.stop) centerAt(map, panel, owner.stop, 0);
        else fitMapBounds(map, panel, owner.bounds, 16, 0);
      });
    }
    const dock = document.querySelector(".topbar");
    function updateHeight() {
      document.body.style.setProperty("--transport-route-height", `${panel.offsetHeight}px`);
      if (dock) document.body.style.setProperty("--transport-dock-height", `${dock.offsetHeight}px`);
    }
    const observer = new ResizeObserver(updateHeight);
    observer.observe(panel);
    if (dock) observer.observe(dock);
    updateHeight();
    map.on("movestart", onCameraMove);
    map.on("resize", resizeRoute);
    const canvas = map.getCanvas?.();
    canvas?.addEventListener("pointerdown", manualMove, { passive: true });
    canvas?.addEventListener("wheel", manualMove, { passive: true });
    root.addEventListener("offline", updateLivePreview);
    root.addEventListener("online", updateLivePreview);
    return {
      openRoute, closeRoute, isOpen: () => Boolean(session),
      pauseCamera() { holdCamera(); manualMove(); },
      back() {
        if (!session) return false;
        if (!session.collapsed) setCollapsed(true);
        else {
          const resume = session.returnTo;
          closeRoute(!resume);
          resume?.();
        }
        return true;
      },
      dispose() {
        closeRoute(false);
        releaseRange?.();
        observer.disconnect();
        map.off("movestart", onCameraMove);
        map.off("resize", resizeRoute); root.cancelAnimationFrame(reflowFrame);
        canvas?.removeEventListener("pointerdown", manualMove);
        canvas?.removeEventListener("wheel", manualMove);
        root.removeEventListener("offline", updateLivePreview);
        root.removeEventListener("online", updateLivePreview);
        document.body.style.removeProperty("--transport-route-height");
        document.body.style.removeProperty("--transport-dock-height");
        panel.remove();
      },
    };
  }

  function install(options) {
    if (!options?.map || !options.host || !options.presets) throw new Error("Транспорт недоступен");
    const { map, host, presets, editor } = options;
    let opened = false, disposed = false, tab = "presets", opener = null, pending = false, operation = 0;
    let catalog = null, catalogRequest = null, catalogError = "", selectedLine = "";
    let metroPending = false, metroOperation = 0;
    let editorMode = "list", editingId = null, editorStatus = null, editorEpoch = 0;
    const panel = node("section", "transport-panel"); panel.id = "transport-panel"; panel.hidden = true;
    panel.setAttribute("role", "region"); panel.setAttribute("aria-labelledby", "transport-title");
    const header = node("header", "transport-header");
    const title = node("h2", "", "Транспорт"); title.id = "transport-title";
    const closeButton = button("transport-close", "×", () => close()); closeButton.setAttribute("aria-label", "Закрыть транспорт");
    const hideLiveButton = button("transport-filter", "Скрыть", hideLive);
    hideLiveButton.dataset.transportHide = "";
    hideLiveButton.setAttribute("aria-label", "Скрыть наземный транспорт");
    hideLiveButton.hidden = true;
    const hideMetroButton = button("transport-filter", "Скрыть", hideMetro);
    hideMetroButton.setAttribute("aria-label", "Скрыть метро");
    hideMetroButton.hidden = true;
    header.append(title, hideLiveButton, hideMetroButton, closeButton);
    const tabs = node("nav", "transport-tabs"); tabs.setAttribute("aria-label", "Разделы транспорта");
    const tabButtons = new Map();
    for (const [id, label] of [["presets", "Наборы"], ["metro", "Метро"]]) {
      const control = button("", label, () => setTab(id)); control.dataset.transportTab = id;
      control.prepend(icon(id === "metro" ? "metro-plain" : "bus"));
      control.setAttribute("aria-controls", `transport-${id}`); tabButtons.set(id, control); tabs.append(control);
    }
    const content = node("div", "transport-content");
    const presetContent = node("div", "transport-presets"); presetContent.id = "transport-presets";
    const metroContent = node("div", "transport-metro"); metroContent.id = "transport-metro";
    content.append(presetContent, metroContent);
    const status = node("p", "transport-status"); status.setAttribute("role", "status"); status.hidden = true;
    panel.append(tabs, header, content, status);
    grip(panel, () => {
      panel.dataset.swiped = "";
      // Start the exit from the final finger position, even on a fast flick.
      void getComputedStyle(panel).translate;
      close();
    }, () => opened);
    document.body.append(panel);
    const routePanel = createRoutePanel(options, closeWorkspace);

    let journeyActive = false;
    function showJourneyVehicles(journeys) {
      if (disposed) return;
      // Opening a line transfers ownership of the preview to its own panel.
      if (routePanel.isOpen()) { journeyActive = false; return; }
      const colors = journeys.length && presets.list().find(item => item.id === presets.activeId())?.routes;
      const preview = journeys.length ? root.SloiLiveTransport?.journeyPreview(journeys, colors) : null;
      if (!preview && !journeyActive) return;
      journeyActive = !!preview;
      host.setPreview("spb-live", preview || null).catch(error => console.debug("Journey vehicles unavailable", error));
    }

    function snapshot(id) { try { return host.get(id); } catch (_) { return null; } }
    function message(value, error = false) {
      status.textContent = value || ""; status.hidden = !value; status.classList.toggle("is-error", error);
    }
    function updateHeader() {
      hideLiveButton.hidden = tab !== "presets" || (!pending && !journeyActive && !snapshot("spb-live")?.enabled);
      hideMetroButton.hidden = tab !== "metro" || (!metroPending && !snapshot("spb-metro")?.enabled);
    }
    function moduleMessage() {
      updateHeader();
      if (tab === "metro" ? metroPending : pending) return;
      const current = snapshot(tab === "metro" ? "spb-metro" : "spb-live");
      if (current?.error) message(current.error, true);
      else if (current?.warning) message(current.warning);
      else if (current?.status === "loading") message("Загрузка…");
      else if (tab === "presets" && !journeyActive && current?.enabled
        && !(options.distances?.visible("spb-live") ?? map.getZoom() >= 12)) message("Приблизьте карту, чтобы увидеть транспорт");
      else message("");
    }
    async function choosePreset(id) {
      showJourneyVehicles([]);
      const current = ++operation; pending = true; message("Загрузка…"); renderPresets();
      try { await presets.select(id); if (current !== operation || disposed) return; }
      catch (error) { if (current === operation && !disposed) message(error.message || "Не удалось показать набор", true); }
      finally { if (current === operation && !disposed) { pending = false; renderPresets(); if (!status.classList.contains("is-error")) moduleMessage(); } }
    }
    function hideLive() {
      ++operation; pending = false; presets.cancelPending?.(); host.disable("spb-live"); message(""); renderPresets();
      showJourneyVehicles([]);
    }
    function renderPresets() {
      if (disposed) return;
      const live = snapshot("spb-live"), activeId = presets.activeId();
      const actions = node("div", "transport-live-actions");
      const all = button("transport-filter", "Все маршруты", () => choosePreset(null));
      all.dataset.transportAll = ""; all.setAttribute("aria-pressed", String(live?.enabled && activeId === null && !live.settings.route && !live.settings.routes)); all.disabled = pending;
      updateHeader();
      const saved = presets.list();
      const edit = button("transport-filter transport-edit-link", saved.length ? "Изменить наборы" : "Создать набор", () => {
        close(false);
        options.onEditPresets?.(!saved.length);
      });
      edit.dataset.transportEdit = "";
      if (root.SloiIcons) {
        all.prepend(root.SloiIcons.create("route"));
        edit.prepend(root.SloiIcons.create(saved.length ? "edit" : "add"));
      }
      actions.append(all, edit);
      const list = node("div", "transport-preset-list"); list.setAttribute("role", "group"); list.setAttribute("aria-label", "Наборы маршрутов");
      for (const preset of saved) {
        const control = button("transport-preset", undefined, () => choosePreset(preset.id)); control.dataset.transportPreset = preset.id;
        control.setAttribute("aria-pressed", String(live?.enabled && activeId === preset.id)); control.disabled = pending;
        control.append(node("strong", "transport-preset-name", preset.name), routePreview(preset.routes)); list.append(control);
      }
      presetContent.replaceChildren();
      if (options.onSearch) {
        const search = button("transport-search", "Номер маршрута или остановка", options.onSearch);
        search.prepend(root.SloiIcons.create("search"));
        presetContent.append(search);
      }
      presetContent.append(actions);
      if (options.vehicleWatch) presetContent.prepend(options.vehicleWatch.status);
      if (saved.length) presetContent.append(list);
      const recent = options.recentRoutes?.();
      if (recent?.length) {
        const rail = node("div", "transport-recent");
        rail.setAttribute("role", "group");
        rail.setAttribute("aria-label", "Недавние маршруты");
        rail.append(node("span", "", "Недавние"));
        for (const entry of recent) {
          const quick = button("transport-route-chip", entry.number, () => options.onRecentRoute(entry));
          quick.setAttribute("aria-label", entry.title);
          quick.style.setProperty("--route-color", root.SloiLiveTransport.types[entry.transportType].color);
          quick.prepend(icon(entry.transportType));
          rail.append(quick);
        }
        presetContent.append(rail);
      }
    }
    function lineButton(line, action) {
      const control = button("transport-line-choice", undefined, action); control.dataset.metroLine = line.id;
      control.style.setProperty("--line-color", line.color);
      control.setAttribute("aria-label", `Линия ${line.id}: ${line.name}`);
      control.setAttribute("aria-pressed", String(selectedLine === line.id));
      control.append(node("span", "transport-line-number", line.id)); return control;
    }
    function fitLine(line) {
      if (!line?.bounds || line.bounds.length !== 2) return;
      fitMapBounds(map, panel, line.bounds, 15, 450, "spb-metro");
    }
    function resetMetroSelection() {
      ++metroOperation;
      metroPending = false;
      selectedLine = "";
      const metro = snapshot("spb-metro");
      if (metro?.settings.selectedLine) host.configure("spb-metro", { selectedLine: "" })
        .catch(error => console.debug("Metro selection reset", error));
    }
    function hideMetro() {
      host.disable("spb-metro");
      resetMetroSelection();
      renderMetro();
      moduleMessage();
      closeButton.focus({ preventScroll: true });
    }
    async function chooseLine(id, fit = true) {
      const current = ++metroOperation;
      content.scrollTop = 0;
      metroPending = true;
      selectedLine = id;
      hideMetroButton.hidden = false;
      message("Загрузка…");
      renderMetro();
      try {
        const configured = await host.configure("spb-metro", { selectedLine: id });
        if (current !== metroOperation || disposed) return;
        const loaded = configured.enabled ? configured : await host.enable("spb-metro");
        if (current !== metroOperation || disposed) return;
        if (loaded.status === "error") throw new Error(loaded.error || "Метро недоступно");
        if (fit && opened && tab === "metro") {
          const lines = id ? catalog?.lines.filter(line => line.id === id) : catalog?.lines;
          if (lines?.length) {
            const boxes = lines.map(line => line.bounds).filter(Boolean);
            if (boxes.length) fitLine({ bounds: [[Math.min(...boxes.map(box => box[0][0])), Math.min(...boxes.map(box => box[0][1]))], [Math.max(...boxes.map(box => box[1][0])), Math.max(...boxes.map(box => box[1][1]))]] });
          }
        }
      } catch (error) { if (current === metroOperation && !disposed) message(error.message || "Метро недоступно", true); }
      finally { if (current === metroOperation && !disposed) { metroPending = false; renderMetro(); if (!status.classList.contains("is-error")) moduleMessage(); } }
    }
    function renderMetro() {
      if (disposed) return;
      const lines = catalog?.lines || root.SloiMetro?.lines || [];
      const choices = node("div", "transport-line-choices"); choices.setAttribute("role", "group"); choices.setAttribute("aria-label", "Линии метро");
      const all = button("transport-line-all", "Все", () => chooseLine("")); all.dataset.metroLine = ""; all.setAttribute("aria-pressed", String(!selectedLine)); all.disabled = metroPending; choices.append(all);
      for (const line of lines) {
        const choice = lineButton(line, () => selectedLine === line.id ? chooseLine("", false) : chooseLine(line.id));
        choice.disabled = metroPending; choices.append(choice);
      }
      const list = node("div", "transport-stations");
      const line = catalog?.lines.find(item => item.id === selectedLine);
      if (line) {
        const heading = node("h3", "transport-line-title", line.name); heading.style.setProperty("--line-color", line.color); list.append(heading);
        for (const station of line.stations) {
          const row = button("transport-station", undefined, () => {
            if (!Array.isArray(station.coordinates) || station.coordinates.length !== 2) return;
            centerAt(map, panel, station.coordinates);
            for (const other of list.querySelectorAll(".transport-station")) other.setAttribute("aria-pressed", String(other === row));
          });
          row.style.setProperty("--line-color", line.color); row.dataset.metroStation = station.id; row.setAttribute("aria-pressed", "false");
          const label = `${station.name}${station.closed ? " (закрыта)" : ""}`;
          row.setAttribute("aria-label", `${label}${station.note ? `. ${station.note}` : ""}`);
          row.append(node("span", "transport-station-dot"), node("span", "", label)); list.append(row);
        }
      } else if (catalog) {
        for (const current of catalog.lines) {
          const row = button("transport-line-row", undefined, () => chooseLine(current.id)); row.style.setProperty("--line-color", current.color);
          row.append(node("span", "transport-line-number", current.id), node("span", "", current.name));
          if (root.SloiIcons) row.append(root.SloiIcons.create("next"));
          list.append(row);
        }
      } else if (catalogError) {
        list.append(node("p", "transport-empty is-error", catalogError));
        list.append(button("transport-edit-link", "Повторить", loadCatalog));
      } else list.append(node("p", "transport-empty", "Загрузка станций…"));
      metroContent.replaceChildren(choices, list);
    }
    async function loadCatalog() {
      catalogRequest?.abort();
      if (disposed || !opened || tab !== "metro") return;
      catalogError = ""; const controller = new AbortController(); catalogRequest = controller; renderMetro();
      try {
        if (!root.SloiMetro?.catalog) throw new Error("Модуль метро недоступен");
        const result = await root.SloiMetro.catalog({ signal: controller.signal });
        if (disposed || controller.signal.aborted || catalogRequest !== controller) return;
        catalog = result; renderMetro();
      } catch (error) {
        if (!controller.signal.aborted && !disposed && catalogRequest === controller) { catalogError = error.message || "Не удалось загрузить станции"; renderMetro(); }
      } finally { if (catalogRequest === controller) catalogRequest = null; }
    }
    function setTab(next) {
      const previous = tab;
      tab = next === "metro" ? "metro" : "presets";
      panel.dataset.tab = tab;
      if (previous === "metro" && tab !== "metro") resetMetroSelection();
      catalogRequest?.abort(); catalogRequest = null;
      for (const [id, control] of tabButtons) control.setAttribute("aria-pressed", String(id === tab));
      presetContent.hidden = tab !== "presets"; metroContent.hidden = tab !== "metro";
      if (tab === "metro") {
        selectedLine = snapshot("spb-metro")?.settings.selectedLine || ""; renderMetro();
        if (!catalog) loadCatalog();
      } else renderPresets();
      content.scrollTop = 0; moduleMessage();
    }
    function refresh() {
      if (disposed) return;
      renderPresets();
      if (opened && tab === "metro") {
        const selected = snapshot("spb-metro")?.settings.selectedLine;
        if (!metroPending && typeof selected === "string" && selectedLine !== selected) {
          selectedLine = selected;
          renderMetro();
        }
      }
      if (opened) moduleMessage();
      if (editor && editorMode === "list") renderEditorList();
    }
    function refreshStatus() {
      // A feed warning must not replace focused presets or metro stations.
      if (!disposed && opened) moduleMessage();
    }
    function open(next = "presets") {
      if (disposed) return;
      routePanel.closeRoute(false);
      delete panel.dataset.swiped;
      panel.inert = false;
      opener = document.activeElement; options.onOpen?.(); opened = true; panel.hidden = false;
      document.body.classList.add("has-transport-panel"); setTab(next); closeButton.focus({ preventScroll: true });
    }
    function close(restoreFocus = true) {
      routePanel.closeRoute(restoreFocus);
      closeWorkspace(restoreFocus);
    }
    function closeWorkspace(restoreFocus = true) {
      if (!opened) return;
      panel.inert = true;
      opened = false; catalogRequest?.abort(); catalogRequest = null; panel.hidden = true;
      if (tab === "metro") resetMetroSelection();
      document.body.classList.remove("has-transport-panel");
      options.onClose?.();
      if (restoreFocus && opener?.isConnected && !opener.closest(".sheet, .settings-page")) opener.focus({ preventScroll: true });
    }

    function editorMessage(value, error = false) {
      if (!editorStatus) return;
      editorStatus.textContent = value || ""; editorStatus.hidden = !value; editorStatus.classList.toggle("is-error", error);
    }
    function renderEditorList() {
      if (!editor || disposed) return;
      ++editorEpoch;
      editorMode = "list"; editingId = null;
      const list = node("div", "transport-editor-list");
      for (const preset of presets.list()) {
        const row = button("transport-editor-preset", undefined, () => showEditor(preset.id)); row.dataset.editTransportPreset = preset.id;
        const copy = node("span", "transport-editor-preset-copy"); copy.append(node("strong", "", preset.name), routePreview(preset.routes));
        row.append(copy, node("span", "transport-editor-chevron", "›")); list.append(row);
      }
      if (!list.childElementCount) list.append(node("p", "transport-empty", "Здесь будут ваши наборы маршрутов."));
      const create = button("primary-button transport-create-preset", "Создать набор", () => showEditor(null)); create.dataset.createTransportPreset = "";
      editorStatus = node("p", "transport-status"); editorStatus.setAttribute("role", "status"); editorStatus.hidden = true;
      editor.replaceChildren(list, create, editorStatus);
    }
    function showEditor(id) {
      if (!editor || disposed) return;
      if (id === undefined) { renderEditorList(); return; }
      const existing = id ? presets.list().find(preset => preset.id === id) : null;
      if (id && !existing) { renderEditorList(); editorMessage("Набор не найден", true); return; }
      const currentEditor = ++editorEpoch;
      editorMode = "edit"; editingId = existing?.id || null;
      const form = node("form", "transport-preset-form"); form.setAttribute("aria-label", existing ? "Изменить набор" : "Новый набор");
      const heading = node("div", "transport-editor-heading");
      heading.append(node("h2", "", existing ? "Изменить набор" : "Новый набор"), button("transport-edit-link", "Отмена", renderEditorList));
      const nameLabel = node("label", "transport-preset-name-field", "Название");
      const name = node("input"); name.type = "text"; name.name = "name"; name.maxLength = 48; name.required = true; name.autocomplete = "off"; name.value = existing?.name || ""; name.placeholder = "Например, На работу";
      name.setAttribute("aria-label", "Название набора"); nameLabel.append(name);
      const routes = node("div", "transport-edit-routes"); const fields = [];
      // All fields of a given mode share a single local list for this editor.
      const lists = new Map();
      function suggestNumbers(type, number) {
        if (!root.SloiTransitCatalog?.available()) { number.removeAttribute("list"); return; }
        if (!lists.has(type)) {
          const list = node("datalist");
          list.id = "preset-numbers-" + type;
          lists.set(type, list);
          form.append(list);
          root.SloiBundledModules.catalogNumbers(type).then(numbers => {
            if (currentEditor !== editorEpoch || disposed) return;
            for (const value of numbers) {
              const option = node("option"); option.value = value; list.append(option);
            }
          });
        }
        number.setAttribute("list", lists.get(type).id);
      }
      const add = button("secondary-button transport-add-route", "Добавить маршрут", () => addRoute()); add.dataset.addTransportRoute = "";
      function updateRouteLabels() {
        fields.forEach((field, index) => {
          field.type.setAttribute("aria-label", `Тип транспорта ${index + 1}`); field.number.setAttribute("aria-label", `Номер маршрута ${index + 1}`);
          field.color.setAttribute("aria-label", `Цвет маршрута ${index + 1}`); field.remove.setAttribute("aria-label", `Удалить маршрут ${index + 1}`);
        }); add.disabled = fields.length >= 20;
      }
      function addRoute(value = {}) {
        if (fields.length >= 20) return;
        const row = node("div", "transport-edit-route");
        const type = node("select");
        for (const [id, label] of Object.entries(TYPES)) { const choice = node("option", "", label); choice.value = id; type.append(choice); }
        type.value = value.type || "bus";
        const number = node("input"); number.type = "text"; number.inputMode = "text"; number.autocomplete = "off"; number.maxLength = 12; number.required = true; number.placeholder = "Номер"; number.value = value.number || "";
        type.addEventListener("change", () => suggestNumbers(type.value, number));
        suggestNumbers(type.value, number);
        const color = node("input", "transport-route-color"); color.type = "color"; color.value = value.color || COLORS[fields.length % COLORS.length];
        const remove = button("transport-remove-route", "×", () => {
          const index = fields.findIndex(field => field.row === row); if (index >= 0) fields.splice(index, 1);
          row.remove(); updateRouteLabels();
        });
        const field = { row, type, number, color, remove }; fields.push(field); row.append(type, number, color, remove); routes.append(row); updateRouteLabels();
      }
      for (const route of existing?.routes || [{}]) addRoute(route);
      const actions = node("div", "transport-editor-actions");
      const save = node("button", "primary-button", "Сохранить"); save.type = "submit"; actions.append(save);
      if (existing) actions.append(button("secondary-button transport-delete-preset", "Удалить набор", async () => {
        try {
          const wasActive = presets.activeId() === existing.id, wasEnabled = snapshot("spb-live")?.enabled;
          presets.remove(existing.id);
          if (wasActive) showJourneyVehicles([]);
          if (wasActive && wasEnabled) await presets.select(null);
          else if (wasActive) await host.configure("spb-live", { routes: "", route: "" });
          if (currentEditor === editorEpoch && !disposed) renderEditorList();
        } catch (error) { if (currentEditor === editorEpoch && !disposed) editorMessage(error.message || "Не удалось удалить набор", true); }
      }));
      editorStatus = node("p", "transport-status"); editorStatus.setAttribute("role", "status"); editorStatus.hidden = true;
      form.append(heading, nameLabel, routes, add, actions, editorStatus);
      form.addEventListener("submit", async event => {
        event.preventDefault(); save.disabled = true; editorMessage("");
        try {
          const saved = presets.save({ ...(editingId ? { id: editingId } : {}), name: name.value, routes: fields.map(field => ({ type: field.type.value, number: field.number.value, color: field.color.value })) });
          editingId = saved.id;
          showJourneyVehicles([]);
          await presets.select(saved.id);
          if (currentEditor === editorEpoch && !disposed) renderEditorList();
        } catch (error) { if (currentEditor === editorEpoch && !disposed) { editorMessage(error.message || "Не удалось сохранить набор", true); save.disabled = false; } }
      });
      editor.replaceChildren(form); name.focus({ preventScroll: true });
    }
    const unsubscribe = presets.subscribe(refresh);
    function onMove() { if (opened && tab === "presets") moduleMessage(); }
    map.on("moveend", onMove);
    function back() { if (routePanel.back()) return true; if (!opened) return false; closeWorkspace(); return true; }
    const onKey = event => {
      if (event.key === "Escape" && !event.defaultPrevented && !document.body.classList.contains("map-covered") && back()) event.preventDefault();
    };
    document.addEventListener("keydown", onKey);
    refresh();
    return Object.freeze({ open, close, isOpen: () => opened || routePanel.isOpen(), back, refresh, refreshStatus, showEditor, showJourneyVehicles,
      openRoute: (selection, returnTo) => disposed ? Promise.resolve(false) : routePanel.openRoute(selection, returnTo),
      closeRoute: routePanel.closeRoute,
      pauseCamera: routePanel.pauseCamera,
      editorBack() { if (editorMode !== "edit") return false; renderEditorList(); return true; },
      dispose() { if (disposed) return; showJourneyVehicles([]); closeWorkspace(false); routePanel.dispose(); disposed = true; ++operation; catalogRequest?.abort(); unsubscribe?.(); map.off("moveend", onMove); document.removeEventListener("keydown", onKey); panel.remove(); editor?.replaceChildren(); },
    });
  }
  root.SloiTransportUI = Object.freeze({ install });
})(typeof window !== "undefined" ? window : globalThis);
