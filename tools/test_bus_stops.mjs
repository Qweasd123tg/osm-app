import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const asset = name => fs.readFileSync(new URL("../app/src/main/assets/" + name, import.meta.url), "utf8");
const data = JSON.parse(asset("modules/bus-stops-spb.json"));
const source = new vm.Script(asset("stop-names.js"));
const city = [[29,59],[32,61]];
const street = [[30.31,59.92],[30.35,59.95]];

function harness(fetch = async () => new Response(JSON.stringify(data)), useWasm = false) {
  let view = { zoom: 14, bounds: street }, calls = 0, boundsReads = 0;
  let touching = false;
  const listeners = {}, uploads = [], paint = {}, layers = [], warnings = [];
  const window = { fetch(...args) { calls++; return fetch(...args); } };
  if (useWasm) window.WebAssembly = WebAssembly;
  source.runInNewContext({ window, AbortController, TextDecoder, console: {warn: (...args) => warnings.push(args)} });
  const api = window.SloiBusStops;
  const map = {
    on(event, listener) { listeners[event] = listener; },
    once(event, listener) { listeners[event] = listener; },
    off(event, listener) { assert.equal(listeners[event], listener); delete listeners[event]; },
    getBounds() { boundsReads++; return {toArray: () => view.bounds}; },
    getZoom: () => view.zoom,
    addSource(id, config) { assert.equal(id, "stop-names"); uploads.push(config.data); },
    getSource(id) { assert.equal(id, "stop-names"); return {setData: data => uploads.push(data)}; },
    addLayer(layer) { layers.push(layer); },
    setLayoutProperty(id, key, value) { assert.equal(id, layers[0].id); layers[0].layout[key] = value; },
    setPaintProperty(id, key, value) { assert.equal(id, layers[0].id); paint[key] = value; },
  };
  const labels = api.install(map, "light", () => touching);
  return {api, labels, listeners, uploads, paint, layers, warnings, calls: () => calls,
    touch(value) { touching = value; },
    signal:new AbortController(), latest: () => uploads.at(-1).features, reads: () => boundsReads,
    move(patch) { view = {...view, ...patch}; return listeners.moveend(view); }};
}

let h = harness();
assert.equal(h.api.validate(data).length,4518);
assert.equal(h.api.register, undefined);
assert.equal(h.layers.length,1);
assert.equal(h.layers[0].type,"symbol");
assert.equal(h.layers[0].minzoom,15.5);
assert(h.layers[0].layout["text-field"] && !h.layers[0].layout["icon-image"]);
await h.move({zoom:15.49});
assert.equal(h.reads(),0,'Overview does not need projected bounds');
await h.move({zoom:17,bounds:[[0,0],[1,1]]});
assert.equal(h.calls(),0,"Do not load the catalogue in an overview or outside its coverage");
await h.move({zoom:15.5,bounds:street});
assert.equal(h.calls(),1);
assert(h.latest().length>0);
assert(h.latest().every(f => f.properties.kind==="bus_stop" && f.properties.name && f.properties.label && f.geometry.type==="Point"));
const uploads = h.uploads.length;
const catalogue = await h.api.catalog({signal:h.signal.signal});
let captionReads = 0;
for(const row of catalogue) {
  const name = row[1];
  Object.defineProperty(row,1,{get(){captionReads++;return name;},configurable:true});
}
await h.move({zoom:15.6});
await h.move({zoom:16,bounds:[[30.31-1e-9,59.92-1e-9],[30.35+1e-9,59.95+1e-9]]});
assert.equal(captionReads,0,'No repeated caption work for the same ordered set of stops');
for(const row of catalogue) Object.defineProperty(row,1,{value:row[1],writable:true,configurable:true});
h.labels.setTheme("dark");
assert.equal(h.paint["text-color"],"#aac3d6");
assert.equal(h.uploads.length,uploads,"Panning within the selection or changing theme must not re-upload text");
for (const zoom of [17,16]) {
  await h.move({zoom,bounds:street});
  assert.equal(JSON.stringify(h.latest()),JSON.stringify(h.api.forView(data.stops,{zoom,bounds:street}).features));
}
const reads = h.reads();
h.labels.hideFor("line", true);
h.labels.hideFor("journey", true);
h.labels.hideFor("line", false);
await h.move({zoom:18});
assert.equal(h.reads(),reads,'Selected routes suppress city label queries');
assert.equal(h.latest().length,0);
assert.equal(h.layers[0].layout.visibility,"none");
h.labels.hideFor("journey", false);
assert.equal(h.layers[0].layout.visibility,"visible");
assert(h.latest().length>0);
assert.equal(h.calls(),1);
const pair=[["1","Пример",30.32,59.94],["2","Пример",30.3205,59.9402]];
assert.equal(h.api.forView(pair,{zoom:16,bounds:city}).features.length,1);
assert.equal(h.api.forView(pair,{zoom:17,bounds:city}).features.length,2);
// The spatial index used for the loaded city catalogue must keep the same
// ordered results as a linear scan, including precise edges and coverage.
const indexedCatalogue=await h.api.catalog({signal:h.signal.signal});
for(const zoom of [9,14.999,15,15.5,16,17]) {
  const views=[
    [[29,59],[32,61]], [[-180,-85],[180,85]], [[29,58],[29.2,58.5]],
    [[30.31,59.92],[30.31,59.93]], [[30.5,60],[30.3,59.9]]
  ];
  for(const [i,row] of data.stops.entries()) {
    if(i%271!==0) continue;
    views.push([[row[2]-.008,row[3]],[row[2],row[3]+.007]]);
    views.push([row.slice(2),row.slice(2)]);
  }
  for(const bounds of views) {
    const view={zoom,bounds};
    assert.equal(JSON.stringify(h.api.forView(indexedCatalogue,view)),JSON.stringify(h.api.forView(data.stops,view)),
      'Indexed viewport retains coordinates, source order, selected IDs and label text');
  }
}
let coordinateReads=0;
for(const row of indexedCatalogue) {
  const longitude=row[2];
  Object.defineProperty(row,2,{get(){coordinateReads++;return longitude;},configurable:true});
}
const narrowBounds=[[30.30,59.93],[30.31,59.94]];
assert.equal(JSON.stringify(h.api.forView(indexedCatalogue,{zoom:16,bounds:narrowBounds})),
  JSON.stringify(h.api.forView(data.stops,{zoom:16,bounds:narrowBounds})));
assert(coordinateReads<250,'A street-scale index query reads coordinates from a small part of the catalogue');
for(const row of indexedCatalogue) Object.defineProperty(row,2,{value:row[2],writable:true,configurable:true});
h.listeners.remove();
assert(!h.listeners.moveend);
for(const modified of [{...data,license:'unknown'},{...data,stops:[data.stops[0],data.stops[0]]},{...data,stops:[['1','bad',200,0]]}])assert.throws(()=>h.api.validate(modified),/повреждены/);
assert.equal(h.api.forView(data.stops,{zoom:14,bounds:city}).features.length,0);
assert.equal(h.api.forView(data.stops,{zoom:16,bounds:city}).features.length,512);
for (const cancel of [h=>h.move({zoom:14}), h=>h.labels.hideFor("journey",true), h=>h.listeners.remove()]) {
  let respond, requestSignal;
  h = harness((_url, { signal }) => {
    requestSignal = signal;
    return new Promise(resolve => { respond = resolve; });
  });
  const pending = h.move({zoom:16});
  await cancel(h);
  assert.equal(requestSignal.aborted, true);
  respond(new Response(JSON.stringify(data)));
  await pending;
  assert.equal(h.latest().length,0);
  assert.equal(h.warnings.length,0);
}
h=harness(async()=>new Response('{}',{headers:{'content-length':String(512*1024+1)}}));
await h.move({zoom:16});
assert.match(h.warnings[0][1].message,/большие/);
assert.equal(h.latest().length,0);
const wasm = fs.readFileSync(new URL('../app/src/main/assets/stop-index.wasm', import.meta.url));
{
  const labels = harness(async url => url === 'stop-index.wasm'
    ? new Response(wasm) : Response.json(data), true);
  await labels.move({zoom:16});
  assert.equal(labels.calls(),2);
  assert.equal(labels.warnings.length,0);
  const ref = zoom => JSON.stringify(labels.api.forView(data.stops,{zoom,bounds:street}).features);
  assert.equal(JSON.stringify(labels.latest()),ref(16));
  const reads = labels.reads();
  labels.touch(true);
  for (let i=0;i<60;i++) await labels.move({zoom:17+i/60});
  assert.equal(labels.reads(),reads,'No per-touch viewport queries');
  labels.touch(false);
  await labels.labels.settle();
  assert.equal(labels.reads(),reads+1);
  assert.equal(JSON.stringify(labels.latest()),ref(18));
  labels.labels.hideFor('line',true);
  assert.equal(labels.latest().length,0);
  labels.labels.hideFor('line',false);
  assert.equal(JSON.stringify(labels.latest()),ref(18));
  assert.equal(labels.calls(),2,'Zoom, visibility and panning reuse a single Rust index');
}
{
  const fallback = harness(async url => url === 'stop-index.wasm'
    ? new Response('invalid') : Response.json(data), true);
  await fallback.move({zoom:16});
  assert(fallback.latest().length);
  await fallback.move({zoom:17});
  assert.equal(fallback.calls(),2,'Unavailable index must switch once to the offline JS implementation');
}
{
  let finish;
  const changing = harness(async url => url === 'stop-index.wasm'
    ? new Promise(resolve => { finish = resolve; }) : Response.json(data), true);
  const pending = changing.move({zoom:16});
  await changing.move({zoom:17,bounds:narrowBounds});
  finish(new Response(wasm));
  await pending;
  assert.equal(JSON.stringify(changing.latest()),
    JSON.stringify(changing.api.forView(data.stops,{zoom:17,bounds:narrowBounds}).features));
}
console.log("Stop names OK: 4518 offline search points, text only, zoom, deduplication, spatial index, cancellation and cleanup");
