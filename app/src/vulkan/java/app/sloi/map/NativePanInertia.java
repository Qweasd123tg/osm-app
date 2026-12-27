package app.sloi.map;

import java.util.ArrayDeque;

/** The classic GL JS pan-inertia formula, using only applied pan deltas. */
final class NativePanInertia {
    private static final long WINDOW_MS = 160;
    private static final double LINEARITY = .3;
    private static final double MAX_SPEED = 1400;
    private static final double DECELERATION = 2500;

    private record Sample(long time, double dx, double dy) {}
    record Fling(double dx, double dy, long duration) {}
    private final ArrayDeque<Sample> samples = new ArrayDeque<>();

    void clear() { samples.clear(); }

    void record(long time, double dx, double dy) {
        prune(time);
        if (!Double.isFinite(dx) || !Double.isFinite(dy) || (dx == 0 && dy == 0)) return;
        if (!samples.isEmpty() && time < samples.peekLast().time()) clear();
        // A time window bounds the work under real input. This extra bound
        // handles a synthetic stream with thousands of samples at one time.
        if (samples.size() == 256) samples.removeFirst();
        samples.addLast(new Sample(time, dx, dy));
    }

    Fling release(long time) {
        prune(time);
        if (samples.size() < 2) {
            clear();
            return null;
        }
        double elapsed = (samples.peekLast().time() - samples.peekFirst().time()) / 1000.0;
        double x = 0, y = 0;
        for (Sample sample : samples) {
            x += sample.dx();
            y += sample.dy();
        }
        clear();
        double distance = Math.hypot(x, y);
        if (elapsed <= 0 || distance == 0 || !Double.isFinite(distance)) return null;
        double speed = Math.min(MAX_SPEED, distance * LINEARITY / elapsed);
        double seconds = speed / (DECELERATION * LINEARITY);
        double offset = speed * seconds / 2;
        long duration = Math.round(seconds * 1000);
        if (duration < 1 || offset < .05) return null;
        return new Fling(x / distance * offset, y / distance * offset, duration);
    }

    private void prune(long now) {
        while (!samples.isEmpty() && now - samples.peekFirst().time() > WINDOW_MS) samples.removeFirst();
    }
}
