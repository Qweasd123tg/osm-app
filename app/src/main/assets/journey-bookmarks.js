(function (root) {
  "use strict";

  const key = "sloi-saved-journeys";
  const limit = 192 * 1024;
  const modes = { walk: "Пешком", bicycle: "На велосипеде", transit: "Общественный транспорт" };
  const types = ["bus", "tram", "trolley", "subway"];
  const sorts = { recommended: "", walk: "Меньше пешком", transfers: "Меньше пересадок", duration: "Быстрее" };
  const validId = id => typeof id === "string" && /^[a-zA-Z0-9_-]{1,64}$/.test(id);
  const clean = (s, n) => typeof s === "string" ? s.trim().replace(/\s+/g, " ").slice(0, n).replace(/[\uD800-\uDBFF]$/, "") : "";
  const fits = text => typeof text === "string" && text.length <= limit && new TextEncoder().encode(text).length <= limit;

  function point(p) {
    if (!Number.isFinite(p?.latitude) || Math.abs(p.latitude) > 85
      || !Number.isFinite(p.longitude) || Math.abs(p.longitude) > 180) return null;
    return { longitude: p.longitude, latitude: p.latitude, name: clean(p.name, 160) || "Точка на карте" };
  }

  // A null start is a request for a new location fix, never a cached GPS point.
  // Rebuild from an allowlist so geometry and departure times cannot leak in.
  function journey(value) {
    if (typeof value?.mode !== "string" || !Object.hasOwn(modes, value.mode)) return null;
    const from = point(value.from), to = point(value.to);
    if ((!from && value.from !== null) || !to) return null;
    const p = value.preferences || {};
    const sort = p.sort ?? "recommended";
    if (typeof sort !== "string" || !Object.hasOwn(sorts, sort)) return null;
    const requested = value.mode === "transit" ? p.transportTypes ?? types : types;
    if (!Array.isArray(requested) || !requested.length || requested.some(type => !types.includes(type))) return null;
    const preferences = { directOnly: value.mode === "transit" && p.directOnly === true,
      transportTypes: types.filter(type => requested.includes(type)), sort };
    if (value.mode === "transit" && p.localOnly === true) preferences.localOnly = true;
    return { from, to, mode: value.mode, preferences };
  }

  function record(value) {
    const draft = journey(value);
    const name = clean(value?.name, 100);
    if (!draft || !name || !validId(value.id)) return null;
    const marker = root.SloiBookmarkStyle?.normalize(value.marker);
    return { id: value.id, name, categoryId: validId(value.categoryId) ? value.categoryId : "",
      pinned: value.pinned === true, ...draft, ...(marker ? { marker } : {}) };
  }

  const samePoint = (a, b) => a === b || !!(a && b && Math.abs(a.latitude - b.latitude) < .000005
    && Math.abs(a.longitude - b.longitude) < .000005);
  function same(a, b) {
    return a.mode === b.mode && samePoint(a.from, b.from) && samePoint(a.to, b.to)
      && a.preferences.localOnly === b.preferences.localOnly
      && a.preferences.sort === b.preferences.sort && a.preferences.directOnly === b.preferences.directOnly
      && a.preferences.transportTypes.join() === b.preferences.transportTypes.join();
  }

  function create({ storage, onChange } = {}) {
    let entries = [], loadError = false;
    try {
      const raw = storage?.getItem(key);
      if (raw != null) {
        if (!fits(raw)) throw new Error();
        const data = JSON.parse(raw);
        if (data?.version !== 1 || !Array.isArray(data.journeys)) throw new Error();
        for (const value of data.journeys) {
          const item = record(value);
          if (item && !entries.some(other => other.id === item.id || same(item, other))) entries.push(item);
        }
      }
    } catch (_) { loadError = true; }

    function commit(next) {
      if (loadError) throw new Error("Не удалось прочитать сохранённые маршруты");
      const text = JSON.stringify({ version: 1, journeys: next });
      if (!fits(text)) throw new Error("Нет места для маршрута. Удалите ненужные закладки");
      try { storage.setItem(key, text); }
      catch (_) { throw new Error("Не удалось сохранить изменения на устройстве"); }
      entries = next;
      try { onChange?.(); } catch (_) { /* The write has already succeeded. */ }
    }
    function find(value) {
      const draft = journey(value);
      return draft && record(entries.find(item => same(item, draft)));
    }
    function save(value) {
      const existing = find(value);
      const id = existing?.id || root.crypto?.randomUUID?.() || ("j" + Date.now().toString(36) + Math.random().toString(36).slice(2));
      const item = record({ ...existing, ...value, id });
      if (!item) throw new Error("Проверьте название и параметры маршрута");
      if (value.id && value.id !== id) throw new Error("Маршрут изменился. Откройте его снова");
      commit([item, ...entries.filter(other => other.id !== id)]);
      return record(item);
    }
    function remove(id) {
      const next = entries.filter(item => item.id !== id);
      if (next.length !== entries.length) commit(next);
    }
    function setPinned(id, pinned) {
      const existing = entries.find(item => item.id === id);
      if (!existing || typeof pinned !== "boolean") return false;
      if (existing.pinned !== pinned) commit(entries.map(item => item === existing ? { ...item, pinned } : item));
      return true;
    }
    function reconcileCategories(ids) {
      const missing = item => item.categoryId && !ids.has(item.categoryId);
      if (entries.some(missing)) commit(entries.map(item => missing(item) ? { ...item, categoryId: "" } : item));
    }
    return Object.freeze({ list: () => entries.map(record), find, save, remove, setPinned, reconcileCategories, loadError });
  }

  function node(tag, className, text) {
    const el = document.createElement(tag);
    if (className) el.className = className;
    if (text) el.textContent = text;
    return el;
  }
  function install({ store, container, categories, mapCategories, createCategory, onOpen, onChange }) {
    let filter = null, editor = null, closingDialog = null;
    const catalog = () => new Map(categories().map(item => [item.id, item.name]));
    function refresh(categoryId = null) {
      const names = catalog(), rows = [];
      const colors = new Map((mapCategories?.() || []).map(group => [group.id, group.color]));
      filter = categoryId === null || names.has(categoryId) ? categoryId : "";
      let problem = store.loadError ? "Не удалось прочитать сохранённые маршруты" : "";
      try { store.reconcileCategories(names); }
      catch (error) { problem = error.message; }
      for (const item of store.list()) {
        const category = names.get(item.categoryId);
        if (filter !== null && filter !== (category ? item.categoryId : "")) continue;
        const subtitle = [modes[item.mode], item.preferences.localOnly && "Без сети", item.preferences.directOnly && "Без пересадок",
          sorts[item.preferences.sort], category, item.pinned && "На главном экране"].filter(Boolean).join(" · ");
        const color = colors.get(item.categoryId);
        const symbol = root.SloiBookmarkStyle.badge(item, "route", color);
        const row = root.SloiPlacesUI.row({ name: item.name, subtitle, symbol,
          accessible: item.name + ", " + subtitle, action: () => onOpen(item),
          edit: () => edit(item, row.querySelector(".icon-button")), editLabel: "Изменить маршрут «" + item.name + "»" });
        row.dataset.journeyId = item.id;
        row.style.setProperty("--bookmark-color", item.marker?.color || color || "var(--accent)");
        rows.push(row);
      }
      if (problem) rows.push(node("p", "is-error", problem));
      container.hidden = !rows.length;
      container.replaceChildren(...(rows.length ? [node("h3", "section-label", "Маршруты"), ...rows] : []));
    }

    function back() {
      if (!editor) return false;
      editor.cancel();
      return true;
    }

    function edit(value, opener = document.activeElement) {
      const draft = journey(value);
      if (!draft) return false;
      editor?.close();
      closingDialog?.remove();
      closingDialog = null;
      const existing = store.find(draft);
      const dialog = node("dialog", "journey-editor");
      const form = node("form");
      const heading = node("h2", "", existing ? "Изменить маршрут" : "Сохранить маршрут");
      heading.id = "journey-editor-heading";
      dialog.setAttribute("aria-labelledby", heading.id);
      const header = node("header", "journey-editor-header");
      const badge = node("span", "journey-editor-badge");
      badge.append(root.SloiIcons.create("route"));
      const headerText = node("div", "journey-editor-heading");
      const context = node("p", "journey-editor-context", modes[draft.mode]);
      headerText.append(heading, context);
      header.append(badge, headerText);
      const fields = node("div", "journey-fields");
      const nameLabel = node("label", "", "Название маршрута");
      const input = node("input");
      input.maxLength = 100;
      input.enterKeyHint = "done";
      input.autocomplete = "off";
      input.dir = "auto";
      input.value = existing?.name || clean(draft.from?.name || "Моё местоположение", 48) + " → " + clean(draft.to.name, 48);
      nameLabel.append(input);
      const category = node("div", "journey-category");
      const categoryLabel = node("label", "", "Категория маршрута");
      const controls = node("div", "journey-category-controls");
      category.append(categoryLabel, controls);
      const select = node("select");
      const categoryChoice = node("span", "journey-category-choice");
      categoryChoice.append(select);
      const categoryColor = () => mapCategories?.().find(item => item.id === select.value)?.color;
      const names = catalog();
      for (const [id, text] of [["", "Без категории"], ...names]) {
        const option = node("option", "", text);
        option.value = id;
        select.append(option);
      }
      const categoryId = existing?.categoryId ?? filter;
      select.value = names.has(categoryId) ? categoryId : "";
      const markerEditor = root.SloiBookmarkStyle.editor({ marker: existing?.marker,
        fallbackIcon: "route", categoryColor: categoryColor() });
      function updateCategoryColor() {
        const color = categoryColor();
        categoryChoice.style.setProperty("--category-color", color || "var(--muted)");
        markerEditor.setCategoryColor(color);
      }
      updateCategoryColor();
      select.addEventListener("change", updateCategoryColor);
      select.id = "journey-category-select";
      categoryLabel.htmlFor = select.id;
      const categoryName = node("input");
      categoryName.id = "journey-category-name";
      categoryName.placeholder = "Например, прогулки";
      categoryName.maxLength = 48;
      categoryName.autocomplete = "off";
      categoryName.enterKeyHint = "done";
      categoryName.dir = "auto";
      function categoryButton(label, icon, action) {
        const button = node("button", "icon-button");
        button.type = "button";
        button.setAttribute("aria-label", label);
        button.append(root.SloiIcons.create(icon));
        button.addEventListener("click", action);
        return button;
      }
      const add = categoryButton("Создать категорию", "add", () => toggleCategory(true));
      const accept = categoryButton("Сохранить категорию", "check", applyCategory);
      const discard = categoryButton("Отменить изменение категории", "close", () => toggleCategory(false));
      controls.append(categoryChoice);
      if (createCategory) controls.append(add);
      const pinLabel = node("label", "journey-pin");
      const pin = node("input");
      pin.type = "checkbox";
      pin.checked = existing?.pinned === true;
      const pinTrack = node("span", "bookmark-pin-track");
      pinTrack.setAttribute("aria-hidden", "true");
      pinLabel.append(pin, pinTrack, "На главный экран");
      const feedback = node("div", "journey-error");
      feedback.setAttribute("role", "alert");
      input.addEventListener("input", () => { feedback.textContent = ""; });
      categoryName.addEventListener("input", () => { feedback.textContent = ""; });
      categoryName.addEventListener("keydown", event => {
        if (event.key !== "Enter" || event.isComposing) return;
        event.preventDefault();
        applyCategory();
      });
      const buttons = node("div", "journey-buttons");
      const remove = node("button", "icon-button");
      remove.type = "button";
      remove.setAttribute("aria-label", "Удалить маршрут");
      remove.append(root.SloiIcons.create("trash"));
      const cancel = node("button", "text-action", "Отмена");
      cancel.type = "button";
      const save = node("button", "text-action journey-submit", "Сохранить");
      save.type = "submit";
      if (existing) buttons.append(remove);
      buttons.append(cancel, save);
      fields.append(nameLabel, category, feedback, pinLabel, markerEditor.element);
      form.append(header, fields, buttons);
      dialog.append(form);
      let deleting = false, addingCategory = false;
      function toggleCategory(active) {
        addingCategory = active;
        feedback.textContent = "";
        categoryName.value = "";
        remove.hidden = active;
        categoryLabel.htmlFor = active ? categoryName.id : select.id;
        categoryLabel.textContent = active ? "Название категории" : "Категория маршрута";
        controls.classList.toggle("is-adding", active);
        if (active) controls.replaceChildren(categoryName, accept, discard);
        else controls.replaceChildren(categoryChoice, add);
        updateCategoryColor();
        (active ? categoryName : select).focus();
      }
      function applyCategory() {
        if (!addingCategory) return true;
        let created;
        try { created = createCategory(categoryName.value); }
        catch (error) {
          feedback.textContent = error.message;
          categoryName.focus();
          feedback.scrollIntoView({ block: "nearest" });
          return false;
        }
        // Keep the new option selected if the subsequent journey write fails.
        select.append(new Option(created.name, created.id));
        select.value = created.id;
        toggleCategory(false);
        onChange?.();
        return true;
      }
      function confirmDelete(value) {
        deleting = value;
        heading.textContent = value ? "Удалить маршрут «" + existing.name + "»?" : "Изменить маршрут";
        for (const field of [nameLabel, category, markerEditor.element, pinLabel, remove, context]) field.hidden = value;
        dialog.classList.toggle("is-deleting", value);
        save.textContent = value ? "Удалить" : "Сохранить";
        save.classList.toggle("is-delete", value);
        feedback.textContent = "";
        (value ? cancel : remove).focus({ preventScroll: true });
      }
      function fit() {
        const view = root.visualViewport;
        dialog.classList.toggle("is-compact", (view?.height || root.innerHeight) <= 360);
        if (!view) return;
        dialog.style.setProperty("--journey-bottom", Math.max(0, root.innerHeight - view.height - view.offsetTop) + "px");
        dialog.style.setProperty("--journey-height", view.height + "px");
        if (fields.contains(document.activeElement)) document.activeElement.scrollIntoView({ block: "nearest" });
      }
      function escape(event) {
        if (event.key !== "Escape" || event.isComposing) return;
        event.preventDefault();
        event.stopImmediatePropagation();
        back();
      }
      function restoreFocus() {
        if (opener?.isConnected && opener.getClientRects().length) opener.focus({ preventScroll: true });
        else if (existing) container.querySelector(`[data-journey-id="${existing.id}"] .icon-button`)?.focus({ preventScroll: true });
      }
      function close(restore = true) {
        root.removeEventListener("keydown", escape, true);
        root.visualViewport?.removeEventListener("resize", fit);
        root.visualViewport?.removeEventListener("scroll", fit);
        dialog.close();
        editor = null;
        if (restore) restoreFocus();
        if (root.matchMedia("(prefers-reduced-motion: reduce)").matches
          || !root.CSS?.supports("transition-behavior", "allow-discrete")) {
          dialog.remove();
        } else {
          closingDialog = dialog;
          dialog.inert = true;
          root.setTimeout(() => {
            dialog.remove();
            if (closingDialog === dialog) closingDialog = null;
          }, 210);
        }
      }
      editor = { close, cancel() {
        if (addingCategory) toggleCategory(false);
        else if (deleting) confirmDelete(false);
        else close();
      } };
      cancel.addEventListener("click", back);
      remove.addEventListener("click", () => confirmDelete(true));
      dialog.addEventListener("cancel", event => { event.preventDefault(); back(); });
      form.addEventListener("submit", event => {
        event.preventDefault();
        if (!deleting && !input.value.trim()) {
          feedback.textContent = "Введите название маршрута";
          input.focus();
          return;
        }
        if (!applyCategory()) return;
        try {
          if (deleting) store.remove(existing.id);
          else store.save({ ...draft, id: existing?.id, name: input.value,
            categoryId: catalog().has(select.value) ? select.value : "", pinned: pin.checked,
            marker: markerEditor.value() });
        } catch (error) {
          feedback.textContent = error.message;
          feedback.scrollIntoView({ block: "nearest" });
          return;
        }
        close(false);
        refresh(filter);
        onChange?.();
        restoreFocus();
      });
      document.body.append(dialog);
      root.addEventListener("keydown", escape, true);
      root.visualViewport?.addEventListener("resize", fit);
      root.visualViewport?.addEventListener("scroll", fit);
      fit();
      dialog.showModal();
      input.focus({ preventScroll: true });
      input.select();
      return true;
    }
    refresh();
    return Object.freeze({ edit, find: store.find, refresh, back,
      dispose() { editor?.close(); closingDialog?.remove(); closingDialog = null; container.replaceChildren(); container.hidden = true; } });
  }

  root.SloiJourneyBookmarks = Object.freeze({ create, install });
})(typeof window !== "undefined" ? window : globalThis);
