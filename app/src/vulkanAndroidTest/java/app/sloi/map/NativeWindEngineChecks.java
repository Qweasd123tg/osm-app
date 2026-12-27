package app.sloi.map;

import android.app.Instrumentation;
import android.os.SystemClock;

import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.Point;
import org.maplibre.geojson.Polygon;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeWindViewport.Plan;

/** The real worker and main-thread lifecycle, using an empty domain far from the visible city. */
final class NativeWindEngineChecks {
    private static final long TIMEOUT_MS = 10_000;
    private record Emission(Result result, boolean calculating) {}

    private final Instrumentation test;
    private final MapLibreMap map;
    private final StringBuilder log;
    // Only accessed on the main thread, including the engine's completion callback.
    private final List<Emission> emissions = new ArrayList<>();
    private NativeWindEngine engine;
    private Feature building;
    private int streetReads;

    NativeWindEngineChecks(Instrumentation test, MapLibreMap map, StringBuilder log) {
        this.test = test;
        this.map = map;
        this.log = log;
    }

    void run() throws Exception {
        Style style = awaitStyle();
        ui(() -> {
            // No offline store or weather service. The engine can query the real
            // vector source, but the Pacific domains below have no buildings.
            engine = new NativeWindEngine(null,
                () -> emissions.add(new Emission(engine.result(), engine.calculating())),
                (current, layer) -> {
                    if ("transportation_name".equals(layer)) streetReads++;
                    if (building != null && "building".equals(layer)) return Collections.singletonList(building);
                    return NativeWindEngine.query(current, layer);
                });
            engine.attach(style);
            return null;
        });
        try {
            Plan initial = plan(-150, false, false);
            initialAndDirection(initial);
            pauseAndResume(initial);
            movementAndEconomy(initial);
            Plan detail = plan(-150, true, false);
            lateTiles(detail);
            replacement(detail);
            detachAndClose(style, detail);
        } finally {
            ui(() -> {
                engine.close();
                return null;
            });
        }
    }

    private void initialAndDirection(Plan plan) throws Exception {
        int before = count();
        ui(() -> {
            engine.request(plan, 270);
            check(engine.calculating() && engine.result() == null, "Cold wind request was not queued");
            return null;
        });
        Result initial = awaitResult(plan, 270, before + 1);
        requireDirection(initial, 1, 0);
        // An equal Plan from a later idle event must not run the solver again.
        ui(() -> {
            engine.request(new Plan(plan.grid(), plan.detail(), plan.economy(), plan.level()), 270);
            engine.tilesChanged("openmaptiles"); // No local geometry at this scale.
            return null;
        });
        quiet(initial, before + 1, "Duplicate ambient request");

        ui(() -> {
            engine.request(plan, 0);
            submitOnMain();
            engine.request(plan, 90);
            check(engine.result() == null && engine.calculating(),
                "Old-direction geometry survived a superseding forecast");
            return null;
        });
        Result westward = awaitResult(plan, 90, before + 2);
        requireDirection(westward, -1, 0);
        quiet(westward, before + 2, "Superseded worker");
        log.append("Wind engine cold start, duplicate request and direction supersession OK\n");
    }

    private void pauseAndResume(Plan plan) throws Exception {
        int before = count();
        ui(() -> {
            engine.request(plan, 0);
            submitOnMain();
            engine.pause();
            check(!engine.calculating() && engine.result() == null, "Pause left an active wind request");
            return null;
        });
        quiet(null, before, "Paused worker");
        ui(() -> {
            engine.request(plan, 0);
            check(engine.calculating(), "Resumed wind request was lost");
            return null;
        });
        Result resumed = awaitResult(plan, 0, before + 1);
        requireDirection(resumed, 0, 1);
        quiet(resumed, before + 1, "Late paused-worker completion");
        log.append("Wind engine pause cancels submitted work and resume restores the latest wind OK\n");
    }

    private void movementAndEconomy(Plan initial) throws Exception {
        int before = count();
        Plan moved = plan(-149.985, false, false);
        Result retained = ui(() -> {
            Result old = engine.result();
            check(initial.equals(old.plan()), "Unexpected starting viewport");
            engine.request(moved, 0);
            check(engine.calculating(), "Viewport refresh was not queued");
            engine.moving(true);
            engine.request(moved, 0);
            check(!engine.calculating() && engine.result() == old,
                "Wind solve restarted during a camera gesture");
            return old;
        });
        quiet(retained, before, "Moving camera");
        ui(() -> {
            engine.moving(false);
            engine.request(moved, 0);
            check(engine.calculating() && engine.result() == retained,
                "Wind did not retain the valid field until a replacement viewport arrived");
            return null;
        });
        Result settled = awaitResult(moved, 0, before + 1);
        check(settled != retained, "Camera changed without replacing the wind field");
        Plan economy = plan(-149.985, false, true);
        ui(() -> {
            engine.request(economy, 0);
            return null;
        });
        Result reduced = awaitResult(economy, 0, before + 2);
        ui(() -> {
            engine.request(economy, 0);
            return null;
        });
        quiet(reduced, before + 2, "Repeated economy request");
        log.append("Wind engine gesture deferral, settled viewport and economy refresh OK\n");
    }

    private void lateTiles(Plan detail) throws Exception {
        int before = count();
        ui(() -> {
            engine.clear();
            engine.request(detail, 270);
            return null;
        });
        Result ready = awaitResult(detail, 270, before + 2);
        ui(() -> {
            Emission first = emissions.get(before);
            check(first.result() == null && first.calculating(),
                "An unconfirmed empty urban tile was displayed on the first solve");
            check(!ready.local(), "Unexpected buildings in the isolated Pacific domain");
            engine.tilesChanged("other-source");
            check(!engine.calculating(), "Unrelated tile invalidated the wind field");
            return null;
        });
        quiet(ready, before + 2, "Unrelated tile");
        ui(() -> {
            // This is the same notification the layer sends on MapLibre EndParse.
            engine.tilesChanged("openmaptiles");
            engine.tilesChanged("openmaptiles");
            check(engine.calculating() && engine.result() == ready,
                "Late building tile neither refreshed nor retained the valid field");
            return null;
        });
        Result refreshed = awaitResult(detail, 270, before + 3);
        check(refreshed == ready, "Unchanged geometry did not reuse the solved field");
        quiet(refreshed, before + 3, "Coalesced tile notifications");
        log.append("Wind engine empty tile confirmation, late tile refresh and deduplication OK\n");
    }

    private void replacement(Plan detail) throws Exception {
        int before = count();
        ui(() -> {
            double lon = detail.grid().lon();
            engine.street(lon, 0);
            engine.street(lon + .00005, 0);
            check(streetReads == 1, "Two taps queried the same road source twice");
            Point corner = Point.fromLngLat(lon-.0002, -.0002);
            building = Feature.fromGeometry(Polygon.fromLngLats(Collections.singletonList(Arrays.asList(
                corner, Point.fromLngLat(lon+.0002, -.0002), Point.fromLngLat(lon+.0002, .0002),
                Point.fromLngLat(lon-.0002, .0002), corner))));
            building.addNumberProperty("render_height", 30);
            engine.geometryChanged(); // e.g. offline pack installed without a style change
            return null;
        });
        Result city = awaitResult(detail, 270, before + 1);
        check(city.local() && city.sample(detail.grid().lon(), 0).blocked(),
            "Newly available building didn't replace confirmed ambient wind");
        ui(() -> {
            building = null;
            engine.tilesChanged("openmaptiles");
            engine.street(detail.grid().lon(), 0);
            check(streetReads == 2, "Stale street cache after tile replacement");
            return null;
        });
        Result ambient = awaitResult(detail, 270, before + 3);
        ui(() -> {
            var first = emissions.get(before+1);
            check(first.calculating() && first.result() == city,
                "First empty replacement tile let the wind through existing buildings");
            check(!ambient.local(), "Confirmed absence never removed old walls");
            return null;
        });
        log.append("Wind engine geometry refresh, street cache and transient empty tile protection OK\n");
    }

    private void detachAndClose(Style style, Plan detail) throws Exception {
        int before = count();
        ui(() -> {
            engine.request(detail, 180);
            submitOnMain();
            engine.attach(null);
            engine.request(detail, 180);
            check(engine.result() == null && !engine.calculating(), "Detached wind style retained work");
            return null;
        });
        quiet(null, before, "Detached worker");
        Plan ambient = plan(-150, false, false);
        ui(() -> {
            engine.attach(style);
            engine.request(ambient, 180);
            return null;
        });
        Result attached = awaitResult(ambient, 180, before + 1);
        requireDirection(attached, 0, -1);
        ui(() -> {
            engine.request(ambient, 90);
            submitOnMain();
            engine.close();
            engine.request(ambient, 90);
            check(engine.result() == null && !engine.calculating(), "Closed wind engine retained work");
            return null;
        });
        quiet(null, before + 1, "Closed worker");
        log.append("Wind engine style detach, reattach and worker disposal OK\n");
    }

    /**
     * Dispatch the already scheduled rebuild immediately on main. Its worker
     * may compute at any speed, but its completion cannot be delivered until
     * this main-thread action returns. That lets the test cancel genuinely
     * submitted work without racing or depending on emulator performance.
     */
    private void submitOnMain() throws Exception {
        Method submit = NativeWindEngine.class.getDeclaredMethod("submit");
        submit.setAccessible(true);
        submit.invoke(engine);
        check(engine.calculating(), "Wind worker did not start");
    }

    private static Plan plan(double longitude, boolean detail, boolean economy) {
        double width = detail ? 384 : 5000;
        double height = detail ? 256 : 3500;
        int budget = economy ? 48 : 80;
        var grid = NativeOutdoorWindSolver.grid(longitude, 0, width, height, budget);
        return new Plan(grid, detail, economy, detail ? 17 : 13);
    }

    private Style awaitStyle() throws Exception {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
        do {
            Style style = ui(map::getStyle);
            if (style != null) return style;
            SystemClock.sleep(40);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("MapLibre style did not initialize for wind engine checks");
    }

    private Result awaitResult(Plan plan, double from, int count) throws Exception {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MS;
        do {
            Result result = ui(() -> {
                check(emissions.size() <= count, "Unexpected wind worker completions: " + emissions.size());
                Result value = engine.result();
                if (emissions.size() == count && !engine.calculating()) {
                    check(value != null && plan.equals(value.plan()) && value.from() == from,
                        "Wind worker published an obsolete plan or direction");
                    return value;
                }
                return null;
            });
            if (result != null) {
                check(result.trails().length > 0, "Wind field did not produce any paths");
                return result;
            }
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Wind engine did not settle on requested plan and direction " + from
            + ", completions: " + ui(emissions::size));
    }

    private int count() throws Exception {
        return ui(emissions::size);
    }

    private void quiet(Result retained, int count, String phase) throws Exception {
        // Wait beyond the engine's normal debounce intervals.
        SystemClock.sleep(380);
        ui(() -> {
            check(!engine.calculating(), phase + " restarted an idle wind worker");
            check(engine.result() == retained, phase + " changed the retained field");
            check(emissions.size() == count, phase + " published an unexpected completion");
            return null;
        });
    }

    private static void requireDirection(Result result, double east, double south) {
        var grid = result.plan().grid();
        var sample = result.model().sampleGrid(grid.width() * .5, grid.height() * .5);
        check(sample != null && !sample.blocked()
            && Math.abs(sample.east() - east) < 1e-4 && Math.abs(sample.south() - south) < 1e-4,
            "Wind engine published velocities inconsistent with the requested direction");
    }

    private <T> T ui(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        test.runOnMainSync(task);
        return task.get();
    }

    private static void check(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }
}
