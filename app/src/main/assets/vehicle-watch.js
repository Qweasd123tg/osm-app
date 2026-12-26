(function (root) {
  "use strict";

  function element(tag, className, text) {
    const item = document.createElement(tag);
    item.className = className;
    if (text) item.textContent = text;
    return item;
  }
  function button(className, text, action, icon) {
    const item = element("button", className, text);
    item.type = "button";
    if (icon) item.prepend(symbol(icon));
    item.addEventListener("click", action);
    return item;
  }
  const symbol = kind => root.SloiRouteSymbols?.create(kind, "watch-icon") || root.SloiIcons.create(kind);
  const transportSymbol = kind => root.SloiRouteSymbols?.create(kind, "watch-icon")
    || root.SloiTransportSymbols.create(kind) || symbol("stop");
  const title = vehicle => root.SloiStopRoutes.types[vehicle.type] + " " + vehicle.number;
  function identifiers(vehicle, compact = false) {
    const values = [vehicle.fleetNumber && (compact ? "Борт № " : "Бортовой № ") + vehicle.fleetNumber,
      vehicle.plateNumber && "Госномер " + vehicle.plateNumber].filter(Boolean);
    return values.length ? values : ["ID машины " + vehicle.vehicleId];
  }
  const identifier = vehicle => identifiers(vehicle).join(" · ");
  const stopName = stop => root.SloiStopRoutes.displayName(stop.name) || "Остановка";
  const searchKey = value => value.toLocaleLowerCase("ru").replace(/ё/g, "е")
    .replace(/[^\p{L}\p{N}]+/gu, " ").trim();
  const sameVehicle = (a, b) => a && b && a.type === b.type && a.vehicleId === b.vehicleId
    && (!a.routeId || a.routeId === b.routeId) && String(a.number).toLowerCase() === String(b.number).toLowerCase();
  const positionFields = ["statusText", "observationTime", "receivedAt", "vehicleId", "vehicleType",
    "routeId", "route", "fleetNumber", "plateNumber", "color"];
  const validCoordinates = coordinates => Array.isArray(coordinates) && coordinates.length === 2
    && coordinates.every(Number.isFinite) && root.SloiLiveTransport.inCoverage(coordinates);
  // The map feed retains a position for at most 40 seconds between replies;
  // neither motion interpolation nor camera movement can renew that deadline.
  function featurePosition(properties, coordinates) {
    if (properties.statusText?.startsWith("Последняя позиция ·") || properties.statusText?.includes("Позиция могла устареть")) return null;
    const observedAt = Date.parse(properties.observationTime), receivedAt = Number(properties.receivedAt);
    return { vehicleId: String(properties.vehicleId), type: properties.vehicleType,
      routeId: String(properties.routeId || ""), number: String(properties.route),
      fleetNumber: properties.fleetNumber, plateNumber: properties.plateNumber, color: properties.color,
      observedAt, expiresAt: Math.min(receivedAt + 40000, observedAt + 60000), coordinates };
  }

  function install(map) {
    const host = root.VehicleWatchHost;
    if (typeof host?.postMessage !== "function") return null;
    const send = (action, watch) => host.postMessage(JSON.stringify({ action, watch }));
    const dialog = element("dialog", "watch-dialog");
    dialog.setAttribute("aria-labelledby", "watch-title");
    const header = element("header", "watch-header");
    const badge = element("span", "watch-vehicle-badge");
    const heading = element("h2", "");
    heading.id = "watch-title";
    const description = element("span", "watch-vehicle-id");
    const titles = element("div", "watch-heading");
    titles.append(heading, description);
    const close = button("watch-close", "", dismiss, "close");
    close.setAttribute("aria-label", "Закрыть уведомление");
    header.append(badge, titles, close);
    const body = element("div", "watch-body");
    const feedback = element("div", "watch-feedback");
    feedback.setAttribute("role", "status");
    const footer = element("footer", "watch-footer");
    dialog.append(header, body, feedback, footer);
    const picker = element("div", "watch-picker");
    picker.hidden = true;
    const pickerCopy = element("div", "watch-picker-copy");
    const pickerRoute = element("span", "");
    pickerCopy.append(element("strong", "", "Нажмите на остановку или точку на карте"), pickerRoute);
    const cancelPick = button("secondary-button", "Отмена", back);
    picker.append(symbol("place"), pickerCopy, cancelPick);
    document.body.append(dialog, picker);

    let state = {}, draft = null, loading, submitting = false, stage = "";
    let trigger, visibleWatch;
    let pickedPosition = null, livePosition = null, nativePosition = null, renderedPosition = null;
    let liveAuthoritative = false, lastPosition = null;
    let renderedProperties = null, lastPointFollowsFrame = false;
    let currentPosition = null, positionTimer = null, positionDeadline = 0, marker = null, markerKey = "", markerPoint = null;
    let locate = null, locateLabel = null;
    const status = button("watch-status", "", () => showActive(true));
    status.hidden = true;
    const statusBadge = element("span", "watch-status-badge");
    const statusCopy = element("span", "watch-status-copy");
    const statusTitle = element("strong", "");
    const statusDestination = element("span", "");
    statusCopy.append(statusTitle, statusDestination);
    status.append(statusBadge, statusCopy, symbol("next"));

    // A single DOM marker sits over the same coordinates as the animated map
    // vehicle. It remains recognizable from a fresh fix when that route is
    // filtered out or when the foreground map has no vehicle layer.
    const markerElement = element("div", "watch-map-marker");
    const markerRing = element("span", "watch-marker-ring");
    const markerSymbol = element("span", "watch-marker-symbol");
    markerRing.append(markerSymbol);
    markerRing.setAttribute("aria-hidden", "true");
    const markerBadge = button("watch-marker-badge", "", () => showActive(true));
    const markerText = element("span", "watch-marker-copy");
    const markerTitle = element("strong", "watch-marker-title");
    const markerId = element("span", "watch-marker-id");
    markerText.append(markerTitle, markerId);
    markerBadge.append(symbol("target"), markerText);
    // The marker can move before Chromium synthesizes its click. A short
    // single-finger tap still belongs to this vehicle, not the map beneath it.
    let press = null;
    markerBadge.addEventListener("touchstart", event => {
      event.stopPropagation();
      press = event.touches.length === 1 ? event.touches[0] : null;
    }, { passive: true });
    const onBadge = touch => press && touch?.identifier === press.identifier
      && Math.hypot(touch.clientX - press.clientX, touch.clientY - press.clientY) < 10;
    markerBadge.addEventListener("touchmove", event => {
      if (event.touches.length !== 1 || !onBadge(event.touches[0])) press = null;
    }, { passive: true });
    markerBadge.addEventListener("touchcancel", () => { press = null; });
    markerBadge.addEventListener("touchend", event => {
      event.stopPropagation();
      const tapped = !event.touches.length && onBadge(event.changedTouches[0]);
      press = null;
      if (event.cancelable) event.preventDefault();
      if (tapped && marker && markerElement.isConnected) showActive(true);
    }, { passive: false });
    for (const type of ["mousedown", "click"]) {
      markerBadge.addEventListener(type, event => event.stopPropagation());
    }
    markerElement.append(markerRing, markerBadge);

    const watchedVehicle = () => state.active && state.watch ? state.watch : null;
    const validPosition = (position, now = Date.now()) => sameVehicle(watchedVehicle(), position) && Number.isFinite(position.observedAt)
      && Number.isFinite(position.expiresAt) && position.expiresAt > now && validCoordinates(position.coordinates);
    function identityDetails(watch) {
      const fix = sameVehicle(watch, currentPosition) ? currentPosition : null;
      return { ...watch, fleetNumber: fix?.fleetNumber || watch.fleetNumber, plateNumber: fix?.plateNumber || watch.plateNumber };
    }
    function removeMarker() {
      press = null;
      marker?.remove(); marker = null; markerPoint = null;
    }
    function moveMarker(coordinates) {
      if (!marker) {
        marker = new root.maplibregl.Marker({ element: markerElement, anchor: "center", subpixelPositioning: true })
          .setLngLat(coordinates).addTo(map);
      } else if (!samePoint(markerPoint, coordinates)) {
        marker.setLngLat(coordinates);
      }
      markerPoint = coordinates;
    }
    function samePoint(a, b) {
      return a?.[0] === b[0] && a?.[1] === b[1];
    }
    function rememberPoint(fix, now) {
      if (!lastPosition || fix.observedAt > lastPosition.observedAt) {
        lastPosition = { observedAt: fix.observedAt, coordinates: fix.coordinates.slice(), expiresAt: now + 300000 };
      } else if (fix.observedAt === lastPosition.observedAt && !samePoint(lastPosition.coordinates, fix.coordinates)) {
        // Prefer the raw GPS point as it arrives, without renewing retention
        // for repeated or interpolated observations of the same timestamp.
        lastPosition.coordinates = fix.coordinates.slice();
      }
    }
    function updateLocate() {
      if (!locate) return;
      const disabled = !currentPosition && !lastPosition;
      const label = currentPosition || !lastPosition ? "Показать на карте" : "К последней позиции";
      const title = currentPosition ? "Показать выбранную машину" : "Нет свежей позиции на карте";
      if (locate.disabled !== disabled) locate.disabled = disabled;
      if (locateLabel.textContent !== label) locateLabel.textContent = label;
      if (locate.title !== title) locate.title = title;
    }
    function updateActiveFeedback() {
      if (stage !== "active" || !dialog.open) return;
      const unavailable = state.status === "unavailable";
      let message = unavailable ? "Нет свежих данных. Повторим запрос автоматически."
        : state.status === "searching" ? "Получаем позицию машины…" : "Ожидаем приближения";
      if (!currentPosition && !unavailable) message += lastPosition
        ? ". Сейчас координат нет. Можно вернуться к последней позиции."
        : ". Позиция машины на карте пока недоступна.";
      if (feedback.textContent !== message) feedback.textContent = message;
      const tone = unavailable ? "warning" : "active";
      if (feedback.dataset.tone !== tone) feedback.dataset.tone = tone;
    }
    function updateMarker() {
      const watch = watchedVehicle();
      const now = Date.now();
      // An accepted interpolated frame is preferable while the vehicle is
      // rendered. The unfiltered live and native proximity feeds supply the
      // fallback when no matching vehicle is being drawn by the map.
      // An explicit removal by the live feed overrides the normal marker
      // layer's retained GPS fix. It may still draw a held position for other
      // vehicles, including after a contradictory or stale watch observation.
      let frame = renderedPosition;
      if (liveAuthoritative) {
        if (!frame || !livePosition || frame.observedAt !== livePosition.observedAt) frame = null;
        else frame.expiresAt = livePosition.expiresAt;
      }
      const candidates = [frame, livePosition, nativePosition, pickedPosition].filter(fix => validPosition(fix, now));
      // Equal timestamps retain the first candidate, including the map
      // frame when it represents the most recent accepted observation.
      currentPosition = candidates.reduce((best, fix) => !best || fix.observedAt > best.observedAt ? fix : best, null);
      if (lastPosition && lastPosition.expiresAt <= now) lastPosition = null;
      lastPointFollowsFrame = false;
      const newest = currentPosition;
      if (newest) {
        // Use the actual GPS location for reacquisition, even when the
        // displayed ring follows the vehicle's interpolated movement.
        const raw = candidates.find(fix => fix !== frame && fix.observedAt === newest.observedAt);
        rememberPoint(raw || newest, now);
        lastPointFollowsFrame = !raw && newest === renderedPosition && lastPosition.observedAt === newest.observedAt;
      }
      updateLocate();
      updateActiveFeedback();
      const identified = watch && identityDetails(watch);
      const vehicleTitle = watch && title(watch);
      const vehicleId = identified && identifier(identified);
      if (watch && currentPosition) {
        moveMarker(currentPosition.coordinates);
        const key = vehicleTitle + " · " + vehicleId;
        if (key !== markerKey) {
          markerKey = key;
          markerTitle.textContent = vehicleTitle;
          markerId.replaceChildren(...identifiers(identified, true).map(value => element("span", "", value)));
          markerBadge.setAttribute("aria-label", "Наблюдение · " + key);
          markerSymbol.replaceChildren(transportSymbol(watch.type));
        }
      } else removeMarker();
      let expiry = lastPosition?.expiresAt ?? Infinity;
      for (const fix of candidates) expiry = Math.min(expiry, fix.expiresAt);
      const deadline = Number.isFinite(expiry) ? expiry : 0;
      if (deadline !== positionDeadline) {
        positionDeadline = deadline;
        clearTimeout(positionTimer);
        positionTimer = deadline ? setTimeout(() => {
          positionDeadline = 0;
          updateMarker();
        }, Math.max(0, deadline - Date.now())) : null;
      }
      if (watch) {
        const subtitle = vehicleId + " · " + watch.name;
        if (statusDestination.textContent !== subtitle) statusDestination.textContent = subtitle;
        if (stage === "active" && dialog.open) {
          const label = vehicleTitle + " · " + vehicleId;
          if (description.textContent !== label) description.textContent = label;
        }
      }
    }
    function updatePosition(position) {
      if (position && !sameVehicle(watchedVehicle(), position)) return;
      liveAuthoritative = true;
      livePosition = position;
      pickedPosition = null;
      updateMarker();
    }
    function updateVehicleFrame(source, feature) {
      const watch = watchedVehicle();
      if (!watch || source !== `module-spb-live:${watch.type}-source`) return;
      const properties = feature?.properties;
      const coordinates = feature?.geometry.coordinates;
      // Between GPS fixes the animation only changes coordinates and course.
      // Keep the accepted identity, fallback selection and expiry timer until
      // an input changes or the earliest known position expires.
      if (properties && renderedProperties && renderedPosition && currentPosition === renderedPosition
        && !pickedPosition && positionDeadline > Date.now()
        && positionFields.every(field => properties[field] === renderedProperties[field])
        && validCoordinates(coordinates)) {
        renderedPosition.coordinates = coordinates;
        if (lastPointFollowsFrame && !samePoint(lastPosition.coordinates, coordinates)) {
          lastPosition.coordinates = coordinates.slice();
        }
        moveMarker(coordinates);
        return;
      }
      renderedProperties = properties ? { ...properties } : null;
      renderedPosition = properties ? featurePosition(properties, coordinates) : null;
      if (renderedPosition && renderedPosition.observedAt === livePosition?.observedAt) {
        renderedPosition.expiresAt = livePosition.expiresAt;
      }
      if (feature) pickedPosition = null;
      updateMarker();
    }
    function currentMapFix(watch) {
      const source = `module-spb-live:${watch.type}-source`;
      if (!map.getSource(source)) return null;
      let newest = null;
      // Recover the current displayed fix immediately if the user spent
      // longer than a GPS tick selecting the notification destination.
      let features;
      try { features = map.querySourceFeatures(source, { filter: ["==", ["get", "vehicleId"], watch.vehicleId] }); }
      catch (_) { return null; } // The basemap may be replacing its sources.
      for (const feature of features) {
        if (feature.geometry?.type !== "Point") continue;
        const fix = featurePosition(feature.properties, feature.geometry.coordinates);
        if (validPosition(fix) && (!newest || fix.observedAt > newest.observedAt)) newest = fix;
      }
      return newest;
    }

    function restoreFocus() {
      // A vehicle popup is removed as soon as the dialog is opened.
      const target = trigger?.isConnected && !trigger.hidden ? trigger : map.getCanvas?.();
      target?.focus({ preventScroll: true });
      trigger = null;
    }

    function dismiss() {
      loading?.abort();
      draft = null;
      visibleWatch = null;
      submitting = false;
      stage = "";
      locate = null;
      locateLabel = null;
      dialog.close();
      setPicking(false);
      restoreFocus();
    }

    function setPicking(value) {
      picker.hidden = !value;
      document.body.classList.toggle("watch-picking", value);
      if (value) {
        pickerRoute.textContent = title(draft.vehicle) + " · " + identifier(draft.vehicle);
        dialog.close();
        cancelPick.focus({ preventScroll: true });
      }
    }

    function focus(element) {
      element?.focus({ preventScroll: true });
    }

    function open(vehicle, nextStage, label, { backwards = false, focusTarget = null } = {}) {
      const changed = stage !== nextStage;
      stage = nextStage;
      dialog.dataset.stage = nextStage;
      heading.textContent = label;
      description.textContent = title(vehicle) + " · " + identifier(identityDetails(vehicle));
      badge.replaceChildren(transportSymbol(vehicle.type));
      feedback.replaceChildren();
      if (!dialog.open) {
        dialog.showModal();
        focus(focusTarget || close);
      } else if (changed) {
        // Focus the new controls without opening the software keyboard.
        focus(focusTarget || close);
        if (!root.matchMedia("(prefers-reduced-motion: reduce)").matches) {
          for (const animation of body.getAnimations()) animation.cancel();
          body.animate([{ opacity: 0.4, transform: "translateX(" + (backwards ? -8 : 8) + "px)" },
            { opacity: 1, transform: "translateX(0)" }], { duration: 155, easing: "ease-out" });
        }
      }
      if (changed) body.scrollTop = 0;
    }

    function destinationSummary(destination) {
      const row = element("div", "watch-target");
      const mark = element("span", "watch-target-icon");
      mark.append(symbol("place"));
      const copy = element("div", "watch-target-copy");
      copy.append(element("span", "", "Точка уведомления"), element("strong", "watch-destination", destination.name));
      row.append(mark, copy);
      return row;
    }

    function metric(label, value, icon) {
      const item = element("div", "watch-metric");
      const copy = element("span", "watch-metric-copy");
      copy.append(element("strong", "", value), element("span", "", label));
      item.append(symbol(icon), copy);
      return item;
    }

    function showActive(userInitiated = false) {
      if (!state.active) return;
      if (userInitiated) trigger = document.activeElement;
      loading?.abort();
      draft = null;
      const watch = state.watch;
      const until = state.expiresAt ? new Date(state.expiresAt).toLocaleTimeString("ru-RU", {
        hour: "2-digit", minute: "2-digit",
      }) : "—";
      const changed = !visibleWatch || !sameVehicle(visibleWatch, watch)
        || visibleWatch.name !== watch.name || visibleWatch.expiresAt !== state.expiresAt
        || visibleWatch.coordinates?.some((value, index) => value !== watch.coordinates?.[index]);

      if (stage !== "active" || changed || !dialog.open) {
        visibleWatch = { ...watch, expiresAt: state.expiresAt };
        const metrics = element("div", "watch-metrics");
        metrics.append(metric("Радиус", "300 м", "target"), metric("Активно до", until, "history"));
        body.replaceChildren(destinationSummary(watch), metrics,
          element("p", "watch-active-note", "Уведомим один раз, когда машина приблизится к выбранной точке."));
        const stop = button("secondary-button watch-stop", "Остановить наблюдение", () => {
          stop.disabled = true;
          send("stop");
        });
        locate = button("primary-button watch-locate", "", () => {
          const position = validPosition(currentPosition) ? currentPosition : lastPosition;
          if (!position || position.expiresAt <= Date.now()) return;
          const point = position.coordinates.slice();
          dismiss();
          root.SloiApp?.closeTransientUi?.();
          map.easeTo({ center: point, zoom: Math.max(map.getZoom(), 15),
            duration: root.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 350 });
        }, "locate");
        locateLabel = element("span", "");
        locate.append(locateLabel);
        updateLocate();
        footer.replaceChildren(locate, stop);
        open(watch, "active", "Наблюдение включено");
      }
      updateActiveFeedback();
    }

    function showResult() {
      loading?.abort();
      draft = null;
      const watch = state.watch;
      const arrived = state.status === "arrived";
      const reason = state.error || (arrived ? "Машина рядом" : "Время наблюдения истекло");
      const message = element("div", "watch-result");
      const mark = element("span", "watch-result-icon");
      mark.append(symbol(arrived ? "check" : "history"));
      message.append(mark, element("strong", "", reason), element("p", "", "Наблюдение завершено."));
      body.replaceChildren(message, destinationSummary(watch));
      footer.replaceChildren(button("primary-button", "Готово", dismiss));
      open(watch, "result", "Уведомление");
    }

    function update(event) {
      const previous = watchedVehicle();
      const previousExpiry = state.expiresAt;
      state = event.detail || {};
      const active = state.active && state.watch;
      const changed = !sameVehicle(previous, active) || previousExpiry !== state.expiresAt
        || previous?.name !== active?.name || previous?.coordinates?.some((value, index) => value !== active?.coordinates?.[index]);
      if (!active || changed) {
        nativePosition = livePosition = renderedPosition = null;
        renderedProperties = null;
        liveAuthoritative = false;
        lastPosition = null;
        pickedPosition = null;
      }
      if (active && submitting && sameVehicle(active, draft?.vehicle)) pickedPosition = draft.position;
      if (active && changed) {
        const fix = currentMapFix(active);
        if (fix && (!validPosition(pickedPosition) || fix.observedAt >= pickedPosition.observedAt)) pickedPosition = fix;
      }
      nativePosition = state.position || null;
      status.hidden = !active;
      if (active) {
        if (statusBadge.dataset.type !== active.type) {
          statusBadge.dataset.type = active.type;
          statusBadge.replaceChildren(transportSymbol(active.type));
        }
        statusTitle.textContent = title(active) + " · Наблюдение";
      }
      updateMarker();
      if (!dialog.open) return;
      if (submitting) {
        if (state.pending) return;
        submitting = false;
        if (state.error) {
          confirmDestination();
          feedback.dataset.tone = "warning";
          feedback.textContent = state.error;
          if (state.error.includes("настройках Android") && root.AndroidHost?.openAppSettings) feedback.append(button("secondary-button", "Настройки приложения",
            () => root.AndroidHost.openAppSettings()));
          return;
        }
        if (active && sameVehicle(draft.vehicle, active)) showActive();
        else if (state.watch && state.status === "arrived") showResult();
        else dismiss();
      } else if (!draft) {
        if (active) showActive();
        else if (state.watch && (state.error || state.status === "arrived" || state.status === "expired")) showResult();
        else dismiss();
      }
    }

    function confirmDestination() {
      setPicking(false);
      loading?.abort();
      const { vehicle, destination } = draft;
      const confirm = button("primary-button", state.active ? "Заменить наблюдение" : "Уведомить за 300 м", () => {
        submitting = true;
        confirm.disabled = true;
        change.disabled = true;
        confirm.textContent = "Включаем…";
        feedback.dataset.tone = "";
        feedback.textContent = "Включаем уведомление…";
        send("start", { ...vehicle, ...destination });
      });
      const change = button("secondary-button watch-change", "Выбрать другую точку", chooseDestination, "back");
      const metrics = element("div", "watch-metrics");
      metrics.append(metric("Радиус", "300 м", "target"), metric("До", "2 часов", "history"));
      body.replaceChildren(destinationSummary(destination), metrics,
        element("p", "watch-note", "Нужен интернет. Если машина перестанет передавать координаты, уведомление может не прийти."));
      if (state.active) body.append(element("p", "watch-replace", "Новое уведомление заменит текущее («"
        + title(state.watch) + " → " + state.watch.name + "»)."));
      footer.replaceChildren(confirm, change);
      open(vehicle, "confirm", "Уведомить о приближении", { focusTarget: confirm });
      if (!root.SloiLiveTransport.inCoverage(destination.coordinates)) {
        confirm.disabled = true;
        feedback.dataset.tone = "warning";
        feedback.textContent = "Выберите точку в зоне покрытия транспорта Петербурга.";
        focus(change);
      }
    }

    function pick(coordinates, name) {
      if (!draft || submitting) return;
      const point = coordinates.slice(0, 2);
      const label = name ? stopName({ name }) : "Точка на карте · " + point[1].toFixed(5) + ", " + point[0].toFixed(5);
      draft.destination = { name: label.slice(0, 120), coordinates: point };
      confirmDestination();
    }

    function renderStops(list, route) {
      const directions = route.directions.filter(item => item.stops.length);
      if (!directions.length) throw new Error("Маршрут без остановок");
      const switcher = element("div", "watch-directions");
      switcher.setAttribute("role", "group");
      switcher.setAttribute("aria-label", "Направление движения");
      const search = element("label", "watch-search");
      const input = element("input", "");
      input.type = "search";
      input.setAttribute("aria-label", "Поиск остановки");
      input.placeholder = "Поиск остановки";
      input.autocomplete = "off";
      input.value = draft.query || "";
      search.append(symbol("search"), input);
      const clear = button("watch-search-clear", "", () => {
        input.value = "";
        input.dispatchEvent(new Event("input"));
        focus(input);
      }, "close");
      clear.setAttribute("aria-label", "Очистить поиск");
      search.append(clear);
      const stops = element("ol", "transport-route-stops watch-stops");
      stops.setAttribute("aria-label", "Остановки маршрута");
      const empty = element("p", "watch-empty", "Остановки не найдены");
      empty.setAttribute("role", "status");
      let selectedDirection;
      function filter() {
        draft.query = input.value;
        const query = searchKey(input.value);
        clear.hidden = !input.value;
        const matches = selectedDirection.stops.filter(stop => searchKey(stopName(stop)).includes(query));
        stops.replaceChildren();
        stops.classList.toggle("is-filtered", Boolean(query));
        for (const stop of matches) {
          const row = element("li", "");
          const name = stopName(stop);
          const select = button("transport-route-stop", "", () => pick(stop.coordinates, stop.name));
          select.append(element("span", "transport-route-stop-dot"), element("span", "", name));
          row.append(select);
          stops.append(row);
        }
        stops.hidden = matches.length === 0;
        empty.hidden = matches.length > 0;
        stops.scrollTop = 0;
      }
      function show(direction, animate = false) {
        selectedDirection = direction;
        draft.direction = direction.id;
        for (const [index, control] of [...switcher.children].entries()) {
          control.setAttribute("aria-pressed", String(directions[index] === direction));
        }
        filter();
        if (animate && !root.matchMedia("(prefers-reduced-motion: reduce)").matches) {
          for (const animation of stops.getAnimations()) animation.cancel();
          stops.animate([{ opacity: 0.35, transform: "translateY(4px)" },
            { opacity: 1, transform: "translateY(0)" }], { duration: 130, easing: "ease-out" });
        }
      }
      for (const direction of directions) {
        const label = root.SloiStopRoutes.terminalName(direction.stops.at(-1).name) || "Конечная остановка";
        const control = button("watch-direction", label, () => show(direction, true), "direction");
        control.setAttribute("aria-label", "Направление «" + label + "»");
        switcher.append(control);
      }
      list.style.setProperty("--route-color", route.color);
      list.replaceChildren(element("h3", "", "Направление"), switcher,
        element("h3", "", "Остановки маршрута"), search, stops, empty);
      input.addEventListener("input", filter);
      show(directions.find(item => item.id === draft.direction) || directions[0]);
      stops.scrollTop = draft.stopScroll || 0;
      stops.addEventListener("scroll", () => {
        if (draft && stops.isConnected) draft.stopScroll = stops.scrollTop;
      }, { passive: true });
    }

    async function chooseDestination() {
      setPicking(false);
      loading?.abort();
      const { vehicle } = draft;
      draft.destination = null;
      const chooseMap = button("secondary-button watch-map-action", "Выбрать точку на карте", () => setPicking(true), "map");
      const list = element("div", "watch-choices");
      body.replaceChildren(list);
      footer.replaceChildren(chooseMap);
      open(vehicle, "choose", "Куда должна подъехать машина?", { backwards: true });
      if (!vehicle.routeId) {
        list.textContent = "Укажите место, куда должна подъехать выбранная машина.";
        return;
      }
      if (draft.route) {
        renderStops(list, draft.route);
        return;
      }
      const controller = loading = new AbortController();
      const skeleton = element("div", "watch-loading");
      skeleton.setAttribute("role", "status");
      skeleton.append(element("span", "watch-spinner"), element("span", "", "Загружаем остановки…"));
      list.replaceChildren(skeleton);
      try {
        const route = await root.SloiBundledModules.loadRoute({ ...vehicle, id: vehicle.routeId },
          { signal: controller.signal, preview: false });
        if (controller.signal.aborted) return;
        renderStops(list, route);
        draft.route = route;
      } catch (_) {
        if (!controller.signal.aborted) {
          list.replaceChildren(element("p", "watch-empty", "Не удалось загрузить остановки. Выберите точку на карте."),
            button("secondary-button", "Повторить", chooseDestination, "refresh"));
        }
      }
    }

    function addAction(content, properties, popup) {
      const vehicle = { vehicleId: String(properties.vehicleId), routeId: String(properties.routeId || ""),
        type: properties.vehicleType, number: String(properties.route) };
      if (properties.fleetNumber) vehicle.fleetNumber = String(properties.fleetNumber);
      if (properties.plateNumber) vehicle.plateNumber = String(properties.plateNumber);
      const tracking = () => state.active && sameVehicle(state.watch, vehicle);
      const action = button("primary-button watch-action", "", () => {
        trigger = action;
        const position = featurePosition(properties, popup.getLngLat().wrap().toArray());
        popup.remove();
        if (tracking()) showActive();
        else {
          draft = { vehicle, position, direction: Number(properties.routeDirection) };
          chooseDestination();
        }
      });
      const refresh = () => { action.textContent = tracking() ? "Управлять наблюдением" : "Уведомить о приближении"; };
      refresh();
      root.addEventListener("sloi-vehicle-watch", refresh);
      popup.once("close", () => root.removeEventListener("sloi-vehicle-watch", refresh));
      content.append(action);
    }

    function back() {
      if (!picker.hidden) {
        setPicking(false);
        dialog.showModal();
        focus(footer.querySelector("button") || close);
      } else if (!dialog.open) return false;
      else if (draft?.destination && !submitting) chooseDestination();
      else dismiss();
      return true;
    }
    function keydown(event) {
      if (event.key === "Escape" && !event.isComposing && back()) {
        event.preventDefault();
        event.stopImmediatePropagation();
      }
    }
    dialog.addEventListener("cancel", event => {
      event.preventDefault();
      back();
    });
    root.addEventListener("keydown", keydown, true);
    root.addEventListener("sloi-vehicle-watch", update);
    map.once("remove", () => {
      dismiss();
      state = {};
      lastPosition = pickedPosition = livePosition = nativePosition = renderedPosition = currentPosition = null;
      renderedProperties = null;
      clearTimeout(positionTimer);
      removeMarker();
      picker.remove();
      dialog.remove();
      root.removeEventListener("keydown", keydown, true);
      root.removeEventListener("sloi-vehicle-watch", update);
    });
    send("state");
    return { status, addAction, back, picking: () => !picker.hidden, pick,
      watchedVehicle, updatePosition, updateVehicleFrame };
  }

  root.SloiVehicleWatch = Object.freeze({ install });
})(window);
