package app.sloi.map;

import android.app.Instrumentation;
import android.graphics.PointF;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ScrollView;

import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

/** A live inspector test for an emulator already configured for manual western
 * wind, with local building geometry at Moskovsky Prospekt. */
final class NativeWindPointChecks {
    private static final LatLng DISTRICT = new LatLng(59.87550, 30.31973);
    private static final String[] HEIGHTS = {
        "103 м", "66 м", "42 м", "27 м", "17 м", "10 м", "5,25 м", "1,75 м"
    };
    private static final double MAP_EPSILON = 1e-7;

    private final Instrumentation test;
    private final NativeMapActivity activity;
    private final MapLibreMap map;
    private final MapView view;
    private final StringBuilder log;
    private NativeWindLayer layer;
    private NativeWindEngine engine;
    private NativeWindPanel panel;

    NativeWindPointChecks(Instrumentation test, NativeMapActivity activity, MapLibreMap map,
                          MapView view, StringBuilder log) {
        this.test = test;
        this.activity = activity;
        this.map = map;
        this.view = view;
        this.log = log;
    }

    void run() throws Exception {
        await("The real wind layer did not become active", 30_000, this::findReadyLayer);
        ui(() -> {
            NativeWindOptions options = (NativeWindOptions) read(layer, "options");
            require(options.manual && Math.abs(options.speed - 5.) < 1e-6
                && Math.abs(options.from - 270.) < 1e-6,
                "Expected the emulator fixture with the existing manual 5 m/s western wind");
            return null;
        });

        try {
            move(DISTRICT, 16.48, 0, 0);
            await("No resolved building field at the fixture district", 45_000, this::localField);
            ui(() -> {
                // The inspector is opened through the same callback as the
                // chip. The test never enables a layer or writes preferences.
                command(1);
                return null;
            });
            await("Inspector did not expose a real vertical profile", 30_000, this::profileAvailable);

            LatLng selected = ui(() -> chooseOutdoorPoint(null));
            ui(() -> {
                require(layer.tap(selected), "Live wind inspector rejected a street tap");
                return null;
            });
            await("The tapped street did not obtain a local profile", 25_000,
                () -> profileAvailable() && samePoint(selected, point()) && !flag("automatic"));
            ui(() -> { verifyLevels(presentation().levels()); return null; });

            leftAction("По высоте", 5);
            await("Profile mode did not open", 25_000,
                () -> !busyCamera() && profileAvailable() && presentation().profileShowing());
            CameraPosition beforeBack = ui(map::getCameraPosition);
            ui(() -> {
                require(samePoint(selected, point()), "Opening the profile changed the selected coordinate");
                verifyLevels(presentation().levels());
                return null;
            });
            var street = ui(engine::result);
            var speeds = ui(() -> presentation().levels());
            require(street.level() == 0 && ui(() -> presentation().activeLevel() == 0),
                "A newly opened profile did not start at pedestrian height");
            for (int level : new int[]{2, 4, 7}) {
                chooseLevel(level);
                ui(() -> {
                    sameCamera(beforeBack, map.getCameraPosition(), "Picking an altitude moved the map");
                    require(engine.result().volume() == street.volume(), "Picking an altitude re-solved the volume");
                    require(presentation().levels().equals(speeds), "Picking an altitude changed the chart");
                    var sample = engine.result().sample(selected.getLongitude(), selected.getLatitude());
                    var row = speeds.get(7-level);
                    if (sample != null && !sample.blocked() && Double.isFinite(row.bearing())) {
                        double direction = NativeOutdoorWindField.towards(sample);
                        var raw = street.column(selected.getLongitude(), selected.getLatitude())[level];
                        require(angleDifference(direction, NativeOutdoorWindField.towards(raw)) < .001,
                            "Slice and volume disagree on the flow direction");
                        // The panel intentionally quantises bearings to half a degree.
                        require(angleDifference(direction, row.bearing()) < .251,
                            "Map and profile disagree on the flow direction " + direction + " / " + row.bearing());
                        require(presentation().band() == row.band(), "Map and profile disagree on the wind band");
                    }
                    return null;
                });
            }
            log.append("Live point: 10 m, 27 m and 103 m redraw the active map without changing the camera or volume OK\n");
            foldedProfile(beforeBack, selected);
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            await("Back did not restore the ordinary wind inspector", 12_000,
                () -> flag("inspect") && presentation() != null && !presentation().profileShowing()
                    && !busyCamera() && engine.result() != null && engine.result().level() == 0);
            SystemClock.sleep(450);
            ui(() -> {
                sameCamera(beforeBack, map.getCameraPosition(), "Back moved the map");
                require(samePoint(selected, point()), "Back discarded the selected point");
                require(!activity.isFinishing(), "Back closed the map along with the profile");
                return null;
            });
            log.append("Live point: eight vertical slices, explicit profile tap and Back without moving the camera OK\n");

            // Use exactly the two requested zooms, retaining the same target.
            LatLng zoomTarget = beforeBack.target;
            move(zoomTarget, 16.48, 0, 0);
            verifyPoint(selected, "16.48");
            move(zoomTarget, 16.50, 0, 0);
            verifyPoint(selected, "16.50");
            LatLng smallPan = new LatLng(zoomTarget.getLatitude() + .00012,
                zoomTarget.getLongitude() + .00020);
            move(smallPan, 16.50, 0, 0);
            verifyPoint(selected, "small pan");
            move(smallPan, 16.50, 45, 37);
            verifyPoint(selected, "tilt and rotation");
            log.append("Live point: zoom threshold 16.48→16.50, short pan, tilt and bearing preserve the coordinate OK\n");

            LatLng distant = new LatLng(smallPan.getLatitude() + .015, smallPan.getLongitude());
            move(distant, 16.50, 45, 37);
            await("Moving to another neighborhood did not expose the return action", 25_000,
                () -> flag("inspect") && samePoint(selected, point()) && presentation() != null
                    && presentation().returnToPoint() && presentation().leftCommand() == 6);
            leftAction("К точке", 6);
            await("Return did not restore the same probe inside the uncovered map", 45_000,
                () -> !busyCamera() && samePoint(selected, point()) && pointVisible(selected)
                    && profileAvailable() && !presentation().returnToPoint());
            ui(() -> { verifyLevels(presentation().levels()); return null; });
            log.append("Live point: large pan exposes «К точке», returning preserves the probe and restores its profile OK\n");

            leftAction("По высоте", 5);
            await("Profile did not reopen", 15_000, () -> profileAvailable() && presentation().profileShowing());
            chooseLevel(4);
            move(distant, 16.5, 60, 0);
            await("Missing profile return action at high pitch", 10_000,
                () -> presentation().returnToPoint() && flag("profileOpen"));
            leftAction("К точке", 6);
            await("Returning at 60 degrees lost the profile or put it outside the solved volume", 25_000,
                () -> !busyCamera() && !engine.calculating() && samePoint(selected, point())
                    && pointVisible(selected) && profileAvailable() && presentation().profileShowing()
                    && engine.result() != null && engine.result().level() == 4 && presentation().activeLevel() == 4
                    && engine.result().covers(selected.getLongitude(), selected.getLatitude()));
            ui(() -> {
                verifyLevels(presentation().levels());
                require(Math.abs(map.getCameraPosition().tilt - 60) < .5, "Return flattened the map");
                return null;
            });
            log.append("Live point: open profile returns on the 27 m slice inside the volume at 60 degrees pitch OK\n");

            // The new point is visible above the small return prompt but
            // would be hidden underneath the full eight-row profile.
            move(new LatLng(selected.getLatitude()+.00035, selected.getLongitude()), 16.50, 0, 0);
            await("Expected a solved district", 20_000, () -> localField() && !engine.calculating());
            await("Missing prompt before low tap", 10_000, () -> presentation().returnToPoint());
            LatLng low = ui(() -> {
                int width = view.getWidth() - panel.coveredWidth();
                int height = view.getHeight() - panel.coveredHeight();
                LatLng target = map.getProjection().fromScreenLocation(new PointF(width*.49f, height*.86f));
                require(layer.tap(target), "Lower tap rejected");
                return target;
            });
            await("Expanding the profile covered a newly selected point", 25_000,
                () -> !busyCamera() && samePoint(low, point()) && pointVisible(low)
                    && profileAvailable() && presentation().profileShowing());
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            await("Back after return did not close just the profile", 12_000,
                () -> profileAvailable() && !presentation().profileShowing() && engine.result().level() == 0);
            log.append("Live point: low replacement tap remains visible above the restored chart OK\n");

            LatLng replacement = ui(() -> chooseOutdoorPoint(selected));
            ui(() -> {
                require(layer.tap(replacement), "Inspector rejected a second street tap");
                return null;
            });
            await("Inspector did not select the second street point", 25_000,
                () -> profileAvailable() && samePoint(replacement, point()) && !samePoint(selected, point()));
            ui(() -> { verifyLevels(presentation().levels()); return null; });
            modesAndCalm(replacement);
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            await("Back did not close the ordinary wind inspector", 12_000, () -> !flag("inspect"));
            require(ui(() -> point() == null && panel.coveredHeight() == 0 && panel.coveredWidth() == 0),
                "Closed inspector retained a selected coordinate or obscured the map");
            log.append("Live point: another map tap selects a new column; closing restores the map OK\n");
        } finally {
            ui(() -> {
                if (layer != null) layer.collapse();
                return null;
            });
        }
    }

    private void chooseLevel(int level) throws Exception {
        var initial = ui(engine::result);
        boolean busy = ui(engine::calculating);
        boolean panning = ui(this::busyCamera);
        boolean samePlanAtTap = ui(() -> initial != null && initial.plan().equals(read(layer, "requestedPlan")));
        boolean waitingTiles = ui(() -> read(engine, "candidate") != null);
        long start = SystemClock.uptimeMillis();
        ui(() -> { command(200 + level); return null; });
        long dispatched = SystemClock.uptimeMillis();
        await("The selected map level did not load " + level, 15_000, () -> {
            var active = engine.result();
            return profileAvailable() && presentation().profileShowing()
                && !presentation().pendingLevel() && presentation().activeLevel() == level
                && active != null && active.level() == level && active.hasPaths()
                && ((NativeWindOverlay)read(layer, "overlay")).showing(active);
        });
        long shown = SystemClock.uptimeMillis();
        var first = ui(engine::result);
        await("Wind geometry did not settle after changing height", 20_000, () -> !engine.calculating());
        var result = ui(engine::result);
        log.append("Live point: ").append(HEIGHTS[7-level]).append(" dispatch ")
            .append(dispatched-start).append(" ms, layer ready within ").append(shown-start)
            .append(" ms (80 ms polling), idle after ").append(SystemClock.uptimeMillis()-start)
            .append(" ms, pending at tap=").append(busy)
            .append(", camera moving=").append(panning).append(", current plan=").append(samePlanAtTap)
            .append(", waiting tiles=").append(waitingTiles)
            .append(", same grid=").append(initial != null && first != null
                && initial.plan().grid().equals(first.plan().grid()))
            .append(", same volume=").append(initial != null && first != null && initial.volume() == first.volume())
            .append(", later refresh=").append(first != result).append('\n');
    }

    private void foldedProfile(CameraPosition expected, LatLng selected) throws Exception {
        View card = ui(panel::inspectorView);
        if (!(card instanceof SlintScene)) {
            log.append("Live point: native card, Slint header drags skipped\n");
            return;
        }
        int full = ui(panel::coveredHeight);
        float density = card.getResources().getDisplayMetrics().density;
        long down = SystemClock.uptimeMillis();
        dispatch(card, down, MotionEvent.ACTION_DOWN, 78*density, 28*density);
        dispatch(card, down, MotionEvent.ACTION_MOVE, 78*density, 45*density);
        dispatch(card, down, MotionEvent.ACTION_CANCEL, 78*density, 50*density);
        await("Cancel did not settle the chart", 4_000,
            () -> !presentation().folded() && Math.abs(card.getTranslationY()) < .01f);
        dragHeader(card, 124*density);
        await("Header drag did not fold the chart", 5_000,
            () -> presentation().folded() && panel.coveredHeight() < full*.6
                && card.getHeight() < full*.6 && Math.abs(card.getTranslationY()) < .01f);
        SystemClock.sleep(350);
        tapControl(card, .25f, 34);
        await("Lower altitude control did not select 66 m", 10_000,
            () -> presentation().folded() && presentation().activeLevel() == 6
                && engine.result() != null && engine.result().level() == 6 && !presentation().pendingLevel());
        tapControl(card, .75f, 34);
        await("Upper altitude control did not restore 103 m", 10_000,
            () -> presentation().folded() && presentation().activeLevel() == 7
                && engine.result() != null && engine.result().level() == 7 && !presentation().pendingLevel());
        dragHeader(card, -75*density);
        await("Reverse drag did not reopen the chart", 5_000, () -> !presentation().folded()
            && panel.coveredHeight() == full && Math.abs(card.getTranslationY()) < .01f);
        ui(() -> {
            require(samePoint(selected, point()) && presentation().activeLevel() == 7,
                "Folding changed the probe or lost its altitude");
            sameCamera(expected, map.getCameraPosition(), "Folding moved the map");
            return null;
        });
        log.append("Live point: cancelled drag, fold, 103→66→103 m, unfold, camera and probe unchanged OK\n");
    }

    private void tapControl(View view, float xFraction, int bottomDp) throws Exception {
        float x = ui(() -> view.getWidth()*xFraction);
        float y = ui(() -> view.getHeight()-bottomDp*view.getResources().getDisplayMetrics().density);
        long down = SystemClock.uptimeMillis();
        dispatch(view, down, MotionEvent.ACTION_DOWN, x, y);
        SystemClock.sleep(50);
        dispatch(view, down, MotionEvent.ACTION_UP, x, y);
    }

    private void dragHeader(View card, float distance) throws Exception {
        float scale = card.getResources().getDisplayMetrics().density;
        float x = 70*scale, y = 36*scale;
        long down = SystemClock.uptimeMillis();
        dispatch(card, down, MotionEvent.ACTION_DOWN, x, y);
        for (int i = 1; i <= 6; i++) {
            SystemClock.sleep(22);
            dispatch(card, down, MotionEvent.ACTION_MOVE, x, y+distance*i/6);
        }
        dispatch(card, down, MotionEvent.ACTION_UP, x, y+distance);
    }

    private void modesAndCalm(LatLng selected) throws Exception {
        var options = ui(() -> (NativeWindOptions)read(layer, "options"));
        var initial = ui(() -> options.mode);
        var speed = ui(() -> options.speed);
        leftAction("По высоте", 5);
        await("Profile for mode test did not open", 10_000, () -> profileAvailable()
            && presentation().profileShowing() && !busyCamera());
        try {
            // Only transient renderer inputs. Do not use the settings writer or
            // change stored preferences, even if an assertion fails halfway.
            ui(() -> { options.mode = NativeWindMesh.Mode.SPEED; layer.idle(); return null; });
            await("Street speed surface not displayed", 20_000, () -> !engine.calculating()
                && engine.result() != null && engine.result().level() == 0 && speedLayer("street"));
            chooseLevel(7);
            require(ui(() -> speedLayer("upper")), "Upper tint is drawn below buildings");
            ui(() -> { options.mode = NativeWindMesh.Mode.ARROWS; layer.idle(); return null; });
            await("Arrows did not replace the upper tint", 10_000, () -> !engine.calculating()
                && engine.result().level() == 7 && engine.result().trails().length > 0
                && !(Boolean)read(read(layer, "surface"), "visible"));
            ui(() -> { options.mode = NativeWindMesh.Mode.SPEED; layer.idle(); return null; });
            chooseLevel(0);
            require(ui(() -> speedLayer("street")), "Street view did not restore its raster draw order");
            chooseLevel(7);
            ui(() -> { options.speed = 0; layer.idle(); return null; });
            await("Calm wind retained an upper layer", 10_000, () -> engine.result() == null
                && !presentation().profileShowing() && !flag("profileOpen")
                && !(Boolean)read(read(layer, "surface"), "visible"));
        } finally {
            ui(() -> { options.speed = speed; options.mode = initial; layer.idle(); return null; });
        }
        await("Wind recovery reopened an upper layer", 25_000, () -> !engine.calculating()
            && samePoint(selected, point()) && profileAvailable() && !presentation().profileShowing()
            && engine.result() != null && engine.result().level() == 0);
        log.append("Live point: ground/upper speed tint, arrows, 5→0→5 m/s and street recovery OK\n");
    }

    private boolean speedLayer(String name) throws ReflectiveOperationException {
        Object surface = read(layer, "surface");
        Object target = read(surface, name);
        return target != null && (Boolean)read(surface, "visible") && target == read(surface, "layer");
    }

    private boolean findReadyLayer() throws ReflectiveOperationException {
        Object platform = read(activity, "platform");
        if (!(platform instanceof NativeFeatures)) return false;
        Object outdoor = read(platform, "outdoor");
        if (!(outdoor instanceof NativeOutdoor)) return false;
        Object wind = read(outdoor, "windLayer");
        if (!(wind instanceof NativeWindLayer candidate)) return false;
        layer = candidate;
        engine = (NativeWindEngine) read(layer, "engine");
        panel = (NativeWindPanel) read(layer, "panel");
        return layer.enabled() && flag("resumed") && read(layer, "style") != null
            && view.getWidth() > 0 && view.getHeight() > 0;
    }

    private boolean localField() {
        NativeOutdoorWindField.Result result = engine.result();
        return result != null && result.local() && Math.abs(result.from() - 270.) < 1e-6;
    }

    private boolean profileAvailable() throws ReflectiveOperationException {
        NativeWindPanel.Model model = presentation();
        return flag("inspect") && model != null && model.hasProfile() && model.levels().size() == 8;
    }

    private LatLng chooseOutdoorPoint(LatLng exclude) {
        NativeOutdoorWindField.Result data = engine.result();
        require(data != null && data.local(), "No local field while choosing a street point");
        int width = view.getWidth() - panel.coveredWidth();
        int height = view.getHeight() - panel.coveredHeight();
        // Pick from the upper portion of the map, leaving room for the taller
        // profile. Check the actual field so a changed tile or an OSM edit
        // cannot accidentally turn the fixture into an indoor location.
        double[] columns = {.5, .42, .58, .34, .66, .24, .76};
        double[] rows = {.42, .30, .54, .20, .67, .11, .78};
        for (double y : rows) for (double x : columns) {
            LatLng candidate = map.getProjection().fromScreenLocation(new PointF(
                (float)(x * width), (float)(y * height)));
            if (exclude != null && candidate.distanceTo(exclude) < 12) continue;
            var sample = data.sample(candidate.getLongitude(), candidate.getLatitude());
            if (sample != null && !sample.blocked() && Double.isFinite(sample.ratio()) && sample.ratio() > .01)
                return candidate;
        }
        throw new AssertionError("No accessible street sample in the visible map");
    }

    private void verifyLevels(List<NativeWindPanel.Level> levels) {
        require(levels.size() == HEIGHTS.length, "Incomplete vertical profile: " + levels);
        double maximum = 0;
        for (int i = 0; i < HEIGHTS.length; i++) {
            NativeWindPanel.Level level = levels.get(i);
            require(HEIGHTS[i].equals(level.height().replace('\u00a0', ' ')),
                "Unexpected slice order or height " + levels);
            require(!level.speed().isBlank(), "Slice has no speed or state at " + level.height());
            if (level.fraction() >= 0.) {
                require(level.referenceFraction() > 0 && level.referenceFraction() <= 1
                    && !level.referenceSpeed().isBlank(), "Missing reference at " + level.height());
                maximum = Math.max(maximum, level.fraction());
            }
            else require(Double.isNaN(level.bearing()), "Unavailable slice has a direction");
        }
        require(maximum > 0 && maximum <= 1, "Invalid vertical speed scale: " + levels);
    }

    private void move(LatLng center, double zoom, double tilt, double bearing) throws Exception {
        ui(() -> {
            map.cancelAllVelocityAnimations();
            map.cancelTransitions();
            map.moveCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder()
                .target(center).zoom(zoom).tilt(tilt).bearing(bearing).build()));
            return null;
        });
        SystemClock.sleep(240);
        await("Camera did not settle at " + center + ", zoom " + zoom + ", tilt " + tilt
              + ", bearing " + bearing, 15_000, () -> {
            CameraPosition camera = map.getCameraPosition();
            NativeWindViewport viewport = (NativeWindViewport) read(layer, "viewport");
            return !busyCamera() && camera.target != null && camera.target.distanceTo(center) < 2
                && Math.abs(camera.zoom - zoom) < .015 && Math.abs(camera.tilt - tilt) < .5
                && angleDifference(camera.bearing, bearing) < .5 && viewport != null
                && Math.abs(viewport.zoom - camera.zoom) < .015
                && Math.abs(viewport.lat - camera.target.getLatitude()) < MAP_EPSILON
                && Math.abs(viewport.lon - camera.target.getLongitude()) < MAP_EPSILON;
        });
    }

    private void verifyPoint(LatLng selected, String movement) throws Exception {
        require(ui(() -> flag("inspect") && !flag("automatic") && samePoint(selected, point())),
            "Camera changed the point after " + movement + ": " + ui(this::diagnostics));
    }

    private boolean pointVisible(LatLng point) {
        PointF p = map.getProjection().toScreenLocation(point);
        return p.x >= 0 && p.y >= 0 && p.x < view.getWidth() - panel.coveredWidth()
            && p.y < view.getHeight() - panel.coveredHeight();
    }

    private void sameCamera(CameraPosition expected, CameraPosition actual, String message) {
        require(expected.target.distanceTo(actual.target) < .05
                && Math.abs(expected.zoom - actual.zoom) < .0001
                && Math.abs(expected.tilt - actual.tilt) < .01
                && angleDifference(expected.bearing, actual.bearing) < .01,
            message + ": " + expected + " → " + actual);
    }

    private static boolean samePoint(LatLng expected, LatLng actual) {
        return actual != null && Math.abs(expected.getLatitude() - actual.getLatitude()) < 1e-10
            && Math.abs(expected.getLongitude() - actual.getLongitude()) < 1e-10;
    }

    private static double angleDifference(double a, double b) {
        return Math.abs(((a - b + 540) % 360) - 180);
    }

    /** Touch the actual card. The native accessibility fallback retains the
     * same command and supports scrolling to the action if the window is short. */
    private void leftAction(String label, int expectedCommand) throws Exception {
        View inspector = ui(() -> {
            NativeWindPanel.Model model = presentation();
            require(model != null && label.equals(model.leftLabel()) && model.leftCommand() == expectedCommand,
                "Missing " + label + " action: " + model);
            View body = (View) read(panel, "inspector");
            require(body != null, "Visible wind inspector is missing");
            return body;
        });
        if (inspector instanceof SlintScene) {
            tapControl(inspector, .25f, 34);
        } else {
            ui(() -> {
                Button button = findButton(inspector, label);
                require(button != null, "Accessible inspector is missing «" + label + "»");
                if (inspector instanceof ScrollView scroll) scroll.fullScroll(View.FOCUS_DOWN);
                require(button.performClick(), "Native action did not activate");
                return null;
            });
        }
    }

    private void dispatch(View target, long down, int action, float x, float y) throws Exception {
        ui(() -> {
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
            try {
                require(target.dispatchTouchEvent(event), "Wind card rejected touch " + action);
            } finally {
                event.recycle();
            }
            return null;
        });
    }

    private static Button findButton(View root, String label) {
        if (root instanceof Button button && label.contentEquals(button.getText())) return button;
        if (root instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            Button child = findButton(group.getChildAt(i), label);
            if (child != null) return child;
        }
        return null;
    }

    private void command(int command) throws ReflectiveOperationException {
        Method action = NativeWindLayer.class.getDeclaredMethod("action", int.class);
        action.setAccessible(true);
        action.invoke(layer, command);
    }

    private boolean busyCamera() throws ReflectiveOperationException {
        return flag("moving") || flag("awaitingCamera");
    }

    private LatLng point() throws ReflectiveOperationException {
        return (LatLng) read(layer, "probe");
    }

    private NativeWindPanel.Model presentation() throws ReflectiveOperationException {
        return (NativeWindPanel.Model) read(layer, "presentation");
    }

    private boolean flag(String name) throws ReflectiveOperationException {
        return (Boolean) read(layer, name);
    }

    private static Object read(Object instance, String name) throws ReflectiveOperationException {
        Field field = instance.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private String diagnostics() throws ReflectiveOperationException {
        if (layer == null) return "Wind layer unavailable; camera " + map.getCameraPosition();
        var model = presentation();
        var result = engine.result();
        LatLng p = point();
        return "camera=" + map.getCameraPosition() + ", probe=" + p
            + ", visible=" + (p != null && pointVisible(p)) + ", moving=" + busyCamera()
            + ", inspect=" + flag("inspect") + ", automatic=" + flag("automatic")
            + ", local result=" + (result != null && result.local()) + ", calculating=" + engine.calculating()
            + ", panel=" + (model == null ? "none" : model.title() + " / " + model.detail()
                + " / levels=" + model.levels().size() + " / profile=" + model.profileShowing()
                + " / return=" + model.returnToPoint());
    }

    private void await(String message, long timeout, Callable<Boolean> condition) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeout;
        do {
            if (ui(condition)) return;
            SystemClock.sleep(80);
        } while (SystemClock.uptimeMillis() < deadline);
        require(ui(condition), message + "; " + ui(this::diagnostics));
    }

    private <T> T ui(Callable<T> callable) throws Exception {
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try {
                value.set(callable.call());
            } catch (Throwable problem) {
                failure.set(problem);
            }
        });
        if (failure.get() != null) throw new AssertionError("Wind point UI operation failed", failure.get());
        return value.get();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
