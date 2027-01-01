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
    private final NativeWindProfile profile = new NativeWindProfile();
    private final NativeWindPanel panel;
    private final NativeWindPanelMotion panelMotion;
    private final NativeWindEngine engine;
    private final NativeWindForecast forecast;
    private final NativeWindOptions options;
    private final Runnable layerChanged;
    private final Consumer<Boolean> onInspection;
    private final PowerManager power;
    private final SharedPreferences graphics;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable renew = this::idle;
    private final Runnable conditions = this::settingsChanged;
    private final Runnable volumes = this::volumesChanged;
    private final SharedPreferences.OnSharedPreferenceChangeListener onGraphics = (store, key) -> {
        if ("economy".equals(key)) {
            main.removeCallbacks(renew);
            main.post(renew);
        } else if ("buildings".equals(key) || "building-opacity".equals(key)) {
            // Wait for the base map to apply the slider value. Only the
            // visibility of volumes affects occlusion, not the wind solve.
            main.removeCallbacks(volumes);
            main.post(volumes);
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
    private boolean installed, resumed, closed, dark, moving, inspect, automatic;
    private boolean wasEnabled, hasInspector;
    private boolean inRange, pairActive;
    private boolean awaitingCamera, refreshRequested;
    private boolean profileOpen, profileFolded;
    private int profileLevel;
    private int chartWidth, chartHeight;
    private int obscuredWidth, obscuredHeight;
    private NativeWindViewport.Plan requestedPlan;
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
        panelMotion = new NativeWindPanelMotion(host, panel, this::action);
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
        if (installed && !available) options.close();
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
        overlay.attach(style);
        idle();
    }

    void detach() {
        panelMotion.stop();
        requestedPlan = null;
        profile.clear();
        moving = awaitingCamera = false;
        ++panTicket;
        engine.moving(false);
        style = null;
        overlay.attach(null);
        surface.detach();
        engine.attach(null);
        overlay.clear();
        panel.hide();
        presentation = null;
        controls(false);
        overlay.gesture(false);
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
        panelMotion.stop();
        options.flush();
        resumed = false;
        moving = false;
        main.removeCallbacks(renew);
        main.removeCallbacks(conditions);
        forecast.update(null);
        overlay.active(false);
        engine.pause();
        activity.unregisterReceiver(onPower);
    }

    void close() {
        panelMotion.stop();
        if (closed) return;
        pause();
        closed = true;
        detach();
        main.removeCallbacksAndMessages(null);
        panel.close();
        overlay.close();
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
        resetSelection();
        main.removeCallbacks(renew);
        main.removeCallbacks(conditions);
        overlay.gesture(false);
        inRange = moving = inspect = awaitingCamera = refreshRequested = false;
        probe = null;
        road = null;
        viewport = null;
        requestedPlan = null;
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

    private void volumesChanged() {
        if (live() && inRange && viewport != null) overlay.camera(viewport, activity.hasVisibleVolumes());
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

    private void startMoving() {
        if (!live() || moving) return;
        moving = true;
        // The initial pick is a real location. Do not snap it to a
        // different road just because the user moved the map underneath.
        if (inspect && probe != null) automatic = false;
        overlay.gesture(true);
        engine.releaseStreets();
        engine.moving(true);
    }

    private void move() {
        if (!live() || moving && !overlay.needsCamera()) return;
        // Reproject the moving highlights once per map frame, even when
        // MapLibre owns both the fixed paths and the selected pin.
        cameraChanged();
    }

    private void resized() {
        if (!live()) return;
        chartWidth = chartHeight = obscuredWidth = obscuredHeight = 0;
        main.removeCallbacks(renew);
        main.post(renew);
    }

    // A two-finger gesture uses successive moveCamera calls. MapLibre can
    // report idle between them; only the final release settles the field.
    void pairGesture(boolean active) {
        pairActive = active;
        if (!active && moving) finishMove(); // NativeFeatures.idle() follows.
    }

    private void settled() {
        if (pairActive || !moving && !awaitingCamera) return;
        finishMove();
        idle();
    }

    private void finishMove() {
        moving = false;
        awaitingCamera = false;
        engine.moving(false);
        overlay.gesture(false);
    }

    private boolean capture() {
        CameraPosition camera = map.getCameraPosition();
        LatLng center = camera.target;
        if (center == null || mapView.getWidth() == 0 || mapView.getHeight() == 0) return false;
        double scale = NativeMetroLayer.scale(center.getLatitude(), camera.zoom);
        // Keep projecting the current field through a transient overshoot.
        // Apply the visibility limit to the final camera, not to every sample.
        if (!(moving && inRange) && (!(scale <= (distance == 0 ? 1500 : distance)) || camera.zoom < 8))
            return false;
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
        if (!live()) return;
        if (!capture()) { if (!moving) unavailable(); return; }
        if (!inRange) return;
        if (moving) {
            if (probe != null && overlay.needsProbeProjection()) marker();
            return;
        }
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
                || lastDetail != viewport.detail(requestedPlan) || lastProbeVisible != probeVisible())) updatePanel();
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
            profile.clear();
            requestedPlan = null;
            if (automatic) { probe = null; road = null; }
        }
        inRange = false;
        if (inspect && probe != null && !automatic) {
            returnCard("Мелкий масштаб", "Приблизьте карту или вернитесь к выбранной точке");
            return;
        }
        if (!awaitingCamera && inspect) {
            inspect = false;
            controls(false);
            forecast.select(0);
        }
        present(new NativeWindPanel.Model("Приблизить", "Ветер", "Приблизьте карту до района",
            "", "", Double.NaN, 1, java.util.Collections.emptyList()));
    }

    void idle() {
        if (!live() || moving || pairActive) return;
        main.removeCallbacks(renew);
        if (!capture()) { unavailable(); return; }
        inRange = true;
        if (!options.manual) main.postDelayed(renew, 60_000);
        area = options.manual ? null : NativeOutdoorWeather.region(viewport.lon, viewport.lat);
        forecast.update(area);
        if (area != null && refreshRequested) {
            refreshRequested = false;
            forecast.retry();
        }
        weatherChanged();
        if (inspect) {
            // The first panel layout determines where its unobscured centre is.
            if (probe == null || automatic) selectDefault();
            else if (onScreen(probe) && !engine.streetsReady()) select(probe, false);
            else return;
            updatePanel();
            marker();
        }
    }

    private void weatherChanged() {
        // idle() reads the newest forecast for the final district. A late
        // forecast for the old centre must not replace a pinned gesture.
        if (moving || !live() || !inRange || viewport == null) return;
        snapshot = forecast.snapshot();
        JSONObject row = snapshot.row();
        Reading value = options.manual ? new Reading(options.speed, options.from, Double.NaN)
            : row == null ? null : new Reading(row.optDouble("speed"), row.optDouble("from"),
                row.optDouble("gust", Double.NaN));
        if (value == null || value.calm()) {
            // The ordinary calm / unavailable card has no height controls.
            // Never resurrect a hidden upper slice on the next forecast.
            if (profileOpen && (value != null || !snapshot.pending())) resetSelection();
            engine.clear();
            overlay.clear();
            surface.hide();
        } else {
            boolean lowPower = economy();
            engine.model(options.model);
            requestedPlan = viewport.plan(lowPower, requestedPlan);
            boolean lines = options.mode == Mode.FLOW && !lowPower && requestedPlan.detail()
                && android.animation.ValueAnimator.areAnimatorsEnabled();
            engine.request(requestedPlan, value.from(), lines ? NativeOutdoorWindField.Paths.STREAMLINES
                : NativeOutdoorWindField.Paths.PARTICLES, profileOpen ? profileLevel : 0);
        }
        reading = value;
        draw();
    }

    private Result matching() {
        Result data = engine.result();
        if (data == null || reading == null || data.from() != reading.from()
                || !profileOpen && data.level() != 0 || data.plan().detail() != viewport.detail(requestedPlan)) return null;
        var g = data.plan().grid();
        double x = g.x(viewport.lon), y = g.y(viewport.lat);
        if (x < 0 || x > g.width() || y < 0 || y > g.height()) return null;
        return data;
    }

    private void fieldReady() {
        // Hold the snapshot through both the drag and inertial movement.
        // idle() publishes the most recent result against the final camera.
        if (moving) return;
        if (profileOpen && live() && inRange && !moving && engine.failed() && !engine.calculating()) {
            // A failed level must not label the previous paths with a
            // different height. Revert the selector so the tap can be retried.
            Result actual = matching();
            if (actual == null || actual.level() != profileLevel) {
                if (actual == null) resetSelection();
                else profileLevel = actual.level();
                android.widget.Toast.makeText(activity, "Не удалось показать ветер на этой высоте",
                    android.widget.Toast.LENGTH_SHORT).show();
                weatherChanged();
                return;
            }
        }
        if (live() && inRange && inspect && !moving && !engine.calculating()
                && viewport != null && probe != null && !engine.streetsReady()) {
            if (automatic) selectDefault();
            else if (onScreen(probe)) select(probe, false);
        }
        draw();
    }

    private void draw() {
        if (!live() || !inRange || viewport == null) return;
        Result data = matching();
        // A freshly attached style can finish enabling its 3D extrusions
        // after the initial camera capture but before the worker returns.
        overlay.camera(viewport, activity.hasVisibleVolumes());
        // An overview contains no street measurements. Keep its particles
        // while the first street tiles load, never use it for the probe.
        Result paths = data;
        if (paths == null && reading != null && engine.calculating() && viewport.detail(requestedPlan)) {
            Result prior = engine.result();
            if (prior != null && !prior.plan().detail() && prior.from() == reading.from()
                    && prior.covers(viewport.lon, viewport.lat)) paths = prior;
        }
        overlay.display(paths, reading, options.mode, dark, !economy(), options.realtime);
        if (data != null && options.mode == Mode.SPEED) surface.show(style, data, dark);
        else surface.hide();
        updatePanel();
        marker();
    }

    private double lastBearing;
    private boolean lastProbeVisible, lastDetail;
    private boolean probeVisible() {
        return probe != null && (awaitingCamera || automatic && !moving || onScreen(probe));
    }

    private void updatePanel() {
        if (viewport == null) return;
        lastBearing = viewport.bearing;
        lastDetail = viewport.detail(requestedPlan);
        lastProbeVisible = probeVisible();
        Result data = matching();
        if (inspect && !automatic && probe != null && !awaitingCamera) {
            if (!lastProbeVisible) {
                returnCard("Точка за пределами карты", "Коснитесь карты, чтобы выбрать другое место");
                return;
            }
            if (!moving && (!lastDetail || data != null && data.local() && !engine.calculating()
                    && !data.covers(probe.getLongitude(), probe.getLatitude()))) {
                returnCard("Вне области расчёта", "Приблизьте выбранную точку, чтобы увидеть ветер у домов");
                return;
            }
        }
        obscuredWidth = obscuredHeight = 0;
        var sample = !lastProbeVisible || data == null ? null : data.sample(probe.getLongitude(), probe.getLatitude());
        int shownLevel = data == null ? 0 : data.level();
        var next = NativeWindProbe.model(reading, sample, lastProbeVisible && lastDetail ? road : null,
            options.manual, snapshot, lastDetail, engine.calculating() || moving,
            lastBearing, inspect, data != null && data.local() && lastProbeVisible, shownLevel);
        if (inspect && options.mode == Mode.SPEED && reading != null && data != null && data.local()) {
            next = next.withScale(reading.atLevel(shownLevel, 1));
        }
        if (inspect && lastProbeVisible && lastDetail && (profileOpen || reading != null && !reading.calm())) {
            var levels = profile.at(data, reading, probe.getLongitude(), probe.getLatitude());
            boolean pending = data == null || shownLevel != profileLevel;
            if (profileOpen && levels.isEmpty()) {
                // Keep the graph and its height while crossing a tile boundary,
                // but never borrow the old column at a different coordinate.
                levels = NativeWindProfile.unavailable();
            }
            if (!levels.isEmpty()) next = next.withProfile(levels, profileOpen, profileLevel,
                profileOpen && pending && (engine.calculating() || moving || awaitingCamera
                    || reading == null && snapshot != null && snapshot.pending())).withFolded(profileFolded);
        } else profile.clear();
        present(next);
    }

    private void returnCard(String title, String text) {
        // Keep the original card's footprint while this more compact prompt
        // is open. Otherwise a point hidden by the sheet can oscillate between
        // covered and visible every time the panel height changes.
        obscuredWidth = Math.max(obscuredWidth, panel.coveredWidth());
        obscuredHeight = Math.max(obscuredHeight, panel.coveredHeight());
        profile.clear();
        overlay.clearProbe();
        if (profileOpen && inRange && lastDetail) {
            Result shown = matching();
            if (shown != null && shown.level() > 0)
                text += "\nНа карте · " + NativeWindProfile.height(shown.level());
        }
        present(new NativeWindPanel.Model("Ветер", title, text, "", "", Double.NaN, 1,
            java.util.Collections.emptyList()).withReturn());
    }

    private void present(NativeWindPanel.Model next) {
        if (hasInspector != inspect || !next.equals(presentation)) {
            controls(inspect);
            var previous = presentation;
            presentation = next;
            panelMotion.update(previous, next, dark, inspect);
            if (next.profileShowing() && !next.folded() && !next.pendingLevel()) {
                chartHeight = panel.coveredHeight();
                chartWidth = panel.coveredWidth();
            }
        }
    }

    private boolean onScreen(LatLng point) {
        PointF px = map.getProjection().toScreenLocation(point);
        return px.x >= 0 && px.x < mapView.getWidth() - Math.max(obscuredWidth, panel.coveredWidth())
            && px.y >= 0 && px.y < mapView.getHeight() - Math.max(obscuredHeight, panel.coveredHeight());
    }

    private void marker() {
        if (!inspect || probe == null || presentation == null || !inRange || !lastProbeVisible
                || presentation.returnToPoint()) {
            overlay.clearProbe();
            return;
        }
        PointF p = map.getProjection().toScreenLocation(probe);
        if (Float.isFinite(p.x) && Float.isFinite(p.y)) {
            double angle = viewport.screenBearing(probe.getLongitude(), probe.getLatitude(),
                presentation.bearing() + lastBearing);
            overlay.probe(p.x, p.y, probe.getLongitude(), probe.getLatitude(),
                angle, presentation.band(), presentation.bearing() + lastBearing);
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
        road = viewport != null && viewport.detail(requestedPlan)
            ? engine.street(location.getLongitude(), location.getLatitude()) : null;
        if (road != null && automatic) {
            LatLng snapped = new LatLng(road.lat(), road.lon());
            PointF a = map.getProjection().toScreenLocation(location);
            PointF b = map.getProjection().toScreenLocation(snapped);
            if (Math.hypot(a.x - b.x, a.y - b.y) < 65 * host.getResources().getDisplayMetrics().density)
                probe = snapped;
        }
    }

    boolean tap(LatLng location) {
        if (!inspect || !live()) return false;
        obscuredWidth = obscuredHeight = 0;
        if (!inRange) {
            probe = location;
            automatic = false;
            focusPoint();
            return true;
        }
        select(location, false);
        updatePanel();
        marker();
        // Choosing another point can replace a short return prompt with the
        // full inspector. Keep the new marker clear of the expanded panel.
        if (presentation != null && !presentation.returnToPoint() && !onScreen(probe)) focusPoint();
        return true;
    }

    private double streetScale() {
        float density = mapView.getResources().getDisplayMetrics().density;
        return Math.min(NativeWindViewport.focusScale(mapView.getWidth()/density, mapView.getHeight()/density),
            (distance == 0 ? 1500 : distance) * .78);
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
            double goal = streetScale();
            double zoom = c.zoom + Math.log(NativeMetroLayer.scale(c.target.getLatitude(), c.zoom) / goal) / Math.log(2);
            // The zoom preserves this centre. Fetch in parallel with the
            // animation; idle() will re-check the actual settled district.
            if (!options.manual) forecast.update(NativeOutdoorWeather.region(
                c.target.getLongitude(), c.target.getLatitude()));
            awaitingCamera = true;
            int id = ++panTicket;
            map.easeCamera(CameraUpdateFactory.zoomTo(Math.min(19, Math.max(8, zoom))), 490);
            main.postDelayed(() -> { if (id == panTicket && awaitingCamera) settled(); }, 900);
        } else idle();
    }

    boolean collapse() {
        if (!inspect) return false;
        resetSelection();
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
        if (moving) draw();
        else idle();
        return true;
    }

    private void resetSelection() {
        panelMotion.stop();
        profile.clear();
        profileOpen = profileFolded = false;
        profileLevel = 0;
        chartWidth = chartHeight = obscuredWidth = obscuredHeight = 0;
    }

    boolean back() {
        if (inspect && presentation != null && presentation.profileShowing()) {
            toggleProfile();
            return true;
        }
        return collapse();
    }

    private void toggleProfile() {
        if (probe == null || presentation == null || !presentation.hasProfile()) return;
        profileOpen = !presentation.profileShowing();
        profileFolded = false;
        // Opening the profile is an explicit choice of this exact coordinate.
        if (profileOpen) automatic = false;
        else if (profileLevel != 0) {
            profileLevel = 0;
            weatherChanged();
            return;
        }
        updatePanel();
        marker();
        if (profileOpen && !onScreen(probe)) focusPoint();
    }

    private void foldProfile() {
        if (!inspect || !profileOpen || probe == null || presentation == null || !presentation.profileShowing()) return;
        profileFolded = !profileFolded;
        updatePanel();
        marker();
        if (!profileFolded && !onScreen(probe)) focusPoint();
    }

    /** Place the chosen coordinate above the panel. Do not modify persistent
     * camera padding or move the map when returning from the chart. */
    private void focusPoint() {
        if (!inspect || probe == null) return;
        var camera = map.getCameraPosition();
        if (camera.target == null || mapView.getWidth() == 0 || mapView.getHeight() == 0) return;
        int w = mapView.getWidth(), h = mapView.getHeight();
        int bottom = Math.max(obscuredHeight, panel.coveredHeight());
        int side = Math.max(obscuredWidth, panel.coveredWidth());
        double density = host.getResources().getDisplayMetrics().density;
        if (profileOpen && !profileFolded && presentation != null && presentation.returnToPoint()) {
            if (side > 0) side = Math.max(side, w/2);
            else if (obscuredHeight <= panel.coveredHeight()) bottom = Math.max(bottom, h*3/5);
        } else if (!profileOpen && presentation != null && presentation.returnToPoint()) {
            // The user has already opened the chart for this point. On
            // return leave just enough room to reopen it without a second
            // camera motion, tile query and solve. Use the measured size.
            int margin = (int)Math.round(32*density);
            if (bottom > 0 && chartHeight > 0)
                bottom = Math.max(bottom, Math.min(chartHeight, 2*(chartHeight+margin)-h));
            if (side > 0 && chartWidth > 0)
                side = Math.max(side, Math.min(chartWidth, 2*(chartWidth+margin)-w));
        }
        double fraction = NativeWindViewport.focusFraction(w, h, side, bottom, camera.tilt, 28*density);
        PointF pixel = new PointF((float)((w-side*fraction)*.5), (float)((h-bottom*fraction)*.5));
        LatLng anchor = map.getProjection().fromScreenLocation(pixel);
        double goal = streetScale();
        double current = NativeMetroLayer.scale(probe.getLatitude(), camera.zoom);
        double zoom = Math.max(camera.zoom, Math.min(19, camera.zoom + Math.log(current / goal) / Math.log(2)));
        // With very large fonts there may be only a thin strip of map left.
        // If even the nearest usable pixel is beyond the typical boundary,
        // zoom into the model's fixed upstream margin, keeping the user's pitch.
        double offset = camera.target.distanceTo(anchor);
        if (viewport != null && offset > .52 * Math.max(w,h) * viewport.metresPerDp / density && offset > 60) {
            double close = camera.zoom + Math.log(offset / 60) / Math.log(2);
            zoom = Math.max(zoom, Math.min(19, close));
        }
        LatLng target = centeredTarget(camera.target, anchor, probe, camera.zoom - zoom);
        var update = CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder(camera)
            .zoom(zoom).target(target).build());
        int id = ++panTicket;
        awaitingCamera = true;
        obscuredWidth = obscuredHeight = 0;
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) map.easeCamera(update, 380);
        else map.moveCamera(update);
        main.postDelayed(() -> { if (id == panTicket && awaitingCamera) settled(); }, 800);
    }

    static LatLng centeredTarget(LatLng center, LatLng anchor, LatLng selected, double zoomDelta) {
        double factor = Math.pow(2, zoomDelta);
        double lon = selected.getLongitude() + factor * NativeWindViewport.wrap(
            center.getLongitude() - anchor.getLongitude());
        double y = NativeWindViewport.mercator(selected.getLatitude()) + factor *
            (NativeWindViewport.mercator(center.getLatitude()) - NativeWindViewport.mercator(anchor.getLatitude()));
        return new LatLng(NativeWindViewport.latitude(Math.max(0, Math.min(1, y))), NativeWindViewport.wrap(lon));
    }

    private void action(int command) {
        if (!live()) return;
        if (command == 1) openInspector();
        else if (command == 2) collapse();
        else if (command == 3) settings(() -> {});
        else if (command == 4) options.about(matching(), probe, reading);
        else if (command == 5) toggleProfile();
        else if (command == 6) focusPoint();
        else if (command == 7) foldProfile();
        else if (command >= 200 && command < 200 + NativeOutdoorWindSolver.LEVEL_COUNT) {
            if (!inspect || !profileOpen || presentation == null || !presentation.profileShowing()
                    || profileLevel == command - 200) return;
            profileLevel = command - 200;
            weatherChanged();
        } else if (command >= 100 && command < 200 && snapshot != null && !options.manual) {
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
