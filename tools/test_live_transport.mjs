import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import {fileURLToPath} from 'node:url';
const source=name=>fs.readFileSync(fileURLToPath(new URL(`../app/src/main/assets/${name}`,import.meta.url)),'utf8');
const plain=value=>JSON.parse(JSON.stringify(value));
const AT=Date.parse('2026-11-17T13:22:37Z');
const vehicle=(id,type='bus',route='49',time='2026-11-17T13:22:29Z',longitude=30.33)=>({VehicleId:id,RouteId:1278,Location:{Longitude:longitude,Latitude:59.93},TransportType:type,RouteShortName:route,Direction:341,RouteDirection:0,DateTime:time});
const response=(data,status=200,headers={})=>new Response(JSON.stringify(data),{status,headers:{'content-type':'application/json','date':new Date(AT).toUTCString(),...headers}});
const tick=()=>new Promise(resolve=>setImmediate(resolve));
const flush=async()=>{for(let i=0;i<20;i++)await tick();};
function harness(fetch, canvasLabels=false, onJourneyPositions, overrideView, watchCallbacks = {}) {
  let now=AT,nextId=0;
  const timers=new Map(),visibility=new Set(),requests=[];
  const work={parses:0,isoFormats:0,clocks:0,featureEncodes:0,featureBuffers:0,scratchBuffers:0,publishes:[]};
  let lastScratchBuffer;
  class Clock extends Date {
    static now(){return now;}
    static parse(value){work.parses++;return Date.parse(value);}
    toISOString(){work.isoFormats++;return super.toISOString();}
  }
  class CountedDateTimeFormat extends Intl.DateTimeFormat {
    format(value){work.clocks++;return super.format(value);}
  }
  class CountedEncoder extends TextEncoder {
    encode(value){
      if(typeof value==='string'&&value.startsWith('{"type":"Feature",')){
        work.featureEncodes++;
        work.featureBuffers++;
      }
      return super.encode(value);
    }
    encodeInto(value, target){
      if(typeof value==='string'&&value.startsWith('{"type":"Feature",')){
        work.featureEncodes++;
        if(lastScratchBuffer!==target){work.scratchBuffers++;lastScratchBuffer=target;}
      }
      return super.encodeInto(value, target);
    }
  }
  const document={hidden:false,addEventListener(type,fn){assert.equal(type,'visibilitychange');visibility.add(fn);},removeEventListener(type,fn){visibility.delete(fn);}};
  if(canvasLabels)document.createElement=type=>{
    assert.equal(type,'canvas');const context={measureText:text=>({width:text.length*7}),scale(){},beginPath(){},moveTo(){},lineTo(){},quadraticCurveTo(){},fill(){},fillText(){},getImageData:()=>({data:new Uint8Array(4),width:1,height:1})};
    return {getContext:kind=>{assert.equal(kind,'2d');return context;}};
  };
  const network=new Map();
  const window={document,navigator:{onLine:true},addEventListener:(type,fn)=>network.set(type,fn),
    removeEventListener:(type,fn)=>{if(network.get(type)===fn)network.delete(type);},fetch:async(url,options)=>{requests.push({url,options});return fetch(url,options,requests.length);}};
  const sandbox={window,Date:Clock,Intl:{DateTimeFormat:CountedDateTimeFormat},AbortController,URL,URLSearchParams,TextDecoder,TextEncoder:CountedEncoder,console,
    setTimeout(fn,delay){const id=++nextId;timers.set(id,{fn,time:now+delay,delay});return id;},clearTimeout(id){timers.delete(id);}};
  vm.createContext(sandbox);
  for(const file of ['layer-runtime.js','module-host.js','modules/live-transport.js'])vm.runInContext(source(file),sandbox);
  const layers=new Map([['selected-location',{id:'selected-location'}]]),sources=new Map(),images=new Map(),moves=new Set();
  const writes={source:0,paint:0};
  const map={bounds:[[30.31,59.92],[30.345,59.94]],zoom:15,
    getCenter:()=>({lng:30.33,lat:59.93}),getZoom(){return this.zoom;},
    getBounds(){const b=this.bounds;return {getWest:()=>b[0][0],getSouth:()=>b[0][1],getEast:()=>b[1][0],getNorth:()=>b[1][1]};},
    addSource(id,spec){assert(!sources.has(id));sources.set(id,{...spec,setData(data){writes.source++;this.data=data;}});},getSource:id=>sources.get(id),removeSource:id=>sources.delete(id),
    addLayer(layer,anchor){assert.equal(anchor,'selected-location');assert(!layers.has(layer.id));layers.set(layer.id,layer);},getLayer:id=>layers.get(id),removeLayer:id=>layers.delete(id),
    setPaintProperty(id,key,value){writes.paint++;layers.get(id).paint[key]=value;},on(type,fn){assert.equal(type,'moveend');moves.add(fn);},off(_type,fn){moves.delete(fn);},move(){for(const fn of moves)fn();}};
  if(canvasLabels)Object.assign(map,{hasImage:id=>images.has(id),addImage(id,image){assert(!images.has(id));images.set(id,image);},removeImage:id=>images.delete(id)});
  const host=new window.SloiModules.Host({map});
  const registration = { register(manifest, activate) {
    host.register(manifest, ctx => activate({ ...ctx,
      getView: () => overrideView ? overrideView(ctx.getView()) : ctx.getView(),
      onMove: callback => ctx.onMove(view => callback(overrideView ? overrideView(view) : view)),
      setGeoJson: (type, data, options) => {
        work.publishes.push(type);
        return ctx.setGeoJson(type, data, options);
      },
    }));
  } };
  window.SloiLiveTransport.register(registration,{onJourneyPositions, ...watchCallbacks});
  return {api:window.SloiLiveTransport,host,map,sources,layers,images,requests,timers,visibility,document,writes,work,
    async advance(ms){const target=now+ms;for(let attempts=0;attempts<100;attempts++){const due=[...timers].filter(([,t])=>t.time<=target).sort((a,b)=>a[1].time-b[1].time)[0];if(!due)break;now=due[1].time;timers.delete(due[0]);due[1].fn();await flush();}now=target;await flush();},
    async online(value){window.navigator.onLine=value;network.get(value?'online':'offline')?.();await flush();},
    async hide(value){document.hidden=value;for(const fn of [...visibility])fn();await flush();},
    data(type='bus'){return sources.get(`module-spb-live:${type}-source`)?.data;}};
}

// The real module starts silently disabled and respects the official NE/SW bbox.
let h=harness(async()=>response([vehicle(1),vehicle(2,'tram','3'),vehicle(3,'trolley','17')]));
assert.equal(h.requests.length,0);assert.equal(h.host.get('spb-live').enabled,false);
await h.host.enable('spb-live');
assert.equal(h.host.get('spb-live').status,'ready');assert.equal(h.requests.length,1);
let request=new URL(h.requests[0].url);
assert.equal(request.pathname,'/api/visary/geometry/vehicle');assert.equal(request.searchParams.get('bbox'),'30.34500,59.94000,30.31000,59.92000');
assert.equal(request.searchParams.get('transport'),'bus,tram,trolley');assert.equal(h.requests[0].options.cache,'no-store');
assert.equal(h.sources.size,3);assert.equal(h.layers.size,13);assert.equal(h.data().features[0].properties.name,'49 · Автобус');
assert.equal(h.data().features[0].properties.label,'49');
assert.deepEqual(['bus','tram','trolley'].map(type=>h.data(type).features[0].properties.color),
  ['#1a73f0','#eb5a2b','#c48900'],'Default markers use a distinct color for each transport mode');
assert.equal(h.data().features[0].properties.kind,'vehicle');assert.equal(h.data().features[0].properties.timeConfirmed,true);
assert.equal(h.data().features[0].properties.statusText,'Позиция от 16:22:29 · Получено 16:22:37 · Курс 341°');
assert.equal(h.layers.get('module-spb-live:bus-label').layout['text-field'][1][1],'label');
assert.equal(h.layers.get('module-spb-live:bus-point').minzoom,12);
assert.equal(h.layers.get('module-spb-live:bus-label').minzoom,13);
for (const type of ['bus','tram','trolley']) {
  assert.equal(h.layers.get(`module-spb-live:${type}-point`).paint['circle-opacity'],1);
  assert.equal(h.layers.get(`module-spb-live:${type}-label`).paint['text-opacity'],1);
}
await h.advance(15999);assert.equal(h.requests.length,1);
await h.advance(1);assert.equal(h.requests.length,2,'Positions are re-fetched, not cached for five minutes');
await h.host.configure('spb-live',{route:'4а',tram:false,trolley:false});
request=new URL(h.requests.at(-1).url);assert.equal(request.searchParams.get('transport'),'bus');assert.equal(h.data().features.length,0,'A route filter cannot leak another route');
await h.host.configure('spb-live',{bus:false});assert.equal(h.data().features.length,0);const count=h.requests.length;
await h.advance(64000);assert.equal(h.requests.length,count,'All types off must not poll');h.host.dispose();assert.equal(h.layers.size,1);assert.equal(h.visibility.size,0);

// The portal's fleet number and registration are separate from the public
// route number. Electric transport uses its fleet number in both fields.
const watchFixes = [];
const busWithNumbers = { ...vehicle(730), VehicleLabel: '7052', LicencePlate: 'Р677ТО198' };
const tramWithNumbers = { ...vehicle(731, 'tram', '45'), VehicleLabel: '5555', LicencePlate: '5555' };
const trolleyWithNumbers = { ...vehicle(732, 'trolley', '17'), VehicleLabel: '4321', LicencePlate: 'А123ВС178' };
const activeWatch = { vehicleId: '730', type: 'bus', number: '49', routeId: '1278' };
h = harness(async () => response([busWithNumbers, tramWithNumbers, trolleyWithNumbers]), false, undefined, undefined, {
  getWatchedVehicle: () => activeWatch,
  onWatchedPosition: position => watchFixes.push(plain(position)),
});
await h.host.enable('spb-live');
let numbered = h.data().features[0].properties;
assert.equal(numbered.label, '49');
assert.equal(numbered.fleetNumber, '7052');
assert.equal(numbered.plateNumber, 'Р677ТО198');
assert.equal(numbered.detail, 'Бортовой № 7052 · Госномер Р677ТО198');
numbered = h.data('tram').features[0].properties;
assert.equal(numbered.fleetNumber, '5555');
assert.equal(numbered.plateNumber, undefined);
assert.equal(numbered.detail, 'Бортовой № 5555');
assert.equal(h.data('trolley').features[0].properties.detail, 'Бортовой № 4321 · Госномер А123ВС178');
assert.deepEqual(watchFixes[0], {
  vehicleId: '730', routeId: '1278', type: 'bus', number: '49', fleetNumber: '7052', plateNumber: 'Р677ТО198',
  coordinates: [30.33, 59.93], observedAt: Date.parse(busWithNumbers.DateTime), expiresAt: AT + 40000, color: '#1a73f0',
});
await h.advance(16000);
assert.equal(watchFixes.length, 1, 'Repeated GPS data never extends marker lifetime');
await h.host.configure('spb-live', { route: '45', bus: false });
assert.equal(h.data().features.length, 0, 'The tracked bus is excluded from the preset layer');
assert.equal(h.data('tram').features.length, 1);
assert.equal(watchFixes.at(-1).vehicleId, '730', 'The same poll locates the selected bus even while its type is filtered');
assert.match(new URL(h.requests.at(-1).url).searchParams.get('transport'), /bus/);
h.host.dispose();
assert.equal(watchFixes.at(-1), null);

// A city-wide response has many shared timestamps, even when every vehicle
// has a separate millisecond fix. Keep the observation time precise while
// reusing parsed values and the displayed Moscow-time label.
const busyFeed = Array.from({length:1000}, (_, index) => vehicle(index + 1,
  ['bus','tram','trolley'][index % 3], String(index % 90 + 1),
  new Date(AT - 1000 - index % 20 * 1000).toISOString()));
const busyOptions = {bounds:[[30.31,59.92],[30.345,59.94]],
  types:['bus','tram','trolley'],receivedAt:AT};
h=harness(async()=>response([]));
let busyData=h.api.normalizeVehicles(busyFeed,busyOptions);
assert.equal(Object.values(busyData).reduce((count, collection)=>count+collection.features.length,0),1000);
assert.equal(h.work.parses,20,'Parse each shared timestamp once, including the clock-inference pass');
assert.equal(h.work.isoFormats,20,'Reuse precise ISO strings only for shared timestamps');
assert.equal(h.work.clocks,21,'Format twenty distinct seconds plus the common arrival time');
const millisecondFeed=busyFeed.map((row,index)=>({
  ...row,DateTime:new Date(Date.parse(row.DateTime)-index-1).toISOString(),
}));
h.work.parses=0;h.work.isoFormats=0;h.work.clocks=0;
busyData=h.api.normalizeVehicles(millisecondFeed,busyOptions);
assert.equal(h.work.parses,1000);
assert.equal(h.work.isoFormats,1000);
assert.equal(h.work.clocks,21);
for(const feature of Object.values(busyData).flatMap(collection=>collection.features)){
  assert.equal(feature.properties.observationTime,millisecondFeed[Number(feature.properties.vehicleId)-1].DateTime);
  assert.equal(feature.properties.receivedAt,String(AT));
}
h.host.dispose();

// Each refinement page can contain fixes already accepted from the parent.
// Their feature sizes and unchanged source snapshots are reused. A later
// update to a single bus only submits the bus layer to the host.
const newerFeed=[{...busyFeed[0],DateTime:new Date(AT+8000).toISOString(),
  Location:{Longitude:30.331,Latitude:59.93}},...busyFeed.slice(1)];
h=harness(async(_url,_options,n)=>{
  const payload=n<=5?busyFeed:newerFeed;
  const page=(n-1)%5;
  return response(page===0?payload:payload.slice((page-1)*250,page*250));
});
await h.host.enable('spb-live');
assert.equal(h.requests.length,5);
assert.deepEqual(h.work.publishes,['bus','tram','trolley','bus','tram','trolley']);
assert.equal(h.work.featureEncodes,1000,'Refined pages reuse the retained feature sizes');
assert.equal(h.work.featureBuffers,0,'Small records use a shared byte buffer');
assert.equal(h.work.scratchBuffers,1);
assert.equal(h.work.parses,25,'Shared timestamps are parsed once across the parent and child pages, and merge reuses the accepted time');
assert.equal(h.work.clocks,21,'Refined pages reuse already accepted observation labels');
const acceptedTram=h.data('tram'), acceptedTrolley=h.data('trolley');
const otherBusReceipt=h.data().features.find(feature=>feature.id==='bus:4').properties.receivedAt;
await h.advance(16000);
assert.equal(h.requests.length,10);
assert.deepEqual(h.work.publishes.slice(6),['bus']);
assert.equal(h.work.featureEncodes,1001);
assert.equal(h.work.featureBuffers,0);
assert.equal(h.work.scratchBuffers,1);
assert.equal(h.work.parses,51,'The next poll has an independent cache and one additional new observation');
assert.equal(h.work.clocks,23,'Only the new bus needs its Moscow-time label formatted');
assert.equal(h.data('tram'),acceptedTram);
assert.equal(h.data('trolley'),acceptedTrolley);
assert.equal(h.data().features.find(feature=>feature.id==='bus:1').geometry.coordinates[0],30.331);
assert.equal(h.data().features.find(feature=>feature.id==='bus:4').properties.receivedAt,otherBusReceipt);
assert.equal(['bus','tram','trolley'].reduce((count,type)=>count+h.data(type).features.length,0),1000);
h.host.dispose();

// Clock-anomalous data remains unconfirmed, and a stale record is not revived
// merely because it arrived in the same successful HTTP response as fresh ones.
h=harness(async()=>response([]));
const bounds=[[30.31,59.92],[30.345,59.94]],types=['bus','tram','trolley'];
let parsed=h.api.normalizeVehicles([
  vehicle(1,'bus','49','2026-11-17T16:22:29Z'),vehicle(2,'trolley','17','2026-11-17T16:00:33Z'),
  vehicle(3,'tram','3','2026-11-17T16:21:00Z'),vehicle(4,'subway','1'),vehicle(5,'bus','49','2026-11-17T16:22:29Z',40),
  vehicle(1,'bus','49','2026-11-17T16:22:29Z'),
],{bounds,types,receivedAt:AT,referenceTime:AT});
assert.equal(parsed.bus.features.length,1);assert.equal(parsed.trolley.features.length,0,'25-minute-old trolley must not look current');
assert.equal(parsed.bus.features[0].properties.timeConfirmed,false);assert.match(parsed.bus.features[0].properties.statusText,/не подтверждено/);
assert.match(parsed.tram.features[0].properties.statusText,/Позиция могла устареть/);
const oldPosition=h.api.normalizeVehicles([vehicle(6,'bus','49','2026-11-17T13:21:36Z')],{bounds,types,receivedAt:AT}).bus.features[0];
assert.equal(oldPosition.properties.timeConfirmed,true);
assert.equal(oldPosition.properties.statusText,'Позиция от 16:21:36 · Получено 16:22:37 · Позиция могла устареть · Курс 341°');
parsed=h.api.normalizeVehicles([vehicle(1,'bus','4А'),vehicle(2,'bus','49')],{bounds,types,route:'4а',receivedAt:AT});
assert.equal(parsed.bus.features.length,1);assert.equal(parsed.bus.features[0].properties.route,'4А');
parsed=h.api.normalizeVehicles([vehicle(1,'bus','49',''),vehicle(2,'bus','49','2026-11-17T18:22:29Z'),vehicle(3,'bus','49','2026-11-17T12:00:00Z')],{bounds,types,receivedAt:AT});
assert.equal(parsed.bus.features.length,0, "Missing, implausibly future and stale positions are not live vehicles");
const inferred=h.api.normalizeVehicles([vehicle(88,'bus','49',new Date(AT+3*3600000).toISOString())],{bounds,types,receivedAt:AT});
assert.equal(inferred.bus.features[0].properties.observationTime,new Date(AT).toISOString(),'Motion orders the corrected observation time, not the raw Moscow-as-Z string');
const badClock=h.api.normalizeVehicles([vehicle(88,'bus','49',new Date(AT+3600000).toISOString())],{bounds,types,receivedAt:AT});
assert.equal(badClock.bus.features.length,0,'Untrusted future time cannot poison the interpolation high-water mark');
const nightTime=Date.parse("2026-12-12T00:06:06Z");
let ignored=0;
const night=h.api.normalizeVehicles([vehicle(1,'bus','76','2026-12-12T01:33:12Z'),
  vehicle(2,'trolley','1','2026-12-12T01:10:09Z')],{bounds,types,receivedAt:nightTime,onStale:()=>ignored++});
assert.equal(ignored,2);
assert(!Object.values(night).some(collection=>collection.features.length),'An entirely stale nighttime response does not revive vehicles');
const outlier=h.api.normalizeVehicles([vehicle(1,'tram','45','2026-12-12T03:05:56Z'),
  vehicle(2,'tram','45','2026-12-12T14:00:00Z')],{bounds,types,receivedAt:nightTime});
assert.equal(outlier.tram.features.length,1);
assert.equal(outlier.tram.features[0].properties.observationTime,'2026-12-12T00:05:56.000Z');
assert.equal(h.api.viewport({zoom:11,bounds}),null);assert.equal(h.api.viewport({zoom:15,bounds:[[-1,50],[0,51]]}),null);
const manualArea=bounds=>plain(h.api.viewport({zoom:9,distanceVisible:true,bounds}));
assert.deepEqual(manualArea([[390,59],[391,89]]),[[30,59.45],[31,60.45]]);
assert.deepEqual(manualArea([[-330,59],[-329,89]]),[[30,59.45],[31,60.45]]);
assert.deepEqual(manualArea([[-200,-89],[30,89]]),[[29.3,59.45],[30,60.45]]);
for(const invalid of [[[170,-89],[190,89]],[[20,64],[40,75]],[[40,59],[30,61]],[[29,59],[Infinity,61]]]) {
  assert.equal(manualArea(invalid),null,'Only finite, ordered bounds intersecting coverage can request the feed');
}
assert.throws(()=>h.api.normalizeVehicles({}, {bounds,types,receivedAt:AT}),/несовместимый/);h.host.dispose();

// Saved sets select typed route numbers, not destinations or substrings, and
// retain their own colors even when two transport modes share a number.
h=harness(async()=>response([]));
const routes=[{type:'bus',number:' 49 ',color:'#1565C0'},{type:'tram',number:'49',color:'#B3261E'},
  {type:'trolley',number:'17',color:'#006C4C'},{type:'bus',number:'4а',color:'#7D5260'},
  {type:'bus',number:'1',color:'#8051AA'}];
const normalizedRoutes=h.api.normalizeRoutes(routes);
assert.deepEqual(plain(normalizedRoutes),routes.map(item=>({...item,number:item.number.trim(),color:item.color.toLowerCase()})));
assert(Object.isFrozen(normalizedRoutes));assert(normalizedRoutes.every(Object.isFrozen));
assert.equal(h.api.normalizeRoutes(null),null);assert.deepEqual(plain(h.api.normalizeRoutes([])),[]);
assert.equal(h.api.parseRoutes(''),null);assert.deepEqual(plain(h.api.parseRoutes('[]')),[]);
assert.deepEqual(plain(h.api.parseRoutes(JSON.stringify(routes))),plain(normalizedRoutes));
parsed=h.api.normalizeVehicles([vehicle(1,'bus','49'),vehicle(2,'tram','49'),vehicle(3,'trolley','49'),
  vehicle(4,'bus','149'),vehicle(5,'trolley','17'),vehicle(6,'bus','4А'),vehicle(7,'bus','1')],
  {bounds,types,route:'ignored legacy filter',routes,receivedAt:AT});
assert.deepEqual(plain(parsed.bus.features.map(f=>[f.properties.label,f.properties.color,f.properties.name])),
  [['49','#1565c0','49 · Автобус'],['4А','#7d5260','4А · Автобус'],['1','#8051aa','1 · Автобус']]);
assert.deepEqual(plain(parsed.tram.features.map(f=>[f.properties.label,f.properties.color])),[['49','#b3261e']]);
assert.deepEqual(plain(parsed.trolley.features.map(f=>f.properties.label)),['17']);
parsed=h.api.normalizeVehicles([vehicle(1)],{bounds,types,routes:[],receivedAt:AT});
assert.equal(parsed.bus.features.length,0,'An explicitly empty set cannot reveal all routes');
parsed=h.api.normalizeVehicles([vehicle(1,'bus','49','2026-11-17T12:00:00Z')],{bounds,types,routes,receivedAt:AT});
assert.equal(parsed.bus.features.length,0,'Preset membership does not revive stale positions');
for(const malformed of [undefined,{},'49',Array(21).fill(routes[0]),[null],[{...routes[0],type:'subway'}],
  [{...routes[0],number:''}],[{...routes[0],number:'1234567890123'}],[{...routes[0],number:'49\n'}],
  [{...routes[0],color:'red'}],[{...routes[0],color:'#fff'}],[{...routes[0],extra:'unexpected'}],
  [routes[0],{...routes[0],number:'49'}],[{...routes[0],number:'4а'},{...routes[0],number:'4А'}]]){
  assert.throws(()=>h.api.normalizeRoutes(malformed),undefined,`Reject malformed preset ${JSON.stringify(malformed)}`);
}
for(const malformed of [null,[],{},'null','{}','{broken','x'.repeat(8193)]) assert.throws(()=>h.api.parseRoutes(malformed));
h.host.dispose();

// An active set determines the queried modes independently of stale legacy
// checkboxes, shares the three owned sources, and never polls an empty set.
h=harness(async()=>response([vehicle(1,'bus','49'),vehicle(2,'tram','49'),vehicle(3,'trolley','17'),vehicle(4,'bus','149')]),true);
await h.host.configure('spb-live',{bus:false,tram:false,trolley:false,route:'irrelevant overlong legacy number',routes:JSON.stringify(routes)});
await h.host.enable('spb-live');
assert.equal(h.host.get('spb-live').status,'ready');assert.equal(h.sources.size,3);
assert.equal(new URL(h.requests[0].url).searchParams.get('transport'),'bus,tram,trolley');
assert.equal(h.data().features.length,1);assert.equal(h.data('tram').features.length,1);assert.equal(h.data('trolley').features.length,1);
assert.equal(h.data().features[0].properties.color,'#1565c0');
assert.equal(h.data().features[0].properties.__moduleColor,'#1565c0');
assert.deepEqual(plain(h.layers.get('module-spb-live:bus-point').paint['circle-color']),['coalesce',['get','__moduleColor'],'#1a73f0']);
assert.deepEqual([...h.host.entry('spb-live').session.labelImages.keys()].sort(),['vehicle|#006c4c|17','vehicle|#1565c0|49','vehicle|#b3261e|49']);
assert.equal(h.images.size,3,'Only the three visible route badges are allocated');
const firstColorImages=new Map(h.images);
await h.host.configure('spb-live',{routes:JSON.stringify([{type:'bus',number:'49',color:'#ff8800'}])});
assert.equal(new URL(h.requests.at(-1).url).searchParams.get('transport'),'bus');
assert.equal(h.data().features[0].properties.color,'#ff8800');assert.equal(h.data('tram').features.length,0);
assert.deepEqual([...h.host.entry('spb-live').session.labelImages.keys()],['vehicle|#ff8800|49']);
assert.equal(h.images.size,1);assert([...firstColorImages].every(([id,image])=>h.images.get(id)!==image));
await h.host.configure('spb-live',{routes:'[]'});const emptyRequests=h.requests.length;
assert.equal(h.images.size,0);await h.advance(64000);assert.equal(h.requests.length,emptyRequests);
await h.host.configure('spb-live',{routes:'',bus:true,route:'49'});assert.equal(h.data().features.length,1);
assert.equal(h.data().features[0].properties.color,'#1a73f0','Leaving a preset restores transport mode colors');
await h.host.configure('spb-live',{routes:'null'});assert.equal(h.host.get('spb-live').status,'error');
assert.equal(h.sources.size,0);assert.equal(h.images.size,0);assert.equal(h.timers.size,0);assert.equal(h.visibility.size,0);h.host.dispose();

h=harness(async()=>response([vehicle(1),{...vehicle(2),RouteId:9999},vehicle(3,'tram','49')]),true);
await h.host.configure('spb-live',{routes:JSON.stringify([{type:'tram',number:'49',color:'#a22273'}])});
await h.host.enable('spb-live');
assert.deepEqual(plain(h.data('tram').features.map(feature=>feature.properties.vehicleId)),['3']);
await h.host.setPreview('spb-live',{enabled:true,settings:{previewRouteId:'1278',
  routes:JSON.stringify([{type:'bus',number:'49',color:'#1565c0'}])}});
assert.deepEqual(plain(h.data().features.map(feature=>feature.properties.vehicleId)),['1'],'Another bus with the same number is outside this route preview');
assert.equal(h.data().features[0].properties.routeId,'1278');
assert.equal(h.data().features[0].properties.routeDirection,1);
assert.equal(h.data().features[0].properties.color,'#1565c0');
assert.equal(h.data('tram').features.length,0);
await h.host.setPreview('spb-live',null);
assert.equal(h.data().features.length,0);
assert.equal(h.data('tram').features[0].properties.color,'#a22273');
assert.equal([...h.timers.values()].filter(timer=>timer.delay===16000).length,1);
h.map.zoom=11.5;
await h.host.refresh('spb-live');
assert.equal(h.data('tram').features.length,0);
const wideRequests=h.requests.length;
await h.host.setPreview('spb-live',{enabled:true,settings:{previewRouteId:'1278',
  routes:JSON.stringify([{type:'bus',number:'49',color:'#1565c0'}])}});
assert.equal(h.requests.length,wideRequests+1,'An exact preview polls for vehicles at route overview zoom');
assert.equal(h.data().features.length,1);
h.host.dispose();

let resolveOldPreset,oldPresetSignal;
h=harness(async(_url,options,n)=>{
  if(n===1){oldPresetSignal=options.signal;return new Promise(resolve=>{resolveOldPreset=resolve;});}
  return response([vehicle(2,'bus','1'),vehicle(3,'bus','49')]);
},true);
await h.host.configure('spb-live',{routes:JSON.stringify([{type:'bus',number:'49',color:'#1565c0'}])});
const oldPresetEnable=h.host.enable('spb-live');await flush();
await h.host.configure('spb-live',{routes:JSON.stringify([{type:'bus',number:'1',color:'#aa2255'}])});
assert.equal(oldPresetSignal.aborted,true);assert.equal(h.data().features.length,1);
assert.equal(h.data().features[0].properties.label,'1');assert.equal(h.data().features[0].properties.color,'#aa2255');
resolveOldPreset(response([vehicle(1,'bus','49')]));await oldPresetEnable;await flush();
assert.equal(h.data().features[0].properties.label,'1','An old preset reply cannot resurrect its numbers or colors');
assert.equal([...h.timers.values()].filter(timer=>timer.delay===16000).length,1);h.host.dispose();

// An aborted in-flight viewport reply can neither overwrite the newer view nor
// create a second polling loop. Cleanup owns all timers/listeners/sources.
let resolveOld,oldSignal;
h=harness(async(_url,options,n)=>{
  if(n===2){oldSignal=options.signal;return new Promise(resolve=>{resolveOld=resolve;});}
  return response([vehicle(n,'bus','49',new Date(AT+n*16000-1000).toISOString(),n===3?30.34:30.33)]);
});
await h.host.enable('spb-live');await h.advance(16000);assert.equal(h.requests.length,2);
h.map.bounds=[[30.335,59.92],[30.35,59.94]];h.map.move();await h.advance(120);assert.equal(oldSignal.aborted,true);assert.equal(h.requests.length,3);
assert.equal(h.data().features[0].geometry.coordinates[0],30.34);
resolveOld(response([vehicle(999)]));await flush();assert.equal(h.data().features[0].geometry.coordinates[0],30.34);
assert.equal([...h.timers.values()].filter(t=>t.delay===16000).length,1);
await h.hide(true);assert.equal(h.data().features.length,0);const hiddenCount=h.requests.length;
await h.advance(64000);assert.equal(h.requests.length,hiddenCount);
await h.hide(false);assert.equal(h.requests.length,hiddenCount+1);
await h.host.setSuspended(true);assert.equal(h.sources.size,0);const suspendedCount=h.requests.length;
await h.advance(64000);assert.equal(h.requests.length,suspendedCount);
await h.host.setSuspended(false);assert.equal(h.requests.length,suspendedCount+1);
h.host.disable('spb-live');assert.equal(h.sources.size,0);assert.equal(h.visibility.size,0);assert.equal(h.timers.size,0);h.host.dispose();

// One missing poll keeps a labelled fix while the next poll has time to complete.
// Persistent failures maintain one poll timer and the next fresh reply clears the warning.
const state = h => h.host.get('spb-live');
function expectRetry(h, held = false) {
  assert.equal(state(h).enabled,true);
  assert.equal(state(h).status,'ready');
  assert.equal(state(h).error,null);
  assert.match(state(h).warning,/Повторим автоматически/);
  assert.equal(h.sources.size,3);
  assert.equal(h.data().features.length,held ? 1 : 0);
  if (held) assert.match(h.data().features[0].properties.statusText,/^Последняя позиция/);
  assert([...h.timers.values()].some(t=>t.delay===16000));
  assert.equal(h.timers.size,held ? 2 : 1);
}
h=harness(async(_u,_o,n)=>n===1 || n===4 ? response([vehicle(n)]) : response({},503));
await h.host.enable('spb-live');
assert.equal(h.data().features[0].properties.vehicleId,'1');
await h.advance(16000);
expectRetry(h,true);
await h.advance(15999);
assert.equal(h.requests.length,2);
await h.advance(1);
assert.equal(h.requests.length,3);
expectRetry(h,true);
await h.advance(7999);
assert.match(h.data().features[0].properties.statusText,/Получено 16:22:37/);
await h.advance(1);
expectRetry(h);
await h.advance(8000);
assert.equal(h.requests.length,4);
assert.equal(h.data().features[0].properties.vehicleId,'4');
assert.equal(state(h).warning,null);
h.host.dispose();

// At the city overview only an active line or A→B preview gets the lower
// threshold. A saved set with the very same numbers still starts at z12.
const wideBox=[[30.1,59.73],[30.5,60.13]];
const linePreview={enabled:true,settings:{previewRouteId:'1278',
  routes:JSON.stringify([{type:'bus',number:'49',color:'#1565c0'}])}};
h=harness(async()=>response([vehicle(1)]));
h.map.bounds=wideBox;h.map.zoom=8;
await h.host.configure('spb-live',{routes:linePreview.settings.routes});
await h.host.enable('spb-live');
assert.equal(h.requests.length,0);
const journey=h.api.journeyPreview([{legs:[{mode:'transit',type:'bus',routeNumber:'49'}]}]);
for(const preview of [linePreview,journey]){
  const before=h.requests.length;
  await h.host.setPreview('spb-live',preview);
  assert.equal(h.requests.length,before+1);
  assert.equal(h.data().features.length,1);
  assert.equal(h.layers.get('module-spb-live:bus-point').minzoom,8);
  h.map.zoom=7.99;h.map.move();await h.advance(120);
  assert.equal(h.data().features.length,0);
  assert.equal(h.timers.size,0);
  await h.host.setPreview('spb-live',null);
  h.map.zoom=8;h.map.move();await h.advance(120);
  assert.equal(h.requests.length,before+1);
}
h.map.zoom=11.99;h.map.move();await h.advance(120);
assert.equal(h.requests.length,2);
h.map.zoom=12;h.map.move();await h.advance(120);
assert.equal(h.requests.length,3);
assert.equal(h.layers.get('module-spb-live:bus-point').minzoom,12);
h.host.dispose();

// Visibility overrides work without changing the camera, clear the feed when
// hidden, and never relax the geographical scope of the municipal endpoint.
let distanceVisible = false, answerHiddenRequest;
h = harness(async (_url, _options, n) => n === 2
  ? new Promise(resolve => { answerHiddenRequest = resolve; })
  : response([vehicle(n)]), false, undefined, view => ({ ...view, distanceVisible }));
await h.host.enable('spb-live');
assert.equal(h.requests.length, 0, 'A hidden layer starts without loading live positions');
assert.equal(h.sources.size,3);
assert.deepEqual(h.writes,{source:0,paint:0},'Hidden activation creates empty sources only once');
h.map.move(); await h.advance(120);
assert.deepEqual(h.writes,{source:0,paint:0},'Settled moves leave hidden sources untouched');
h.map.zoom = 9;
h.map.bounds = [[-220, -89], [220, 89]];
distanceVisible = true;
h.map.move(); await h.advance(120);
assert.equal(h.requests.length, 1);
assert.equal(new URL(h.requests[0].url).searchParams.get('bbox'), '31.40000,60.45000,29.30000,59.45000');
assert.equal(h.data().features.length, 1, 'An explicitly visible layer loads beyond its default zoom');
await h.advance(16000);
distanceVisible = false;
const beforeClear={...h.writes};
h.map.move(); await h.advance(120);
assert.equal(h.requests[1].options.signal.aborted, true);
assert.equal(h.writes.source-beforeClear.source,1,'Clear only the previously populated bus source');
const afterClear={...h.writes};
answerHiddenRequest(response([vehicle(999)]));
for(let i=0;i<3;i++) {
  h.map.move(); await h.advance(120);
}
assert.deepEqual(h.writes,afterClear,'After clearing visible positions, hidden moves write neither paint nor data');
await h.advance(64000);
assert.equal(h.requests.length, 2);
assert.equal(h.data().features.length, 0);
assert.equal(h.timers.size, 0);
distanceVisible = true;
h.map.move(); await h.advance(120);
assert.equal(h.requests.length, 3);
assert.equal(h.data().features[0].properties.vehicleId, '3');
h.map.bounds = [[-1, 50], [0, 51]];
h.map.move(); await h.advance(120);
assert.equal(h.data().features.length, 0);
assert.equal(h.requests.length, 3, 'Explicit distance still cannot load positions outside Petersburg');
h.host.dispose();

// A hidden journey can still offer a shortcut to a recent bus. Never
// poll outside the user's range or extend a fix beyond its normal expiry.
const locatorUpdates = [];
h = harness(async () => response([vehicle(1)]), false,
  positions => locatorUpdates.push(plain(positions)), view => ({ ...view, distanceVisible }));
await h.host.setPreview('spb-live', journey);
assert.equal(locatorUpdates.at(-1).length, 1);
distanceVisible = false;
h.map.move(); await h.advance(32000);
assert.equal(locatorUpdates.at(-1).length, 1);
assert.equal(h.requests.length, 1);
await h.advance(8000);
assert.deepEqual(locatorUpdates.at(-1), []);
assert.equal(h.timers.size, 0);
assert.equal(h.requests.length, 1);
h.host.dispose();

// Saturation is measured before filtering. Even four saturated children
// must never trigger grandchildren. Keep the freshest observation on seams.
const crowded=(...matches)=>matches.concat(Array.from({length:1000-matches.length},(_,i)=>
  ({...vehicle(10000+i,'bus','12'),RouteId:2000})));
const bbox=({url})=>new URL(url).searchParams.get('bbox').split(',').map(Number);
const ids=h=>plain(h.data().features.map(f=>f.id)).sort();

// At street level the user should still be able to find a bus two kilometres
// away. Do not widen normal layers or publish the locator for another line.
const notices=[];
h=harness(async(_url,_options,n)=>response(n===4 ? [] :
  [vehicle(1,'bus','49',undefined,30.37),vehicle(2,'bus','15'),vehicle(3,'tram','49')]),
  false,positions=>notices.push(plain(positions)));
h.map.zoom=16.8;h.map.bounds=[[30.329,59.929],[30.331,59.931]];
await h.host.setPreview('spb-live',linePreview);
assert.deepEqual(bbox(h.requests[0]),[30.331,59.931,30.329,59.929]);
assert.deepEqual(notices,[]);
await h.host.setPreview('spb-live',journey);
assert.deepEqual(bbox(h.requests[1]),[30.404,59.967,30.256,59.893]);
assert.deepEqual(notices.at(-1),[{type:'bus',number:'49',coordinates:[30.37,59.93]}]);
assert.deepEqual(ids(h),['bus:1']);
const firstArrival=h.data().features[0].properties.receivedAt;
// A new viewport just after switching to pedestrian guidance can still
// receive exactly the same municipal observation as the previous viewport.
h.map.bounds=[[30.354,59.929],[30.356,59.931]];
h.map.move();await h.advance(120);
assert.equal(h.requests.length,3);
assert.equal(notices.at(-1).length,1);
assert.equal(h.data().features[0].properties.receivedAt,firstArrival);
assert.doesNotMatch(h.data().features[0].properties.statusText,/Последняя позиция/);
await h.advance(16000);
assert.deepEqual(ids(h),['bus:1']);
assert.deepEqual(notices.at(-1),[],'Held fixes stay on the map but should not attract the passenger to a stale position');
await h.advance(16000);
assert.equal(notices.at(-1).length,1);
assert.equal(h.data().features[0].properties.receivedAt,firstArrival);
await h.advance(7880);
assert.deepEqual(ids(h),[],'A repeated observation cannot postpone the original expiry');
await h.online(false);
assert.deepEqual(ids(h),[]);
await h.online(true);
assert.equal(notices.at(-1).length,1);
await h.host.setPreview('spb-live',null);
assert.deepEqual(notices.at(-1),[]);
assert.equal(h.timers.size,0);
h.host.dispose();
const previewHarness=fetch=>{
  const result=harness(fetch);
  result.map.bounds=wideBox;result.map.zoom=8;
  return result;
};
const seam=(offset,lon)=>vehicle(1,'bus','49',new Date(AT+offset).toISOString(),lon);
const pageAt=(n,lon,lat)=>({...vehicle(n),Location:{Longitude:lon,Latitude:lat}});
let finishChild;
h=previewHarness(async(_url,_options,n)=>{
  if(n===1)return response(crowded(seam(-4000,30.29)));
  if(n===2)return new Promise(resolve=>{finishChild=resolve;});
  if(n===3)return response(crowded(pageAt(3,30.4,59.83),seam(-2000,30.305)));
  if(n===4)return response(crowded(pageAt(4,30.2,60.03)));
  return response(crowded(pageAt(5,30.4,60.03)));
});
const refining=h.host.setPreview('spb-live',linePreview);
await flush();
assert.equal(h.requests.length,2,'Do not fan out concurrent requests');
assert.deepEqual(ids(h),['bus:1'],'The parent is published before a slow child returns');
finishChild(response(crowded(seam(-1000,30.3),pageAt(2,30.2,59.83))));
await refining;
assert.equal(state(h).status,'ready');
assert.deepEqual(h.requests.map(bbox),[
  [30.5,60.13,30.1,59.73],
  [30.3,59.93,30.1,59.73],[30.5,59.93,30.3,59.73],
  [30.3,60.13,30.1,59.93],[30.5,60.13,30.3,59.93],
]);
assert(h.requests.every(r=>new URL(r.url).searchParams.get('transport')==='bus'));
assert.deepEqual(ids(h),['bus:1','bus:2','bus:3','bus:4','bus:5']);
assert.equal(h.data().features.find(f=>f.id==='bus:1').geometry.coordinates[0],30.3);
assert(h.data().features.every(f=>!f.properties.statusText.includes('Последняя позиция')));
await h.advance(15999);
assert.equal(h.requests.length,5);
h.host.dispose();

// A failed optional refinement leaves all completed pages usable, stops the
// remaining subdivisions and resumes with a normal full-area poll.
h=previewHarness(async(_u,_o,n)=>n===1 ? response(crowded(vehicle(1))) :
  n===2 ? response([vehicle(2)]) : n===3 ? response({},503) :
  response(crowded(vehicle(3)).slice(0,999)));
await h.host.setPreview('spb-live',linePreview);
assert.equal(state(h).status,'ready');assert.equal(state(h).error,null);
assert.deepEqual(ids(h),['bus:1','bus:2']);
assert.equal(h.requests.length,3);
await h.advance(16000);
assert.equal(h.requests.length,4,'A 999-row response needs no refinement');
assert.deepEqual(bbox(h.requests[3]),bbox(h.requests[0]));
assert(ids(h).includes('bus:3'));
h.host.dispose();

// An optional page below 2 MiB can still exceed the remaining total budget.
// Exercise the streamed path without relying on a Content-Length header.
h=previewHarness(async(_u,_o,n)=>n===1 ? response(crowded(vehicle(1))) :
  new Response(JSON.stringify([vehicle(2)]).padEnd(2*1024*1024-1024)));
await h.host.setPreview('spb-live',linePreview);
assert.equal(h.requests.length,2);
assert.equal(state(h).status,'ready');assert.deepEqual(ids(h),['bus:1']);
h.host.dispose();

// The eight-second request budget is shared with the parent, not per child.
let finishParent;
h=previewHarness(async(_u,{signal},n)=>n===1
  ? new Promise(resolve=>{finishParent=resolve;})
  : new Promise((_resolve,reject)=>signal.addEventListener('abort',()=>reject(signal.reason),{once:true})));
const delayedParent=h.host.setPreview('spb-live',linePreview);
await flush();await panEast(h,.02);await h.advance(7480);
assert.equal(h.requests.length,1);
assert.equal(h.requests[0].options.signal.aborted,false);
finishParent(response(crowded(vehicle(1))));await flush();
assert.deepEqual(ids(h),['bus:1'],'The slow parent is still accepted after a small pan');
await h.advance(399);
assert.equal(h.requests[1].options.signal.aborted,false);
await h.advance(1);
assert.equal(h.requests[1].options.signal.aborted,true);
await delayedParent;
assert.equal(h.requests.length,2);
assert.equal(state(h).status,'ready');assert.deepEqual(ids(h),['bus:1']);
h.host.dispose();

// Small follow-camera corrections must not starve a pending child. Cumulative
// movement relative to the requested area eventually replaces the whole job.
let finishOldChild;
h=previewHarness(async(_u,_o,n)=>n===1 ? response(crowded(vehicle(1))) :
  n===2 ? new Promise(resolve=>{finishOldChild=resolve;}) : response([vehicle(3)]));
const oldJob=h.host.setPreview('spb-live',linePreview);
await flush();
async function panEast(h,delta){
  h.map.bounds=wideBox.map(([lon,lat])=>[lon+delta,lat]);
  h.map.move();await h.advance(120);
}
for(const delta of [.02,.04]) {
  await panEast(h,delta);
  assert.equal(h.requests.length,2);
  assert.equal(h.requests[1].options.signal.aborted,false);
}
await panEast(h,.06);
assert.equal(h.requests[1].options.signal.aborted,true);
assert.equal(h.requests.length,3);
assert.deepEqual(bbox(h.requests[2]),[30.56,60.13,30.16,59.73]);
finishOldChild(response([vehicle(999)]));await oldJob;await flush();
assert.equal(h.requests.length,3,'No remaining quadrants of a cancelled request');
assert(!ids(h).includes('bus:999'));assert(ids(h).includes('bus:3'));
await panEast(h,.07);
assert.equal(h.requests.length,3,'A tiny move must not reset the normal poll timer');
await h.advance(15880);
assert.equal(h.requests.length,4);
h.host.dispose();assert.equal(h.timers.size,0);

// Missing vehicles are retained per typed ID. Repeats and older packets do not
// move a vehicle backwards, refresh its received time, or extend the 40s window.
const fix=(id,offset,lon,type='bus')=>vehicle(id,type,'49',new Date(AT+offset).toISOString(),lon);
const snapshot=(rows,offset)=>response(rows,200,{date:new Date(AT+offset).toUTCString()});
const frames=[
  [fix(1,-5000,30.32),fix(1,0,30.33),fix(1,-2000,30.31),fix(1,0,30.34,'tram')],
  [fix(1,16000,30.335)],
  [fix(1,12000,30.321),fix(1,0,30.32,'tram')],
  [fix(1,16000,30.31),fix(1,0,30.32,'tram')],
  [fix(1,64000,30.338)],
];
h=harness(async(_u,_o,n)=>snapshot(frames[n-1]||[],(n-1)*16000));
await h.host.enable('spb-live');
assert.equal(h.data().features.length,1);
assert.equal(h.data().features[0].geometry.coordinates[0],30.33);
const firstTram=plain(h.data('tram').features[0]);
await h.advance(16000);
const secondBus=plain(h.data().features[0]);
assert.equal(secondBus.geometry.coordinates[0],30.335);
assert.match(secondBus.properties.statusText,/Получено 16:22:53/);
assert.equal(h.data('tram').features[0].properties.statusText,'Последняя позиция · '+firstTram.properties.statusText);
await h.advance(16000);
for(const [type,original] of [['bus',secondBus],['tram',firstTram]]) {
  const retained=plain(h.data(type).features[0]);
  assert.equal(retained.properties.statusText,'Последняя позиция · '+original.properties.statusText);
  retained.properties.statusText=original.properties.statusText;
  assert.deepEqual(retained,original);
}
await h.advance(8000);
assert.equal(h.data('tram').features.length,0);
await h.advance(8000);
assert.equal(h.data('tram').features.length,0,'A repeated expired fix cannot revive a marker');
assert.equal(h.data().features[0].geometry.coordinates[0],30.335);
await h.advance(8000);
assert.equal(h.data().features.length,0);
await h.advance(8000);
assert.equal(h.data().features[0].geometry.coordinates[0],30.338);
assert.doesNotMatch(h.data().features[0].properties.statusText,/Последняя позиция/);
h.host.dispose();

// Expiry is independent of successful fetches and is capped by the GPS clock.
h=harness(async(_u,_o,n)=>n===1 ? response([fix(1,-280000,30.33),fix(2,0,30.34)]) : response([]));
await h.host.enable('spb-live');
await h.advance(19999);
assert.equal(h.data().features.length,2);
assert(h.data().features.every(f=>f.properties.statusText.startsWith('Последняя позиция')));
await h.advance(1);
assert.deepEqual(plain(h.data().features.map(f=>f.id)),['bus:2']);
await h.advance(20000);
assert.equal(h.data().features.length,0);
h.host.dispose();

h=harness(async(_u,{signal},n)=>n===1 ? response([vehicle(1)])
  : new Promise((_resolve,reject)=>signal.addEventListener('abort',()=>reject(signal.reason),{once:true})));
await h.host.enable('spb-live');
await h.advance(24000);
expectRetry(h,true);
await h.advance(16000);
assert.equal(h.data().features.length,0,'An outstanding request cannot extend a marker');
h.host.dispose();
assert.equal(h.timers.size,0);

// A confirmed departure, coverage exit or offline transition clears immediately.
for(const stop of [
  async h=>{await h.online(false);await h.online(true);},
  async h=>{await h.hide(true);await h.hide(false);},
  async h=>{h.map.bounds=[[-1,50],[0,51]];h.map.move();await h.advance(120);},
  h=>h.host.configure('spb-live',{route:'12'}),
  h=>h.host.configure('spb-live',{routes:JSON.stringify([{type:'tram',number:'3',color:'#aa2255'}])}),
]) {
  h=harness(async(_u,_o,n)=>n===1 ? response([vehicle(1)]) : response([]));
  await h.host.enable('spb-live');
  await h.advance(16000);
  assert.equal(h.data().features.length,1);
  await stop(h);
  assert.equal(h.data().features.length,0);
  h.host.dispose();
  assert.equal(h.timers.size,0);
}
for(const next of [fix(1,16000,30.36),vehicle(1,'bus','12',new Date(AT+16000).toISOString())]){
  h=harness(async(_u,_o,n)=>n===1 ? response([vehicle(1)]) : snapshot([next],16000));
  await h.host.configure('spb-live',{route:'49'});
  await h.host.enable('spb-live');
  await h.advance(16000);
  assert.equal(h.data().features.length,0,'A fresh record outside the filter is not a missing record');
  h.host.dispose();
}

// Two disjoint snapshots can exceed the per-source upload budget together.
// New measurements take precedence over any carry-over from the last poll.
h=harness(async(_u,_o,n)=>snapshot(Array.from({length:1800},(_,i)=>fix(n*2000+i,(n-1)*16000,30.33)),(n-1)*16000));
await h.host.enable('spb-live');
await h.advance(16000);
assert.equal(state(h).status,'ready');
const currentIds=new Set(h.data().features.map(f=>f.id));
assert.equal(currentIds.size,h.data().features.length);
for(let id=4000;id<5800;id++)assert(currentIds.has('bus:'+id));
assert(currentIds.size<3600);
h.host.dispose();

// Account for the original byte budget with escaped strings, Cyrillic and
// supplementary Unicode characters. Keep the same accepted and retained
// records in insertion order even when the two snapshots exceed the limit.
const unicodeFrame = n => Array.from({length:1400}, (_,i)=>({
  ...fix(`машина-🚌-"\\-${n}-${i}`,(n-1)*16000,30.33), RouteShortName:'К "45" 🚌',
  VehicleLabel:'Борт-🚌-"\\-123456789', LicencePlate:'Р677ТО198',
}));
const unicodeFrames=[unicodeFrame(1),unicodeFrame(2)];
h=harness(async(_u,_o,n)=>snapshot(unicodeFrames[n-1],(n-1)*16000));
const [oldUnicode,newUnicode]=unicodeFrames.map((frame,index)=>h.api.normalizeVehicles(frame,{
  bounds,types,receivedAt:AT+index*16000,
}).bus.features);
const byteCost=feature=>Buffer.byteLength(JSON.stringify(feature),'utf8')+384;
const byteLimit=2*1024*1024-1024;
let usedBytes=newUnicode.reduce((sum,feature)=>sum+byteCost(feature),0);
assert(usedBytes<byteLimit);
const retainedUnicode=[];
for(const feature of oldUnicode){
  const bytes=byteCost(feature);
  if(usedBytes+bytes>byteLimit)continue;
  retainedUnicode.push(feature.id);usedBytes+=bytes;
}
assert(retainedUnicode.length>0&&retainedUnicode.length<oldUnicode.length);
await h.host.enable('spb-live');
await h.advance(16000);
assert.equal(state(h).status,'ready');
assert.deepEqual(plain(h.data().features.map(feature=>feature.id)),[
  ...retainedUnicode,...newUnicode.map(feature=>feature.id),
]);
assert.equal(h.work.featureBuffers,0);
h.host.dispose();

// Recoverable statuses, fetch rejection and interrupted stream reads also work
// at startup, before the module has received a position.
for (const firstFailure of [
  ...[408,425,429,503].map(status=>()=>response({},status)),
  ()=>{throw new TypeError('Failed to fetch');},
  ()=>new Response(new ReadableStream({start(controller){controller.error(new TypeError('Connection reset'));}})),
]) {
  h=harness(async(_u,_o,n)=>n===1 ? firstFailure() : response([vehicle(n)]));
  await h.host.enable('spb-live');
  expectRetry(h);
  await h.advance(16000);
  assert.equal(h.requests.length,2);
  assert.equal(h.data().features[0].properties.vehicleId,'2');
  assert.equal(state(h).warning,null);
  h.host.dispose();
}
h=harness(async(_u,{signal},n)=>n===1
  ? new Promise((_resolve,reject)=>signal.addEventListener('abort',()=>reject(signal.reason),{once:true}))
  : response([vehicle(n)]));
const timedOutEnable=h.host.enable('spb-live');
await flush();
await h.advance(7999);
assert.equal(state(h).status,'loading');
assert.equal(h.requests[0].options.signal.aborted,false);
await h.advance(1);
await timedOutEnable;
assert.equal(h.requests[0].options.signal.aborted,true);
expectRetry(h);
await h.advance(16000);
assert.equal(h.requests.length,2);
assert.equal(state(h).warning,null);
h.host.dispose();

// Waiting retries stop when the layer or view no longer calls for live data.
for (const stop of [
  h=>h.hide(true),
  h=>h.host.setSuspended(true),
  h=>h.host.disable('spb-live'),
  async h=>{h.map.zoom=11;h.map.move();await h.advance(120);},
  async h=>{h.map.bounds=[[-1,50],[0,51]];h.map.move();await h.advance(120);},
  h=>h.host.configure('spb-live',{routes:'[]'}),
]) {
  h=harness(async()=>response({},503));
  await h.host.enable('spb-live');
  expectRetry(h);
  await stop(h);
  assert.equal(h.timers.size,0);
  assert.equal(state(h).warning,null);
  await h.advance(64000);
  assert.equal(h.requests.length,1);
  h.host.dispose();
}

// Old in-flight retry results cannot change the warning or markers of a new preset.
let rejectOldRetry;
h=harness(async(_u,_o,n)=>{
  if(n===1)return response({},503);
  if(n===2)return new Promise((_resolve,reject)=>{rejectOldRetry=reject;});
  return response([vehicle(n,'bus','1')]);
});
await h.host.enable('spb-live');
await h.advance(16000);
await h.host.configure('spb-live',{routes:JSON.stringify([{type:'bus',number:'1',color:'#aa2255'}])});
assert.equal(h.requests[1].options.signal.aborted,true);
assert.equal(h.data().features[0].properties.label,'1');
assert.equal(state(h).warning,null);
rejectOldRetry(new TypeError('Late network failure'));
await flush();
assert.equal(h.data().features[0].properties.label,'1');
assert.equal(state(h).warning,null);
assert.deepEqual([...h.timers.values()].map(timer=>timer.delay).sort(),[16000,40000]);
h.host.dispose();

// Ignore a failure for a viewport that was left before moveend fired.
let failOldView;
h=harness(async(_u,_o,n)=>n===2 ? new Promise(resolve=>{failOldView=resolve;}) : response([vehicle(n,'bus','49',undefined,30.34)]));
await h.host.enable('spb-live');
await h.advance(16000);
h.map.bounds=[[30.335,59.92],[30.35,59.94]];
h.map.move();
failOldView(response({},503));
await flush();
assert.equal(h.data().features[0].properties.vehicleId,'1');
assert.equal(state(h).warning,null);
await h.advance(120);
assert.deepEqual(plain(h.data().features.map(f=>f.properties.vehicleId)),['1','3']);
assert.match(h.data().features[0].properties.statusText,/Последняя позиция/);
assert.doesNotMatch(h.data().features[1].properties.statusText,/Последняя позиция/);
assert.deepEqual([...h.timers.values()].map(timer=>timer.delay).sort(),[16000,23880]);
h.host.dispose();

// Permanent HTTP errors and incompatible responses still stop the module.
h=harness(async(_u,_o,n)=>n===2 ? response({},403) : response([vehicle(n)]));
await h.host.enable('spb-live');
await h.advance(16000);
assert.equal(state(h).status,'error');
assert.match(state(h).error,/403/);
assert.equal(h.sources.size,0);
assert.equal(h.timers.size,0);
await h.host.enable('spb-live');
assert.equal(h.data().features[0].properties.vehicleId,'3');
h.host.dispose();
for(const make of [()=>response({},404),()=>new Response('{broken'),()=>response({}),()=>new Response('x',{headers:{'content-length':String(3*1024*1024)}}),()=>new Response('x'.repeat(2*1024*1024+1))]){
  h=harness(async()=>make());await h.host.enable('spb-live');assert.equal(h.host.get('spb-live').status,'error');assert.equal(h.sources.size,0);assert.equal(h.timers.size,0);assert.equal(h.visibility.size,0);h.host.dispose();
}

// Label rasterization has a hard texture budget, reuses live names and releases
// old viewport labels instead of accumulating texture/cleanup objects forever.
h=harness(async()=>response([]),true);let labelContext;
const labels=prefix=>({type:'FeatureCollection',features:Array.from({length:200},(_,i)=>({type:'Feature',properties:{label:`${prefix}${i}`},geometry:{type:'Point',coordinates:[30.33,59.93]}}))});
const badgeManifest={id:'badges',apiVersion:1,version:'1',title:'Badges',capabilities:['geojson'],defaults:{}};
h.host.register(badgeManifest,ctx=>{labelContext=ctx;ctx.setGeoJson('points',labels('A'),{pointLabel:'label'});});
await h.host.enable('badges');assert.equal(h.images.size,128);assert.equal(h.host.get('badges').status,'ready');
let labelled=h.sources.get('module-badges:points-source').data.features.filter(f=>f.properties.__moduleLabelImage);
assert.equal(labelled.length,128);assert.equal(h.layers.get('module-badges:points-label').layout['icon-image'][1],'__moduleLabelImage');
const cleanupCount=h.host.entry('badges').session.cleanups.length, oldIds=[...h.images.keys()];
labelContext.setGeoJson('points',labels('B'),{pointLabel:'label'});
assert.equal(h.images.size,128);assert(oldIds.every(id=>!h.images.has(id)));assert.equal(h.host.entry('badges').session.cleanups.length,cleanupCount);
labelContext.setGeoJson('points',{type:'FeatureCollection',features:[]},{pointLabel:'label'});assert.equal(h.images.size,0);
labelContext.setGeoJson('points',labels('C'),{pointLabel:'label'});h.host.disable('badges');assert.equal(h.images.size,0);assert.equal(h.layers.size,1);h.host.dispose();
h=harness(async()=>response([]),true);const foreign={foreign:true};h.images.set('module-badges:label-0',foreign);
h.host.register(badgeManifest,ctx=>ctx.setGeoJson('points',{type:'FeatureCollection',features:[labels('D').features[0]]},{pointLabel:'label'}));
await h.host.enable('badges');h.host.disable('badges');assert.equal(h.images.get('module-badges:label-0'),foreign);h.host.dispose();
for(const options of [{pointLabel:['get','x']},{pointRadius:17},{pointOpacity:'x;code'}]){
  h=harness(async()=>response([]),true);h.host.register(badgeManifest,ctx=>ctx.setGeoJson('points',labels('X'),options));
  await h.host.enable('badges');assert.equal(h.host.get('badges').status,'error');assert.equal(h.sources.size,0);assert.equal(h.images.size,0);h.host.dispose();
}

console.log('Live transport OK: feed contract, bounded quadrant refinement, follow camera, preview zoom, typed presets, 16s polling and outage recovery, viewport cancellation, clock safety, permanent errors, cleanup and bounded data');
