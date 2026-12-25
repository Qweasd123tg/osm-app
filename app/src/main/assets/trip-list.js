(function (root) {
  "use strict";

  const time = new Intl.DateTimeFormat("ru-RU", { timeZone: "Europe/Moscow", hour: "2-digit", minute: "2-digit" });
  const names = { bus: "Автобус", tram: "Трамвай", trolley: "Троллейбус", subway: "Метро", train: "Поезд", ferry: "Паром" };
  const vehicleType = leg => ({ trolleybus: "trolley", metro: "subway", rail: "train" }[leg.type] || leg.type);
  const rides = route => route.legs.filter(leg => leg.mode === "transit");
  const vehicleName = leg => names[vehicleType(leg)] || leg.label || "Транспорт";
  const fold = value => String(value ?? "").toLocaleLowerCase("ru").replace(/ё/g, "е");
  const words = value => fold(value).match(/[\p{L}\p{N}]+/gu) || [];

  function node(tag, className, text) {
    const element = document.createElement(tag);
    if (className) element.className = className;
    if (text !== undefined) element.textContent = text;
    return element;
  }

  function iconButton(className, icon, label, action) {
    const button = node("button", className);
    button.type = "button";
    button.setAttribute("aria-label", label);
    button.append(root.SloiIcons.create(icon));
    button.addEventListener("click", action);
    return button;
  }

  function matchTrip(route, query) {
    const terms = words(query);
    if (!terms.length) return true;
    // Partial names and numbers work for both ordinary and lettered routes.
    return rides(route).some(leg => {
      const labels = words(`${vehicleName(leg)} ${leg.routeNumber || ""}`);
      return terms.every(term => labels.some(label => label.startsWith(term)));
    });
  }

  function transferText(count) {
    if (!count) return "Без пересадок";
    const last = count % 10, lastTwo = count % 100;
    const noun = lastTwo >= 11 && lastTwo <= 14 ? "пересадок" : last === 1 ? "пересадка" : last >= 2 && last <= 4 ? "пересадки" : "пересадок";
    return `${count} ${noun}`;
  }

  function waitText(seconds) {
    if (!Number.isFinite(seconds)) return "Ожидание неизвестно";
    if (seconds === 0) return "Без ожидания";
    if (seconds < 60) return "Ждать < 1 мин";
    return "Ждать " + root.SloiRoutingUI.duration(Math.round(seconds / 60) * 60);
  }

  function createRow(route, onChoose) {
    const item = node("li", "trip-list-item");
    const button = node("button", "trip-list-route");
    button.type = "button";
    const head = node("span", "trip-list-route-head");
    const length = root.SloiRoutingUI.duration(route.duration);
    head.append(node("strong", "trip-list-duration", route.local ? "≈ " + length : length));
    if (Number.isFinite(route.arrivalTime)) {
      head.append(node("span", "trip-list-arrival", "К " + time.format(route.arrivalTime)));
    }
    const arrow = root.SloiIcons.create("next");
    arrow.classList.add("trip-list-arrow");
    head.append(arrow);
    button.append(head);

    const lines = node("span", "trip-list-lines");
    for (const leg of rides(route)) {
      if (lines.childElementCount) lines.append(node("span", "trip-list-transfer", "›"));
      const type = vehicleType(leg), chip = node("span", "trip-list-line");
      chip.dataset.type = type;
      const icon = root.SloiTransportSymbols.create(type === "subway" ? "metro-plain" : type)
        || root.SloiIcons.create("route");
      chip.append(icon, node("span", "trip-list-number", leg.routeNumber || vehicleName(leg)));
      let label = `${vehicleName(leg)}${leg.routeNumber ? ` ${leg.routeNumber}` : ""}`;
      if (Number.isFinite(leg.boardingTime)) {
        const boarding = time.format(leg.boardingTime);
        chip.append(node("span", "trip-list-board-time", boarding));
        label += `, посадка в ${boarding}`;
      }
      chip.setAttribute("aria-label", label);
      chip.title = label;
      lines.append(chip);
    }
    button.append(lines);

    const metrics = [root.SloiRoutingUI.distance(route.walkingDistance) + " пешком · " + transferText(route.transfers),
      route.local ? "Без расписания" : waitText(route.waitSeconds)];
    const details = node("span", "trip-list-metrics");
    for (const metric of metrics) details.append(node("span", "", metric));
    button.append(details);
    button.addEventListener("click", () => onChoose(route));
    item.append(button);
    return item;
  }

  function install({ onChoose, onClose }) {
    const dialog = node("dialog", "trip-list-dialog");
    dialog.setAttribute("aria-labelledby", "trip-list-title");
    const heading = node("header", "trip-list-header");
    const title = node("h2", "", "Все варианты");
    title.id = "trip-list-title";
    const closeButton = iconButton("trip-list-close", "close", "Закрыть список вариантов", onClose);
    closeButton.autofocus = true;
    heading.append(title, closeButton);

    const controls = node("div", "trip-list-controls");
    const search = node("div", "trip-list-search");
    const query = node("input", "trip-list-query");
    query.type = "search";
    query.placeholder = "Номер маршрута, например 45";
    query.setAttribute("aria-label", "Найти номер маршрута");
    query.autocomplete = "off";
    const clear = iconButton("trip-list-clear", "close", "Очистить поиск", () => {
      query.value = "";
      query.focus({ preventScroll: true });
      searchChanged();
    });
    clear.hidden = true;
    search.append(root.SloiIcons.create("search"), query, clear);
    const summary = node("div", "trip-list-summary");
    summary.setAttribute("role", "status");
    summary.setAttribute("aria-live", "polite");
    const count = node("span", "trip-list-count");
    const loading = node("span", "trip-list-loading");
    loading.hidden = true;
    const progress = node("span", "trip-list-spinner");
    progress.setAttribute("aria-hidden", "true");
    loading.append(progress, node("span", "", "Ищем ещё…"));
    summary.append(count, loading);
    const warning = node("p", "trip-list-warning", "Часть запросов не удалась. Показаны найденные варианты.");
    warning.hidden = true;
    controls.append(search, summary, warning);

    const scroll = node("div", "trip-list-scroll");
    const list = node("ol", "trip-list-results");
    list.setAttribute("aria-label", "Найденные варианты маршрута");
    const empty = node("p", "trip-list-empty");
    empty.hidden = true;
    scroll.append(list, empty);
    dialog.append(heading, controls, scroll);
    document.body.append(dialog);

    let routes = [], busy = false, partial = false, opener = null, disposed = false;
    let resetScroll = false;
    let rows = new Map();
    let outsidePress = false;
    const hold = root.SloiSearch.holdResults(list, render);

    function render({ reset = false } = {}) {
      if (!dialog.open) return;
      reset ||= resetScroll;
      resetScroll = false;
      const visible = routes.filter(route => matchTrip(route, query.value));
      const focused = list.contains(document.activeElement) ? document.activeElement : null;
      const scrollTop = scroll.scrollTop;
      const top = scroll.getBoundingClientRect().top;
      // Preserve the first visible row and its position when faster trips
      // arrive above it. Keep the same elements for already displayed trips.
      const anchor = !reset && scrollTop > 0 && [...list.children].find(row => row.getBoundingClientRect().bottom > top);
      const anchorOffset = anchor ? anchor.getBoundingClientRect().top - top : 0;
      const nextRows = new Map();
      let cursor = list.firstElementChild;
      for (const route of visible) {
        const row = rows.get(route) || createRow(route, selected => {
          if (routes.includes(selected)) onChoose(selected);
        });
        nextRows.set(route, row);
        if (row !== cursor) list.insertBefore(row, cursor);
        cursor = row.nextElementSibling;
      }
      for (; cursor;) {
        const next = cursor.nextElementSibling;
        cursor.remove();
        cursor = next;
      }
      rows = nextRows;
      const total = "Найдено " + routes.length;
      const countText = query.value.trim() ? `${visible.length} из ${routes.length}` : total;
      if (count.textContent !== countText) count.textContent = countText;
      loading.hidden = !busy;
      warning.hidden = !partial;
      clear.hidden = !query.value;
      empty.hidden = !!visible.length;
      if (!visible.length) empty.textContent = busy ? "Варианты ещё загружаются…" : query.value.trim()
        ? "Маршруты с таким номером не найдены" : "Подходящие варианты не найдены";

      if (focused && focused.isConnected) focused.focus({ preventScroll: true });
      else if (focused) closeButton.focus({ preventScroll: true });
      if (reset) scroll.scrollTop = 0;
      else if (anchor && anchor.isConnected) scroll.scrollTop += anchor.getBoundingClientRect().top - scroll.getBoundingClientRect().top - anchorOffset;
      else scroll.scrollTop = scrollTop;
    }

    function searchChanged() {
      hold.reset();
      render({ reset: true });
    }

    function update(nextRoutes, options = {}) {
      if (disposed) return;
      const previous = routes;
      routes = nextRoutes;
      if (!routes.length && !dialog.open) {
        hold.reset();
        list.replaceChildren(); rows.clear();
        query.value = ""; resetScroll = true;
        return;
      }
      busy = Boolean(options.busy);
      partial = Boolean(options.partial);
      const next = new Set(routes);
      const reset = previous.length > 0 && !previous.some(route => next.has(route));
      if (reset) {
        query.value = "";
        resetScroll = true;
      }
      const updateOptions = { reset };
      if (!hold.defer(updateOptions)) render(updateOptions);
    }

    function open(trigger = document.activeElement) {
      if (disposed || dialog.open) return;
      opener = trigger;
      dialog.showModal();
      closeButton.focus({ preventScroll: true });
      render();
    }

    function close() {
      if (!dialog.open) return;
      hold.reset();
      dialog.close();
      if (opener?.isConnected && !opener.hidden) opener.focus({ preventScroll: true });
      opener = null;
    }

    const outside = event => {
      if (event.target !== dialog) return false;
      const rect = dialog.getBoundingClientRect();
      return event.clientX < rect.left || event.clientX > rect.right || event.clientY < rect.top || event.clientY > rect.bottom;
    };
    query.addEventListener("input", searchChanged);
    dialog.addEventListener("cancel", event => { event.preventDefault(); onClose(); });
    dialog.addEventListener("pointerdown", event => { outsidePress = outside(event); });
    dialog.addEventListener("click", event => { if (outsidePress && outside(event)) onClose(); outsidePress = false; });
    function dispose() {
      close();
      disposed = true;
      hold.dispose();
      rows.clear();
      dialog.remove();
    }
    return Object.freeze({ open, update, isOpen: () => dialog.open, close, dispose });
  }

  root.SloiTripList = Object.freeze({ install });
})(window);
