(function (root) {
  "use strict";

  function install({ host, callbacks, formatBytes, countLabel, onChange }) {
    if (!host?.transitPackAction || !host?.getTransitPackState) return;
    const get = id => document.getElementById("transit-pack" + (id ? "-" + id : ""));
    const section = get(), status = get("status"), progress = get("progress");
    const download = get("download"), choose = get("import"), remove = get("remove");
    let state = { phase: "idle" }, confirm;
    const phases = { restore: "Проверяю пакет", download: "Скачиваю", import: "Читаю ZIP", build: "Готовлю схемы", delete: "Удаляю", choose: "Выбор файла" };
    function disarm() { clearTimeout(confirm); confirm = null; remove.textContent = "Удалить"; }
    function render() {
      const { record, error, phase, done, total } = state;
      const busy = Object.hasOwn(phases, phase);
      const cancellable = ["download", "import", "build"].includes(phase);
      download.disabled = busy ? !cancellable : !navigator.onLine;
      download.textContent = cancellable ? "Отмена" : record ? "Обновить" : "Скачать";
      choose.hidden = busy; remove.hidden = busy || !record;
      progress.hidden = !cancellable;
      if (total > 0) { progress.max = total; progress.value = done; }
      else progress.removeAttribute("value");
      const info = record ? [countLabel(record.routes, "маршрут", "маршрута", "маршрутов"),
        formatBytes(record.bytes), new Date(record.savedAt).toLocaleDateString("ru-RU")].join(" · ") : "";
      const amount = phase === "build" ? done + "%" : done > 0
        ? formatBytes(done) + (total > 0 ? " из " + formatBytes(total) : "") : "";
      status.textContent = busy ? phases[phase] + (amount ? " · " + amount : "…")
        : [info, error].filter(Boolean).join("\n") || "Автобусы, троллейбусы и трамваи · около 34 МБ";
      status.classList.toggle("is-error", !!error && !busy);
    }
    function update(value) {
      const next = typeof value === "string" ? JSON.parse(value) : value;
      if (!next) return;
      const oldVersion = state.record?.version;
      state = next; disarm(); render();
      if (oldVersion !== state.record?.version) {
        root.SloiTransitCatalog.update(state.record);
        onChange();
      }
    }
    function request(action) {
      disarm();
      if (action !== "cancel") {
        state = { record: state.record, phase: action === "import" ? "choose" : action, done: 0, total: 0 };
        render();
      }
      try { host.transitPackAction(action); }
      catch (_) { update({ record: state.record, phase: "idle", error: "Не удалось запустить операцию" }); }
    }
    download.addEventListener("click", () => request(state.phase === "idle" ? "download" : "cancel"));
    choose.addEventListener("click", () => request("import"));
    remove.addEventListener("click", () => {
      if (confirm) { request("delete"); return; }
      remove.textContent = "Удалить?"; confirm = setTimeout(disarm, 4000);
    });
    remove.addEventListener("blur", disarm);
    root.addEventListener("online", render); root.addEventListener("offline", render);
    callbacks.onTransitPack = update;
    section.hidden = false;
    try { update(host.getTransitPackState()); }
    catch (_) { update({ phase: "idle", error: "Не удалось проверить пакет" }); }
  }
  root.SloiTransitPackUI = Object.freeze({ install });
})(window);
