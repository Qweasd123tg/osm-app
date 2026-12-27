package app.sloi.map;

import java.util.Arrays;

/** Screen-space spacing for streamlets, without snapping their positions to a grid. */
final class NativeWindSeparation {
    private static final int LIMIT = NativeOutdoorWindMotion.MAX_TRAILS;
    private final int[] link = new int[LIMIT];
    private final float[] x = new float[LIMIT], y = new float[LIMIT], weight = new float[LIMIT];
    private int[] bins;
    private int columns, rows, size;
    private double radius, cross;

    void begin(int width, int height, float density, boolean arrows) {
        // Bins are at least as wide as the exclusion ellipse. Keep one extra
        // row beyond the screen, so a pan doesn't change spacing at the edge.
        radius = Math.max((arrows ? 25 : 28) * density, Math.max(width, height) / 256.);
        cross = (arrows ? 13 : 7) * density;
        columns = 2 + (int) Math.ceil(width / radius);
        rows = 2 + (int) Math.ceil(height / radius);
        int n = columns * rows;
        if (bins == null || bins.length < n) bins = new int[n];
        else Arrays.fill(bins, 0, n, 0);
        size = 0;
    }

    float opacity(double cx, double cy, double dx, double dy) {
        if (size == 0) return 1;
        double mag = Math.sqrt(dx*dx + dy*dy);
        if (mag < .0001) return 0;
        double ux = dx / mag, uy = dy / mag;
        int col = (int) Math.floor(cx / radius) + 1;
        int row = (int) Math.floor(cy / radius) + 1;
        double mask = 0;
        for (int j = Math.max(0, row-1); j <= Math.min(rows-1, row+1); j++) {
            for (int i = Math.max(0, col-1); i <= Math.min(columns-1, col+1); i++) {
                for (int k = bins[j*columns+i]-1; k >= 0; k = link[k]-1) {
                    double rx = x[k]-cx, ry = y[k]-cy;
                    double a = (ux*rx + uy*ry) / radius, b = (uy*rx - ux*ry) / cross;
                    double d2 = a*a + b*b;
                    if (d2 >= 1) continue;
                    // Continuous opacity, even as a neighbour enters or exits.
                    double t = Math.min(1, (1 - d2) / .84);
                    mask = Math.max(mask, t*t*(3-2*t) * weight[k]);
                }
            }
        }
        return (float) (1 - mask);
    }

    void add(double cx, double cy, float alpha) {
        int col = (int) Math.floor(cx / radius) + 1;
        int row = (int) Math.floor(cy / radius) + 1;
        if (size >= LIMIT || col < 0 || row < 0 || col >= columns || row >= rows) return;
        int index = row * columns + col;
        x[size] = (float) cx;
        y[size] = (float) cy;
        weight[size] = Math.min(1, alpha / .72f);
        link[size] = bins[index];
        bins[index] = ++size;
    }
}
