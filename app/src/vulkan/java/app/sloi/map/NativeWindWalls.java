package app.sloi.map;

import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Local, exact footprint intersections in the solver's cell coordinate system.
 * A spatial index contains only polygons that cover or touch a cell. A full
 * cell at each height is detected during indexing, so samples in streets and interiors
 * do not need to walk polygon edges. Boundary queries preserve narrow or
 * oblique walls and holes that a centre-sampled numerical grid cannot resolve.
 */
final class NativeWindWalls {
    private static final double MAX_HEIGHT = 120;
    private static final double EPS = 1e-8;

    private final int width, height;
    private final Polygon[] polygons;
    private final int[][] cells;
    private final byte[] touched, full;
    private final float[] roofs;
    private final double top;
    private final int sliceBit;
    private final double sliceHeight;

    NativeWindWalls(NativeOutdoorWindSolver.Grid grid,
                    List<NativeOutdoorWindSolver.Footprint> footprints) throws InterruptedException {
        this(grid, footprints, 0);
    }

    NativeWindWalls(NativeOutdoorWindSolver.Grid grid,
                    List<NativeOutdoorWindSolver.Footprint> footprints, int level) throws InterruptedException {
        sliceBit = levelBit(level);
        sliceHeight = NativeOutdoorWindSolver.height(level);
        width = grid.width();
        height = grid.height();
        int size = width * height;
        touched = new byte[size];
        full = new byte[size];
        roofs = new float[size];
        cells = new int[size][];
        var buckets = new IntBucket[size];
        var indexed = new ArrayList<Polygon>();
        int[] seen = new int[size];
        Arrays.fill(seen, -1);
        double highest = NativeOutdoorWindSolver.height(0);

        for (var footprint : footprints) {
            cancelled();
            Polygon polygon = Polygon.from(grid, footprint);
            if (polygon == null || polygon.maxX < 0 || polygon.minX > width
                    || polygon.maxY < 0 || polygon.minY > height) continue;
            int id = indexed.size();
            indexed.add(polygon);
            highest = Math.max(highest, polygon.top);

            // Index all cells touched by an edge, including both sides
            // when it lies exactly on a grid line or touches a corner.
            for (var ring : polygon.rings) {
                int last = ring.x.length - 1;
                for (int i = 0; i < ring.x.length; i++) {
                    if ((i & 1023) == 0) cancelled();
                    indexEdge(buckets, seen, polygon, id, ring.x[last], ring.y[last], ring.x[i], ring.y[i]);
                    last = i;
                }
            }
            // Fill enclosed cells by even-odd scanline intersections. A cell
            // with no indexed edges and its centre inside is fully interior.
            // The same fill covers hole boundaries and separate wind heights.
            double[] intersections = new double[polygon.vertices];
            int firstY = Math.max(0, (int) Math.ceil(polygon.minY - .5));
            int lastY = Math.min(height - 1, (int) Math.floor(polygon.maxY - .5));
            for (int y = firstY; y <= lastY; y++) {
                if ((y & 15) == 0) cancelled();
                int count = 0;
                double line = y + .5;
                for (var ring : polygon.rings) {
                    int last = ring.x.length - 1;
                    for (int i = 0; i < ring.x.length; i++) {
                        double y0 = ring.y[last], y1 = ring.y[i];
                        if ((y0 > line) != (y1 > line)) {
                            intersections[count++] = ring.x[last]
                                + (line - y0) * (ring.x[i] - ring.x[last]) / (y1 - y0);
                        }
                        last = i;
                    }
                }
                Arrays.sort(intersections, 0, count);
                for (int i = 1; i < count; i += 2) {
                    int start = Math.max(0, (int) Math.ceil(intersections[i - 1] - .5));
                    int stop = Math.min(width - 1, (int) Math.floor(intersections[i] - .5));
                    for (int x = start; x <= stop; x++) {
                        indexCell(buckets, seen, polygon, id, y * width + x, true);
                    }
                }
            }
        }

        cancelled();
        for (int i = 0; i < size; i++) {
            if (buckets[i] != null) cells[i] = buckets[i].finish();
        }
        polygons = indexed.toArray(new Polygon[0]);
        top = highest;
    }

    private NativeWindWalls(NativeWindWalls source, int level, int bit) {
        width = source.width;
        height = source.height;
        polygons = source.polygons;
        cells = source.cells;
        touched = source.touched;
        full = source.full;
        roofs = source.roofs;
        top = source.top;
        sliceBit = bit;
        sliceHeight = NativeOutdoorWindSolver.height(level);
    }

    /** Reuse the exact geometry index and all-level occupation masks. */
    NativeWindWalls slice(int level) {
        int bit = levelBit(level);
        return sliceBit == bit ? this : new NativeWindWalls(this, level, bit);
    }

    private static int levelBit(int level) {
        if (level < 0 || level >= NativeOutdoorWindSolver.LEVEL_COUNT)
            throw new IllegalArgumentException("Unavailable wind slice " + level);
        return 1 << level;
    }

    private static void cancelled() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private void indexCell(IntBucket[] buckets, int[] seen, Polygon polygon, int id,
                           int cell, boolean interior) {
        if (seen[cell] == id) return;
        seen[cell] = id;
        if (buckets[cell] == null) buckets[cell] = new IntBucket();
        buckets[cell].add(id);
        touched[cell] |= (byte) polygon.levels;
        if (interior) full[cell] |= (byte) polygon.levels;
        // Round upward to keep this an enclosing bound for ray rejection.
        roofs[cell] = Math.max(roofs[cell], Math.nextUp((float) polygon.top));
    }

    private void indexEdge(IntBucket[] buckets, int[] seen, Polygon polygon, int id,
                           double x0, double y0, double x1, double y1) {
        int first = Math.max(0, (int) Math.floor(Math.min(x0, x1) - EPS));
        int last = Math.min(width - 1, (int) Math.floor(Math.max(x0, x1) + EPS));
        double dx = x1 - x0, dy = y1 - y0;
        for (int x = first; x <= last; x++) {
            double a = 0, b = 1;
            if (dx != 0) {
                double p = (x - EPS - x0) / dx;
                double q = (x + 1 + EPS - x0) / dx;
                a = Math.max(0, Math.min(p, q));
                b = Math.min(1, Math.max(p, q));
            }
            if (a > b) continue;
            double ya = y0 + dy * a, yb = y0 + dy * b;
            int start = Math.max(0, (int) Math.floor(Math.min(ya, yb) - EPS));
            int stop = Math.min(height - 1, (int) Math.floor(Math.max(ya, yb) + EPS));
            for (int y = start; y <= stop; y++) {
                indexCell(buckets, seen, polygon, id, y * width + x, false);
            }
        }
    }

    /** True on or inside a footprint that intersects the selected slice. */
    boolean contains(double x, double y) {
        if (!(x >= 0 && x < width && y >= 0 && y < height)) return false;
        int cell = (int) y * width + (int) x;
        if ((full[cell] & sliceBit) != 0) return true;
        if ((touched[cell] & sliceBit) == 0) return false;
        for (int id : cells[cell]) {
            Polygon p = polygons[id];
            if ((p.levels & sliceBit) != 0 && p.contains(x, y)) return true;
        }
        return false;
    }

    /** One exact horizontal point-in-polygon query per candidate building
     * serves every slice, including underpasses and overhanging structures. */
    int occupiedLevels(double x, double y) {
        if (!(x >= 0 && x < width && y >= 0 && y < height)) return 0;
        int cell = (int)y * width + (int)x;
        int result = Byte.toUnsignedInt(full[cell]);
        int possible = Byte.toUnsignedInt(touched[cell]);
        if (result == possible) return result;
        for (int id : cells[cell]) {
            Polygon shape = polygons[id];
            if ((shape.levels & ~result) == 0 || !shape.contains(x, y)) continue;
            result |= shape.levels;
            if (result == possible) break;
        }
        return result;
    }

    /** Entire horizontal segment at the selected height avoids the modeled solids. */
    boolean clear(double x0, double y0, double x1, double y1) {
        if (!finite(x0, y0, x1, y1)) return false;
        if (polygons.length == 0) return true;
        // Exact indexing marks every cell touched by a wall at this height, even when
        // the solver's cell centre is open. Reject the common empty box cheaply.
        if (x0 >= 0 && y0 >= 0 && x1 >= 0 && y1 >= 0 && x0 < width && x1 < width
                && y0 < height && y1 < height && Math.abs(x0-x1) < 1 && Math.abs(y0-y1) < 1) {
            int a = (int)y0 * width, b = (int)y1 * width, c = (int)x0, d = (int)x1;
            if (((touched[a+c] | touched[a+d] | touched[b+c] | touched[b+d]) & sliceBit) == 0) return true;
        }
        return !intersects(x0, y0, x1, y1, false, 0);
    }

    /**
     * A ray from the selected slice toward the pitched camera intersects a
     * building. Horizontal components are in cells/metre of height gained.
     * A vertical ray can also be obstructed by a roof or an overhang.
     * Buildings above the local model's 120m range are truncated to that range.
     */
    boolean occluded(double x, double y, double towardX, double towardY) {
        if (!finite(x, y, towardX, towardY) || top <= sliceHeight) return false;
        double rise = top - sliceHeight;
        double endX = x + towardX * rise, endY = y + towardY * rise;
        return finite(x, y, endX, endY) && intersects(x, y, endX, endY, true, rise);
    }

    private static boolean finite(double a, double b, double c, double d) {
        return Double.isFinite(a) && Double.isFinite(b) && Double.isFinite(c) && Double.isFinite(d);
    }

    private boolean intersects(double x0, double y0, double x1, double y1, boolean ray, double rise) {
        double dx = x1 - x0, dy = y1 - y0;
        if (!Double.isFinite(dx) || !Double.isFinite(dy)) return !ray;
        double enter = 0, exit = 1;
        // Clip to the local model to keep the traversal bounded even when
        // callers sample outside the current grid or far along a camera ray.
        if (dx == 0) {
            if (x0 < 0 || x0 >= width) return false;
        } else {
            double a = -x0 / dx, b = (width - x0) / dx;
            enter = Math.max(enter, Math.min(a, b));
            exit = Math.min(exit, Math.max(a, b));
        }
        if (dy == 0) {
            if (y0 < 0 || y0 >= height) return false;
        } else {
            double a = -y0 / dy, b = (height - y0) / dy;
            enter = Math.max(enter, Math.min(a, b));
            exit = Math.min(exit, Math.max(a, b));
        }
        if (enter > exit) return false;

        int x = Math.max(0, Math.min(width - 1, (int) Math.floor(x0 + dx * enter)));
        int y = Math.max(0, Math.min(height - 1, (int) Math.floor(y0 + dy * enter)));
        int sx = dx > 0 ? 1 : dx < 0 ? -1 : 0;
        int sy = dy > 0 ? 1 : dy < 0 ? -1 : 0;
        double nextX = sx == 0 ? Double.POSITIVE_INFINITY
            : Math.max(enter, ((sx > 0 ? x + 1 : x) - x0) / dx);
        double nextY = sy == 0 ? Double.POSITIVE_INFINITY
            : Math.max(enter, ((sy > 0 ? y + 1 : y) - y0) / dy);
        double stepX = sx == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dx);
        double stepY = sy == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dy);
        int budget = width + height + 4;
        for (int i = 0; i < budget && x >= 0 && x < width && y >= 0 && y < height; i++) {
            double leave = Math.min(exit, Math.min(nextX, nextY));
            int cell = y * width + x;
            if (hitsCell(cell, x0, y0, dx, dy, enter, leave, ray, rise)) return true;
            if (leave >= exit) return false;
            boolean crossX = nextX <= nextY;
            boolean crossY = nextY <= nextX;
            if (crossX) {
                x += sx;
                nextX += stepX;
            }
            if (crossY) {
                y += sy;
                nextY += stepY;
            }
            enter = leave;
        }
        return false;
    }

    private boolean hitsCell(int cell, double x, double y, double dx, double dy,
                             double enter, double leave, boolean ray, double rise) {
        int[] candidates = cells[cell];
        if (candidates == null) return false;
        if (ray) {
            if (roofs[cell] < sliceHeight + rise * enter) return false;
        } else {
            if ((full[cell] & sliceBit) != 0) return true;
            if ((touched[cell] & sliceBit) == 0) return false;
        }

        for (int id : candidates) {
            Polygon p = polygons[id];
            double a = enter, b = leave;
            if (ray) {
                if (p.top <= sliceHeight || p.base > sliceHeight + rise * leave) continue;
                a = Math.max(a, (p.base - sliceHeight) / rise);
                b = Math.min(b, Math.nextDown((p.top - sliceHeight) / rise));
                if (a > b) continue;
            } else if ((p.levels & sliceBit) == 0) continue;
            if (p.intersects(x + a * dx, y + a * dy, x + b * dx, y + b * dy)) return true;
        }
        return false;
    }

    private static final class IntBucket {
        private int[] data = new int[2];
        private int size;

        void add(int value) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = value;
        }

        int[] finish() { return Arrays.copyOf(data, size); }
    }

    private record Ring(double[] x, double[] y) {}

    private static final class Polygon {
        final Ring[] rings;
        final int vertices;
        final double minX, minY, maxX, maxY, base, top;
        final int levels;

        Polygon(List<Ring> rings, int vertices, double minX, double minY, double maxX, double maxY,
                double base, double top) {
            this.rings = rings.toArray(new Ring[0]);
            this.vertices = vertices;
            this.minX = minX;
            this.minY = minY;
            this.maxX = maxX;
            this.maxY = maxY;
            this.base = base;
            this.top = top;
            int mask = 0;
            for (int z = 0; z < NativeOutdoorWindSolver.LEVEL_COUNT; z++) {
                double h = NativeOutdoorWindSolver.height(z);
                if (base <= h && h < top) mask |= 1 << z;
            }
            levels = mask;
        }

        static Polygon from(NativeOutdoorWindSolver.Grid grid, NativeOutdoorWindSolver.Footprint footprint)
                throws InterruptedException {
            double base = Math.max(0, footprint.base()), top = Math.min(footprint.top(), MAX_HEIGHT);
            if (!Double.isFinite(base) || !Double.isFinite(top) || top <= base
                    || top <= NativeOutdoorWindSolver.height(0)) return null;
            List<Ring> rings = new ArrayList<>(footprint.rings().size());
            int vertices = 0;
            double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
            for (List<Point> path : footprint.rings()) {
                cancelled();
                int count = path.size();
                if (count > 0 && path.get(0).equals(path.get(count - 1))) count--;
                if (count < 3) {
                    if (rings.isEmpty()) return null;
                    continue;
                }
                double[] x = new double[count], y = new double[count];
                for (int i = 0; i < count; i++) {
                    if ((i & 1023) == 0) cancelled();
                    Point p = path.get(i);
                    x[i] = grid.x(p.longitude());
                    y[i] = grid.y(p.latitude());
                    if (!Double.isFinite(x[i]) || !Double.isFinite(y[i])) return null;
                    minX = Math.min(minX, x[i]);
                    minY = Math.min(minY, y[i]);
                    maxX = Math.max(maxX, x[i]);
                    maxY = Math.max(maxY, y[i]);
                }
                rings.add(new Ring(x, y));
                vertices += count;
            }
            return rings.isEmpty() ? null : new Polygon(rings, vertices, minX, minY, maxX, maxY, base, top);
        }

        boolean contains(double x, double y) {
            if (x < minX - EPS || x > maxX + EPS || y < minY - EPS || y > maxY + EPS) return false;
            boolean inside = false;
            for (Ring ring : rings) {
                int last = ring.x.length - 1;
                for (int i = 0; i < ring.x.length; i++) {
                    double x0 = ring.x[last], y0 = ring.y[last], x1 = ring.x[i], y1 = ring.y[i];
                    if (onEdge(x0, y0, x1, y1, x, y)) return true;
                    if ((y0 > y) != (y1 > y) && x < x0 + (y - y0) * (x1 - x0) / (y1 - y0)) {
                        inside = !inside;
                    }
                    last = i;
                }
            }
            return inside;
        }

        boolean intersects(double x0, double y0, double x1, double y1) {
            if (Math.max(x0, x1) < minX - EPS || Math.min(x0, x1) > maxX + EPS
                    || Math.max(y0, y1) < minY - EPS || Math.min(y0, y1) > maxY + EPS) return false;
            if (contains(x0, y0) || contains(x1, y1)) return true;
            for (Ring ring : rings) {
                int last = ring.x.length - 1;
                for (int i = 0; i < ring.x.length; i++) {
                    if (crosses(x0, y0, x1, y1, ring.x[last], ring.y[last], ring.x[i], ring.y[i])) return true;
                    last = i;
                }
            }
            return false;
        }
    }

    private static double cross(double x0, double y0, double x1, double y1, double x, double y) {
        return (x1 - x0) * (y - y0) - (y1 - y0) * (x - x0);
    }

    private static boolean onEdge(double x0, double y0, double x1, double y1, double x, double y) {
        return x >= Math.min(x0, x1) - EPS && x <= Math.max(x0, x1) + EPS
            && y >= Math.min(y0, y1) - EPS && y <= Math.max(y0, y1) + EPS
            && Math.abs(cross(x0, y0, x1, y1, x, y)) <= EPS * (1 + Math.abs(x1 - x0) + Math.abs(y1 - y0));
    }

    private static boolean crosses(double x0, double y0, double x1, double y1,
                                   double a, double b, double c, double d) {
        if (Math.max(x0, x1) < Math.min(a, c) - EPS || Math.min(x0, x1) > Math.max(a, c) + EPS
                || Math.max(y0, y1) < Math.min(b, d) - EPS || Math.min(y0, y1) > Math.max(b, d) + EPS) return false;
        double s0 = cross(x0, y0, x1, y1, a, b), s1 = cross(x0, y0, x1, y1, c, d);
        double t0 = cross(a, b, c, d, x0, y0), t1 = cross(a, b, c, d, x1, y1);
        if (((s0 < 0 && s1 > 0) || (s0 > 0 && s1 < 0))
                && ((t0 < 0 && t1 > 0) || (t0 > 0 && t1 < 0))) return true;
        return onEdge(x0, y0, x1, y1, a, b) || onEdge(x0, y0, x1, y1, c, d)
            || onEdge(a, b, c, d, x0, y0) || onEdge(a, b, c, d, x1, y1);
    }
}
