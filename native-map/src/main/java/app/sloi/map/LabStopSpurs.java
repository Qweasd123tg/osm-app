package app.sloi.map;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import app.sloi.map.LabRouter.Point;

/** Removes short, straight out-and-back platform links, preserving the road path. */
final class LabStopSpurs {
    private static final double LATITUDE_METRES = 111195;
    private static final double STOP_OFFSET = .7;
    private static final double STOP_CELL = .125;
    private static final double LOOKUP_CELL = 1.5;
    private static final double MAX_CONNECTOR = 20;
    private static final int MAX_BRANCH_VERTICES = 8;

    private record Vector(double x, double y) {
        double length() { return Math.hypot(x, y); }
        double dot(Vector other) { return x * other.x + y * other.y; }
        double alignment(Vector other) { return dot(other) / (length() * other.length()); }
    }
    private record Branch(int index, Vector chord, double length, Vector road) {}
    private record Spur(int start, int end) {}

    private static final class Row<T> {
        final double longitudeScale;
        final Map<Integer, T> cells = new HashMap<>();

        Row(int y, double latitudeScale) {
            longitudeScale = latitudeScale * Math.cos(Math.toRadians((y + .5) / latitudeScale));
        }
    }

    /** Index unique stops into the few lookup cells whose tolerance circles they can touch. */
    private static final class StopIndex {
        final Map<Integer, Row<List<Point>>> lookup = new HashMap<>();
        final double scale = LATITUDE_METRES / LOOKUP_CELL;

        StopIndex(List<Point> stops) {
            // Collapse coincident rounded platform vertices into 12.5 cm cells.
            Map<Integer, Row<Point>> unique = new HashMap<>();
            double latitudeScale = LATITUDE_METRES / STOP_CELL;
            for (Point stop : stops) {
                int y = cell(stop.lat() * latitudeScale);
                Row<Point> row = unique.computeIfAbsent(y, key -> new Row<>(key, latitudeScale));
                row.cells.putIfAbsent(cell(stop.lon() * row.longitudeScale), stop);
            }
            double margin = STOP_OFFSET / LOOKUP_CELL + 1e-6;
            for (Row<Point> row : unique.values()) for (Point stop : row.cells.values()) {
                double y = stop.lat() * scale;
                for (int cy = cell(y - margin); cy <= cell(y + margin); cy++) {
                    Row<List<Point>> lookupRow = lookup.computeIfAbsent(cy, key -> new Row<>(key, scale));
                    double x = stop.lon() * lookupRow.longitudeScale;
                    for (int cx = cell(x - margin); cx <= cell(x + margin); cx++) {
                        lookupRow.cells.computeIfAbsent(cx, ignored -> new ArrayList<>()).add(stop);
                    }
                }
            }
        }

        boolean contains(Point point) {
            Row<List<Point>> row = lookup.get(cell(point.lat() * scale));
            if (row == null) return false;
            List<Point> stops = row.cells.get(cell(point.lon() * row.longitudeScale));
            if (stops == null) return false;
            for (Point stop : stops) {
                if (Math.hypot((point.lon() - stop.lon()) * row.longitudeScale * LOOKUP_CELL,
                    (point.lat() - stop.lat()) * LATITUDE_METRES) <= STOP_OFFSET) return true;
            }
            return false;
        }
    }

    static List<Point> clean(List<Point> coordinates, List<Point> stops) {
        if (coordinates.size() < 5 || stops.isEmpty()) return coordinates;
        StopIndex stopIndex = new StopIndex(stops);
        List<Point> points = new ArrayList<>(coordinates.size());
        for (Point point : coordinates) append(points, point);
        List<Point> result = new ArrayList<>(points.size());
        int keptFrom = 0;
        for (int i = 2; i < points.size() - 2; i++) {
            if (!stopIndex.contains(points.get(i))) continue;
            Spur spur = findSpur(points, i, keptFrom, stopIndex);
            if (spur == null) continue;
            for (int j = keptFrom; j <= spur.start; j++) append(result, points.get(j));
            keptFrom = spur.end;
            i = spur.end;
        }
        for (int i = keptFrom; i < points.size(); i++) append(result, points.get(i));
        return result.size() < 2 || result.size() == coordinates.size() ? coordinates : result;
    }

    private static Spur findSpur(List<Point> points, int index, int earliest, StopIndex stopIndex) {
        Point platform = points.get(index);
        double lonScale = LATITUDE_METRES * Math.cos(Math.toRadians(platform.lat()));
        Vector incoming = vector(platform, points.get(index - 1), lonScale);
        Vector outgoing = vector(platform, points.get(index + 1), lonScale);
        if (incoming.length() >= .15 && outgoing.length() >= .15 && incoming.alignment(outgoing) < -.95) {
            return null; // An ordinary stop on a continuing road.
        }

        List<Branch> inbound = branches(points, index, earliest, stopIndex, -1, lonScale);
        if (inbound.isEmpty()) return null;
        List<Branch> outbound = branches(points, index, earliest, stopIndex, 1, lonScale);
        Spur best = null;
        for (Branch a : inbound) for (Branch b : outbound) {
            double joinTolerance = Math.min(2.5, .4 * Math.min(a.length, b.length));
            if (vector(points.get(a.index), points.get(b.index), lonScale).length() > joinTolerance
                    || a.chord.alignment(b.chord) < .9 || a.road.alignment(b.road) < .75) continue;
            if (best == null || b.index - a.index < best.end - best.start) best = new Spur(a.index, b.index);
        }
        return best;
    }

    private static List<Branch> branches(List<Point> points, int index, int earliest, StopIndex stopIndex,
            int step, double lonScale) {
        List<Branch> candidates = new ArrayList<>();
        List<Vector> samples = new ArrayList<>(MAX_BRANCH_VERTICES);
        Point platform = points.get(index), previous = platform;
        double travelled = 0;
        for (int d = 1; d <= MAX_BRANCH_VERTICES; d++) {
            int i = index + step * d;
            if (i < Math.max(1, earliest) || i >= points.size() - 1) break;
            Point point = points.get(i);
            travelled += vector(previous, point, lonScale).length();
            if (travelled > MAX_CONNECTOR) break;
            previous = point;
            Vector chord = vector(platform, point, lonScale);
            double length = chord.length();
            if (length >= .5 && straightBranch(samples, chord, length)) {
                Vector road = step < 0 ? vector(points.get(i - 1), point, lonScale)
                    : vector(point, points.get(i + 1), lonScale);
                if (Math.abs(road.alignment(chord)) <= .65) candidates.add(new Branch(i, chord, length, road));
            }
            // A different stop in this connector makes the geometry meaningful.
            if (length > 2 * STOP_OFFSET && stopIndex.contains(point)) break;
            samples.add(chord);
        }
        return candidates;
    }

    private static boolean straightBranch(List<Vector> samples, Vector chord, double length) {
        double previous = 0;
        for (Vector point : samples) {
            if (previous == 0 && point.length() <= .25) continue;
            double along = point.dot(chord) / length;
            double sideways = Math.abs(point.x * chord.y - point.y * chord.x) / length;
            if (along < previous || along > length || sideways > .75) return false;
            previous = along;
        }
        return true;
    }

    private static Vector vector(Point from, Point to, double lonScale) {
        return new Vector((to.lon() - from.lon()) * lonScale, (to.lat() - from.lat()) * LATITUDE_METRES);
    }

    private static int cell(double value) { return (int) Math.floor(value); }

    private static void append(List<Point> points, Point point) {
        if (points.isEmpty() || !points.get(points.size() - 1).equals(point)) points.add(point);
    }
}
