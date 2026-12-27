package app.sloi.map;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import static app.sloi.map.NativeOutdoorWindSolver.Field;
import static app.sloi.map.NativeOutdoorWindSolver.Velocity;
import static app.sloi.map.NativeWindViewport.Plan;

/** Ground-anchored streamlets. Integrate once; animate by travel time instead of translating a dash. */
final class NativeOutdoorWindMotion {
    static final int MAX_TRAILS = 4200;
    static final int STRIDE = 4; // x, y, distance / local speed ratio, local speed ratio
    private static final int HALF = 68;
    private static final int FOCUSED_HALF_LIMIT = 2048;
    private static final double FOCUSED_DISTANCE_DP = 400;
    private static final double STREAM_DISTANCE_DP = 510;
    private static final double STREAM_SPACING_DP = 18;
    private static final double STREAM_MIN_DP = 28;
    private static final int MAX_STREAMLINES = 1024;
    private static final int MAX_STREAM_VERTICES = 180_000;
    private static final double STILL = NativeOutdoorWindField.STILL;

    record Trail(long id, float phase, float density, float[] path) {
        int last() { return path.length - STRIDE; }
        float start() { return path[2]; }
        float finish() { return path[last() + 2]; }

        /** Index of the last vertex before time, with at least one following vertex. */
        int segment(float time) {
            int a = 0, b = path.length / STRIDE - 1;
            while (b - a > 1) {
                int middle = (a + b) >>> 1;
                if (path[middle * STRIDE + 2] <= time) a = middle;
                else b = middle;
            }
            return a * STRIDE;
        }

        // Distance is in cells of the undisturbed wind. The phase offsets every restart;
        // endpoints fade before wrapping so particles never teleport at full brightness.
        float head(double distance, float tail) {
            return head(distance, tail, start(), finish());
        }
        float head(double distance, float tail, float begin, float end) {
            double run = end - begin + tail;
            double progress = distance / run + phase;
            return (float) (begin + (progress - Math.floor(progress)) * run);
        }
    }

    private NativeOutdoorWindMotion() {}

    static int cells(Plan plan) {
        var grid = plan.grid();
        int nominal = 1 << Math.min(29, plan.level() + (plan.economy() ? 4 : 5));
        double dx = grid.width() * grid.dx() / 360;
        double dy = grid.height() * grid.dy() / (360 * Math.cos(Math.toRadians(grid.lat())));
        if ((nominal * dx + 2) * (nominal * dy + 2) <= MAX_TRAILS) return nominal;
        double cap = Math.sqrt((MAX_TRAILS - 280) / (dx * dy));
        // Round to quarter octaves. Avoid a seed-density cliff as a tilted view grows.
        return Math.max(1, (int) Math.round(Math.pow(2, .25 * Math.floor(4 * Math.log(cap) / Math.log(2)))));
    }

    /** Deterministic, staggered seeds shared by neighbouring camera positions in Mercator space. */
    static Trail[] trace(Plan plan, Field model, NativeWindWalls walls) throws InterruptedException {
        var grid = plan.grid();
        double units = plan.units();
        int cells = cells(plan);
        double centerX = (grid.lon() + 180) / 360 * cells;
        double spacing = 360.0 / (grid.dx() * cells);
        double offset = grid.width() / 2.0;
        int left = (int) Math.floor(centerX - offset / spacing) - 1;
        int right = (int) Math.ceil(centerX + offset / spacing) + 1;
        int top = (int) Math.floor(NativeWindViewport.mercator(grid.lat() + grid.height() * .5 * grid.dy()) * cells) - 1;
        int bottom = (int) Math.ceil(NativeWindViewport.mercator(grid.lat() - grid.height() * .5 * grid.dy()) * cells) + 1;
        if (right - left > 1024 || bottom - top > 1024 || cells <= 0) return new Trail[0];
        ArrayList<Trail> trails = new ArrayList<>();
        var builder = new Builder(model, walls, units, false);
        for (int j = top; j <= bottom; j++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            for (int i = left; i <= right; i++) {
                long id = ((long)Math.floorMod(i, cells) << 32) ^ (j & 0xffffffffL);
                long seed = mix(id);
                double x = offset + (i - centerX + .25 + (j & 1) * .5 + (unit(seed) - .5) * .76) * spacing;
                double y = grid.y(NativeWindViewport.latitude((j + .5 + (unit(seed >>> 24) - .5) * .76) / cells));
                if (x < 1 || x >= grid.width() - 1 || y < 1 || y >= grid.height() - 1) continue;
                Trail trail = builder.trace(x, y, id);
                if (trail != null) trails.add(trail);
                if (trails.size() >= MAX_TRAILS) return trails.toArray(new Trail[0]);
            }
        }
        return trails.toArray(new Trail[0]);
    }

    /**
     * A longer, bidirectional streamline through the exact probe location.
     * Unlike ambient streamlets it is traced to the domain boundary or up
     * to about 400 dp in either direction. Time zero is the probe itself.
     */
    static Trail through(NativeOutdoorWindField.Result data, double lon, double lat) {
        if (data == null || !data.local() || !Double.isFinite(lon) || !Double.isFinite(lat)) return null;
        var grid = data.model().grid();
        long id = mix(Double.doubleToLongBits(NativeWindViewport.wrap(lon))
            ^ Long.rotateLeft(Double.doubleToLongBits(lat), 32));
        var builder = new Builder(data.model(), data.walls(), data.plan().units(), true);
        return builder.trace(grid.x(lon), grid.y(lat), id);
    }

    /**
     * Trace a sparse set of long streamlines through the same world-fixed
     * candidate seeds. Nearby accepted lines reserve a corridor; a building
     * between the candidate and an occupied corridor separates the two.
     */
    static Trail[] streamlines(Plan plan, Field model, NativeWindWalls walls, Trail[] seeds)
            throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (seeds.length == 0 || model.blocks() == 0) return new Trail[0];
        var candidates = seeds.clone();
        // The world-seed priority is independent of scan order and camera pan.
        Arrays.sort(candidates, Comparator.comparingDouble(Trail::density).thenComparingLong(Trail::id));
        var occupancy = new Coverage(model, walls, STREAM_SPACING_DP * plan.units());
        var integrator = new Builder(model, walls, plan.units(), true, occupancy);
        var accepted = new ArrayList<Trail>();
        for (Trail candidate : candidates) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            float[] path = candidate.path();
            int anchor = candidate.segment(0);
            if (path[anchor + 2] != 0) anchor += STRIDE;
            if (path[anchor + 2] != 0) continue;
            Trail line = integrator.trace(path[anchor], path[anchor + 1], candidate.id());
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (line == null) continue;
            if (!occupancy.add(line.path())) break;
            accepted.add(new Trail(candidate.id(), candidate.phase(), candidate.density(), line.path()));
            if (accepted.size() >= MAX_STREAMLINES) break;
        }
        return accepted.toArray(new Trail[0]);
    }

    private static long mix(long z) {
        z += 0x9e3779b97f4a7c15L;
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    private static float unit(long x) { return (x & 0xffffff) * (1f / 16777216f); }

    private static final class Builder {
        private final Field field;
        private final NativeWindWalls walls;
        private final double step, units;
        private final double distanceLimit;
        private final int halfCount;
        private final boolean focused;
        private final Coverage occupancy;
        private final float[] vertices;
        private final Velocity sample = new Velocity();

        Builder(Field field, NativeWindWalls walls, double units, boolean focused) {
            this(field, walls, units, focused, null);
        }

        Builder(Field field, NativeWindWalls walls, double units, boolean focused, Coverage occupancy) {
            this.field = field;
            this.walls = walls;
            this.units = units;
            this.focused = focused;
            this.occupancy = occupancy;
            step = field.blocks() == 0 ? 7 * units : Math.min(.48, 3.5 * units);
            distanceLimit = (occupancy != null ? STREAM_DISTANCE_DP : focused ? FOCUSED_DISTANCE_DP : 58) * units;
            halfCount = focused ? Math.min(FOCUSED_HALF_LIMIT, (int) Math.ceil(distanceLimit / step)) : HALF;
            vertices = new float[(2 * halfCount + 1) * STRIDE];
        }

        Trail trace(double x, double y, long id) {
            if (!flow(x, y) || walls.contains(x, y)) return null;
            if (focused && (!roundedInside(x, y) || walls.contains((float) x, (float) y))) return null;
            if (occupancy != null && occupancy.near(x, y)) return null;
            double east = sample.east, south = sample.south, ratio = sample.ratio;
            put(halfCount, x, y, 0, ratio);
            int begin = extend(x, y, east, south, ratio, -1, halfCount);
            int end = extend(x, y, east, south, ratio, 1, begin);
            if ((end - begin) * step < units * (occupancy == null ? 4 : STREAM_MIN_DP) || begin == end) return null;
            long random = mix(~id);
            return new Trail(id, unit(random), unit(random >>> 24),
                Arrays.copyOfRange(vertices, begin * STRIDE, (end + 1) * STRIDE));
        }

        private void put(int index, double x, double y, double t, double ratio) {
            int i = index * STRIDE;
            vertices[i] = (float) x;
            vertices[i + 1] = (float) y;
            vertices[i + 2] = (float) t;
            vertices[i + 3] = (float) ratio;
        }

        private boolean flow(double x, double y) {
            return field.velocityAt(x, y, sample) && sample.ratio > STILL;
        }

        /** Midpoint integration of the unit tangent. Use the unnormalized midpoint speed
         * for travel time. Never walk through a solid or reverse across a stagnation point. */
        private int extend(double x, double y, double east, double south, double ratio, int sign, int begin) {
            int index = halfCount;
            double t = 0;
            double ds = step * sign;
            for (int i = 0; i < halfCount && i * step < distanceLimit; i++) {
                if (occupancy != null && (i & 31) == 0 && Thread.currentThread().isInterrupted()) break;
                double half = ds * .5 / ratio;
                if (!flow(x + east * half, y + south * half)) break;
                double midRatio = sample.ratio;
                double nx = x + ds * sample.east / midRatio;
                double ny = y + ds * sample.south / midRatio;
                if (!flow(nx, ny) || sample.east * east + sample.south * south <= 0) break;
                if (!clear(x, y, nx, ny)) break;
                if (focused) {
                    // Inspect the exact float vertices delivered to the renderer
                    // as well, so rounding next to thin walls cannot show a crossing.
                    if (!roundedInside(nx, ny) || !clear((float) x, (float) y, (float) nx, (float) ny)) break;
                    int first = sign < 0 ? index + 3 : begin;
                    int last = sign < 0 ? halfCount : index - 3;
                    if (revisits(nx, ny, first, last)) break;
                }
                if (occupancy != null && occupancy.near((float) nx, (float) ny)) break;
                t += ds / midRatio;
                index += sign;
                put(index, nx, ny, t, sample.ratio);
                x = nx;
                y = ny;
                east = sample.east;
                south = sample.south;
                ratio = sample.ratio;
                if (!focused && Math.abs(t) > units * 200) break;
            }
            return index;
        }

        private boolean clear(double x, double y, double nx, double ny) {
            return field.passableGridSegment(x, y, nx, ny) && walls.clear(x, y, nx, ny);
        }

        private boolean roundedInside(double x, double y) {
            float fx = (float) x, fy = (float) y;
            return fx >= 0 && fx < field.grid().width() && fy >= 0 && fy < field.grid().height();
        }

        /** Stop before circling an already traced loop, including the other half. */
        private boolean revisits(double x, double y, int first, int last) {
            double near = step * step * .81;
            for (int i = first * STRIDE; i <= last * STRIDE; i += STRIDE) {
                double dx = x - vertices[i], dy = y - vertices[i + 1];
                if (dx * dx + dy * dy < near) return true;
            }
            return false;
        }
    }

    /** Spatial bins of the densely sampled, accepted paths, with a fixed memory budget. */
    private static final class Coverage {
        private final Field model;
        private final NativeWindWalls walls;
        private final double spacing, spacingSquared, binSize;
        private final int width, height;
        private final int[] heads;
        private int[] next = new int[2048];
        private float[] xy = new float[4096];
        private int size;

        Coverage(Field model, NativeWindWalls walls, double spacing) {
            this.model = model;
            this.walls = walls;
            this.spacing = spacing;
            spacingSquared = spacing * spacing;
            var grid = model.grid();
            binSize = Math.max(spacing, Math.max(grid.width(), grid.height()) / 384.);
            width = Math.max(1, (int) Math.ceil(grid.width() / binSize));
            height = Math.max(1, (int) Math.ceil(grid.height() / binSize));
            heads = new int[width * height];
            Arrays.fill(heads, -1);
        }

        boolean near(double x, double y) {
            int firstX = Math.max(0, (int) Math.floor((x - spacing) / binSize));
            int lastX = Math.min(width - 1, (int) Math.floor((x + spacing) / binSize));
            int firstY = Math.max(0, (int) Math.floor((y - spacing) / binSize));
            int lastY = Math.min(height - 1, (int) Math.floor((y + spacing) / binSize));
            for (int j = firstY; j <= lastY; j++) for (int i = firstX; i <= lastX; i++) {
                for (int p = heads[j * width + i]; p >= 0; p = next[p]) {
                    double a = xy[p * 2], b = xy[p * 2 + 1];
                    double dx = x - a, dy = y - b;
                    if (dx * dx + dy * dy >= spacingSquared) continue;
                    // Parallel alleys separated by a facade may carry their
                    // own streamline, even when closer than the spacing.
                    if (model.passableGridSegment(x, y, a, b) && walls.clear(x, y, a, b)) return true;
                }
            }
            return false;
        }

        boolean add(float[] path) {
            int wanted = size + path.length / STRIDE;
            if (wanted > MAX_STREAM_VERTICES) return false;
            if (wanted > next.length) {
                int capacity = Math.min(MAX_STREAM_VERTICES, Math.max(wanted, next.length * 2));
                next = Arrays.copyOf(next, capacity);
                xy = Arrays.copyOf(xy, capacity * 2);
            }
            for (int i = 0; i < path.length; i += STRIDE) {
                float x = path[i], y = path[i + 1];
                int col = Math.min(width - 1, (int) (x / binSize));
                int row = Math.min(height - 1, (int) (y / binSize));
                int bin = row * width + col;
                xy[size * 2] = x;
                xy[size * 2 + 1] = y;
                next[size] = heads[bin];
                heads[bin] = size++;
            }
            return true;
        }
    }
}
