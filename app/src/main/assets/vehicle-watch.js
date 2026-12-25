(function (root) {
  "use strict";

  function element(tag, className, text) {
    const item = document.createElement(tag);
    item.className = className;
    if (text) item.textContent = text;
    return item;
  }
  function button(className, text, action) {
    const item = element("button", className, text);
    item.type = "button";
    item.addEventListener("click", action);
    return item;
  }
  const title = vehicle => root.SloiStopRoutes.types[vehicle.type] + " " + vehicle.number;
  const stopName = stop => root.SloiStopRoutes.displayName(stop.name) || "Остановка";
  const sameVehicle = (a, b) => a && b && a.type === b.type && a.vehicleId === b.vehicleId
    && a.routeId === b.routeId && a.number === b.number;

  function install(map) {
    const host = root.VehicleWatchHost;
    if (typeof host?.postMessage !== "function") return null;
    const send = (action, watch) => host.postMessage(JSON.stringify({ action, watch }));
    const dialog = element("dialog", "watch-dialog");
    dialog.setAttribute("aria-labelledby", "watch-title");
    const heading = element("h2", "");
    heading.id = "watch-title";
    const header = element("header", "");
    const close = button("watch-close", "", dismiss);
    close.setAttribute("aria-label", "Закрыть уведомление");
    close.append(root.SloiIcons.create("close"));
    header.append(heading, close);
    const body = element("div", "watch-body");
    const feedback = element("div", "watch-feedback");
    feedback.setAttribute("role", "status");
    dialog.append(header, body, feedback);
    const picker = element("div", "watch-picker");
    picker.hidden = true;
    picker.append(element("strong", "", "Нажмите на остановку или точку на карте"),
      button("secondary-button", "Отмена", back));
    document.body.append(dialog, picker);

    let state = {}, draft = null, loading, submitting = false;
    const status = button("watch-status", "", showActive);
    status.hidden = true;

    function dismiss() {
      loading?.abort();
      draft = null;
      submitting = false;
      dialog.close();
      setPicking(false);
    }

    function setPicking(value) {
      picker.hidden = !value;
      document.body.classList.toggle("watch-picking", value);
      if (value) {
        dialog.close();
        picker.querySelector("button").focus({ preventScroll: true });
      }
    }

    function open(vehicle) {
      heading.textContent = title(vehicle) + " · машина " + vehicle.vehicleId;
      feedback.replaceChildren();
      if (!dialog.open) dialog.showModal();
      dialog.scrollTop = 0;
    }

    function showActive() {
      if (!state.active) return;
      draft = null;
      const watch = state.watch;
      const until = state.expiresAt ? " до " + new Date(state.expiresAt).toLocaleTimeString("ru-RU", {
        hour: "2-digit", minute: "2-digit",
      }) : "";
      body.replaceChildren(element("strong", "watch-destination", watch.name),
        element("p", "", "Наблюдение включено" + until + ". Уведомим один раз в радиусе 300 м."),
        button("secondary-button", "Остановить наблюдение", () => send("stop")));
      open(watch);
      if (state.status === "unavailable") feedback.textContent = "Нет свежих данных. Повторим запрос автоматически.";
    }

    function showResult() {
      const arrived = state.status === "arrived";
      const reason = state.error || (arrived ? "Машина рядом" : "Время наблюдения истекло");
      body.replaceChildren(element("strong", "watch-destination", state.watch.name),
        element("p", "", reason + ". Наблюдение завершено."),
        button("primary-button", "Готово", dismiss));
      open(state.watch);
    }

    function update(event) {
      state = event.detail;
      const active = state.active && state.watch;
      status.hidden = !active;
      status.textContent = active ? title(active) + " → " + active.name + " · Наблюдение" : "";
      if (!dialog.open) return;
      if (submitting) {
        if (state.pending) return;
        submitting = false;
        if (state.error) {
          confirmDestination();
          feedback.textContent = state.error;
          if (state.error.includes("настройках Android") && root.AndroidHost?.openAppSettings) feedback.append(button("secondary-button", "Настройки приложения",
            () => root.AndroidHost.openAppSettings()));
          return;
        }
        if (active && sameVehicle(draft.vehicle, active)) showActive();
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
        feedback.textContent = "Включаем уведомление…";
        send("start", { ...vehicle, ...destination });
      });
      const change = button("secondary-button", "Выбрать другую точку", chooseDestination);
      body.replaceChildren(element("strong", "watch-destination", destination.name),
        element("p", "", "В течение 2 часов проверяем, когда эта машина окажется в радиусе 300 м. Нужен интернет. Если машина перестанет передавать координаты, уведомление может не прийти."));
      if (state.active) body.append(element("p", "watch-replace", "Новое уведомление заменит текущее («"
        + title(state.watch) + " → " + state.watch.name + "»)."));
      body.append(confirm, change);
      open(vehicle);
      if (!root.SloiLiveTransport.inCoverage(destination.coordinates)) {
        confirm.disabled = true;
        feedback.textContent = "Выберите точку в зоне покрытия транспорта Петербурга.";
      }
    }

    function pick(coordinates, name) {
      if (!draft) return;
      const point = coordinates.slice(0, 2);
      const label = name ? stopName({ name }) : "Точка на карте · " + point[1].toFixed(5) + ", " + point[0].toFixed(5);
      draft.destination = { name: label.slice(0, 120), coordinates: point };
      confirmDestination();
    }

    async function chooseDestination() {
      setPicking(false);
      const { vehicle } = draft;
      draft.destination = null;
      const chooseMap = button("secondary-button", "Выбрать точку на карте", () => setPicking(true));
      const list = element("div", "watch-choices");
      body.replaceChildren(chooseMap, list);
      open(vehicle);
      if (!vehicle.routeId) return;
      const controller = loading = new AbortController();
      list.textContent = "Загружаем остановки…";
      try {
        const route = await root.SloiBundledModules.loadRoute({ ...vehicle, id: vehicle.routeId },
          { signal: controller.signal, preview: false });
        if (controller.signal.aborted) return;
        const directions = route.directions.filter(item => item.stops.length);
        if (!directions.length) throw new Error();
        const switcher = element("div", "transport-route-directions");
        const stops = element("ol", "transport-route-stops");
        stops.setAttribute("aria-label", "Выберите остановку");
        function show(direction) {
          draft.direction = direction.id;
          for (const [index, control] of [...switcher.children].entries()) {
            control.setAttribute("aria-pressed", String(directions[index] === direction));
          }
          stops.replaceChildren();
          for (const stop of direction.stops) {
            const row = element("li", "");
            const select = button("transport-route-stop", "", () => pick(stop.coordinates, stop.name));
            select.append(element("span", "transport-route-stop-dot"), element("span", "", stopName(stop)));
            row.append(select);
            stops.append(row);
          }
          stops.scrollTop = 0;
        }
        for (const direction of directions) {
          const label = "→ " + stopName(direction.stops.at(-1));
          const control = button("transport-route-direction", label, () => show(direction));
          control.disabled = directions.length === 1;
          switcher.append(control);
        }
        list.style.setProperty("--route-color", route.color);
        list.replaceChildren(element("strong", "", "Или выберите остановку"), switcher, stops);
        show(directions.find(item => item.id === draft.direction) || directions[0]);
      } catch (_) {
        if (!controller.signal.aborted) list.textContent = "Не удалось загрузить остановки. Выберите точку на карте.";
      }
    }

    function addAction(content, properties, popup) {
      const vehicle = { vehicleId: String(properties.vehicleId), routeId: String(properties.routeId || ""),
        type: properties.vehicleType, number: String(properties.route) };
      const tracking = () => state.active && sameVehicle(state.watch, vehicle);
      const action = button("primary-button watch-action", "", () => {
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
