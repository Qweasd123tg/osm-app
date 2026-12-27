package app.sloi.map;

import java.util.Arrays;

/** MapLibre 13.8.1 sends the reciprocal of each render interval to the UI thread. */
final class FrameMeter {
    private long[] gaps = new long[512];
    private int count;
    private boolean skipFirst;
    private boolean running;

    synchronized void clear() {
        count = 0;
        running = false;
    }

    synchronized void start() {
        skipFirst = true;
        running = true;
    }

    synchronized void frame(double fps) {
        if (!running || !Double.isFinite(fps) || fps <= 0) return;
        if (skipFirst) {
            // The previous frame could have been rendered before this leg began.
            skipFirst = false;
            return;
        }
        if (count == gaps.length) gaps = Arrays.copyOf(gaps, count * 2);
        gaps[count++] = Math.round(1e9 / fps);
    }

    synchronized void stop() { running = false; }

    synchronized Result result() {
        if (count == 0) throw new IllegalStateException("Нет кадров");
        long[] sorted = Arrays.copyOf(gaps, count);
        Arrays.sort(sorted);
        long elapsed = 0;
        for (long ns : sorted) elapsed += ns;
        return new Result(count, count * 1e9 / elapsed, sorted[count / 2] / 1e6,
            sorted[(int) Math.ceil(count * .95) - 1] / 1e6, elapsed / 1e6);
    }

    record Result(int intervals, double fps, double medianMs, double p95Ms, double durationMs) {}
}
