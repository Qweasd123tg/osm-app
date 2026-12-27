package app.sloi.map;

/** A bounded dash cycle moving downstream on fixed geographic line geometry. */
final class NativeOutdoorWindMotion {
    static final int MAX_TRACKS = 72;
    static final int FRAMES = 24;
    static final long TICK_MS = 83;
    private static final Float[][] PATTERNS = patterns();

    private NativeOutdoorWindMotion() {}

    static int index(long elapsed, double speed) {
        long period = Math.round(Math.max(900, Math.min(3000, 2600 / Math.sqrt(Math.max(.25, speed)))));
        return (int) (Math.floorMod(elapsed, period) * FRAMES / period);
    }

    static Float[] pattern(int index) { return PATTERNS[index]; }

    private static Float[][] patterns() {
        Float[][] result = new Float[FRAMES][];
        float dash = 3f, gap = 9f, cycle = dash + gap;
        for (int i = 0; i < FRAMES; i++) {
            float phase = cycle * i / FRAMES;
            // The first dash shifts forward from the line's start; the portion
            // wrapping across the cycle boundary is drawn as a split dash.
            result[i] = phase <= gap
                ? new Float[]{0f, phase, dash, gap - phase}
                : new Float[]{phase - gap, gap, cycle - phase, 0f};
        }
        return result;
    }
}
