package app.sloi.map;

import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.Test;
import org.maplibre.geojson.Point;

import java.util.List;

import static app.sloi.map.NativeOutdoorWindField.Paths.BOTH;
import static app.sloi.map.NativeOutdoorWindMotion.STRIDE;
import static app.sloi.map.NativeOutdoorWindSolver.LEVEL_COUNT;
import static org.junit.Assert.*;

@RunWith(Parameterized.class)
public final class NativeWindAltitudeTest {
    private static final double FROM = 270;
    private static final double EPS = 2e-5;
    private static final NativeOutdoorWindSolver.Grid GRID =
        NativeOutdoorWindSolver.grid(30.32, 59.934, 600, 600, 120);
    private static final NativeWindViewport.Plan PLAN = new NativeWindViewport.Plan(GRID, true, false, 16);

    // A 24 m apartment block, a raised link between buildings, and an 85 m tower.
    // The domain, building widths, and cell size are in the range of an urban district.
    private static final Box APARTMENTS = new Box(27, 44, 41, 76, 0, 24);
    private static final Box BRIDGE = new Box(56, 24, 67, 42, 7.5, 24);
    private static final Box TOWER = new Box(82, 80, 96, 104, 0, 85);
    private static final List<Box> BOXES = List.of(APARTMENTS, BRIDGE, TOWER);
    private static final List<NativeOutdoorWindSolver.Footprint> BUILDINGS =
        BOXES.stream().map(Box::footprint).toList();

    @Parameterized.Parameter public NativeOutdoorWindField.Model model;
    @Parameterized.Parameter(1) public NativeOutdoorWindField.Result[] slices;
    @Parameterized.Parameter(2) public NativeOutdoorWindField.Result returned;

    @Parameterized.Parameters(name="{0}")
    public static List<Object[]> solveDistrictAndSwitchHeights() throws Exception {
        var runs = new java.util.ArrayList<Object[]>();
        for (var model : NativeOutdoorWindField.Model.values()) {
            var builder = new NativeOutdoorWindField(model);
            var slices = new NativeOutdoorWindField.Result[LEVEL_COUNT];
            for (int i = 0; i < LEVEL_COUNT; i++) slices[i] = builder.build(PLAN, FROM, BUILDINGS, BOTH, i);
            runs.add(new Object[]{model, slices, builder.build(PLAN, FROM, BUILDINGS, BOTH, 0)});
        }
        return runs;
    }

    @Test public void everySelectedHeightAndReturnShareTheSameSolvedVolume() {
        var volume = slices[0].volume();
        assertEquals(model == NativeOutdoorWindField.Model.CLASSIC, volume.classic());
        assertEquals(LEVEL_COUNT, volume.eastLevels().length);
        assertEquals(LEVEL_COUNT, volume.southLevels().length);
        for (int i = 0; i < LEVEL_COUNT; i++) {
            assertEquals(i, slices[i].level());
            assertSame("switching height " + i, volume, slices[i].volume());
        }
        assertEquals(0, returned.level());
        assertSame(volume, returned.volume());
        assertSample(lookup(slices[0], 72.5, 62.5), lookup(returned, 72.5, 62.5));
    }

    @Test public void pointInspectionUsesTheActiveLayerButProfileStaysPhysical() {
        // Street-level blockage, free flow under a high arch, and obstruction at elevation.
        assertTrue(lookup(slices[0], 34.5, 60.5).blocked());
        assertFalse(lookup(slices[5], 34.5, 60.5).blocked());
        assertFalse(lookup(slices[0], 61.5, 33.5).blocked());
        assertTrue(lookup(slices[2], 61.5, 33.5).blocked());
        assertFalse(lookup(slices[5], 61.5, 33.5).blocked());
        assertTrue(lookup(slices[5], 89.5, 92.5).blocked());
        assertFalse(lookup(slices[7], 89.5, 92.5).blocked());

        var forecast = new NativeOutdoorWindField.Reading(5, FROM, 7);
        assertEquals(5, forecast.atLevel(2, 1), EPS); // 10 m incident wind.
        // Include sheltered cells, an accelerated corner, open air and all building interiors.
        double[][] probes = {{10.5, 10.5}, {43.5, 60.5}, {27.5, 42.5}, {72.25, 62.75},
            {34.5, 60.5}, {61.5, 33.5}, {89.5, 92.5}};
        for (double[] xy : probes) {
            var p = point(xy[0], xy[1]);
            var profile = slices[0].column(p.longitude(), p.latitude());
            assertNotNull(profile);
            assertEquals(LEVEL_COUNT, profile.length);
            for (int i = 0; i < LEVEL_COUNT; i++) {
                var slice = slices[i];
                var active = slice.sample(p.longitude(), p.latitude());
                var column = slice.column(p.longitude(), p.latitude());
                var actual = slice.volume().sample(p.longitude(), p.latitude(), i);
                assertNotNull(column);
                assertEquals(LEVEL_COUNT, column.length);
                for (int j = 0; j < LEVEL_COUNT; j++) assertSample(profile[j], column[j]);

                assertSample(actual, profile[i]);
                assertNotNull(active);
                assertEquals(actual.blocked(), active.blocked());
                double ambient = NativeOutdoorWindSolver.ambientRatio(i);
                assertEquals(actual.east() / ambient, active.east(), EPS);
                assertEquals(actual.south() / ambient, active.south(), EPS);
                assertEquals(actual.ratio() / ambient, active.ratio(), EPS);
                assertEquals(forecast.atPedestrianHeight(actual.ratio()),
                    forecast.atLevel(i, active.ratio()), EPS);
                assertSample(active, slice.model().sample(p.longitude(), p.latitude()));

                var velocity = new NativeOutdoorWindSolver.Velocity();
                boolean moves = slice.model().velocityAt(xy[0], xy[1], velocity);
                assertEquals(!active.blocked(), moves);
                if (moves) {
                    assertEquals(active.east(), velocity.east, EPS);
                    assertEquals(active.south(), velocity.south, EPS);
                    assertEquals(active.ratio(), velocity.ratio, EPS);
                }
            }
        }
    }

    @Test public void scalarColoursEncodeSpeedRelativeToOpenWindAtSelectedHeight() {
        for (var slice : slices) {
            var colours = slice.ratios();
            assertNotNull(colours);
            assertEquals(GRID.width() * GRID.height(), colours.length);
            for (int y = 1; y < GRID.height() - 1; y++) {
                for (int x = 1; x < GRID.width() - 1; x++) {
                    var physical = slice.volume().sampleGrid(x + .5, y + .5, slice.level());
                    boolean solid = false;
                    for (var box : BOXES) solid |= box.solid(slice.level()) && box.inside(x + .5, y + .5);
                    int actual = Byte.toUnsignedInt(colours[y * GRID.width() + x]);
                    if (model == NativeOutdoorWindField.Model.CLASSIC
                            && (x == GRID.width() - 2 || y == GRID.height() - 2)) {
                        assertNull(physical);
                        assertEquals("No tint outside classic interpolation bounds", 0, actual);
                    } else if (solid || physical.blocked()) {
                        if (actual != 0) fail("Solid cell coloured at height " + slice.level() + ", " + x + "," + y);
                    } else {
                        double relative = physical.ratio() / NativeOutdoorWindSolver.ambientRatio(slice.level());
                        int expected = 1 + Math.min(254, (int) Math.round(127 * relative));
                        // Float face normalization and interpolation can straddle a colour-bin boundary.
                        if (actual == 0 || Math.abs(actual - expected) > 1)
                            fail("Inconsistent scalar coefficient at height " + slice.level() + ", " + x + "," + y);
                    }
                }
            }
        }
    }

    @Test public void trajectoriesRespectTheRoofBridgeAndTowerAtEveryHeight() {
        for (var slice : slices) {
            assertPaths(slice, slice.trails());
            assertPaths(slice, slice.lines());
            for (var box : BOXES) {
                // An independent segment test ensures both rendered path families
                // actually visit the opened footprint, rather than just avoiding walls.
                if (!box.solid(slice.level())) {
                    assertTrue("Particle coverage over " + box + " at " + slice.level(), crosses(slice.trails(), box));
                    assertTrue("Streamline coverage over " + box + " at " + slice.level(), crosses(slice.lines(), box));
                }
            }
        }
    }

    @Test public void pointFocusedPathEntersExactlyTheAccessibleFloors() {
        for (var slice : slices) {
            for (var box : BOXES) {
                double x = Math.floor((box.left + box.right) / 2) + .5;
                double y = Math.floor((box.top + box.bottom) / 2) + .5;
                var p = point(x, y);
                var trail = NativeOutdoorWindMotion.through(slice, p.longitude(), p.latitude());
                if (box.solid(slice.level())) {
                    assertNull("Focused path starts in a solid at level " + slice.level(), trail);
                } else {
                    assertNotNull("No focused path in open air at level " + slice.level(), trail);
                    assertPaths(slice, new NativeOutdoorWindMotion.Trail[]{trail});
                    int seed = trail.anchor();
                    assertEquals(x, trail.path()[seed], EPS);
                    assertEquals(y, trail.path()[seed + 1], EPS);
                    assertEquals(lookup(slice, x, y).ratio(), trail.path()[seed + 3], EPS);
                    assertTrue("Wind from west must advance east",
                        trail.path()[trail.last()] > trail.path()[0]);
                }
            }
        }
    }

    private static void assertPaths(NativeOutdoorWindField.Result slice, NativeOutdoorWindMotion.Trail[] paths) {
        assertTrue("No trajectories at height " + slice.level(), paths.length > 0);
        for (var trail : paths) {
            float[] p = trail.path();
            for (int i = 0; i < trail.last(); i += STRIDE) {
                if (!(p[i + STRIDE + 2] > p[i + 2])) fail("Nonmonotonic trajectory time");
                for (var box : BOXES) {
                    if (box.solid(slice.level()) && box.intersects(p, i))
                        fail("Trajectory intersects " + box + " at height " + slice.level());
                }
            }
            int anchor = trail.anchor();
            var physical = slice.volume().sampleGrid(p[anchor], p[anchor + 1], slice.level());
            assertNotNull(physical);
            assertFalse("Path starts in a solid raster cell", physical.blocked());
            assertEquals("Trajectory coefficient at height " + slice.level(),
                physical.ratio() / NativeOutdoorWindSolver.ambientRatio(slice.level()), p[anchor + 3], 1e-4);
        }
    }

    private static boolean crosses(NativeOutdoorWindMotion.Trail[] paths, Box box) {
        for (var trail : paths) {
            for (int i = 0; i < trail.last(); i += STRIDE) {
                if (box.intersects(trail.path(), i)) return true;
            }
        }
        return false;
    }

    private static void assertSample(NativeOutdoorWindSolver.Sample expected, NativeOutdoorWindSolver.Sample actual) {
        assertNotNull(actual);
        assertNotNull(expected);
        assertEquals(expected.blocked(), actual.blocked());
        assertEquals(expected.east(), actual.east(), EPS);
        assertEquals(expected.south(), actual.south(), EPS);
        assertEquals(expected.ratio(), actual.ratio(), EPS);
    }

    private static NativeOutdoorWindSolver.Sample lookup(NativeOutdoorWindField.Result slice, double x, double y) {
        var p = point(x, y);
        return slice.sample(p.longitude(), p.latitude());
    }

    private static Point point(double x, double y) {
        return Point.fromLngLat(GRID.lon() + (x - GRID.width() / 2.) * GRID.dx(),
            GRID.lat() - (y - GRID.height() / 2.) * GRID.dy());
    }

    private record Box(double left, double top, double right, double bottom, double base, double roof) {
        NativeOutdoorWindSolver.Footprint footprint() {
            return new NativeOutdoorWindSolver.Footprint(List.of(List.of(point(left, top), point(right, top),
                point(right, bottom), point(left, bottom), point(left, top))), roof, base);
        }

        boolean solid(int level) {
            double height = NativeOutdoorWindSolver.height(level);
            return height >= base && height < roof;
        }

        boolean inside(double x, double y) {
            return x > left && x < right && y > top && y < bottom;
        }

        // Independent analytic slab intersection. A tiny inset permits coordinate
        // conversion and floating-point contact with a facade (0.5 mm at 5 m/cell).
        boolean intersects(float[] p, int i) {
            double x = p[i], y = p[i + 1];
            double dx = p[i + STRIDE] - x, dy = p[i + STRIDE + 1] - y;
            double x0 = left + 1e-4, x1 = right - 1e-4;
            double y0 = top + 1e-4, y1 = bottom - 1e-4;
            double enter = 0, leave = 1;
            if (dx == 0) {
                if (x < x0 || x > x1) return false;
            } else {
                double a = (x0 - x) / dx, b = (x1 - x) / dx;
                enter = Math.max(enter, Math.min(a, b));
                leave = Math.min(leave, Math.max(a, b));
            }
            if (dy == 0) {
                if (y < y0 || y > y1) return false;
            } else {
                double a = (y0 - y) / dy, b = (y1 - y) / dy;
                enter = Math.max(enter, Math.min(a, b));
                leave = Math.min(leave, Math.max(a, b));
            }
            return enter <= leave;
        }
    }
}
