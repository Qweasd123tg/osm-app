(function (root) {
  "use strict";

  // These are first-party packages signed with the app certificate. Android
  // checks the package and stamp for every local resource. No module path,
  // entry point or script name is read from a user file or the network.
  const packages = Object.freeze({
    wind: { title: "Ветер", scripts: ["wind-field", "wind-forecast", "wind-render", "wind-overlay", "wind"],
      globals: ["SloiWind", "SloiWindField", "SloiWindForecast", "SloiWindRender", "SloiWindOverlay"] },
    skate: { title: "Покрытие для скейта", scripts: ["skate"], globals: ["SloiSkate"] },
  });
  const ids = Object.freeze(Object.keys(packages));

  function installed(native) {
    if (!native?.getInstalledExtensions) return {};
    const found = JSON.parse(native.getInstalledExtensions());
    if (!found || typeof found !== "object" || Array.isArray(found)) throw new Error("Не удалось проверить расширения");
    return Object.fromEntries(ids.filter(id => typeof found[id] === "string" && /^\d{1,20}-\d{1,20}$/.test(found[id]))
      .map(id => [id, found[id]]));
  }

  function resource(url, css, nodes) {
    return new Promise((resolve, reject) => {
      const node = document.createElement(css ? "link" : "script");
      if (css) { node.rel = "stylesheet"; node.href = url; }
      else { node.async = false; node.src = url; }
      node.onload = resolve;
      node.onerror = () => reject(new Error("Не удалось открыть ресурс расширения"));
      nodes.push(node);
      document.head.append(node);
    });
  }

  function create({ native, mount, unmount, busy, report }) {
    const active = new Map();
    let operation = null, requested = false;
    function discard(id, nodes) {
      for (const node of nodes) node.remove();
      for (const name of packages[id].globals) delete root[name];
      active.delete(id);
    }
    async function synchronize() {
      const errors = [];
      let next;
      try { next = installed(native); }
      catch (e) { report(e.message); return; }
      for (const id of ids) {
        const old = active.get(id);
        if (!old && !next[id]) {
          // The APK can be removed while the map process is stopped.
          // Reinstalling must not silently resume weather requests.
          unmount(id, false); continue;
        }
        if (old?.stamp === next[id] || busy(id)) continue;
        if (old) {
          unmount(id, Boolean(next[id]));
          discard(id, old.nodes);
        }
        const stamp = next[id];
        if (!stamp) continue;
        const bundle = packages[id], nodes = [];
        const base = "/extensions/" + id + "/" + stamp + "/";
        try {
          await resource(base + id + ".css", true, nodes);
          for (const name of bundle.scripts) await resource(base + name + ".js", false, nodes);
          if (!bundle.globals.every(name => root[name])) throw new Error("Неполный пакет");
          if (installed(native)[id] !== stamp) { discard(id, nodes); requested = true; continue; }
          await mount(id, base);
          active.set(id, { stamp, nodes });
        } catch (_) {
          unmount(id, true);
          discard(id, nodes);
          errors.push("Проверьте установку модуля «" + bundle.title + "»");
        }
      }
      report(errors.join(" · "));
    }
    function refresh() {
      requested = true;
      if (!operation) {
        operation = (async () => {
          do { requested = false; await synchronize(); } while (requested);
        })().finally(() => { operation = null; });
      }
      return operation;
    }
    return Object.freeze({ refresh });
  }
  root.SloiExtensionLoader = Object.freeze({ create, ids, installed });
})(window);
