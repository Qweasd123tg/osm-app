package app.sloi.map;

import android.content.res.AssetManager;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import app.sloi.map.LabRouter.Point;
import static app.sloi.map.NativeOfflineRoads.distance;

/** Offline metro rides through known track topology and verified station entrances. */
final class NativeOfflineMetro {
    private static final String[][] INTERCHANGES = {
        {"node:1669571976", "node:1669571977"},
        {"node:97036546", "node:5369186762"},
        {"node:5369186787", "node:94858991"},
        {"node:2194446558", "node:2080777576"},
        {"node:313476034", "node:13408956405"},
        {"node:291557399", "node:249307183"},
        {"node:94857612", "node:92580819", "node:1109163153"},
        {"node:94890886", "node:4946155636"}
    };
    record Door(String id, Point point, String kind) {}
    record Station(String id, String line, int index, String name, Point point, boolean closed, List<Door> doors, double offset) {}
    record Ride(Station start, Station end, double distance, double seconds, JSONArray coordinates, String color,List<Station> stations) {
        JSONObject feature() throws JSONException {
            JSONObject feature=NativeOfflineRoads.feature("metro",start.line,start.line,color,seconds,coordinates);
            JSONArray stops=new JSONArray();
            for(Station station:stations)stops.put(new LabJourneyDetails.Stop(station.id,station.name,station.point.lon(),station.point.lat()).json());
            feature.getJSONObject("properties").put("distance",distance).put("stops",stops);
            return feature;
        }
    }
    record Connection(Station start, Station end, Door board, Door exit, double score) {}
    private record Endpoint(Station station, Door door, double distance) {}
    private record Option(Endpoint start, Endpoint end, Station interchangeA, Station interchangeB, double score) {}

    private final AssetManager assets;
    private final OfflineRouteStore roads;
    private Map<String, Station> stations;
    private Map<String, List<Station>> lines;
    private LabJourneyMetro topology;
    private final Map<String, Ride> rideCache = new HashMap<>();

    NativeOfflineMetro(AssetManager assets, OfflineRouteStore roads) {
        this.assets = assets; this.roads = roads;
    }

    NativeOfflineMetro(JSONObject data, OfflineRouteStore roads) throws IOException, JSONException {
        this.assets = null; this.roads = roads;
        initialize(data);
    }

    private void ensure() throws IOException, JSONException {
        if (topology != null) return;
        JSONObject catalogue;
        try (InputStream stream = assets.open("modules/metro-spb.json")) {
            catalogue = new JSONObject(new String(NativeOffline.read(stream, 256 * 1024), StandardCharsets.UTF_8));
        }
        initialize(catalogue);
    }

    private void initialize(JSONObject catalogue) throws IOException, JSONException {
        LabJourneyMetro graph = new LabJourneyMetro(catalogue);
        Map<String, Station> nodes = new HashMap<>();
        Map<String, List<Station>> directory = new HashMap<>();
        Map<String, List<Door>> entrances = new HashMap<>();
        JSONArray entranceRows = catalogue.getJSONArray("entrances");
        for (int i = 0; i < entranceRows.length(); i++) {
            JSONObject row = entranceRows.getJSONObject(i);
            Door door = new Door(row.getString("id"), NativeOfflineRoads.point(row.getJSONArray("coordinates")),
                row.optString("entranceType"));
            entrances.computeIfAbsent(row.getString("stationId"), ignored -> new ArrayList<>()).add(door);
        }
        JSONArray lineRows = catalogue.getJSONArray("lines");
        for (int i = 0; i < lineRows.length(); i++) {
            JSONObject row = lineRows.getJSONObject(i);
            String line = row.getString("id");
            JSONArray stationRows = row.getJSONArray("stations");
            List<Station> path = new ArrayList<>();
            for (int j = 0; j < stationRows.length(); j++) {
                JSONObject value = stationRows.getJSONObject(j);
                String id = value.getString("id");
                Point point = NativeOfflineRoads.point(value.getJSONArray("coordinates"));
                List<Door> doors = new ArrayList<>(entrances.getOrDefault(id, Collections.emptyList()));
                // Both platforms of Technological Institute share the same vestibule.
                if (id.equals("node:1669571976")) doors.addAll(entrances.getOrDefault("node:1669571977", Collections.emptyList()));
                doors.removeIf(d -> distance(d.point, point) > 500);
                Station previous = j == 0 ? null : path.get(j - 1);
                double offset = previous == null ? 0 : previous.offset + distance(previous.point, point);
                Station station = new Station(id, line, j, value.getString("name"), point,
                    value.optBoolean("closed"), doors, offset);
                path.add(station); nodes.put(id, station);
            }
            directory.put(line, path);
        }
        stations = nodes;
        lines = directory;
        topology = graph;
    }

    private static void check() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Построение отменено");
    }

    private List<Endpoint> nearby(Point point, boolean entering) {
        List<Endpoint> options = new ArrayList<>();
        for (Station station : stations.values()) {
            if (station.closed) continue;
            if (distance(point, station.point) <= 25)
                options.add(new Endpoint(station, new Door("platform:" + station.id, station.point, ""), 0));
            List<Endpoint> doors = new ArrayList<>();
            for (Door door : station.doors) {
                if (door.kind.equals(entering ? "exit" : "entrance")) continue;
                double span = distance(point, door.point);
                if (span <= 800) doors.add(new Endpoint(station, door, span));
            }
            doors.sort(Comparator.comparingDouble(Endpoint::distance));
            options.addAll(doors.subList(0, Math.min(3, doors.size())));
        }
        options.sort(Comparator.comparingDouble(Endpoint::distance));
        return options.subList(0, Math.min(12, options.size()));
    }

    /** Returns only rail legs whose complete station order was verified by LabJourneyMetro. */
    Ride ride(Station start, Station end) throws IOException, JSONException {
        ensure();
        check();
        if (start.closed || end.closed || !start.line.equals(end.line) || start.index == end.index) return null;
        String key = start.id + ":" + end.id;
        if (rideCache.containsKey(key)) return rideCache.get(key);
        List<Station> run = new ArrayList<>(lines.get(start.line).subList(Math.min(start.index, end.index), Math.max(start.index, end.index) + 1));
        if (start.index > end.index) Collections.reverse(run);
        JSONArray stops = new JSONArray();
        List<Point> chord = new ArrayList<>();
        chord.add(start.point); chord.add(end.point);
        for (Station station : run) stops.put(new JSONObject()
            .put("stopLongitude", station.point.lon()).put("stopLatitude", station.point.lat()));
        LabJourneyMetro.Detail rail = topology.detail(start.line, start.line, chord, stops, Math.abs(start.offset - end.offset));
        Ride result = null;
        if (rail != null && !rail.points().equals(chord)) {
            double length = 0;
            Point previous = null;
            JSONArray coordinates = new JSONArray();
            for (Point point : rail.points()) {
                if (previous != null) length += distance(previous, point);
                coordinates.put(new JSONArray().put(point.lon()).put(point.lat()));
                previous = point;
            }
            if (length > 0) result = new Ride(start, end, length, Math.round(length / 10), coordinates, rail.color(),List.copyOf(run));
        }
        if (rideCache.size() >= 96) rideCache.clear();
        rideCache.put(key, result);
        return result;
    }

    NativeOfflineRoads.Leg approach(Point from, Point to, boolean platform) throws IOException, JSONException {
        if (platform && distance(from, to) <= 25) return null;
        if (distance(from, to) < 1) return null;
        if (roads == null) throw new IOException("Для подхода к станции нужен пакет города");
        NativeOfflineRoads.Leg leg = NativeOfflineRoads.walk(roads, from, to);
        if (leg.distance() > 1200 || leg.startGap() > 30 || leg.endGap() > 30
            || distance(from, NativeOfflineRoads.point(leg.coordinates().getJSONArray(0))) > 30
            || distance(to, NativeOfflineRoads.point(leg.coordinates().getJSONArray(leg.coordinates().length() - 1))) > 30)
            throw new IOException("Не найден подход к входу метро");
        return leg;
    }

    List<LabRouter.Route> plan(Point from, Point to) throws IOException {
        try {
            ensure();
            if (distance(from, to) <= 25) return Collections.emptyList();
            List<Endpoint> starts = nearby(from, true), ends = nearby(to, false);
            List<Option> options = new ArrayList<>();
            for (Endpoint a : starts) for (Endpoint b : ends) {
                Station x = a.station, y = b.station;
                if (x.line.equals(y.line)) {
                    if (x.index != y.index) options.add(new Option(a, b, null, null,
                        (a.distance + b.distance) / 1.32 + Math.abs(x.offset - y.offset) / 10));
                } else for (String[] group : INTERCHANGES) {
                    Station first = null, second = null;
                    for (String id : group) {
                        Station n = stations.get(id);
                        if (n == null || n.closed) continue;
                        if (x.line.equals(n.line) && x.index != n.index) first = n;
                        if (y.line.equals(n.line) && y.index != n.index) second = n;
                    }
                    if (first != null && second != null) options.add(new Option(a, b, first, second,
                        (a.distance + b.distance) / 1.32 + (Math.abs(x.offset - first.offset) + Math.abs(y.offset - second.offset)) / 10 + 180));
                }
            }
            options.sort(Comparator.comparingDouble(Option::score));
            List<LabRouter.Route> results = new ArrayList<>();
            java.util.Set<String> used = new java.util.HashSet<>();
            int attempts = 0;
            for (Option option : options) {
                check();
                if (++attempts > 36 || results.size() >= 8) break;
                Station a = option.start.station, b = option.end.station;
                boolean transfer = option.interchangeA != null;
                String key = a.id + ":" + b.id + ":" + (transfer ? option.interchangeA.id : "");
                if (used.contains(key)) continue;
                try {
                    NativeOfflineRoads.Leg access = approach(from, option.start.door.point, option.start.door.id.startsWith("platform:"));
                    NativeOfflineRoads.Leg exit = approach(option.end.door.point, to, option.end.door.id.startsWith("platform:"));
                    Ride first = ride(a, transfer ? option.interchangeA : b);
                    Ride second = transfer ? ride(option.interchangeB, b) : null;
                    if (first == null || transfer && second == null) continue;
                    JSONArray features = new JSONArray();
                    double metres = first.distance, seconds = first.seconds;
                    String description = "";
                    if (access != null) {
                        metres += access.distance(); seconds += access.seconds();
                        features.put(access.feature("walk")); description = "Пешком " + NativeOfflineRoads.duration(access.seconds()) + " → ";
                    }
                    features.put(first.feature());
                    description += "Метро " + first.start.line + " · " + NativeOfflineRoads.duration(first.seconds);
                    if (transfer) {
                        features.put(second.feature());
                        metres += second.distance; seconds += second.seconds + 180;
                        description += " → Переход около 3 мин → Метро " + second.start.line + " · "
                            + NativeOfflineRoads.duration(second.seconds);
                    }
                    if (exit != null) {
                        metres += exit.distance(); seconds += exit.seconds();
                        features.put(exit.feature("walk")); description += " → Пешком " + NativeOfflineRoads.duration(exit.seconds());
                    }
                    results.add(LabRouter.route(NativeOfflineRoads.title(seconds, metres),
                        description + "\nОфлайн · ожидание неизвестно · © OpenStreetMap", features));
                    used.add(key);
                } catch (InterruptedIOException cancelled) { throw cancelled; }
                catch (IOException unavailable) { check(); }
            }
            return results;
        } catch (JSONException invalid) { throw new IOException("Не удалось прочитать схему метро", invalid); }
    }

    List<Connection> connections(Point endpoint, boolean first) throws IOException, JSONException {
        ensure();
        List<Connection> links = new ArrayList<>();
        for (Endpoint option : nearby(endpoint, first)) {
            Station outer = option.station;
            for (Station inner : lines.get(outer.line)) {
                if (inner.closed || inner.id.equals(outer.id)) continue;
                for (Door door : inner.doors) {
                    if (door.kind.equals(first ? "entrance" : "exit")) continue;
                    Station a = first ? outer : inner, b = first ? inner : outer;
                    links.add(new Connection(a, b, first ? option.door : door, first ? door : option.door,
                        Math.abs(a.offset - b.offset) / 10 + option.distance / 1.32));
                }
            }
        }
        return links;
    }
}
