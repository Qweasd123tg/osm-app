import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const asset=name=>fs.readFileSync(new URL(`../app/src/main/assets/modules/${name}`,import.meta.url),'utf8');
const data=JSON.parse(asset('bus-stops-spb.json'));
function harness(fetch) {
  let factory,move,view={zoom:14,bounds:[[30.31,59.92],[30.35,59.95]]},calls=0,unsubscribed=0;
  const sandbox={window:{fetch:async(...args)=>{calls++;return fetch(...args);}},AbortController,TextDecoder};vm.createContext(sandbox);vm.runInContext(asset('bus-stops.js'),sandbox);
  vm.runInContext(asset('../stop-routes.js'),sandbox);
  const api=sandbox.window.SloiBusStops;
  const host={register(manifest,fn){assert.equal(manifest.id,'spb-stops');factory=fn;}};
  api.register(host);
  const signal=new AbortController(),renders=[];
  const ctx={signal:signal.signal,getView:()=>view,onMove(fn){move=fn;return()=>unsubscribed++;},setGeoJson(id,data,options){assert.equal(id,'stops');renders.push({data,options});}};
  return{api,ctx,signal,renders,start:()=>factory(ctx),reserve:features=>api.showRouteStops(host,features),
    setTheme:theme=>{sandbox.window.document={documentElement:{dataset:{theme}}};},
    move:async patch=>{view={...view,...patch};return move(view);},calls:()=>calls,unsubscribed:()=>unsubscribed,
    countTextReplacements:()=>vm.runInContext(`
      (() => {
        let calls = 0;
        const replace = String.prototype.replace;
        String.prototype.replace = function (...args) {
          calls++;
          return replace.apply(this, args);
        };
        return () => calls;
      })()
    `,sandbox)};
}
let h=harness(async()=>new Response(JSON.stringify(data)));
assert.equal(h.api.validate(data).length,4518);
const cleanup=await h.start();assert.equal(h.calls(),0,'The overview does not load any stop data');
assert.equal(h.renders.length,1,'Overview activation uploads the empty source only once');
await h.move({ distanceVisible: true, zoom: 10 });
assert.equal(h.calls(), 1, 'An explicitly visible overview loads the stop catalogue');
assert(h.renders.at(-1).data.features.length > 0);
await h.move({ distanceVisible: false, zoom: 16 });
assert.equal(h.renders.at(-1).data.features.length, 0, 'An explicit hide clears stops at street zoom');
await h.move({ distanceVisible: undefined });
assert.equal(h.calls(), 1, 'Returning to automatic visibility reuses the catalogue');
assert(h.renders.at(-1).data.features.length>0);
assert(h.renders.at(-1).data.features.every(f=>f.properties.kind==='bus_stop'&&f.properties.name&&f.geometry.type==='Point'));
assert.equal(h.renders.at(-1).options.pointMinZoom,15);assert.equal(h.renders.at(-1).options.pointLabelMinZoom,15.5);
assert.equal(h.renders.at(-1).options.pointIcon,'bus');assert.equal(h.renders.at(-1).options.pointIconMinZoom,15);
assert.equal(h.renders.at(-1).options.pointIconBackground,'rounded');
assert.equal(h.renders.at(-1).options.color,'#64828c');
const readIds=()=>Array.from(h.renders.at(-1).data.features,f=>f.id);
const streetIds=readIds();
const unchanged=h.renders.length;
const textReplacements=h.countTextReplacements();
await h.move({});await h.move({zoom:15.6});await h.move({zoom:16});
assert.equal(h.renders.length,unchanged,'An unchanged stop set and label range need no upload');
await h.move({bounds:[[30.31-1e-9,59.92-1e-9],[30.35+1e-9,59.95+1e-9]]});
assert.equal(h.renders.length,unchanged,'A small pan with identical stops also avoids a worker upload');
assert.equal(textReplacements(),0,'Unchanged street selection and label range do not rebuild captions');
await h.move({zoom:15.49});
assert.deepEqual(readIds(),streetIds,'Platforms remain selectable below the label threshold');
assert(h.renders.at(-1).data.features.every(f=>!Object.hasOwn(f.properties,'label')));
await h.move({zoom:15});
assert.equal(h.renders.length,unchanged+1,'Another unlabelled street view needs no upload');
await h.move({zoom:15.5});
assert.deepEqual(readIds(),streetIds);
assert(h.renders.at(-1).data.features.some(f=>f.properties.label),'The cached viewport restores captions at the threshold');
await h.move({bounds:[[30.3,59.9],[30.4,60]]});assert.equal(h.calls(),1,'Later views use the bundled snapshot cache');
assert.equal(h.renders.length,unchanged+3,'Changed visible stops are uploaded');
await h.move({zoom:14});assert.equal(h.renders.at(-1).data.features.length,0);
const overview=h.renders.length;await h.move({zoom:13});await h.move({zoom:14});
assert.equal(h.renders.length,overview,'Repeated overview moves do not resubmit the empty source');
await h.move({zoom:16});assert(h.renders.at(-1).data.features.length>0,'Returning to street scale restores points');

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
  const covered=new Set(data.stops.filter((_,i)=>i%13===0).map(row=>row[0]));
  for(const bounds of views) {
    const view={zoom,bounds,distanceVisible:true};
    assert.equal(JSON.stringify(h.api.forView(indexedCatalogue,view,covered)),JSON.stringify(h.api.forView(data.stops,view,covered)),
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
cleanup();cleanup();assert.equal(h.unsubscribed(),1);
const count=h.renders.length;await h.move({zoom:16});assert.equal(h.renders.length,count);
for(const modified of [{...data,license:'unknown'},{...data,stops:[data.stops[0],data.stops[0]]},{...data,stops:[['1','bad',200,0]]}])assert.throws(()=>h.api.validate(modified),/повреждены/);
assert.equal(h.api.forView(data.stops,{zoom:14,bounds:[[29,59],[32,61]]}).features.length,0);
assert.equal(h.api.forView(data.stops,{zoom:16,bounds:[[29,59],[32,61]]}).features.length,512);
const distantStops = h.api.forView(data.stops, { zoom: 9, distanceVisible: true, bounds: [[29, 59], [32, 61]] });
assert(distantStops.features.length > 0 && distantStops.features.length < 512, 'Distant views use a spaced subset of stops');
const worldPixels=512*2**11;
const project=([lon,lat])=>[(lon+180)/360*worldPixels,(.5-Math.asinh(Math.tan(lat*Math.PI/180))/(2*Math.PI))*worldPixels];
const unproject=([x,y])=>[360*x/worldPixels-180,Math.atan(Math.sinh((.5-y/worldPixels)*2*Math.PI))*180/Math.PI];
const [x,y]=project([30.32,59.94]);
for(const [width,height] of [[390,800],[1366,910]]) {
  const view={zoom:11,distanceVisible:true,bounds:[unproject([x-width/2,y+height/2]),unproject([x+width/2,y-height/2])]};
  const result=h.api.forView(data.stops,view);
  const screen=result.features.map(f=>project(f.geometry.coordinates));
  assert(screen.length>20 && screen.length<=512);
  for(const [index,[ax,ay]] of screen.entries()) for(const [bx,by] of screen.slice(index+1)) {
    assert(Math.hypot(ax-bx,ay-by)>=32-1e-6,'Stops across adjacent grid cells maintain minimum marker spacing');
  }
  assert(result.features.every(f=>!Object.hasOwn(f.properties,'label')));
  assert.deepEqual(h.api.forView(data.stops,view),result,'The same overview consistently keeps the same signs');
}
const denseStops=Array.from({length:576},(_,i)=>[String(i+1),'Остановка',...unproject([x+i%24*40,y+Math.floor(i/24)*40])]);
denseStops.push(['577','Крайняя остановка',31.2,60.2]);
const budgeted=h.api.forView(denseStops,{zoom:11,distanceVisible:true,bounds:[[29,59],[32,61]]}).features;
assert(budgeted.length<=512);
assert(budgeted.some(f=>f.id==='osm-577'),'An outlying stop survives thinning even after the first 512 IDs');
const pair=[['1','Товарищеский проспект',30.4902,59.9086],['2','Товарищеский проспект',30.492,59.9087]];
const paired=zoom=>h.api.forView(pair,{zoom,bounds:[[30.48,59.90],[30.51,59.91]]},new Set(['1'])).features;
assert.equal(paired(16).length,1);
assert.equal(paired(16)[0].id,'osm-2','The opposite platform stays tappable');
assert.equal(paired(16)[0].properties.label,'','The nearby route already labels this stop');
assert.equal(paired(17)[0].properties.label,pair[1][1],'Both platforms have captions at street detail');
// A route can open before the OSM snapshot is loaded. A late cleanup for
// the old direction must not bring back the new direction's duplicate.
h=harness(async()=>new Response(JSON.stringify({...data,stops:pair})));
const platform=row=>[{properties:{kind:'stop',name:'ТОВАРИЩЕСКИЙ ПР.'},geometry:{type:'Point',coordinates:row.slice(2)}}];
const releaseFirst=h.reserve(platform(pair[0]));
await h.start();
assert.equal(h.calls(),0);
await h.move({zoom:16,bounds:[[30.48,59.90],[30.51,59.91]]});
const signIds=()=>Array.from(h.renders.at(-1).data.features,f=>f.id);
assert.deepEqual(signIds(),['osm-2']);
await h.move({ routeVisible: false });
assert.deepEqual(signIds(), ['osm-1', 'osm-2'], 'A hidden route must not replace ordinary stop signs');
await h.move({ routeVisible: true });
assert.deepEqual(signIds(), ['osm-2']);
const releaseSecond=h.reserve(platform(pair[1]));
releaseFirst();
assert.deepEqual(signIds(),['osm-1']);
releaseSecond();
assert.deepEqual(signIds(),['osm-1','osm-2']);
const lightCount=h.renders.length;
assert.equal(h.renders.at(-1).data.features[0].properties.labelColor,'#425f76');
h.setTheme('dark');
await h.move({});
await h.move({});
assert.equal(h.renders.length,lightCount+1,'A new theme refreshes unchanged stop labels exactly once');
assert.equal(h.renders.at(-1).data.features[0].properties.labelColor,'#aac3d6');
assert.equal(h.calls(),1);
const releaseLast=h.reserve(platform(pair[0]));
h.signal.abort();
const atAbort=h.renders.length;
releaseLast();
assert.equal(h.renders.length,atAbort);
// A delayed local load cannot attach data after zooming out or hiding the layer.
for (const hiddenView of [{ zoom: 14 }, { distanceVisible: false }]) {
  let respond, requestSignal;
  h = harness((_url, { signal }) => {
    requestSignal = signal;
    return new Promise(resolve => { respond = resolve; });
  });
  await h.start();
  const pending = h.move({ zoom: 16 });
  await h.move(hiddenView);
  assert.equal(requestSignal.aborted, true);
  respond(new Response(JSON.stringify(data)));
  await pending;
  assert.equal(h.renders.at(-1).data.features.length, 0);
  h.signal.abort();
  assert.equal(h.unsubscribed(), 1);
}
h=harness(async()=>new Response('{}',{headers:{'content-length':String(512*1024+1)}}));await h.start();
await assert.rejects(h.move({zoom:16}),/большие/);h.signal.abort();
console.log('Bus stops OK: 4518 real offline points, lazy street-scale loading, named viewport filtering, separate label LOD, bounded data, cache, cancellation and cleanup');
