import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';
const source=fs.readFileSync(fileURLToPath(new URL('../app/src/main/assets/modules/bundled.js',import.meta.url)),'utf8');
const spurSource=fs.readFileSync(new URL('../app/src/main/assets/stop-spurs.js',import.meta.url),'utf8');
const jsonResponse=(value)=>new Response(JSON.stringify(value),{headers:{'content-type':'application/json'}});
const row=(Id, Title, TransportType='bus')=>({Id, Title, Entity:'route', Data:JSON.stringify({TransportType})});
function load(fetch) {
  const sandbox={window:{fetch},AbortController,URL,URLSearchParams,TextDecoder,setTimeout,clearTimeout};
  vm.createContext(sandbox);vm.runInContext(spurSource,sandbox);vm.runInContext(source,sandbox);
  const api=sandbox.window.SloiBundledModules, definitions=new Map();
  api.register({register:(manifest,factory)=>definitions.set(manifest.id,{manifest,factory})});
  return {api,definitions};
}
const segment=(order,shape,startId='a',finishId='b')=>({Order:order,Shape:shape,
  StartStopId:startId,StartStopName:'Начало',StartStopLongitude:30.3,StartStopLatitude:59.9,
  FinishStopId:finishId,FinishStopName:'Конец',FinishStopLongitude:30.4,FinishStopLatitude:59.95});
const payload={Number:'3',Directions:[{Direction:1,Items:[segment(2,'30.4 59.95,30.5 60','b','c'),segment(1,'30.3 59.9,30.4 59.95')]},
  {Direction:2,Items:[segment(1,'30.4 59.95,30.3 59.9')]}]};
const requests=[];
const {api,definitions}=load(async(url,options)=>{requests.push({url,options});return jsonResponse(requests.length===1?[row('1329','33'),row('id/a &b','3')]:payload);});
function context(definition, overrides={}) {
  const controller=new AbortController(),rendered=[],listeners=[];
  return {controller,rendered,listeners,ctx:{signal:controller.signal,settings:{...definition.manifest.defaults,...overrides},
    getView:()=>({center:[0,0],zoom:3,bounds:[[-180,-85],[180,85]]}),setGeoJson:(...args)=>rendered.push(args),onMove:callback=>listeners.push(callback)}};
}
const bus=definitions.get('spb-bus'), state=context(bus);
await bus.factory(state.ctx);
assert.equal(requests.length,2);assert.equal(requests[0].url,'https://transport.orgp.spb.ru/api/visary/content/search?text=3');
assert.equal(requests[0].options.method,'GET');assert.equal(requests[0].options.body,undefined);
assert.equal(requests[0].options.credentials,'omit');assert.equal(requests[0].options.redirect,'error');
assert.equal(requests[1].url,'https://transport.orgp.spb.ru/api/visary/stop/byRoute?routeId=id%2Fa%20%26b');assert.equal(requests[1].options.method,'GET');
let features=state.rendered[0][1].features;
assert.equal(features.filter(f=>f.geometry.type==='LineString').length,1);
assert.deepEqual(JSON.parse(JSON.stringify(features[0].geometry.coordinates)),[[30.3,59.9],[30.4,59.95],[30.5,60]],'Join the ordered shapes at exactly their shared point');
assert.equal(features[0].properties.order,1);assert.equal(features.filter(f=>f.geometry.type==='Point').length,3);
assert.equal(state.rendered[0][2].color,'#7054aa');assert.equal(state.listeners.length,0,'Bus module never polls on move');
assert.equal(state.rendered[0][2].geometryTolerance,0,'Routes retain source geometry when tiled');
await bus.factory(context(bus,{stops:false,color:'#123456'}).ctx);assert.equal(requests.length,2,'Recent responses are reused without fetching on style changes');
features=api.parseRoute(payload,2,'3',false).features;assert.equal(features.length,1);assert.equal(features[0].geometry.coordinates[0][0],30.4);
assert.throws(()=>api.parseRoute(payload,3,'3',true),/направление/);
assert.throws(()=>api.parseRoute({Directions:null},1,'3',true),/несовместимый/);
assert.throws(()=>api.parseRoute({Directions:[{Direction:1,Items:[segment(1,null)]}]},1,'3',true),/геометрии/);
const mixed={Directions:[{Direction:1,Items:[segment(1,'broken'),segment(2,'30.3 59.9,30.4 59.95'),segment(3,'181 60,30 60'),segment(null,'30 59,31 59')]}]};
features=api.parseRoute(mixed,1,'3',true).features;assert.equal(features.filter(f=>f.geometry.type==='LineString').length,1);
const nullCoordinates=segment(1,'30.3 59.9,30.4 59.95');nullCoordinates.StartStopLatitude=null;
features=api.parseRoute({Directions:[{Direction:1,Items:[nullCoordinates]}]},1,'3',true).features;
assert.equal(features.filter(f=>f.geometry.type==='Point').length,1,'Null coordinates must not become zero');
const separate={Directions:[{Direction:1,Items:[
  segment(1,'30.3 59.9,30.4 59.95'),segment(2,'30.400001 59.95,30.5 60'),
  segment(3,null),segment(4,'30.5 60,30.6 60'),
]}]};
features=api.parseRoute(separate,1,'45',false,'tram').features;
assert.equal(features.length,3,'Keep both disconnected shapes and omitted parts separate');
assert.equal(features[1].geometry.coordinates[0][0],30.400001);
assert.equal(features[0].properties.name,'Трамвай 45');
const street = {Directions:[{Direction:1,Items:[
  segment(1,'30.3 59.9,30.300005 59.900002,30.300005 59.900002,30.3007 59.9,30.3007 59.9005',16267,16273),
]}]};
features=api.parseRoute(street,1,'45',true,'tram').features;
assert.deepEqual(JSON.parse(JSON.stringify(features[0].geometry.coordinates)),[[30.3,59.9],[30.3007,59.9],[30.3007,59.9005]],
  'Drop duplicate and sub-metre noise while preserving the street corner');
assert.equal(features[1].properties.stopId,'16267');
assert.equal(features[1].properties.label,'Начало');
assert.equal(features[1].properties.transportType,'tram');
assert.equal(state.rendered[0][2].pointIcon,'bus');
assert.equal(state.rendered[0][2].pointLabelMinZoom,10,'The selected line names its stops at the metro overview scale');

// Two adjacent portions of the city feed for bus 49 at Dvinskaya ul. 15.
// The vehicle continues east, with an 11m out-and-back to the platform.
const west = [30.241807, 59.909177], entry = [30.24211, 59.909172];
const platform = [30.242108, 59.909071], returnPoint = [30.242131, 59.909172];
const east = [30.242447, 59.909178];
const shape = points => points.map(p => p.join(' ')).join(',');
const adjacent = (nextPoints = [platform, returnPoint, east], id = 1473, nextStop = platform) => ({
  Directions: [{ Direction: 1, Items: [
    { ...segment(1, shape([west, entry, platform]), 3795, 1473), StartStopLongitude: west[0], StartStopLatitude: west[1],
      FinishStopLongitude: platform[0], FinishStopLatitude: platform[1] },
    { ...segment(2, shape(nextPoints), id, 1474), StartStopLongitude: nextStop[0], StartStopLatitude: nextStop[1],
      FinishStopLongitude: nextPoints.at(-1)[0], FinishStopLatitude: nextPoints.at(-1)[1] },
  ] }],
});
const plain = value => JSON.parse(JSON.stringify(value));
const getLine = (payload, withStops = false) => plain(api.parseRoute(payload, 1, '49', withStops).features[0].geometry.coordinates);
assert.deepEqual(getLine(adjacent()), [west, entry, returnPoint, east], 'Remove the near-return beside a confirmed stop');
const stop = api.parseRoute(adjacent(), 1, '49', true).features.find(f => f.properties.stopId === '1473');
assert.deepEqual(plain(stop.geometry.coordinates), platform, 'The marker continues to use the actual platform coordinates');
assert.deepEqual(getLine(adjacent([platform, entry, east])), [west, entry, east], 'A shared road vertex is kept once');
assert.deepEqual(getLine(adjacent(undefined, 9000)), [west, entry, platform, returnPoint, east], 'Do not trim when the stop identities differ');
assert.deepEqual(getLine(adjacent(undefined, 1473, returnPoint)), [west, entry, platform, returnPoint, east], 'Do not trim if shape and platform coordinates disagree');
assert.deepEqual(getLine(adjacent([platform, entry, west])), [west, entry, platform, entry, west], 'Preserve an actual change of direction at the platform');
assert.deepEqual(getLine(adjacent([platform, [30.24215, 59.90908], east])), [west, entry, platform, [30.24215, 59.90908], east], 'Keep a stop bay with a distinct departure point');
assert.deepEqual(getLine(adjacent([platform, [30.24211, 59.909025], east])), [west, entry, platform, [30.24211, 59.909025], east], 'Keep onward travel through the platform');

const missing = adjacent();
missing.Directions[0].Items.splice(1, 0, segment(1.5, null));
const broken = api.parseRoute(missing, 1, '49', false).features;
assert.deepEqual(plain(broken.map(f => f.geometry.coordinates)), [[west, entry, platform], [platform, returnPoint, east]],
  'Neither a terminal nor a gap is bridged by cleaning');

// Neighboring intervals can independently round the same stop. A difference
// of 0.000001 degrees of latitude (11 cm) must not split the rendered line.
const roundedPlatform = [platform[0], platform[1] + .000001];
const rounded = adjacent([roundedPlatform, returnPoint, east], 1473, roundedPlatform);
const roundedFeatures = api.parseRoute(rounded, 1, '49', true).features;
assert.deepEqual(plain(roundedFeatures.filter(f => f.geometry.type === 'LineString').map(f => f.geometry.coordinates)),
  [[west, entry, returnPoint, east]], 'Join the two rounded endpoints and clean the confirmed handoff');
assert.deepEqual(plain(roundedFeatures.find(f => f.properties.stopId === '1473').geometry.coordinates),
  platform, 'The stop retains its own coordinates');
assert.deepEqual(getLine(adjacent(undefined, 1473, roundedPlatform)), [west, entry, returnPoint, east],
  'Independently rounded stop positions can confirm an otherwise exact shape join');
assert.deepEqual(getLine(adjacent([roundedPlatform, entry, west], 1473, roundedPlatform)),
  [west, entry, platform, entry, west], 'A rounded seam preserves a real reversal');
assert.deepEqual(getLine(adjacent([roundedPlatform, east], 1473, roundedPlatform)),
  [west, entry, platform, east], 'Use one continuous join even when the route continues through the platform');

const splitLine = (payload) => plain(api.parseRoute(payload, 1, '49', false).features.map(f => f.geometry.coordinates));
const expectSplit = (payload, secondStart, reason) => {
  const lines = splitLine(payload);
  assert.equal(lines.length, 2, reason);
  assert.deepEqual(lines[0], [west, entry, platform], reason);
  assert.deepEqual(lines[1][0], secondStart, reason);
};
expectSplit(adjacent([roundedPlatform, returnPoint, east], 9000, roundedPlatform), roundedPlatform,
  'A small gap between different stop identities remains separate');
expectSplit(adjacent([roundedPlatform, returnPoint, east], '', roundedPlatform), roundedPlatform,
  'An unidentified endpoint cannot justify a new shape join');
expectSplit(adjacent([roundedPlatform, returnPoint, east], 1473, returnPoint), roundedPlatform,
  'The shared stop identity must agree with the shape endpoints and stop positions');
const distantPlatform = [platform[0], platform[1] + .00002];
expectSplit(adjacent([distantPlatform, returnPoint, east], 1473, distantPlatform), distantPlatform,
  'Do not bridge a real gap despite matching stop identities');
const skippedInterval = adjacent([roundedPlatform, returnPoint, east], 1473, roundedPlatform);
skippedInterval.Directions[0].Items[1].Order = 3;
expectSplit(skippedInterval, roundedPlatform, 'A gap in interval ordering remains separate');
const noStopPosition = adjacent([roundedPlatform, returnPoint, east], 1473, roundedPlatform);
noStopPosition.Directions[0].Items[1].StartStopLatitude = null;
expectSplit(noStopPosition, roundedPlatform, 'Both reported stop positions are required');
const interrupted = adjacent([roundedPlatform, returnPoint, east], 1473, roundedPlatform);
interrupted.Directions[0].Items.splice(1, 0, segment(1.5, null));
expectSplit(interrupted, roundedPlatform, 'Missing shape data prevents a rounded join');

// Only useful optional modules are registered; no legacy test grid remains.
assert.deepEqual([...definitions.keys()],['spb-bus']);
assert.equal(api.gridGeometry,undefined);
assert.equal(state.rendered[0][2].pointMinZoom,15,'Stops appear only at street scale');

async function failure(fetch, pattern, settings={}) {
  const loaded=load(fetch),definition=loaded.definitions.get('spb-bus'),test=context(definition,settings);
  await assert.rejects(definition.factory(test.ctx),pattern);assert.equal(test.rendered.length,0);
}
await failure(async()=>{throw new TypeError('certificate failed');},/доверие к сертификату/);
await failure(async()=>jsonResponse([row('x','33')]),/не найден/);
await failure(async()=>new Response(null,{status:204}),/не найден/);
await failure(async()=>jsonResponse([row('a','3'),row('b','3')]),/несколько вариантов/);
await failure(async()=>new Response('{bad'),/повреждённый JSON/);
await failure(async()=>new Response('bad',{status:503}),/HTTP 503/);
await failure(async()=>new Response('x',{headers:{'content-length':String(3*1024*1024)}}),/лимит/);
await failure(async()=>new Response('x'.repeat(2*1024*1024+1)),/лимит/);
await failure(async()=>{throw new Error('Must not fetch');},/номер маршрута/,{route:'x'.repeat(13)});

const identityCalls=[];
const routeShapes={
  '1135':{...payload,RouteId:'1135',Number:'45',TransportType:'tram'},
  '1103':{...payload,RouteId:'1103',Number:'45',TransportType:'trolley'},
  '1663':{...payload,RouteId:'1663',Number:'3КР',TransportType:'bus'},
};
const typed=load(async value=>{
  const url=new URL(value);identityCalls.push(url.pathname+url.search);
  if (url.pathname.endsWith('/byRoute')) {
    const shape=routeShapes[url.searchParams.get('routeId')];
    return shape ? jsonResponse(shape) : new Response(null,{status:404});
  }
  const number=url.searchParams.get('text');
  if (number==='45') return jsonResponse([row(1135,'45','tram'),row(999,'45','tram'),row(1103,'45','trolley')]);
  if (number==='3КР') return jsonResponse([row(1663,'3КР')]);
  return jsonResponse([]);
});
const typedDefinition=typed.definitions.get('spb-bus');
const selected=context(typedDefinition,{route:'45',routeId:'1135',transportType:'tram',color:'#eb5a2b'});
await typedDefinition.factory(selected.ctx);
assert.deepEqual(identityCalls,['/api/visary/stop/byRoute?routeId=1135'],'Selected route opens directly by its verified ID');
assert.equal(selected.rendered[0][1].features[0].properties.name,'Трамвай 45');
assert.equal(selected.rendered[0][2].color,'#eb5a2b');
const tramRoute = await typed.api.loadRoute({id:1135,number:'45',type:'tram'});
assert.equal(tramRoute.id,'1135');
assert.deepEqual(JSON.parse(JSON.stringify(tramRoute.directions.map(item=>[item.id,item.stops.map(stop=>stop.id)]))),
  [[1,['a','b','c']],[2,['a','b']]],'Direction stop order is stable and consecutive handoffs appear once');
await assert.rejects(typed.api.loadRoute({id:1135,number:'45',type:'bus'}),/другой маршрут/);
assert.deepEqual(identityCalls,['/api/visary/stop/byRoute?routeId=1135'],'Preview never falls back to a different same-number route');
const loop = load(async()=>jsonResponse({RouteId:1680,Number:'45',TransportType:'bus',Circular:true,
  Directions:[{Direction:1,Items:[segment(2,'30.4 59.95,30.3 59.9','b','a'),segment(1,'30.3 59.9,30.4 59.95')]}]}));
const circularRoute = await loop.api.loadRoute({id:'1680',number:'45',type:'bus'});
assert.equal(circularRoute.circular,true);
assert.deepEqual(Array.from(circularRoute.directions[0].stops,stop=>stop.id),['a','b','a'],'A loop preserves its return to the start');
const switchedType=context(typedDefinition,{route:'45',routeId:'1135',transportType:'trolley'});
await typedDefinition.factory(switchedType.ctx);
assert.deepEqual(identityCalls.slice(-2),['/api/visary/content/search?text=45','/api/visary/stop/byRoute?routeId=1103'],'The same number with a changed type must not reopen the saved tram');
assert.equal(switchedType.rendered[0][1].features[0].properties.name,'Троллейбус 45');
const switchedNumber=context(typedDefinition,{route:'3KP',routeId:'1135'});
await typedDefinition.factory(switchedNumber.ctx);
assert.equal(switchedNumber.rendered[0][1].features[0].properties.name,'Автобус 3КР');
const obsolete=context(typedDefinition,{route:'45',routeId:'retired',transportType:'trolley'});
await typedDefinition.factory(obsolete.ctx);
assert.equal(obsolete.rendered[0][1].features[0].properties.name,'Троллейбус 45','A removed provider ID can recover via current catalog');
await failure(async(url)=>new URL(url).pathname.endsWith('/byRoute')
  ? jsonResponse(routeShapes['1135']) : jsonResponse([row('1135','3','bus')]),/другой маршрут/);

let capturedSignal;
const pending=load((_url,options)=>new Promise((_resolve,reject)=>{
  capturedSignal=options.signal;options.signal.addEventListener('abort',()=>{const error=new Error('aborted');error.name='AbortError';reject(error);});
}));
const pendingDefinition=pending.definitions.get('spb-bus'),pendingState=context(pendingDefinition);
const work=pendingDefinition.factory(pendingState.ctx);pendingState.controller.abort();
await assert.rejects(work,{name:'AbortError'});assert(capturedSignal.aborted);assert.equal(pendingState.rendered.length,0);
// The optional native shadow module contains no bridge/date UI or eager work.
const shadowSandbox={window:{},AbortController,TextEncoder,setTimeout,clearTimeout};vm.createContext(shadowSandbox);
vm.runInContext(fs.readFileSync(fileURLToPath(new URL('../app/src/main/assets/modules/native-shadows.js',import.meta.url)),'utf8'),shadowSandbox);
let shadowDefinition;
shadowSandbox.window.SloiNativeShadows.register({register:(manifest,factory)=>{shadowDefinition={manifest,factory};}});
assert.equal(shadowDefinition.manifest.id,'shadows');assert.deepEqual(Array.from(shadowDefinition.manifest.capabilities),['shadows']);
assert.deepEqual(Object.keys(shadowDefinition.manifest.defaults),['opacity']);assert.equal(shadowDefinition.manifest.defaults.opacity,38);
const shadowCalls=[];await shadowDefinition.factory({settings:{opacity:38},useShadows:async options=>shadowCalls.push(options)});
assert.equal(shadowCalls.length,1);assert.equal(shadowCalls[0].opacity,.38);
for(const opacity of [9,76,NaN,Infinity,'38',null]) {
  await assert.rejects(shadowDefinition.factory({settings:{opacity},useShadows:()=>{throw new Error('Must not activate');}}),/от 10 до 75/);
}
await assert.rejects(shadowDefinition.factory({settings:{opacity:38},useShadows:async()=>{throw new Error('Native service unavailable');}}),/unavailable/);
const shadowControls=shadowSandbox.window.SloiNativeShadows.controls.shadows;
assert.equal(shadowControls.length,1);assert.equal(shadowControls[0].key,'opacity');
// The actual shadow factory obtains a host-owned lease: enabling starts it,
// and disabling aborts the lease and releases it exactly once.
vm.runInContext(fs.readFileSync(fileURLToPath(new URL('../app/src/main/assets/module-host.js',import.meta.url)),'utf8'),shadowSandbox);
let leases=0,cleanups=0,leaseSignal;
const shadowHost=new shadowSandbox.window.SloiModules.Host({map:{},services:{shadows:(options,signal)=>{
  leases++;leaseSignal=signal;assert.equal(options.opacity,.38);return()=>cleanups++;
}}});
shadowSandbox.window.SloiNativeShadows.register(shadowHost);
assert.equal(shadowHost.get('shadows').enabled,false);
assert.equal(leases,0);
await shadowHost.enable('shadows');
assert.equal(leases,1);assert.equal(shadowHost.get('shadows').status,'ready');
shadowHost.disable('shadows');
assert.equal(cleanups,1);assert.equal(leaseSignal.aborted,true);
shadowHost.dispose();assert.equal(cleanups,1);
console.log('Bundled modules OK: optional native shadow lease, route API contract, ordered geometry/stops, street-scale stops, cache, abort and network/data failures');
