(function (root) {
  "use strict";

  const $ = id => document.getElementById(id);
  const icon = name => root.SloiIcons.create(name);
  const { roles, coordinates, permalink, samePoint } = root.SloiSavedPlaces;

  function button(action, label, symbol, text = "") {
    const node = document.createElement("button");
    node.type = "button";
    node.className = text ? "text-action" : "icon-button";
    node.setAttribute("aria-label", label);
    node.title = label;
    node.append(icon(symbol));
    if (text) node.append(document.createTextNode(text));
    node.addEventListener("click", action);
    return node;
  }

  function splitLabel(name, subtitle = "") {
    const full = String(name || "Точка на карте").trim();
    const split = full.match(/^(.+?(?:,\s*\d+[\p{L}\d\-/]*)?),\s+([^\d].*)$/u);
    return !subtitle && split ? [split[1], split[2]] : [full, subtitle === full ? "" : subtitle];
  }
  function row({ name, subtitle, symbol, action, edit, editLabel, key, accessible, remove }) {
    const node = document.createElement("button");
    node.type = "button";
    node.className = "place-result place-row";
    if (key) node.dataset.searchResult = key;
    node.setAttribute("aria-label", accessible || name);
    const glyph = document.createElement("span");
    glyph.className = "place-row-icon";
    glyph.append(typeof symbol === "string" ? icon(symbol) : symbol || icon("place"));
    const label = document.createElement("span");
    label.className = "place-row-label";
    const [title, detail] = splitLabel(name, subtitle);
    const strong = document.createElement("strong");
    strong.textContent = title; strong.dir = "auto"; label.append(strong);
    if (detail) {
      const sub = document.createElement("small");
      sub.textContent = detail; sub.dir = "auto"; label.append(sub);
    }
    node.append(glyph, label);
    node.addEventListener("click", action);
    if (!edit && !remove) return node;
    const line = document.createElement("div");
    line.className = "place-row-wrap";
    line.append(node, edit ? button(edit, editLabel || "Изменить «" + name + "»", "edit")
      : button(remove, "Удалить из истории «" + name + "»", "close"));
    return line;
  }

  function install({ storage, onRoute, onSave, onAssign, onSelect, onPick, onStartPick, onClose, onDismiss, onHaptic, onReturn }) {
    const card = $("place-card"), editor = $("save-place-form"), input = $("save-place-name");
    let current = null, role = "favorite", editing = null, confirmDelete = false;
    let timer = null;
    const isOpen = () => !card.hidden;
    const isEditing = () => isOpen() && !editor.hidden;
    const isPicking = () => !$("point-picker").hidden;
    const native = root.AndroidHost;
    const closeButton = $("place-dismiss");
    new ResizeObserver(() => {
      if (!card.hidden) document.body.style.setProperty("--place-height", card.offsetHeight + "px");
    }).observe(card);
    closeButton.append(icon("close"));
    $("picker-cancel").append(icon("close"));
    $("place-coordinates").addEventListener("click", async () => {
      const place = current;
      if (!place) return;
      try {
        if (native?.copyCoordinates) native.copyCoordinates(place.latitude, place.longitude);
        else await navigator.clipboard.writeText(coordinates(place));
        if (current === place) feedback("Координаты скопированы");
      } catch (_) { if (current === place) feedback("Не удалось скопировать", true); }
    });

    function feedback(text = "", error = false) {
      clearTimeout(timer);
      $("place-feedback").textContent = text;
      $("place-feedback").classList.toggle("is-error", error);
      $("place-coordinates").hidden = isEditing() || Boolean(text && !error);
      if (text && !error) timer = setTimeout(() => feedback(), 2400);
    }
    async function share(place) {
      try {
        if (native?.sharePlace) {
          native.sharePlace(place.name.slice(0, 240), place.latitude, place.longitude);
        } else if (navigator.share) {
          await navigator.share({ title: place.name, text: place.name, url: permalink(place) });
        } else {
          await navigator.clipboard.writeText(permalink(place));
          if (current === place) feedback("Ссылка скопирована");
        }
      } catch (error) {
        if (error?.name !== "AbortError" && current === place) feedback("Не удалось поделиться местом", true);
      }
    }

    function actions(container, place, compact = false) {
      const saved = storage.find(place);
      const to = button(() => onRoute(place, "to"), "Сюда", "direction", "Сюда");
      to.classList.add("place-to");
      const from = button(() => onRoute(place, "from"), "Отсюда", "from", compact ? "" : "Отсюда");
      const save = button(() => {
        if (compact) onSelect(place, { edit: true, move: false });
        else startEdit();
      }, saved ? "Изменить место" : "Сохранить место", "bookmark");
      save.setAttribute("aria-pressed", String(Boolean(saved)));
      save.classList.add("place-bookmark");
      container.replaceChildren(to, from, save);
      if (!compact) container.append(button(() => share(place), "Поделиться местом", "share"));
    }

    function updateTitle() {
      const [title, subtitle] = splitLabel(current.name, current.address || current.subtitle || "");
      $("place-title").textContent = title;
      $("place-subtitle").textContent = subtitle;
      $("place-subtitle").hidden = !subtitle;
      $("place-coordinates").replaceChildren(document.createTextNode(coordinates(current)), icon("copy"));
      const strip = $("place-entrances");
      strip.replaceChildren();
      const entrances = current.entrances || [];
      strip.hidden = !entrances.length || isEditing();
      if (!strip.hidden) {
        const numeric = new Intl.Collator("ru", { numeric: true });
        const sorted = [...entrances].sort((a, b) => Number(!a.ref) - Number(!b.ref) || numeric.compare(a.ref || "", b.ref || ""));
        for (const entrance of sorted) {
          const [longitude, latitude] = entrance.coordinates;
          const distance = Math.round(111195 * Math.hypot(latitude - current.latitude, (longitude - current.longitude) * .5));
          const kind = entrance.entranceType === "entrance" ? "Вход" : entrance.entranceType === "exit" ? "Выход" : "Вход/выход";
          const label = kind + (entrance.ref ? " №" + entrance.ref : " · " + distance + " м");
          const control = document.createElement("button");
          control.type = "button";
          control.setAttribute("aria-label", label);
          control.title = label;
          control.textContent = entrance.ref && !entrance.entranceType ? "№" + entrance.ref : label;
          control.addEventListener("click", () => onSelect({ name: entrance.name + ", " + label,
            latitude, longitude, kind: "metro_entrance" }, { zoom: 17.5, duration: 380 }));
          strip.append(control);
        }
      }
    }
    function refresh() {
      if (!current) return;
      updateTitle();
      if (!isEditing()) actions($("place-actions"), current);
    }
    function toggleEditor(value) {
      editor.hidden = !value;
      $("place-actions").hidden = value;
      $("place-coordinates").hidden = value;
      $("place-entrances").hidden = value || !current?.entrances?.length;
      closeButton.replaceChildren(icon(value ? "back" : "close"));
      closeButton.setAttribute("aria-label", value ? "Отменить редактирование" : "Закрыть место");
      card.classList.toggle("is-editing", value);
      if (!value) { editing = null; input.blur(); }
      feedback();
    }
    function chooseRole(value) {
      role = value;
      input.hidden = role !== "favorite";
      input.disabled = input.hidden;
      const other = role !== "favorite" && storage.list().find(item => item.id !== editing?.id && item.role === role);
      const note = $("save-place-info");
      note.hidden = !other;
      note.textContent = other ? "Сейчас — " + (other.address || coordinates(other)) : "";
      $("submit-place").textContent = other ? "Заменить" : "Сохранить";
      confirmDelete = false;
      $("remove-place").textContent = "Удалить";
      for (const node of $("save-place-roles").children) node.setAttribute("aria-pressed", String(node.dataset.role === role));
    }
    for (const key of ["favorite", "home", "work"]) {
      const node = document.createElement("button");
      node.type = "button"; node.dataset.role = key; node.textContent = roles[key];
      node.addEventListener("click", () => chooseRole(key));
      $("save-place-roles").append(node);
    }
    function startEdit(preferred) {
      if (!current) return;
      editing = storage.find(current);
      toggleEditor(true);
      const label = current.address || current.name;
      input.value = (editing?.role === "favorite" ? editing.name : label.length > 42 ? splitLabel(label)[0] : label).slice(0, 80);
      $("remove-place").hidden = !editing;
      chooseRole(preferred || editing?.role || "favorite");
      if (!input.hidden) { input.focus({ preventScroll: true }); input.select(); }
      else $("submit-place").focus({ preventScroll: true });
    }
    editor.addEventListener("submit", event => {
      event.preventDefault();
      if (!isEditing() || !current) return;
      if (role === "favorite" && !input.value.trim()) { feedback("Введите название", true); input.focus(); return; }
      try {
        const item = storage.save({
          id: editing?.id, role, name: input.value, address: editing?.address || current.address || current.name,
          latitude: current.latitude, longitude: current.longitude,
        }, { replaceRole: !$("save-place-info").hidden });
        Object.assign(current, item);
        toggleEditor(false); refresh(); onSave(current); onHaptic();
        feedback("Место сохранено");
      } catch (error) { feedback(error.message, true); }
    });
    $("remove-place").addEventListener("click", () => {
      if (!isEditing() || !editing) return;
      if (!confirmDelete) {
        confirmDelete = true; $("remove-place").textContent = "Точно удалить?";
        return;
      }
      try {
        storage.remove(editing.id);
        current.name = editing.address || editing.name;
        delete current.id; delete current.role; delete current.address;
        toggleEditor(false); refresh(); onSave(current); feedback("Удалено из избранного");
      } catch (error) { feedback(error.message, true); }
    });

    function open(place, { edit = false, role } = {}) {
      hidePicker();
      current = place;
      card.hidden = false;
      document.body.classList.add("has-place");
      toggleEditor(false); refresh();
      if (edit) startEdit(role);
    }
    function close() {
      if (!isOpen()) return;
      toggleEditor(false);
      card.hidden = true;
      document.body.classList.remove("has-place");
      current = null;
      onClose?.();
    }
    function hidePicker() {
      $("point-picker").hidden = true;
      document.body.classList.remove("is-point-picking");
    }
    function startPicker() {
      close(); $("point-picker").hidden = false;
      document.body.classList.add("is-point-picking");
    }
    function back() {
      if (isPicking()) { hidePicker(); onReturn(); return true; }
      if (isEditing()) { toggleEditor(false); refresh(); return true; }
      if (isOpen()) { const dismissed = current; close(); onDismiss?.(dismissed); return true; }
      return false;
    }
    closeButton.addEventListener("click", back);
    $("picker-cancel").addEventListener("click", back);
    $("picker-confirm").addEventListener("click", onPick);
    function shortcuts(node, showPick = true) {
      node.replaceChildren();
      const list = storage.list();
      for (const key of ["home", "work"]) {
        const item = list.find(point => point.role === key);
        const action = item ? () => onSelect(item) : () => onAssign(key);
        const control = button(action, item ? roles[key] : "Указать " + roles[key].toLowerCase(), key, roles[key]);
        control.dataset.shortcut = key;
        if (!item) { control.classList.add("is-unset"); control.append(icon("add")); }
        node.append(control);
      }
      if (showPick) node.append(button(onStartPick, "Выбрать на карте", "map", "На карте"));
    }
    function renderSaved() {
      const list = $("saved-places-list"), entries = storage.list();
      const children = [];
      for (const entry of entries) {
        children.push(row({ name: entry.name, subtitle: entry.address || coordinates(entry), symbol: entry.role,
          accessible: [entry.name, entry.address].filter(Boolean).join(", "),
          action: () => onSelect(entry), edit: () => onSelect(entry, { edit: true }) }));
      }
      if (storage.loadError) {
        const notice = document.createElement("p");
        notice.className = "is-error"; notice.textContent = "Не удалось открыть сохранённые места";
        children.push(notice);
      }
      const add = button(() => onAssign("favorite"), "Добавить место", "add", "Добавить место");
      add.id = "add-saved-place";
      list.replaceChildren(...children, add);
      shortcuts($("search-shortcuts"));
    }
    return Object.freeze({ open, close, refresh, back, isOpen, isEditing, isPicking, startPicker, hidePicker,
      renderSaved, actions, isCurrent: place => current && samePoint(current, place) });
  }

  root.SloiPlacesUI = Object.freeze({ install, row, splitLabel });
})(typeof window !== "undefined" ? window : globalThis);
