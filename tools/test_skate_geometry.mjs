import assert from 'node:assert/strict';
import '../extensions/skate/src/main/assets/skate.js';

const { pickGeometry: pick } = globalThis.SloiSkate;
const degree = 180 / Math.PI / 6371008.8;
const coordinate = ([x, y]) => [x * degree, y * degree];
const road = (points, properties = {}, id) => ({
  type: 'Feature', id, properties: { class: 'minor', ...properties },
  geometry: { type: 'LineString', coordinates: points.map(coordinate) },
});
const path = (points, properties = {}, id) => road(points, { class: 'path', ...properties }, id);
const map = {
  project([lng, lat]) { return { x: lng / degree, y: lat / degree }; },
  unproject([x, y]) { return { lng: x * degree, lat: y * degree }; },
};
const at = (x, y, features, options, transform = map) => pick(transform, { x, y }, features, options);
const metres = points => points.map(point => point.map(value => Math.round(value / degree * 100) / 100));

const curve = road([[-80, 0], [-30, 0], [0, 15], [30, 15], [55, 35]]);
const first = at(-20, 5, [curve]);
assert.equal(first.kind, 'road');
assert.deepEqual(first.coordinates, curve.geometry.coordinates);
assert.deepEqual(metres([first.anchor]), [[-20, 5]]);
const refined = at(45, 27, [curve], { previous: first });
assert.deepEqual(metres(refined.coordinates), [[-20, 5], [0, 15], [30, 15], [45, 27]]);
assert.deepEqual(refined.anchor, first.anchor);
const reverse = at(-45, 0, [curve], { previous: refined });
assert.deepEqual(metres(reverse.coordinates), [[-20, 5], [-30, 0], [-45, 0]]);
assert.equal(at(-20, 5, [curve], { previous: refined }), null);
assert.equal(at(45, 27, [curve], { previous: first, mode: 'walkway' }), null);
assert.deepEqual(at(45, 27, [], { previous: first }), refined);

const street = road([[-95, 0], [0, 0], [95, 0]]);
const footway = path([[-80, 6], [80, 6]], { subclass: 'sidewalk' });
const parallelStreet = road([[-95, 8], [95, 8]]);
const footbridge = path([[-25, 4], [50, 4]], { brunnel: 'bridge' });
const close = [street, footway, parallelStreet, footbridge];
assert.equal(at(30, 5.5, close).kind, 'walkway');
assert.deepEqual(metres(at(30, 5.5, close, { mode: 'road' }).coordinates), [[-95, 8], [95, 8]]);
assert.deepEqual(metres(at(30, 0, close, { mode: 'walkway' }).coordinates), [[-25, 4], [50, 4]]);
assert.equal(at(35, 8, close, { previous: at(-10, 0, close) }), null);
assert.equal(at(35, 0, close, { mode: 'walkway', maxMeters: 3 }), null);
assert.equal(at(35, 30, close, { maxPixels: 40 }), null);
assert.equal(at(35, 20, close, { maxPixels: 5 }), null);
assert.equal(at(0, 0, ['rail', 'transit', 'ferry', 'aerialway'].map(kind => road([[-90, 0], [90, 0]], { class: kind }))), null);
assert.equal(at(0, 0, [road([[-90, 0], [90, 0]], { class: 'footway' })]).kind, 'walkway');
assert.equal(at(0, 0, [road([[-90, 0], [90, 0]], { class: 'track' })]).kind, 'road');

const branch = road([[0, -50], [0, 0]]);
const crossing = road([[60, -50], [60, 50]]);
const bridge = road([[-30, -50], [-30, 50]], { brunnel: 'bridge' });
const layers = road([[-40, -50], [-40, 50]], { layer: 1 });
const junction = [street, branch, crossing, bridge, layers];
const approach = at(-10, 0, junction);
assert.deepEqual(metres(approach.coordinates), [[-95, 0], [0, 0]]);
assert.deepEqual(metres(at(25, 0, junction).coordinates), [[0, 0], [60, 0]]);
assert.deepEqual(metres(at(25, 0, junction, { previous: approach }).coordinates), [[-10, 0], [0, 0], [25, 0]]);
assert.equal(at(0, -8, junction, { previous: approach }), null);

const shortCrossing = path([[0, -35], [0, 0]], { subclass: 'crossing' });
const mainFootway = path([[-50, 0], [12, 0], [24, 8], [65, 8]], { subclass: 'footway' });
const footJunction = [shortCrossing, mainFootway];
const onFootJunction = at(0, 0, footJunction);
assert.deepEqual(metres(onFootJunction.coordinates), [[0, -35], [0, 0]]);
const switchToFootway = at(40, 8, footJunction, { previous: onFootJunction });
assert.deepEqual(metres(switchToFootway.coordinates), [[0, 0], [12, 0], [24, 8], [40, 8]]);
assert.deepEqual(at(-20, 0, footJunction, { previous: switchToFootway }).anchor, switchToFootway.anchor);
assert.equal(at(0, -9, footJunction, { previous: switchToFootway }), null);
const stayOnCrossing = at(0, -20, footJunction, { previous: onFootJunction });
assert.equal(at(40, 8, footJunction, { previous: stayOnCrossing }), null);
const slightlyBefore = at(0, -0.35, footJunction);
assert.deepEqual(metres([at(40, 8, footJunction, { previous: slightlyBefore }).anchor]), [[0, 0]]);
const beforeJunction = at(0, -0.7, footJunction);
assert.equal(at(40, 8, footJunction, { previous: beforeJunction }), null);
const snappedFromOffJunction = at(0.7, -0.1, [shortCrossing]);
assert.equal(at(40, 8, footJunction, { previous: snappedFromOffJunction }), null);

for (const grade of [{ brunnel: 'bridge' }, { tunnel: true }, { layer: -1 }]) {
  const separated = [shortCrossing, { ...mainFootway, properties: { ...mainFootway.properties, ...grade } }];
  assert.equal(at(40, 8, separated, { previous: at(0, 0, separated) }), null);
}
const parallelToCrossing = path([[0.35, -50], [0.35, 35]], { subclass: 'footway' });
assert.equal(at(0.35, 21, [shortCrossing, parallelToCrossing], { previous: onFootJunction }), null);
const shallowFork = path([[0, 0], [9, -42]], { subclass: 'footway' });
assert.equal(at(4.5, -21, [shortCrossing, shallowFork], { previous: onFootJunction }), null);
const disconnectedFootway = path([[1, 0], [12, 0], [24, 8], [65, 8]], { subclass: 'footway' });
assert.equal(at(40, 8, [shortCrossing, disconnectedFootway], { previous: onFootJunction }), null);

const west = road([[-90, 0], [-20, 0], [5, 0]], { name: 'Merchants' }, 43);
const east = road([[90, 20], [40, 0], [-8, 0]], { name: 'Merchants' }, 43);
const seam = at(-55, 0, [west, east]);
assert.deepEqual(metres(seam.coordinates), [[-90, 0], [-20, 0], [5, 0], [40, 0], [81.78, 16.71]]);
assert.deepEqual(metres(at(65, 10, [west, east], { previous: seam }).coordinates), [[-55, 0], [-20, 0], [5, 0], [40, 0], [65, 10]]);
assert.equal(at(65, 10, [west, road([[90, 20], [40, 0], [7, 0]], {}, 43)], { previous: at(-55, 0, [west]) }), null);
assert.equal(at(40, 1, [west, road([[90, 1], [-8, 1]], { name: 'Merchants' }, 43)], { previous: at(-55, 0, [west]) }), null);
assert.equal(at(65, 10, [west, road([[90, 20], [40, 0], [-8, 0]], { name: 'Auxiliary' }, 42)], { previous: at(-55, 0, [west]) }), null);
assert.equal(at(65, 10, [west, road([[90, 20], [40, 0], [-8, 0]], { name: 'Merchants', tunnel: true }, 43)], { previous: at(-55, 0, [west]) }), null);

const multi = { ...street, geometry: { type: 'MultiLineString', coordinates: [
  [[-75, 0], [-15, 0], [0, 0]].map(coordinate),
  [[70, 12], [30, 0], [0, 0], [-10, 0]].map(coordinate),
  [[10, 15], [50, 15]].map(coordinate),
] } };
const onMulti = at(-50, 0, [multi]);
assert.deepEqual(metres(onMulti.coordinates), [[-75, 0], [-15, 0], [0, 0], [30, 0], [70, 12]]);
assert.equal(at(35, 15, [multi], { previous: onMulti }), null);

// Non-affine screen transform: the snap still lands on the ground at the correct position.
const pitched = {
  project([lng, lat]) {
    const x = (lng / degree + lat / degree) / Math.SQRT2;
    const y = (lat / degree - lng / degree) / Math.SQRT2;
    return { x: x / (1 + y / 430), y: y / (1 + y / 430) };
  },
  unproject([screenX, screenY]) {
    const y = screenY / (1 - screenY / 430), x = screenX * (1 + y / 430);
    return { lng: (x - y) * degree / Math.SQRT2, lat: (x + y) * degree / Math.SQRT2 };
  },
};
const projected = pitched.project(coordinate([40, 23]));
assert.deepEqual(metres([at(projected.x, projected.y, [curve], {}, pitched).anchor]), [[40, 23]]);

const dense = road(Array.from({ length: 360 }, (_, i) => [i * 0.23 - 41, Math.sin(i / 3) * 0.02]));
const capped = at(0, 0, [dense]);
assert.ok(capped.coordinates.length >= 2 && capped.coordinates.length <= 128);
assert.deepEqual([capped.coordinates[0], capped.coordinates.at(-1)], [dense.geometry.coordinates[0], dense.geometry.coordinates.at(-1)]);

const wrapped = {
  project([lng, lat]) { return { x: (lng - 180) / degree, y: lat / degree }; },
  unproject([x, y]) { return { lng: 180 + x * degree, lat: y * degree }; },
};
const across = road([[-30, 0], [0, 0], [30, 8]]);
across.geometry.coordinates = across.geometry.coordinates.map(([lng, lat]) => [lng + (lng > 0 ? -180 : 180), lat]);
const nearDateLine = at(-10, 0, [across], {}, wrapped);
assert.deepEqual(nearDateLine.coordinates, across.geometry.coordinates);
const eastPoint = at(10, 8 / 3, [across], { previous: nearDateLine }, wrapped);
assert.ok(eastPoint.coordinates[0][0] > 179 && eastPoint.coordinates.at(-1)[0] < -179);

console.log('Skate picks follow curved transportation lines, intersection bounds, tile seams, mode, pitch, and world wrap');
