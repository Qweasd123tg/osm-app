package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import app.sloi.map.LabRouter.Point;

import static app.sloi.map.NativeOfflineRoads.distance;

/** Direct local transit journeys from the revisioned GTFS index. Walk legs are verified against the street graph. */
final class NativeOfflineTransit {
    private static final double ACCESS = 800, PLATFORM = 18;
    private static final int MAX_ALTERNATIVES = 8, MAX_CANDIDATES = 160, MAX_WALKS = 24;
    private final TransitPackStore transit;
    private final OfflineRouteStore roads;

    record Platform(String id, String name, Point point) {}
    record Candidate(String id, String type, String number, int direction, List<Platform> path,
            int start, int end, double seconds, double score) {}

    NativeOfflineTransit(TransitPackStore transit, OfflineRouteStore roads) {
        this.transit = transit;
        this.roads = roads;
    }

    private static void check() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Построение отменено");
    }

    String version() {
        JSONObject record = transit.record();
        return record == null ? "" : record.optString("version");
    }

    JSONObject index(String version) throws IOException, JSONException {
        return read(version, "index.json", 4 * 1024 * 1024);
    }

    JSONObject read(String version, String name, int limit) throws IOException, JSONException {
        if (version.isEmpty() || !version.equals(version())) throw new IOException("Пакет транспорта изменился");
        try (InputStream stream = transit.open(version + "/" + name)) {
            if (stream == null) throw new IOException("Не удалось прочитать пакет транспорта");
            return new JSONObject(new String(NativeOffline.read(stream, limit), StandardCharsets.UTF_8));
        }
    }

    List<LabRouter.Route> plan(double lonA, double latA, double lonB, double latB) throws IOException {
        String version = version();
        if (version.isEmpty()) throw new IOException("Скачайте пакет транспорта Санкт-Петербурга");
        Point from = new Point(lonA, latA), to = new Point(lonB, latB);
        if (!LabRouter.coordinate(from) || !LabRouter.coordinate(to)) throw new IOException("Точки вне карты");
        JSONObject graph = roads.record();
        String graphVersion = graph == null ? "" : graph.optString("version");
        try {
            List<Candidate> candidates = candidates(index(version), from, to);
            Map<String, NativeOfflineRoads.Leg> approaches = new HashMap<>();
            Set<String> blocked = new HashSet<>(), selected = new HashSet<>();
            List<LabRouter.Route> routes = new ArrayList<>();
            String cachedId = null;
            JSONObject cached = null;
            int attempts = 0;
            for (Candidate candidate : candidates) {
                check();
                if (++attempts > MAX_CANDIDATES || routes.size() >= MAX_ALTERNATIVES) break;
                String service = candidate.id;
                if (selected.contains(service)) continue;
                try {
                    Platform start = candidate.path.get(candidate.start), end = candidate.path.get(candidate.end);
                    NativeOfflineRoads.Leg initial = approach(from, start.point, approaches, blocked);
                    NativeOfflineRoads.Leg finalLeg = approach(end.point, to, approaches, blocked);
                    if (!service.equals(cachedId)) { cached = read(version, service + ".json", 2 * 1024 * 1024); cachedId = service; }
                    LabRouter.Route route = journey(candidate, cached, initial, finalLeg);
                    if (route != null) { selected.add(service); routes.add(route); }
                } catch (InterruptedIOException cancelled) { throw cancelled; }
                catch (IOException | JSONException noJourney) {
                    check();
                    if (!version.equals(version())) throw new IOException("Пакет транспорта изменился");
                }
            }
            JSONObject after = roads.record();
            if (!version.equals(version()) || !graphVersion.equals(after == null ? "" : after.optString("version")))
                throw new IOException("Пакет изменился. Постройте маршрут ещё раз");
            if (routes.isEmpty()) throw new IOException(graphVersion.isEmpty()
                ? "Для подхода к остановкам скачайте пакет города"
                : "Прямой маршрут в сохранённом каталоге не найден");
            routes.sort(Comparator.comparingDouble(NativeOfflineTransit::seconds));
            return routes;
        } catch (JSONException invalid) { throw new IOException("Не удалось прочитать сохранённый каталог транспорта", invalid); }
    }

    static double seconds(LabRouter.Route route) {
        double result = 0;
        for (LabTimeline.Segment s : route.timeline()) result += s.seconds();
        return result;
    }

    static List<Candidate> candidates(JSONObject index, Point from, Point to) throws IOException, JSONException {
        JSONObject stops = index.getJSONObject("stops");
        JSONArray routes = index.getJSONArray("routes");
        Map<String, Platform> platformCache = new HashMap<>();
        List<Candidate> answer = new ArrayList<>();
        for (int i = 0; i < routes.length(); i++) {
            check();
            JSONObject route = routes.getJSONObject(i);
            String id = route.getString("id"), type = route.getString("type"), number = route.getString("number");
            if (!id.matches("[1-9][0-9]{0,14}") || !("bus".equals(type) || "tram".equals(type) || "trolley".equals(type)))
                continue;
            JSONArray directions = route.getJSONArray("directions");
            for (int j = 0; j < directions.length(); j++) {
                JSONObject direction = directions.getJSONObject(j);
                JSONArray sequence = direction.getJSONArray("stops");
                List<Platform> path = new ArrayList<>();
                List<Integer> starts = new ArrayList<>(), ends = new ArrayList<>();
                for (int k = 0; k < sequence.length(); k++) {
                    if ((k & 255) == 0) check();
                    String key = sequence.getString(k);
                    Platform p = platformCache.get(key);
                    if (p == null) {
                        JSONArray row = stops.getJSONArray(key);
                        p = new Platform(key, row.getString(0), new Point(row.getDouble(1), row.getDouble(2)));
                        if (!LabRouter.coordinate(p.point)) throw new IOException("Некорректная платформа");
                        platformCache.put(key, p);
                    }
                    if (k + 1 < sequence.length() && board(p.name) && distance(from, p.point) <= ACCESS) starts.add(k);
                    if (k > 0 && exit(p.name) && distance(to, p.point) <= ACCESS) ends.add(k);
                    path.add(p);
                }
                if (starts.isEmpty() || ends.isEmpty()) continue;
                starts.sort(Comparator.comparingDouble(k -> distance(path.get(k).point, from)));
                ends.sort(Comparator.comparingDouble(k -> distance(path.get(k).point, to)));
                JSONArray times = direction.optJSONArray("seconds");
                boolean clock = times != null && times.length() == path.size();
                for (int k = 0; clock && k < times.length(); k++) {
                    double seconds = times.optDouble(k, -1);
                    if (!(seconds >= 0 && Double.isFinite(seconds)) || k > 0 && seconds < times.optDouble(k - 1)) clock = false;
                }
                for (int start : starts.subList(0, Math.min(4, starts.size())))
                    for (int end : ends.subList(0, Math.min(4, ends.size()))) {
                        if (start >= end || path.get(start).id.equals(path.get(end).id)) continue;
                        double travel = clock ? times.getDouble(end) - times.getDouble(start) : 0;
                        double estimate = travel;
                        if (estimate <= 0) for (int k = start + 1; k <= end; k++)
                            estimate += distance(path.get(k - 1).point, path.get(k).point) / 5;
                        double walk = distance(from, path.get(start).point) + distance(to, path.get(end).point);
                        answer.add(new Candidate(id, type, number, direction.getInt("id"), path,
                            start, end, travel, estimate + walk / 1.32));
                    }
            }
        }
        answer.sort(Comparator.comparingDouble(Candidate::score));
        return answer;
    }

    static boolean board(String name) { return allowed(name, "посадки", "высадка"); }
    static boolean exit(String name) { return allowed(name, "высадки", "посадка"); }

    private static boolean allowed(String name, String absent, String forbidden) {
        String text = name.toLowerCase(Locale.ROOT);
        if (text.matches(".*(?:посадки[\\sи/–—-]+высадки|высадки[\\sи/–—-]+посадки)\\s+нет.*")
            || text.matches(".*(?:" + absent + "\\s+нет|только " + forbidden + ").*")) return false;
        return text.matches(".*(?:высадка\\s*[-–/]\\s*посадка|посадка\\s*[-–/]\\s*высадка).*")
            || !text.matches(".*[\\s,(]" + forbidden + "\\)?\\s*$");
    }

    private NativeOfflineRoads.Leg approach(Point from, Point to, Map<String, NativeOfflineRoads.Leg> cache,
            Set<String> blocked) throws IOException {
        if (distance(from, to) <= PLATFORM) return null;
        String key = from + ":" + to;
        if (blocked.contains(key) || (cache.size() + blocked.size() >= MAX_WALKS && !cache.containsKey(key)))
            throw new IOException("Подход не найден");
        if (cache.containsKey(key)) return cache.get(key);
        try {
            NativeOfflineRoads.Leg walk = NativeOfflineRoads.walk(roads, from, to);
            if (walk.distance() > 1200 || walk.startGap() > 50 || walk.endGap() > 50
                || distance(from, NativeOfflineRoads.point(walk.coordinates().getJSONArray(0))) > 50
                || distance(to, NativeOfflineRoads.point(walk.coordinates().getJSONArray(walk.coordinates().length() - 1))) > 50)
                throw new IOException("Подход к остановке не найден");
            cache.put(key, walk);
            return walk;
        } catch (JSONException invalid) {
            blocked.add(key);
            throw new IOException("Неверный подход к остановке", invalid);
        } catch (IOException unavailable) {
            blocked.add(key);
            throw unavailable;
        }
    }

    static LabRouter.Route journey(Candidate candidate, JSONObject file, NativeOfflineRoads.Leg access,
            NativeOfflineRoads.Leg exit) throws IOException, JSONException {
        if (!candidate.id.equals(file.optString("RouteId")) || !candidate.type.equals(file.optString("TransportType"))
            || !candidate.number.equals(file.optString("Number"))) return null;
        JSONArray directions = file.getJSONArray("Directions"), items = null;
        for (int i = 0; i < directions.length(); i++) {
            JSONObject direction = directions.getJSONObject(i);
            if (direction.getInt("Direction") == candidate.direction) { items = direction.getJSONArray("Items"); break; }
        }
        if (items == null || items.length() != candidate.path.size() - 1) return null;
        List<Point> geometry = new ArrayList<>();
        List<Point> platforms = new ArrayList<>();
        for (int i = candidate.start; i < candidate.end; i++) {
            check();
            Platform a = candidate.path.get(i), b = candidate.path.get(i + 1);
            JSONObject item = items.getJSONObject(i);
            if (item.getInt("Order") != i + 1 || !a.id.equals(item.optString("StartStopId"))
                || !b.id.equals(item.optString("FinishStopId"))) return null;
            String[] path = item.getString("Shape").split(",", -1);
            if (path.length < 2) return null;
            for (int j = 0; j < path.length; j++) {
                String[] values = path[j].trim().split("\\s+");
                if (values.length != 2 || geometry.size() >= 80_000) return null;
                Point p;
                try { p = new Point(Double.parseDouble(values[0]), Double.parseDouble(values[1])); }
                catch (NumberFormatException invalid) { return null; }
                if (!LabRouter.coordinate(p)) return null;
                Point last = geometry.isEmpty() ? null : geometry.get(geometry.size() - 1);
                if (j == 0 && (distance(p, a.point) > 50 || last != null && distance(p, last) > 50)) return null;
                if (!p.equals(last)) geometry.add(p);
            }
            if (geometry.isEmpty() || distance(geometry.get(geometry.size() - 1), b.point) > 50) return null;
            if (i > candidate.start) platforms.add(a.point);
        }
        geometry = LabStopSpurs.clean(geometry, platforms);
        JSONArray coordinates = new JSONArray();
        double metres = 0;
        Point previous = null;
        for (Point point : geometry) {
            if (previous != null) metres += distance(previous, point);
            coordinates.put(new JSONArray().put(point.lon()).put(point.lat()));
            previous = point;
        }
        if (!(metres > 0) || coordinates.length() < 2) return null;
        double seconds = candidate.seconds > 0 ? candidate.seconds : metres / 5;
        JSONArray parts = new JSONArray();
        String description = "";
        if (access != null) {
            metres += access.distance(); seconds += access.seconds();
            parts.put(access.feature("walk")); description = "Пешком " + NativeOfflineRoads.duration(access.seconds()) + " → ";
        }
        double rideMetres=metres-(access==null?0:access.distance());
        double rideTime = candidate.seconds > 0 ? candidate.seconds : (seconds - (access == null ? 0 : access.seconds()));
        String color = switch (candidate.type) { case "tram" -> "#eb5736"; case "trolley" -> "#b67f00"; default -> "#1672f0"; };
        JSONObject feature=NativeOfflineRoads.feature(candidate.type,candidate.number,candidate.id,color,rideTime,coordinates);
        JSONArray stops=new JSONArray();
        for(int i=candidate.start;i<=candidate.end;i++){
            Platform platform=candidate.path.get(i);
            stops.put(new LabJourneyDetails.Stop(platform.id,platform.name,platform.point.lon(),platform.point.lat()).json());
        }
        feature.getJSONObject("properties").put("distance",rideMetres).put("stops",stops);
        parts.put(feature);
        description += switch (candidate.type) { case "tram" -> "Трамвай "; case "trolley" -> "Троллейбус "; default -> "Автобус "; };
        description += candidate.number + " · " + NativeOfflineRoads.duration(rideTime);
        if (exit != null) {
            metres += exit.distance(); seconds += exit.seconds();
            parts.put(exit.feature("walk")); description += " → Пешком " + NativeOfflineRoads.duration(exit.seconds());
        }
        description += "\nПо сохранённой схеме · ожидание и отправление неизвестны";
        return LabRouter.route(NativeOfflineRoads.title(seconds, metres), description, parts);
    }
}
