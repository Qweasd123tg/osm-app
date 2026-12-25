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
    node.append(typeof symbol === "string" ? icon(symbol) : symbol);
    if (text) node.append(document.createTextNode(text));
    node.addEventListener("click", action);
    return node;
  }

  function splitLabel(name, subtitle = "") {
    const full = String(name || "Точка на карте").trim();
    const split = full.match(/^(.+?(?:,\s*\d+[\p{L}\d\-/]*)?),\s+([^\d].*)$/u);
    return !subtitle && split ? [split[1], split[2]] : [full, subtitle === full ? "" : subtitle];
  }
  function row({ name, subtitle, symbol, action, directions, edit, editLabel, key, directionKey = key, accessible, remove }) {
    const node = document.createElement("button");
    node.type = "button";
    node.className = "place-result place-row";
    if (key) node.dataset.searchResult = key;
    node.setAttribute("aria-label", accessible || name);
    const badge = typeof symbol !== "string" && symbol?.classList?.contains("bookmark-glyph");
    const glyph = badge ? symbol : document.createElement("span");
    glyph.classList.add("place-row-icon");
    if (!badge) glyph.append(typeof symbol === "string" ? icon(symbol) : symbol || icon("place"));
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
    if (!directions && !edit && !remove) return node;
    const line = document.createElement("div");
    line.className = "place-row-wrap";
    line.append(node);
    if (directions) {
      const route = button(directions, "Маршрут до «" + (accessible || name) + "»", "direction");
      route.classList.add("place-directions");
      route.dataset.directionKey = directionKey;
      line.append(route);
    }
    if (edit) line.append(button(edit, editLabel || "Изменить «" + name + "»", "edit"));
    if (remove) line.append(button(remove, "Удалить из истории «" + name + "»", "close"));
    return line;
  }

  function install({ storage, onRoute, onDirections, onSave, onCategoryChange, onAssign, onSelect, onPick, onStartPick, onClose, onDismiss, onEditorBack, onHaptic, onReturn }) {
    const card = $("place-card"), editor = $("save-place-form"), input = $("save-place-name");
    let current = null, role = "favorite", editing = null, confirmDelete = false;
    let timer = null;
    const isOpen = () => !card.hidden;
    const isEditing = () => isOpen() && !editor.hidden;
    const isPicking = () => !$("point-picker").hidden;
    const native = root.AndroidHost;
    const closeButton = $("place-dismiss");
    let filter = null;
    const categoryBar = document.createElement("div");
    const categoryField = document.createElement("div");
    const markerField = document.createElement("div");
    let markerEditor = null;
    const categoryLabel = document.createElement("label");
    categoryLabel.className = "bookmark-field-label";
    categoryLabel.htmlFor = "save-place-category";
    categoryLabel.textContent = "Категория места";
    const pinLabel = document.createElement("label");
    pinLabel.className = "bookmark-pin";
    const pin = document.createElement("input");
    pin.type = "checkbox"; pin.id = "save-place-pinned";
    const pinTrack = document.createElement("span");
    pinTrack.className = "bookmark-pin-track";
    pinTrack.setAttribute("aria-hidden", "true");
    pinLabel.append(pin, pinTrack, "На главный экран");
    const nameLabel = document.createElement("label");
    nameLabel.className = "bookmark-field-label";
    nameLabel.htmlFor = input.id;
    nameLabel.textContent = "Название места";
    const fields = document.createElement("div");
    fields.className = "bookmark-fields";
    editor.prepend(fields);
    fields.append($("save-place-roles"), nameLabel, input, categoryLabel, categoryField, pinLabel, markerField, $("save-place-info"));
    let applyPendingCategory = null;

    // WebView resizes the layout. Other browsers shrink just the visual viewport.
    function fitEditor() {
      if (!isEditing()) return;
      const view = root.visualViewport;
      const height = Math.floor(view?.height || root.innerHeight);
      const bottom = Math.max(0, root.innerHeight - height - (view?.offsetTop || 0));
      card.style.setProperty("--editor-height", height + "px");
      card.style.setProperty("--editor-bottom", bottom + "px");
      card.classList.toggle("is-compact", height <= 360);
      if (fields.contains(document.activeElement)) document.activeElement.scrollIntoView({ block: "nearest" });
    }
    root.visualViewport?.addEventListener("resize", fitEditor);
    root.visualViewport?.addEventListener("scroll", fitEditor);

    function categoryControls(container, value) {
      const inCard = container === categoryField;
      if (inCard) applyPendingCategory = null;
      const groups = storage.categories();
      const selected = groups.find(group => group.id === value);
      const select = document.createElement("select");
      select.id = inCard ? "save-place-category" : "bookmark-category-filter";
      select.setAttribute("aria-label", inCard ? "Категория места" : "Фильтр по категории");
      if (!inCard) select.append(new Option("Все категории", "*"));
      select.append(new Option("Без категории", ""));
      for (const group of groups) select.append(new Option(group.name, group.id));
      select.value = value ?? "*";
      select.hidden = !inCard && !groups.length;
      if (!inCard) select.addEventListener("change", () => {
        filter = select.value === "*" ? null : select.value;
        renderSaved(); onCategoryChange?.();
        $("bookmark-category-filter").focus({ preventScroll: true });
      });
      const add = button(() => editCategory(container), "Создать категорию", "add", select.hidden ? "Создать категорию" : "");
      container.className = "bookmark-categories";
      if (inCard) {
        categoryLabel.textContent = "Категория места";
        categoryLabel.htmlFor = select.id;
        const choice = document.createElement("span");
        choice.className = "journey-category-choice";
        function updateColor() {
          const color = storage.mapCategories().find(item => item.id === select.value)?.color;
          choice.style.setProperty("--category-color", color || "var(--muted)");
          markerEditor?.setCategoryColor(color);
        }
        select.addEventListener("change", updateColor);
        updateColor();
        choice.append(select);
        container.replaceChildren(choice);
      } else container.replaceChildren(select);
      if (!inCard && selected) {
        container.append(button(() => editCategory(container, selected), "Изменить категорию", "edit"));
      }
      container.append(add);
    }

    function editCategory(container, group) {
      const inCard = container === categoryField;
      const controls = document.createElement("div");
      controls.className = "bookmark-category-editor";
      const name = document.createElement("input");
      name.type = "text"; name.maxLength = 48; name.autocomplete = "off";
      name.placeholder = "Название категории"; name.setAttribute("aria-label", name.placeholder);
      name.enterKeyHint = "done"; name.dir = "auto";
      if (inCard) {
        name.id = "save-place-category-name";
        categoryLabel.htmlFor = name.id;
        categoryLabel.textContent = "Название категории";
      }
      name.value = group?.name || "";
      const error = document.createElement("div");
      error.setAttribute("role", "alert");
      name.addEventListener("input", () => { error.textContent = ""; });
      const cancel = button(backCategory, "Отменить изменение категории", "close");
      function apply(remove = false) {
        let updated;
        try {
          if (remove) storage.removeCategory(group.id);
          else updated = group ? storage.renameCategory(group.id, name.value) : storage.createCategory(name.value);
        } catch (failure) {
          error.textContent = failure.message;
          if (!remove) name.focus();
          error.scrollIntoView({ block: "nearest" });
          return false;
        }
        if (inCard) categoryControls(categoryField, updated.id);
        else filter = updated?.id ?? null;
        renderSaved(); onCategoryChange?.();
        const target = inCard ? categoryField : categoryBar;
        target.querySelector("select:not([hidden]), button").focus({ preventScroll: true });
        return true;
      }
      if (inCard) applyPendingCategory = apply;
      const accept = button(() => apply(), "Сохранить категорию", "check");
      name.addEventListener("keydown", event => {
        if (event.key === "Enter" && !event.isComposing) { event.preventDefault(); apply(); }
      });
      controls.append(name, accept, cancel);
      if (group) {
        const remove = button(() => {
          const confirm = button(() => apply(true), "Подтвердить удаление категории", "trash", "Удалить");
          confirm.classList.add("is-destructive");
          const notice = document.createElement("span");
          notice.textContent = "Закладки останутся без категории";
          controls.replaceChildren(notice, confirm, cancel, error);
          error.textContent = "";
          cancel.focus();
        }, "Удалить категорию", "trash");
        remove.classList.add("is-destructive");
        controls.append(remove);
      }
      controls.append(error);
      controls.dataset.previous = container.querySelector("select").value;
      container.replaceChildren(controls);
      name.focus(); name.select();
      if (inCard) pinLabel.scrollIntoView({ block: "nearest" });
    }

    function backCategory() {
      for (const container of [categoryField, categoryBar]) {
        const controls = container.querySelector(".bookmark-category-editor");
        if (!controls?.getClientRects().length) continue;
        categoryControls(container, container === categoryBar ? filter : controls.dataset.previous);
        container.querySelector("select:not([hidden]), button").focus({ preventScroll: true });
        return true;
      }
      return false;
    }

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
      }, saved ? "Изменить место" : "Сохранить место", saved ? "bookmark" : "bookmark_add");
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
      if (!value && editor.contains(document.activeElement)) document.activeElement.blur();
      editor.hidden = !value;
      $("place-actions").hidden = value;
      $("place-coordinates").hidden = value;
      $("place-entrances").hidden = value || !current?.entrances?.length;
      closeButton.replaceChildren(icon(value ? "back" : "close"));
      closeButton.setAttribute("aria-label", value ? "Отменить редактирование" : "Закрыть место");
      card.classList.toggle("is-editing", value);
      if (value) {
        fitEditor();
        fields.scrollTop = 0;
      } else {
        editing = null;
        markerEditor = null;
        markerField.replaceChildren();
        applyPendingCategory = null;
        input.blur();
        card.classList.remove("is-compact");
      }
      feedback();
    }
    function chooseRole(value) {
      role = value;
      markerEditor?.setFallbackIcon(role);
      input.hidden = role !== "favorite";
      nameLabel.hidden = input.hidden;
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
      pin.checked = editing?.pinned === true;
      const categoryId = editing?.categoryId ?? filter ?? "";
      markerEditor = root.SloiBookmarkStyle.editor({ marker: editing?.marker,
        fallbackIcon: preferred || editing?.role || "favorite",
        categoryColor: storage.mapCategories().find(group => group.id === categoryId)?.color });
      markerField.replaceChildren(markerEditor.element);
      categoryControls(categoryField, categoryId);
      chooseRole(preferred || editing?.role || "favorite");
      if (!input.hidden) { input.focus({ preventScroll: true }); input.select(); }
      else $("submit-place").focus({ preventScroll: true });
    }
    editor.noValidate = true;
    input.addEventListener("input", () => feedback());
    editor.addEventListener("submit", event => {
      event.preventDefault();
      if (!isEditing() || !current) return;
      if (role === "favorite" && !input.value.trim()) { feedback("Введите название", true); input.focus(); return; }
      // The main action also accepts the inline category. Once created, its
      // selected ID survives a failed place write, so retry cannot duplicate it.
      if (applyPendingCategory && !applyPendingCategory()) return;
      try {
        const item = storage.save({
          id: editing?.id, role, name: input.value, address: editing?.address || current.address || current.name,
          latitude: current.latitude, longitude: current.longitude,
          categoryId: $("save-place-category").value, pinned: pin.checked, marker: markerEditor.value(),
        }, { replaceRole: !$("save-place-info").hidden });
        if (filter !== null && filter !== item.categoryId) {
          filter = item.categoryId || null;
          onCategoryChange?.();
        }
        Object.assign(current, item);
        if (!item.marker) delete current.marker;
        toggleEditor(false); refresh(); onSave(current); onHaptic();
        $("place-actions").querySelector(".place-bookmark")?.focus({ preventScroll: true });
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
        delete current.categoryId; delete current.pinned; delete current.marker;
        toggleEditor(false); refresh(); onSave(current); feedback("Закладка удалена");
        $("place-actions").querySelector(".place-bookmark")?.focus({ preventScroll: true });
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
    function back({ dismissEditor = false } = {}) {
      if (backCategory()) return true;
      if (isPicking()) { hidePicker(); onReturn(); return true; }
      if (isEditing() && !dismissEditor) {
        toggleEditor(false); refresh();
        $("place-actions").querySelector(".place-bookmark")?.focus({ preventScroll: true });
        return true;
      }
      if (isOpen()) { const dismissed = current; close(); onDismiss?.(dismissed); return true; }
      return false;
    }
    closeButton.addEventListener("click", () => isEditing() && onEditorBack ? onEditorBack() : back());
    $("picker-cancel").addEventListener("click", back);
    $("picker-confirm").addEventListener("click", onPick);
    function shortcuts(node, showPick = true) {
      node.replaceChildren();
      const list = storage.list();
      const colors = new Map(storage.mapCategories().map(group => [group.id, group.color]));
      for (const key of ["home", "work"]) {
        const item = list.find(point => point.role === key);
        const action = item ? () => onSelect(item) : () => onAssign(key);
        const symbol = item ? root.SloiBookmarkStyle.badge(item, key, colors.get(item.categoryId)) : key;
        const control = button(action, item ? roles[key] : "Указать " + roles[key].toLowerCase(), symbol, roles[key]);
        control.dataset.shortcut = key;
        if (!item) { control.classList.add("is-unset"); control.append(icon("add")); }
        node.append(control);
      }
      if (showPick) node.append(button(onStartPick, "Выбрать на карте", "map", "На карте"));
    }
    function renderSaved() {
      const list = $("saved-places-list"), entries = storage.list();
      const groups = new Map(storage.mapCategories().map(group => [group.id, group]));
      if (filter && !groups.has(filter)) filter = null;
      categoryControls(categoryBar, filter);
      const children = [categoryBar];
      for (const entry of entries) {
        if (filter !== null && filter !== entry.categoryId) continue;
        const group = groups.get(entry.categoryId);
        const category = filter === null && entry.categoryId && group?.name;
        const subtitle = [category, entry.address || coordinates(entry)].filter(Boolean).join(" · ");
        const symbol = root.SloiBookmarkStyle.badge(entry, entry.role, group?.color);
        const saved = row({ name: entry.name, subtitle, symbol,
          accessible: [entry.name, category, entry.address].filter(Boolean).join(", "),
          directionKey: "saved:" + entry.id, directions: onDirections && (() => onDirections(entry)),
          action: () => onSelect(entry), edit: () => onSelect(entry, { edit: true }) });
        saved.style.setProperty("--bookmark-color", entry.marker?.color || group?.color || "var(--accent)");
        children.push(saved);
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
      renderSaved, backCategory, categoryFilter: () => filter, actions, isCurrent: place => current && samePoint(current, place) });
  }

  root.SloiPlacesUI = Object.freeze({ install, row, splitLabel });
})(typeof window !== "undefined" ? window : globalThis);
