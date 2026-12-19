import assert from "node:assert/strict";
import "../extensions/wind/src/main/assets/wind-field.js";
import "../extensions/wind/src/main/assets/wind-forecast.js";

const F = globalThis.SloiWindField, W = globalThis.SloiWindForecast;
const near = (a, b, e = 1e-4) => assert.ok(Math.abs(a - b) <= e, a + " != " + b);
for (const [from, x, y] of [[0, 0, 1], [90, -1, 0], [180, 0, -1], [270, 1, 0], [360, 0, 1]]) {
  const [u, v] = F.vector(from);
  near(u, x); near(v, y);
  near((F.bearing(u, v) + 180.001) % 360, (from + .001) % 360);
}

const g = F.grid(179.9999, 59.934, 300, 300, 100);
const ring = (x, y, w, h) => [[x,y], [x+w,y], [x+w,y+h], [x,y+h], [x,y]].map(point => F.position(g, ...point));
const box = ring(44, 42, 12, 16), hole = ring(47, 46, 6, 8);
const pt = F.position(g, 71.3, 50.4);
near(F.locate(g, pt[0] - 360, pt[1])[0], 71.3);
near(F.locate(g, ...pt)[1], 50.4);
const plain = F.solve(F.raster(g, []), 225);
const a = F.sample(plain, 51, 47);
near(a.u, Math.SQRT1_2); near(a.v, -Math.SQRT1_2); near(a.ratio, 1);
assert.equal(F.sample(plain, -1, 70), null);
const courtyard = F.raster(g, [{ top: 26, rings: [box, hole] }]);
assert.equal(courtyard.blocks, 12 * 16 - 6 * 8);
const air = F.solve(courtyard, 270);
assert.equal(F.sample(air, 45, 50).blocked, true);
assert.ok(F.sample(air, 50, 50).ratio < .5);
const arch = F.solve(F.raster(g, [{ top: 26, base: 4, rings: [box] }]), 270);
assert.equal(F.sample(arch, 45, 50).blocked, undefined);
const block = height => F.raster(g, [{ top: height, rings: [box] }]);
const tall = block(38), low = block(6), east = F.solve(tall, 270), west = F.solve(tall, 90);
const at = (field, x, y) => F.sample(field, x, y);
assert.ok(at(east, 65, 50).ratio < at(east, 35, 50).ratio, "A sheltered lee should move when wind reverses");
assert.ok(at(west, 35, 50).ratio < at(west, 65, 50).ratio);
assert.ok(at(east, 68, 50).ratio < at(F.solve(low, 270), 68, 50).ratio);
assert.ok(at(east, 47, 41).ratio > 1.1, "Flow accelerates by a corner");
assert.ok(at(east, 41, 41).v < -.05 && at(east, 41, 59).v > .05, "Air diverts around both sides of a building");
for (const field of [air, east, west, arch]) {
  for (let y = 2; y < g.height - 2; y++) for (let x = 2; x < g.width - 2; x++) {
    const point = at(field, x + .5, y + .5);
    assert.ok(point.blocked || Number.isFinite(point.ratio) && point.ratio <= 2.001);
  }
}

const area = W.region(30.32495478, 59.934612);
assert.ok(W.near({lng:179.996,lat:60}, {lng:-179.998,lat:60}));
assert.ok(W.near({lng:30.32495478,lat:59.934612}, area));
assert.ok(!W.near(area, W.region(30.85, 59.96)));
const url = new URL(W.url(area));
assert.equal(url.searchParams.get("wind_speed_unit"), "ms");
assert.equal(url.searchParams.get("timeformat"), "unixtime");
assert.equal(url.searchParams.get("forecast_hours"), "25");
assert.ok(!url.search.includes("30.32495") && !url.search.includes("59.93461"));
const t = Math.floor(Date.now() / 3600000) * 3600;
const units = { time:"unixtime", wind_speed_10m:"m/s", wind_gusts_10m:"m/s", wind_direction_10m:"°" };
const data = {
  utc_offset_seconds: 10800,
  current_units: units, hourly_units: units,
  current: { time:t, wind_speed_10m:4.3, wind_gusts_10m:8, wind_direction_10m:0 },
  hourly: { time:[t,t+3600,t+7200,t+10800], wind_speed_10m:[4.5,5,null,6], wind_gusts_10m:[8,null,9,10], wind_direction_10m:[357,2,120,125] },
};
const entry = W.parse(data, area, t+123);
assert.equal(W.at(entry, t+240).speed, 4.3);
assert.equal(W.at(entry, t+1400).speed, 4.5);
assert.equal(W.at(entry, t+4100).gust, null);
assert.equal(W.at(entry, t+7200), null);
assert.equal(W.at(entry, t+86500), null);
assert.deepEqual(W.hours(entry,t+120).map(row=>row.speed), [4.3,5,6]);
assert.equal(W.clock(entry, 23*3600), "02:00");
const berlin = { timezone: "Europe/Berlin", offset: 3600 };
assert.equal(W.clock(berlin, Date.parse("2026-03-29T00:00:00Z") / 1000), "01:00");
assert.equal(W.clock(berlin, Date.parse("2026-03-29T01:00:00Z") / 1000), "03:00");
assert.throws(() => W.parse({ ...data, current_units:{ ...units, wind_speed_10m:"km/h" } }, area, t));
assert.throws(() => W.parse({ ...data, current:{ ...data.current, wind_direction_10m:null } }, area,t));
assert.throws(() => W.parse(data, area, t+9000));
const calm = W.parse({ ...data, current:{ ...data.current, wind_speed_10m:0, wind_direction_10m:null } }, area, t);
assert.equal(calm.current.speed, 0);
let disk;
const storage = { getItem: () => disk, setItem: (_, text) => { disk = text; } };
const cache = W.store(storage);
cache.save(entry);
assert.equal(W.store(storage).find(area, t+300).current.from, 0);
assert.equal(cache.find(W.region(31,60)), null);
assert.equal(cache.find(area,t + 86401 + 123), null);
assert.deepEqual(JSON.parse(disk).entries, []);
disk = "{";
assert.equal(W.store(storage).find(area), null);
console.log("Wind OK: forecast units, offline horizon, directions, antimeridian, open flow, shelter, corners, heights and courtyards");
