package app.sloi.map;

import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Native port of wind-field.js. Eight staggered vertical layers, qualitative diagnostic projection. */
final class NativeOutdoorWindSolver {
    private static final double METRE = 111320;
    private static final double[] LEVELS = {0, 3.5, 7, 13, 21, 33, 51, 81, 125};
    private static final int N = LEVELS.length - 1;
    private static final double[] CENTRES = new double[N];
    static { for (int z = 0; z < N; z++) CENTRES[z] = (LEVELS[z] + LEVELS[z + 1]) / 2; }

    record Grid(double lon, double lat, double cell, double dx, double dy, int width, int height) {
        double x(double lng) { return width / 2.0 + wrap(lng - lon) / dx; }
        double y(double latitude) { return height / 2.0 + (lat - latitude) / dy; }
    }
    record Footprint(List<List<Point>> rings, double top, double base) {}
    record Scene(Grid grid, byte[] solid, float[] roofs, int blocks) {}
    record Sample(double east, double south, double ratio, boolean blocked) {}
    record Field(Grid grid, float[] east, float[] south, int blocks) {
        Sample sample(double longitude, double latitude) {
            double x = grid.x(longitude), y = grid.y(latitude);
            if (!Double.isFinite(x) || !Double.isFinite(y) || x < 1.5 || x >= grid.width - 1.5
                    || y < 1.5 || y >= grid.height - 1.5) return null;
            if (!Float.isFinite(east[(int) y * grid.width + (int) x])) return new Sample(0, 0, 0, true);
            int i = (int) Math.floor(x - .5), j = (int) Math.floor(y - .5);
            double tx = x - .5 - i, ty = y - .5 - j;
            double a = 0, b = 0, weight = 0;
            for (int k = 0; k < 4; k++) {
                int index = (j + (k >> 1)) * grid.width + i + (k & 1);
                if (!Float.isFinite(east[index])) continue;
                double f = ((k & 1) != 0 ? tx : 1 - tx) * ((k & 2) != 0 ? ty : 1 - ty);
                a += f * east[index]; b += f * south[index]; weight += f;
            }
            return weight == 0 ? new Sample(0, 0, 0, true)
                : new Sample(a / weight, b / weight, Math.hypot(a, b) / weight, false);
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
                        if ((bits & 1) != 0) roofs[p] = Math.max(roofs[p], (float) Math.min(f.top, 90));
                    }
                }
                xs.clear();
            }
        }
        return new Scene(g, solid, roofs, blocks);
    }

    private static float[] shelter(Grid g, float[] roofs, double u, double v) {
        int w = g.width, h = g.height;
        float[] wake = new float[w * h];
        boolean xMajor = Math.abs(u) >= Math.abs(v);
        int sx = u >= 0 ? 1 : -1, sy = v >= 0 ? w : -w;
        int stride = xMajor ? sx : sy, cross = xMajor ? sy : sx;
        double forward = Math.max(Math.abs(u), Math.abs(v));
        double mixing = Math.min(Math.abs(u), Math.abs(v)) / forward, decay = .25 * g.cell / forward;
        int length = xMajor ? w : h, breadth = xMajor ? h : w;
        int first = (sx > 0 ? 0 : w - 1) + (sy > 0 ? 0 : (h - 1) * w);
        for (int i = 1; i < length; i++) {
            int p = first + i * stride;
            for (int j = 0; j < breadth; j++, p += cross) {
                int a = p - stride, b = j != 0 ? a - cross : a;
                wake[p] = (float) Math.max(0, (1 - mixing) * Math.max(roofs[a], wake[a])
                    + mixing * Math.max(roofs[b], wake[b]) - decay);
            }
        }
        return wake;
    }

    static Field solve(Scene scene, double from, int iterations) throws InterruptedException {
        Grid g = scene.grid;
        int w = g.width, h = g.height, size = w * h, length = size * N;
        double a = Math.toRadians(from), u = -Math.sin(a), v = Math.cos(a);
        float[] east = new float[size], south = new float[size];
        Field result = new Field(g, east, south, scene.blocks);
        if (scene.blocks == 0) {
            Arrays.fill(east, (float) u); Arrays.fill(south, (float) v); return result;
        }
        float[] wake = shelter(g, scene.roofs, u, v);
        float[] speed = new float[length], pressure = new float[length], rhs = new float[length], inverse = new float[length];
        float[] up = new float[N], down = new float[N];
        for (int z = 0; z < N; z++) {
            double above = CENTRES[z], dz = LEVELS[z + 1] - LEVELS[z], slope = g.cell * g.cell / dz;
            up[z] = (float) (slope / (z < N - 1 ? CENTRES[z + 1] - above : dz / 2));
            down[z] = z == 0 ? 0 : (float) (slope / (above - CENTRES[z - 1]));
            double ambient = Math.log1p(above / .5) / Math.log1p(CENTRES[0] / .5);
            int bit = 1 << z;
            for (int p = 0; p < size; p++) {
                if ((scene.solid[p] & bit) != 0) continue;
                double shade = wake[p] > above ? 1 - Math.sqrt(above / wake[p]) : 0;
                speed[z * size + p] = (float) (ambient * (1 - .85 * shade));
            }
        }
        for (int z = 0; z < N; z++) {
            for (int y = 1; y < h - 1; y++) {
                int i = z * size + y * w + 1;
                for (int x = 1; x < w - 1; x++, i++) {
                    float s = speed[i];
                    if (s == 0) continue;
                    float west = speed[i - 1], right = speed[i + 1], north = speed[i - w], bottom = speed[i + w];
                    float count = (west > 0 ? 1 : 0) + (right > 0 ? 1 : 0) + (north > 0 ? 1 : 0) + (bottom > 0 ? 1 : 0)
                        + (z > 0 && speed[i - size] != 0 ? down[z] : 0)
                        + (z == N - 1 || speed[i + size] != 0 ? up[z] : 0);
                    if (count == 0) continue;
                    rhs[i] = (float) (.5 * (u * ((west != 0 ? s + west : 0) - (right != 0 ? s + right : 0))
                        + v * ((north != 0 ? s + north : 0) - (bottom != 0 ? s + bottom : 0))));
                    inverse[i] = 1 / count;
                }
            }
        }
        for (int sweep = 0; sweep < Math.min(28, iterations); sweep++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            for (int z = 0; z < N; z++) {
                float below = down[z], above = z == N - 1 ? 0 : up[z];
                for (int y = 1; y < h - 1; y++) {
                    int i = z * size + y * w + 1;
                    for (int x = 1; x < w - 1; x++, i++) {
                        float inv = inverse[i];
                        if (inv == 0) continue;
                        double sum = rhs[i] + (double) pressure[i - 1] + pressure[i + 1] + pressure[i - w] + pressure[i + w];
                        if (below != 0) sum += below * (double) pressure[i - size];
                        if (above != 0) sum += above * (double) pressure[i + size];
                        pressure[i] += (float) (1.65 * (sum * inv - pressure[i]));
                    }
                }
            }
        }
        for (int y = 1; y < h - 1; y++) {
            for (int i = y * w + 1; i < (y + 1) * w - 1; i++) {
                float s = speed[i];
                if (s == 0) { east[i] = south[i] = Float.NaN; continue; }
                double x = .5 * ((speed[i - 1] != 0 ? .5 * (s + speed[i - 1]) * u + pressure[i - 1] - pressure[i] : 0)
                    + (speed[i + 1] != 0 ? .5 * (s + speed[i + 1]) * u + pressure[i] - pressure[i + 1] : 0));
                double z = .5 * ((speed[i - w] != 0 ? .5 * (s + speed[i - w]) * v + pressure[i - w] - pressure[i] : 0)
                    + (speed[i + w] != 0 ? .5 * (s + speed[i + w]) * v + pressure[i] - pressure[i + w] : 0));
                double limit = Math.max(1, Math.hypot(x, z) / 2);
                east[i] = (float) (x / limit); south[i] = (float) (z / limit);
            }
        }
        return result;
    }
}
