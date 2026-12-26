(function (root) {
  "use strict";

  const names = { bus: "Автобус", trolley: "Троллейбус", tram: "Трамвай" };
  const ACCESS = 800, CHANGE = 160, PLATFORM = 18;
  const noTrip = message => Object.assign(new Error(message), { name: "NoJourneyError" });
  const coordinate = p => Array.isArray(p) && p.length === 2 && p.every(Number.isFinite)
    && Math.abs(p[0]) <= 180 && Math.abs(p[1]) <= 85;
  const metres = (a, b) => 111195 * Math.hypot((a[0] - b[0]) * Math.cos(a[1] * Math.PI / 180), a[1] - b[1]);
  const speed = 5; // 18 km/h, used only for old catalogues without relative GTFS times.
  const sortByCost = (a, b) => a.cost - b.cost;

  function distanceWithin(origin, maximum) {
    const scale = Math.cos(origin[1] * Math.PI / 180);
    // Reject stops outside a conservative bounding box before measuring
    // the exact walking or transfer distance.
    const bound = (maximum + 1) / 111195;
    return ([x, y]) => {
      const latitude = origin[1] - y;
      if (Math.abs(latitude) > bound) return Infinity;
      const longitude = (origin[0] - x) * scale;
      return Math.abs(longitude) > bound ? Infinity : 111195 * Math.hypot(longitude, latitude);
    };
  }

  function platform(id, [name, x, y], accessDistance, exitDistance) {
    const coordinates = [x, y];
    return { id, name, coordinates, access: accessDistance(coordinates), egress: exitDistance(coordinates) };
  }

  // Do not board at depot/layover points explicitly marked as out of service.
  // Only classify stops in reach of either endpoint or on itineraries that
  // can actually connect to one of the endpoints.
  function classifyPlatform(stop) {
    if (stop.board !== undefined) return;
    const { name } = stop;
    const both = /(?:посадки[\sи/–—-]+высадки|высадки[\sи/–—-]+посадки)\s+нет/iu.test(name);
    const combined = /(?:высадка\s*[-–/]\s*посадка|посадка\s*[-–/]\s*высадка)/iu.test(name);
    stop.board = !both && !/посадки\s+нет|только высадка/iu.test(name)
      && (combined || !/[\s,(]высадка\)?\s*$/iu.test(name));
    stop.exit = !both && !/высадки\s+нет|только посадка/iu.test(name)
      && (combined || !/[\s,(]посадка\)?\s*$/iu.test(name));
    if (!stop.board) stop.access = Infinity;
    if (!stop.exit) stop.egress = Infinity;
  }

  async function candidates(index, types, from, to, directOnly, check, links) {
    let nextYield = Date.now() + 16;
    async function yieldToUI() {
      if (typeof root.setTimeout === "function") await new Promise(resolve => root.setTimeout(resolve, 0));
      check();
      nextYield = Date.now() + 16;
    }
    const stops = new Map(), direct = [], first = [], onward = new Map();
    // Local grid for short, walk-verified transfers. No all-pairs comparison
    // between the city's thousands of platforms.
    const scale = 111195 * Math.cos(from[1] * Math.PI / 180) / CHANGE;
    const col = stop => Math.floor(stop.coordinates[0] * scale);
    const row = stop => Math.floor(stop.coordinates[1] * 111195 / CHANGE);
    const addOnward = ride => {
      const key = col(ride.start) + ":" + row(ride.start);
      if (!onward.has(key)) onward.set(key, []);
      onward.get(key).push(ride);
    };
    for (const link of links) {
      if (link.first) first.push(link);
      else addOnward(link);
    }
    const accessDistance = distanceWithin(from, ACCESS), exitDistance = distanceWithin(to, ACCESS);
    const get = id => {
      if (!stops.has(id)) stops.set(id, platform(id, index.stops[id], accessDistance, exitDistance));
      return stops.get(id);
    };
    for (const route of index.routes) {
      if (Date.now() >= nextYield) await yieldToUI();
      if (!types.includes(route.type)) continue;
      for (const direction of route.directions) {
        const path = direction.stops.map(get);
        const starts = [], ends = [];
        for (let i = 0; i < path.length; i++) {
          const stop = path[i];
          if (stop.access <= ACCESS || stop.egress <= ACCESS) classifyPlatform(stop);
          if (stop.access <= ACCESS && i + 1 < path.length) starts.push(i);
          if (stop.egress <= ACCESS && i > 0) ends.push(i);
        }
        if (!starts.length && !ends.length) continue;
        const times = direction.seconds;
        const timed = Array.isArray(times) && times.length === path.length && times.every((v, i) =>
          Number.isFinite(v) && v >= 0 && (!i || times[i - 1] <= v));
        const clock = timed ? times : new Float64Array(path.length);
        if (!timed) for (let i = 1; i < path.length; i++) {
          clock[i] = clock[i - 1] + metres(path[i - 1].coordinates, path[i].coordinates) / speed;
        }
        const ride = (i, j) => ({ route, direction, path, i, j, start: path[i], end: path[j],
          seconds: timed ? times[j] - times[i] : 0, cost: clock[j] - clock[i] });
        // Keep nearby substitutes if the nearest platform is across a river
        // or inaccessible to the local pedestrian graph.
        starts.sort((a, b) => path[a].access - path[b].access);
        ends.sort((a, b) => path[a].egress - path[b].egress);
        const nearA = starts.slice(0, 4), nearB = ends.slice(0, 4);
        for (const i of nearA) for (const j of nearB) {
          if (i >= j || path[i].id === path[j].id) continue;
          const a = ride(i, j);
          direct.push({ a, cost: a.cost + a.start.access + a.end.egress });
        }
        if (directOnly) continue;
        function closestRide(near, k, boarding) {
          let best;
          for (const index of near) {
            if ((boarding ? index >= k : index <= k) || path[k].id === path[index].id) continue;
            const part = boarding ? ride(index, k) : ride(k, index);
            if (best) { best.alternate = part; break; }
            best = part;
          }
          return best;
        }
        for (let k = 0; k < path.length; k++) {
          if ((k & 255) === 0 && Date.now() >= nextYield) await yieldToUI();
          const stop = path[k];
          classifyPlatform(stop);
          if (stop.exit && nearA.length) {
            const part = closestRide(nearA, k, true);
            if (part) first.push(part);
          }
          if (stop.board && nearB.length) {
            const part = closestRide(nearB, k, false);
            if (part) addOnward(part);
          }
        }
      }
    }
    if (!first.length || !onward.size) return [direct.sort(sortByCost), []];
    // Many services share the same arrival and boarding platforms. Reuse
    // the geographically possible continuations for each shared arrival,
    // preserving the original order of the grid cells and rides.
    const arrivals = new Map();
    for (const a of first) arrivals.set(a.end, (arrivals.get(a.end) || 0) + 1);
    const nearby = new Map();
    let retained = 0, scanned = 0;
    const limit = 32768;
    function* adjacent(stop) {
      const x = col(stop), y = row(stop);
      for (let dx = -1; dx <= 1; dx++) for (let dy = -1; dy <= 1; dy++) {
        const cell = onward.get((x + dx) + ":" + (y + dy));
        if (cell) yield cell;
      }
    }
    async function connections(stop) {
      const options = [], gaps = new Map();
      const measure = distanceWithin(stop.coordinates, CHANGE);
      for (const cell of adjacent(stop)) for (const ride of cell) {
        if ((++scanned & 255) === 0 && Date.now() >= nextYield) await yieldToUI();
        let gap = gaps.get(ride.start);
        if (gap === undefined) {
          gap = measure(ride.start.coordinates);
          gaps.set(ride.start, gap);
        }
        if (gap <= CHANGE) options.push({ b: ride, gap });
      }
      return options;
    }
    const compatible = (a, b) => !(a.railKey && b.railKey)
      && a.route.id !== b.route.id && a.start.id !== b.end.id;
    // The pair list retains insertion order, including ties across different
    // routes. A map per first route avoids repeatedly building compound keys.
    const changes = [], byRoute = new Map();
    function offer(a, b, gap, onwardByRoute) {
      const cost = a.cost + b.cost + a.start.access + b.end.egress + gap;
      // Keep a second interchange in case the shortest crossing is blocked.
      let interchanges = onwardByRoute.get(b.route.id);
      if (!interchanges) onwardByRoute.set(b.route.id, interchanges = []);
      const kind = a.end.id === b.start.id ? 0 : 1;
      const pair = interchanges[kind];
      if (!pair) {
        interchanges[kind] = [{ a, b, cost }];
        changes.push(interchanges[kind]);
      } else if (cost < pair[0].cost) {
        pair[1] = pair[0];
        pair[0] = { a, b, cost };
      } else if (!pair[1] || cost < pair[1].cost) pair[1] = { a, b, cost };
    }
    for (const a of first) {
      if (Date.now() >= nextYield) await yieldToUI();
      const remaining = (arrivals.get(a.end) || 1) - 1;
      if (remaining) arrivals.set(a.end, remaining);
      else arrivals.delete(a.end);
      let onwardByRoute = byRoute.get(a.route.id);
      if (!onwardByRoute) byRoute.set(a.route.id, onwardByRoute = new Map());
      let options = nearby.get(a.end);
      if (!options && !remaining) {
        // A unique arrival need not allocate a list for one scan.
        const measure = distanceWithin(a.end.coordinates, CHANGE);
        for (const cell of adjacent(a.end)) for (const b of cell) {
          if ((++scanned & 255) === 0 && Date.now() >= nextYield) await yieldToUI();
          if (!compatible(a, b)) continue;
          const gap = measure(b.start.coordinates);
          if (gap <= CHANGE) offer(a, b, gap, onwardByRoute);
        }
        continue;
      }
      if (options) {
        nearby.delete(a.end);
        if (remaining) nearby.set(a.end, options);
        else retained -= options.length + 1;
      } else {
        options = await connections(a.end);
        const weight = options.length + 1;
        if (weight <= limit) {
          // Bound the retained ride references and lists on dense networks.
          while (retained + weight > limit && nearby.size) {
            const [oldest, cached] = nearby.entries().next().value;
            nearby.delete(oldest);
            retained -= cached.length + 1;
          }
          nearby.set(a.end, options);
          retained += weight;
        } else arrivals.delete(a.end);
      }
      for (const { b, gap } of options) {
        if ((++scanned & 255) === 0 && Date.now() >= nextYield) await yieldToUI();
        if (compatible(a, b)) offer(a, b, gap, onwardByRoute);
      }
    }
    return [direct.sort(sortByCost), changes.flat().sort(sortByCost)];
  }

  function transitLeg({ route, direction, path, i, j, seconds }, data) {
    if (String(data?.RouteId) !== route.id || data.TransportType !== route.type || data.Number !== route.number) return null;
    const items = data.Directions.find(d => d.Direction === direction.id)?.Items;
    if (!items || items.length !== path.length - 1) return null;
    const points = [];
    for (let k = i; k < j; k++) {
      const item = items[k];
      if (item.Order !== k + 1 || String(item.StartStopId) !== path[k].id || String(item.FinishStopId) !== path[k + 1].id) return null;
      const shape = item.Shape.split(",");
      for (let n = 0; n < shape.length; n++) {
        const p = shape[n].trim().split(/\s+/).map(Number);
        if (!coordinate(p) || points.length >= 80000) return null;
        const last = points.at(-1);
        if (!n && (metres(p, path[k].coordinates) > 50 || (last && metres(p, last) > 50))) return null;
        if (!last || last[0] !== p[0] || last[1] !== p[1]) points.push(p);
      }
      if (metres(points.at(-1), path[k + 1].coordinates) > 50) return null;
    }
    const stops = path.slice(i, j + 1).map(({ id, name, coordinates }) => ({ id, name, coordinates }));
    const coordinates = root.SloiStopSpurs.clean(points, stops.slice(1, -1).map(s => s.coordinates));
    let distance = 0;
    for (let n = 1; n < coordinates.length; n++) distance += metres(coordinates[n - 1], coordinates[n]);
    if (!distance) return null;
    return { mode: "transit", type: route.type, routeId: route.id, routeNumber: route.number,
      label: names[route.type] + " " + route.number, stops, geometry: { type: "LineString", coordinates },
      distance, duration: seconds || Math.max(1, Math.round(distance / speed)), estimatedDuration: !seconds };
  }

  function journey(legs, transfers) {
    const walkingDistance = legs.reduce((n, leg) => n + (leg.mode === "walk" ? leg.distance : 0), 0);
    const attribution = [{ title: "Транспорт Санкт-Петербурга", url: "https://transport.orgp.spb.ru/" }];
    if (walkingDistance) attribution.push({ title: "© OpenStreetMap", url: "https://www.openstreetmap.org/copyright" });
    return { provider: "spb-gtfs", mode: "transit", local: true, transfers, legs, walkingDistance, attribution,
      drawbridge: legs.some(leg => leg.drawbridge),
      duration: legs.reduce((n, leg) => n + leg.duration, 0), distance: legs.reduce((n, leg) => n + leg.distance, 0),
      estimatedDuration: legs.some(leg => leg.estimatedDuration), arrivalTime: null, departureTime: null,
      geometry: { type: "MultiLineString", coordinates: legs.map(leg => leg.geometry.coordinates) } };
  }

  async function plan({ from, to, signal, preferences = {} }) {
    const catalog = root.SloiTransitCatalog, local = root.SloiLocalRouting;
    const revision = catalog?.revision, graph = local?.revision;
    function check() {
      if (signal?.aborted) throw Object.assign(new Error("Построение отменено"), { name: "AbortError" });
      if (catalog?.revision !== revision || local?.revision !== graph) throw new Error("Пакет изменился. Постройте маршрут ещё раз");
    }
    check();
    const types = preferences.transportTypes || Object.keys(names);
    if (!types.some(type => Object.hasOwn(names, type))) throw noTrip("В офлайн-пакете нет маршрутов метро");
    const index = await catalog?.index(signal);
    check();
    if (!index) throw noTrip("Для расчёта без сети скачайте пакет транспорта Санкт-Петербурга");
    let links = [];
    if (!preferences.directOnly && types.includes("subway") && local?.walk && root.SloiOfflineMetro?.connections) {
      try { links = await root.SloiOfflineMetro.connections({ from, to, signal }); }
      catch (error) { if (error.name === "AbortError") throw error; }
      check();
    }
    const [direct, changes] = await candidates(index, types, from, to, preferences.directOnly, check, links);
    const walks = new Map(), detail = new Map(), rides = new Map();
    let needsMap = false, blocked = false;
    // false rejects a candidate; null means an actual zero-length connection.
    async function walk(a, b, transfer = false, atDoor = false) {
      if (!transfer && metres(a, b) <= PLATFORM) return null;
      const key = a.join() + ":" + b.join();
      if (!walks.has(key)) {
        if ((needsMap && !graph) || walks.size >= 24) return false;
        let leg;
        try { leg = await local?.walk?.(a, b, signal); }
        catch (error) {
          if (error.name === "AbortError") throw error;
          leg = false;
        }
        check();
        if (leg == null) needsMap = true;
        const line = leg?.geometry?.coordinates;
        if (!leg || !line || line.length < 2 || !(leg.distance > 0 && leg.distance <= 1200)
            || !(leg.duration >= 0) || leg.startGap > 50 || leg.endGap > 50
            || metres(a, line[0]) > 50 || metres(b, line.at(-1)) > 50) {
          blocked = true;
          walks.set(key, false);
        } else walks.set(key, { ...leg, type: "walk", mode: "walk", label: "Пешком", stops: [] });
      }
      const leg = walks.get(key);
      if (transfer && leg && leg.distance > 350) { blocked = true; return false; }
      if (atDoor && leg && (leg.startGap > 30 || leg.endGap > 30
          || metres(a, leg.geometry.coordinates[0]) > 30 || metres(b, leg.geometry.coordinates.at(-1)) > 30)) {
        blocked = true; return false;
      }
      return leg;
    }

    async function vehicle(part) {
      if (part.railKey) {
        if (!rides.has(part.railKey)) {
          let leg;
          try { leg = await part.geometry(); }
          catch (error) { if (error.name === "AbortError") throw error; }
          check();
          rides.set(part.railKey, leg || null);
        }
        return rides.get(part.railKey);
      }
      const id = part.route.id;
      const key = [id, part.direction.id, part.i, part.j].join(":");
      if (!rides.has(key)) {
        if (!detail.has(id)) {
          detail.set(id, await catalog.route(id, signal));
          check();
        }
        rides.set(key, transitLeg(part, detail.get(id)));
      }
      return rides.get(key);
    }

    const results = [], found = new Set(), directByType = new Map();
    let fastest = Infinity;
    for (const batch of [direct, changes]) {
      let accepted = 0;
      for (let { a, b, cost } of batch) {
        check();
        const key = b ? a.route.id + ":" + b.route.id : a.route.id;
        if (found.has(key)) continue;
        // A loop across town may save a few metres of walking, but it should
        // not compete with a much faster direct service on the same corridor.
        if (b && cost > fastest * 2 + 600) break;
        // With no departure timetable, a faster direct bus says little
        // about the arrival time of a tram journey. Compare direct rides
        // only against transfers using the same transport mode.
        const comparable = b && a.route.type === b.route.type ? directByType.get(a.route.type) || [] : [];
        if (b && (found.has(a.route.id) && found.has(b.route.id)
            || comparable.some(trip => trip.duration <= cost && trip.walkingDistance <= a.start.access + b.end.egress))) continue;
        // The closest stop as the crow flies can be across a canal or
        // behind a fence. Only try the next one if the graph rejects it.
        let access = await walk(from, a.start.coordinates, false, !!a.railKey);
        if (access === false && a.alternate) {
          a = a.alternate;
          access = await walk(from, a.start.coordinates);
        }
        if (access === false) continue;
        let egress = await walk((b || a).end.coordinates, to, false, !!b?.railKey);
        if (egress === false && b?.alternate) {
          b = b.alternate;
          egress = await walk(b.end.coordinates, to);
        }
        if (egress === false || a.start.id === (b || a).end.id) continue;
        const change = b && a.end.id !== b.start.id
          ? await walk(a.end.coordinates, b.start.coordinates, true, !!(a.railKey || b.railKey)) : null;
        if (change === false) continue;
        const first = await vehicle(a);
        if (!first) continue;
        const second = b && await vehicle(b);
        if (b && !second) continue;
        const legs = [access, first, change, second, egress].filter(Boolean);
        if (legs.reduce((n, leg) => n + leg.geometry.coordinates.length, 0) > 80000) continue;
        const result = journey(legs, b ? 1 : 0);
        if (b && comparable.some(trip => trip.duration <= result.duration && trip.walkingDistance <= result.walkingDistance)) continue;
        if (b && result.duration > fastest * 1.5 + 300) continue;
        fastest = Math.min(fastest, result.duration);
        results.push(result);
        found.add(key);
        if (!b) {
          if (!directByType.has(a.route.type)) directByType.set(a.route.type, []);
          directByType.get(a.route.type).push(result);
        }
        // Bound shape decoding and graph work, not the count of raw stop pairs.
        if (++accepted >= (b ? 10 : 40)) break;
      }
    }
    check();
    if (results.length) return results.filter(result => result.duration <= fastest * 2 + 600);
    if (needsMap) throw noTrip("Для пеших подходов к остановкам скачайте пакет города");
    if (blocked) throw noTrip("В пакете города не найден пеший путь к остановкам");
    throw noTrip(preferences.directOnly ? "В пакете нет прямой поездки без пересадок" : "В пакете нет подходящей поездки с одной пересадкой или без неё");
  }

  root.SloiOfflineTransit = Object.freeze({ plan });
})(typeof window !== "undefined" ? window : globalThis);
