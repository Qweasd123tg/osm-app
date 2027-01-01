package app.sloi.map;

import android.view.MotionEvent;
import android.view.View;
import android.graphics.PointF;

import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.gestures.MoveGestureDetector;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapView;
import org.maplibre.android.maps.UiSettings;

import java.util.function.Consumer;

import app.sloi.map.NativePairGesture.Mercator;
import app.sloi.map.NativePairGesture.Pose;

/**
 * Owns MapView's two-finger gesture while all ordinary single-finger gestures
 * retain the MapLibre recognizers, including kinetic panning and quick zoom.
 */
final class NativeMapGestures implements View.OnTouchListener {
    private final MapView view;
    private final MapLibreMap map;
    private final UiSettings ui;
    private final float originalMoveThreshold;
    private final Runnable frame = this::onFrame;
    private final NativePanInertia inertia = new NativePanInertia();
    private final MapLibreMap.OnMoveListener moveListener = new MapLibreMap.OnMoveListener() {
        @Override public void onMoveBegin(MoveGestureDetector detector) {
            if (resumed && !captured) inertia.clear();
        }
        @Override public void onMove(MoveGestureDetector detector) {
            MotionEvent event = detector.getCurrentEvent();
            if (!resumed || captured || event == null || event.getPointerCount() != 1
                    || event.getActionMasked() != MotionEvent.ACTION_MOVE) return;
            float density = view.getResources().getDisplayMetrics().density;
            float dx = ui.isHorizontalScrollGesturesEnabled() ? -detector.getLastDistanceX() / density : 0;
            float dy = -detector.getLastDistanceY() / density;
            inertia.record(event.getEventTime(), dx, dy);
            if (dx != 0 || dy != 0) {
                dragged = true;
                clearPress();
            }
        }
        @Override public void onMoveEnd(MoveGestureDetector detector) {}
    };
    private Consumer<Boolean> onActiveChange = active -> {};
    private Runnable onManualInput = () -> {};
    private Consumer<PointF> onTouchDown = point -> {};
    private PointF pressedAt;
    private boolean dragged;
    private boolean flinging;
    private boolean resumed;
    private boolean closed;
    private boolean captured;
    private boolean blocked;
    private boolean releasing;
    private long releasedAt;
    private boolean scheduled;
    private NativePairGesture pair;
    private NativePairGesture.Point releasedPoint;
    private record Pending(Pose pose, Mercator target) {}
    private Pending pending;
    private CameraPosition lastCommitted;

    NativeMapGestures(NativeMapActivity activity, MapLibreMap map) {
        view = activity.mapView();
        this.map = map;
        ui = map.getUiSettings();
        // The classic GL JS pan recognizer uses a three CSS-pixel tolerance.
        // Native uses four dp by default. Keep its recognizer and fling engine
        // but match the classic threshold in physical view coordinates.
        originalMoveThreshold = map.getGesturesManager().getMoveGestureDetector().getMoveThreshold();
        map.getGesturesManager().getMoveGestureDetector()
                .setMoveThreshold(3 * view.getResources().getDisplayMetrics().density);
        map.addOnMoveListener(moveListener);
        view.setOnTouchListener(this);
    }

    void setOnActiveChange(Consumer<Boolean> action) { onActiveChange = action; }
    void setOnManualInput(Runnable action) { onManualInput = action; }
    // A null point cancels the candidate, for example when a finger is
    // dragged beyond the tap tolerance or additional contacts arrive.
    void setOnTouchDown(Consumer<PointF> action) { onTouchDown = action; }
    boolean active() { return captured; }

    void resume() { if (!closed) resumed = true; }

    void pause() {
        // Publish the last valid sample and remove the scheduled frame before
        // returning control to the activity lifecycle.
        reset();
        clearPress();
        inertia.clear();
        dragged = false;
        if (flinging) map.cancelTransitions();
        flinging = false;
        resumed = false;
    }

    void close() {
        if (closed) return;
        pause();
        closed = true;
        map.removeOnMoveListener(moveListener);
        map.getGesturesManager().getMoveGestureDetector().setMoveThreshold(originalMoveThreshold);
        view.setOnTouchListener(null);
    }

    @Override public boolean onTouch(View ignored, MotionEvent event) {
        if (!resumed || closed) return false;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            reset();
            inertia.clear();
            dragged = false;
            onManualInput.run();
            pressedAt = new PointF(event.getX(), event.getY());
            onTouchDown.accept(pressedAt);
            // MapLibre handle one-finger gestures and preserve the original
            // single taps, double taps, long taps, quick zoom and flings.
            return false;
        }

        if (!captured) {
            if (action == MotionEvent.ACTION_CANCEL || event.getPointerCount() > 1
                    || pressMoved(event)) clearPress();
            if (event.getPointerCount() < 2
                    || (!ui.isZoomGesturesEnabled() && !ui.isRotateGesturesEnabled() && !ui.isTiltGesturesEnabled())) {
                if (action == MotionEvent.ACTION_UP && dragged && ui.isScrollGesturesEnabled()
                        && ui.isFlingVelocityAnimationEnabled()) return finishPan(event);
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    pressedAt = null;
                    inertia.clear();
                    dragged = false;
                }
                return false;
            }
            inertia.clear();
            dragged = false;
            // OnTouchListener runs before MapView.onTouchEvent. The native
            // recognizer already saw pointer DOWN, so cancel that sequence
            // directly (calling onTouchEvent avoids redispatch to our listener).
            MotionEvent cancel = MotionEvent.obtain(event);
            try {
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                view.onTouchEvent(cancel);
            } finally {
                cancel.recycle();
            }
            map.cancelAllVelocityAnimations();
            map.cancelTransitions();
            captured = true;
            onActiveChange.accept(true);
            lastCommitted = map.getCameraPosition();
        }

        if (action == MotionEvent.ACTION_CANCEL) {
            reset();
            return true;
        }

        if (!ui.isZoomGesturesEnabled() && !ui.isRotateGesturesEnabled() && !ui.isTiltGesturesEnabled()) {
            discardCamera();
            blocked = true;
            pair = null;
        }
        if (action == MotionEvent.ACTION_UP) {
            // Android can supply the raw position of the second finger a
            // frame later. A late lift with no intervening MOVE is no longer
            // a resampling correction; don't combine it with a stale contact.
            if (releasing && pair != null && releasedPoint != null && event.getEventTime() - releasedAt <= 100) {
                NativePairGesture.Point survivor = find(event, otherId(releasedPoint.id()));
                if (survivor != null) update(releasedPoint, survivor, true);
            }
            reset();
            return true;
        }
        if (action == MotionEvent.ACTION_POINTER_UP) {
            if (!blocked && pair != null && event.getPointerCount() == 2) {
                NativePairGesture.Point a = find(event, pair.firstId());
                NativePairGesture.Point b = find(event, pair.secondId());
                if (a != null && b != null) {
                    update(a, b, true);
                    releasedPoint = point(event, event.getActionIndex());
                    releasedAt = event.getEventTime();
                    releasing = true;
                }
            }
            finishCamera();
            blocked = true;
            if (!releasing) pair = null;
            return true;
        }
        if (blocked || event.getPointerCount() != 2) {
            // A third finger invalidates the remainder of the contact sequence.
            // After one finger lifts, its survivor cannot resume native panning.
            finishCamera();
            blocked = true;
            releasing = false;
            pair = null;
            releasedPoint = null;
            return true;
        }

        if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_MOVE) {
            if (pair == null) {
                pair = NativePairGesture.start(point(event, 0), point(event, 1), pose(camera()));
            } else {
                NativePairGesture.Point a = find(event, pair.firstId());
                NativePairGesture.Point b = find(event, pair.secondId());
                if (a != null && b != null) update(a, b, false);
                else {
                    finishCamera();
                    blocked = true;
                    pair = null;
                }
            }
        }
        return true;
    }

    private boolean pressMoved(MotionEvent event) {
        if (pressedAt == null || event.getPointerCount() != 1) return false;
        float radius = 8 * view.getResources().getDisplayMetrics().density;
        return Math.hypot(event.getX() - pressedAt.x, event.getY() - pressedAt.y) > radius;
    }

    private void clearPress() {
        if (pressedAt == null) return;
        pressedAt = null;
        onTouchDown.accept(null);
    }

    private boolean finishPan(MotionEvent event) {
        clearPress();
        dragged = false;
        NativePanInertia.Fling fling = inertia.release(event.getEventTime());
        LatLng target = null;
        if (fling != null) {
            int[] padding = map.getPadding();
            float density = view.getResources().getDisplayMetrics().density;
            float centerX = (view.getWidth() + padding[0] - padding[2]) / 2f;
            float centerY = (view.getHeight() + padding[1] - padding[3]) / 2f;
            // Preserve the map's geographic projection and its content
            // padding. In a highly tilted view the requested offset may hit
            // the horizon. Keep the SDK fling in that exceptional case.
            try {
                target = map.getProjection().fromScreenLocation(new PointF(
                        centerX - (float) (fling.dx() * density), centerY - (float) (fling.dy() * density)));
            } catch (IllegalArgumentException outsideProjection) {
                return false;
            }
            if (target == null || !Double.isFinite(target.getLatitude())
                    || !Double.isFinite(target.getLongitude()) || Math.abs(target.getLatitude()) > 85.051129) {
                return false;
            }
        }
        // Let the recognizer finish the actual event so it releases its pan
        // and tap state. Only the kinetic continuation is replaced with the
        // classic map's 160 ms inertia window, velocity, and deceleration.
        ui.setFlingVelocityAnimationEnabled(false);
        try {
            view.onTouchEvent(event);
        } finally {
            ui.setFlingVelocityAnimationEnabled(true);
        }
        if (target != null && fling != null) {
            flinging = true;
            map.easeCamera(CameraUpdateFactory.newLatLng(target), (int) fling.duration(),
                    new MapLibreMap.CancelableCallback() {
                        @Override public void onCancel() { flinging = false; }
                        @Override public void onFinish() { flinging = false; }
                    });
        }
        return true;
    }

    private int otherId(int id) { return id == pair.firstId() ? pair.secondId() : pair.firstId(); }

    private NativePairGesture.Point point(MotionEvent event, int index) {
        float density = view.getResources().getDisplayMetrics().density;
        return new NativePairGesture.Point(event.getPointerId(index),
                event.getX(index) / density, event.getY(index) / density);
    }

    private NativePairGesture.Point find(MotionEvent event, int id) {
        int index = event.findPointerIndex(id);
        return index < 0 ? null : point(event, index);
    }

    private CameraPosition camera() {
        CameraPosition current = map.getCameraPosition();
        if (lastCommitted != null && !sameCamera(current, lastCommitted)) {
            // A route/GPS/sheet action or another camera owner superseded our
            // last sample. Never overwrite its target with a stale pose.
            pending = null;
            lastCommitted = current;
        }
        return current;
    }

    private Pose pose(CameraPosition camera) {
        return pending == null ? new Pose(camera.zoom, camera.bearing, camera.tilt) : pending.pose;
    }

    private static boolean sameCamera(CameraPosition a, CameraPosition b) {
        return a == b || (Math.abs(a.zoom - b.zoom) < 1e-7 && Math.abs(a.tilt - b.tilt) < 1e-7
                && Math.abs(NativePairGesture.angleDelta(a.bearing - b.bearing)) < 1e-7
                && a.target != null && b.target != null
                && Math.abs(a.target.getLatitude() - b.target.getLatitude()) < 1e-7
                && Math.abs(NativePairGesture.angleDelta(a.target.getLongitude() - b.target.getLongitude())) < 1e-7
                && java.util.Arrays.equals(a.padding, b.padding));
    }

    private void update(NativePairGesture.Point a, NativePairGesture.Point b, boolean finalSample) {
        CameraPosition camera = camera();
        Pose current = pose(camera);
        NativePairGesture.Limits limits = new NativePairGesture.Limits(map.getMinZoomLevel(), map.getMaxZoomLevel(),
                map.getMinPitch(), map.getMaxPitch(), ui.isZoomGesturesEnabled(), ui.isRotateGesturesEnabled(),
                ui.isTiltGesturesEnabled());
        Pose next = pair.update(a, b, current, limits, finalSample);
        if (next.zoom() == current.zoom() && next.pitch() == current.pitch()
                && NativePairGesture.angleDelta(next.bearing() - current.bearing()) == 0) return;

        NativePairGesture.Pinch pinch = pair.pinch();
        if (pinch != null && current.pitch() != camera.tilt) {
            // The SDK must project both midpoints at the last pitch of the tilt.
            commitCamera();
            camera = camera();
        }
        Mercator target = pending == null ? null : pending.target;
        if (pinch != null && camera.target != null) {
            Mercator center = Mercator.project(camera.target.getLongitude(), camera.target.getLatitude());
            if (center != null) {
                // Both samples use the live projection, even if several transforms
                // are queued. Reconstruct each offset at its own zoom and bearing.
                Mercator from = offset(camera, center, current, pinch.fromX(), pinch.fromY());
                Mercator to = offset(camera, center, next, pinch.toX(), pinch.toY());
                if (from != null && to != null) target = (target == null ? center : target).anchored(from, to);
            }
        }
        pending = new Pending(next, target);
        // The initial update is immediate. Combine subsequent input events into
        // the next display frame. Near world edges every intermediate camera
        // step may clamp its center or zoom, so commit individually there.
        double density = view.getResources().getDisplayMetrics().density;
        double viewMinimum = Math.log(Math.max(view.getWidth(), view.getHeight()) / density / 512) / Math.log(2);
        boolean nearMinimum = next.zoom() < Math.max(map.getMinZoomLevel(), viewMinimum) + 1;
        boolean nearPole = camera.target != null && Math.abs(camera.target.getLatitude()) > 75
                || target != null && Math.abs(target.latitude()) > 75;
        if (finalSample || nearMinimum || nearPole) {
            finishCamera();
        } else if (!scheduled) {
            scheduled = true;
            commitCamera();
            view.postOnAnimation(frame);
        }
    }

    private Mercator offset(CameraPosition camera, Mercator center, Pose pose, double x, double y) {
        float density = view.getResources().getDisplayMetrics().density;
        LatLng point;
        try {
            point = map.getProjection().fromScreenLocation(new PointF((float) (x * density), (float) (y * density)));
        } catch (IllegalArgumentException outsideProjection) {
            return null;
        }
        if (point == null) return null;
        Mercator ground = Mercator.project(point.getLongitude(), point.getLatitude());
        return ground == null ? null : ground.offsetFrom(center, pose.zoom() - camera.zoom, pose.bearing() - camera.bearing);
    }

    private void onFrame() {
        scheduled = false;
        commitCamera();
    }

    private void finishCamera() {
        view.removeCallbacks(frame);
        scheduled = false;
        commitCamera();
    }

    private void discardCamera() {
        view.removeCallbacks(frame);
        scheduled = false;
        pending = null;
    }

    private void commitCamera() {
        if (pending == null) return;
        CameraPosition current = camera();
        Pending update = pending;
        pending = null;
        if (update == null || !view.isAttachedToWindow()) return;
        Pose next = update.pose;
        CameraPosition.Builder builder = new CameraPosition.Builder(current)
                .zoom(next.zoom()).tilt(next.pitch()).bearing(next.bearing());
        if (update.target != null) builder.target(new LatLng(update.target.latitude(), update.target.x()));
        map.moveCamera(CameraUpdateFactory.newCameraPosition(builder.build()));
        lastCommitted = map.getCameraPosition();
    }

    private void reset() {
        finishCamera();
        boolean wasCaptured = captured;
        captured = blocked = releasing = false;
        pair = null;
        releasedPoint = null;
        lastCommitted = null;
        if (wasCaptured) onActiveChange.accept(false);
    }
}
