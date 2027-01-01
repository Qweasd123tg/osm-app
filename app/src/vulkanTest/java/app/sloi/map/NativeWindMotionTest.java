package app.sloi.map;

import org.junit.Test;
import org.maplibre.geojson.Point;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

import static app.sloi.map.NativeOutdoorWindMotion.STRIDE;
import static org.junit.Assert.*;

public final class NativeWindMotionTest {
    static final double ZOOM = 16;
    static final int WIDTH = 400;
    static final int HEIGHT = 720;
    private static final double LAT = 59.934;
    private static final double LON = 30.32;

    static NativeWindViewport viewport(double lon, double lat, double tilt, double zoom) {
        double world = 512 * Math.pow(2, zoom);
        double midY = NativeWindViewport.mercator(lat);
        double halfWidth = WIDTH * 180 / world;
        double halfHeight = HEIGHT * .5 / world;
        double far = tilt == 0 ? 1 : 1.8;
        double near = tilt == 0 ? 1 : .7;
        double north = NativeWindViewport.latitude(midY - halfHeight * far);
        double south = NativeWindViewport.latitude(midY + halfHeight * near);
        return new NativeWindViewport(lon, lat, zoom, tilt, 0, WIDTH, HEIGHT,
            NativeWindViewport.wrap(lon - halfWidth * far), north,
            NativeWindViewport.wrap(lon + halfWidth * far), north,
            NativeWindViewport.wrap(lon + halfWidth * near), south,
            NativeWindViewport.wrap(lon - halfWidth * near), south);
    }

    static NativeOutdoorWindSolver.Grid grid() {
        return NativeOutdoorWindSolver.grid(LON, LAT, 660, 660, 132);
    }

    static Point point(NativeOutdoorWindSolver.Grid g, double x, double y) {
        return Point.fromLngLat(NativeWindViewport.wrap(g.lon() + (x - g.width() / 2.) * g.dx()),
            g.lat() - (y - g.height() / 2.) * g.dy());
    }

    static NativeOutdoorWindSolver.Footprint footprint(NativeOutdoorWindSolver.Grid g, double... xy) {
        var points = new java.util.ArrayList<Point>();
        for (int i = 0; i < xy.length; i += 2) points.add(point(g, xy[i], xy[i+1]));
        points.add(points.get(0));
        return new NativeOutdoorWindSolver.Footprint(List.of(points), 24, 0);
    }

    static NativeOutdoorWindField.Result build(NativeOutdoorWindSolver.Grid g, double from,
                                                List<NativeOutdoorWindSolver.Footprint> buildings) throws Exception {
        var plan = new NativeWindViewport.Plan(g, true, false, (int) ZOOM);
        return new NativeOutdoorWindField(NativeOutdoorWindField.Model.PROJECTED).build(plan, from, buildings);
    }

    private static int seed(NativeOutdoorWindMotion.Trail trail) {
        float[] path = trail.path();
        for (int i = 0; i < path.length; i += STRIDE) {
            if (path[i + 2] == 0) return i;
        }
        throw new AssertionError("Trace has no seed");
    }

    @Test public void freeFlowMovesDownwindWithTravelTimeMeasuredInNormalizedCells() throws Exception {
        // Meteorological bearings point to the source of the wind.
        var g = grid();
        for (double from : new double[] {0, 90, 180, 270, 225}) {
            var result = build(g, from, List.of());
            assertTrue(result.trails().length > 50);
            assertTrue(result.trails().length <= NativeOutdoorWindMotion.MAX_TRAILS);
            double expectedEast = -Math.sin(Math.toRadians(from));
            double expectedSouth = Math.cos(Math.toRadians(from));
            var ids = new HashSet<Long>();
            for (var trail : result.trails()) {
                assertTrue(ids.add(trail.id()));
                assertTrue(trail.phase() >= 0 && trail.phase() < 1);
                assertTrue(trail.density() >= 0 && trail.density() < 1);
                assertTrue(trail.start() < trail.finish());
                seed(trail);
                float[] path = trail.path();
                for (int i = 0; i < trail.last(); i += STRIDE) {
                    double dx = path[i + STRIDE] - path[i];
                    double dy = path[i + STRIDE + 1] - path[i + 1];
                    double dt = path[i + STRIDE + 2] - path[i + 2];
                    assertTrue(dt > 0);
                    assertEquals(1, path[i+3], 1e-6);
                    assertEquals(expectedEast, dx / dt, 1e-4);
                    assertEquals(expectedSouth, dy / dt, 1e-4);
                }
            }
        }
        var report = new NativeOutdoorWindField.Reading(5, -90, 6);
        assertEquals(270, report.from(), 1e-6);
        assertEquals(90, report.towards(), 1e-6);
        var plain = build(g, 225, List.of()).model().sampleGrid(10.5, 10.5);
        assertEquals(45, NativeOutdoorWindField.towards(plain), 1e-4);
        assertTrue(Double.isNaN(NativeOutdoorWindField.towards(new NativeOutdoorWindSolver.Sample(0, 0, 0, false))));
    }

    private static NativeOutdoorWindSolver.Field uniform(NativeOutdoorWindSolver.Grid g, float ratio)
            throws InterruptedException {
        var unit = NativeOutdoorWindSolver.solve(NativeOutdoorWindSolver.raster(g, List.of()), 270, 28);
        Arrays.fill(unit.eastFaces(), ratio);
        Arrays.fill(unit.southFaces(), 0);
        return unit;
    }

    @Test public void slowerLocalVelocityTakesLongerToTraverseTheSameDistance() throws Exception {
        var g = grid();
        var plan = new NativeWindViewport.Plan(g, true, false, (int) ZOOM);
        var walls = new NativeWindWalls(g, List.of());
        var fast = NativeOutdoorWindMotion.trace(plan, uniform(g, 1.5f), walls);
        var slow = NativeOutdoorWindMotion.trace(plan, uniform(g, .5f), walls);
        var fastById = new HashMap<Long, NativeOutdoorWindMotion.Trail>();
        for (var trail : fast) fastById.put(trail.id(), trail);
        int pairs = 0;
        for (var trail : slow) {
            var other = fastById.get(trail.id());
            if (other == null) continue;
            int i = seed(trail);
            int j = seed(other);
            if (i == trail.last() || j == other.last()) continue;
            double slowStep = trail.path()[i+STRIDE] - trail.path()[i];
            double fastStep = other.path()[j+STRIDE] - other.path()[j];
            double slowTime = trail.path()[i+STRIDE+2];
            double fastTime = other.path()[j+STRIDE+2];
            assertEquals(slowStep, fastStep, 1e-5);
            assertEquals(fastTime * 3, slowTime, 1e-5);
            pairs++;
        }
        assertTrue(pairs > 100);
        assertEquals(0, NativeOutdoorWindMotion.trace(plan, uniform(g, 0), walls).length);
    }

    @Test public void bentTracesRemainOutsideRectangularAndThinAngledWalls() throws Exception {
        var g = grid();
        var obstacles = List.of(footprint(g, 48, 47, 64, 47, 64, 78, 48, 78),
            // Only a small fraction of a grid cell thick.
            footprint(g, 86.1, 32, 86.35, 31.85, 104.35, 61.85, 104.1, 62));
        var result = build(g, 270, obstacles);
        assertTrue(result.local());
        assertTrue(result.trails().length > 100);
        int bends = 0;
        for (var trail : result.trails()) {
            float[] path = trail.path();
            for (int i = 0; i < path.length; i += STRIDE) {
                assertFalse(result.walls().contains(path[i], path[i+1]));
                if (i == trail.last()) continue;
                float x = path[i], y = path[i+1];
                float nx = path[i+STRIDE], ny = path[i+STRIDE+1];
                assertTrue(result.walls().clear(x, y, nx, ny));
                assertTrue(result.model().passableGridSegment(x, y, nx, ny));
                assertTrue(path[i+STRIDE+2] > path[i+2]);
                double vx = nx - x, vy = ny - y;
                if (Math.abs(vy) > .05 && x > 30 && x < 80 && y > 35 && y < 95) bends++;
                var local = result.model().sampleGrid((x + nx) * .5, (y + ny) * .5);
                assertFalse(local.blocked());
                assertTrue(local.east()*vx + local.south()*vy > 0);
            }
        }
        assertTrue("Expected meaningful curvature near the building", bends > 20);
    }

    @Test public void obstacleMissedByRasterCannotBeCrossedByAnyTrace() throws Exception {
        var g = grid();
        var thin = footprint(g, 60.01, 8, 60.02, 8, 60.02, 124, 60.01, 124);
        var result = build(g, 270, List.of(thin));
        assertEquals("No cell centre lies inside this wall", 0, result.model().blocks());
        assertTrue(result.walls().contains(60.015, 50));
        assertFalse(result.walls().clear(60, 50, 61, 50));
        int nearby = 0;
        for (var trail : result.trails()) {
            float[] path = trail.path();
            for (int i = 0; i < trail.last(); i += STRIDE) {
                float x = path[i], y = path[i+1];
                float nx = path[i+STRIDE];
                if (y <= 8 || y >= 124) continue;
                assertFalse("A trace crosses the uncaptured wall", x <= 60.02 && nx >= 60.01);
                if (Math.abs(x-60) < 3) nearby++;
            }
        }
        assertTrue("A wall in the populated area should affect actual traces", nearby > 10);
    }

    @Test public void extremeDensityKeepsTrailAndPathBudgetsBounded() throws Exception {
        var g = NativeOutdoorWindSolver.grid(179.9999, 71, 1800, 2200, 192);
        var plan = new NativeWindViewport.Plan(g, true, false, 19);
        var walls = new NativeWindWalls(g, List.of());
        var paths = NativeOutdoorWindMotion.trace(plan, uniform(g, 1), walls);
        assertTrue(paths.length > 1000);
        assertTrue(paths.length <= NativeOutdoorWindMotion.MAX_TRAILS);
        for (var trail : paths) {
            assertTrue(trail.path().length >= 2 * STRIDE);
            // Two 68-step halves and a common seed.
            assertTrue(trail.path().length <= 137 * STRIDE);
            for (float value : trail.path()) assertTrue(Float.isFinite(value));
        }
    }

    @Test public void neighbouringGridsRetainTheSameWorldSeedsAndInteriorTrajectories() throws Exception {
        // Shift the viewport domain by eight cells but keep zoom, cell size and latitude fixed.
        var g = grid();
        var shifted = new NativeOutdoorWindSolver.Grid(g.lon() + 8*g.dx(), g.lat(), g.cell(),
            g.dx(), g.dy(), g.width(), g.height());
        var first = build(g, 270, List.of());
        var second = build(shifted, 270, List.of());
        var byId = new HashMap<Long, NativeOutdoorWindMotion.Trail>();
        for (var trail : first.trails()) byId.put(trail.id(), trail);
        int shared = 0, interior = 0;
        var phases = new HashSet<Float>();
        for (var trail : second.trails()) {
            var previous = byId.get(trail.id());
            if (previous == null) continue;
            int i = seed(trail), j = seed(previous);
            assertEquals(previous.phase(), trail.phase(), 0);
            assertEquals(previous.density(), trail.density(), 0);
            assertEquals(previous.path()[j], trail.path()[i] + 8, 5e-5);
            assertEquals(previous.path()[j+1], trail.path()[i+1], 1e-5);
            phases.add(trail.phase());
            shared++;
            if (trail.path()[i] < g.width() * .3 || trail.path()[i] > g.width() * .6) continue;
            assertEquals(previous.start(), trail.start(), 1e-5);
            assertEquals(previous.finish(), trail.finish(), 1e-5);
            assertEquals(previous.head(12.1, 5), trail.head(12.1, 5), 1e-5);
            interior++;
        }
        assertTrue(shared > first.trails().length * .8);
        assertTrue(phases.size() > 100);
        assertTrue(interior > 50);
    }

    @Test public void worldSeedsAcrossDateLineHaveShortWrappedStepsAndNoDuplicates() throws Exception {
        var g = NativeOutdoorWindSolver.grid(179.9998, LAT, 660, 660, 132);
        var result = build(g, 270, List.of());
        var ids = new HashSet<Long>();
        int crossings = 0;
        for (var trail : result.trails()) {
            assertTrue(ids.add(trail.id()));
            float[] path = trail.path();
            for (int i = 0; i < trail.last(); i += STRIDE) {
                double a = point(g, path[i], path[i+1]).longitude();
                double b = point(g, path[i+STRIDE], path[i+STRIDE+1]).longitude();
                double delta = NativeWindViewport.wrap(b-a);
                assertTrue(delta > 0 && delta < .001);
                if (b < a) crossings++;
            }
        }
        assertTrue(crossings > 5);
    }

    @Test public void reusableVelocityInterpolatesTheSameFieldAsPublicSample() throws Exception {
        var g = grid();
        var result = build(g, 235, List.of(footprint(g, 48, 47, 64, 47, 64, 78, 48, 78)));
        var field = result.model();
        var scratch = new NativeOutdoorWindSolver.Velocity();
        for (double y = .01; y < g.height(); y += 1.7) {
            for (double x = .01; x < g.width(); x += 1.3) {
                var sample = field.sampleGrid(x, y);
                assertEquals(!sample.blocked(), field.velocityAt(x, y, scratch));
                if (sample.blocked()) continue;
                assertEquals(sample.east(), scratch.east, 0);
                assertEquals(sample.south(), scratch.south, 0);
                assertEquals(Math.hypot(sample.east(), sample.south()), scratch.ratio, 1e-12);
                assertEquals(sample.ratio(), scratch.ratio, 0);
            }
        }
        assertFalse(field.velocityAt(Double.NaN, 10, scratch));
        assertFalse(field.velocityAt(10, Double.POSITIVE_INFINITY, scratch));
        assertFalse(field.velocityAt(-.01, 10, scratch));
        assertFalse(field.velocityAt(g.width(), 10, scratch));
    }

    private static double length(NativeOutdoorWindMotion.Trail trail) {
        double distance = 0;
        var path = trail.path();
        for (int i = 0; i < trail.last(); i += STRIDE)
            distance += Math.hypot(path[i + STRIDE] - path[i], path[i + STRIDE + 1] - path[i + 1]);
        return distance;
    }

    private static void assertProbePath(NativeOutdoorWindField.Result result,
                                        NativeOutdoorWindMotion.Trail trail, Point anchor) {
        assertNotNull(trail);
        var field = result.model();
        var path = trail.path();
        int centre = seed(trail);
        assertEquals(field.grid().x(anchor.longitude()), path[centre], 1e-5);
        assertEquals(field.grid().y(anchor.latitude()), path[centre + 1], 1e-5);
        assertEquals(field.sample(anchor.longitude(), anchor.latitude()).ratio(), path[centre + 3], 1e-6);
        for (int i = 0; i < path.length; i += STRIDE) {
            assertNotNull(field.sampleGrid(path[i], path[i + 1]));
            assertFalse(field.sampleGrid(path[i], path[i + 1]).blocked());
            assertFalse(result.walls().contains(path[i], path[i + 1]));
            assertTrue(path[i + 3] > .035);
            if (i == trail.last()) break;
            assertTrue(path[i + STRIDE + 2] > path[i + 2]);
            float x = path[i], y = path[i + 1], nx = path[i + STRIDE], ny = path[i + STRIDE + 1];
            assertTrue(field.passableGridSegment(x, y, nx, ny));
            assertTrue(result.walls().clear(x, y, nx, ny));
            var middle = field.sampleGrid((x + nx) * .5, (y + ny) * .5);
            assertTrue(middle.east() * (nx - x) + middle.south() * (ny - y) > 0);
        }
    }

    @Test public void focusedLineFollowsTheFieldInBothDirectionsFromExactProbe() throws Exception {
        // Cross the date line along the same local grid without introducing
        // jitter at the probe or a discontinuity in the traced path.
        var g = NativeOutdoorWindSolver.grid(179.9998, LAT, 660, 660, 132);
        var result = build(g, 270, List.of(footprint(g, 48, 47, 64, 47, 64, 78, 48, 78)));
        var anchor = point(g, 66.1234, 42.5678);
        var line = NativeOutdoorWindMotion.through(result, anchor.longitude(), anchor.latitude());
        assertProbePath(result, line, anchor);
        assertTrue(line.start() < 0);
        assertTrue(line.finish() > 0);
        assertTrue(length(line) >= 400 * result.plan().units());
        assertTrue(length(line) <= 810 * result.plan().units());
        var repeated = NativeOutdoorWindMotion.through(result, anchor.longitude(), anchor.latitude());
        assertEquals(line.id(), repeated.id());
        assertArrayEquals(line.path(), repeated.path(), 0);
    }

    @Test public void focusedLineStopsAtThinWallOrDomainEdgeAndRejectsBlockedProbe() throws Exception {
        var g = grid();
        var result = build(g, 270, List.of(footprint(g, 8, 8, 18, 8, 18, 18, 8, 18),
            footprint(g, 60.01, 32, 60.02, 32, 60.02, 100, 60.01, 100)));
        var anchor = point(g, 59.8, 50.4);
        var line = NativeOutdoorWindMotion.through(result, anchor.longitude(), anchor.latitude());
        assertProbePath(result, line, anchor);
        assertEquals("The next forward step crosses a wall narrower than a cell", 0, line.finish(), 0);
        assertTrue(line.start() < 0);

        var boundary = point(g, .05, 50.4);
        var edge = NativeOutdoorWindMotion.through(result, boundary.longitude(), boundary.latitude());
        assertProbePath(result, edge, boundary);
        assertEquals(0, edge.start(), 0);
        assertTrue(edge.finish() > 0);

        for (Point rejected : List.of(point(g, 60.015, 50), point(g, 10, 10), point(g, -1, 30))) {
            assertNull(NativeOutdoorWindMotion.through(result, rejected.longitude(), rejected.latitude()));
        }
        Arrays.fill(result.model().eastFaces(), 0);
        Arrays.fill(result.model().southFaces(), 0);
        assertNull(NativeOutdoorWindMotion.through(result, anchor.longitude(), anchor.latitude()));
        assertNull(NativeOutdoorWindMotion.through(build(g, 270, List.of()), anchor.longitude(), anchor.latitude()));
    }

    @Test public void focusedLineAvoidsRetracingAClosedVortex() throws Exception {
        var g = grid();
        // An analytic rotating field provides a genuinely closed streamline
        // for testing loop termination independently of the pressure solver.
        var result = build(g, 270, List.of(footprint(g, 8, 8, 18, 8, 18, 18, 8, 18)));
        for (int y = 0; y < g.height(); y++) {
            for (int x = 0; x <= g.width(); x++)
                result.model().eastFaces()[y * (g.width() + 1) + x] = (float) (-(y + .5 - 66) * .1);
        }
        for (int y = 0; y <= g.height(); y++) {
            for (int x = 0; x < g.width(); x++)
                result.model().southFaces()[y * g.width() + x] = (float) ((x + .5 - 66) * .1);
        }
        double step = Math.min(.48, 3.5 * result.plan().units());
        double clearanceSquared = Math.pow(.9 * step - 1e-4, 2);
        for (double radius : new double[]{2.4, 4.5, 9.7, 14.4}) {
            for (double angle : new double[]{0, .7, 2.3}) {
                var anchor = point(g, 66 + radius * Math.cos(angle), 66 + radius * Math.sin(angle));
                var line = NativeOutdoorWindMotion.through(result, anchor.longitude(), anchor.latitude());
                assertProbePath(result, line, anchor);
                double circumference = 2 * Math.PI * radius;
                assertTrue(length(line) > circumference * .85);
                assertTrue(length(line) < circumference * 1.07);

                // Independently compare all rendered vertices. The integrator
                // excludes the three immediately preceding vertices in either
                // direction, but must stop at any more distant visit.
                float[] path = line.path();
                for (int i = 0; i < path.length; i += STRIDE) {
                    for (int j = i + 4 * STRIDE; j < path.length; j += STRIDE) {
                        double dx = path[i] - path[j], dy = path[i + 1] - path[j + 1];
                        assertTrue(dx * dx + dy * dy >= clearanceSquared);
                    }
                }
            }
        }
    }

    private static NativeOutdoorWindField.Result cityAtLevel(int level) throws Exception {
        // Level 16's street lattice starts closer than the z16 overview.
        var plan = viewport(LON, LAT, 0, level == 16 ? 16.48 : level).plan(false);
        assertTrue(plan.detail());
        assertEquals(level, plan.level());
        var g = plan.grid();
        var buildings = new java.util.ArrayList<NativeOutdoorWindSolver.Footprint>();
        for (int y = 5; y < g.height() - 14; y += 19) {
            for (int x = 5; x < g.width() - 10; x += 17)
                buildings.add(footprint(g, x, y, x + 10, y, x + 10, y + 12, x, y + 12));
        }
        return new NativeOutdoorWindField(NativeOutdoorWindField.Model.PROJECTED).build(plan, 270, buildings);
    }

    private static boolean nearLine(NativeOutdoorWindField.Result field,
                                    NativeOutdoorWindMotion.Trail[] lines,
                                    double x, double y, double radius) {
        for (var line : lines) {
            float[] path = line.path();
            for (int i = 0; i < path.length; i += STRIDE) {
                double a = path[i], b = path[i + 1];
                double dx = x - a, dy = y - b;
                if (dx * dx + dy * dy < radius * radius &&
                    field.model().passableGridSegment(x, y, a, b) && field.walls().clear(x, y, a, b))
                    return true;
            }
        }
        return false;
    }

    @Test public void longStreamlinesCoverUrbanSeedsAtLevels16And17WithoutCrowding() throws Exception {
        for (int level : new int[]{16, 17}) {
            var data = cityAtLevel(level);
            var plan = data.plan();
            var old = data.trails();
            var lines = NativeOutdoorWindMotion.streamlines(plan, data.model(), data.walls(), old);
            assertTrue(lines.length > 30);
            assertTrue(lines.length < old.length / 3);
            int vertices = 0;
            double longest = 0;
            var originals = new HashMap<Long, NativeOutdoorWindMotion.Trail>();
            for (var previous : old) originals.put(previous.id(), previous);
            for (int i = 0; i < lines.length; i++) {
                var line = lines[i];
                float[] path = line.path();
                vertices += path.length / STRIDE;
                double len = length(line) / plan.units();
                assertTrue(len >= 27.99);
                assertTrue(len <= 1027.1);
                longest = Math.max(longest, len);
                var previous = originals.remove(line.id());
                assertNotNull(previous);
                int anchor = seed(line), prior = seed(previous);
                assertEquals(previous.phase(), line.phase(), 0);
                assertEquals(previous.density(), line.density(), 0);
                assertEquals(previous.path()[prior], path[anchor], 0);
                assertEquals(previous.path()[prior + 1], path[anchor + 1], 0);
                assertProbePath(data, line, point(plan.grid(), path[anchor], path[anchor + 1]));
                var earlier = Arrays.copyOf(lines, i);
                for (int j = 0; j < line.last(); j += STRIDE) {
                    double stepDp = Math.hypot(path[j + STRIDE] - path[j],
                        path[j + STRIDE + 1] - path[j + 1]) / plan.units();
                    assertTrue("RK2 step at level " + level + ": " + stepDp, stepDp <= 3.501);
                    if ((j / STRIDE) % 13 == 0)
                        assertFalse(nearLine(data, earlier, path[j], path[j + 1], 17.99 * plan.units()));
                }
            }
            assertTrue(longest > 310);
            assertTrue(vertices < 180_000);

            int tested = 0, covered = 0;
            for (int i = 0; i < old.length; i += 7) {
                float[] path = old[i].path();
                int anchor = seed(old[i]);
                tested++;
                if (nearLine(data, lines, path[anchor], path[anchor + 1], 18.5 * plan.units())) covered++;
            }
            assertTrue("Accessible seed coverage", (double) covered / tested > .83);

            // Exact same priorities and paths despite a different input order.
            NativeOutdoorWindMotion.Trail[] shuffled = old.clone();
            java.util.Collections.shuffle(Arrays.asList(shuffled), new java.util.Random(level));
            var repeated = NativeOutdoorWindMotion.streamlines(plan, data.model(), data.walls(), shuffled);
            assertEquals(lines.length, repeated.length);
            for (int i = 0; i < lines.length; i++) {
                assertEquals(lines[i].id(), repeated[i].id());
                assertArrayEquals(lines[i].path(), repeated[i].path(), 0);
            }
        }
    }

    private static NativeOutdoorWindMotion.Trail candidate(long id, float priority, float x, float y) {
        return new NativeOutdoorWindMotion.Trail(id, .25f, priority,
            new float[] {x, y, 0, 1, x + .1f, y, .1f, 1});
    }

    @Test public void narrowPassagesSeparatedByAnExactWallGetIndependentStreamlines() throws Exception {
        var g = grid();
        // The separating wall is thinner than a raster cell and lies between
        // two candidate tracks much closer than the target line spacing.
        var result = build(g, 270, List.of(footprint(g, 3, 3, 12, 3, 12, 12, 3, 12),
            footprint(g, 18, 60.51, 112, 60.51, 112, 60.55, 18, 60.55)));
        Arrays.fill(result.model().eastFaces(), 1);
        Arrays.fill(result.model().southFaces(), 0);
        var a = candidate(1, .1f, 66, 60.3f);
        var b = candidate(2, .2f, 66, 60.75f);
        var c = candidate(3, .3f, 66, 60.8f);
        var lines = NativeOutdoorWindMotion.streamlines(result.plan(), result.model(), result.walls(),
            new NativeOutdoorWindMotion.Trail[] { c, b, a });
        assertEquals(2, lines.length);
        assertEquals(a.id(), lines[0].id());
        assertEquals(b.id(), lines[1].id());
        assertTrue(length(lines[0]) > 100 * result.plan().units());
        assertTrue(length(lines[1]) > 100 * result.plan().units());
        assertProbePath(result, lines[0], point(g, 66, a.path()[1]));
        assertProbePath(result, lines[1], point(g, 66, b.path()[1]));
    }

    @Test public void smallPanRetainsMostWorldAnchorsInOpenFlow() throws Exception {
        var plan = viewport(LON, LAT, 0, 16.48).plan(false);
        assertTrue(plan.detail());
        var g = plan.grid();
        var building = footprint(g, g.width() - 10, 3, g.width() - 4, 3,
            g.width() - 4, 10, g.width() - 10, 10);
        var shifted = new NativeOutdoorWindSolver.Grid(g.lon() + 8 * g.dx(), g.lat(), g.cell(),
            g.dx(), g.dy(), g.width(), g.height());
        var first = new NativeOutdoorWindField(NativeOutdoorWindField.Model.PROJECTED).build(plan, 270, List.of(building));
        var second = new NativeOutdoorWindField(NativeOutdoorWindField.Model.PROJECTED).build(
            new NativeWindViewport.Plan(shifted, true, false, plan.level()), 270, List.of(building));
        var a = NativeOutdoorWindMotion.streamlines(first.plan(), first.model(), first.walls(), first.trails());
        var b = NativeOutdoorWindMotion.streamlines(second.plan(), second.model(), second.walls(), second.trails());
        var byId = new HashMap<Long, NativeOutdoorWindMotion.Trail>();
        for (var line : a) byId.put(line.id(), line);
        int shared = 0;
        for (var line : b) {
            var previous = byId.get(line.id());
            if (previous == null) continue;
            int i = seed(line), j = seed(previous);
            assertEquals(previous.path()[j], line.path()[i] + 8, 5e-5);
            assertEquals(previous.path()[j + 1], line.path()[i + 1], 1e-5);
            assertEquals(previous.phase(), line.phase(), 0);
            shared++;
        }
        assertTrue("Shared world anchors after panning", shared > Math.max(a.length, b.length) * .6);
    }

    @Test public void streamlineCalculationHonoursWorkerCancellation() throws Exception {
        var data = cityAtLevel(16);
        Thread.currentThread().interrupt();
        try {
            NativeOutdoorWindMotion.streamlines(data.plan(), data.model(), data.walls(), data.trails());
            fail("Interrupted work must not publish partial streamlines");
        } catch (InterruptedException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static NativeOutdoorWindMotion.Trail[] compareLineField(NativeWindViewport.Plan plan,
            NativeOutdoorWindSolver.Field model, NativeWindWalls walls,
            NativeOutdoorWindField.Result previous) throws Exception {
        var trails = NativeOutdoorWindMotion.trace(plan, model, walls);
        assertTrue(trails.length <= NativeOutdoorWindMotion.MAX_TRAILS);
        var reference = NativeOutdoorWindMotion.streamlines(plan, model, walls, trails, previous);
        var direct = NativeOutdoorWindMotion.lineField(plan, model, walls, previous);
        assertEquals(reference.length, direct.length);
        var ids = new HashSet<Long>();
        int vertices = 0;
        for (int i = 0; i < direct.length; i++) {
            assertEquals(reference[i].id(), direct[i].id());
            assertEquals(reference[i].phase(), direct[i].phase(), 0);
            assertEquals(reference[i].density(), direct[i].density(), 0);
            assertArrayEquals(reference[i].path(), direct[i].path(), 0);
            assertTrue(ids.add(direct[i].id()));
            vertices += direct[i].path().length / STRIDE;
        }
        assertTrue(direct.length <= 1024);
        assertTrue(vertices <= 180_000);
        return direct;
    }

    @Test public void directLineFieldMatchesTheFullShortTracePipeline() throws Exception {
        for (int level : new int[]{16, 17}) {
            var field = cityAtLevel(level);
            var direct = compareLineField(field.plan(), field.model(), field.walls(), null);
            assertTrue(direct.length > 30);
        }
        var grid = grid();
        var buildings = List.of(footprint(grid, 3, 3, 12, 3, 12, 12, 3, 12),
            footprint(grid, 18, 60.51, 112, 60.51, 112, 60.55, 18, 60.55),
            footprint(grid, 18, 61.51, 112, 61.51, 112, 61.55, 18, 61.55));
        var walls = new NativeWindWalls(grid, buildings);
        var model = NativeOutdoorWindSolver.solve(NativeOutdoorWindSolver.raster(grid, buildings), 270, 34);
        var restricted = new NativeWindViewport.Plan(grid, true, false, 17, 72);
        var lines = compareLineField(restricted, model, walls, null);
        assertTrue(lines.length > 10);
        // A calm field can have many candidate anchors but no valid short
        // traces. It must not produce a long path or retain an old one.
        var previous = new NativeOutdoorWindField.Result(restricted, 270, model, walls,
            new NativeOutdoorWindMotion.Trail[0], null, lines);
        Arrays.fill(model.eastFaces(), 0);
        Arrays.fill(model.southFaces(), 0);
        assertEquals(0, compareLineField(restricted, model, walls, previous).length);
    }

    @Test public void directLineFieldReintegratesOldAnchorsAcrossDateLineAndNewWall() throws Exception {
        var grid = NativeOutdoorWindSolver.grid(179.99995, LAT, 660, 660, 132);
        var firstPlan = new NativeWindViewport.Plan(grid, true, false, 16, 120);
        var originalBuildings = List.of(footprint(grid, 3, 3, 12, 3, 12, 12, 3, 12));
        var firstWalls = new NativeWindWalls(grid, originalBuildings);
        var firstModel = NativeOutdoorWindSolver.solve(NativeOutdoorWindSolver.raster(grid, originalBuildings),
            270, 34);
        var before = compareLineField(firstPlan, firstModel, firstWalls, null);
        assertTrue(before.length > 15);
        // Translate the grid across the antimeridian. The replacement field
        // inserts a building over an accepted anchor in the common interior.
        var next = new NativeOutdoorWindSolver.Grid(NativeWindViewport.wrap(grid.lon() + 8*grid.dx()),
            grid.lat(), grid.cell(), grid.dx(), grid.dy(), grid.width(), grid.height());
        var nextPlan = new NativeWindViewport.Plan(next, true, false, 16, 120);
        var old = Arrays.stream(before).filter(t -> {
            int i = t.anchor();
            return t.path()[i] > 40 && t.path()[i] < 85 && t.path()[i+1] > 30 && t.path()[i+1] < 95;
        }).findFirst().orElseThrow();
        int anchor = old.anchor();
        double x = old.path()[anchor]-8, y = old.path()[anchor+1];
        var changedBuildings = List.of(originalBuildings.get(0),
            footprint(next, x-2, y-2, x+2, y-2, x+2, y+2, x-2, y+2));
        var walls = new NativeWindWalls(next, changedBuildings);
        var model = NativeOutdoorWindSolver.solve(NativeOutdoorWindSolver.raster(next, changedBuildings),
            270, 34);
        var previous = new NativeOutdoorWindField.Result(firstPlan, 270, firstModel, firstWalls,
            new NativeOutdoorWindMotion.Trail[0], null, before);
        var retained = compareLineField(nextPlan, model, walls, previous);
        var originals = new HashMap<Long, NativeOutdoorWindMotion.Trail>();
        for (var trail : before) originals.put(trail.id(), trail);
        int shared = 0;
        for (var trail : retained) {
            var prior = originals.get(trail.id());
            if (prior != null) {
                assertNotEquals("The new building should invalidate the obstructed anchor", old.id(), trail.id());
                int a = prior.anchor(), b = trail.anchor();
                assertEquals(prior.path()[a], trail.path()[b] + 8, 5e-5);
                assertEquals(prior.path()[a+1], trail.path()[b+1], 5e-5);
                shared++;
            }
            float[] path = trail.path();
            for (int i = 0; i < trail.last(); i += STRIDE) {
                assertTrue(walls.clear(path[i], path[i+1], path[i+STRIDE], path[i+STRIDE+1]));
                assertTrue(model.passableGridSegment(path[i], path[i+1], path[i+STRIDE], path[i+STRIDE+1]));
            }
        }
        assertTrue("Retained the unobstructed world anchors", shared > 10);
    }

    @Test public void cancelledFirstTraceKeepsTheNewVolumeButNotOldStreetPaths() throws Exception {
        var g = grid();
        var plan = new NativeWindViewport.Plan(g, true, false, 16);
        var blocks = List.of(footprint(g, 30, 30, 40, 30, 40, 40, 30, 40));
        var field = new NativeOutdoorWindField();
        var paths = NativeOutdoorWindField.Paths.PARTICLES;
        var selection = new java.util.ArrayList<NativeOutdoorWindSolver.Footprint>();
        var old = field.build(plan, 270, selection, paths);
        selection.addAll(blocks);
        try {
            field.build(plan, 270, selection, paths, () -> {
                // The engine closes the height choice here. A subsequent tap cancels tracing.
                Thread.currentThread().interrupt();
                return 4;
            });
            fail("Cancelled trace returned a result");
        } catch (InterruptedException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        var ready = field.solved();
        assertNotSame(old.volume(), ready.volume());
        assertNotSame(old.walls(), ready.index());
        var street = field.build(plan, 270, blocks, paths, 0);
        assertSame(ready.volume(), street.volume());
        assertSame(ready.index(), street.walls());
        assertNotSame(old.trails(), street.trails());
        assertTrue(street.local());
        assertSame(ready.volume(), field.build(plan, 270, blocks, paths, 5).volume());
        assertSame(street, field.build(plan, 270, blocks, paths, 0));
    }

    @Test public void heightToggleReusesOnlyTheCurrentVolumeAndRequestedPaths() throws Exception {
        var g = grid();
        var plan = new NativeWindViewport.Plan(g, true, false, 17);
        var buildings = List.of(footprint(g, 45, 60, 50, 60, 50, 72, 45, 72));
        var field = new NativeOutdoorWindField();
        var paths = NativeOutdoorWindField.Paths.PARTICLES;
        var street = field.build(plan, 270, buildings, paths, 0);
        var first = field.build(plan, 270, buildings, paths, 2);
        var second = field.build(plan, 270, buildings, paths, 3);
        assertSame(street, field.build(plan, 270, buildings, paths, 0));
        assertSame(first, field.build(plan, 270, buildings, paths, 2));
        assertSame(second, field.build(plan, 270, buildings, paths, 3));
        var both = field.build(plan, 270, buildings, NativeOutdoorWindField.Paths.STREAMLINES, 2);
        assertSame(first.trails(), both.trails());
        assertTrue(both.lines().length > 0);
        var another = field.build(new NativeWindViewport.Plan(g, true, false, 18), 270, buildings, paths, 3);
        assertSame(second.volume(), another.volume());
        assertNotSame(second.trails(), another.trails());
        var fresh = field.build(plan, 90, buildings, paths, 2);
        assertNotSame(first.volume(), fresh.volume());
        assertSame(fresh.volume(), field.build(plan, 90, buildings, paths, 3).volume());
        assertSame(fresh.volume(), field.build(plan, 90, buildings, paths, 0).volume());
    }

    @Test public void directionAndEconomyInvalidateOnlyTheSolvedVelocities() throws Exception {
        var g = grid();
        var plan = new NativeWindViewport.Plan(g, true, false, 16);
        var field = new NativeOutdoorWindField();
        var paths = NativeOutdoorWindField.Paths.PARTICLES;
        var first = field.build(plan, 270, List.of(), paths);
        var turned = field.build(plan, 90, List.of(), paths);
        var reduced = field.build(new NativeWindViewport.Plan(g, true, true, 16), 90, List.of(), paths);
        assertNotSame(first.volume(), turned.volume());
        assertNotSame(turned.volume(), reduced.volume());
        assertSame(first.walls(), turned.walls());
        assertSame(turned.walls(), reduced.walls());
    }

    @Test public void directLineFieldHonoursWorkerCancellation() throws Exception {
        var grid = grid();
        var buildings = List.of(footprint(grid, 30, 30, 40, 30, 40, 40, 30, 40));
        var model = NativeOutdoorWindSolver.solve(NativeOutdoorWindSolver.raster(grid, buildings), 270, 34);
        var walls = new NativeWindWalls(grid, buildings);
        Thread.currentThread().interrupt();
        try {
            NativeOutdoorWindMotion.lineField(new NativeWindViewport.Plan(grid, true, false, 17),
                model, walls, null);
            fail("An interrupted field must not return a partial result");
        } catch (InterruptedException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void directLineFieldPreservesTheScanOrderCapEvenWithHighLatitudeMercatorStretch()
            throws Exception {
        // A deliberately oversized domain makes the actual Mercator lattice
        // exceed its estimated quota. The direct path must use the same first
        // 4200 eligible short seeds before sorting long-line priorities.
        var grid = NativeOutdoorWindSolver.grid(0, 83, 1_000_000, 1_000_000, 132);
        var plan = new NativeWindViewport.Plan(grid, true, false, 8);
        var buildings = List.of(footprint(grid, 31, 31, 34, 31, 34, 34, 31, 34));
        var model = NativeOutdoorWindSolver.solve(NativeOutdoorWindSolver.raster(grid, buildings),
            270, 34);
        var walls = new NativeWindWalls(grid, buildings);
        assertEquals(NativeOutdoorWindMotion.MAX_TRAILS,
            NativeOutdoorWindMotion.trace(plan, model, walls).length);
        assertTrue(compareLineField(plan, model, walls, null).length > 10);
    }
}
