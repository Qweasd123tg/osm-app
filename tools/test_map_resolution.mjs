import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";

const code = fs.readFileSync(new URL("../app/src/main/assets/map-resolution.js", import.meta.url), "utf8");

function rig(ratio = 1.75) {
  let now = 0, serial = 0, touching = false, moving = true;
  const events = {}, tasks = new Map(), timers = new Map(), changes = [];
  const window = {
    setTimeout(fn, ms) { timers.set(++serial, { fn, at: now + ms }); return serial; },
    clearTimeout(id) { timers.delete(id); },
  };
  vm.runInNewContext(code, { window });
  const canvas = {width: Math.floor(411 * ratio), height: Math.floor(822 * ratio)};
  const map = {
    getCanvas: () => canvas, isMoving: () => moving, getPixelRatio: () => ratio,
    transform: {width: 411, height: 822},
    _getClampedPixelRatio: () => ratio,
    painter: { resize(w, h, value) {
      assert.equal(canvas.width, Math.floor(w * value));
      assert.equal(canvas.height, Math.floor(h * value));
      changes.push(value);
    } },
    _requestRenderFrame(fn) { tasks.set(++serial, fn); return serial; },
    _cancelRenderFrame(id) { tasks.delete(id); },
    on(key, fn) { events[key] = fn; }, once(key, fn) { events[key] = fn; },
    off(key, fn) { assert.equal(events[key],fn); delete events[key]; },
  };
  const control = window.SloiMapResolution.install(map, () => touching, () => now);
  function wait(ms) {
    now += ms;
    for (const [id, timer] of timers) if (timer.at <= now) { timers.delete(id); timer.fn(); }
  }
  function frame(dt = 32, moved = true) {
    wait(dt);
    for (const [id, fn] of [...tasks]) { tasks.delete(id); fn(); }
    if (moved) events.move();
    if (touching) events.moveend();
    events.render();
  }
  const frames = (n, dt, moved) => { for (let i = 0; i < n; i++) frame(dt, moved); };
  return {frame, frames, events, wait, changes, tasks, timers, canvas,
    end() { moving = false; events.moveend(); },
    pair(value) { touching = value; moving = false; if (!value) control.settle(); },
    economy() { ratio = 1; events.resize(); },
  };
}

for (const ratio of [1, 1.3, 1.75, 3]) {
  const r = rig(ratio);
  r.frames(30, 16);
  r.frames(10, 45, false);
  r.frames(3, 32);
  r.end();
  r.frame(16, false);
  assert.deepEqual(r.changes, [], "Fast, stationary and brief activity keeps full resolution");
}
for (const ratio of [1, 1.35, 1.75, 3]) {
  const r = rig(ratio);
  r.frames(60, 34);
  const lowered = Math.max(1.25, .72 * ratio);
  assert.deepEqual(r.changes, ratio < 1.5 ? [] : [lowered], "At most one resize during slow motion");
  r.end();
  r.frame(16, false);
  assert.deepEqual(r.changes, ratio < 1.5 ? [] : [lowered, ratio]);
  assert.equal(r.canvas.height, Math.floor(822 * ratio));
  assert.equal(r.timers.size, 0);
}
for (const paired of [false, true]) {
  const r = rig();
  if (paired) r.pair(true);
  r.frames(6);
  assert.equal(r.tasks.size,1);
  r.frame(16, false);
  assert.equal(r.changes.length,1);
  r.wait(200);
  r.frame(16, false);
  assert.deepEqual(r.changes, [1.26,1.75], "A motionless hold regains sharpness without another move");
  r.frames(10);
  if (paired) r.pair(false); else r.end();
  r.frame(16, false);
  assert.deepEqual(r.changes, [1.26,1.75,1.26,1.75]);
}
{
  const r = rig();
  r.frames(6);
  r.end();
  r.frame(16, false);
  assert.deepEqual(r.changes, [], "Release before the queued frame cancels the reduction");
}
{
  const r = rig();
  r.frames(8);
  r.economy();
  r.end();
  r.frame(16, false);
  assert.deepEqual(r.changes,[1.26], "Do not overwrite a real resize or a change to economy mode");
}
for (const count of [6, 8]) {
  const r = rig();
  r.frames(count);
  r.events.remove();
  assert.equal(r.tasks.size,0);
  assert.equal(r.timers.size,0);
}
console.log("Adaptive resolution OK: slow/fast pans, touch holds, release, economy, resize and cleanup");
