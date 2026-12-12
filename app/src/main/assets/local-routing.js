(function (root) {
  "use strict";

  // A native route belongs to exactly one request and one edition of a city.
  // A callback can arrive after cancellation, replacement or a WebView reload.
  let graph = null, pending = null, sequence = 0;
  // Adjacent services frequently share a platform. Keep short access walks
  // in memory only, per direction, while comparing or changing filters.
  const approaches = new Map();
  const aborted = () => Object.assign(new Error("Построение отменено"), { name: "AbortError" });
  const point = p => Array.isArray(p) && p.length === 2 && p.every(Number.isFinite)
    && Math.abs(p[0]) <= 180 && Math.abs(p[1]) <= 85;
  const inside = (p, [sw, ne], margin = 0) => point(p) && p[0] >= sw[0] - margin && p[0] <= ne[0] + margin
    && p[1] >= sw[1] - margin && p[1] <= ne[1] + margin;
  const reachable = request => !!graph && ["walk", "bicycle"].includes(request.mode)
    && typeof root.AndroidHost?.planOfflineRoute === "function"
    && inside(request.from, graph.bounds) && inside(request.to, graph.bounds);

  function update(record) {
    const bounds = record?.bounds;
    const valid = !!record?.id && Array.isArray(bounds) && bounds.length === 2 && bounds.every(point)
      && bounds[0][0] < bounds[1][0] && bounds[0][1] < bounds[1][1];
    const key = valid ? JSON.stringify([record.id, record.version, bounds]) : null;
    if (key === (graph?.key || null)) return;
    approaches.clear();
    graph = valid ? { key, bounds: bounds.map(p => [...p]) } : null;
    pending?.cancel(new Error("Пакет города изменился. Постройте маршрут ещё раз."));
  }

  function route(mode, result, bounds) {
    const { coordinates, distance, startGap, endGap } = result || {};
    if (!Number.isFinite(distance) || distance <= 0 || distance > 120000
      || ![startGap, endGap].every(value => Number.isFinite(value) && value >= 0 && value <= 110.5)
      || !Array.isArray(coordinates) || coordinates.length < 2 || coordinates.length > 20000
      || !coordinates.every(p => inside(p, bounds, 1e-7))) throw new Error("Не удалось прочитать путь из пакета города");
    const geometry = { type: "LineString", coordinates };
    const duration = Math.round(distance / (mode === "walk" ? 1.32 : 4));
    const label = mode === "walk" ? "Пешком" : "На велосипеде";
    return [{ provider: "city-offline", local: true, mode, distance, duration, geometry, startGap, endGap,
      drawbridge: result.drawbridge === true,
      legs: [{ mode, distance, duration, geometry, label, stops: [] }],
      attribution: [{ title: "© OpenStreetMap", url: "https://www.openstreetmap.org/copyright" }] }];
  }

  function deliver(id, result, message) {
    if (pending?.id === id) pending.finish(result, message ? new Error(message) : null);
  }

  function local({ mode, from, to, signal }) {
    if (signal?.aborted) throw aborted();
    pending?.cancel(aborted());
    const id = "route-" + Date.now() + "-" + ++sequence;
    const { bounds } = graph;
    return new Promise((resolve, reject) => {
      const abort = () => cancel(aborted());
      const timer = setTimeout(() => cancel(new Error("Расчёт на устройстве занял слишком много времени")), 15000);
      function finish(result, error) {
        if (pending?.id !== id) return;
        pending = null;
        clearTimeout(timer);
        signal?.removeEventListener("abort", abort);
        if (error) { reject(error); return; }
        try { resolve(route(mode, result, bounds)); }
        catch (failure) { reject(failure); }
      }
      function cancel(error) {
        finish(null, error);
        try { root.AndroidHost?.cancelOfflineRoute?.(id); } catch (_) { /* WebView is detaching */ }
      }
      pending = { id, finish, cancel };
      signal?.addEventListener("abort", abort, { once: true });
      try { root.AndroidHost.planOfflineRoute(id, JSON.stringify({ mode, from, to })); }
      catch (_) { finish(null, new Error("Расчёт на устройстве недоступен")); }
    });
  }

  async function plan(request, online) {
    const signal = request.signal;
    if (signal?.aborted) throw aborted();
    if (root.navigator?.onLine === false) {
      if (reachable(request)) return local(request);
      throw new Error(graph ? "Одна из точек за пределами скачанного города" : "Для маршрута без сети нужен подготовленный пакет города");
    }
    if (!reachable(request)) return online(request);
    // Allow online alternatives while bounding the wait on a slow connection.
    // Cancel only our secondary signal, never the user's request.
    const controller = new AbortController();
    const abort = () => controller.abort();
    const timer = setTimeout(abort, 3500);
    signal?.addEventListener("abort", abort, { once: true });
    try {
      const routes = await online({ ...request, signal: controller.signal });
      if (signal?.aborted) throw aborted();
      if (routes?.length && !controller.signal.aborted) return routes;
    } catch (error) {
      if (signal?.aborted) throw aborted();
      if (!reachable(request)) throw error;
    } finally {
      clearTimeout(timer);
      signal?.removeEventListener("abort", abort);
    }
    if (!reachable(request)) throw new Error("Пакет города изменился. Постройте маршрут ещё раз.");
    return local(request);
  }

  async function walk(from, to, signal) {
    if (signal?.aborted) throw aborted();
    const request = { from, to, mode: "walk", signal };
    if (!reachable(request)) return null;
    const current = graph, key = from.join() + ":" + to.join();
    const saved = approaches.get(key);
    if (saved && Date.now() >= saved.at && Date.now() - saved.at < 60000) return saved.leg;
    const [route] = await local(request);
    if (signal?.aborted) throw aborted();
    const leg = { ...route.legs[0], type: "walk", startGap: route.startGap, endGap: route.endGap, drawbridge: route.drawbridge };
    if (current === graph && !leg.drawbridge && leg.distance <= 1200 && leg.geometry.coordinates.length <= 512) {
      approaches.set(key, { at: Date.now(), leg });
      if (approaches.size > 32) approaches.delete(approaches.keys().next().value);
    }
    return leg;
  }
  root.SloiLocalRouting = Object.freeze({ update, plan, deliver, walk, reachable, get revision() { return graph?.key || null; } });
})(typeof window !== "undefined" ? window : globalThis);
