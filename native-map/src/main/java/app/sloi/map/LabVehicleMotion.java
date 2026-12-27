package app.sloi.map;

/** Interpolation between accepted fixes. All clocks used for playback are monotonic. */
final class LabVehicleMotion {
    record Pose(double lon, double lat, double bearing) {}
    private static final double MAX_SPEED_MPS = 40;
    private static final long MAX_FIX_GAP_MS = 120_000;

    static boolean hasBearing(double value) {
        return Double.isFinite(value) && value >= 0 && value < 360;
    }

    static long duration(Pose from, Pose to, long fixGapMs) {
        if (fixGapMs <= 0 || fixGapMs > MAX_FIX_GAP_MS) return 0;
        double dx = (to.lon - from.lon) * Math.cos(Math.toRadians((to.lat + from.lat) / 2));
        double dy = to.lat - from.lat;
        double meters = 111_195 * Math.hypot(dx, dy);
        // Reject jumps and speeds beyond plausible city traffic, allowing GPS noise.
        if (meters > Math.min(1_200, 50 + MAX_SPEED_MPS * fixGapMs / 1000.0)) return 0;
        if (meters < .3 && (!hasBearing(from.bearing) || !hasBearing(to.bearing)
            || Math.abs(turn(from.bearing, to.bearing)) < 1)) return 0;
        return Math.max(700, Math.min(3_500, fixGapMs / 3));
    }

    static Pose at(Pose from, Pose to, long start, long duration, long now) {
        if (duration <= 0 || now >= start + duration) return to;
        double t = Math.max(0, (now - start) / (double) duration);
        double bearing = hasBearing(from.bearing) && hasBearing(to.bearing)
            ? (from.bearing + turn(from.bearing, to.bearing) * t + 360) % 360 : to.bearing;
        return new Pose(from.lon + (to.lon - from.lon) * t,
            from.lat + (to.lat - from.lat) * t, bearing);
    }

    private static double turn(double from, double to) {
        return (to - from + 540) % 360 - 180;
    }
}
