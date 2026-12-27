package app.sloi.map;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/** Snaps both endpoints to a connected, compatible transportation line. */
final class NativeOutdoorRoads {
    private static final double METRES = 111195, LIMIT = 10_000, SNAP = 14;
    static final Set<String> ROADS = new HashSet<>(Arrays.asList("road", "motorway", "trunk", "primary", "secondary",
        "tertiary", "unclassified", "residential", "living_street", "minor", "service", "track", "busway", "bus_guideway", "raceway"));
    static final Set<String> WALKS = new HashSet<>(Arrays.asList("path", "footway", "pedestrian", "steps", "sidewalk",
        "cycleway", "bridleway", "corridor", "crossing"));

    record Point(double lon, double lat) {}
    record Tags(String kind, String type, String subtype, String grade, String name) {
        boolean compatible(Tags other) {
            if (!kind.equals(other.kind) || !grade.equals(other.grade)) return false;
            if (!name.isEmpty() || !other.name.isEmpty()) return name.equals(other.name);
            return type.equals(other.type) && subtype.equals(other.subtype);
        }
    }
    record Part(Tags tags, List<Point> points) {}
    record Hit(Part part, int index, double fraction, Point point, double gap) {}
    record Selection(Hit first, List<Point> points) {}
    private record Node(long x, long y) {}
    private record Edge(Node next, double cost) {}
    private record Span(Point a, Point b) {}
    private record Tip(Point point, Point neighbor) {}
    private record Visit(Node node, double distance) {}

    static Tags describe(String type, String subtype, String grade, String name) {
        String base = type.endsWith("_link") ? type.substring(0, type.length() - 5) : type;
        String kind = WALKS.contains(type) || (ROADS.contains(base) && WALKS.contains(subtype))
            ? "sidewalk" : ROADS.contains(base) ? "road" : null;
        return kind == null ? null : new Tags(kind, type, subtype, grade, name);
    }

    static double distance(Point a, Point b) {
        double dx = wrapped(b.lon - a.lon) * METRES * Math.cos(Math.toRadians((a.lat + b.lat) / 2));
        return Math.hypot(dx, (b.lat - a.lat) * METRES);
    }

    static double length(List<Point> points) {
        double length = 0;
        for (int i = 1; i < points.size(); i++) length += distance(points.get(i - 1), points.get(i));
        return length;
    }

    private static double wrapped(double d) { return d - 360 * Math.floor((d + 180) / 360); }

    private static Point mix(Point a, Point b, double fraction) {
        return new Point(wrapped(a.lon + wrapped(b.lon - a.lon) * fraction), a.lat + (b.lat - a.lat) * fraction);
    }

    private static double fraction(Point p, Point a, Point b) {
        double scale = Math.cos(Math.toRadians(p.lat));
        double dx = wrapped(b.lon - a.lon) * scale, dy = b.lat - a.lat;
        double n = dx * dx + dy * dy;
        return n == 0 ? 0 : Math.max(0, Math.min(1,
            (wrapped(p.lon - a.lon) * scale * dx + (p.lat - a.lat) * dy) / n));
    }

    static Hit nearest(Point touch, List<Part> parts, Tags tags) {
        Hit best = null;
        for (Part part : parts) {
            if (tags != null && !tags.compatible(part.tags)) continue;
            List<Point> points = part.points;
            for (int i = 0; i + 1 < points.size(); i++) {
                Point a = points.get(i), b = points.get(i + 1);
                double t = fraction(touch, a, b);
                if (distance(a, b) < .001) continue;
                Point snapped = mix(a, b, t);
                double gap = distance(touch, snapped);
                if (gap <= SNAP && (best == null || gap < best.gap)) best = new Hit(part, i, t, snapped, gap);
            }
        }
        return best;
    }

    static Selection preview(Point touch, List<Part> parts) {
        Hit hit = nearest(touch, parts, null);
        if (hit == null) return null;
        List<Point> before = fromTouch(hit, -1, 140);
        Collections.reverse(before);
        List<Point> after = fromTouch(hit, 1, 140);
        before.addAll(after.subList(1, after.size()));
        return new Selection(hit, simplify(before));
    }

    private static List<Point> fromTouch(Hit hit, int direction, double remaining) {
        List<Point> result = new ArrayList<>();
        result.add(hit.point);
        List<Point> points = hit.part.points;
        int index = direction < 0 ? hit.index : hit.index + 1;
        while (index >= 0 && index < points.size() && remaining > 0) {
            Point last = result.get(result.size() - 1), next = points.get(index);
            double gap = distance(last, next);
            if (gap > remaining) { result.add(mix(last, next, remaining / gap)); break; }
            if (gap > .001) result.add(next);
            remaining -= gap;
            index += direction;
        }
        return result;
    }

    static Selection refine(Selection current, Point touch, List<Part> parts) {
        Hit start = current.first;
        Hit end = nearest(touch, parts, start.part.tags);
        if (end == null || distance(start.point, end.point) > LIMIT || distance(start.point, end.point) < 1) return null;
        // A more distant compatible parallel roadway must not capture a tap on another line.
        Hit actual = nearest(touch, parts, null);
        if (actual != null && !start.part.tags.compatible(actual.part.tags) && end.gap > actual.gap + 1) return null;
        double scale = METRES * Math.cos(Math.toRadians(start.point.lat));
        Map<Node, List<Edge>> graph = new HashMap<>();
        Map<Node, Point> positions = new HashMap<>();
        Set<Part> compatible = new HashSet<>();
        Map<Node, List<Span>> cells = new HashMap<>();
        List<Tip> tips = new ArrayList<>();
        compatible.add(start.part);
        compatible.add(end.part);
        for (Part part : parts) if (start.part.tags.compatible(part.tags)) compatible.add(part);
        for (Part part : compatible) {
            if (Thread.currentThread().isInterrupted()) return null;
            List<Point> line = part.points;
            tips.add(new Tip(line.get(0), line.get(1)));
            tips.add(new Tip(line.get(line.size()-1), line.get(line.size()-2)));
            for (int i = 1; i < line.size(); i++) {
                Point a = line.get(i - 1), b = line.get(i);
                if (distance(start.point, a) > LIMIT + 500 && distance(start.point, b) > LIMIT + 500) continue;
                connect(graph, positions, start.point, scale, a, b);
                index(cells, start.point, scale, a, b);
            }
        }
        for (Tip tip : tips) {
            if (Thread.currentThread().isInterrupted()) return null;
            Node cell = cell(tip.point, start.point, scale);
            for (long dx = -1; dx <= 1; dx++) for (long dy = -1; dy <= 1; dy++) {
                for (Span span : cells.getOrDefault(new Node(cell.x + dx, cell.y + dy), Collections.emptyList())) {
                    if (span.a.equals(tip.point) || span.b.equals(tip.point)) continue;
                    double t = fraction(tip.point, span.a, span.b);
                    if (t <= 0 || t >= 1) continue;
                    Point snapped = mix(span.a, span.b, t);
                    if (distance(tip.point, snapped) > .4) continue;
                    double orientation = parallel(tip.point, tip.neighbor, span.a, span.b, scale);
                    if (orientation < .98) continue;
                    // Tile clips can place a new endpoint in the middle of an
                    // overlapping copy of the same edge. Join only collinear edges.
                    connect(graph, positions, start.point, scale, tip.point, span.a);
                    connect(graph, positions, start.point, scale, tip.point, span.b);
                }
            }
        }
        Node origin = node(start.point, start.point, scale), destination = node(end.point, start.point, scale);
        if (origin.equals(destination)) return null;
        for (Hit hit : new Hit[]{start, end}) {
            connect(graph, positions, start.point, scale, hit.point, hit.part.points.get(hit.index));
            connect(graph, positions, start.point, scale, hit.point, hit.part.points.get(hit.index + 1));
        }
        if (start.part.equals(end.part) && start.index == end.index)
            connect(graph, positions, start.point, scale, start.point, end.point);
        PriorityQueue<Visit> queue = new PriorityQueue<>(Comparator.comparingDouble(Visit::distance));
        Map<Node, Double> distances = new HashMap<>();
        Map<Node, Node> previous = new HashMap<>();
        distances.put(origin, 0d);
        queue.add(new Visit(origin, 0));
        while (!queue.isEmpty()) {
            if (Thread.currentThread().isInterrupted()) return null;
            Visit visit = queue.remove();
            if (visit.distance > distances.getOrDefault(visit.node, Double.POSITIVE_INFINITY)) continue;
            if (visit.node.equals(destination)) break;
            if (visit.distance > LIMIT) return null;
            for (Edge edge : graph.getOrDefault(visit.node, Collections.emptyList())) {
                double n = visit.distance + edge.cost;
                if (n > LIMIT || n >= distances.getOrDefault(edge.next, Double.POSITIVE_INFINITY)) continue;
                distances.put(edge.next, n);
                previous.put(edge.next, visit.node);
                queue.add(new Visit(edge.next, n));
            }
        }
        if (!previous.containsKey(destination)) return null;
        List<Point> line = new ArrayList<>();
        for (Node currentNode = destination; currentNode != null; currentNode = previous.get(currentNode)) {
            line.add(positions.get(currentNode));
            if (currentNode.equals(origin)) break;
        }
        Collections.reverse(line);
        line.set(0, start.point);
        line.set(line.size() - 1, end.point);
        List<Point> result = simplify(line);
        return result.size() > 1 && result.size() <= 128 ? new Selection(start, result) : null;
    }

    private static Node cell(Point p, Point origin, double scale) {
        return new Node((long) Math.floor(wrapped(p.lon - origin.lon) * scale / 32),
            (long) Math.floor((p.lat - origin.lat) * METRES / 32));
    }

    private static void index(Map<Node, List<Span>> cells, Point origin, double scale, Point a, Point b) {
        double length = distance(a, b);
        if (!Double.isFinite(length) || length > 20_000) return;
        int count = Math.max(1, (int) Math.ceil(length / 16));
        Node previous = null;
        Span span = new Span(a, b);
        for (int i = 0; i <= count; i++) {
            Node key = cell(mix(a, b, i / (double) count), origin, scale);
            if (key.equals(previous)) continue;
            cells.computeIfAbsent(key, ignored -> new ArrayList<>()).add(span);
            previous = key;
        }
    }

    private static double parallel(Point a, Point b, Point c, Point d, double scale) {
        double x = wrapped(b.lon - a.lon) * scale, y = (b.lat - a.lat) * METRES;
        double u = wrapped(d.lon - c.lon) * scale, v = (d.lat - c.lat) * METRES;
        double magnitude = Math.hypot(x, y) * Math.hypot(u, v);
        return magnitude > 0 ? Math.abs(x * u + y * v) / magnitude : 0;
    }

    private static Node node(Point value, Point origin, double scale) {
        return new Node(Math.round(wrapped(value.lon - origin.lon) * scale / .4),
            Math.round((value.lat - origin.lat) * METRES / .4));
    }

    private static void connect(Map<Node, List<Edge>> graph, Map<Node, Point> positions, Point origin, double scale,
                                Point a, Point b) {
        Node first = node(a, origin, scale), second = node(b, origin, scale);
        positions.putIfAbsent(first, a);
        positions.putIfAbsent(second, b);
        if (first.equals(second)) return;
        double gap = distance(a, b);
        graph.computeIfAbsent(first, ignored -> new ArrayList<>()).add(new Edge(second, gap));
        graph.computeIfAbsent(second, ignored -> new ArrayList<>()).add(new Edge(first, gap));
    }

    private static List<Point> simplify(List<Point> input) {
        if (input.size() <= 2) return input;
        // Iterative Douglas-Peucker with a conservative 25 cm deviation.
        boolean[] keep = new boolean[input.size()];
        keep[0] = keep[input.size() - 1] = true;
        List<int[]> ranges = new ArrayList<>();
        ranges.add(new int[]{0, input.size() - 1});
        while (!ranges.isEmpty()) {
            int[] range = ranges.remove(ranges.size() - 1);
            Point a = input.get(range[0]), b = input.get(range[1]);
            int worst = -1;
            double tolerance = .25;
            for (int i = range[0] + 1; i < range[1]; i++) {
                Point p = input.get(i);
                double gap = distance(p, mix(a, b, fraction(p, a, b)));
                if (gap > tolerance) { worst = i; tolerance = gap; }
            }
            if (worst >= 0) {
                keep[worst] = true;
                ranges.add(new int[]{range[0], worst});
                ranges.add(new int[]{worst, range[1]});
            }
        }
        List<Point> result = new ArrayList<>();
        for (int i = 0; i < keep.length; i++) if (keep[i]) result.add(input.get(i));
        return result;
    }
}
