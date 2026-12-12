import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const from = [30.32, 59.93], to = [30.34, 59.94];
const graph = { id: "spb", version: "v1", bounds: [[30, 59], [31, 60]] };
const request = { mode: "walk", from, to };
const result = { coordinates: [from, [30.33, 59.935], to], distance: 1320, startGap: 18, endGap: 0, drawbridge: true };

// Each VM has a fresh OSRM rate limiter. Fire only the requested deadline,
// keeping both the native watchdog and the network timeout deterministic.
function fixture(online = false, response) {
  const calls = [], cancelled = [], network = [], timers = new Set();
  const context = vm.createContext({
    URL, URLSearchParams, AbortController, TextDecoder, navigator: { onLine: online },
    setTimeout(fn, ms) { const timer = { fn, ms }; timers.add(timer); return timer; },
    clearTimeout(timer) { timers.delete(timer); },
    fetch(url, options) { network.push(url); return response(options.signal); },
    AndroidHost: {
      planOfflineRoute(id, json) { calls.push({ id, data: JSON.parse(json) }); },
      cancelOfflineRoute(id) { cancelled.push(id); },
    },
  });
  for (const file of ["local-routing.js", "modules/routing.js"]) {
    const src = fs.readFileSync(new URL("../app/src/main/assets/" + file, import.meta.url), "utf8");
    vm.runInContext(src, context, { filename: file });
  }
  function fire(ms) {
    const timer = [...timers].find(item => item.ms === ms);
    assert.ok(timer, "Missing timer " + ms);
    timers.delete(timer);
    timer.fn();
  }
  const { update, deliver } = context.SloiLocalRouting;
  update(graph);
  return { calls, cancelled, network, timers, fire, update, deliver, plan: context.SloiRouting.plan,
    walk: context.SloiLocalRouting.walk };
}

{
  const { calls, update, deliver, walk } = fixture();
  const shorter = { ...result, distance: 300, drawbridge: false };
  const first = walk(from, to);
  deliver(calls[0].id, shorter);
  const leg = await first;
  assert.equal(await walk(from, to), leg);
  const cancel = new AbortController(); cancel.abort();
  await assert.rejects(walk(from, to, cancel.signal), { name: "AbortError" });
  assert.equal(calls.length, 1);
  const reverse = walk(to, from);
  deliver(calls[1].id, { ...shorter, coordinates: [...shorter.coordinates].reverse() });
  await reverse;
  update({ ...graph, version: "v2" });
  for (let i = 2; i <= 3; ++i) {
    const fresh = walk(from, to);
    assert.equal(calls.length, i + 1, "A new graph and a drawbridge both require recalculation");
    deliver(calls[i].id, { ...shorter, drawbridge: true });
    await fresh;
  }
}

{
  const { plan, calls, network, update, deliver, timers } = fixture();
  for (const bounds of [null, [], [[30, 59], [30, 60]], [[31, 60], [30, 59]], [[30, 59], [NaN, 60]]]) {
    update({ ...graph, bounds });
    await assert.rejects(plan(request), /пакет города/);
  }
  update(graph);
  await assert.rejects(plan({ ...request, mode: "transit" }), /нужен интернет/);
  // Android checks submitted endpoints strictly. Only the decoded graph
  // geometry may round slightly past the edge during quantization.
  for (const patch of [{ from: [30 - 1e-8, 59.9] }, { to: [30.34, 60 + 1e-8] }]) {
    await assert.rejects(plan({ ...request, ...patch }), /за пределами/);
  }
  await assert.rejects(plan({ ...request, to: [NaN, 60] }), /начало и конец/);
  assert.equal(calls.length, 0);
  const edge = { ...request, from: graph.bounds[0], to: graph.bounds[1] };
  const pending = plan(edge);
  assert.deepEqual(calls[0].data, edge);
  deliver(calls[0].id, { ...result, coordinates: [[30 - 1e-8, 59], [31, 60]], startGap: 0 });
  assert.equal((await pending)[0].provider, "city-offline");

  for (const [mode, label, duration] of [["walk", "Пешком", 1000], ["bicycle", "На велосипеде", 330]]) {
    const pending = plan({ ...request, mode });
    const { id, data } = calls.at(-1);
    assert.deepEqual(data, { ...request, mode });
    deliver(id, result);
    const routes = await pending;
    assert.equal(routes.length, 1);
    const [route] = routes;
    assert.equal(route.local, true);
    assert.equal(route.mode, mode);
    assert.equal(route.duration, duration);
    assert.equal(route.distance, result.distance);
    assert.equal(route.drawbridge, true);
    assert.equal(route.startGap, 18);
    assert.equal(route.endGap, 0);
    assert.equal(route.legs[0].label, label);
    assert.equal(route.legs[0].geometry.type, "LineString");
    assert.deepEqual(route.legs[0].geometry.coordinates, result.coordinates);
    assert.match(route.attribution[0].title, /OpenStreetMap/);
  }
  for (const invalid of [{ distance: 0 }, { distance: 120001 }, { endGap: 111 }, { startGap: -1 },
    { coordinates: [from] }, { coordinates: [from, [32, 59], to] }, { coordinates: Array(20001).fill(to) }]) {
    const pending = plan(request);
    deliver(calls.at(-1).id, { ...result, ...invalid });
    await assert.rejects(pending, /прочитать путь/);
  }
  const pendingError = plan(request);
  deliver(calls.at(-1).id, null, "Дорога закрыта");
  await assert.rejects(pendingError, /Дорога закрыта/);
  assert.equal(timers.size, 0);
  assert.deepEqual(network, []);
}

{
  const { plan, update, calls, cancelled, deliver, network, timers, fire } = fixture();
  const controller = new AbortController();
  const first = plan({ ...request, signal: controller.signal });
  controller.abort();
  await assert.rejects(first, { name: "AbortError" });
  await assert.rejects(plan({ ...request, signal: controller.signal }), { name: "AbortError" });
  assert.equal(calls.length, 1);
  const replaced = plan(request);
  const current = plan(request);
  await assert.rejects(replaced, { name: "AbortError" });
  update({ ...graph, bytes: 42 });
  assert.deepEqual(cancelled, calls.slice(0, 2).map(item => item.id));
  deliver(calls[0].id, null, "stale");
  deliver(calls[1].id, null, "stale");
  deliver(calls[2].id, result);
  assert.equal((await current)[0].distance, result.distance);
  for (const replacement of [{ ...graph, version: "v2" }, null]) {
    const pending = plan(request);
    update(replacement);
    await assert.rejects(pending, /Пакет города изменился/);
    assert.equal(cancelled.at(-1), calls.at(-1).id);
    deliver(calls.at(-1).id, result);
  }
  update(graph);
  const slow = plan(request);
  fire(15000);
  await assert.rejects(slow, /слишком много времени/);
  assert.equal(cancelled.at(-1), calls.at(-1).id);
  assert.equal(timers.size, 0);
  assert.deepEqual(network, []);
}

const tick = () => new Promise(resolve => setImmediate(resolve));
const stalled = signal => new Promise((_, reject) => {
  signal.addEventListener("abort", () => reject(signal.reason), { once: true });
});
{
  const road = { distance: 1350, duration: 990, geometry: { type: "LineString", coordinates: [from, to] } };
  const { plan, calls, timers, network } = fixture(true, () => Response.json({ code: "Ok", routes: [road] }));
  assert.equal((await plan(request))[0].provider, "osrm");
  assert.match(network[0], /routed-foot/);
  assert.equal(calls.length, 0);
  assert.equal(timers.size, 0);
}
for (const response of [stalled, () => new Response("", { status: 503 }), () => Response.json({ code: "Ok", routes: [] })]) {
  const { plan, calls, deliver, timers, network, fire } = fixture(true, response);
  const controller = new AbortController();
  const pending = plan({ ...request, signal: controller.signal });
  await tick();
  if (response === stalled) {
    assert.equal(calls.length, 0);
    fire(3500);
    await tick();
  }
  assert.equal(network.length, 1);
  assert.equal(calls.length, 1);
  assert.equal(controller.signal.aborted, false);
  deliver(calls[0].id, result);
  assert.equal((await pending)[0].local, true);
  assert.equal(timers.size, 0);
}
{
  const { plan, calls, timers, network } = fixture(true, stalled);
  const controller = new AbortController();
  const pending = plan({ ...request, signal: controller.signal });
  await tick();
  assert.equal(network.length, 1);
  controller.abort();
  await assert.rejects(pending, { name: "AbortError" });
  assert.equal(calls.length, 0, "User cancellation must never start local fallback");
  assert.equal(timers.size, 0);
}
console.log("Local routing OK: coverage, geometry, bridge lifecycle, OSRM fallback and deadlines");
