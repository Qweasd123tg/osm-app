import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const counts = {
  textWrites: 0, visibilityWrites: 0, datasetWrites: 0, styleWrites: 0,
  progressWrites: 0, classWrites: 0, listLookups: 0, estimates: 0,
  projections: 0, markerMoves: 0, cameraMoves: 0,
};
const resetCounts = () => { for (const key of Object.keys(counts)) counts[key] = 0; };

const document = Object.assign(new EventTarget(), { hidden: false });
class Element extends EventTarget {
  constructor(tag, className = "", text = "") {
    super();
    this.tag = tag; this.className = className; this.children = [];
    this._text = text; this._hidden = false; this.parent = null;
    const classes = new Set(className.split(" "));
    this.classList = {
      add(value) { counts.classWrites++; classes.add(value); },
      remove(value) { counts.classWrites++; classes.delete(value); },
      toggle(value, force) {
        counts.classWrites++;
        if (force) classes.add(value);
        else classes.delete(value);
      },
      contains: value => classes.has(value),
    };
    this.dataset = new Proxy({}, {
      set(object, key, value) { counts.datasetWrites++; object[key] = value; return true; },
    });
    const css = new Map();
    this.style = {
      setProperty(key, value) { counts.styleWrites++; css.set(key, value); },
      getPropertyValue: key => css.get(key) || "",
      removeProperty: key => css.delete(key),
    };
    this.attributes = new Map();
    this.offsetTop = 500;
  }
  set hidden(value) { counts.visibilityWrites++; this._hidden = value; }
  get hidden() { return this._hidden; }
  set textContent(value) {
    counts.textWrites++;
    this.replaceChildren();
    this._text = value;
  }
  get textContent() { return this._text + this.children.map(child => child.textContent).join(""); }
  set value(value) { counts.progressWrites++; this._value = value; }
  get value() { return this._value; }
  get childElementCount() { return this.children.length; }
  get firstElementChild() { return this.children[0]; }
  get isConnected() { return this === document.body || (this.parent?.isConnected ?? false); }
  append(...nodes) { for (const node of nodes) { node.parent = this; this.children.push(node); } }
  insertBefore(node, before) { node.parent = this; this.children.splice(this.children.indexOf(before), 0, node); }
  replaceChildren(...nodes) {
    for (const child of this.children) child.parent = null;
    this.children = []; this._text = ""; this.append(...nodes);
  }
  remove() {
    if (!this.parent) return;
    this.parent.children = this.parent.children.filter(node => node !== this); this.parent = null;
  }
  setAttribute(key, value) { this.attributes.set(key, String(value)); }
  getAttribute(key) { return this.attributes.get(key) ?? null; }
  removeAttribute(key) { this.attributes.delete(key); }
  findByClass(name) {
    if (this.classList.contains(name)) return this;
    for (const child of this.children) {
      const found = child.findByClass(name);
      if (found) return found;
    }
  }
  querySelector(selector) {
    if (selector === '[aria-pressed="true"]') {
      return this.children.find(child => child.getAttribute("aria-pressed") === "true");
    }
    assert.equal(selector, ".routing-boarding-summary .routing-step-wait");
    counts.listLookups++;
    return this.findByClass("routing-step-wait");
  }
  querySelectorAll(selector) {
    assert.equal(selector, ".routing-steps > li");
    counts.listLookups++;
    return this.firstElementChild?.children || [];
  }
  focus() {}
  scrollIntoView() {}
  click() { this.dispatchEvent(new Event("click")); }
}
const node = (tag, className, text) => new Element(tag, className, text);
document.body = node("body");
const panel = node("section"), header = node("header"), form = node("form"), attribution = node("div");
panel.append(header, form, attribution); document.body.append(panel);
const find = name => panel.findByClass(name);
function buildLegList(route) {
  const list = node("ol", "routing-steps");
  for (const leg of route.legs) {
    const row = node("li");
    if (Number.isFinite(leg.waitSeconds)) {
      const summary = node("span", "routing-boarding-summary");
      summary.append(node("span", "routing-step-wait", " · ждать " + Math.ceil(leg.waitSeconds / 60) + " мин"));
      row.append(summary);
    }
    list.append(row);
  }
  return list;
}

const epoch = Date.parse("2026-12-25T12:00:00Z");
let now = epoch, sequence = 0;
class Clock extends Date { static now() { return now; } }
const watches = new Map(), timers = new Map();
const map = {
  getZoom: () => 16, project: () => ({ x: 180, y: 250 }),
  easeTo() { counts.cameraMoves++; },
};
const window = Object.assign(new EventTarget(), {
  innerHeight: 740, matchMedia: () => ({ matches: true }),
  navigator: { geolocation: {
    watchPosition(fix, error) { const id = ++sequence; watches.set(id, { fix, error }); return id; },
    clearWatch: id => watches.delete(id),
  } },
  setInterval(callback) { const id = ++sequence; timers.set(id, callback); return id; },
  clearInterval: id => timers.delete(id),
  SloiMapCamera: { syncCanvas: () => ({ clientWidth: 360, clientHeight: 500 }) },
  SloiStopRoutes: { displayName: name => name },
  maplibregl: { Marker: class {
    setLngLat() { counts.markerMoves++; return this; }
    addTo() { return this; }
    remove() {}
  } },
});
const context = vm.createContext({
  window, document, Date: Clock,
  ResizeObserver: class { observe() {} disconnect() {} },
});
vm.runInContext(fs.readFileSync(new URL("../app/src/main/assets/route-progress.js", import.meta.url), "utf8"), context);
vm.runInContext(fs.readFileSync(new URL("../app/src/main/assets/road-cues.js", import.meta.url), "utf8"), context);
const progress = window.SloiRouteProgress;
window.SloiRouteProgress = { create(route) {
  const tracker = progress.create(route);
  return { ...tracker,
    estimate(...args) { counts.estimates++; return tracker.estimate(...args); },
    update(...args) { counts.projections++; return tracker.update(...args); },
  };
} };
const source = process.argv[2] || new URL("../app/src/main/assets/route-navigator.js", import.meta.url);
vm.runInContext(fs.readFileSync(source, "utf8"), context);
const duration = seconds => Math.ceil(seconds / 60) + " мин";
const navigator = window.SloiRouteNavigator.install({
  map, panel, header, form, attribution, node, icon: kind => node("svg", kind),
  iconButton: className => node("button", className),
  legIcon: leg => leg.type || leg.mode, legColor: leg => leg.mode === "walk" ? "#111" : "#555",
  distance: meters => Math.round(meters) + " м", duration,
  clock: { format: instant => new Date(instant).toISOString().slice(11, 16) },
  buildLegList, clearStop() {}, mapArea: () => ({ left: 0, top: 0, right: 360, bottom: 500 }),
  onFit() {}, onBack() {}, onReplan() {}, onFinish() {},
});

const point = x => [30 + x / (111195 * Math.cos(60 * Math.PI / 180)), 60];
const walk = (start, end) => ({
  mode: "walk", label: "Пешком", distance: end - start, duration: 60,
  geometry: { coordinates: [point(start), point(end)] }, stops: [],
});
const ride = (start, end, number, board, wait) => ({
  mode: "transit", type: "bus", label: "Автобус " + number, routeNumber: number,
  distance: end - start, duration: 300, boardingTime: epoch + board * 1000, waitSeconds: wait,
  geometry: { coordinates: [point(start), point(end)] },
  stops: [{ name: number + " А", coordinates: point(start) }, { name: number + " Б", coordinates: point(end) }],
});
const route = {
  mode: "transit", legs: [walk(0, 100), ride(100, 1000, "45", 600, 540), walk(1000, 1100), ride(1100, 2000, "65", 1080, 120)],
  distance: 2000, duration: 1380, arrivalTime: epoch + 1380000,
};
function fix(x, accuracy = 5) {
  const [longitude, latitude] = point(x);
  const current = [...watches.values()].at(-1);
  assert(current, "navigation watch must be active");
  current.fix({ timestamp: now, coords: { longitude, latitude, accuracy } });
}
navigator.start([route], route, "Цель", () => {});
fix(100);
find("guide-cue").click();
let rows = find("guide-stops").firstElementChild.children;
assert(rows[1].classList.contains("is-current"));
assert.equal(timers.size, 1);

// A stationary passenger should not trigger a fresh timetable estimate,
// DOM mutation, list lookup, or map move for each repeated position.
resetCounts();
for (let i = 0; i < 100; i++) fix(100);
const stationary = { ...counts };
if (!process.argv[2]) {
  assert.equal(stationary.projections, 100);
  for (const field of Object.keys(stationary).filter(key => key !== "projections")) {
    assert.equal(stationary[field], 0, field);
  }
}

// Without more GPS fixes, the timer updates both current boarding texts.
now = epoch + 120000;
resetCounts();
const oldWait = find("guide-boarding").textContent;
[...timers.values()][0]();
assert.notEqual(find("guide-boarding").textContent, oldWait);
assert.match(find("guide-boarding").textContent, /Ждать ≈ 8 мин/);
assert.match(rows[1].findByClass("routing-step-wait").textContent, /ждать 8 мин/);
assert.equal(counts.estimates, 1);
assert.equal(counts.markerMoves, 0);
assert.equal(counts.cameraMoves, 0);

// As the actual ride begins, restore the old wait field and move to the
// next boarding. A repeated fix does not change which row is highlighted.
now = epoch + 660000;
fix(500);
assert.match(rows[1].findByClass("routing-step-wait").textContent, /ждать 9 мин/);
now = epoch + 900000;
fix(1050);
assert(!rows[1].classList.contains("is-current"));
assert(rows[2].classList.contains("is-current"));
find("guide-cue").click(); // Collapse and reopen without rebuilding rows.
find("guide-cue").click();
assert.equal(find("guide-stops").firstElementChild.children, rows);
assert(rows[2].classList.contains("is-current"));

document.hidden = true;
document.dispatchEvent(new Event("visibilitychange"));
assert.equal(timers.size, 0);
assert.equal(watches.size, 0);
document.hidden = false;
document.dispatchEvent(new Event("visibilitychange"));
assert.equal(timers.size, 1);
assert.equal(watches.size, 1);
navigator.stop();
assert.equal(timers.size, 0);
assert.equal(watches.size, 0);
const road = {
  mode: "walk", legs: [walk(0, 1000)], distance: 1000, duration: 60,
  cues: Array.from({ length: 100 }, (_, i) => ({ at: i * 10, text: "Поворот " + i, icon: "left" })),
};
navigator.start([road], road, "Цель", () => {});
fix(645);
assert.equal(find("guide-title").textContent, "Поворот 65");
fix(415);
assert.equal(find("guide-title").textContent, "Поворот 42");
navigator.stop();
const roadWithoutCues = { ...road, cues: [] };
navigator.start([roadWithoutCues], roadWithoutCues, "Другая цель", () => {});
fix(645);
assert.equal(find("guide-title").textContent, "Другая цель");
navigator.stop();
navigator.dispose();
console.log("Route navigator, 100 stationary GPS fixes", stationary);
