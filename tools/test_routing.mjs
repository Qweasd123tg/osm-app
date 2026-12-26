import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const calls = [], replies = [];
const context = { URL, URLSearchParams, AbortController, TextDecoder, Intl, Date, setTimeout, clearTimeout,
  fetch: async (url, options) => { calls.push({ url, options, at: Date.now() }); return replies.shift()(url, options); },
};
vm.createContext(context);
vm.runInContext(fs.readFileSync(new URL("../app/src/main/assets/stop-spurs.js", import.meta.url), "utf8"), context);
vm.runInContext(fs.readFileSync(new URL("../app/src/main/assets/transit-groups.js", import.meta.url), "utf8"), context);
vm.runInContext(fs.readFileSync(new URL("../app/src/main/assets/modules/routing.js", import.meta.url), "utf8"), context);
const routing = context.SloiRouting;
const from = [30.32, 59.85], to = [30.335, 59.934];
const road = { code: "Ok", routes: [{ duration: 600, distance: 1400, geometry: { type: "LineString", coordinates: [from, to] }, legs: [] }] };
const transit = { success: true, result: [{ sumTime: 1200, sumDistance: 5000, numTransfers: 0, stages: [
  { type: "walk", time: 120, distance: 100, path: [{ longitude: 30.32, latitude: 59.85 }, { longitude: 30.321, latitude: 59.851 }] },
  { type: "bus", routeNumber: "26", time: 1080, distance: 4900, stops: [
    { stopName: "Начальная", stopLongitude: 30.321, stopLatitude: 59.851 },
    { stopName: "Конечная", stopLongitude: 30.335, stopLatitude: 59.934 }],
    path: [{ longitude: 30.321, latitude: 59.851 }, { longitude: 30.335, latitude: 59.934 }] },
] }] };
const json = value => new Response(JSON.stringify(value), { headers: { "content-type": "application/json" } });
const plain = value => JSON.parse(JSON.stringify(value));

assert.deepEqual(plain(routing.listProviders()), [{ id: "osrm", modes: ["walk", "bicycle"] }, { id: "spb-transit", modes: ["transit"] }]);
replies.push(() => json(road));
const walked = await routing.plan({ from, to, mode: "walk" });
assert.ok(calls[0].url.includes("/routed-foot/route/v1/foot/30.32,59.85;30.335,59.934"));
assert.equal(new URL(calls[0].url).searchParams.get("alternatives"), "true");
assert.equal(walked[0].mode, "walk");
assert.equal(walked[0].legs[0].label, "Пешком");
assert.deepEqual(plain(walked[0].geometry.coordinates[0]), from);
assert.ok(walked[0].attribution.some(item => item.url.includes("fixthemap")));
replies.push(() => json(road));
const biked = await routing.plan({ from, to, mode: "bicycle" });
assert.ok(calls[1].url.includes("/routed-bike/route/v1/bike/"));
assert.ok(calls[1].at - calls[0].at >= 1000, "Public routing service must not be hammered on a mode switch");
assert.equal(biked[0].legs[0].label, "На велосипеде");

replies.push(() => json(transit));
const travelled = await routing.plan({ from, to, mode: "transit" });
const transitUrl = new URL(calls.at(-1).url);
assert.equal(transitUrl.pathname, "/transit-api-otp/routes");
assert.equal(transitUrl.searchParams.get("fromLat"), "59.85");
assert.equal(transitUrl.searchParams.get("fromLon"), "30.32");
assert.equal(transitUrl.searchParams.get("transports"), "bus,tram,trolley,subway");
assert.ok(transitUrl.searchParams.get("startTime").endsWith("+03:00"));
assert.equal(travelled[0].legs[1].label, "Автобус 26");
assert.equal(travelled[0].duration, 1200);
assert.equal(travelled[0].geometry.type, "MultiLineString");
assert.deepEqual(plain(travelled[0].geometry.coordinates[1][0]), [30.321, 59.851], "Longitude and latitude must not be reversed");
assert.equal(travelled[0].legs[1].stops[0].name, "Начальная");
assert.equal(travelled[0].transfers, 0);

// Leaving at the requested time instead of the itinerary's suggested start
// puts the initial gap at the first stop. A transfer wait is already in sumTime.
const twoBuses = plain(transit.result[0]);
const [walk, ride] = twoBuses.stages;
twoBuses.stages.push({ ...walk, type: "transfer", time: 75, waitTime: 1230 }, { ...ride, routeNumber: "10", time: 300 });
twoBuses.sumTime = 120 + 1080 + 75 + 1230 + 300;
const timedTrip = (url, delay) => {
  const requestedAt = Date.parse(new URL(url).searchParams.get("startTime"));
  const start = requestedAt + delay * 1000;
  return { ...twoBuses, startTime: new Date(start).toISOString(), endTime: new Date(start + twoBuses.sumTime * 1000).toISOString() };
};
replies.push(url => json({ success: true, result: [timedTrip(url, 17 * 60), timedTrip(url, 0)] }));
const [lateBus, immediateBus] = await routing.plan({ from, to, mode: "transit", preferences: { departureTime: "23:58" } });
assert.equal(lateBus.duration, twoBuses.sumTime + 1020);
assert.equal(lateBus.waitSeconds, 1020 + 1230);
assert.equal(lateBus.legs[1].waitSeconds, 1020);
assert.equal(lateBus.legs[1].boardingTime, lateBus.departureTime + 120000);
assert.equal(lateBus.legs[2].duration, 75);
assert.equal(lateBus.legs[3].waitSeconds, 1230);
assert.equal(lateBus.legs[3].boardingTime, lateBus.arrivalTime - 300000);
assert.equal(immediateBus.legs[1].waitSeconds, 0);
assert.equal(immediateBus.duration, twoBuses.sumTime);
assert.equal(routing.ordered([lateBus, immediateBus], "duration")[0], immediateBus);
assert.equal(travelled[0].legs[1].waitSeconds, undefined, "Missing departure is not a promise of zero waiting");
assert.equal(routing.petersburgTime(new Date("2026-11-16T23:30:00Z")), "2026-11-17T02:30:00+03:00");
const late = new Date("2026-12-31T20:41:23Z");
assert.deepEqual(plain(routing.departureInfo("03:15", late)), { tomorrow: true, startTime: "2027-01-01T03:15:00+03:00" });
assert.deepEqual(plain(routing.departureInfo("23:50", late)), { tomorrow: false, startTime: "2026-12-31T23:50:00+03:00" });
assert.equal(routing.departureInfo("23:41", late).startTime, routing.petersburgTime(late));
for (const departureTime of ["24:00", "9:15", "01:15:30", "14:62", 1100, "2026-01-22T21:45:00Z"]) {
  await assert.rejects(routing.plan({ from, to, mode: "transit", preferences: { departureTime } }), /формате/);
}
replies.push(() => json(transit));
await routing.plan({ from, to, mode: "transit", preferences: { departureTime: "09:30" } });
assert.match(new URL(calls.at(-1).url).searchParams.get("startTime"), /T09:30:\d\d\+03:00$/);
context.navigator = { onLine: false };
await assert.rejects(routing.plan({ from, to, mode: "transit" }), /нужен интернет/);
context.navigator.onLine = true;

// Surface stages can include a short out-and-back link from the road to an
// intermediate platform. Clean its display while retaining every real stop,
// leg endpoint and journey metric; pedestrian access and metro remain intact.
const approach = [30.3205, 59.85], platform = [30.3205, 59.85006];
const spurPath = [[30.32, 59.85], approach, platform, platform, approach, [30.321, 59.85]];
for (const type of ['bus', 'tram', 'trolleybus', 'walk', 'subway']) {
  const payload = plain(transit);
  const stage = payload.result[0].stages[1];
  stage.type = type; stage.routeID = '1278';
  stage.path = spurPath.map(([longitude, latitude]) => ({ longitude, latitude }));
  stage.stops = [spurPath[0], platform, spurPath.at(-1)].map(([stopLongitude, stopLatitude], index) => ({
    stopName: `Остановка ${index}`, stopLongitude, stopLatitude,
  }));
  if (type === "walk") payload.result[0].stages.push(plain(transit.result[0].stages[1]));
  const raw = plain(payload);
  const result = routing.normalizeTransit(payload)[0];
  const leg = result.legs[1];
  const surface = ['bus', 'tram', 'trolleybus'].includes(type);
  assert.deepEqual(plain(leg.geometry.coordinates), surface ? [spurPath[0], approach, spurPath.at(-1)] : spurPath);
  assert.deepEqual(plain(leg.stops.map(stop => stop.coordinates)), [spurPath[0], platform, spurPath.at(-1)]);
  assert.deepEqual(plain(result.geometry.coordinates[1]), plain(leg.geometry.coordinates));
  assert.equal(leg.routeId, '1278');
  assert.equal(leg.distance, stage.distance); assert.equal(leg.duration, stage.time);
  assert.equal(result.distance, raw.result[0].sumDistance); assert.equal(result.duration, raw.result[0].sumTime);
  assert.deepEqual(plain(payload), raw, 'Normalizing the route must not mutate the provider response');
}

const direct = plain(transit.result[0]);
direct.endTime = "2026-11-17T10:20:00+03:00";
direct.startTime = "2026-11-17T10:00:00+03:00";
const transfer = plain(direct);
// A lying/missing reported zero must not hide a real second boarding, even
// when both vehicles use the same public route number.
transfer.stages.push(plain(transfer.stages[1]));
transfer.numTransfers = 0;
const alternatives = { success: true, result: [transfer, transfer, transfer, transfer, transfer, direct] };
assert.equal(routing.normalizeTransit(alternatives).length, 6);
assert.equal(context.SloiTransitGroups.group(routing.normalizeTransit(alternatives)).length, 2);
assert.equal(routing.normalizeTransit({ success: true, result: [null, { stages: [] }, direct] }).length, 1);
assert.throws(() => routing.normalizeTransit({ success: true, result: [{ ...direct, stages: [direct.stages[0]] }] }), /не найдена/);
assert.equal(routing.normalizeTransit({ success: true, result: [direct] })[0].walkingDistance, 100);
assert.equal(routing.normalizeTransit(alternatives)[0].transfers, 1);
const filtered = routing.normalizeTransit(alternatives, { directOnly: true });
assert.equal(filtered.length, 1, "A direct trip after five connections survives");
assert.equal(filtered[0].transfers, 0);
assert.equal(filtered[0].arrivalTime, Date.parse(direct.endTime));
const noCount = plain(transfer); delete noCount.numTransfers;
assert.throws(() => routing.normalizeTransit({ success: true, result: [noCount] }, { directOnly: true }), /нет маршрута без пересадок/);
const reportedChange = plain(direct); reportedChange.numTransfers = 1;
assert.throws(() => routing.normalizeTransit({ success: true, result: [reportedChange] }, { directOnly: true }), /нет маршрута без пересадок/);
const missingTimestamp = plain(direct); missingTimestamp.endTime = "2026-11-17T10:20:00";
assert.equal(routing.normalizeTransit({ success: true, result: [missingTimestamp] })[0].arrivalTime, Date.parse(direct.endTime), "Official portal timestamps use Petersburg time, never the device timezone");
delete missingTimestamp.startTime;
assert.equal(routing.normalizeTransit({ success: true, result: [missingTimestamp] })[0].arrivalTime, null, "Do not show an arrival without a real departure");
replies.push(() => json(alternatives));
const preferred = await routing.plan({ from, to, mode: "transit", preferences: { directOnly: true } });
assert.equal(preferred.length, 1);
assert.equal(preferred[0].transfers, 0);
assert.equal(new URL(calls.at(-1).url).searchParams.has("maxTransfers"), false, "The city wrapper does not expose generic OTP maxTransfers");
replies.push(() => json({ success: true, result: [transfer] }));
replies.push(() => json({ success: true, result: [transfer] }));
await assert.rejects(routing.plan({ from, to, mode: "transit", preferences: { directOnly: true } }), /нет маршрута без пересадок/);

// The official city client exposes a transports subset. Still validate every
// returned journey so a server ignoring the restriction cannot leak a vehicle.
const metro = plain(direct); metro.stages[1].type = "subway"; metro.stages[1].routeNumber = "2";
const trolley = plain(direct); trolley.stages[1].type = "trolleybus";
const unknown = plain(direct); unknown.stages[1].type = "future-vehicle";
const mixed = plain(direct); mixed.stages.push(plain(metro.stages[1]));
assert.equal(routing.normalizeTransit({ success: true, result: [unknown] }).length, 1, "Default all preserves unknown future server types");
assert.throws(() => routing.normalizeTransit({ success: true, result: [unknown] }, { transportTypes: ["bus"] }), /выбранными видами/);
assert.throws(() => routing.normalizeTransit({ success: true, result: [mixed] }, { transportTypes: ["bus"] }), /выбранными видами/, "Never remove a disallowed leg and present a broken partial journey");
assert.equal(routing.normalizeTransit({ success: true, result: [mixed] }, { transportTypes: ["bus", "subway"] })[0].legs.length, 3);
assert.throws(() => routing.normalizeTransit({ success: true, result: [mixed] }, { transportTypes: ["bus", "subway"], directOnly: true }), /выбранными видами.*без пересадок/);
const typeAlternatives = { success: true, result: [direct, direct, direct, direct, direct, metro] };
assert.equal(routing.normalizeTransit(typeAlternatives, { transportTypes: ["subway"] }).length, 1, "Type filtering precedes the display cap");
assert.equal(routing.normalizeTransit({ success: true, result: [trolley] }, { transportTypes: ["trolley"] })[0].legs[1].type, "trolley");
const subwayTransfer = plain(metro); subwayTransfer.stages.push({ ...plain(metro.stages[0]), type: "subwaytransfer" });
assert.equal(routing.normalizeTransit({ success: true, result: [subwayTransfer] }, { transportTypes: ["subway"], directOnly: true })[0].transfers, 0);
replies.push(() => json(typeAlternatives));
const metroOnly = await routing.plan({ from, to, mode: "transit", preferences: { transportTypes: ["subway"], directOnly: true } });
assert.equal(new URL(calls.at(-1).url).searchParams.get("transports"), "subway");
assert.equal(metroOnly.length, 1);
assert.equal(metroOnly[0].legs[1].type, "subway");
// A common corridor returns metro only for an all-mode query. Only the UI
// can choose to fetch the extra surface result, and both must use the same time.
let extra;
const selectMore = fetchMore => { extra = fetchMore; };
replies.push(() => json({ success: true, result: [metro] }));
const firstOnly = await routing.plan({ from, to, mode: "transit", offerAlternatives: selectMore,
  preferences: { departureTime: "07:15", transportTypes: ["subway", "bus"] } });
assert.equal(firstOnly.length, 1);
const original = new URL(calls.at(-1).url);
assert.equal(original.searchParams.get("transports"), "bus,subway");
replies.push(() => json({ success: true, result: [{}, direct] }), () => json({ success: true, result: [metro] }));
const augmented = await extra();
assert.deepEqual(plain(augmented.map(r=>r.legs[1].type)).sort(), ["bus", "subway"]);
const supplementary = new URL(calls.at(-2).url);
assert.equal(supplementary.searchParams.get("transports"), "bus");
assert.equal(supplementary.searchParams.get("startTime"), original.searchParams.get("startTime"));

// A primary result already lists a tram. A separate tram query still
// finds another departure, and a pair query adds a connection via trolley.
const tram29 = plain(direct), tram45 = plain(direct);
Object.assign(tram29.stages[1], {type:"tram", routeNumber:"29"});
Object.assign(tram45.stages[1], {type:"tram", routeNumber:"45"});
const connecting = plain(tram45);
connecting.stages.push(plain(trolley.stages[1]));
let simultaneous = 0, peak = 0;
const queryStart = calls.length;
const answerModes = async url => {
  const modes = new URL(url).searchParams.get("transports");
  peak = Math.max(peak, ++simultaneous);
  await new Promise(r => setTimeout(r, 3));
  simultaneous--;
  if (modes === "trolley") return new Response("", {status:503});
  return json({success:true,result:({
    "bus,tram,trolley,subway":[direct, tram29, metro], tram:[tram45, tram29], "tram,trolley":[connecting],
  })[modes] || []});
};
replies.push(...Array(15).fill(answerModes));
const firstBatch = await routing.plan({ from, to, mode:"transit", offerAlternatives:selectMore });
assert.equal(firstBatch.length, 3);
assert.equal(calls.length, queryStart + 1);
let partial = false;
const singleModes = await extra(undefined, {onError:()=> { partial=true; }});
assert.equal(partial,true);
assert.equal(calls.length, queryStart + 5);
assert.ok(singleModes.some(r=>r.legs[1].routeNumber==="45"));
const paired = await extra(undefined, {all:true});
assert.ok(paired.some(r=>r.legs[1].routeNumber==="45" && r.transfers === 1));
await extra(undefined, {all:true});
const subsets = calls.slice(queryStart).map(({url})=>new URL(url).searchParams);
assert.equal(subsets.length,15);
assert.equal(new Set(subsets.map(p=>p.get("transports"))).size,15);
assert.equal(new Set(subsets.map(p=>p.get("startTime"))).size,1);
assert.equal(peak,2);
// An empty mixed result after filtering transfers is not conclusive.
const missed = { success:true, result:[transfer] };
replies.push(() => json(missed), () => json({success:true,result:[tram45]}), () => json(missed));
const recovered = await routing.plan({from,to,mode:"transit",offerAlternatives:selectMore,
  preferences:{transportTypes:["bus","tram"],directOnly:true}});
assert.deepEqual(plain(recovered.map(r=>r.legs[1].routeNumber)),["45"]);
const afterRecovery = calls.length;
await extra();
assert.equal(calls.length, afterRecovery, "Already checked modes should not run twice");
replies.push(() => json(transit), () => new Response("",{status:429}), () => json({success:true,result:[]}));
await routing.plan({from,to,mode:"transit",offerAlternatives:selectMore});
const beforeLimit = calls.length;
await extra();
await extra(null, {all:true});
assert.equal(calls.length-beforeLimit,2,"Respect throttling before issuing another batch");
const discard = new AbortController();
replies.push(() => json(transit));
await routing.plan({ from, to, mode: "transit", signal: discard.signal, offerAlternatives: selectMore });
const beforeDiscard = calls.length;
discard.abort();
await assert.rejects(extra(), { name: "AbortError" });
assert.equal(calls.length, beforeDiscard);
extra = null;
replies.push(() => json(transit));
await routing.plan({ from, to, mode: "transit", preferences: { transportTypes: ["bus"] }, offerAlternatives: selectMore });
assert.equal(extra, null);
replies.push(() => json({ success: true, result: [mixed] }), () => json(transit));
assert.equal((await routing.plan({ from, to, mode: "transit", preferences: { directOnly: true } }))[0].transfers, 0);
assert.equal(new URL(calls.at(-1).url).searchParams.get("transports"), "bus,tram,trolley");
const beforeInvalidTypes = calls.length;
for (const transportTypes of [[], ["train"], "bus"]) {
  await assert.rejects(routing.plan({ from, to, mode: "transit", preferences: { transportTypes } }), /вид транспорта/);
}
assert.equal(calls.length, beforeInvalidTypes, "Empty/invalid types are rejected before network or GPS work");

const count = calls.length;
for (const request of [{ from: [NaN, 0], to, mode: "walk" }, { from, to: [181, 30], mode: "walk" }, { from, to, mode: "car" }]) {
  await assert.rejects(routing.plan(request));
}
assert.equal(calls.length, count);
const controller = new AbortController(); controller.abort();
await assert.rejects(routing.plan({ from, to, mode: "transit", signal: controller.signal }), { name: "AbortError" });
assert.equal(calls.length, count);
assert.throws(() => routing.normalizeTransit({ success: false, result: [] }), /не вернул расписание/);
assert.throws(() => routing.normalizeTransit({ success: true, result: {} }), /не вернул расписание/);
assert.throws(() => routing.normalizeTransit({ success: true, result: [{ ...transit.result[0], stages: [{ ...transit.result[0].stages[0], path: [{ longitude: 200, latitude: 10 }, { longitude: 30, latitude: 10 }] }] }] }), /геометрию/);
replies.push(() => new Response("", { status: 429 }));
await assert.rejects(routing.plan({ from, to, mode: "transit" }), /занят/);
replies.push(() => new Response("{}", { headers: { "content-length": String(5 * 1024 * 1024) } }));
await assert.rejects(routing.plan({ from, to, mode: "transit" }), /слишком большой/);
replies.push(() => new Response("{"));
await assert.rejects(routing.plan({ from, to, mode: "transit" }), /повреждённый/);

const pending = new AbortController();
replies.push((_url, options) => new Promise((_resolve, reject) => options.signal.addEventListener("abort", () => reject(Object.assign(new Error("aborted"), { name: "AbortError" })))));
const promise = routing.plan({ from, to, mode: "transit", signal: pending.signal });
await new Promise(resolve => setTimeout(resolve, 1)); pending.abort();
await assert.rejects(promise, { name: "AbortError" });
assert.throws(() => routing.registerProvider({ id: "osrm", modes: ["walk"], plan: () => [] }), /источник/);

// Public station coordinates from a real Moscow-to-Nevsky OTP leg. The
// provider approximates the track with ten points, repeating intermediate stops.
vm.runInContext(fs.readFileSync(new URL("../app/src/main/assets/modules/metro.js", import.meta.url), "utf8"), context);
const metroSnapshot = fs.readFileSync(new URL("../app/src/main/assets/modules/metro-spb.json", import.meta.url), "utf8");
const metroStops = [
  [30.32238364, 59.85139486], [30.318572, 59.879149], [30.31788, 59.891344],
  [30.318399, 59.916045], [30.32004476, 59.92597447], [30.32840252, 59.93396545],
];
const subwayJourney = plain(direct);
subwayJourney.stages[0].path[1] = { longitude: 30.322384, latitude: 59.851395 };
const subway = subwayJourney.stages[1] = {
  type: "subway", routeID: "2", routeNumber: "2", time: 1080, distance: 9307.84,
  stops: metroStops.map(([stopLongitude, stopLatitude]) => ({ stopLongitude, stopLatitude })),
  path: metroStops.flatMap(([longitude, latitude], i) => {
    const point = { longitude: Number(longitude.toFixed(6)), latitude: Number(latitude.toFixed(6)) };
    return i === 0 || i === metroStops.length - 1 ? [point] : [point, point];
  }),
};
const subwayPayload = { success: true, result: [subwayJourney] };
const rawSubway = routing.normalizeTransit(subwayPayload)[0];
assert.equal(rawSubway.legs[1].geometry.coordinates.length, 10);
assert.equal(rawSubway.legs[1].routeId, '2');

// An aborted journey must reject while the local file is loading. A corrupt
// file does not hide the otherwise usable city journey or poison a retry.
const cancelMetro = new AbortController();
let loadedLocal;
const localReadStarted = new Promise(resolve => { loadedLocal = resolve; });
replies.push(() => json(subwayPayload), (url, { signal }) => {
  assert.equal(url, "modules/metro-spb.json");
  loadedLocal();
  return new Promise((_, reject) => signal.addEventListener("abort", () => reject(new Error("cancelled")), { once: true }));
});
const cancelledJourney = routing.plan({ from, to, mode: "transit", signal: cancelMetro.signal });
await localReadStarted;
cancelMetro.abort();
await assert.rejects(cancelledJourney, { name: "AbortError" });
replies.push(() => json(subwayPayload), () => new Response("{damaged"));
assert.deepEqual(plain((await routing.plan({ from, to, mode: "transit" }))[0]), plain(rawSubway));

const beforeSubway = calls.length;
replies.push(() => json({ ...subwayPayload, result: [subwayJourney, subwayJourney] }), (url) => {
  assert.equal(url, "modules/metro-spb.json");
  return new Response(metroSnapshot);
});
const detailedSubwayPlans = await routing.plan({ from, to, mode: "transit" });
assert.equal(calls.length, beforeSubway + 2, "Both alternatives share one bundled geometry read");
for (const route of detailedSubwayPlans) {
  const track = route.legs[1].geometry.coordinates;
  assert.ok(track.length > 80, "The normal planner renders the detailed bundled rail trace");
  assert.deepEqual(plain(track[0]), plain(route.legs[0].geometry.coordinates.at(-1)), "The walking transfer still joins exactly");
  assert.deepEqual(plain(track.at(-1)), plain(rawSubway.legs[1].geometry.coordinates.at(-1)));
  assert.equal(route.geometry.coordinates[1], track);
  assert.equal(route.legs[1].distance, rawSubway.legs[1].distance);
  assert.equal(route.duration, rawSubway.duration);
  assert.equal(route.transfers, rawSubway.transfers);
  assert.ok(route.attribution.some(item => item.url === "https://www.openstreetmap.org/copyright"));
}
assert.notEqual(detailedSubwayPlans[0].legs[1].geometry.coordinates, detailedSubwayPlans[1].legs[1].geometry.coordinates);
assert.notEqual(detailedSubwayPlans[0].legs[1].geometry.coordinates[1], detailedSubwayPlans[1].legs[1].geometry.coordinates[1],
  "Shared rail calculations must leave each trip's geometry independently editable");

// A schedule may offer many departures over the same tracks. Only identical
// rail inputs share a calculation, regardless of the departure clock.
const realMetro = context.SloiMetro;
let railCalculations = 0;
context.SloiMetro = { ...realMetro, journeyGeometry(input) {
  railCalculations++;
  return realMetro.journeyGeometry(input);
} };
try {
  replies.push(url => {
    const start = Date.parse(new URL(url).searchParams.get("startTime"));
    const departures = Array.from({ length: 32 }, (_, i) => ({
      ...subwayJourney,
      startTime: new Date(start + i * 60000).toISOString(),
      endTime: new Date(start + i * 60000 + subwayJourney.sumTime * 1000).toISOString(),
    }));
    const otherDistance = plain(departures[0]);
    otherDistance.stages[1].distance = 1000;
    const otherStops = plain(departures[0]);
    [otherStops.stages[1].stops[1], otherStops.stages[1].stops[2]]
      = [otherStops.stages[1].stops[2], otherStops.stages[1].stops[1]];
    const otherPath = plain(departures[0]);
    otherPath.stages[1].path[2].longitude += .000001;
    return json({ success: true, result: [...departures, otherDistance, otherStops, otherPath] });
  });
  const scheduled = await routing.plan({ from, to, mode: "transit", preferences: { departureTime: "23:58" } });
  assert.equal(scheduled.length, 35);
  assert.equal(railCalculations, 4, "Only the same line, distance, path and stop coordinates share a calculation");
  for (let i = 0; i < 32; i++) {
    assert.equal(scheduled[i].waitSeconds, i * 60);
    assert.equal(scheduled[i].legs[1].boardingTime, scheduled[i].departureTime + 120000);
    assert.deepEqual(plain(scheduled[i].legs[1].geometry.coordinates), plain(detailedSubwayPlans[0].legs[1].geometry.coordinates));
  }
  assert.equal(scheduled[32].legs[1].geometry.coordinates.length, rawSubway.legs[1].geometry.coordinates.length);
  assert.equal(scheduled[33].legs[1].geometry.coordinates.length, rawSubway.legs[1].geometry.coordinates.length);
  assert.equal(scheduled[34].legs[1].geometry.coordinates.length, detailedSubwayPlans[0].legs[1].geometry.coordinates.length);
  const previousTrack = detailedSubwayPlans[0].legs[1].geometry.coordinates;
  scheduled[0].legs[1].geometry.coordinates[1][0] += .001;
  assert.deepEqual(plain(scheduled[1].legs[1].geometry.coordinates), plain(previousTrack));
  replies.push(() => json(subwayPayload));
  await routing.plan({ from, to, mode: "transit" });
  assert.equal(railCalculations, 5, "A later response can recompute the supplement");
} finally { context.SloiMetro = realMetro; }

const reversed = plain(subwayJourney);
reversed.stages[1].stops.reverse();
reversed.stages[1].path.reverse();
replies.push(() => json({ ...subwayPayload, result: [reversed] }));
const reversedRoute = (await routing.plan({ from: to, to: from, mode: "transit" }))[0];
assert.ok(reversedRoute.legs[1].geometry.coordinates.length > 80);
assert.deepEqual(plain(reversedRoute.legs[1].geometry.coordinates[0]), plain(rawSubway.legs[1].geometry.coordinates.at(-1)));
assert.deepEqual(plain(reversedRoute.legs[1].geometry.coordinates.at(-1)), plain(rawSubway.legs[1].geometry.coordinates[0]));

const misordered = plain(subwayJourney);
[misordered.stages[1].stops[1], misordered.stages[1].stops[2]] = [misordered.stages[1].stops[2], misordered.stages[1].stops[1]];
for (const [key, value] of [["routeNumber", "1"], ["distance", 1000], ["stops", misordered.stages[1].stops]]) {
  const unreliable = plain(subwayJourney);
  unreliable.stages[1] = { ...subway, [key]: value };
  const payload = { ...subwayPayload, result: [unreliable] };
  replies.push(() => json(payload));
  assert.deepEqual(plain((await routing.plan({ from, to, mode: "transit" }))[0]), plain(routing.normalizeTransit(payload)[0]));
}

// The public line, or a unique match of the ordered stations, identifies
// a usable rail trace even if OTP omits its identifier or stop list.
for (const patch of [
  { routeID: "city-line-unknown" },
  { routeID: undefined, routeNumber: undefined },
  { routeID: undefined, stops: [] },
]) {
  const trip = plain(subwayJourney);
  Object.assign(trip.stages[1], patch);
  const payload = { ...subwayPayload, result: [trip] };
  replies.push(() => json(payload));
  const plan = (await routing.plan({ from, to, mode: "transit" }))[0];
  assert.ok(plan.legs[1].geometry.coordinates.length > 80, JSON.stringify(patch));
  assert.deepEqual(plain(plan.legs[1].geometry.coordinates[0]), plain(rawSubway.legs[1].geometry.coordinates[0]));
  assert.deepEqual(plain(plan.legs[1].geometry.coordinates.at(-1)), plain(rawSubway.legs[1].geometry.coordinates.at(-1)));
}

// Hundreds of interpolated points along straight station chords still need
// the true rail geometry. A detailed provider trace should remain untouched.
const dense = plain(subwayJourney);
dense.stages[1].path = metroStops.slice(1).flatMap(([lon, lat], i) => {
  const [x, y] = metroStops[i];
  return Array.from({ length: 100 }, (_, j) => ({
    longitude: x + (lon - x) * j / 100, latitude: y + (lat - y) * j / 100,
  }));
});
dense.stages[1].path.push(subwayJourney.stages[1].path.at(-1));
replies.push(() => json({ ...subwayPayload, result: [dense] }));
assert.ok((await routing.plan({ from, to, mode: "transit" }))[0].legs[1].geometry.coordinates.length < 501);
const detailedProvider = plain(subwayJourney);
detailedProvider.stages[1].path = detailedSubwayPlans[0].legs[1].geometry.coordinates.map(([longitude, latitude]) => ({ longitude, latitude }));
const detailedPayload = { ...subwayPayload, result: [detailedProvider] };
replies.push(() => json(detailedPayload));
assert.deepEqual(plain((await routing.plan({ from, to, mode: "transit" }))[0]), plain(routing.normalizeTransit(detailedPayload)[0]));

console.log("Routing OK: transport subsets, type/direct-only validation, alternatives, timestamps, walk/bicycle endpoints, throttling, detailed offline metro geometry, exact transfers, cancellation and safe fallback");
