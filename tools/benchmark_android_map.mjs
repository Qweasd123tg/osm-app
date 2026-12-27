// Node 22. Open the debug APK on a test emulator, then run
// node tools/benchmark_android_map.mjs emulator-5554 [--jni | --frames]
// Without --frames the benchmark does not move the camera. It times queries up to the point
// where the JS client has GeoJSON objects ready for MapLibre.
import { execFileSync } from "node:child_process";
import assert from "node:assert/strict";
import { once } from "node:events";

async function measure(includeJni) {
  const api = window.SloiBusStops;
  const rows = await api.catalog({signal: new AbortController().signal});
  const views = Array.from({length: 128}, (_, i) => {
    const [, , x, y] = rows[(19 + i * 1717) % rows.length];
    const zoom = 15.5 + i % 7 / 2, pixel = 360 / (512 * 2 ** zoom);
    const dx = 195 * pixel, dy = 422 * pixel * Math.cos(y * Math.PI / 180);
    return {zoom, bounds: [[x - dx, y - dy], [x + dx, y + dy]]};
  });
  const bytes = await (await fetch("stop-index.wasm")).arrayBuffer();
  const instance = (await WebAssembly.instantiate(bytes)).instance;
  const start = performance.now();
  const query = api.createIndex(instance.exports, rows);
  const prepareMs = performance.now() - start;
  const js = view => api.forView(rows, view);
  const wasm = ({zoom, bounds: [[w, s], [e, n]]}) => query(zoom, w, s, e, n);
  async function native(view) {
    const url = "/layers/stops/" + [view.zoom, ...view.bounds.flat()].join("/");
    const response = await fetch(url, {credentials: "omit", redirect: "error", cache: "no-store"});
    if (response.status !== 200) throw Error("Rebuild with -PsloiRustAbis for the JNI comparison");
    return response.json();
  }
  const stats = times => {
    times.sort((a, b) => a - b);
    return {median: times[Math.floor(times.length / 2)], p95: times[Math.ceil(.95 * times.length) - 1]};
  };
  const batch = 8, rounds = 48, repeats = 100;
  const timings = {js: [], wasm: [], native: []};
  let features = 0, total = 0;
  for (const view of views) {
    const result = js(view), expected = JSON.stringify(result);
    if (expected !== JSON.stringify(wasm(view))) throw Error("Wasm mismatch");
    if (includeJni && expected !== JSON.stringify(await native(view))) throw Error("JNI mismatch");
    features += result.features.length;
  }
  for (let round = 0; round < rounds; round++) {
    const first = round * batch % views.length, sample = views.slice(first, first + batch);
    for (const fn of round % 2 ? [js, wasm] : [wasm, js]) {
      const t = performance.now();
      for (let i = 0; i < repeats; i++) {
        for (const view of sample) total += fn(view).features.length;
      }
      timings[fn === js ? "js" : "wasm"].push((performance.now() - t) / (batch * repeats));
    }
    if (includeJni) {
      const t = performance.now();
      for (const view of sample) total += (await native(view)).features.length;
      timings.native.push((performance.now() - t) / batch);
    } else await new Promise(resolve => setTimeout(resolve, 0));
  }
  if (total !== features * rounds * batch / views.length * (2 * repeats + Number(includeJni))) {
    throw Error("Feature counts changed during benchmark");
  }
  return {views: views.length, features, rounds, batch, repeats, prepareMs,
    unit: "ms per query, percentiles of batch means, no MapLibre draw",
    js: stats(timings.js), rustWasm: stats(timings.wasm),
    ...(includeJni ? {rustJniFetch: stats(timings.native)} : {})};
}

// Separate camera test on an emulator. A render event measures MapLibre's
// cadence, not physical display presentation. Keep the same map area, warm
// tiles and camera speed for both modes and restore the original camera.
async function measureFrames() {
  const old = {center: map.getCenter().toArray(), zoom: map.getZoom(),
    pitch: map.getPitch(), bearing: map.getBearing()};
  const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
  const frames = [], results = [];
  const fullRatio = map.painter.pixelRatio;
  let lowestRatio = fullRatio;
  const onFrame = () => {
    frames.push(performance.now());
    lowestRatio = Math.min(lowestRatio, map.painter.pixelRatio);
  };
  async function move(x, duration) {
    const done = new Promise(resolve => map.once("moveend", resolve));
    map.easeTo({center: [x, 59.8981019], duration, essential: true, easing: t => t});
    await done;
  }
  try {
    for (const pitch of [0, 45]) {
      const a = 30.31794, b = 30.31934;
      map.jumpTo({center: [a, 59.8981019], zoom: 16.2, pitch, bearing: 0});
      await sleep(1500);
      await move(b, 900);
      await sleep(650);
      for (let i = 0; i < 75 && !map.loaded(); i++) await sleep(100);
      if (!map.loaded()) throw Error("Basemap not settled");
      const footprints = map.queryRenderedFeatures({layers: ["base-light:building", "base-dark:building"]}).length;
      const extrusions = map.queryRenderedFeatures({layers: ["basemap-volumes"]}).length;
      const buildings = footprints + extrusions;
      const stops = map.getSource("stop-names")?._data?.features?.length;
      const opacity = map.getPaintProperty("basemap-volumes", "fill-extrusion-opacity");
      if (!footprints || (pitch ? !extrusions || !(opacity > 0) : opacity !== 0)
          || Math.abs(map.getPitch() - pitch) > 0.1
          || Math.abs(map.getZoom() - 16.2) > .001 || map.getCenter().distanceTo([b, 59.8981019]) > 1) {
        throw Error("Check map content and camera position");
      }
      const y = 59.8981019;
      const project = [[b,y], [b+.001,y], [b,y+.001], [b,y-.001]].map(pos => {
        const point = map.project(pos);
        return [point.x * fullRatio, point.y * fullRatio];
      });
      const width = map.painter.width, height = map.painter.height;
      const intervals = [], windowsMs = [];
      lowestRatio = fullRatio;
      for (let i = 0; i < 3; i++) {
        frames.length = 0;
        map.on("render", onFrame);
        const start = Date.now();
        await move(i % 2 ? b : a, 2400);
        windowsMs.push([start, Date.now()]);
        map.off("render", onFrame);
        for (let j = 1; j < frames.length; j++) intervals.push(frames[j] - frames[j - 1]);
        await sleep(220);
        if (map.painter.pixelRatio !== fullRatio) throw Error("Drawing buffer did not recover after pan");
      }
      if (!intervals.length) throw Error("No map frames");
      intervals.sort((a, b) => a - b);
      if (map.painter.width !== width || map.painter.height !== height) throw Error("Viewport changed");
      results.push({pitch, buildings, footprints, extrusions, opacity, stops, width, height, project, windowsMs,
        intervals: intervals.length, lowestRatio, fullRatio,
        fps: 1000 * intervals.length / intervals.reduce((a, b) => a + b, 0),
        medianMs: intervals[Math.floor(intervals.length / 2)],
        p95Ms: intervals[Math.ceil(intervals.length * .95) - 1]});
    }
  } finally {
    map.off("render", onFrame);
    map.jumpTo(old);
  }
  return results;
}

const serial = process.argv[2];
assert(/^emulator-[0-9]+$/.test(serial), "Pass an emulator serial, for example emulator-5554");
const adb = (...args) => execFileSync("adb", ["-s", serial, ...args], {encoding:"utf8", timeout:10000}).trim();
const pid = adb("shell", "pidof", "app.sloi.map");
assert(/^\d+$/.test(pid), "Open the Sloi debug build first");
const port = adb("forward", "tcp:0", "localabstract:webview_devtools_remote_" + pid);
assert(/^\d+$/.test(port));
let socket;
try {
  const base = "127.0.0.1:" + port;
  const tabs = await (await fetch("http://" + base + "/json/list")).json();
  const tab = tabs.find(t => t.type === "page" && t.url === "https://appassets.androidplatform.net/assets/index.html");
  assert(tab?.webSocketDebuggerUrl.startsWith("ws://" + base + "/devtools/page/"));
  socket = new WebSocket(tab.webSocketDebuggerUrl);
  const signal = AbortSignal.timeout(60000);
  await once(socket, "open", {signal});
  const benchmark = process.argv.includes("--frames") ? measureFrames : measure;
  const expression = "(" + benchmark.toString() + ")(" + process.argv.includes("--jni") + ")";
  socket.send(JSON.stringify({id: 1, method: "Runtime.evaluate", params: {expression, awaitPromise:true, returnByValue:true}}));
  for (;;) {
    const [event] = await once(socket, "message", {signal});
    const message = JSON.parse(event.data);
    if (message.id !== 1) continue;
    const {result, exceptionDetails} = message.result;
    if (exceptionDetails) throw Error(result.description);
    console.log(JSON.stringify(result.value, null, 2));
    break;
  }
} finally {
  socket?.close();
  adb("forward", "--remove", "tcp:" + port);
}
