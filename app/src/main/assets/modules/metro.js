(function (root) {
  "use strict";

  // The small, attributed snapshot is part of the APK. Opening a line must not
  // depend on a municipal server, location permission or a full city download.
  const DATA_URL = "modules/metro-spb.json", MAX_BYTES = 256 * 1024;
  const lines = Object.freeze([
    { id: "1", name: "Кировско-Выборгская", color: "#d9534f" },
    { id: "2", name: "Московско-Петроградская", color: "#223af0" },
    { id: "3", name: "Невско-Василеостровская", color: "#5cb85c" },
    { id: "4", name: "Лахтинско-Правобережная", color: "#f0ad4e" },
    { id: "5", name: "Фрунзенско-Приморская", color: "#6f5499" },
    { id: "6", name: "Красносельско-Калининская", color: "#8b5a35" },
  ].map(Object.freeze));
  const technologicalInstituteAccess = "node:1669571977";
  // Interchanges from the operator's scheme, matched to OSM station nodes.
  // Use the first member's real location for the shared overview marker.
  // https://metro.spb.ru/map.html?v=1
  const interchanges = [
    { id: "technological-institute", name: "Технологический институт", members: ["node:1669571976", technologicalInstituteAccess] },
    { id: "vosstaniya", members: ["node:97036546", "node:5369186762"] },
    { id: "vladimirskaya", members: ["node:5369186787", "node:94858991"] },
    { id: "pushkinskaya", members: ["node:2194446558", "node:2080777576"] },
    { id: "kirovsky-zavod", members: ["node:313476034", "node:13408956405"] },
    { id: "nevsky-prospekt", members: ["node:291557399", "node:249307183"] },
    { id: "sennaya", members: ["node:94857612", "node:92580819", "node:1109163153"] },
    { id: "alexander-nevsky-square", name: "Площадь Александра Невского", members: ["node:94890886", "node:4946155636"] },
  ];
  const entranceNames = Object.freeze({ entrance: "Вход", exit: "Выход" });
  const EMPTY = () => ({ type: "FeatureCollection", features: [] });
  const cancelled = () => Object.assign(new Error("Загрузка отменена"), { name: "AbortError" });
  const incompatible = () => new Error("Данные метро повреждены. Обновите приложение.");
  let cached = null, pending = null;

  function freeze(value) {
    if (value && typeof value === "object" && !Object.isFrozen(value)) {
      for (const item of Object.values(value)) freeze(item);
      Object.freeze(value);
    }
    return value;
  }
  function point(value) {
    return Array.isArray(value) && value.length === 2 && value.every(Number.isFinite)
      && value[0] >= 29.3 && value[0] <= 31.4 && value[1] >= 59.45 && value[1] <= 60.45;
  }
  const validText = (value, length = 120) => typeof value === "string" && value.length > 0 && value.length <= length && !/[\x00-\x1f]/.test(value);
  const validEntranceRef = value => validText(value, 12) && /^[\p{L}\p{N}]+(?:[.-][\p{L}\p{N}]+)*$/u.test(value);
  function validate(data) {
    if (!data || data.version !== 1 || data.license !== "ODbL-1.0" || !validText(data.sourceUpdatedAt, 40)
      || !Array.isArray(data.lines) || data.lines.length !== 6 || !Array.isArray(data.entrances) || data.entrances.length > 600) throw incompatible();
    let coordinateCount = 0;
    const ids = new Set();
    for (const expected of lines) {
      const line = data.lines.find(item => item?.id === expected.id);
      if (!line || line.name !== expected.name || line.color !== expected.color || !Array.isArray(line.stations)
        || line.stations.length < 2 || line.stations.length > 32 || !Array.isArray(line.bounds) || line.bounds.length !== 2
        || !line.bounds.every(point) || line.bounds[0][0] > line.bounds[1][0] || line.bounds[0][1] > line.bounds[1][1]) throw incompatible();
      for (const station of line.stations) {
        if (!station || !validText(station.id, 64) || ids.has(station.id) || !validText(station.name) || !point(station.coordinates)
          || typeof station.closed !== "boolean" || typeof station.note !== "string" || station.note.length > 160) throw incompatible();
        ids.add(station.id);
      }
      const geometry = line.geometry;
      if (!geometry || geometry.type !== "MultiLineString" || !Array.isArray(geometry.coordinates) || !geometry.coordinates.length || geometry.coordinates.length > 400) throw incompatible();
      for (const part of geometry.coordinates) {
        if (!Array.isArray(part) || part.length < 2 || part.length > 4000 || !part.every(point)) throw incompatible();
        coordinateCount += part.length;
      }
    }
    if (coordinateCount > 10000) throw incompatible();
    const entranceIds = new Set();
    for (const entrance of data.entrances) {
      if (!entrance || !validText(entrance.id, 64) || entranceIds.has(entrance.id) || !validText(entrance.name)
        || (entrance.ref !== undefined && !validEntranceRef(entrance.ref))
        || (entrance.entranceType !== undefined && (typeof entrance.entranceType !== "string" || !Object.hasOwn(entranceNames, entrance.entranceType)))
        || !point(entrance.coordinates) || !lines.some(line => line.id === entrance.line) || !ids.has(entrance.stationId)) throw incompatible();
      entranceIds.add(entrance.id);
    }
    const catalog = {
      sourceUpdatedAt: data.sourceUpdatedAt,
      checkedAt: data.checkedAt,
      attribution: "© OpenStreetMap contributors", license: "ODbL-1.0", licenseUrl: "https://www.openstreetmap.org/copyright",
      lines: data.lines.map(({ id, name, color, stations, bounds }) => ({ id, name, color, stations, bounds })),
    };
    return freeze({ data, catalog });
  }

  async function readSnapshot(signal) {
    const timer = setTimeout(() => { signal.timedOut = true; signal.controller.abort(); }, 8000);
    try {
      const response = await root.fetch(DATA_URL, { signal: signal.controller.signal, credentials: "omit", redirect: "error" });
      if (!response.ok) throw incompatible();
      const length = Number(response.headers.get("content-length"));
      if (length > MAX_BYTES) { await response.body?.cancel().catch(() => {}); throw incompatible(); }
      if (!response.body?.getReader) throw incompatible();
      const reader = response.body.getReader(), decoder = new TextDecoder("utf-8", { fatal: true });
      let bytes = 0, body = "";
      try {
        while (true) {
          if (signal.controller.signal.aborted) throw cancelled();
          const part = await reader.read();
          if (part.done) break;
          bytes += part.value.byteLength;
          if (bytes > MAX_BYTES) throw incompatible();
          body += decoder.decode(part.value, { stream: true });
        }
        body += decoder.decode();
      } catch (error) { await reader.cancel().catch(() => {}); throw error; }
      finally { reader.releaseLock(); }
      if (signal.controller.signal.aborted) throw cancelled();
      let data;
      try { data = JSON.parse(body); } catch (_) { throw incompatible(); }
      return validate(data);
    } catch (error) {
      if (signal.timedOut) throw new Error("Не удалось открыть данные метро вовремя. Повторите попытку.");
      if (signal.controller.signal.aborted) throw cancelled();
      if (error?.message === incompatible().message) throw error;
      throw new Error("Не удалось открыть данные метро. Повторите попытку.");
    } finally { clearTimeout(timer); }
  }
  function load(signal) {
    if (signal?.aborted) return Promise.reject(cancelled());
    if (cached) return Promise.resolve(cached);
    if (!pending) {
      const request = { controller: new AbortController(), clients: new Set(), settled: false, promise: null };
      pending = request;
      request.promise = readSnapshot(request).then(result => {
        if (request.controller.signal.aborted) throw cancelled();
        cached = result; return result;
      }).finally(() => { request.settled = true; if (pending === request) pending = null; });
    }
    const request = pending;
    return new Promise((resolve, reject) => {
      const token = {}, finish = (callback, value) => {
        if (!request.clients.delete(token)) return;
        signal?.removeEventListener("abort", abort);
        if (!request.settled && !request.clients.size) {
          if (pending === request) pending = null;
          request.controller.abort();
        }
        callback(value);
      };
      const abort = () => finish(reject, cancelled());
      request.clients.add(token);
      signal?.addEventListener("abort", abort, { once: true });
      request.promise.then(result => finish(resolve, result), error => finish(reject, error));
      if (signal?.aborted) abort();
    });
  }
  async function catalog({ signal } = {}) { return (await load(signal)).catalog; }

  async function stationIndex({ signal } = {}) {
    const { data } = await load(signal);
    const shared = new Map();
    // Only merge members that have a common public name. A search for
    // «Спасская» must still find that specific station of the interchange.
    for (const group of interchanges) if (group.name) {
      for (const member of group.members) shared.set(member, group);
    }
    const entries = new Map();
    for (const line of data.lines) for (const station of line.stations) {
      const group = shared.get(station.id), id = group?.id || station.id;
      if (!entries.has(id)) entries.set(id, {
        id, name: group?.name || station.name, coordinates: station.coordinates,
        aliases: [], stationIds: [], lines: [], entrances: [], notes: [],
      });
      const entry = entries.get(id);
      entry.stationIds.push(station.id);
      entry.aliases.push(station.name);
      entry.lines.push({ name: line.name, color: line.color, id: line.id });
      if (station.note) entry.notes.push(station.note);
      entry.entrances.push(...data.entrances.filter(entrance => entrance.stationId === station.id));
    }
    return [...entries.values()];
  }

  // Station nodes and planner platforms can refer to different ends of a
  // long platform. The line and ordered catalogue stations must also match.
  const MAX_STATION_OFFSET = 110;
  const MAX_PLATFORM_OFFSET = 200;
  const MAX_CHORD_OFFSET = 8;
  const MAX_SNAP_CANDIDATES = 8;
  const LATITUDE_METERS = 111195;
  const graphs = new WeakMap();
  const mapGeometries = new WeakMap();

  function railGraph(line) {
    const cachedGraph = graphs.get(line);
    if (cachedGraph) return cachedGraph;
    const longitudeMeters = LATITUDE_METERS * Math.cos(line.stations[0].coordinates[1] * Math.PI / 180);
    const meters = (a, b) => Math.hypot((b[0] - a[0]) * longitudeMeters, (b[1] - a[1]) * LATITUDE_METERS);
    const vertices = new Map(), edges = [];
    const vertex = coordinates => {
      const key = coordinates.join(",");
      if (!vertices.has(key)) vertices.set(key, { coordinates, neighbors: new Map() });
      return vertices.get(key);
    };
    // The relation contains intersecting and disconnected parts. Nodes share
    // an edge only when that edge actually occurs in a source polyline.
    for (const part of displayGeometry(line).coordinates) for (let i = 1; i < part.length; i++) {
      const a = vertex(part[i - 1]), b = vertex(part[i]);
      if (a === b || a.neighbors.has(b)) continue;
      const length = meters(a.coordinates, b.coordinates);
      a.neighbors.set(b, length); b.neighbors.set(a, length);
      edges.push({ a, b, length });
    }
    const graph = { edges, meters, longitudeMeters };
    graphs.set(line, graph);
    return graph;
  }

  function project(point, a, b, graph) {
    const dx = (b[0] - a[0]) * graph.longitudeMeters;
    const dy = (b[1] - a[1]) * LATITUDE_METERS;
    const dot = (point[0] - a[0]) * graph.longitudeMeters * dx + (point[1] - a[1]) * LATITUDE_METERS * dy;
    const fraction = Math.max(0, Math.min(1, dot / (dx * dx + dy * dy)));
    const coordinates = fraction === 0 ? a : fraction === 1 ? b
      : [a[0] + fraction * (b[0] - a[0]), a[1] + fraction * (b[1] - a[1])];
    return { coordinates, fraction, offset: graph.meters(point, coordinates) };
  }

  function stationCandidates(endpoint, graph) {
    return graph.edges.map(edge => ({ edge, ...project(endpoint, edge.a.coordinates, edge.b.coordinates, graph) }))
      .filter(candidate => candidate.offset <= MAX_STATION_OFFSET)
      .sort((a, b) => a.offset - b.offset).slice(0, MAX_SNAP_CANDIDATES);
  }

  function shortestRailPath(starts, ends, maxLength) {
    const best = new Map(), pending = [];
    const relax = (vertex, length, start, previous) => {
      // Prefer the actual shortest path, accounting for uncertainty in station
      // projections. Two platforms can have disconnected nearby track pieces.
      const cost = length + 2 * start.offset;
      if (length > maxLength || best.get(vertex)?.cost <= cost) return;
      const state = { vertex, length, cost, start, previous };
      best.set(vertex, state); pending.push(state);
    };
    for (const start of starts) {
      const { edge, fraction } = start;
      relax(edge.a, fraction * edge.length, start, null);
      relax(edge.b, (1 - fraction) * edge.length, start, null);
    }
    while (pending.length) {
      // A metro line is a small mostly linear graph with a narrow frontier.
      pending.sort((a, b) => b.cost - a.cost);
      const state = pending.pop();
      if (best.get(state.vertex) !== state) continue;
      for (const [neighbor, length] of state.vertex.neighbors) relax(neighbor, state.length + length, state.start, state);
    }
    let match = null;
    const consider = (start, end, length, state) => {
      const cost = length + 2 * (start.offset + end.offset);
      if (length <= maxLength && (!match || cost < match.cost)) match = { start, end, length, cost, state };
    };
    for (const end of ends) {
      const { edge, fraction } = end;
      for (const [vertex, length] of [[edge.a, fraction * edge.length], [edge.b, (1 - fraction) * edge.length]]) {
        const state = best.get(vertex);
        if (state) consider(state.start, end, state.length + length, state);
      }
      for (const start of starts) if (start.edge === edge) {
        consider(start, end, Math.abs(start.fraction - fraction) * edge.length, null);
      }
    }
    return match;
  }

  function matchesStops(coordinates, stops, graph) {
    let previous = -1;
    for (const stop of stops) {
      let nearest = null;
      for (let i = 1; i < coordinates.length; i++) {
        const projection = project(stop, coordinates[i - 1], coordinates[i], graph);
        if (!nearest || projection.offset < nearest.offset) nearest = { offset: projection.offset, order: i - 1 + projection.fraction };
      }
      if (!nearest || nearest.offset > MAX_STATION_OFFSET || nearest.order <= previous) return false;
      previous = nearest.order;
    }
    return true;
  }

  const samePoint = (a, b) => a[0] === b[0] && a[1] === b[1];
  const withoutRepeatedNodes = coordinates => coordinates.filter((point, i) => i === 0 || !samePoint(point, coordinates[i - 1]));

  function displayGeometry(line) {
    if (mapGeometries.has(line)) return mapGeometries.get(line);
    const parts = line.geometry.coordinates;
    const openParts = parts.filter(part => !samePoint(part[0], part.at(-1)));
    const trackNodes = new Set(openParts.flatMap(part => part.map(point => point.join(","))));
    const coordinates = [];
    // The OSM route export includes station footprints as isolated closed
    // rings. Keep closed paths that touch the track, and retain all parts when
    // no open track is present. Never join endpoints across a data gap.
    for (const part of parts) {
      if (openParts.length && samePoint(part[0], part.at(-1)) && !part.some(point => trackNodes.has(point.join(",")))) continue;
      const clean = withoutRepeatedNodes(part);
      if (clean.length < 2) continue;
      const previous = coordinates.at(-1);
      if (previous && samePoint(previous.at(-1), clean[0])) previous.push(...clean.slice(1));
      else if (previous && samePoint(previous.at(-1), clean.at(-1))) previous.push(...clean.reverse().slice(1));
      else coordinates.push(clean);
    }
    const geometry = coordinates.length ? { type: "MultiLineString", coordinates } : line.geometry;
    mapGeometries.set(line, geometry);
    return geometry;
  }

  function stationRun(line, stops, graph, distinct = false) {
    // Match the city planner's coordinates to the ordered stations on this
    // line. Dedicated station coordinates need not be identical across sources.
    const indices = stops.map(stop => {
      let nearest = -1, offset = MAX_PLATFORM_OFFSET;
      line.stations.forEach((station, i) => {
        const distance = graph.meters(station.coordinates, stop);
        if (distance < offset) { nearest = i; offset = distance; }
      });
      return nearest;
    });
    const first = indices[0], last = indices.at(-1);
    if (indices.some(i => i < 0) || first === last) return null;
    const direction = Math.sign(last - first);
    if (indices.some((i, n) => n && ((i - indices[n - 1]) * direction < 0
      || (distinct && i === indices[n - 1])))) return null;
    const stations = line.stations.slice(Math.min(first, last), Math.max(first, last) + 1);
    if (direction < 0) stations.reverse();
    return stations;
  }

  function followsChords(path, stops, graph) {
    // The portal can densify its straight station links. Vertex count alone
    // cannot distinguish straight geometry from a detailed rail trace.
    const deduped = withoutRepeatedNodes(stops);
    let segment = 1, progress = 0;
    for (const p of path) {
      if (!point(p)) return false;
      while (segment < deduped.length) {
        const a = deduped[segment - 1], b = deduped[segment];
        const snap = project(p, a, b, graph);
        const along = snap.fraction * graph.meters(a, b);
        if (snap.offset <= MAX_CHORD_OFFSET && along >= progress - MAX_CHORD_OFFSET) {
          progress = Math.max(progress, along);
          break;
        }
        segment++;
        progress = 0;
      }
      if (segment === deduped.length) return false;
    }
    return true;
  }

  async function journeyGeometry({ lineId, routeNumber, coordinates, stops = [], distance, signal } = {}) {
    if (signal?.aborted) throw cancelled();
    if (!Number.isFinite(distance) || distance <= 0 || !Array.isArray(coordinates)
      || coordinates.length < 2 || coordinates.length > 80000 || !Array.isArray(stops) || stops.length > 32
      || !point(coordinates[0]) || !point(coordinates.at(-1)) || !stops.every(point)) return null;
    const { data } = await load(signal);
    if (signal?.aborted) throw cancelled();
    const first = coordinates[0], last = coordinates.at(-1);
    const anchors = withoutRepeatedNodes([first, ...stops, last]);
    if (anchors.length < 2) return null;
    // The public route number identifies the line. The planner's internal
    // identifier may be absent or belong to another namespace.
    const requested = [routeNumber, lineId].find(id => lines.some(line => line.id === id));
    const candidates = [];
    for (const line of data.lines) {
      if (requested && line.id !== requested) continue;
      const graph = railGraph(line), stations = stationRun(line, anchors, graph);
      if (stations) candidates.push({ line, graph, stations });
    }
    if (candidates.length !== 1) return null;
    const { line, graph, stations } = candidates[0];
    const stationPoints = stations.map(station => station.coordinates);
    // Preserve detailed provider geometry that already follows a curve.
    // Also accept a single straight chord across multiple stations.
    let approximate = followsChords(coordinates, anchors, graph) || followsChords(coordinates, [first, last], graph);
    let inferredStops = null;
    if (!approximate && !stops.length) {
      // Some replies supply only path vertices at the stops. Treat those
      // as station waypoints only if each is a distinct ordered station.
      const vertices = withoutRepeatedNodes(coordinates);
      if (vertices.length <= 32 && vertices.every(point) && stationRun(line, vertices, graph, true)) {
        approximate = true;
        inferredStops = vertices;
      }
    }
    if (!approximate) return null;
    const starts = stationCandidates(first, graph), ends = stationCandidates(last, graph);
    if (!starts.length || !ends.length) return null;
    // Curved sections on line 5 are more than 25% longer than their station
    // chords. Keep a bounded distance check and verify every catalogue
    // station along the connected rail path, including any closed stations.
    const match = shortestRailPath(starts, ends, distance * 1.5 + MAX_STATION_OFFSET);
    if (!match || match.length < distance * .75 - MAX_STATION_OFFSET) return null;
    const track = [match.end.coordinates];
    for (let state = match.state; state; state = state.previous) track.push(state.vertex.coordinates);
    track.push(match.start.coordinates); track.reverse();
    const detailed = withoutRepeatedNodes(track);
    const waypoints = inferredStops || withoutRepeatedNodes(stops);
    if (detailed.length < 2 || !matchesStops(detailed, stationPoints, graph)
      || (waypoints.length > 1 && !matchesStops(detailed, waypoints, graph))) return null;
    // Keep the provider's join with preceding/following legs. The only new
    // off-track spans are the bounded joins at either end.
    return { type: "LineString", coordinates: withoutRepeatedNodes([first, ...detailed, last]).map(point => [...point]) };
  }

  function selectedLine(value) {
    if (typeof value !== "string" || value !== "" && !lines.some(line => line.id === value)) throw new Error("Выберите линию метро");
    return value;
  }

  function mergeInterchanges(features) {
    const visibleStations = new Map(features.map(feature => [feature.id, feature]));
    for (const interchange of interchanges) {
      const stations = interchange.members.map(id => visibleStations.get(id)).filter(Boolean);
      if (stations.length < 2) continue;
      const anchor = stations[0];
      const stationNames = stations.map(({ properties }) => properties.name).join(" / ");
      const lineIds = stations.map(({ properties }) => properties.line).sort().join(", ");
      const name = interchange.name || stationNames;
      for (const station of stations.slice(1)) visibleStations.delete(station.id);
      visibleStations.set(anchor.id, {
        ...anchor,
        id: `interchange-${interchange.id}`,
        properties: {
          kind: "metro_station", name, label: name, labelColor: anchor.properties.labelColor,
          stationKeys: interchange.name ? interchange.id : stations.map(station => station.id).join(","),
          opacity: Math.max(...stations.map(({ properties }) => properties.opacity)),
          ...(interchange.name ? { detail: stationNames } : {}),
          statusText: `Пересадка · линии ${lineIds}`,
        },
      });
    }
    return [...visibleStations.values()];
  }

  async function activate(ctx) {
    const selected = selectedLine(ctx.settings.selectedLine);
    if (typeof ctx.settings.entrances !== "boolean") throw new Error("Некорректные настройки входов метро");
    const { data } = await load(ctx.signal);
    if (ctx.signal.aborted) throw cancelled();
    const result = { lines: EMPTY(), stations: EMPTY(), entrances: EMPTY() };
    const dark = root.document?.documentElement?.dataset?.theme === "dark";
    const metroColor = dark ? "#326995" : "#005da8";
    const labelColor = dark ? "#d8e7fa" : "#253e58";
    const stationNames = new Map();
    for (const line of data.lines) {
      if (selected && line.id !== selected) continue;
      const common = { line: line.id, color: line.color, lineName: line.name };
      result.lines.features.push({ type: "Feature", id: `line-${line.id}`, properties: {
        ...common, kind: "metro_line", name: `${line.id} · ${line.name}`, statusText: `${line.stations.length} станций · ${line.stations[0].name} — ${line.stations.at(-1).name}`,
      }, geometry: displayGeometry(line) });
      for (const station of line.stations) {
        stationNames.set(station.id, station.name);
        const shared = interchanges.find(group => group.name && group.members.includes(station.id));
        result.stations.features.push({ type: "Feature", id: station.id, properties: {
          stationKeys: shared?.id || station.id,
          ...common, kind: "metro_station", name: station.name, label: station.name, labelColor, closed: station.closed, opacity: station.closed ? .5 : 1,
          statusText: `Линия ${line.id} · ${line.name}${station.note ? ` · ${station.note}` : ""}`,
        }, geometry: { type: "Point", coordinates: station.coordinates } });
      }
    }
    if (ctx.settings.entrances) for (const entrance of data.entrances) {
      const sharedAccess = entrance.stationId === technologicalInstituteAccess;
      if (selected && entrance.line !== selected && !(selected === "1" && sharedAccess)) continue;
      const line = lines.find(item => item.id === entrance.line);
      const numbered = entrance.ref !== undefined;
      const label = entranceNames[entrance.entranceType] || "Вход/выход";
      const lineText = sharedAccess ? "Линии 1, 2" : `Линия ${line.id} · ${line.name}`;
      result.entrances.features.push({ type: "Feature", id: entrance.id, properties: {
        kind: "metro_entrance", line: line.id, lineName: line.name, color: line.color,
        name: numbered ? `${label} №${entrance.ref}` : entrance.name,
        ...(numbered ? {
          ref: entrance.ref, label: entrance.ref, labelColor: dark ? "#b5d2ff" : "#253e58",
          detail: stationNames.get(entrance.stationId) || entrance.name,
        } : {}),
        statusText: `${numbered ? "" : `${label} метро · `}${lineText}`,
      }, geometry: { type: "Point", coordinates: entrance.coordinates } });
    }
    ctx.setGeoJson("lines", result.lines, { color: "#6f5499", colorProperty: "color", opacity: .9, geometryTolerance: 0 });
    if (!selected) result.stations.features = mergeInterchanges(result.stations.features);
    const stationMaxZoom = ctx.settings.entrances ? 15 : 24;
    ctx.setGeoJson("stations", result.stations, {
      color: metroColor, opacity: 1, pointOpacity: "opacity",
      pointMinZoom: 10, pointMaxZoom: stationMaxZoom, pointIcon: "metro-plain", pointIconSize: 1,
      pointLabel: "label", pointLabelColorProperty: "labelColor", pointLabelMinZoom: 10, pointLabelMaxZoom: stationMaxZoom, pointLabelStyle: "text",
    });
    ctx.setGeoJson("entrances", result.entrances, {
      color: metroColor, opacity: 1, pointMinZoom: 15, pointRadius: 3,
      pointIcon: "metro-plain", pointIconSize: 1,
      pointLabel: "label", pointLabelStyle: "text", pointLabelPlacement: "right", pointLabelColorProperty: "labelColor", pointLabelMinZoom: 16,
    });
  }
  function register(host) {
    host.register({ id: "spb-metro", apiVersion: 1, version: "1.3.0", title: "Метро Петербурга", description: "Шесть линий, станции и входы. Схема доступна без сети.", capabilities: ["geojson"], defaults: { entrances: true, selectedLine: "" }, transientSettings: ["selectedLine"] }, activate);
    return host;
  }
  const controls = Object.freeze({ "spb-metro": Object.freeze([{ key: "entrances", label: "Показывать входы", type: "checkbox" }]) });
  root.SloiMetro = Object.freeze({ register, controls, lines, catalog, stationIndex, journeyGeometry,
    interchanges: freeze(interchanges) });
})(typeof window !== "undefined" ? window : globalThis);
