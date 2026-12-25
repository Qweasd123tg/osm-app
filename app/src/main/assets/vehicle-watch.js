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
    if (icon) item.prepend(root.SloiIcons.create(icon));
    item.addEventListener("click", action);
    return item;
  }
  const title = vehicle => root.SloiStopRoutes.types[vehicle.type] + " " + vehicle.number;
  const stopName = stop => root.SloiStopRoutes.displayName(stop.name) || "Остановка";
  const searchKey = value => value.toLocaleLowerCase("ru").replace(/ё/g, "е")
    .replace(/[^\p{L}\p{N}]+/gu, " ").trim();
  const sameVehicle = (a, b) => a && b && a.type === b.type && a.vehicleId === b.vehicleId
    && a.routeId === b.routeId && a.number === b.number;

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
    picker.append(root.SloiIcons.create("place"), pickerCopy, cancelPick);
    document.body.append(dialog, picker);

    let state = {}, draft = null, loading, submitting = false, stage = "";
    let trigger, visibleWatch;
    const status = button("watch-status", "", () => showActive(true));
    status.hidden = true;
    const statusBadge = element("span", "watch-status-badge");
    const statusCopy = element("span", "watch-status-copy");
    const statusTitle = element("strong", "");
    const statusDestination = element("span", "");
    statusCopy.append(statusTitle, statusDestination);
    status.append(statusBadge, statusCopy, root.SloiIcons.create("next"));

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
      dialog.close();
      setPicking(false);
      restoreFocus();
    }

    function setPicking(value) {
      picker.hidden = !value;
      document.body.classList.toggle("watch-picking", value);
      if (value) {
        pickerRoute.textContent = title(draft.vehicle);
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
      description.textContent = title(vehicle) + " · машина " + vehicle.vehicleId;
      badge.replaceChildren(root.SloiTransportSymbols.create(vehicle.type) || root.SloiIcons.create("stop"));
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
      mark.append(root.SloiIcons.create("place"));
      const copy = element("div", "watch-target-copy");
      copy.append(element("span", "", "Точка уведомления"), element("strong", "watch-destination", destination.name));
      row.append(mark, copy);
      return row;
    }

    function metric(label, value, icon) {
      const item = element("div", "watch-metric");
      const copy = element("span", "watch-metric-copy");
      copy.append(element("strong", "", value), element("span", "", label));
      item.append(root.SloiIcons.create(icon), copy);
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
        footer.replaceChildren(stop);
        open(watch, "active", "Наблюдение включено");
      }
      const unavailable = state.status === "unavailable";
      feedback.textContent = unavailable ? "Нет свежих данных. Повторим запрос автоматически."
        : state.status === "searching" ? "Получаем позицию машины…" : "Ожидаем приближения";
      feedback.dataset.tone = unavailable ? "warning" : "active";
    }

    function showResult() {
      loading?.abort();
      draft = null;
      const watch = state.watch;
      const arrived = state.status === "arrived";
      const reason = state.error || (arrived ? "Машина рядом" : "Время наблюдения истекло");
      const message = element("div", "watch-result");
      const mark = element("span", "watch-result-icon");
      mark.append(root.SloiIcons.create(arrived ? "check" : "history"));
      message.append(mark, element("strong", "", reason), element("p", "", "Наблюдение завершено."));
      body.replaceChildren(message, destinationSummary(watch));
      footer.replaceChildren(button("primary-button", "Готово", dismiss));
      open(watch, "result", "Уведомление");
    }

    function update(event) {
      state = event.detail;
      const active = state.active && state.watch;
      status.hidden = !active;
      if (active) {
        statusBadge.replaceChildren(root.SloiTransportSymbols.create(active.type) || root.SloiIcons.create("stop"));
        statusTitle.textContent = title(active) + " · Наблюдение";
        statusDestination.textContent = active.name;
      }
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
      search.append(root.SloiIcons.create("search"), input);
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
      const tracking = () => state.active && sameVehicle(state.watch, vehicle);
      const action = button("primary-button watch-action", "", () => {
        trigger = action;
        popup.remove();
        if (tracking()) showActive();
        else {
          draft = { vehicle, direction: Number(properties.routeDirection) };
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
      picker.remove();
      dialog.remove();
      root.removeEventListener("keydown", keydown, true);
      root.removeEventListener("sloi-vehicle-watch", update);
    });
    send("state");
    return { status, addAction, back, picking: () => !picker.hidden, pick };
  }

  root.SloiVehicleWatch = Object.freeze({ install });
})(window);
