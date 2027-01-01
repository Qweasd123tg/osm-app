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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeOutdoorWindField.Paths;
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
    private final List<Long> buildingReads = new ArrayList<>();
    private NativeWindEngine engine;
    private List<Feature> buildings = Collections.emptyList();
    private Runnable afterEmission;
    private int streetReads;

    NativeWindEngineChecks(Instrumentation test, MapLibreMap map, StringBuilder log) {
        this.test = test;
        this.map = map;
        this.log = log;
    }

    void run() throws Exception {
        Style style = awaitStyle();
        ui(() -> {
            // No offline store or weather service. Feed detached synthetic
            // building rows and query real streets for the road-cache check.
            engine = new NativeWindEngine(null,
                () -> {
                    emissions.add(new Emission(engine.result(), engine.calculating()));
                    Runnable action = afterEmission;
                    afterEmission = null;
                    if (action != null) action.run();
                },
                (current, layer) -> {
                    if ("transportation_name".equals(layer)) streetReads++;
                    if ("building".equals(layer)) {
                        buildingReads.add(SystemClock.uptimeMillis());
                        return buildings;
                    }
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
            partialTiles(detail);
            Plan shifted = cachedMovementAndOverlap(detail);
            pathsOnly(shifted);
            levelChanges(shifted);
            overviewAndBack(shifted);
            chooseWhileLoading();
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
            // The offline catalog may become ready while the initial visible
            // source is empty. A cold urban viewport still needs verification.
            engine.geometryChanged();
            var deadline = NativeWindEngine.class.getDeclaredField("queuedAt");
            deadline.setAccessible(true);
            long first = deadline.getLong(engine);
            check(first <= SystemClock.uptimeMillis(), "Cold request was debounced");
            for (int k = 0; k < 50; k++) engine.tilesChanged("openmaptiles");
            check(first == deadline.getLong(engine), "Tile burst postponed the initial solve");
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
            buildings = Collections.singletonList(building(lon));
            engine.geometryChanged(); // e.g. offline pack installed without a style change
            return null;
        });
        Result city = awaitResult(detail, 270, before + 1);
        check(city.local() && city.sample(detail.grid().lon(), 0).blocked(),
            "Newly available building didn't replace confirmed ambient wind");
        ui(() -> {
            buildings = Collections.emptyList();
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

    private static Feature building(double lon) {
        Point corner = Point.fromLngLat(lon-.0002, -.0002);
        Feature feature = Feature.fromGeometry(Polygon.fromLngLats(Collections.singletonList(Arrays.asList(
            corner, Point.fromLngLat(lon+.0002, -.0002), Point.fromLngLat(lon+.0002, .0002),
            Point.fromLngLat(lon-.0002, .0002), corner))));
        feature.addNumberProperty("render_height", 30);
        return feature;
    }

    private void partialTiles(Plan detail) throws Exception {
        double lon = detail.grid().lon();
        double secondLon = lon + .0008;
        Feature a = building(lon), b = building(secondLon), c = building(lon - .0008);
        List<Feature> partial = Collections.singletonList(a), full = Arrays.asList(a, b);
        int before = count();
        ui(() -> {
            buildings = partial;
            engine.tilesChanged("openmaptiles");
            return null;
        });
        Result first = awaitResult(detail, 270, before + 1);
        check(first.sample(lon, 0).blocked(), "Partial urban tile was not accepted");

        ui(() -> {
            buildings = full;
            engine.tilesChanged("openmaptiles");
            return null;
        });
        Result complete = awaitResult(detail, 270, before + 2);
        check(complete != first && complete.sample(secondLon, 0).blocked(),
            "Loading an additional building did not immediately expand geometry");
        int read = ui(buildingReads::size);
        ui(() -> {
            // Restore the full geometry in the first completion callback. This
            // guarantees the test's recovery occurs before the repeat read,
            // even if the emulator's worker or test thread is heavily loaded.
            afterEmission = () -> {
                buildings = full;
                engine.tilesChanged("openmaptiles");
            };
            buildings = partial;
            engine.tilesChanged("openmaptiles");
            return null;
        });
        Result restored = awaitResult(detail, 270, before + 4);
        check(restored == complete, "Transient partial tile discarded the published solve");
        ui(() -> {
            Emission seen = emissions.get(before + 2);
            check(seen.result() == complete && seen.calculating(),
                "Partial tile prematurely removed a building");
            check(buildingReads.size() == read + 2, "Transient partial tiles restarted the worker unnecessarily");
            return null;
        });
        quiet(restored, before + 4, "Restored full tile");

        int replaceRead = ui(buildingReads::size);
        ui(() -> {
            // A changed set of the same cardinality also removes a building.
            // Change the suspect again after its first observation, which
            // must reset the confirmation window.
            afterEmission = () -> {
                buildings = partial;
                engine.tilesChanged("openmaptiles");
            };
            buildings = Arrays.asList(a, c);
            engine.tilesChanged("openmaptiles");
            return null;
        });
        Result removed = awaitResult(detail, 270, before + 7);
        check(removed != complete && !removed.sample(secondLon, 0).blocked(),
            "A confirmed removal kept an obsolete building");
        ui(() -> {
            check(emissions.get(before + 4).result() == complete && emissions.get(before + 4).calculating(),
                "A changed set with equal counts was applied immediately");
            check(emissions.get(before + 5).result() == complete && emissions.get(before + 5).calculating(),
                "A changed candidate did not restart verification");
            check(buildingReads.size() == replaceRead + 3
                && buildingReads.get(replaceRead + 2) - buildingReads.get(replaceRead + 1) >= 750,
                "Removal was not confirmed by a separate, later read of the same candidate");
            return null;
        });
        quiet(removed, before + 7, "Confirmed partial tile");

        ui(() -> {
            buildings = full;
            engine.tilesChanged("openmaptiles");
            return null;
        });
        Result beforeGesture = awaitResult(detail, 270, before + 8);
        ui(() -> {
            afterEmission = () -> engine.moving(true);
            buildings = partial;
            engine.tilesChanged("openmaptiles");
            return null;
        });
        check(awaitResult(detail, 270, before + 9) == beforeGesture,
            "Gesture failed to retain geometry during tile verification");
        SystemClock.sleep(800);
        int gestureRead = ui(buildingReads::size);
        ui(() -> {
            check(emissions.size() == before + 9 && !engine.calculating(),
                "A confirmation timer fired during a camera gesture");
            engine.moving(false);
            engine.request(detail, 270);
            return null;
        });
        Result settled = awaitResult(detail, 270, before + 11);
        check(settled != beforeGesture && !settled.sample(secondLon, 0).blocked(),
            "Settled viewport never confirmed the disappearing building");
        ui(() -> {
            check(emissions.get(before + 9).result() == beforeGesture && emissions.get(before + 9).calculating(),
                "Time spent moving the camera counted as a settled confirmation");
            check(buildingReads.size() == gestureRead + 2
                && buildingReads.get(gestureRead + 1) - buildingReads.get(gestureRead) >= 750,
                "Settling the camera did not start a new verification window");
            return null;
        });

        int explicitRead = ui(buildingReads::size);
        ui(() -> {
            buildings = Collections.emptyList();
            engine.geometryChanged();
            return null;
        });
        Result erased = awaitResult(detail, 270, before + 12);
        check(!erased.local(), "Explicit offline geometry removal was not applied");
        ui(() -> {
            check(buildingReads.size() == explicitRead + 1,
                "Explicit dataset changes should not wait for a second tile read");
            return null;
        });
        quiet(erased, before + 12, "Explicit geometry removal");
        log.append("Wind partial tiles, restored full geometry reuse, confirmed replacement, gesture deferral and explicit removal OK\n");
    }

    private Plan cachedMovementAndOverlap(Plan detail) throws Exception {
        double lon = detail.grid().lon();
        double second = lon + .0008;
        Feature a = building(lon), b = building(second), leaving = building(lon - .0013);
        List<Feature> full = Arrays.asList(a, b, leaving);
        int before = count();
        int reads = ui(buildingReads::size);
        ui(() -> {
            // A settled pan may expose already parsed vector tiles. MapLibre
            // need not send any EndParse notification for those tiles.
            engine.moving(true);
            buildings = full;
            engine.moving(false);
            engine.request(detail, 270);
            return null;
        });
        Result urban = awaitResult(detail, 270, before + 1);
        check(urban.sample(second, 0).blocked() && ui(buildingReads::size) == reads + 1,
            "Settling on the same plan retained stale geometry from cached tiles");
        check(urban.sample(lon - .0013, 0).blocked(), "Missing fixture building near the old window edge");

        Plan moved = plan(lon + .0007, true, false);
        ui(() -> {
            afterEmission = () -> {
                // The overlap is again fully available, but the western
                // building is now correctly outside the new core window.
                buildings = Arrays.asList(a, b);
                engine.tilesChanged("openmaptiles");
            };
            engine.moving(true);
            buildings = Collections.singletonList(a);
            engine.moving(false);
            engine.request(moved, 270);
            return null;
        });
        Result recovered = awaitResult(moved, 270, before + 3);
        check(recovered.sample(second, 0).blocked(), "An incomplete overlapping solve deleted a shared building");
        ui(() -> {
            Emission first = emissions.get(before + 1);
            check(first.result() == urban && first.calculating(),
                "Changing the solve grid bypassed confirmation of building loss in the overlap");
            return null;
        });
        quiet(recovered, before + 3, "Recovered overlapping window");

        Plan movedAgain = plan(lon + .0011, true, false);
        int removalRead = ui(buildingReads::size);
        ui(() -> {
            engine.moving(true);
            buildings = Collections.singletonList(a);
            engine.moving(false);
            engine.request(movedAgain, 270);
            return null;
        });
        Result removed = awaitResult(movedAgain, 270, before + 5);
        check(!removed.sample(second, 0).blocked(), "Confirmed loss inside overlapping grids never took effect");
        ui(() -> {
            check(emissions.get(before + 3).result() == recovered
                && emissions.get(before + 3).calculating(), "Old field was not retained during overlap verification");
            check(buildingReads.size() == removalRead + 2
                && buildingReads.get(removalRead + 1) - buildingReads.get(removalRead) >= 750,
                "Lost building in the overlap was not independently confirmed");
            return null;
        });

        Plan far = plan(lon + .02, true, false);
        ui(() -> {
            engine.moving(true);
            buildings = Collections.singletonList(building(far.grid().lon()));
            engine.moving(false);
            engine.request(far, 270);
            return null;
        });
        Result newArea = awaitResult(far, 270, before + 6);
        check(newArea.sample(far.grid().lon(), 0).blocked(),
            "Nonoverlapping urban window was not accepted immediately");
        quiet(newArea, before + 6, "Nonoverlapping window");
        log.append("Wind cached tile refresh and overlap-aware building verification OK\n");
        return far;
    }

    private void pathsOnly(Plan detail) throws Exception {
        int before = count();
        int reads = ui(buildingReads::size);
        Result particles = ui(() -> {
            Result value = engine.result();
            engine.request(detail, 270, Paths.STREAMLINES);
            return value;
        });
        check(particles.trails().length > 0 && particles.lines().length == 0,
            "Path-family fixture did not start with particles alone");
        Result lines = awaitResult(detail, 270, before + 1);
        check(lines.lines().length > 0, "Switching to streamlines failed to create them");
        check(lines.model() == particles.model() && lines.walls() == particles.walls()
            && lines.ratios() == particles.ratios(), "Path switch solved the pressure field again");
        ui(() -> {
            engine.request(detail, 270, Paths.PARTICLES);
            return null;
        });
        Result restored = awaitResult(detail, 270, before + 2);
        check(restored == lines && restored.trails() == particles.trails(),
            "Switching back did not reuse the available particle paths");
        check(ui(buildingReads::size) == reads, "Path-only changes queried the map geometry source");
        quiet(restored, before + 2, "Path-family switch");
        log.append("Wind path-family switch reuses the source, pressure field and paths OK\n");
    }

    private void levelChanges(Plan plan) throws Exception {
        int before = count();
        int reads = ui(buildingReads::size);
        Result street = ui(() -> {
            Result ground = engine.result();
            engine.request(plan, 270, Paths.PARTICLES, 2);
            submitOnMain();
            engine.request(plan, 270, Paths.PARTICLES, 7);
            return ground;
        });
        Result high = awaitResult(plan, 270, before + 1);
        check(high.level() == 7 && high.volume() == street.model() && high.model() != street.model(),
            "Obsolete level or repeated projection after selecting an altitude");
        double lon = plan.grid().lon(), lat = plan.grid().lat();
        check(street.sample(lon, lat).blocked() && !high.sample(lon, lat).blocked(),
            "A finite roof blocked the 103 m slice");
        check(Arrays.equals(street.column(lon, lat), high.column(lon, lat)),
            "Changing the map altitude changed the point profile");
        ui(() -> {
            engine.request(plan, 270, Paths.PARTICLES, 3);
            submitOnMain();
            engine.request(plan, 270, Paths.PARTICLES, 0);
            check(engine.result() == street && !engine.calculating(), "Back lost the cached street");
            return null;
        });
        quiet(street, before + 1, "Return to pedestrian level while another slice is being traced");
        check(ui(buildingReads::size) == reads, "A height change queried the map geometry again");
        log.append("Wind altitude supersession, over-roof profile, immediate Back and shared volume OK\n");
    }

    private void overviewAndBack(Plan local) throws Exception {
        int before = count();
        Result street = ui(engine::result);
        Plan overview = plan(local.grid().lon(), false, false);
        ui(() -> { engine.request(overview, 270); return null; });
        Result regional = awaitResult(overview, 270, before + 1);
        check(!regional.local() && regional.column(local.grid().lon(), 0) == null,
            "Overview leaked a street measurement");
        ui(() -> { engine.request(local, 270); return null; });
        Result restored = awaitResult(local, 270, before + 2);
        check(restored.volume() == street.volume() && restored.trails() == street.trails(),
            "Overview evicted the street volume or its paths");
        ui(() -> { engine.request(overview, 270); return null; });
        Result again = awaitResult(overview, 270, before + 3);
        ui(() -> {
            List<Feature> full = buildings;
            afterEmission = () -> { buildings = full; engine.tilesChanged("openmaptiles"); };
            // A nonempty replacement still loses a previously confirmed wall.
            buildings = Collections.singletonList(building(local.grid().lon() + .0008));
            engine.request(local, 270);
            return null;
        });
        Result recovered = awaitResult(local, 270, before + 5);
        ui(() -> {
            Emission first = emissions.get(before + 3);
            check(first.calculating() && first.result() == again && recovered.volume() == street.volume(),
                "Overview forgot confirmed buildings or exposed an unverified replacement");
            return null;
        });
        log.append("Wind overview and return preserve confirmed street geometry and paths OK\n");
    }

    private void chooseWhileLoading() throws Exception {
        int before = count(), reads = ui(buildingReads::size);
        Plan district = plan(-132, true, false);
        CountDownLatch resume = new CountDownLatch(1);
        try {
            ui(() -> {
                // Hold the single worker after its source read. The three taps
                // should update the final slice of the same projection.
                var member = NativeWindEngine.class.getDeclaredField("worker");
                member.setAccessible(true);
                var worker = (ScheduledThreadPoolExecutor) member.get(engine);
                worker.submit(() -> resume.await(5, TimeUnit.SECONDS));
                buildings = Collections.singletonList(building(-132));
                engine.request(district, 270, Paths.STREAMLINES);
                submitOnMain();
                engine.request(district, 270, Paths.STREAMLINES, 1);
                engine.request(district, 270, Paths.STREAMLINES, 5);
                engine.request(district, 270, Paths.STREAMLINES, 7);
                return null;
            });
        } finally {
            resume.countDown();
        }
        Result selected = awaitResult(district, 270, before + 1);
        check(selected.level() == 7 && ui(buildingReads::size) == reads + 1,
            "An altitude tap restarted the district solve or selected the wrong level");
        log.append("Wind taps during a new district solve select the final altitude with one source query OK\n");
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
                check(result.hasPaths(), "Wind field did not produce any paths");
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
