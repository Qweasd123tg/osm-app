package app.sloi.map;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;

/** A* with virtual endpoints on directed street segments. All search state is per request. */
final class LocalPathfinder {
    private static final double E7 = 10_000_000;
    private static final double METRES = Math.PI * 6_371_008.8 / (180 * E7);
    private static final double MAX_GAP = 110;
    private static final double SNAP_RADIUS = 325;
    private static final double RETRY_GAP = 16;
    private static final int MAX_POINTS = 20_000;
    private static final int PAGE = 1024;
    private static final int BRIDGE = 1 << 30; // free bit above the packed parent index

    static final class Result {
        final double[][] coordinates;
        final double distance, startGap, endGap;
        final boolean drawbridge;

        Result(double[][] coordinates, double distance, double startGap, double endGap, boolean drawbridge) {
            this.coordinates = coordinates;
            this.distance = distance;
            this.startGap = startGap;
            this.endGap = endGap;
            this.drawbridge = drawbridge;
        }
    }

    private final StreetGraph graph;
    private final boolean cycling, avoidDrawbridges;
    private boolean drawbridge;
    private final Snap from, to;
    private final double xScale, maxDistance;
    private final long[][] states;
    private final Frontier queue = new Frontier();
    private long best;
    private int last = -1;

    static Result find(StreetGraph graph, boolean cycling, double fromLon, double fromLat,
                       double toLon, double toLat) throws IOException {
        return find(graph, cycling, fromLon, fromLat, toLon, toLat, false);
    }

    static Result find(StreetGraph graph, boolean cycling, double fromLon, double fromLat,
                       double toLon, double toLat, boolean avoidDrawbridges) throws IOException {
        checkCancelled();
        if (!(Math.abs(fromLon) <= 180 && Math.abs(toLon) <= 180
                && Math.abs(fromLat) < 90 && Math.abs(toLat) < 90)) return null;
        Snap from = snap(graph, cycling, fromLon, fromLat, null, avoidDrawbridges);
        if (from == null) return null;
        Snap to = snap(graph, cycling, toLon, toLat, null, avoidDrawbridges);
        if (to == null || (from.x == to.x && from.y == to.y)) return null;
        Result route = new LocalPathfinder(graph, cycling, from, to, avoidDrawbridges).search();
        if (route != null || cycling || (!from.canRetry() && !to.canRetry())) return route;

        // An isolated set of steps can be closer to an address than the pavement.
        // Never move an exact street hit or both endpoints, or retry on a one-way.
        Set<Integer> first = smallWalkNetwork(graph, from, avoidDrawbridges);
        Set<Integer> second = smallWalkNetwork(graph, to, avoidDrawbridges);
        if ((first == null) == (second == null)) return null;
        boolean retryStart = first != null;
        Snap original = retryStart ? from : to;
        if (!original.canRetry()) return null;
        Snap other = retryStart ? snap(graph, false, fromLon, fromLat, first, avoidDrawbridges)
                : snap(graph, false, toLon, toLat, second, avoidDrawbridges);
        if (other == null || other.bidirectionalCost() == 0
                || other.bidirectionalCost() >= original.bidirectionalCost()) return null;
        return new LocalPathfinder(graph, false, retryStart ? other : from, retryStart ? to : other, avoidDrawbridges).search();
    }

    private static Set<Integer> smallWalkNetwork(StreetGraph graph, Snap point, boolean avoidDrawbridges) throws IOException {
        Set<Integer> seen = new HashSet<>();
        ArrayDeque<Integer> pending = new ArrayDeque<>();
        seen.add(point.a);
        pending.add(point.a);
        while (!pending.isEmpty()) {
            int u = pending.remove();
            checkCancelled();
            if (graph.start(u + 1) - graph.start(u) > 32) return null;
            for (int i = graph.start(u); i < graph.start(u + 1); i++) {
                if (graph.cost(i, false) == 0 || (avoidDrawbridges && graph.drawbridge(i))) continue;
                int v = graph.target(i);
                if (graph.start(v + 1) - graph.start(v) > 32) return null;
                boolean reverse = false;
                for (int j = graph.start(v); j < graph.start(v + 1); j++) {
                    if (graph.target(j) == u && graph.cost(j, false) != 0
                            && !(avoidDrawbridges && graph.drawbridge(j))) reverse = true;
                }
                if (!reverse) return null;
                if (seen.add(v)) pending.add(v);
                if (seen.size() > 16) return null;
            }
        }
        return seen;
    }

    private LocalPathfinder(StreetGraph graph, boolean cycling, Snap from, Snap to, boolean avoidDrawbridges) {
        this.graph = graph;
        this.cycling = cycling;
        this.avoidDrawbridges = avoidDrawbridges;
        this.from = from;
        this.to = to;
        // A single city-local metric keeps the straight-line heuristic consistent.
        xScale = METRES * Math.cos(Math.toRadians((from.y + to.y) / (2 * E7)));
        double direct = length(from.x - to.x, from.y - to.y);
        maxDistance = Math.min(120_000, direct * 6 + 2500);
        best = (long) (maxDistance * 2600); // weighted millimetres, max cost is 255%
        states = new long[(graph.vertices() + PAGE - 1) / PAGE][];
    }

    private static void checkCancelled() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Поиск пути отменён");
    }

    private static final class Snap {
        int a = -1, b, forward, backward;
        double t, x, y, gap;
        boolean forwardBridge, backwardBridge;

        int bidirectionalCost() { return Math.min(forward, backward); }
        boolean canRetry() { return gap > 2 && gap < RETRY_GAP && bidirectionalCost() > 100; }
    }

    /** Completed projections onto one immutable graph. Exact endpoints recur
     * across the separate walking approaches of an offline transit search. */
    static final class SnapCache {
        private static final int LIMIT = 64;
        private record Key(double lon, double lat, boolean cycling, boolean avoidDrawbridges) {}
        private final LinkedHashMap<Key, Snap> entries = new LinkedHashMap<>(LIMIT, .75f, true);

        private synchronized Snap get(Key key) { return entries.get(key); }

        private synchronized void put(Key key, Snap point) {
            entries.put(key, point);
            if (entries.size() > LIMIT) entries.remove(entries.keySet().iterator().next());
        }

        synchronized void clear() { entries.clear(); }
    }

    private static boolean overlaps(StreetGraph graph, int u, double left, double right,
                                    double bottom, double top) throws IOException {
        int x = graph.lonE7(u), y = graph.latE7(u);
        if (x >= left && x <= right && y >= bottom && y <= top) return true;
        for (int arc = graph.start(u), end = graph.start(u + 1); arc < end; arc++) {
            if ((arc & 1023) == 0) checkCancelled();
            int v = graph.target(arc);
            if ((y < bottom && graph.latE7(v) < bottom) || (y > top && graph.latE7(v) > top)) continue;
            if ((x < left && graph.lonE7(v) < left) || (x > right && graph.lonE7(v) > right)) continue;
            return true;
        }
        return false;
    }

    private static Snap snap(StreetGraph graph, boolean cycling, double lon, double lat,
                             Set<Integer> excluded, boolean avoidDrawbridges) throws IOException {
        // A retry excludes an isolated network and cannot reuse a regular snap.
        SnapCache.Key key = excluded == null ? new SnapCache.Key(lon, lat, cycling, avoidDrawbridges) : null;
        if (key != null) {
            checkCancelled();
            Snap hit = graph.snaps.get(key);
            if (hit != null) return hit;
        }
        double x = lon * E7, y = lat * E7;
        double scale = METRES * Math.cos(Math.toRadians(lat));
        // Avoid widening an already narrow search on small-segment graphs.
        double radius = Math.min(SNAP_RADIUS, Math.min(graph.maxLatDeltaE7() * METRES,
                graph.maxLonDeltaE7() * scale) / 4);
        StreetGraph.SnapArea cached = graph.area(x, y);
        double radiusY = radius / METRES, radiusX = radius / scale;
        // Pad to the most poleward latitude in the area. The extra E7 unit
        // absorbs rounding at rectangle boundaries. Long one-way arcs may
        // enter this rectangle even when their source is far outside it.
        double pole = (Math.abs(y) + radiusY) / E7;
        double padX = pole >= 90 ? Double.POSITIVE_INFINITY
                : radiusX + MAX_GAP / (METRES * Math.cos(Math.toRadians(pole))) + 1;
        double padY = radiusY + MAX_GAP / METRES + 1;
        double dy = graph.maxLatDeltaE7() + padY;
        double dx = graph.maxLonDeltaE7() == Integer.MAX_VALUE ? Double.POSITIVE_INFINITY
                : graph.maxLonDeltaE7() + padX;
        int low = 0, high = graph.vertices();
        StreetGraph.SnapArea fresh = null;
        if (cached == null) {
            fresh = new StreetGraph.SnapArea(x, y, radiusX, radiusY);
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (graph.latE7(mid) < y - dy) low = mid + 1;
                else high = mid;
            }
        }
        Snap point = new Snap();
        double nearest = excluded == null ? MAX_GAP * MAX_GAP : RETRY_GAP * RETRY_GAP;
        int limit = cached == null ? graph.vertices() : cached.size();
        for (int pos = low; pos < limit; pos++) {
            if ((pos & 1023) == 0) checkCancelled();
            int u = cached == null ? pos : cached.source(pos);
            if (cached == null) {
                if (graph.latE7(u) > y + dy) break;
                if (Math.abs(graph.lonE7(u) - x) > dx
                        || !overlaps(graph, u, x - padX, x + padX, y - padY, y + padY)) continue;
                if (fresh != null && !fresh.add(u)) fresh = null;
            }
            for (int arc = graph.start(u), end = graph.start(u + 1); arc < end; arc++) {
                if ((arc & 1023) == 0) checkCancelled();
                int cost = graph.cost(arc, cycling);
                if (cost == 0 || (avoidDrawbridges && graph.drawbridge(arc))) continue;
                int v = graph.target(arc);
                int a = Math.min(u, v), b = Math.max(u, v);
                if (point.a != a || point.b != b) {
                    double ax = graph.lonE7(a), ay = graph.latE7(a);
                    double vx = graph.lonE7(b) - ax, vy = graph.latE7(b) - ay;
                    double sx = vx * scale, sy = vy * METRES;
                    double squared = sx * sx + sy * sy;
                    if (squared == 0) continue;
                    double t = ((x - ax) * scale * sx + (y - ay) * METRES * sy) / squared;
                    // Stabilise exact vertex hits after conversion from decimal degrees.
                    if (t <= 0 || t * t * squared < 1e-12) t = 0;
                    if (t >= 1 || (1 - t) * (1 - t) * squared < 1e-12) t = 1;
                    double px = ax + t * vx, py = ay + t * vy;
                    double gx = (px - x) * scale, gy = (py - y) * METRES;
                    double gap = gx * gx + gy * gy;
                    if (gap >= nearest) continue;
                    if (excluded != null && (excluded.contains(a) || excluded.contains(b))) continue;
                    nearest = gap;
                    point.a = a;
                    point.b = b;
                    point.t = t;
                    point.x = px;
                    point.y = py;
                    point.forward = point.backward = 0;
                    point.forwardBridge = point.backwardBridge = false;
                }
                if (u == a && (point.forward == 0 || cost < point.forward)) {
                    point.forward = cost;
                    point.forwardBridge = graph.drawbridge(arc);
                }
                if (u == b && (point.backward == 0 || cost < point.backward)) {
                    point.backward = cost;
                    point.backwardBridge = graph.drawbridge(arc);
                }
            }
        }
        checkCancelled();
        if (fresh != null) graph.remember(fresh);
        point.gap = Math.sqrt(nearest);
        if (point.a < 0) return null;
        if (key != null) graph.snaps.put(key, point);
        return point;
    }

    private Result search() throws IOException {
        // The two projections can be connected without traversing either endpoint.
        int direct = from.a == to.a && from.b == to.b ? (from.t < to.t ? from.forward : from.backward) : 0;
        if (direct != 0) {
            drawbridge = from.t < to.t ? from.forwardBridge : from.backwardBridge;
            if (direct == 100) return result();
            // A path through both endpoints can still cost less than a penalised segment.
            best = Math.min(best, (long) Math.ceil(length(from.x - to.x, from.y - to.y) * direct * 10));
        }
        if (from.t == 0 || from.backward != 0) visit(from.a, -1, partial(from, from.a, from.backward),
                from.t > 0 && from.backwardBridge);
        if (from.t == 1 || from.forward != 0) visit(from.b, -1, partial(from, from.b, from.forward),
                from.t < 1 && from.forwardBridge);
        int count = 0;
        while (queue.size > 0) {
            if ((count++ & 255) == 0) checkCancelled();
            long entry = queue.pop();
            int u = (int) entry;
            long score = entry >>> 32;
            if (score >= best) break;
            long current = state(u);
            if ((current >>> 32) != score) continue;
            boolean usedBridge = (current & BRIDGE) != 0;
            double x = graph.lonE7(u), y = graph.latE7(u);
            long spent = score - estimate(x, y);
            if (u == to.a && (to.t == 0 || to.forward != 0)) finish(u, spent + partial(to, u, to.forward),
                    usedBridge || (to.t > 0 && to.forwardBridge));
            if (u == to.b && (to.t == 1 || to.backward != 0)) finish(u, spent + partial(to, u, to.backward),
                    usedBridge || (to.t < 1 && to.backwardBridge));
            for (int arc = graph.start(u), end = graph.start(u + 1); arc < end; arc++) {
                if ((arc & 1023) == 0) checkCancelled();
                int cost = graph.cost(arc, cycling);
                if (cost == 0 || (avoidDrawbridges && graph.drawbridge(arc))) continue;
                int v = graph.target(arc);
                double metres = length(graph.lonE7(v) - x, graph.latE7(v) - y);
                visit(v, u, spent + (long) Math.ceil(metres * cost * 10), usedBridge || graph.drawbridge(arc));
            }
        }
        checkCancelled();
        return last < 0 && direct == 0 ? null : result();
    }

    private long partial(Snap point, int vertex, int cost) {
        return (long) Math.ceil(length(point.x - graph.lonE7(vertex), point.y - graph.latE7(vertex)) * cost * 10);
    }

    private void finish(int vertex, long cost, boolean usedBridge) {
        if (cost < best) {
            best = cost;
            last = vertex;
            drawbridge = usedBridge;
        }
    }

    private double length(double dx, double dy) {
        double x = dx * xScale, y = dy * METRES;
        return Math.sqrt(x * x + y * y);
    }

    private long estimate(double x, double y) {
        return (long) (length(x - to.x, y - to.y) * 1000);
    }

    private long state(int v) {
        return states[v / PAGE][v % PAGE];
    }

    private void visit(int v, int parent, long spent, boolean usedBridge) throws IOException {
        long score = spent + estimate(graph.lonE7(v), graph.latE7(v));
        if (score >= best) return;
        // Lazily allocate eight bytes per vertex. Store f = g + h and parent together.
        long[] page = states[v / PAGE];
        if (page == null) states[v / PAGE] = page = new long[PAGE];
        long old = page[v % PAGE];
        if (old != 0 && (old >>> 32) <= score) return;
        // Parent -1 marks the root. Encode it as 1 to reserve zero for unseen states.
        page[v % PAGE] = (score << 32) | (usedBridge ? BRIDGE : 0) | (parent + 2);
        queue.push((score << 32) | v);
    }

    private Result result() throws IOException {
        int[] path = new int[64];
        int size = 0;
        for (int v = last; v >= 0; v = ((int) state(v) & (BRIDGE - 1)) - 2) {
            if ((size & 255) == 0) checkCancelled();
            if (size == MAX_POINTS) throw new IOException("Слишком много точек маршрута");
            if (size == path.length) path = Arrays.copyOf(path, Math.min(MAX_POINTS, size * 2));
            path[size++] = v;
        }
        boolean addStart = size == 0 || !at(from, path[size - 1]);
        boolean addEnd = size == 0 || !at(to, path[0]);
        int n = size + (addStart ? 1 : 0) + (addEnd ? 1 : 0);
        if (n > MAX_POINTS) throw new IOException("Слишком много точек маршрута");
        double[][] line = new double[n][2];
        int i = 0;
        if (addStart) {
            line[i][0] = from.x / E7;
            line[i++][1] = from.y / E7;
        }
        while (size > 0) {
            int v = path[--size];
            line[i][0] = graph.lonE7(v) / E7;
            line[i++][1] = graph.latE7(v) / E7;
        }
        if (addEnd) {
            line[i][0] = to.x / E7;
            line[i][1] = to.y / E7;
        }
        double distance = 0;
        for (i = 1; i < line.length; i++) {
            if ((i & 255) == 0) checkCancelled();
            double[] a = line[i - 1], b = line[i];
            double dx = (b[0] - a[0]) * Math.cos(Math.toRadians((a[1] + b[1]) / 2));
            double dy = b[1] - a[1];
            distance += Math.sqrt(dx * dx + dy * dy) * E7 * METRES;
        }
        checkCancelled();
        return distance <= 0 || distance > maxDistance ? null : new Result(line, distance, from.gap, to.gap, drawbridge);
    }

    private boolean at(Snap point, int vertex) {
        return graph.lonE7(vertex) == point.x && graph.latE7(vertex) == point.y;
    }

    /** Primitive min-heap of (estimated total millimetres, vertex), with stale entries skipped on pop. */
    private static final class Frontier {
        long[] entries = new long[1024];
        int size;

        void push(long entry) throws IOException {
            if (size == entries.length) {
                if (size >= 131_072) throw new IOException("Превышен лимит поиска пути");
                entries = Arrays.copyOf(entries, size * 2);
            }
            int i = size++;
            while (i > 0) {
                int parent = (i - 1) >>> 1;
                if (entries[parent] <= entry) break;
                entries[i] = entries[parent];
                i = parent;
            }
            entries[i] = entry;
        }

        long pop() {
            long top = entries[0], tail = entries[--size];
            int i = 0;
            while (2 * i + 1 < size) {
                int child = 2 * i + 1;
                if (child + 1 < size && entries[child + 1] < entries[child]) child++;
                if (tail <= entries[child]) break;
                entries[i] = entries[child];
                i = child;
            }
            entries[i] = tail;
            return top;
        }
    }
}
