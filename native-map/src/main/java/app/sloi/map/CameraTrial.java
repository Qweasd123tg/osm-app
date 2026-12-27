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
    private static final double CENTER_LAT = 59.9344, CENTER_A = 30.331, CENTER_B = 30.334;
    private final String scene;
    private final LabMobility mobility;
    private final double latitude, startLon, endLon, zoom;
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
    private JSONArray activity;
    private int pitch;

    CameraTrial(String id, String backend, String theme, String scene, LabMobility mobility,
            MapView view, MapLibreMap map, LabStops stops, BooleanSupplier fullyRendered,
            Consumer<String> progress, Consumer<JSONObject> finish) {
        if (!"base".equals(scene) && !"center".equals(scene) && !"traffic".equals(scene))
            throw new IllegalArgumentException("Unknown benchmark scene");
        this.scene = scene;
        this.mobility = mobility;
        boolean base = "base".equals(scene);
        latitude = base ? LAT : CENTER_LAT;
        startLon = base ? A : CENTER_A;
        endLon = base ? B : CENTER_B;
        zoom = base ? 16.2 : 14.5;
        this.view = view;
        this.map = map;
        this.stops = stops;
        this.theme = theme;
        this.fullyRendered = fullyRendered;
        this.progress = progress;
        this.finish = finish;
        original = map.getCameraPosition();
        try {
            report.put("id", id).put("backend", backend).put("theme", theme).put("scene", scene).put("runs", runs)
                .put("density", view.getResources().getDisplayMetrics().density)
                .put("width", view.getWidth()).put("height", view.getHeight());
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    static CameraPosition camera(double lon, int pitch) {
        return new CameraPosition.Builder().target(new LatLng(LAT, lon))
            .zoom(16.2).tilt(pitch).bearing(0).build();
    }

    private CameraPosition trialCamera(double lon, int pitch) {
        return new CameraPosition.Builder().target(new LatLng(latitude, lon))
            .zoom(zoom).tilt(pitch).bearing(0).build();
    }

    private JSONObject activitySample() throws JSONException {
        return new JSONObject().put("movingCount", mobility.movingCount())
            .put("loadedCount", mobility.loadedCount()).put("fixesCount", mobility.fixesCount());
    }

    void start() {
        active = true;
        try { report.put("activityStart", activitySample()); }
        catch (JSONException invalid) {
            cancel("Не удалось записать данные транспорта");
            return;
        }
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
        map.setCameraPosition(trialCamera(startLon, angle));
        timer.postDelayed(() -> move(endLon, 900, () -> {
            deadline = SystemClock.elapsedRealtime() + 16_000;
            timer.postDelayed(this::warm, 650);
        }), 1500);
    }

    private void move(double lon, int duration, Runnable done) {
        if (!active) return;
        map.easeCamera(CameraUpdateFactory.newLatLng(new LatLng(latitude, lon)), duration, false,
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
        int vehicles = map.queryRenderedFeatures(viewport, LabVehicles.LAYER_ID).size();
        int routeFeatures = map.queryRenderedFeatures(viewport, LabPath.RIDE, LabPath.WALK).size();
        boolean traffic = "traffic".equals(scene), center = "center".equals(scene);
        // Moving vehicles can keep a source pending. In that scenario, require
        // actual rendered map content instead of waiting for a fully idle frame.
        boolean mapReady = (traffic || fullyRendered.getAsBoolean()) && stops.ready() && (zoom < 15.5 || stops.count() > 0)
            && footprints > 0 && (pitch != 45 || extrusions > 0);
        boolean trafficReady = traffic ? vehicles > 0 && routeFeatures > 0
            : !center || (vehicles == 0 && routeFeatures == 0);
        if (!mapReady || !trafficReady) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                if (!mapReady) cancel("Проверьте загрузку карты, зданий и подписей");
                else if (traffic) cancel("Нет видимого транспорта или маршрута (машины " + vehicles
                    + ", линии " + routeFeatures + ")");
                else cancel("В контрольной сцене есть транспорт или маршрут");
            } else {
                map.triggerRepaint();
                timer.postDelayed(this::warm, 150);
            }
            return;
        }
        CameraPosition pose = map.getCameraPosition();
        if (Math.abs(pose.zoom - zoom) > .001 || Math.abs(pose.tilt - pitch) > .1
            || pose.target == null || pose.target.distanceTo(new LatLng(latitude, endLon)) > 1) {
            cancel("Изменилась камера");
            return;
        }
        try {
            windows = new JSONArray();
            activity = new JSONArray().put(activitySample());
            current = new JSONObject().put("pitch", pitch).put("zoom", pose.zoom).put("windowsMs", windows)
                .put("buildings", footprints + extrusions).put("footprints", footprints)
                .put("extrusions", extrusions).put("stops", stops.count())
                .put("vehicles", vehicles).put("routeFeatures", routeFeatures).put("activity", activity)
                .put("project", new JSONArray().put(point(latitude, endLon)).put(point(latitude, endLon + .001))
                    .put(point(latitude + .001, endLon)).put(point(latitude - .001, endLon)));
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
        move(step == 1 ? endLon : startLon, 2400, () -> {
            meter.stop();
            windows.put(new JSONArray().put(start).put(System.currentTimeMillis()));
            try { activity.put(activitySample()); }
            catch (JSONException invalid) {
                cancel("Не удалось записать данные транспорта");
                return;
            }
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
