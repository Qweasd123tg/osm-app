(function (root) {
  "use strict";

  const metres = (a, b) => 111195 * Math.hypot((a[0] - b[0]) * Math.cos(a[1] * Math.PI / 180), a[1] - b[1]);
  const length = path => path.reduce((d, p, i) => i ? d + metres(path[i - 1], p) : 0, 0);
  const byDistance = (a, b) => a.distance - b.distance;
  const point = p => Array.isArray(p) && p.length === 2 && p.every(Number.isFinite);

  function nearby(stations, endpoint, entering) {
    const options = [];
    for (const stop of stations) {
      if (stop.station.closed) continue;
      const doors = stop.entrances.filter(e => e.entranceType !== (entering ? "exit" : "entrance"))
        .map(e => ({ coordinates: e.coordinates, distance: metres(endpoint, e.coordinates) }))
        .filter(e => e.distance <= 800).sort(byDistance);
      // A station search pin represents the platform, not a street entrance.
      if (metres(endpoint, stop.station.coordinates) <= 25) doors.unshift({ coordinates: stop.station.coordinates, distance: 0 });
      if (doors.length) options.push({ ...stop, distance: doors[0].distance, doors: doors.slice(0, 3) });
    }
    return options.sort(byDistance).slice(0, 4);
  }

  async function ride(metro, start, end, signal) {
    if (start.index === end.index) return null;
    const { line } = start;
    // The snapshot contains the operator's station order. Include closed
    // platforms as rail waypoints only; journeyGeometry verifies traversal order.
    const stations = line.stations.slice(Math.min(start.index, end.index), Math.max(start.index, end.index) + 1);
    if (start.index > end.index) stations.reverse();
    const path = stations.map(s => s.coordinates);
    const geometry = await metro.journeyGeometry({ lineId: line.id, coordinates: [path[0], path.at(-1)],
      stops: path, distance: length(path), signal });
    if (!geometry) return null;
    const distance = length(geometry.coordinates);
    // 36 km/h within the operator's 35–40 km/h average. No timetable or wait.
    // https://metro.spb.ru/phrases/show/controller/index/id/16
    return { mode: "transit", type: "subway", routeNumber: line.id, routeId: line.id,
      label: "Метро " + line.id, geometry, distance, duration: Math.round(distance / 10), estimatedDuration: true,
      stops: stations.filter(s => !s.closed).map(({ id, name, coordinates }) => ({ id, name, coordinates })) };
  }

  function journey(legs, transfers) {
    // Indoor paths are not in the street graph. Budget three minutes for a
    // change, without drawing an imaginary connector or counting street metres.
    const transferDuration = transfers * 180;
    return { provider: "spb-metro-local", local: true, mode: "transit", estimatedDuration: true,
      drawbridge: legs.some(leg => leg.drawbridge), departureTime: null, arrivalTime: null, legs, transfers, transferDuration,
      walkingDistance: legs.reduce((n, leg) => n + (leg.mode === "walk" ? leg.distance : 0), 0),
      duration: legs.reduce((n, leg) => n + leg.duration, transferDuration),
      distance: legs.reduce((n, leg) => n + leg.distance, 0),
      geometry: { type: "MultiLineString", coordinates: legs.map(leg => leg.geometry.coordinates) },
      attribution: [{ title: "© OpenStreetMap contributors", url: "https://www.openstreetmap.org/copyright" }] };
  }

  const networks = new WeakMap();
  async function network(metro, signal) {
    const { lines } = await metro.catalog({ signal });
    if (networks.has(lines)) return networks.get(lines);
    const directory = await metro.stationIndex({ signal });
    const entries = new Map();
    for (const entry of directory) for (const id of entry.stationIds) entries.set(id, entry);
    const nodes = new Map();
    for (const line of lines) line.stations.forEach((station, index) => {
      const entry = entries.get(station.id);
      // The nearest-station fallback can assign a closed vestibule to a
      // different station (e.g. Фрунзенская → Балтийская, 846 m away).
      const entrances = (entry?.entrances || []).filter(e =>
        (e.stationId === station.id || entry.id === "technological-institute")
          && metres(station.coordinates, e.coordinates) <= 500);
      const previous = line.stations[index - 1];
      const offset = previous ? nodes.get(previous.id).offset + metres(previous.coordinates, station.coordinates) : 0;
      nodes.set(station.id, { line, station, index, entrances, offset });
    });
    networks.set(lines, nodes);
    return nodes;
  }

  // The street planner joins an actual entrance to a surface platform by
  // foot. A station pin is a valid user endpoint, never an interchange door.
  async function connections({ from, to, signal }) {
    const metro = root.SloiMetro;
    if (!metro?.journeyGeometry) return [];
    const nodes = await network(metro, signal);
    const links = [];
    for (const first of [true, false]) {
      const ends = nearby(nodes.values(), first ? from : to, first);
      for (const endpoint of ends) {
        for (const station of nodes.values()) {
          if (station.line !== endpoint.line || station.index === endpoint.index || station.station.closed) continue;
          const [a, b] = first ? [endpoint, station] : [station, endpoint];
          const cost = Math.abs(a.offset - b.offset) / 10;
          for (const door of station.entrances) {
            if (door.entranceType === (first ? "entrance" : "exit")) continue;
            const transfer = { id: "door:" + door.id, coordinates: door.coordinates };
            for (const side of endpoint.doors) {
              const outer = { id: endpoint.station.id, coordinates: side.coordinates, access: side.distance, egress: side.distance };
              links.push({ first, start: first ? outer : transfer, end: first ? transfer : outer,
                route: { id: "metro-" + a.line.id }, cost, railKey: a.station.id + "/" + b.station.id,
                geometry: () => ride(metro, a, b, signal) });
              if (side.distance === 0) break;
            }
          }
        }
      }
    }
    return links;
  }

  async function plan({ from, to, preferences = {}, signal }) {
    const metro = root.SloiMetro, local = root.SloiLocalRouting, revision = local?.revision;
    function check() {
      if (signal?.aborted) throw Object.assign(new Error("Построение отменено"), { name: "AbortError" });
      if (revision !== local?.revision) throw new Error("Пакет города изменился. Постройте маршрут ещё раз");
    }
    check();
    if (!metro?.journeyGeometry || !point(from) || !point(to) || metres(from, to) <= 25
      || (preferences.transportTypes && !preferences.transportTypes.includes("subway"))) return [];
    const nodes = await network(metro, signal);
    check();
    const starts = nearby(nodes.values(), from, true), ends = nearby(nodes.values(), to, false);
    const options = [];
    for (const a of starts) for (const b of ends) {
      if (a.line === b.line) {
        if (a.index !== b.index) options.push({ a, b, parts: [[a, b]] });
      } else if (!preferences.directOnly) {
        // Proximity alone does not establish an indoor interchange.
        for (const group of metro.interchanges) {
          const members = group.members.map(id => nodes.get(id)).filter(n => n && !n.station.closed);
          const x = members.find(n => n.line === a.line), y = members.find(n => n.line === b.line);
          if (x && y && a.index !== x.index && b.index !== y.index) options.push({ a, b, parts: [[a, x], [y, b]] });
        }
      }
    }

    const walks = new Map();
    async function approach(stop, entering) {
      if (stop.distance <= 25) return null;
      if (walks.has(stop)) return walks.get(stop);
      for (const door of stop.doors) {
        const [a, b] = entering ? [from, door.coordinates] : [door.coordinates, to];
        let leg;
        try { leg = await local?.walk?.(a, b, signal); }
        catch (error) { if (error.name === "AbortError") throw error; }
        check();
        if (leg === null && !revision) break; // Another door can still be inside the map.
        const path = leg?.geometry?.coordinates;
        if (!path || path.length < 2 || !path.every(point) || !(leg.distance > 0 && leg.distance <= 1200)
          || !Number.isFinite(leg.duration) || leg.duration < 0 || leg.startGap > 30 || leg.endGap > 30
          || metres(a, path[0]) > 30 || metres(b, path.at(-1)) > 30) continue;
        const walk = { ...leg, mode: "walk", type: "walk", label: "Пешком", stops: [] };
        walks.set(stop, walk);
        return walk;
      }
      walks.set(stop, false);
      return false;
    }

    const results = [];
    for (const { a, b, parts } of options) {
      check();
      const access = await approach(a, true);
      if (access === false) continue;
      const egress = await approach(b, false);
      if (egress === false) continue;
      const rides = [];
      for (const [start, end] of parts) {
        const leg = await ride(metro, start, end, signal);
        check();
        if (!leg) break;
        rides.push(leg);
      }
      if (rides.length === parts.length) results.push(journey([access, ...rides, egress].filter(Boolean), rides.length - 1));
    }
    check();
    return results.sort((a, b) => a.duration - b.duration);
  }

  root.SloiOfflineMetro = Object.freeze({ plan, connections });
})(typeof window !== "undefined" ? window : globalThis);
