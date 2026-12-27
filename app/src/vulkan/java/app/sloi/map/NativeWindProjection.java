package app.sloi.map;

/** JNI entry for the same finite-volume projection as NativeOutdoorWindPressure. */
final class NativeWindProjection {
    private static final int MAX_SIDE = 256, MAX_LEVELS = 17, MAX_CELLS = 256 * 256 * 8;
    private static volatile boolean available = load();

    private NativeWindProjection() {}

    private static boolean load() {
        try {
            System.loadLibrary("sloi_layers");
            return true;
        } catch (LinkageError unavailable) {
            return false;
        }
    }

    private static native boolean projectNative(int width, int height, double cell, double[] levels,
        float[] speed, float[] mobility, double east, double south, int iterations, Thread owner,
        float[] outputEast, float[] outputSouth, double[] outputQuality);

    static boolean available() { return available; }

    static NativeOutdoorWindPressure.Ground solveNative(NativeOutdoorWindSolver.Grid grid,
            double[] levels, float[] speed, float[] mobility, double east, double south, int iterations)
            throws InterruptedException {
        Thread owner = Thread.currentThread();
        if (owner.isInterrupted()) throw new InterruptedException();
        if (!available) return null;
        int w = grid.width(), h = grid.height();
        if (w <= 0 || h <= 0 || w > MAX_SIDE || h > MAX_SIDE || levels.length < 2
                || levels.length > MAX_LEVELS || iterations < 0 || iterations > 128) return null;
        int count = w * h * (levels.length - 1);
        if (count > MAX_CELLS || speed.length != count || mobility.length != count) return null;

        float[] u = new float[(w + 1) * h], v = new float[w * (h + 1)];
        double[] quality = new double[4];
        try {
            boolean result = projectNative(w, h, grid.cell(), levels, speed, mobility, east, south,
                iterations, owner, u, v, quality);
            if (owner.isInterrupted()) throw new InterruptedException();
            if (!result) return null;
            var q = new NativeOutdoorWindPressure.Quality((int) quality[0], quality[1], quality[2], quality[3]);
            return new NativeOutdoorWindPressure.Ground(u, v, q);
        } catch (LinkageError unavailable) {
            available = false;
            return null;
        }
    }

    static NativeOutdoorWindPressure.Ground solve(NativeOutdoorWindSolver.Grid grid,
            double[] levels, float[] speed, float[] mobility, double east, double south, int iterations)
            throws InterruptedException {
        var field = solveNative(grid, levels, speed, mobility, east, south, iterations);
        return field != null ? field
            : new NativeOutdoorWindPressure(grid, levels, speed, mobility, east, south).solve(iterations);
    }
}
