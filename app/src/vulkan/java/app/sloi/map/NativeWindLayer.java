package app.sloi.map;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.PointF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.View;
import android.widget.FrameLayout;

import org.json.JSONObject;
import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.VisibleRegion;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapView;
import org.maplibre.android.maps.Style;
import org.maplibre.android.tile.TileOperation;

import java.util.function.Consumer;

import static app.sloi.map.NativeOutdoorWindField.Reading;
import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeWindMesh.Mode;

/** Wind lifecycle. Map queries and UI stay on main; the solver only gets detached geometry. */
final class NativeWindLayer {
    private final NativeMapActivity activity;
    private final MapLibreMap map;
    private final MapView mapView;
    private final FrameLayout host;
    private final NativeWindOverlay overlay;
    private final NativeWindSurface surface = new NativeWindSurface();
    private final NativeWindPanel panel;
    private final NativeWindEngine engine;
    private final NativeWindForecast forecast;
    private final NativeWindOptions options;
    private final Runnable layerChanged;
    private final Consumer<Boolean> onInspection;
    private final PowerManager power;
    private final SharedPreferences graphics;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable renew = this::idle;
    private final Runnable cameraFrame = this::cameraChanged;
    private final Runnable conditions = this::settingsChanged;
    private final SharedPreferences.OnSharedPreferenceChangeListener onGraphics = (store, key) -> {
        if ("economy".equals(key) || "buildings".equals(key) || "building-opacity".equals(key)) {
            // Apply after the base map updates its layer opacity in the same UI event.
            main.removeCallbacks(renew);
            main.post(renew);
        }
    };
    private final BroadcastReceiver onPower = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { idle(); }
    };
    private final MapLibreMap.OnCameraMoveStartedListener onStart = why -> startMoving();
    private final MapLibreMap.OnCameraMoveListener onMove = this::move;
    private final MapLibreMap.OnCameraIdleListener onIdle = this::settled;
    private final MapView.OnTileActionListener onTile = (op, x, y, z, wrap, zoom, source) -> {
        if (op == TileOperation.EndParse && "openmaptiles".equals(source)) tile(source);
    };
    private final View.OnLayoutChangeListener resize = (v, l, t, r, b, ol, ot, or, ob) -> {
        if (r-l != or-ol || b-t != ob-ot) resized();
    };

    private Style style;
    private NativeWindViewport viewport;
    private Reading reading;
    private NativeOutdoorWeather.Area area;
    private NativeWindForecast.Snapshot snapshot;
    private NativeWindPanel.Model presentation;
    private LatLng probe;
    private NativeWindProbe.Road road;
    private int distance;
    private boolean installed, resumed, closed, dark, moving, inspect, automatic, queued;
    private boolean wasEnabled, hasInspector;
    private boolean inRange;
    private boolean awaitingCamera, refreshRequested;
    private int panTicket;

    NativeWindLayer(NativeMapActivity activity, FrameLayout root, MapLibreMap map, NativeOffline offline,
                    ExtensionStateStore storage, Runnable layerChanged, Consumer<Boolean> onInspection,
                    Consumer<Runnable> chooseDistance) {
        this.activity = activity;
        this.map = map;
        this.layerChanged = layerChanged;
        this.onInspection = onInspection;
        mapView = activity.mapView();
        power = activity.getSystemService(PowerManager.class);
        graphics = activity.getSharedPreferences("vulkan-map", Context.MODE_PRIVATE);
        engine = new NativeWindEngine(offline, this::fieldReady);
        forecast = new NativeWindForecast(storage, this::weatherChanged);
        options = new NativeWindOptions(activity, this::apply, this::openInspector,
            chooseDistance, this::retry);
        host = new FrameLayout(activity);
        host.setClipChildren(false);
        host.setClickable(false);
        root.addView(host, root.indexOfChild(mapView) + 1, new FrameLayout.LayoutParams(-1, -1));
        panel = new NativeWindPanel(activity, host, this::action);
        overlay = new NativeWindOverlay(activity);
        host.addView(overlay, new FrameLayout.LayoutParams(-1,-1));
        map.addOnCameraMoveStartedListener(onStart);
        map.addOnCameraMoveListener(onMove);
        map.addOnCameraIdleListener(onIdle);
        mapView.addOnTileActionListener(onTile);
        mapView.addOnLayoutChangeListener(resize);
        graphics.registerOnSharedPreferenceChangeListener(onGraphics);
    }

    void installed(boolean available) {
        installed = available;
        options.read();
        wasEnabled = enabled();
        if (!enabled()) hide();
    }

    boolean enabled() { return installed && options.enabled; }
    void enabled(boolean on) { if (installed && on != enabled()) options.enabled(on); }

    void distance(int value) {
        distance = Math.max(0, Math.min(2000, value));
        options.distance = distance;
        idle();
    }

    void settings(Runnable back) {
        if (installed && resumed && !closed) options.show(back);
    }

    void attach(Style style, boolean dark) {
        this.style = style;
        this.dark = dark;
        presentation = null;
        engine.attach(style);
        idle();
    }

    void detach() {
        moving = awaitingCamera = false;
        ++panTicket;
        engine.moving(false);
        style = null;
        surface.detach();
        engine.attach(null);
        overlay.clear();
        panel.hide();
        presentation = null;
        controls(false);
        stopFrame();
        main.removeCallbacks(renew);
    }

    void resume() {
        if (closed || resumed) return;
        resumed = true;
        IntentFilter filter = new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(onPower, filter, Context.RECEIVER_NOT_EXPORTED);
        else activity.registerReceiver(onPower, filter);
        overlay.active(true);
        idle();
    }

    void pause() {
        if (!resumed) return;
        options.flush();
        resumed = false;
        moving = false;
        stopFrame();
        main.removeCallbacks(renew);
        main.removeCallbacks(conditions);
        forecast.update(null);
        overlay.active(false);
        engine.pause();
        activity.unregisterReceiver(onPower);
    }

    void close() {
        if (closed) return;
        pause();
        closed = true;
        detach();
        main.removeCallbacksAndMessages(null);
        panel.close();
        options.close();
        engine.close();
        forecast.close();
        graphics.unregisterOnSharedPreferenceChangeListener(onGraphics);
        map.removeOnCameraMoveStartedListener(onStart);
        map.removeOnCameraMoveListener(onMove);
        map.removeOnCameraIdleListener(onIdle);
        mapView.removeOnTileActionListener(onTile);
        mapView.removeOnLayoutChangeListener(resize);
        if (host.getParent() instanceof FrameLayout root) root.removeView(host);
    }

    void reserveChipSpace(boolean reserved) { panel.reserveChipSpace(reserved); }

    void buildingDataChanged() {
        if (!enabled() || closed) return;
        if (live()) engine.geometryChanged();
        else engine.clear();
    }

    private void controls(boolean hide) {
        if (hide == hasInspector) return;
        hasInspector = hide;
        onInspection.accept(hide);
        activity.controls().setVisibility(hide ? View.INVISIBLE : View.VISIBLE);
    }

    private void hide() {
        main.removeCallbacks(renew);
        main.removeCallbacks(conditions);
        stopFrame();
        inRange = moving = inspect = awaitingCamera = refreshRequested = false;
        probe = null;
        road = null;
        viewport = null;
        area = null;
        reading = null;
        forecast.select(0);
        forecast.update(null);
        engine.pause();
        engine.clear();
        overlay.clear();
        surface.hide();
        panel.hide();
        controls(false);
        presentation = null;
    }

    private boolean live() { return enabled() && resumed && !closed && style != null; }
    private boolean economy() {
        return graphics.getBoolean("economy", false) || (power != null && power.isPowerSaveMode());
    }

    private void tile(String source) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> tile(source));
            return;
        }
        if (live() && inRange) engine.tilesChanged(source);
    }

    private void stopFrame() {
        mapView.removeCallbacks(cameraFrame);
        queued = false;
    }

    private void startMoving() {
        if (!live()) return;
        moving = true;
        engine.releaseStreets();
        engine.moving(true);
    }

    private void move() {
        if (!live() || queued) return;
        queued = true;
        mapView.postOnAnimation(cameraFrame);
    }

    private void resized() {
        if (!live()) return;
        main.removeCallbacks(renew);
        main.post(renew);
    }

    private void settled() {
        if (!moving && !awaitingCamera) return;
        moving = false;
        awaitingCamera = false;
        stopFrame();
        engine.moving(false);
        idle();
    }

    private boolean capture() {
        CameraPosition camera = map.getCameraPosition();
        LatLng center = camera.target;
        if (center == null || mapView.getWidth() == 0 || mapView.getHeight() == 0) return false;
        double scale = NativeMetroLayer.scale(center.getLatitude(), camera.zoom);
        if (!(scale <= (distance == 0 ? 1500 : distance)) || camera.zoom < 8) return false;
        VisibleRegion region = map.getProjection().getVisibleRegion();
        LatLng tl = region.farLeft, tr = region.farRight, bl = region.nearLeft, br = region.nearRight;
        try {
            viewport = new NativeWindViewport(center.getLongitude(), center.getLatitude(),
                camera.zoom, camera.tilt, camera.bearing, mapView.getWidth(), mapView.getHeight(),
                tl.getLongitude(), tl.getLatitude(), tr.getLongitude(), tr.getLatitude(),
                br.getLongitude(), br.getLatitude(), bl.getLongitude(), bl.getLatitude());
        } catch (IllegalArgumentException outside) { return false; }
        overlay.camera(viewport, activity.hasVisibleVolumes());
        return true;
    }

    private void cameraChanged() {
        queued = false;
        if (!live()) return;
        if (!capture()) { unavailable(); return; }
        if (!inRange) return;
        if (!options.manual && area != null) {
            var current = NativeOutdoorWeather.region(viewport.lon, viewport.lat);
            if (current == null || !NativeOutdoorWeather.near(area, current)) {
                forecast.update(null);
                reading = null;
                area = null;
                snapshot = null;
                surface.hide();
                overlay.clear();
                engine.pause();
                engine.moving(moving);
            }
        }
        if (!overlay.showing(matching())) {
            draw();
            return;
        }
        if (presentation != null && (lastBearing != viewport.bearing || reading == null
                || lastDetail != viewport.detail() || lastProbeVisible != probeVisible())) updatePanel();
        if (probe != null) marker();
    }

    private void unavailable() {
        if (inRange) {
            forecast.update(null);
            engine.clear();
            overlay.clear();
            surface.hide();
            reading = null;
            area = null;
            probe = null;
            road = null;
        }
        inRange = false;
        if (!awaitingCamera && inspect) {
            inspect = false;
            controls(false);
            forecast.select(0);
        }
        present(new NativeWindPanel.Model("Приблизить", "Ветер", "Приблизьте карту до района",
            "", "", Double.NaN, 1, java.util.Collections.emptyList()));
    }

    void idle() {
        if (!live() || moving) return;
        main.removeCallbacks(renew);
        if (!capture()) { unavailable(); return; }
        inRange = true;
        main.postDelayed(renew, 60_000);
        area = options.manual ? null : NativeOutdoorWeather.region(viewport.lon, viewport.lat);
        forecast.update(area);
        if (area != null && refreshRequested) {
            refreshRequested = false;
            forecast.retry();
        }
        weatherChanged();
        if (inspect) {
            if (probe == null || automatic || !onScreen(probe)) selectDefault();
            else if (!engine.streetsReady()) select(probe, false);
            else marker();
        }
    }

    private void weatherChanged() {
        if (!live() || !inRange || viewport == null) return;
        snapshot = forecast.snapshot();
        JSONObject row = snapshot.row();
        Reading value = options.manual ? new Reading(options.speed, options.from, Double.NaN)
            : row == null ? null : new Reading(row.optDouble("speed"), row.optDouble("from"),
                row.optDouble("gust", Double.NaN));
        if (value == null || value.calm()) {
            engine.clear();
            overlay.clear();
            surface.hide();
        } else {
            engine.request(viewport.plan(economy()), value.from());
        }
        reading = value;
        draw();
    }

    private Result matching() {
        Result data = engine.result();
        if (data == null || reading == null || data.from() != reading.from()
                || data.plan().detail() != viewport.detail()) return null;
        var g = data.plan().grid();
        double x = g.x(viewport.lon), y = g.y(viewport.lat);
        if (x < 0 || x > g.width() || y < 0 || y > g.height()) return null;
        return data;
    }

    private void fieldReady() {
        if (live() && inRange && inspect && !moving && !engine.calculating()
                && viewport != null && probe != null && !engine.streetsReady()) {
            if (automatic) selectDefault();
            else select(probe, false);
        }
        draw();
    }

    private void draw() {
        if (!live() || !inRange || viewport == null) return;
        Result data = matching();
        // A freshly attached style can finish enabling its 3D extrusions
        // after the initial camera capture but before the worker returns.
        overlay.camera(viewport, activity.hasVisibleVolumes());
        overlay.display(data, reading, options.mode, dark, !economy(), options.realtime);
        if (data != null && options.mode == Mode.SPEED) surface.show(style, data, dark);
        else surface.hide();
        updatePanel();
        marker();
    }

    private double lastBearing;
    private boolean lastProbeVisible, lastDetail;
    private boolean probeVisible() {
        return probe != null && (!moving || onScreen(probe));
    }

    private void updatePanel() {
        if (viewport == null) return;
        lastBearing = viewport.bearing;
        lastDetail = viewport.detail();
        lastProbeVisible = probeVisible();
        Result data = matching();
        var sample = !lastProbeVisible || data == null ? null : data.sample(probe.getLongitude(), probe.getLatitude());
        var next = NativeWindProbe.model(reading, sample, lastProbeVisible && lastDetail ? road : null,
            options.manual, snapshot, lastDetail, engine.calculating() || moving,
            lastBearing, inspect, data != null && data.local() && lastProbeVisible);
        if (inspect && options.mode == Mode.SPEED && reading != null && data != null && data.local()) {
            next = next.withScale(reading.atPedestrianHeight(1));
        }
        present(next);
    }

    private void present(NativeWindPanel.Model next) {
        if (hasInspector != inspect || !next.equals(presentation)) {
            controls(inspect);
            presentation = next;
            panel.update(next, dark, inspect);
        }
    }

    private boolean onScreen(LatLng point) {
        PointF px = map.getProjection().toScreenLocation(point);
        return px.x >= 0 && px.x < mapView.getWidth() - panel.coveredWidth()
            && px.y >= 0 && px.y < mapView.getHeight() - panel.coveredHeight();
    }

    private void marker() {
        if (!inspect || probe == null || presentation == null || !inRange || !lastProbeVisible) {
            overlay.clearProbe();
            return;
        }
        PointF p = map.getProjection().toScreenLocation(probe);
        if (Float.isFinite(p.x) && Float.isFinite(p.y)) {
            double angle = viewport.screenBearing(probe.getLongitude(), probe.getLatitude(),
                presentation.bearing() + lastBearing);
            overlay.probe(p.x, p.y, probe.getLongitude(), probe.getLatitude(),
                angle, presentation.band());
        } else overlay.clearProbe();
    }

    private void selectDefault() {
        if (!inspect || !inRange) return;
        int w = mapView.getWidth() - panel.coveredWidth(), h = mapView.getHeight() - panel.coveredHeight();
        LatLng location = map.getProjection().fromScreenLocation(new PointF(w * .5f, h * .5f));
        select(location, true);
    }

    private void select(LatLng location, boolean automatic) {
        this.automatic = automatic;
        probe = location;
        road = viewport != null && viewport.detail()
            ? engine.street(location.getLongitude(), location.getLatitude()) : null;
        if (road != null && automatic) {
            LatLng snapped = new LatLng(road.lat(), road.lon());
            PointF a = map.getProjection().toScreenLocation(location);
            PointF b = map.getProjection().toScreenLocation(snapped);
            if (Math.hypot(a.x - b.x, a.y - b.y) < 65 * host.getResources().getDisplayMetrics().density)
                probe = snapped;
        }
        updatePanel();
        marker();
    }

    boolean tap(LatLng location) {
        if (!inspect || !live() || !inRange) return false;
        select(location, false);
        return true;
    }

    private void openInspector() {
        if (!installed || !resumed || closed || style == null) return;
        if (!enabled()) enabled(true);
        if (!enabled()) return;
        if (inspect && inRange) { idle(); return; }
        inspect = true;
        automatic = true;
        probe = null;
        if (!capture()) {
            var c = map.getCameraPosition();
            if (c.target == null) { collapse(); return; }
            double goal = Math.min(85, (distance == 0 ? 1500 : distance) * .78);
            double zoom = c.zoom + Math.log(NativeMetroLayer.scale(c.target.getLatitude(), c.zoom) / goal) / Math.log(2);
            awaitingCamera = true;
            int id = ++panTicket;
            map.easeCamera(CameraUpdateFactory.zoomTo(Math.min(19, Math.max(8, zoom))), 490);
            main.postDelayed(() -> { if (id == panTicket && awaitingCamera) settled(); }, 900);
        } else idle();
    }

    boolean collapse() {
        if (!inspect) return false;
        ++panTicket;
        inspect = awaitingCamera = false;
        road = null;
        engine.releaseStreets();
        probe = null;
        controls(false);
        presentation = null;
        panel.hide();
        forecast.select(0);
        overlay.clearProbe();
        idle();
        return true;
    }

    private void action(int command) {
        if (!live()) return;
        if (command == 1) openInspector();
        else if (command == 2) collapse();
        else if (command == 3) settings(() -> {});
        else if (command == 4) options.about(matching(), probe, reading);
        else if (command >= 100 && snapshot != null && !options.manual) {
            int index = command - 100;
            if (index >= snapshot.rows().size()) return;
            forecast.select(index == 0 ? 0 : snapshot.rows().get(index).optLong("time"));
            weatherChanged();
        }
    }

    private void retry() {
        if (live() && !options.manual) {
            refreshRequested = true;
            idle();
        }
    }

    private void apply() {
        if (closed) return;
        if (wasEnabled != enabled()) {
            wasEnabled = enabled();
            layerChanged.run();
        }
        if (!enabled()) hide();
        else {
            main.removeCallbacks(conditions);
            main.post(conditions);
        }
    }

    private void settingsChanged() {
        if (options.manual) {
            refreshRequested = false;
            forecast.select(0);
        }
        idle();
    }
}
