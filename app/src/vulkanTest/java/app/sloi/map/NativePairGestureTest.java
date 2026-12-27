package app.sloi.map;

import org.junit.Test;

import static org.junit.Assert.*;

public class NativePairGestureTest {
    private static final NativePairGesture.Limits LIMITS = new NativePairGesture.Limits(
            1, 19, 0, 60, true, true, true);
    private static final NativePairGesture.Pose INITIAL = new NativePairGesture.Pose(15, 37, 29);

    private static NativePairGesture.Point[] pair(double radius, double degrees, double centerY) {
        double radians = Math.toRadians(degrees);
        double x = radius * Math.cos(radians);
        double y = radius * Math.sin(radians);
        return new NativePairGesture.Point[] {new NativePairGesture.Point(12, 190 - x, centerY - y),
                new NativePairGesture.Point(54, 190 + x, centerY + y)};
    }

    private static NativePairGesture start(double radius, double degrees, double centerY,
                                           NativePairGesture.Pose pose) {
        NativePairGesture.Point[] points = pair(radius, degrees, centerY);
        return NativePairGesture.start(points[0], points[1], pose);
    }

    private static NativePairGesture.Pose sample(NativePairGesture gesture, NativePairGesture.Pose pose,
                                                 double radius, double degrees, double centerY, boolean release) {
        NativePairGesture.Point[] points = pair(radius, degrees, centerY);
        return gesture.update(points[0], points[1], pose, LIMITS, release);
    }

    private static double log2(double value) { return Math.log(value) / Math.log(2); }

    @Test public void purePinchDiscardsSubthresholdSamples() {
        NativePairGesture gesture = start(65, 37, 420, INITIAL);
        NativePairGesture.Pose subthreshold = sample(gesture, INITIAL, 68, 37, 420, false);
        assertEquals(INITIAL, subthreshold);
        NativePairGesture.Pose zoomed = sample(gesture, subthreshold, 112, 37, 420, false);
        assertEquals(15 + log2(112. / 68), zoomed.zoom(), 1e-8);
        assertEquals(INITIAL.pitch(), zoomed.pitch(), 1e-8);
        assertEquals(INITIAL.bearing(), zoomed.bearing(), 1e-8);
        assertEquals(NativePairGesture.Mode.TRANSFORM, gesture.mode());
    }

    @Test public void simultaneousPinchAndRotationUseWrappedIncrementalAngles() {
        NativePairGesture gesture = start(70, 175, 420, INITIAL);
        NativePairGesture.Pose first = sample(gesture, INITIAL, 100, -175, 420, false);
        NativePairGesture.Point[] second = pair(120, -145, 420);
        // MotionEvent pointer indices can change, but pointer identities remain stable.
        NativePairGesture.Pose rotated = gesture.update(second[1], second[0], first, LIMITS, false);
        assertEquals(15 + log2(120. / 70), rotated.zoom(), 1e-8);
        assertEquals(INITIAL.bearing() - (40 * .85), rotated.bearing(), 1e-8);
        assertEquals(INITIAL.pitch(), rotated.pitch(), 1e-8);
    }

    @Test public void translationHasNoCameraEffect() {
        NativePairGesture.Point[] points = pair(70, 14, 420);
        NativePairGesture gesture = NativePairGesture.start(points[0], points[1], INITIAL);
        NativePairGesture.Point a = new NativePairGesture.Point(points[0].id(), points[0].x() + 55, points[0].y());
        NativePairGesture.Point b = new NativePairGesture.Point(points[1].id(), points[1].x() + 55, points[1].y());
        assertEquals(INITIAL, gesture.update(a, b, INITIAL, LIMITS, false));
        assertEquals(NativePairGesture.Mode.UNDECIDED, gesture.mode());
    }

    @Test public void tiltThenTransformWithoutLiftingEitherFinger() {
        NativePairGesture.Pose flat = new NativePairGesture.Pose(15, 37, 0);
        NativePairGesture gesture = start(70, 30, 420, flat);
        NativePairGesture.Pose tilted = sample(gesture, flat, 70, 30, 330, false);
        assertEquals(40.5, tilted.pitch(), 1e-8);
        assertEquals(flat.zoom(), tilted.zoom(), 1e-8);
        assertEquals(flat.bearing(), tilted.bearing(), 1e-8);
        assertEquals(NativePairGesture.Mode.PITCH, gesture.mode());
        NativePairGesture.Pose transformed = sample(gesture, tilted, 100, 50, 330, false);
        assertEquals(tilted.pitch(), transformed.pitch(), 1e-8);
        assertEquals(flat.zoom() + log2(100. / 70), transformed.zoom(), 1e-8);
        assertEquals(flat.bearing() - 20 * .85, transformed.bearing(), 1e-8);
        assertEquals(NativePairGesture.Mode.TRANSFORM, gesture.mode());
    }

    @Test public void transformCanBecomeTiltAfterLeadingFinger() {
        NativePairGesture.Pose flat = new NativePairGesture.Pose(15, 37, 0);
        NativePairGesture gesture = start(70, 0, 420, flat);
        NativePairGesture.Pose pinch = sample(gesture, flat, 91, 15, 420, false);
        NativePairGesture.Pose first = sample(gesture, pinch, 91, 15, 414, false);
        NativePairGesture.Pose second = sample(gesture, first, 91, 15, 408, false);
        assertEquals(NativePairGesture.Mode.PITCH, gesture.mode());
        assertEquals(.45 * 12, second.pitch(), 1e-8);
        assertEquals(pinch.zoom(), second.zoom(), 1e-8);
        assertEquals(pinch.bearing(), second.bearing(), 1e-8);
    }

    @Test public void clampedZoomLosesExcessMovementAndCanReverse() {
        NativePairGesture.Pose high = new NativePairGesture.Pose(18.8, 0, 10);
        NativePairGesture gesture = start(70, 0, 420, high);
        NativePairGesture.Pose max = sample(gesture, high, 100, 0, 420, false);
        assertEquals(19, max.zoom(), 1e-8);
        NativePairGesture.Pose reverse = sample(gesture, max, 95, 0, 420, false);
        assertEquals(19 + log2(95. / 100), reverse.zoom(), 1e-8);
    }

    @Test public void coincidentAndInvalidContactsPreserveLastValidSample() {
        assertNull(start(0, 0, 420, INITIAL));
        NativePairGesture gesture = start(70, 0, 420, INITIAL);
        NativePairGesture.Pose first = sample(gesture, INITIAL, 40, 0, 420, false);
        assertEquals(first, sample(gesture, first, 0, 0, 420, false));
        NativePairGesture.Point wrong = new NativePairGesture.Point(99, 300, 420);
        assertEquals(first, gesture.update(pair(70, 0, 420)[0], wrong, first, LIMITS, false));
        NativePairGesture.Pose original = sample(gesture, first, 70, 0, 420, false);
        assertEquals(INITIAL.zoom(), original.zoom(), 1e-8);
    }

    @Test public void finalRawCoordinatesCorrectPredictedTransform() {
        NativePairGesture gesture = start(70, 0, 420, INITIAL);
        NativePairGesture.Pose predicted = sample(gesture, INITIAL, 110, 40, 420, false);
        NativePairGesture.Point[] real = pair(100, 34, 420);
        NativePairGesture.Point[] prior = pair(110, 40, 420);
        NativePairGesture.Pose firstRelease = gesture.update(prior[0], real[1], predicted, LIMITS, true);
        NativePairGesture.Pose finalRelease = gesture.update(real[0], real[1], firstRelease, LIMITS, true);
        assertEquals(15 + log2(100. / 70), finalRelease.zoom(), 1e-8);
        assertEquals(INITIAL.bearing() - 34 * .85, finalRelease.bearing(), 1e-8);
        assertEquals(INITIAL.pitch(), finalRelease.pitch(), 1e-8);
        assertNotEquals(firstRelease.zoom(), finalRelease.zoom(), .0001);
    }

    @Test public void finalTiltSampleDoesNotChangeMode() {
        NativePairGesture.Pose flat = new NativePairGesture.Pose(15, 37, 0);
        NativePairGesture gesture = start(70, 0, 420, flat);
        NativePairGesture.Pose tilt = sample(gesture, flat, 70, 0, 330, false);
        NativePairGesture.Pose corrected = sample(gesture, tilt, 90, 30, 320, true);
        assertEquals(NativePairGesture.Mode.PITCH, gesture.mode());
        assertEquals(45, corrected.pitch(), 1e-8);
        assertEquals(15, corrected.zoom(), 1e-8);
        assertEquals(37, corrected.bearing(), 1e-8);
    }
}
