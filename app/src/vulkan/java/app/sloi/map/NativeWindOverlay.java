package app.sloi.map;

import org.maplibre.android.maps.Style;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;

import static app.sloi.map.NativeOutdoorWindField.Reading;
import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeWindMesh.Mode;

/** A transparent, hardware-accelerated map overlay, separate from labels and touch handling. */
final class NativeWindOverlay extends View implements NativeWindMesh.Sink {
    private static final long ENTER_MS = 230;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path pointer = new Path();
    private final float density;
    private final NativeWindBackdrop backdrop;
    private final NativeWindPin pin = new NativeWindPin();
    private Style style;
    private boolean nativePin, gesture, queued;
    private final Runnable prepare = this::prepareGround;
    private NativeWindMesh mesh, previousMesh;
    private Result data, previous;
    private Reading reading;
    private NativeWindViewport view;
    private Mode mode = Mode.FLOW;
    private Canvas target;
    private boolean animate, night, volumes, active, realtime;
    private long changed;
    private final Clock clock = new Clock();
    private float probeX, probeY;
    private double probeAngle;
    private double probeLon, probeLat;
    private NativeOutdoorWindMotion.Trail selected;
    private Result traced;
    private boolean probe;
    private int probeBand;

    /** Travel in metres. Camera gestures change projection, not simulation time. */
    static final class Clock {
        private long last;
        private double metres;

        void pause() { last = 0; }

        double advance(long frame, Result data, Reading reading, boolean realtime, double metresPerDp) {
            double dt = last == 0 ? 0 : Math.min(.08, Math.max(0, (frame - last) * .001));
            last = frame;
            boolean slice = data.local() || data.level() > 0;
            double open = slice ? reading.atLevel(data.level(), 1) : reading.speed();
            double displaySpeed = slice ? open / NativeOutdoorWindField.PEDESTRIAN : reading.speed();
            double rate = realtime ? open : Math.min(65, 13.3 * Math.sqrt(displaySpeed)) * metresPerDp;
            metres += dt * rate;
            return metres;
        }
    }

    NativeWindOverlay(Context context) {
        super(context);
        backdrop = new NativeWindBackdrop(this::groundReady);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setFocusable(false);
        setClickable(false);
        setVisibility(GONE);
        density = getResources().getDisplayMetrics().density;
        // HW Canvas.drawVertices first became available on API 29.
        if (Build.VERSION.SDK_INT < 29) setLayerType(LAYER_TYPE_SOFTWARE, null);
        pointer.moveTo(-7 * density, 0);
        pointer.lineTo(7 * density, 0);
        pointer.moveTo(1 * density, -6 * density);
        pointer.lineTo(7 * density, 0);
        pointer.lineTo(1 * density, 6 * density);
    }

    void attach(Style next) {
        if (style == next) return;
        style = next;
        pin.detach();
        nativePin = false;
        backdrop.attach(next);
    }

    void close() {
        clear();
        backdrop.close();
        pin.detach();
    }

    void gesture(boolean moving) {
        if (gesture == moving) return;
        gesture = moving;
        if (moving) finishTransition();
        updateVisibility();
    }

    private boolean motionEnabled() {
        return animate && mode != Mode.ARROWS && ValueAnimator.areAnimatorsEnabled();
    }

    private void prepareGround() {
        queued = false;
        if (style != null && view != null && active && !gesture)
            backdrop.update(data, reading, mode, night, motionEnabled(), selected, view.zoom, density);
    }

    private void groundReady() {
        finishTransition();
        invalidate();
    }

    void camera(NativeWindViewport camera, boolean buildings) {
        if (camera == view && buildings == volumes) return;
        view = camera;
        volumes = buildings;
        if (data != null || probe) invalidate();
    }

    boolean showing(Result field) { return data == field; }

    private NativeWindMesh.Pass canvasPass(boolean motion) {
        if (reading == null || reading.calm() || data == null || !data.hasPaths() && selected == null)
            return null;
        return backdrop.state().canvasPass(gesture, motion);
    }

    boolean needsProbeProjection() { return probe && !nativePin; }

    boolean needsCamera() { return needsProbeProjection() || canvasPass(motionEnabled()) != null; }

    void clearProbe() {
        if (!probe) return;
        pin.hide();
        nativePin = false;
        probe = false;
        traced = null;
        selected = null;
        updateVisibility();
    }

    void probe(float x, float y, double lon, double lat, double angle, int band) {
        probe(x,y,lon,lat,angle,band,angle);
    }

    void probe(float x, float y, double lon, double lat, double angle, int band, double bearing) {
        if (probeLon != lon || probeLat != lat) traced = null;
        probeX = x;
        probeY = y;
        probeLon = lon;
        probeLat = lat;
        probeAngle = angle;
        probeBand = band;
        probe = true;
        nativePin = pin.show(style, lon, lat, bearing, band, night);
        traceProbe();
        updateVisibility();
    }

    private void traceProbe() {
        if (!probe || data == null || !Double.isFinite(probeAngle)) {
            selected = null;
            traced = null;
        } else if (traced != data) {
            selected = NativeOutdoorWindMotion.through(data, probeLon, probeLat);
            traced = data;
        }
    }

    void active(boolean value) {
        if (value == active) return;
        active = value;
        if (!active) {
            gesture(false);
            pin.hide();
            nativePin = false;
            backdrop.clear();
        }
        clock.pause();
        updateVisibility();
    }

    void display(Result data, Reading reading, Mode mode, boolean dark, boolean motion, boolean realtime) {
        if (this.data == data && this.reading == reading && this.mode == mode && night == dark
                && animate == motion && this.realtime == realtime) return;
        // Only blend re-tessellations of the same wind. A changed direction,
        // a newly loaded wall or a different district must invalidate old trails.
        if (this.data != data) {
            NativeWindMesh outgoing = mesh;
            boolean blend = motion && this.data != null && data != null && mesh != null
                && ValueAnimator.areAnimatorsEnabled() && this.data.from() == data.from()
                && this.data.level() == data.level()
                && this.data.local() == data.local() && !this.data.plan().equals(data.plan());
            if (blend) {
                previous = this.data;
                NativeWindMesh reuse = previousMesh;
                previousMesh = mesh;
                mesh = reuse;
                changed = SystemClock.uptimeMillis();
            } else finishTransition();
            if (this.data != null && data != null && outgoing != null) {
                if (mesh == null) mesh = new NativeWindMesh();
                mesh.inherit(outgoing, this.data, data, clock.metres);
            }
        }
        if (!motion) finishTransition();
        this.data = data;
        traceProbe();
        this.reading = reading;
        this.mode = mode;
        this.night = dark;
        this.realtime = realtime;
        if (animate != motion || data == null) clock.pause();
        animate = motion;
        if (data == null && mesh != null) mesh.clear();
        updateVisibility();
    }

    private void finishTransition() {
        previous = null;
        if (previousMesh != null) previousMesh.clear();
    }

    void clear() {
        removeCallbacks(prepare);
        queued = false;
        pin.hide();
        nativePin = false;
        backdrop.clear();
        data = null;
        finishTransition();
        previousMesh = null;
        reading = null;
        if (mesh != null) mesh.clear();
        mesh = null;
        probe = false;
        selected = null;
        traced = null;
        clock.pause();
        updateVisibility();
    }

    private void updateVisibility() {
        boolean visible = active && (probe || data != null && reading != null && !reading.calm());
        setVisibility(visible ? VISIBLE : GONE);
        // Coalesce the model and probe changes made by a single UI action.
        if (active && style != null && !gesture && !queued) {
            queued = true;
            post(prepare);
        }
        if (visible) invalidate();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        clock.pause();
        if (visibility == VISIBLE && active) invalidate();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        clock.pause();
        if (focused && active) invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (!active || view == null) return;
        boolean motion = motionEnabled();
        var pass = canvasPass(motion);
        if (!motion || pass == null) clock.pause();
        if (pass != null) {
            long frame = SystemClock.uptimeMillis();
            double distance = motion ? clock.advance(frame, data, reading, realtime, view.metresPerDp)
                : clock.metres;
            // A new direction or a cold first frame is useful immediately.
            // Only cross-fade when both compatible path sets are available.
            float mix = previous != null && motion ? Math.min(1, (float) (frame - changed) / ENTER_MS) : 1;
            if (mix >= 1 && previous != null) finishTransition();
            if (mesh == null) mesh = new NativeWindMesh();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xffffffff);
            target = canvas;
            try {
                if (previous != null) {
                    previousMesh.draw(previous, view, reading, mode, volumes, density, night, motion,
                        distance, 1 - mix, this);
                }
                mesh.draw(data, view, reading, mode, volumes, density, night, motion, distance, mix, this, selected, pass);
            } finally {
                target = null;
            }
            if (motion && hasWindowFocus() && isShown() && getWindowVisibility() == VISIBLE)
                postInvalidateOnAnimation();
        }
        if (needsProbeProjection()) drawProbe(canvas);
    }

    @Override public void draw(float[] xy, int count, int[] rgba, short[] indices, int length) {
        target.drawVertices(Canvas.VertexMode.TRIANGLES, count, xy, 0, null, 0, rgba, 0, indices, 0, length, paint);
    }

    private void drawProbe(Canvas canvas) {
        int rgb = NativeWindMesh.color(probeBand == 0 ? 0 : probeBand == 1 ? 1 : 1.35, night);
        int surface = night ? 0xff1a202c : 0xffffffff;
        canvas.save();
        canvas.translate(probeX, probeY);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x24162139);
        canvas.drawCircle(0, density, 19 * density, paint);
        paint.setColor(surface);
        canvas.drawCircle(0, 0, 17.5f * density, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(2.2f * density);
        paint.setColor(0xff000000 | rgb);
        canvas.drawCircle(0, 0, 14.5f * density, paint);
        if (Double.isFinite(probeAngle)) {
            canvas.rotate((float) probeAngle - 90);
            canvas.drawPath(pointer, paint);
        } else {
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(0, 0, density * 3, paint);
        }
        canvas.restore();
    }
}
