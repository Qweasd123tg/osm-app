package app.sloi.map;

import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Eight-layer diagnostic wind field with empirical wakes and finite-volume mass consistency. */
final class NativeOutdoorWindSolver {
    private static final double METRE = 111320;
    private static final double[] LEVELS = {0, 3.5, 7, 13, 21, 33, 51, 81, 125};
    static final int LEVEL_COUNT = LEVELS.length - 1;
    private static final int N = LEVEL_COUNT;
    private static final double[] CENTRES = new double[N];
    static { for (int z = 0; z < N; z++) CENTRES[z] = (LEVELS[z] + LEVELS[z + 1]) / 2; }

    static double thickness(int level) { return LEVELS[level+1] - LEVELS[level]; }

    /** Height of the modelled slice centre in metres above ground. */
    static double height(int level) { return CENTRES[level]; }

    /** Reference ambient velocity ratio to open wind at the pedestrian height. */
    static double ambientRatio(int level) {
        return Math.log1p(height(level) / .5) / Math.log1p(height(0) / .5);
    }

    record Grid(double lon, double lat, double cell, double dx, double dy, int width, int height) {
        double x(double lng) { return width / 2.0 + wrap(lng - lon) / dx; }
        double y(double latitude) { return height / 2.0 + (lat - latitude) / dy; }
    }
    record Footprint(List<List<Point>> rings, double top, double base) {}
    record Scene(Grid grid, byte[] solid, float[] roofs, int blocks) {}
    record Sample(double east, double south, double ratio, boolean blocked) {}
    /** Caller-owned scratch space for repeated field interpolation during integration. */
    static final class Velocity {
        double east, south, ratio;
    }
    record Field(Grid grid, float[] east, float[] south, int blocks, byte[] solid,
                 float[][] eastLevels, float[][] southLevels, NativeOutdoorWindPressure.Quality quality,
                 boolean[] open, boolean classic) {
        Sample sample(double longitude, double latitude) {
            return sampleGrid(grid.x(longitude), grid.y(latitude));
        }

        // Preserve the original ground slice and its array layout for the
        // renderer and the hot path used by streamline integration.
        float[] eastFaces() { return eastFaces(0); }
        float[] southFaces() { return southFaces(0); }
        float[] eastFaces(int level) {
            if (classic) throw new IllegalStateException("Classic wind uses cell centres");
            return eastLevels[level];
        }
        float[] southFaces(int level) {
            if (classic) throw new IllegalStateException("Classic wind uses cell centres");
            return southLevels[level];
        }

        /** A horizontal rendering field from an existing pressure solution.
         * Elevated views have one level with ratios to open wind at that
         * height. The receiver retains the original full volume. */
        Field slice(int level) {
            if (level == 0) return this;
            if (level < 0 || level >= eastLevels.length)
                throw new IllegalArgumentException("Unavailable wind slice " + level);
            double ambient = ambientRatio(level);
            float[] u = normalized(eastLevels[level], ambient);
            float[] v = normalized(southLevels[level], ambient);
            byte[] occupied = new byte[solid.length];
            int bit = 1 << level;
            for (int p = 0; p < solid.length; p++) {
                occupied[p] = (byte) ((solid[p] & bit) == 0 ? 0 : 1);
            }
            if (classic) return centredField(grid, blocks, occupied, new float[][]{u}, new float[][]{v});
            return horizontalField(grid, blocks, occupied, new float[][]{u}, new float[][]{v}, quality);
        }

        private static float[] normalized(float[] values, double ambient) {
            float[] copy = new float[values.length];
            for (int i = 0; i < values.length; i++) copy[i] = (float) (values[i] / ambient);
            return copy;
        }

        Sample sample(double longitude, double latitude, int level) {
            return sampleGrid(grid.x(longitude), grid.y(latitude), level);
        }

        Sample sampleGrid(double x, double y) { return sampleGrid(x, y, 0); }

        /** Returns the horizontal velocity at one available height; outside is
         * null, a solid cell has blocked=true. The volume uses the ground reference. */
        Sample sampleGrid(double x, double y, int level) {
            if (level < 0 || level >= eastLevels.length || !coversGrid(x, y)) return null;
            if (classic) {
                var out = new Velocity();
                return sampleCentres(x, y, level, out)
                    ? new Sample(out.east, out.south, out.ratio, false) : new Sample(0, 0, 0, true);
            }
            int i = (int) x, j = (int) y;
            if (blocked(i, j, 1 << level)) return new Sample(0, 0, 0, true);
            double fx = x - i, fy = y - j;
            double u = interpolateEast(i, j, fx, fy, level);
            double v = interpolateSouth(i, j, fx, fy, level);
            return new Sample(u, v, magnitude(u, v), false);
        }

        /** Returns false outside the domain or inside a solid, leaving scratch values unused. */
        boolean velocityAt(double x, double y, Velocity out) {
            if (!coversGrid(x, y)) return false;
            if (classic) return sampleCentres(x, y, 0, out);
            int i = (int) x, j = (int) y;
            int w = grid.width, p = j*w+i;
            if ((solid[p] & 1) != 0) return false;
            double fx = x - i, fy = y - j;
            if (open[p]) {
                // Every staggered face in this stencil is open. The interpolant
                // is identical to sampleGrid but avoids repeated boundary tests.
                int a = p+j, b = a + (fy < .5 ? -w-1 : w+1);
                int q = p + (fx < .5 ? -1 : 1);
                double ty = Math.abs(fy-.5), tx = Math.abs(fx-.5);
                float[] eastFaces = eastFaces(), southFaces = southFaces();
                out.east = lerp(lerp(eastFaces[a], eastFaces[b], ty),
                    lerp(eastFaces[a+1], eastFaces[b+1], ty), fx);
                out.south = lerp(lerp(southFaces[p], southFaces[q], tx),
                    lerp(southFaces[p+w], southFaces[q+w], tx), fy);
            } else {
                out.east = interpolateEast(i, j, fx, fy, 0);
                out.south = interpolateSouth(i, j, fx, fy, 0);
            }
            out.ratio = magnitude(out.east, out.south);
            return true;
        }

        boolean coversGrid(double x, double y) {
            if (!classic) return inside(x, y);
            // The legacy bilinear interpolant never reads the outer halo.
            return x >= 1.5 && x < grid.width - 1.5 && y >= 1.5 && y < grid.height - 1.5;
        }

        // wind-field.js samples four neighbouring cell centres. Skip solid
        // neighbours, then renormalize the weights for both map and probe.
        private boolean sampleCentres(double x, double y, int level, Velocity out) {
            float[] u = eastLevels[level], v = southLevels[level];
            int w = grid.width;
            if (!Float.isFinite(u[(int)y*w + (int)x])) return false;
            int i = (int)(x - .5), j = (int)(y - .5);
            double tx = x - .5 - i, ty = y - .5 - j;
            double a = 0, b = 0, weight = 0;
            for (int k = 0; k < 4; k++) {
                int p = (j + (k >> 1))*w + i + (k & 1);
                if (!Float.isFinite(u[p])) continue;
                double f = ((k & 1) != 0 ? tx : 1 - tx) * ((k & 2) != 0 ? ty : 1 - ty);
                a += f * u[p];
                b += f * v[p];
                weight += f;
            }
            if (weight == 0) return false;
            out.east = a / weight;
            out.south = b / weight;
            out.ratio = magnitude(a, b) / weight;
            return true;
        }

        private boolean inside(double x, double y) {
            return x >= 0 && x < grid.width && y >= 0 && y < grid.height;
        }

        private static double magnitude(double u, double v) {
            // Both components originate from float-valued faces in a bounded
            // cell interpolation. Their squares are well within double range.
            return Math.sqrt(u * u + v * v);
        }

        private double interpolateEast(int i, int j, double fx, double fy, int level) {
            // Interpolate each component on its own staggered faces. The
            // normal component goes to exactly zero on a building wall.
            // Smooth the tangential direction between adjacent open faces,
            // without blending a velocity across an intervening solid.
            float[] faces = eastLevels[level];
            int bit = 1 << level;
            return lerp(eastAt(i, j, fy, faces, bit), eastAt(i + 1, j, fy, faces, bit), fx);
        }

        private double interpolateSouth(int i, int j, double fx, double fy, int level) {
            float[] faces = southLevels[level];
            int bit = 1 << level;
            return lerp(southAt(i, j, fx, faces, bit), southAt(i, j + 1, fx, faces, bit), fy);
        }

        private boolean blocked(int x, int y) { return blocked(x, y, 1); }

        private boolean blocked(int x, int y, int bit) {
            return x >= 0 && x < grid.width && y >= 0 && y < grid.height
                && (solid[y * grid.width + x] & bit) != 0;
        }

        private boolean eastOpen(int x, int y, int bit) {
            return y >= 0 && y < grid.height && !blocked(x - 1, y, bit) && !blocked(x, y, bit);
        }

        private boolean southOpen(int x, int y, int bit) {
            return x >= 0 && x < grid.width && !blocked(x, y - 1, bit) && !blocked(x, y, bit);
        }

        private double eastAt(int x, int y, double offset, float[] faces, int bit) {
            if (!eastOpen(x, y, bit)) return 0;
            int stride = grid.width + 1;
            double current = faces[y * stride + x];
            int other = offset < .5 ? y - 1 : y + 1;
            return eastOpen(x, other, bit) ? lerp(current, faces[other * stride + x], Math.abs(offset - .5)) : current;
        }

        private double southAt(int x, int y, double offset, float[] faces, int bit) {
            if (!southOpen(x, y, bit)) return 0;
            int stride = grid.width;
            double current = faces[y * stride + x];
            int other = offset < .5 ? x - 1 : x + 1;
            return southOpen(other, y, bit) ? lerp(current, faces[y * stride + other], Math.abs(offset - .5)) : current;
        }

        private static double lerp(double a, double b, double t) {
            return a + (b - a) * t;
        }

        /** Grid collision check for geographic streamlines, including thin one-cell obstacles. */
        boolean passableSegment(double lon0, double lat0, double lon1, double lat1) {
            double x0 = grid.x(lon0);
            // Use the shortest longitude interval even when crossing 180 degrees.
            double x1 = x0 + wrap(lon1 - lon0) / grid.dx;
            return passableGridSegment(x0, grid.y(lat0), x1, grid.y(lat1));
        }

        /** Traverse all cells touched by a segment. Outside the modeled grid remains ambient. */
        boolean passableGridSegment(double x0, double y0, double x1, double y1) {
            if (!Double.isFinite(x0) || !Double.isFinite(y0)
                    || !Double.isFinite(x1) || !Double.isFinite(y1)) return false;
            double dx = x1 - x0, dy = y1 - y0;
            if (!Double.isFinite(dx) || !Double.isFinite(dy)) return false;
            if (blocks == 0) return true;
            // An RK2 step in an open 3×3 stencil cannot leave that stencil.
            if (Math.abs(dx) < 1 && Math.abs(dy) < 1 && inside(x0, y0)
                    && open[(int)y0 * grid.width + (int)x0]) return true;
            // Clip to the finite modeled region before DDA traversal. This
            // keeps runtime bounded even for a geographic segment far outside
            // our local scene. Terrain outside the domain is handled by the
            // caller's ambient flow.
            double enter = 0, exit = 1;
            if (dx == 0) {
                if (x0 < 0 || x0 >= grid.width) return true;
            } else {
                double a = -x0 / dx, b = (grid.width - x0) / dx;
                enter = Math.max(enter, Math.min(a, b));
                exit = Math.min(exit, Math.max(a, b));
            }
            if (dy == 0) {
                if (y0 < 0 || y0 >= grid.height) return true;
            } else {
                double a = -y0 / dy, b = (grid.height - y0) / dy;
                enter = Math.max(enter, Math.min(a, b));
                exit = Math.min(exit, Math.max(a, b));
            }
            if (enter > exit) return true;
            double lastX = Math.max(0, Math.min(Math.nextDown((double) grid.width), x0 + dx * exit));
            double lastY = Math.max(0, Math.min(Math.nextDown((double) grid.height), y0 + dy * exit));
            x0 = Math.max(0, Math.min(Math.nextDown((double) grid.width), x0 + dx * enter));
            y0 = Math.max(0, Math.min(Math.nextDown((double) grid.height), y0 + dy * enter));
            int x = (int) x0, y = (int) y0, endX = (int) lastX, endY = (int) lastY;
            int sx = Integer.compare(endX, x), sy = Integer.compare(endY, y);
            double tx = sx == 0 ? Double.POSITIVE_INFINITY : ((sx > 0 ? x + 1 : x) - x0) / dx;
            double ty = sy == 0 ? Double.POSITIVE_INFINITY : ((sy > 0 ? y + 1 : y) - y0) / dy;
            double stepX = sx == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dx);
            double stepY = sy == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dy);
            int budget = grid.width + grid.height + 2;
            while (budget-- > 0) {
                if (blocked(x, y)) return false;
                if (x == endX && y == endY) return true;
                if (Math.abs(ty - tx) <= 1e-10) {
                    // Crossing a corner shared by solids is also blocked.
                    if (blocked(x + sx, y) || blocked(x, y + sy)) return false;
                    x += sx;
                    y += sy;
                    tx += stepX;
                    ty += stepY;
                } else if (tx < ty) {
                    x += sx;
                    tx += stepX;
                } else {
                    y += sy;
                    ty += stepY;
                }
                // An axis that reached the destination cannot step further.
                if (x == endX) tx = Double.POSITIVE_INFINITY;
                if (y == endY) ty = Double.POSITIVE_INFINITY;
            }
            return false;
        }
    }

    private static double wrap(double n) { return n - 360 * Math.floor((n + 180) / 360); }

    static Grid grid(double lon, double lat, double width, double height, int budget) {
        double cell = Math.max(1.25, Math.max(width, height) / budget);
        return new Grid(wrap(lon), lat, cell, cell / (METRE * Math.max(.01, Math.cos(Math.toRadians(lat)))),
            cell / METRE, Math.max(12, (int) Math.ceil(width / cell)), Math.max(12, (int) Math.ceil(height / cell)));
    }

    static Scene raster(Grid g, List<Footprint> footprints) throws InterruptedException {
        int w = g.width, h = g.height;
        byte[] solid = new byte[w * h];
        float[] roofs = new float[w * h];
        List<List<Double>> rows = new ArrayList<>(h);
        for (int y = 0; y < h; y++) rows.add(new ArrayList<>());
        int blocks = 0;
        for (Footprint f : footprints) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            int bits = 0;
            for (int z = 0; z < N; z++) if (CENTRES[z] >= f.base && CENTRES[z] < f.top) bits |= 1 << z;
            if (bits == 0) continue;
            int start = h, stop = 0;
            for (List<Point> ring : f.rings) {
                if (ring.size() < 3) continue;
                Point end = ring.get(ring.size() - 1);
                double x0 = g.x(end.longitude()), y0 = g.y(end.latitude());
                for (Point vertex : ring) {
                    double x1 = g.x(vertex.longitude()), y1 = g.y(vertex.latitude());
                    int a = Math.max(0, (int) Math.ceil(Math.min(y0, y1) - .5));
                    int b = Math.min(h, (int) Math.ceil(Math.max(y0, y1) - .5));
                    if (a < b) {
                        start = Math.min(start, a); stop = Math.max(stop, b);
                        double slope = (x1 - x0) / (y1 - y0);
                        for (int y = a; y < b; y++) rows.get(y).add(x0 + (y + .5 - y0) * slope);
                    }
                    x0 = x1; y0 = y1;
                }
            }
            for (int y = start; y < stop; y++) {
                List<Double> xs = rows.get(y);
                Collections.sort(xs);
                for (int j = 1; j < xs.size(); j += 2) {
                    int a = Math.max(0, (int) Math.ceil(xs.get(j - 1) - .5));
                    int b = Math.min(w, (int) Math.ceil(xs.get(j) - .5));
                    for (int x = a; x < b; x++) {
                        int p = y * w + x;
                        if (solid[p] == 0) blocks++;
                        solid[p] |= (byte) bits;
                        if ((bits & 1) != 0) roofs[p] = Math.max(roofs[p], (float) Math.min(f.top, LEVELS[N]));
                    }
                }
                xs.clear();
            }
        }
        return new Scene(g, solid, roofs, blocks);
    }

    // A single upwind sweep changes its stencil abruptly at each diagonal.
    // Cross-fade the two discretizations only within 2.43 degrees of that boundary.
    private static float[] shelter(Grid g, float[] roofs, double u, double v) {
        double delta = Math.abs(u) - Math.abs(v);
        double blend = .06;
        if (delta >= blend) return shelterSweep(g, roofs, u, v, true);
        if (delta <= -blend) return shelterSweep(g, roofs, u, v, false);
        float[] a = shelterSweep(g, roofs, u, v, true);
        float[] b = shelterSweep(g, roofs, u, v, false);
        double t = (delta + blend) / (2 * blend);
        t = t * t * (3 - 2 * t);
        for (int i = 0; i < a.length; i++) a[i] = (float)(a[i] * t + b[i] * (1 - t));
        return a;
    }

    private static float[] shelterSweep(Grid g, float[] roofs, double u, double v, boolean xMajor) {
        int w = g.width, h = g.height;
        float[] wake = new float[w * h];
        int sx = u >= 0 ? 1 : -1, sy = v >= 0 ? w : -w;
        int stride = xMajor ? sx : sy, cross = xMajor ? sy : sx;
        double forward = Math.abs(xMajor ? u : v);
        double mixing = Math.min(1, Math.abs(xMajor ? v : u) / forward), decay = .25 * g.cell / forward;
        int length = xMajor ? w : h, breadth = xMajor ? h : w;
        int first = (sx > 0 ? 0 : w - 1) + (sy > 0 ? 0 : (h - 1) * w);
        for (int i = 1; i < length; i++) {
            int p = first + i * stride;
            for (int j = 0; j < breadth; j++, p += cross) {
                int a = p - stride;
                double center = Math.max(roofs[a], wake[a]);
                double left = j > 0 ? Math.max(roofs[a - cross], wake[a - cross]) : 0;
                double right = j + 1 < breadth ? Math.max(roofs[a + cross], wake[a + cross]) : 0;
                double left2 = j > 1 ? Math.max(roofs[a - 2 * cross], wake[a - 2 * cross]) : 0;
                // Advection along the incident direction, with a small
                // transverse diffusion to spread the empirical wake instead
                // of treating each downwind strip as completely independent.
                double middle = (1 - mixing) * center + mixing * left;
                double minus = (1 - mixing) * left + mixing * left2;
                double plus = (1 - mixing) * right + mixing * center;
                wake[p] = (float) Math.max(0, .84 * middle + .08 * (minus + plus) - decay);
            }
        }
        return wake;
    }

    static Field solve(Scene scene, double from, int iterations) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        Grid g = scene.grid;
        int w = g.width, h = g.height, size = w * h;
        double bearing = Math.toRadians(from);
        double u = -Math.sin(bearing), v = Math.cos(bearing);
        NativeOutdoorWindPressure.Ground ground;
        if (scene.blocks == 0) {
            float[][] eastLevels = new float[N][(w + 1) * h];
            float[][] southLevels = new float[N][w * (h + 1)];
            for (int z = 0; z < N; z++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                double ambient = ambientRatio(z);
                Arrays.fill(eastLevels[z], (float) (u * ambient));
                Arrays.fill(southLevels[z], (float) (v * ambient));
            }
            ground = new NativeOutdoorWindPressure.Ground(eastLevels, southLevels,
                new NativeOutdoorWindPressure.Quality(0, 0, 0, 0));
        } else {
            float[] wake = shelter(g, scene.roofs, u, v);
            float[] speed = new float[size * N], mobility = new float[size * N];
            for (int z = 0; z < N; z++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                double height = CENTRES[z];
                double ambient = ambientRatio(z);
                int bit = 1 << z;
                for (int p = 0; p < size; p++) {
                    if ((scene.solid[p] & bit) != 0) continue;
                    double shade = wake[p] > height ? 1 - Math.sqrt(height / wake[p]) : 0;
                    int index = z * size + p;
                    mobility[index] = (float) (1 - .85 * shade);
                    speed[index] = (float) ambient * mobility[index];
                }
            }
            ground = NativeWindProjection.solve(g, LEVELS, speed, mobility, u, v, iterations);
        }
        return horizontalField(g, scene.blocks, scene.solid, ground.eastLevels(), ground.southLevels(), ground.quality());
    }

    private static Field horizontalField(Grid g, int blocks, byte[] solid, float[][] eastLevels,
                                         float[][] southLevels, NativeOutdoorWindPressure.Quality quality) {
        int w = g.width, h = g.height;
        float[] east = new float[w * h], south = new float[w * h];
        float[] eastFaces = eastLevels[0], southFaces = southLevels[0];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = y * w + x;
                if ((solid[p] & 1) != 0) {
                    east[p] = south[p] = Float.NaN;
                    continue;
                }
                int face = y * (w + 1) + x;
                east[p] = .5f * (eastFaces[face] + eastFaces[face + 1]);
                south[p] = .5f * (southFaces[p] + southFaces[p + w]);
            }
        }
        return new Field(g, east, south, blocks, solid, eastLevels, southLevels, quality, openStencil(g, solid), false);
    }

    static Field classicField(Scene scene, float[][] east, float[][] south) {
        return centredField(scene.grid, scene.blocks, scene.solid, east, south);
    }

    private static Field centredField(Grid grid, int blocks, byte[] solid, float[][] east, float[][] south) {
        // Pressure residual diagnostics are specific to the staggered projection.
        return new Field(grid, east[0], south[0], blocks, solid, east, south, null, openStencil(grid, solid), true);
    }

    private static boolean[] openStencil(Grid grid, byte[] s) {
        int w = grid.width, h = grid.height;
        boolean[] open = new boolean[w*h];
        for (int y = 1; y < h-1; y++) {
            int previous = 1, middle = 1;
            for (int x = 0, i = y*w; x < w; x++, i++) {
                int current = (s[i-w] | s[i] | s[i+w]) & 1;
                if (x >= 2) open[i-1] = (previous | middle | current) == 0;
                previous = middle;
                middle = current;
            }
        }
        return open;
    }
}
