package app.sloi.map;

import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapView;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Counterpart of tools/benchmark_android_map.mjs --frames. All camera work is on the UI thread. */
final class CameraTrial {
    static final double LAT = 59.8981019, A = 30.31794, B = 30.31934;
    private final MapView view;
    private final MapLibreMap map;
    private final LabStops stops;
    private final String theme;
    private final BooleanSupplier fullyRendered;
    private final Consumer<String> progress;
    private final Consumer<JSONObject> finish;
    private final CameraPosition original;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final FrameMeter meter = new FrameMeter();
    private final JSONObject report = new JSONObject();
    private final JSONArray runs = new JSONArray();
    private boolean active;
    private long deadline;
    private JSONObject current;
    private JSONArray windows;
    private int pitch;

    CameraTrial(String id, String backend, String theme, MapView view, MapLibreMap map, LabStops stops,
            BooleanSupplier fullyRendered, Consumer<String> progress, Consumer<JSONObject> finish) {
        this.view = view;
        this.map = map;
        this.stops = stops;
        this.theme = theme;
        this.fullyRendered = fullyRendered;
        this.progress = progress;
        this.finish = finish;
        original = map.getCameraPosition();
        try {
            report.put("id", id).put("backend", backend).put("theme", theme).put("runs", runs)
                .put("density", view.getResources().getDisplayMetrics().density)
                .put("width", view.getWidth()).put("height", view.getHeight());
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    static CameraPosition camera(double lon, int pitch) {
        return new CameraPosition.Builder().target(new LatLng(LAT, lon))
            .zoom(16.2).tilt(pitch).bearing(0).build();
    }

    void start() {
        active = true;
        map.getUiSettings().setAllGesturesEnabled(false);
        // Measure renderer intervals, not the time between UI message deliveries.
        map.setOnFpsChangedListener(meter::frame);
        timer.postDelayed(() -> cancel("Превышено время замера"), 80_000);
        prepare(0);
    }

    private void prepare(int angle) {
        pitch = angle;
        meter.clear();
        progress.accept(angle == 0 ? "Загрузка карты 2D" : "Загрузка карты 3D");
        map.setCameraPosition(camera(A, angle));
        timer.postDelayed(() -> move(B, 900, () -> {
            deadline = SystemClock.elapsedRealtime() + 16_000;
            timer.postDelayed(this::warm, 650);
        }), 1500);
    }

    private void move(double lon, int duration, Runnable done) {
        if (!active) return;
        map.easeCamera(CameraUpdateFactory.newLatLng(new LatLng(LAT, lon)), duration, false,
            new MapLibreMap.CancelableCallback() {
                @Override public void onFinish() { if (active) done.run(); }
                @Override public void onCancel() { if (active) cancel("Движение прервано"); }
            });
    }

    private void warm() {
        if (!active) return;
        int w = view.getWidth(), h = view.getHeight();
        RectF viewport = new RectF(0, 0, w, h);
        int footprints = map.queryRenderedFeatures(viewport, "base-" + theme + ":building").size();
        int extrusions = map.queryRenderedFeatures(viewport, "basemap-volumes").size();
        if (!fullyRendered.getAsBoolean() || !stops.ready() || stops.count() == 0
                || footprints == 0 || (pitch == 45 && extrusions == 0)) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                cancel("Проверьте загрузку карты и зданий");
            } else {
                map.triggerRepaint();
                timer.postDelayed(this::warm, 150);
            }
            return;
        }
        CameraPosition pose = map.getCameraPosition();
        if (Math.abs(pose.zoom - 16.2) > .001 || Math.abs(pose.tilt - pitch) > .1
            || pose.target == null || pose.target.distanceTo(new LatLng(LAT,B)) > 1) {
            cancel("Изменилась камера");
            return;
        }
        try {
            windows = new JSONArray();
            current = new JSONObject().put("pitch", pitch).put("zoom", pose.zoom).put("windowsMs", windows)
                .put("buildings", footprints + extrusions).put("footprints", footprints)
                .put("extrusions", extrusions).put("stops", stops.count())
                .put("project", new JSONArray().put(point(LAT, B)).put(point(LAT, B + .001))
                    .put(point(LAT + .001, B)).put(point(LAT - .001, B)));
        } catch (JSONException invalid) {
            cancel("Не удалось проверить проекцию");
            return;
        }
        leg(0);
    }

    private JSONArray point(double lat, double lon) throws JSONException {
        PointF point = map.getProjection().toScreenLocation(new LatLng(lat, lon));
        return new JSONArray().put(point.x).put(point.y);
    }

    private void leg(int step) {
        progress.accept((pitch == 0 ? "2D" : "3D") + "  ·  " + (step + 1) + " из 3");
        // Epoch time aligns the test with SurfaceFlinger. FPS uses the renderer clock.
        long start = System.currentTimeMillis();
        meter.start();
        move(step == 1 ? B : A, 2400, () -> {
            meter.stop();
            windows.put(new JSONArray().put(start).put(System.currentTimeMillis()));
            timer.postDelayed(() -> {
                if (step < 2) leg(step + 1);
                else endMode();
            }, 220);
        });
    }

    private void endMode() {
        if (view.getWidth() != report.optInt("width") || view.getHeight() != report.optInt("height")) {
            cancel("Размер карты изменился");
            return;
        }
        try {
            FrameMeter.Result result = meter.result();
            if (result.durationMs() < 6000 || result.durationMs() > 9000) {
                cancel("Недостаточно кадров для сравнения");
                return;
            }
            runs.put(current.put("intervals", result.intervals()).put("fps", result.fps())
                .put("medianMs", result.medianMs()).put("p95Ms", result.p95Ms())
                .put("durationMs", result.durationMs()));
        } catch (JSONException | IllegalStateException failure) {
            cancel("Нет данных от рендерера");
            return;
        }
        if (pitch == 0) prepare(45);
        else complete();
    }

    void cancel(String message) {
        if (!active) return;
        try { report.put("error", message); } catch (JSONException ignored) { }
        complete();
    }

    private void complete() {
        active = false;
        timer.removeCallbacksAndMessages(null);
        meter.stop();
        map.setOnFpsChangedListener(null);
        map.cancelTransitions();
        map.setCameraPosition(original);
        map.getUiSettings().setAllGesturesEnabled(true);
        finish.accept(report);
    }
}
