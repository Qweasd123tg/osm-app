package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import app.sloi.map.LabRouter.Point;
import app.sloi.map.NativeOfflineTransit.Candidate;
import app.sloi.map.NativeOfflineTransit.Platform;

import static app.sloi.map.NativeOfflineRoads.distance;

/** Searches one transfer using the existing compact catalogues. Only connected, walk-verified transfers are emitted. */
final class NativeOfflineConnections {
    private static final double ACCESS = 800, CHANGE = 160;
    private static final int MAX_WALKS = 40, MAX_PAIRS = 180;
    private final NativeOfflineTransit ground;
    private final NativeOfflineMetro metro;
    private final OfflineRouteStore roads;

    private record Link(String service, String startId, String endId, Point board, Point exit,
                        double score, Candidate bus, NativeOfflineMetro.Connection train) {
        boolean rail() { return train != null; }
        boolean platform(boolean atStart) { return rail() && (atStart ? train.board().id() : train.exit().id()).startsWith("platform:"); }
    }
    private record Change(Link first, Link second, double score) {}
    private record Cell(int x, int y) {}
    private record WalkKey(Point start, Point end, boolean transfer, boolean door) {}
    private record Leg(JSONArray features, double seconds, double distance, String description) {}

    NativeOfflineConnections(NativeOfflineTransit ground, NativeOfflineMetro metro, OfflineRouteStore roads) {
        this.ground = ground; this.metro = metro; this.roads = roads;
    }

    private static void check() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Построение отменено");
    }

    private static Cell cell(Point point, double scale) {
        return new Cell((int) Math.floor(point.lon() * scale / CHANGE),
            (int) Math.floor(point.lat() * 111195 / CHANGE));
    }

    List<LabRouter.Route> plan(Point from, Point to) throws IOException {
        String version = ground.version();
        if (version.isEmpty()) return Collections.emptyList();
        JSONObject graph = roads.record();
        String graphVersion = graph == null ? "" : graph.optString("version");
        try {
            JSONObject index = ground.index(version);
            List<Link> first = surface(index, from, true), second = surface(index, to, false);
            addMetro(first, metro.connections(from, true));
            addMetro(second, metro.connections(to, false));
            List<Change> candidates = join(first, second, from.lat());
            Map<WalkKey, NativeOfflineRoads.Leg> walks = new HashMap<>();
            Set<WalkKey> blocked = new HashSet<>();
            Map<String, JSONObject> details = new HashMap<>();
            Set<String> accepted = new HashSet<>();
            List<LabRouter.Route> result = new ArrayList<>();
            for (Change change : candidates) {
                check();
                if (result.size() >= 8) break;
                Link a = change.first, b = change.second;
                String key = a.service + ":" + b.service;
                if (accepted.contains(key)) continue;
                if (a.startId.equals(b.endId)) continue;
                try {
                    NativeOfflineRoads.Leg access = walk(from, a.board, false, a.rail(), a.platform(true), walks, blocked);
                    NativeOfflineRoads.Leg exit = walk(b.exit, to, false, b.rail(), b.platform(false), walks, blocked);
                    NativeOfflineRoads.Leg transfer = a.endId.equals(b.startId) ? null
                        : walk(a.exit, b.board, true, a.rail() || b.rail(), false, walks, blocked);
                    Leg rideA = ride(a, version, details), rideB = ride(b, version, details);
                    if (rideA == null || rideB == null) continue;
                    JSONArray features = new JSONArray();
                    double metres = rideA.distance + rideB.distance, seconds = rideA.seconds + rideB.seconds;
                    List<String> labels = new ArrayList<>();
                    if (access != null) {
                        metres += access.distance(); seconds += access.seconds(); features.put(access.feature("walk"));
                        labels.add("Пешком " + NativeOfflineRoads.duration(access.seconds()));
                    }
                    append(features, rideA.features);
                    labels.add(rideA.description);
                    if (transfer != null) {
                        metres += transfer.distance(); seconds += transfer.seconds(); features.put(transfer.feature("walk"));
                        labels.add("Переход " + NativeOfflineRoads.duration(transfer.seconds()));
                    } else labels.add("Пересадка");
                    append(features, rideB.features);
                    labels.add(rideB.description);
                    if (exit != null) {
                        metres += exit.distance(); seconds += exit.seconds(); features.put(exit.feature("walk"));
                        labels.add("Пешком " + NativeOfflineRoads.duration(exit.seconds()));
                    }
                    if (vertices(features) > 80_000) continue;
                    result.add(LabRouter.route(NativeOfflineRoads.title(seconds, metres),
                        String.join(" → ", labels) + "\nПо сохранённой схеме · ожидание и отправление неизвестны", features));
                    accepted.add(key);
                } catch (InterruptedIOException cancelled) { throw cancelled; }
                catch (IOException | JSONException unavailable) { check(); }
            }
            JSONObject latest = roads.record();
            if (!version.equals(ground.version()) || !graphVersion.equals(latest == null ? "" : latest.optString("version")))
                throw new IOException("Пакет изменился. Постройте маршрут ещё раз");
            return result;
        } catch (JSONException invalid) { throw new IOException("Не удалось прочитать пересадки", invalid); }
    }

    private static List<Link> surface(JSONObject index, Point origin, boolean first) throws IOException, JSONException {
        JSONObject stops = index.getJSONObject("stops");
        JSONArray routes = index.getJSONArray("routes");
        Map<String, Platform> cache = new HashMap<>();
        List<Link> links = new ArrayList<>();
        for (int i = 0; i < routes.length(); i++) {
            check();
            JSONObject route = routes.getJSONObject(i);
            String id = route.getString("id"), type = route.getString("type"), number = route.getString("number");
            if (!id.matches("[1-9][0-9]{0,14}") || !("bus".equals(type) || "tram".equals(type) || "trolley".equals(type))) continue;
            JSONArray directions = route.getJSONArray("directions");
            for (int j = 0; j < directions.length(); j++) {
                JSONObject direction = directions.getJSONObject(j);
                JSONArray sequence = direction.getJSONArray("stops");
                List<Platform> path = new ArrayList<>();
                List<Integer> near = new ArrayList<>();
                for (int k = 0; k < sequence.length(); k++) {
                    if ((k & 255) == 0) check();
                    String key = sequence.getString(k);
                    Platform p = cache.get(key);
                    if (p == null) {
                        JSONArray row = stops.getJSONArray(key);
                        p = new Platform(key, row.getString(0), new Point(row.getDouble(1), row.getDouble(2)));
                        if (!LabRouter.coordinate(p.point())) throw new IOException("Некорректная платформа");
                        cache.put(key, p);
                    }
                    if (distance(origin, p.point()) <= ACCESS && (first ? NativeOfflineTransit.board(p.name()) : NativeOfflineTransit.exit(p.name())))
                        near.add(k);
                    path.add(p);
                }
                if (near.isEmpty()) continue;
                near.sort(Comparator.comparingDouble(k -> distance(path.get(k).point(), origin)));
                double[] metres = new double[path.size()];
                for (int k = 1; k < path.size(); k++) metres[k] = metres[k - 1] + distance(path.get(k - 1).point(), path.get(k).point());
                JSONArray times = direction.optJSONArray("seconds");
                boolean timed = times != null && times.length() == path.size();
                for (int k = 0; timed && k < times.length(); k++) {
                    double value = times.optDouble(k, -1);
                    timed = value >= 0 && Double.isFinite(value) && (k == 0 || value >= times.optDouble(k - 1));
                }
                for (int k = 0; k < path.size(); k++) {
                    Platform change = path.get(k);
                    if (first ? !NativeOfflineTransit.exit(change.name()) : !NativeOfflineTransit.board(change.name())) continue;
                    int substitutes = 0;
                    for (int close : near) {
                        int a = first ? close : k, b = first ? k : close;
                        if (a >= b || path.get(a).id().equals(path.get(b).id())) continue;
                        Platform board = path.get(a), exit = path.get(b);
                        double seconds = timed ? times.getDouble(b) - times.getDouble(a) : 0;
                        double score = (seconds > 0 ? seconds : (metres[b] - metres[a]) / 5)
                            + distance(origin, first ? board.point() : exit.point()) / 1.32;
                        Candidate candidate = new Candidate(id, type, number, direction.getInt("id"), path, a, b, seconds, score);
                        links.add(new Link(id, "surface:" + board.id(), "surface:" + exit.id(),
                            board.point(), exit.point(), score, candidate, null));
                        // Two nearby platforms per connection, in case the first approach is blocked.
                        if (++substitutes == 2) break;
                    }
                }
            }
        }
        return links;
    }

    private static void addMetro(List<Link> destination, List<NativeOfflineMetro.Connection> connections) {
        for (NativeOfflineMetro.Connection link : connections) {
            destination.add(new Link("metro-" + link.start().line(), "rail:" + link.board().id(), "rail:" + link.exit().id(),
                link.board().point(), link.exit().point(), link.score(), null, link));
        }
    }

    private static List<Change> join(List<Link> first, List<Link> second, double lat) throws IOException {
        double scale = 111195 * Math.cos(Math.toRadians(lat));
        Map<Cell, List<Link>> grid = new HashMap<>();
        for (Link link : second) grid.computeIfAbsent(cell(link.board, scale), ignored -> new ArrayList<>()).add(link);
        PriorityQueue<Change> best = new PriorityQueue<>(Comparator.comparingDouble(Change::score).reversed());
        for (Link a : first) {
            check();
            Cell p = cell(a.exit, scale);
            for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
                List<Link> neighbors = grid.get(new Cell(p.x + x, p.y + y));
                if (neighbors == null) continue;
                for (Link b : neighbors) {
                    // Indoor metro changes use the explicit interchange catalogue.
                    if (a.service.equals(b.service) || a.rail() && b.rail()) continue;
                    double walk = distance(a.exit, b.board);
                    if (walk > CHANGE) continue;
                    double score = a.score + b.score + walk / 1.32;
                    if (best.size() >= MAX_PAIRS && score >= best.peek().score) continue;
                    if (best.size() >= MAX_PAIRS) best.remove();
                    best.add(new Change(a, b, score));
                }
            }
        }
        List<Change> result = new ArrayList<>(best);
        result.sort(Comparator.comparingDouble(Change::score));
        return result;
    }

    private NativeOfflineRoads.Leg walk(Point a, Point b, boolean transfer, boolean door, boolean platform,
            Map<WalkKey, NativeOfflineRoads.Leg> cached, Set<WalkKey> blocked) throws IOException, JSONException {
        if (!transfer && (!door || platform) && distance(a, b) <= (platform ? 25 : 18)) return null;
        if (distance(a, b) < .1) return null;
        WalkKey key = new WalkKey(a, b, transfer, door);
        if (cached.containsKey(key)) return cached.get(key);
        if (blocked.contains(key) || cached.size() + blocked.size() >= MAX_WALKS) throw new IOException("Подход не найден");
        try {
            NativeOfflineRoads.Leg leg = NativeOfflineRoads.walk(roads, a, b);
            double gap = door ? 30 : 50;
            if (leg.distance() > (transfer ? 350 : 1200) || leg.startGap() > gap || leg.endGap() > gap
                || distance(a, NativeOfflineRoads.point(leg.coordinates().getJSONArray(0))) > gap
                || distance(b, NativeOfflineRoads.point(leg.coordinates().getJSONArray(leg.coordinates().length() - 1))) > gap)
                throw new IOException("Подход не найден");
            cached.put(key, leg);
            return leg;
        } catch (IOException | JSONException error) { blocked.add(key); throw error; }
    }

    private Leg ride(Link link, String version, Map<String, JSONObject> details) throws IOException, JSONException {
        if (link.train != null) {
            NativeOfflineMetro.Ride rail = metro.ride(link.train.start(), link.train.end());
            return rail == null ? null : new Leg(new JSONArray().put(rail.feature()), rail.seconds(), rail.distance(),
                "Метро " + rail.start().line() + " · " + NativeOfflineRoads.duration(rail.seconds()));
        }
        JSONObject file = details.get(link.service);
        if (file == null) {
            file = ground.read(version, link.service + ".json", 2 * 1024 * 1024);
            if (details.size() >= 8) details.clear();
            details.put(link.service, file);
        }
        LabRouter.Route route = NativeOfflineTransit.journey(link.bus, file, null, null);
        if (route == null) return null;
        JSONArray features = new JSONObject(route.geoJson()).getJSONArray("features");
        double metres = 0;
        for (int i = 0; i < features.length(); i++) {
            JSONArray points = features.getJSONObject(i).getJSONObject("geometry").getJSONArray("coordinates");
            for (int j = 1; j < points.length(); j++) metres += distance(NativeOfflineRoads.point(points.getJSONArray(j - 1)),
                NativeOfflineRoads.point(points.getJSONArray(j)));
        }
        return new Leg(features, NativeOfflineTransit.seconds(route), metres, route.description().split("\n", 2)[0]);
    }

    private static int vertices(JSONArray features) throws JSONException {
        int n = 0;
        for (int i = 0; i < features.length(); i++)
            n += features.getJSONObject(i).getJSONObject("geometry").getJSONArray("coordinates").length();
        return n;
    }

    private static void append(JSONArray result, JSONArray features) throws JSONException {
        for (int i = 0; i < features.length(); i++) result.put(features.getJSONObject(i));
    }
}
