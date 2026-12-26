import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const source = fs.readFileSync(new URL("../app/src/main/assets/vehicle-watch.js", import.meta.url), "utf8");
const epoch = Date.parse("2026-12-25T21:30:00Z");

function harness() {
  let now = epoch, sequence = 0;
  const counts = { parse: 0, coverage: 0, textReads: 0, textWrites: 0, timers: 0, positions: 0 };
  const timers = new Map(), markers = new Set();
  const document = {};
  class Element extends EventTarget {
    constructor(tag) {
      super();
      this.tag = tag;
      this.children = [];
      this.attributes = {};
      this.dataset = {};
      this.classList = { toggle() {} };
      this.open = false;
      this.hidden = false;
      this._text = "";
    }
    set textContent(value) {
      counts.textWrites++;
      this._text = value;
      this.children = [];
    }
    get textContent() {
      counts.textReads++;
      return this.children.length ? this.children.map(child => child.textContent).join("") : this._text;
    }
    setAttribute(key, value) { this.attributes[key] = value; }
    append(...items) { this.children.push(...items); }
    prepend(...items) { this.children.unshift(...items); }
    replaceChildren(...items) { this.children = items; this._text = ""; }
    showModal() { this.open = true; }
    close() { this.open = false; }
    focus() { document.activeElement = this; }
    remove() {}
  }
  document.createElement = tag => new Element(tag);
  document.body = new Element("body");
  const icon = () => document.createElement("svg");
  const map = {
    getSource() {},
    once(_, callback) { this.remove = callback; },
    getCanvas() { return document.body; },
    getZoom() { return 12; },
    easeTo(options) { this.lastLocation = options.center; },
  };
  const window = Object.assign(new EventTarget(), {
    VehicleWatchHost: { postMessage() {} },
    SloiRouteSymbols: { create: icon },
    SloiStopRoutes: { types: { bus: "Автобус", tram: "Трамвай" } },
    SloiLiveTransport: {
      inCoverage([lon, lat]) {
        counts.coverage++;
        return lon > 30 && lon < 31 && lat > 59 && lat < 60;
      },
    },
    matchMedia: () => ({ matches: true }),
    maplibregl: {
      Marker: class {
        setLngLat(coordinates) {
          counts.positions++;
          this.coordinates = coordinates.slice();
          return this;
        }
        addTo() { markers.add(this); return this; }
        remove() { markers.delete(this); }
      },
    },
  });
  class Clock extends Date {
    static now() { return now; }
    static parse(value) { counts.parse++; return Date.parse(value); }
  }
  vm.runInNewContext(source, {
    window, document, Date: Clock,
    setTimeout(callback, delay) { counts.timers++; timers.set(++sequence, { callback, at: now + delay }); return sequence; },
    clearTimeout(id) { timers.delete(id); },
  });
  const watch = window.SloiVehicleWatch.install(map);
  function state(active, vehicle, position) {
    const event = new Event("sloi-vehicle-watch");
    event.detail = { active, watch: vehicle, position, expiresAt: epoch + 120000 };
    window.dispatchEvent(event);
  }
  function advance(milliseconds, deliverTimers = true) {
    now += milliseconds;
    if (deliverTimers) {
      for (const [id, timer] of [...timers]) {
        if (!timers.has(id) || timer.at > now) continue;
        timers.delete(id);
        timer.callback();
      }
    }
  }
  function find(className, parent = document.body) {
    if (parent.className?.split(" ").includes(className)) return parent;
    for (const child of parent.children) {
      const found = find(className, child);
      if (found) return found;
    }
  }
  return { watch, state, advance, find, counts, markers, timers, map,
    marker() { return [...markers][0]; } };
}

const vehicle = { vehicleId: "17", type: "bus", routeId: "3", number: "3",
  fleetNumber: "6021", plateNumber: "М001ТТ", name: "Остановка", coordinates: [30.4, 59.9] };
const properties = { vehicleId: vehicle.vehicleId, vehicleType: vehicle.type, routeId: vehicle.routeId,
  route: vehicle.number, fleetNumber: vehicle.fleetNumber, plateNumber: vehicle.plateNumber,
  observationTime: new Date(epoch).toISOString(), receivedAt: String(epoch), statusText: "По расписанию" };
const fix = { ...vehicle, observedAt: epoch, expiresAt: epoch + 40000, coordinates: [30.35, 59.85] };
const frame = (coordinates, overrides) => ({
  geometry: { type: "Point", coordinates },
  properties: { ...properties, ...overrides },
});
const sourceId = "module-spb-live:bus-source";

// During one GPS observation, an open watch dialog and its marker retain the
// accepted identity and the previous timer while coordinates are interpolated.
{
  const h = harness();
  h.state(true, vehicle);
  h.watch.updatePosition(fix);
  h.watch.updateVehicleFrame(sourceId, frame([30.34, 59.85]));
  h.watch.status.dispatchEvent(new Event("click"));
  const before = { ...h.counts }, point = [30.34, 59.85];
  for (let index = 1; index <= 300; index++) {
    point[0] = 30.34 + index * .00001;
    h.advance(34);
    h.watch.updateVehicleFrame(sourceId, frame(point.slice(), { heading: index }));
  }
  assert.deepEqual(h.marker().coordinates, point);
  const work = Object.fromEntries(Object.keys(before).map(key => [key, h.counts[key] - before[key]]));
  assert.deepEqual(work, { parse: 0, coverage: 300, textReads: 0, textWrites: 0, timers: 0, positions: 300 });
  console.log("300 moving frames with an active watch:", work);

  // Same timestamp with changed identity information must still refresh
  // the marker, and the last raw GPS point is used for recovery.
  h.watch.updateVehicleFrame(sourceId, frame(point, { fleetNumber: "6201" }));
  assert.match(h.find("watch-vehicle-id").textContent, /6201/);
  h.watch.updateVehicleFrame(sourceId, frame([50, 59.9], { fleetNumber: "6201" }));
  assert.deepEqual(h.marker().coordinates, fix.coordinates);
  h.watch.updatePosition(null);
  assert.equal(h.markers.size, 0);
  h.watch.updateVehicleFrame(sourceId, frame(point));
  assert.equal(h.markers.size, 0, "A frame cannot override explicit removal by the live feed");
  h.find("watch-locate").dispatchEvent(new Event("click"));
  assert.deepEqual(h.map.lastLocation, fix.coordinates);
  h.map.remove();
  assert.equal(h.timers.size, 0);
}

// When the watch starts from a frame alone, the remembered point must follow
// that frame, until expiration or a different vehicle's native observation.
{
  const h = harness();
  h.state(true, vehicle);
  h.watch.updateVehicleFrame(sourceId, frame([30.33, 59.85]));
  h.watch.updateVehicleFrame(sourceId, frame([30.34, 59.85]));
  // A delayed timer must not let an expired marker survive another frame.
  h.advance(40001, false);
  h.watch.updateVehicleFrame(sourceId, frame([30.35, 59.85]));
  assert.equal(h.markers.size, 0);
  h.watch.status.dispatchEvent(new Event("click"));
  h.find("watch-locate").dispatchEvent(new Event("click"));
  assert.deepEqual(h.map.lastLocation, [30.34, 59.85]);

  const other = { ...vehicle, vehicleId: "18" };
  const native = { ...fix, vehicleId: other.vehicleId, observedAt: epoch + 40001, expiresAt: epoch + 80000,
    coordinates: [30.36, 59.85] };
  h.state(true, other, native);
  h.watch.updateVehicleFrame(sourceId, frame([30.34, 59.85]));
  assert.deepEqual(h.marker().coordinates, native.coordinates);
  h.advance(40000);
  assert.equal(h.markers.size, 0);
  h.state(false);
  assert.equal(h.markers.size, 0);
  assert.equal(h.timers.size, 0);
}

console.log("Vehicle watch frames OK: marker identity, coordinate updates, last raw fix, expiry, native fallback and cleanup");
