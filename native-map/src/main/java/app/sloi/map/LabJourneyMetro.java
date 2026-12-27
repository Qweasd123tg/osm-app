package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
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

/** Uses the exact OSM rail topology in the same metro snapshot as the web app. */
final class LabJourneyMetro {
    record Detail(List<Point> points, String color) {}
    private record Edge(Point a, Point b, double length) {}
    private record Projection(Point point, double fraction, double offset) {}
    private record Snap(Edge edge, Projection projection) {}
    private record State(Point point, double length, double cost, Snap start, State previous) {}
    private record Match(Snap start, Snap end, double length, double cost, State state) {}
    private static final double LATITUDE_METRES = 111195;
    private static final double MAX_STATION_OFFSET = 110;
    private final List<Line> lines = new ArrayList<>();

    LabJourneyMetro(JSONObject data) throws JSONException, IOException {
        JSONArray catalogue = data.getJSONArray("lines");
        for (int i = 0; i < catalogue.length(); i++) lines.add(new Line(catalogue.getJSONObject(i)));
    }

    private static final class Line {
        final String id;
        final String color;
        final List<Point> stations = new ArrayList<>();
        final List<Edge> edges = new ArrayList<>();
        final Map<Point, Map<Point, Double>> neighbors = new HashMap<>();
        final double longitudeMetres;

        Line(JSONObject json) throws JSONException, IOException {
            id = json.getString("id");
            color = json.getString("color");
            if (!color.matches("#[0-9a-fA-F]{6}")) throw new IOException("Некорректный цвет метро");
            JSONArray ordered = json.getJSONArray("stations");
            for (int i = 0; i < ordered.length(); i++) {
                JSONArray point = ordered.getJSONObject(i).getJSONArray("coordinates");
                stations.add(new Point(point.getDouble(0), point.getDouble(1)));
            }
            if (stations.size() < 2) throw new IOException("Некорректный список станций");
            longitudeMetres = LATITUDE_METRES * Math.cos(Math.toRadians(stations.get(0).lat()));

            JSONArray parts = json.getJSONObject("geometry").getJSONArray("coordinates");
            List<List<Point>> paths = new ArrayList<>();
            Set<Point> openTrack = new HashSet<>();
            for (int i = 0; i < parts.length(); i++) {
                List<Point> path = LabRouter.points(parts.getJSONArray(i), false);
                paths.add(path);
                if (!closed(path)) openTrack.addAll(path);
            }
            for (List<Point> path : paths) {
                // Skip isolated station footprint rings, following the existing web implementation.
                if (!openTrack.isEmpty() && closed(path) && Collections.disjoint(path, openTrack)) continue;
                for (int i = 1; i < path.size(); i++) {
                    Point a = path.get(i - 1), b = path.get(i);
                    if (a.equals(b)) continue;
                    Map<Point, Double> adjacent = neighbors.computeIfAbsent(a, ignored -> new HashMap<>());
                    if (adjacent.containsKey(b)) continue;
                    double distance = metres(a, b);
                    adjacent.put(b, distance);
                    neighbors.computeIfAbsent(b, ignored -> new HashMap<>()).put(a, distance);
                    edges.add(new Edge(a, b, distance));
                }
            }
        }

        private static boolean closed(List<Point> path) { return path.get(0).equals(path.get(path.size() - 1)); }

        double metres(Point a, Point b) {
            return Math.hypot((a.lon() - b.lon()) * longitudeMetres, (a.lat() - b.lat()) * LATITUDE_METRES);
        }

        Projection project(Point p, Point a, Point b) {
            double dx = (b.lon() - a.lon()) * longitudeMetres, dy = (b.lat() - a.lat()) * LATITUDE_METRES;
            double dot = (p.lon() - a.lon()) * longitudeMetres * dx + (p.lat() - a.lat()) * LATITUDE_METRES * dy;
            double f = dx == 0 && dy == 0 ? 0 : Math.max(0, Math.min(1, dot / (dx * dx + dy * dy)));
            Point point = f == 0 ? a : f == 1 ? b
                : new Point(a.lon() + (b.lon() - a.lon()) * f, a.lat() + (b.lat() - a.lat()) * f);
            return new Projection(point, f, metres(p, point));
        }

        List<Snap> snaps(Point point) {
            List<Snap> candidates = new ArrayList<>();
            for (Edge edge : edges) {
                Projection snap = project(point, edge.a, edge.b);
                if (snap.offset <= MAX_STATION_OFFSET) candidates.add(new Snap(edge, snap));
            }
            candidates.sort(Comparator.comparingDouble(s -> s.projection.offset));
            return candidates.subList(0, Math.min(candidates.size(), 8));
        }

        List<Point> stationRun(List<Point> anchors) {
            int first = -1, previous = -1, direction = 0;
            for (Point anchor : anchors) {
                int station = -1;
                double nearest = 200;
                for (int j = 0; j < stations.size(); j++) {
                    double distance = metres(anchor, stations.get(j));
                    if (distance < nearest) {
                        station = j;
                        nearest = distance;
                    }
                }
                if (station < 0) return null;
                if (first < 0) first = station;
                if (previous >= 0 && previous != station) {
                    int nextDirection = Integer.compare(station, previous);
                    if (direction != 0 && nextDirection != direction) return null;
                    direction = nextDirection;
                }
                previous = station;
            }
            if (first == previous) return null;
            List<Point> run = new ArrayList<>(stations.subList(Math.min(first, previous), Math.max(first, previous) + 1));
            if (direction < 0) Collections.reverse(run);
            return run;
        }

        boolean followsChords(List<Point> path, List<Point> anchors) {
            int segment = 1;
            double progress = 0;
            for (Point point : path) {
                while (segment < anchors.size()) {
                    Point a = anchors.get(segment - 1), b = anchors.get(segment);
                    Projection projection = project(point, a, b);
                    double along = projection.fraction * metres(a, b);
                    if (projection.offset <= 8 && along >= progress - 8) {
                        progress = Math.max(progress, along);
                        break;
                    }
                    segment++;
                    progress = 0;
                }
                if (segment >= anchors.size()) return false;
            }
            return true;
        }

        boolean matchesStops(List<Point> path, List<Point> stops) {
            double previousOrder = -1;
            for (Point stop : stops) {
                double offset = Double.POSITIVE_INFINITY, order = -1;
                for (int i = 1; i < path.size(); i++) {
                    Projection projection = project(stop, path.get(i - 1), path.get(i));
                    if (projection.offset < offset) {
                        offset = projection.offset;
                        order = i - 1 + projection.fraction;
                    }
                }
                if (offset > MAX_STATION_OFFSET || order <= previousOrder) return false;
                previousOrder = order;
            }
            return true;
        }

        Match shortest(List<Snap> starts, List<Snap> ends, double maxLength) {
            Map<Point, State> best = new HashMap<>();
            PriorityQueue<State> pending = new PriorityQueue<>(Comparator.comparingDouble(State::cost));
            for (Snap start : starts) {
                Edge edge = start.edge;
                double length = edge.length * start.projection.fraction;
                relax(best, pending, edge.a, length, start, null, maxLength);
                relax(best, pending, edge.b, edge.length - length, start, null, maxLength);
            }
            while (!pending.isEmpty()) {
                State state = pending.remove();
                if (best.get(state.point) != state) continue;
                for (Map.Entry<Point, Double> adjacent : neighbors.get(state.point).entrySet()) {
                    relax(best, pending, adjacent.getKey(), state.length + adjacent.getValue(), state.start,
                        state, maxLength);
                }
            }
            Match selected = null;
            for (Snap end : ends) {
                Edge edge = end.edge;
                double length = edge.length * end.projection.fraction;
                State a = best.get(edge.a), b = best.get(edge.b);
                if (a != null) selected = consider(selected, a.start, end, a.length + length, a, maxLength);
                if (b != null) selected = consider(selected, b.start, end, b.length + edge.length - length, b, maxLength);
                for (Snap start : starts) {
                    if (start.edge == edge) {
                        selected = consider(selected, start, end, edge.length *
                            Math.abs(start.projection.fraction - end.projection.fraction), null, maxLength);
                    }
                }
            }
            return selected;
        }
    }

    private static void relax(Map<Point, State> best, PriorityQueue<State> pending, Point point,
            double length, Snap start, State previous, double maxLength) {
        double cost = length + 2 * start.projection.offset;
        State old = best.get(point);
        if (length > maxLength || (old != null && old.cost <= cost)) return;
        State state = new State(point, length, cost, start, previous);
        best.put(point, state);
        pending.add(state);
    }

    private static Match consider(Match current, Snap start, Snap end, double length, State state, double maxLength) {
        double cost = length + 2 * (start.projection.offset + end.projection.offset);
        if (length <= maxLength && (current == null || cost < current.cost)) {
            return new Match(start, end, length, cost, state);
        }
        return current;
    }

    Detail detail(String routeNumber, String routeId, List<Point> original, JSONArray stops, double distance)
            throws JSONException {
        if (distance <= 0 || original.size() < 2 || stops != null && stops.length() > 32) return null;
        List<Point> anchors = new ArrayList<>();
        List<Point> waypoints = new ArrayList<>();
        Point first = original.get(0), last = original.get(original.size() - 1);
        append(anchors, first);
        if (stops != null) {
            for (int i = 0; i < stops.length(); i++) {
                JSONObject stop = stops.optJSONObject(i);
                if (stop == null) continue;
                Point point = new Point(stop.optDouble("stopLongitude", Double.NaN),
                    stop.optDouble("stopLatitude", Double.NaN));
                if (LabRouter.coordinate(point)) {
                    append(anchors, point);
                    append(waypoints, point);
                }
            }
        }
        append(anchors, last);
        if (anchors.size() < 2) return null;

        String requested = null;
        for (Line line : lines) {
            if (line.id.equals(routeNumber)) { requested = routeNumber; break; }
            if (line.id.equals(routeId)) requested = routeId;
        }
        Line line = null;
        List<Point> stations = null;
        for (Line candidate : lines) {
            if (requested != null && !candidate.id.equals(requested)) continue;
            List<Point> ordered = candidate.stationRun(anchors);
            if (ordered == null) continue;
            if (line != null) return null; // Ambiguous line at an interchange.
            line = candidate;
            stations = ordered;
        }
        if (line == null) return null;
        List<Point> endpointChord = new ArrayList<>();
        endpointChord.add(first);
        endpointChord.add(last);
        // A detailed curved provider path is already the better geometry.
        if (!line.followsChords(original, anchors) && !line.followsChords(original, endpointChord)) {
            return new Detail(original, line.color);
        }
        Match match = line.shortest(line.snaps(first), line.snaps(last), distance * 1.5 + MAX_STATION_OFFSET);
        if (match == null || match.length < distance * .75 - MAX_STATION_OFFSET) {
            return new Detail(original, line.color);
        }
        List<Point> path = new ArrayList<>();
        append(path, match.end.projection.point);
        for (State state = match.state; state != null; state = state.previous) append(path, state.point);
        append(path, match.start.projection.point);
        Collections.reverse(path);
        if (path.size() < 2 || !line.matchesStops(path, stations) || (waypoints.size() > 1 && !line.matchesStops(path, waypoints))) {
            return new Detail(original, line.color);
        }
        List<Point> precise = new ArrayList<>();
        append(precise, first);
        for (Point point : path) append(precise, point);
        append(precise, last);
        return new Detail(precise, line.color);
    }

    private static void append(List<Point> points, Point point) {
        if (points.isEmpty() || !points.get(points.size() - 1).equals(point)) points.add(point);
    }
}
