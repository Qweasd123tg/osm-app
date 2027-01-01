package app.sloi.map;

import java.util.Arrays;

import static app.sloi.map.NativeOutdoorWindSolver.Field;
import static app.sloi.map.NativeOutdoorWindSolver.Grid;
import static app.sloi.map.NativeOutdoorWindSolver.Scene;
import static app.sloi.map.NativeOutdoorWindSolver.LEVEL_COUNT;
import static app.sloi.map.NativeOutdoorWindSolver.ambientRatio;
import static app.sloi.map.NativeOutdoorWindSolver.height;
import static app.sloi.map.NativeOutdoorWindSolver.thickness;

/** The diagnostic projection from extension 1.1 (wind-field.js in 0.7.26).
 * Retains the same wake, relaxation and pedestrian velocities, and extracts
 * the other horizontal slices from the original eight-layer pressure solve.
 */
final class NativeWindClassic {
    private NativeWindClassic() {}

    // The original wake was four building heights long. Its roof height was
    // capped at 90 m before the upwind sweep; the shared raster now stores up
    // to 125 m, so limit the roof contribution here.
    private static float[] shelter(Grid g, float[] roofs, double u, double v) {
        int w = g.width(), h = g.height();
        float[] wake = new float[w * h];
        boolean xMajor = Math.abs(u) >= Math.abs(v);
        int sx = u >= 0 ? 1 : -1, sy = v >= 0 ? w : -w;
        int stride = xMajor ? sx : sy, cross = xMajor ? sy : sx;
        double forward = Math.max(Math.abs(u), Math.abs(v));
        double mixing = Math.min(Math.abs(u), Math.abs(v)) / forward;
        double decay = .25 * g.cell() / forward;
        int length = xMajor ? w : h, breadth = xMajor ? h : w;
        int first = (sx > 0 ? 0 : w - 1) + (sy > 0 ? 0 : (h - 1) * w);
        for (int i = 1; i < length; i++) {
            int p = first + i * stride;
            for (int j = 0; j < breadth; j++, p += cross) {
                int a = p - stride, b = j == 0 ? a : a - cross;
                double previous = Math.max(Math.min(roofs[a], 90), wake[a]);
                double adjacent = Math.max(Math.min(roofs[b], 90), wake[b]);
                wake[p] = (float) Math.max(0, (1 - mixing) * previous + mixing * adjacent - decay);
            }
        }
        return wake;
    }

    static Field solve(Scene scene, double from, int iterations) throws InterruptedException {
        Grid g = scene.grid();
        int w = g.width(), h = g.height(), size = w * h, length = size * LEVEL_COUNT;
        double bearing = from * (Math.PI / 180);
        double u = -Math.sin(bearing), v = Math.cos(bearing);
        float[][] east = new float[LEVEL_COUNT][size];
        float[][] south = new float[LEVEL_COUNT][size];
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (scene.blocks() == 0) {
            for (int z = 0; z < LEVEL_COUNT; z++) {
                double ambient = ambientRatio(z);
                Arrays.fill(east[z], (float) (u * ambient));
                Arrays.fill(south[z], (float) (v * ambient));
            }
            return NativeOutdoorWindSolver.classicField(scene, east, south);
        }

        float[] wake = shelter(g, scene.roofs(), u, v);
        float[] speed = new float[length], pressure = new float[length];
        float[] up = new float[LEVEL_COUNT], down = new float[LEVEL_COUNT];
        for (int z = 0; z < LEVEL_COUNT; z++) {
            double above = height(z), dz = thickness(z), slope = g.cell() * g.cell() / dz;
            up[z] = (float) (slope / (z < LEVEL_COUNT - 1 ? height(z + 1) - above : dz / 2));
            down[z] = z == 0 ? 0 : (float) (slope / (above - height(z - 1)));
            double ambient = ambientRatio(z);
            int bit = 1 << z;
            for (int p = 0; p < size; p++) {
                if ((scene.solid()[p] & bit) != 0) continue;
                double shade = wake[p] > above ? 1 - Math.sqrt(above / wake[p]) : 0;
                speed[z * size + p] = (float) (ambient * (1 - .85 * shade));
            }
        }

        // Keep the original Float32Array stores, with double arithmetic
        // between them as in JavaScript. The velocity pass overwrites every
        // output cell, so its two planes double as rhs and inverse until then.
        for (int z = 0; z < LEVEL_COUNT; z++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            float[] rhs = east[z], inverse = south[z];
            for (int y = 1; y < h - 1; y++) {
                int i = z * size + y * w + 1;
                for (int x = 1; x < w - 1; x++, i++) {
                    double s = speed[i];
                    if (s == 0) continue;
                    double west = speed[i - 1], right = speed[i + 1];
                    double north = speed[i - w], bottom = speed[i + w];
                    double count = (west > 0 ? 1 : 0) + (right > 0 ? 1 : 0)
                        + (north > 0 ? 1 : 0) + (bottom > 0 ? 1 : 0);
                    if (z > 0 && speed[i - size] != 0) count += down[z];
                    if (z == LEVEL_COUNT - 1 || speed[i + size] != 0) count += up[z];
                    if (count == 0) continue;
                    int cell = i - z * size;
                    rhs[cell] = (float) (.5 * (u * ((west != 0 ? s + west : 0) - (right != 0 ? s + right : 0))
                        + v * ((north != 0 ? s + north : 0) - (bottom != 0 ? s + bottom : 0))));
                    inverse[cell] = (float) (1 / count);
                }
            }
        }
        for (int sweep = 0; sweep < Math.min(28, iterations); sweep++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            for (int z = 0; z < LEVEL_COUNT; z++) {
                double below = down[z], above = z == LEVEL_COUNT - 1 ? 0 : up[z];
                relax(pressure, east[z], south[z], w, h, z * size, below, above);
            }
        }
        for (int z = 0; z < LEVEL_COUNT; z++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            double ambient = ambientRatio(z);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int p = y * w + x, i = z * size + p;
                    double s = speed[i];
                    if (s == 0) {
                        east[z][p] = south[z][p] = Float.NaN;
                        continue;
                    }
                    // The old sample function excluded the outer halo. Give
                    // the shared native representation its ambient velocity.
                    if (x == 0 || y == 0 || x == w - 1 || y == h - 1) {
                        east[z][p] = (float) (u * ambient);
                        south[z][p] = (float) (v * ambient);
                        continue;
                    }
                    double vx = .5 * ((speed[i - 1] != 0 ? .5 * (s + speed[i - 1]) * u + pressure[i - 1] - pressure[i] : 0)
                        + (speed[i + 1] != 0 ? .5 * (s + speed[i + 1]) * u + pressure[i] - pressure[i + 1] : 0));
                    double vy = .5 * ((speed[i - w] != 0 ? .5 * (s + speed[i - w]) * v + pressure[i - w] - pressure[i] : 0)
                        + (speed[i + w] != 0 ? .5 * (s + speed[i + w]) * v + pressure[i] - pressure[i + w] : 0));
                    // Only skip hypot well below the original 2× speed cap.
                    double limit = vx * vx + vy * vy < 3 * ambient * ambient ? 1
                        : Math.max(1, Math.hypot(vx, vy) / (2 * ambient));
                    east[z][p] = (float) (vx / limit);
                    south[z][p] = (float) (vy / limit);
                }
            }
        }
        return NativeOutdoorWindSolver.classicField(scene, east, south);
    }

    /** Same in-place SOR as the row scan. On a diagonal (x+y constant),
     * cells are independent: west and north are already updated, east and
     * south are not. Short row bands keep the working set local. Never
     * reorder the additions, the heights or the Float32 store. */
    private static void relax(float[] pressure, float[] rhs, float[] inverse, int w, int h,
                              int offset, double below, double above) {
        int size = w * h, columns = w - 2;
        final int band = 16;
        for (int y = 1; y < h - 1; y += band) {
            int rows = Math.min(band, h - 1 - y);
            int first = offset + y * w + 1;
            for (int d = 0; d < columns + rows - 1; d++) {
                int begin = Math.max(0, d - columns + 1), end = Math.min(rows, d + 1);
                int i = first + d + begin * (w - 1);
                for (int j = begin; j < end; j++, i += w - 1) {
                    int cell = i - offset;
                    double inv = inverse[cell];
                    if (inv == 0) continue;
                    double sum = rhs[cell] + (double) pressure[i - 1] + pressure[i + 1]
                        + pressure[i - w] + pressure[i + w];
                    if (below != 0) sum += below * pressure[i - size];
                    if (above != 0) sum += above * pressure[i + size];
                    pressure[i] = (float) (pressure[i] + 1.65 * (sum * inv - pressure[i]));
                }
            }
        }
    }
}
