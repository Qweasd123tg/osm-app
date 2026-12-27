package app.sloi.map;

/**
 * Camera math shared with the classic map's map-gestures.js. Points are in
 * density-independent view coordinates. A two-contact gesture never pans.
 */
final class NativePairGesture {
    record Point(int id, double x, double y) {
        Point minus(Point other) { return new Point(id, x - other.x, y - other.y); }
        double length() { return Math.hypot(x, y); }
    }

    record Pose(double zoom, double bearing, double pitch) {}
    record Limits(double minZoom, double maxZoom, double minPitch, double maxPitch,
                  boolean zoom, boolean rotate, boolean tilt) {}
    enum Mode { UNDECIDED, TRANSFORM, PITCH }

    private final Point startA;
    private final Point startB;
    private final double startDistance;
    private final double startAngle;
    private Point previousA;
    private Point previousB;
    private double previousDistance;
    private double previousAngle;
    private double minimumDiameter;
    private double pitch;
    private double pitchOriginY;
    private double pitchDistance;
    private double pitchAngle;
    private double verticalTravel;
    private int verticalSamples;
    private boolean zoomActive;
    private boolean rotateActive;
    private Mode mode = Mode.UNDECIDED;

    static NativePairGesture start(Point a, Point b, Pose pose) {
        return valid(a, b) ? new NativePairGesture(a, b, pose) : null;
    }

    private NativePairGesture(Point a, Point b, Pose pose) {
        startA = previousA = a;
        startB = previousB = b;
        minimumDiameter = pitchDistance = startDistance = previousDistance = distance(a, b);
        pitchAngle = startAngle = previousAngle = angle(a, b);
        pitch = pose.pitch;
        pitchOriginY = midpointY(a, b);
    }

    int firstId() { return startA.id; }
    int secondId() { return startB.id; }
    Mode mode() { return mode; }

    Pose update(Point a, Point b, Pose current, Limits limits, boolean finalSample) {
        if (a == null || b == null) return current;
        if (a.id == startB.id && b.id == startA.id) {
            Point swap = a;
            a = b;
            b = swap;
        }
        if (a.id != startA.id || b.id != startB.id || !valid(a, b)) return current;

        double separation = distance(a, b), direction = angle(a, b);
        // MapLibre GL JS updates its reference vector before the activation
        // threshold. The movement on inactive samples must be discarded.
        minimumDiameter = Math.min(minimumDiameter, separation);
        if (limits.zoom && Math.abs(log2(separation / startDistance)) >= .1) zoomActive = true;
        double rotateThreshold = 4 / (Math.PI * Math.max(1, minimumDiameter)) * 360;
        if (limits.rotate && Math.abs(angleDelta(direction - startAngle)) >= rotateThreshold) rotateActive = true;
        double zoomChange = limits.zoom && zoomActive ? log2(separation / previousDistance) : 0;
        double rotationChange = limits.rotate && rotateActive ? -.85 * angleDelta(direction - previousAngle) : 0;

        Point deltaA = a.minus(startA), deltaB = b.minus(startB);
        Point stepA = a.minus(previousA), stepB = b.minus(previousB);
        double stepDistance = previousDistance, stepAngle = previousAngle;
        previousA = a;
        previousB = b;
        previousDistance = separation;
        previousAngle = direction;

        double dy = (deltaA.y + deltaB.y) / 2;
        double dx = (deltaA.x + deltaB.x) / 2;
        double radialTravel = Math.abs(separation - startDistance);
        double angularTravel = angularDistance(separation, startDistance, direction, startAngle);

        if (mode == Mode.UNDECIDED) {
            boolean togetherVertically = deltaA.y * deltaB.y > 0
                    && Math.min(deltaA.length(), deltaB.length()) > 3
                    && Math.abs(dy) >= 6 && Math.abs(dy) > Math.abs(dx) * 1.2
                    && (coherentVertical(stepA, stepB, .5) || coherentVertical(deltaA, deltaB, .75))
                    && radialTravel < 6 && angularTravel < 6;
            if (limits.tilt && togetherVertically) mode = Mode.PITCH;
            else if (zoomActive || rotateActive) mode = Mode.TRANSFORM;
        }

        if (mode == Mode.TRANSFORM) {
            boolean stableSpan = Math.abs(separation - stepDistance) < 6;
            boolean stableAngle = angularDistance(separation, stepDistance, direction, stepAngle) < 6;
            if (limits.tilt && coherentVertical(stepA, stepB, .5) && stableSpan && stableAngle) {
                double travel = (stepA.y + stepB.y) / 2;
                if (travel * verticalTravel < 0) {
                    verticalSamples = 0;
                    verticalTravel = 0;
                }
                verticalSamples++;
                verticalTravel += travel;
            } else {
                verticalSamples = 0;
                verticalTravel = 0;
            }
            if (!finalSample && verticalSamples >= 2 && Math.abs(verticalTravel) >= 8) {
                mode = Mode.PITCH;
                pitch = current.pitch;
                pitchOriginY = midpointY(a, b) - verticalTravel;
                pitchDistance = separation;
                pitchAngle = direction;
            }
        }

        if (!finalSample && mode == Mode.PITCH && (Math.abs(separation - pitchDistance) > 12
                || angularDistance(separation, pitchDistance, direction, pitchAngle) > 12)) {
            mode = Mode.TRANSFORM;
            verticalSamples = 0;
            verticalTravel = 0;
        }
        if (mode == Mode.PITCH && limits.tilt) {
            double travel = midpointY(a, b) - pitchOriginY;
            return new Pose(current.zoom, current.bearing, clamp(pitch - travel * .45,
                    limits.minPitch, limits.maxPitch));
        }
        if (mode == Mode.TRANSFORM && (zoomChange != 0 || rotationChange != 0)) {
            return new Pose(clamp(current.zoom + zoomChange, limits.minZoom, limits.maxZoom),
                    current.bearing + rotationChange, current.pitch);
        }
        return current;
    }

    private static boolean valid(Point a, Point b) {
        return a != null && b != null && a.id != b.id && Double.isFinite(distance(a, b))
                && distance(a, b) >= 1;
    }

    private static double midpointY(Point a, Point b) { return (a.y + b.y) / 2; }
    private static double distance(Point a, Point b) { return Math.hypot(b.x - a.x, b.y - a.y); }
    private static double angle(Point a, Point b) { return Math.toDegrees(Math.atan2(b.y - a.y, b.x - a.x)); }
    static double angleDelta(double value) { return ((value + 180) % 360 + 360) % 360 - 180; }
    private static double log2(double value) { return Math.log(value) / Math.log(2); }

    private static double angularDistance(double aDistance, double bDistance, double aAngle, double bAngle) {
        return Math.min(aDistance, bDistance) * Math.toRadians(Math.abs(angleDelta(aAngle - bAngle)));
    }

    private static boolean coherentVertical(Point a, Point b, double ratio) {
        return a.y * b.y > 0 && Math.abs(a.y) > Math.abs(a.x) * 1.2
                && Math.abs(b.y) > Math.abs(b.x) * 1.2
                && Math.min(Math.abs(a.y), Math.abs(b.y)) > Math.max(Math.abs(a.y), Math.abs(b.y)) * ratio;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
