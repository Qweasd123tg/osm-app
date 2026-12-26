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

  function symbol(kind, className) {
    const svg = root.SloiRouteSymbols?.create(kind, className) || root.SloiIcons.create(kind);
    svg.setAttribute("class", className);
    return svg;
  }

  function iconButton(className, icon, label, action) {
    const button = node("button", className);
    button.type = "button";
    button.setAttribute("aria-label", label);
    button.append(symbol(icon, "trip-list-icon"));
    button.addEventListener("click", action);
    return button;
  }

  const searchLabels = new WeakMap();
  function matchTrip(route, terms) {
    if (!terms.length) return true;
    if (!searchLabels.has(route)) {
      searchLabels.set(route, rides(route).map(leg => words(`${vehicleName(leg)} ${leg.routeNumber || ""}`)));
    }
    // Match the type and number of the same leg. Route labels are fixed
    // for a planned departure and can be reused throughout the search.
    return searchLabels.get(route).some(labels => terms.every(term => labels.some(label => label.startsWith(term))));
  }

  function createTripFilter() {
    let source = null, query = "", terms = [], matches = [];
    function search(routes, text) {
      if (routes === source && text === query) return matches;
      const nextTerms = words(text);
      const sameSource = routes === source;
      const sameTerms = nextTerms.length === terms.length && nextTerms.every((term, index) => term === terms[index]);
      if (!sameSource || !sameTerms) {
        // Every result matching the new, more specific terms must also
        // have matched the previous terms. Recheck just those candidates.
        // Backspacing and newly arrived routes restore the full scan.
        const narrower = sameSource && terms.every(term => nextTerms.some(next => next.startsWith(term)));
        matches = nextTerms.length ? (narrower ? matches : routes).filter(route => matchTrip(route, nextTerms)) : routes;
      }
      source = routes; query = text; terms = nextTerms;
      return matches;
    }
    function clear() { source = null; query = ""; terms = []; matches = []; }
    return Object.freeze({ search, clear });
  }

  function sameOrder(a, b) {
    return a === b || (a.length === b.length && a.every((route, index) => route === b[index]));
  }

  function setHidden(element, value) {
    if (element.hidden !== value) element.hidden = value;
  }

  function setText(element, value) {
    if (element.textContent !== value) element.textContent = value;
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
    const overview = node("span", "trip-list-route-overview");
    const length = root.SloiRoutingUI.duration(route.duration);
    overview.append(node("strong", "trip-list-duration", route.local ? "≈ " + length : length));
    if (Number.isFinite(route.arrivalTime)) {
      overview.append(node("span", "trip-list-arrival", "К " + time.format(route.arrivalTime)));
    }
    if (Number.isFinite(route.distance) && route.distance >= 0) {
      const totalDistance = root.SloiRoutingUI.distance(route.distance);
      const distance = node("span", "trip-list-distance", totalDistance);
      distance.setAttribute("aria-label", "Весь путь " + totalDistance);
      distance.title = "Общая длина пути";
      overview.append(distance);
    }
    head.append(overview, symbol("next", "trip-list-arrow"));
    button.append(head);

    const lines = node("span", "trip-list-lines");
    for (const leg of rides(route)) {
      if (lines.childElementCount) lines.append(symbol("next", "trip-list-transfer"));
      const type = vehicleType(leg), chip = node("span", "trip-list-line");
      chip.dataset.type = type;
      const icon = root.SloiRouteSymbols?.create(type, "trip-list-icon")
        || root.SloiTransportSymbols.create(type === "subway" ? "metro-plain" : type)
        || symbol("route", "trip-list-icon");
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

    const timeline = root.SloiTripTimeline?.create(route);
    if (timeline) {
      const track = node("span", "trip-list-timeline");
      track.append(timeline);
      button.append(track);
    }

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
    query.placeholder = "Номер или вид транспорта";
    query.setAttribute("aria-label", "Найти номер маршрута");
    query.autocomplete = "off";
    const clear = iconButton("trip-list-clear", "close", "Очистить поиск", () => {
      query.value = "";
      query.focus({ preventScroll: true });
      searchChanged();
    });
    clear.hidden = true;
    search.append(symbol("search", "trip-list-icon"), query, clear);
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

    let routes = [], routeSet = new Set(), busy = false, partial = false, opener = null, disposed = false;
    const filter = createTripFilter();
    let displayed = [];
    let resetScroll = false;
    let rows = new WeakMap();
    let outsidePress = false;
    const hold = root.SloiSearch.holdResults(list, render);

    function renderRows(visible, reset) {
      const focused = list.contains(document.activeElement) ? document.activeElement : null;
      const scrollTop = reset ? 0 : scroll.scrollTop;
      // Preserve the first visible row and its position when faster trips
      // arrive above it. A binary search avoids measuring every row above it.
      let anchor, anchorOffset = 0;
      const visibleSet = new Set(visible);
      if (!reset && scrollTop > 0) {
        const top = scroll.getBoundingClientRect().top;
        let low = 0, high = displayed.length;
        while (low < high) {
          const middle = Math.floor((low + high) / 2);
          if (rows.get(displayed[middle]).getBoundingClientRect().bottom <= top) low = middle + 1;
          else high = middle;
        }
        for (; low < displayed.length; low++) {
          if (!visibleSet.has(displayed[low])) continue;
          anchor = rows.get(displayed[low]);
          anchorOffset = anchor.getBoundingClientRect().top - top;
          break;
        }
      }
      // Remove excluded routes before reconciling order. Filtering out a
      // row must not detach and reinsert all the rows that followed it.
      for (const route of displayed) {
        if (!visibleSet.has(route)) rows.get(route).remove();
      }
      let cursor = list.firstElementChild;
      // Build consecutive new or filtered-out rows off the live list and
      // insert them together. Existing rows stay attached whenever possible.
      const detached = document.createDocumentFragment();
      for (const route of visible) {
        let row = rows.get(route);
        if (!row) {
          row = createRow(route, selected => {
            if (routeSet.has(selected)) onChoose(selected);
          });
          rows.set(route, row);
        }
        if (row.parentNode !== list) {
          detached.append(row);
          continue;
        }
        if (detached.childElementCount) list.insertBefore(detached, cursor);
        if (row !== cursor) list.insertBefore(row, cursor);
        cursor = row.nextElementSibling;
      }
      if (detached.childElementCount) list.append(detached);
      displayed = visible;

      if (focused && focused.isConnected) {
        if (document.activeElement !== focused) focused.focus({ preventScroll: true });
      } else if (focused) closeButton.focus({ preventScroll: true });
      if (reset) scroll.scrollTop = 0;
      else if (anchor) scroll.scrollTop += anchor.getBoundingClientRect().top - scroll.getBoundingClientRect().top - anchorOffset;
      else scroll.scrollTop = scrollTop;
    }

    function render({ reset = false } = {}) {
      if (!dialog.open) return;
      reset ||= resetScroll;
      resetScroll = false;
      const searched = query.value.trim();
      const filtered = filter.search(routes, searched);
      if (!sameOrder(displayed, filtered)) renderRows(filtered, reset);
      else if (reset) scroll.scrollTop = 0;

      // A final progress update is common even without new routes. It has
      // no reason to touch the rows or synchronously read their geometry.
      const total = "Найдено " + routes.length;
      setText(count, searched ? `${filtered.length} из ${routes.length}` : total);
      setHidden(loading, !busy);
      setHidden(warning, !partial);
      setHidden(clear, !query.value);
      setHidden(empty, !!filtered.length);
      if (!filtered.length) setText(empty, busy ? "Варианты ещё загружаются…" : searched
        ? "Маршруты с таким номером не найдены" : "Подходящие варианты не найдены");
    }

    function searchChanged() {
      hold.reset();
      render({ reset: true });
    }

    function update(nextRoutes, options = {}) {
      if (disposed) return;
      const changed = !sameOrder(routes, nextRoutes);
      let reset = false;
      if (changed) {
        const next = new Set(nextRoutes);
        reset = routes.length > 0 && !routes.some(route => next.has(route));
        // Keep an owned ordering snapshot. A producer can sort its array
        // in place before publishing the next batch.
        routes = nextRoutes.slice();
        routeSet = next;
      }
      busy = Boolean(options.busy);
      partial = Boolean(options.partial);
      if (!routes.length && !dialog.open) {
        hold.reset();
        list.replaceChildren();
        rows = new WeakMap();
        displayed = []; filter.clear();
        query.value = ""; resetScroll = true;
        return;
      }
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
      rows = new WeakMap();
      routes = []; routeSet.clear(); displayed = []; filter.clear();
      dialog.remove();
    }
    return Object.freeze({ open, update, isOpen: () => dialog.open, close, dispose });
  }

  root.SloiTripList = Object.freeze({ install, createTripFilter });
})(window);
