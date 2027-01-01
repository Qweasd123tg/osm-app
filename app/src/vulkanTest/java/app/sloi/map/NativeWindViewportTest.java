package app.sloi.map;

import org.junit.Test;
import org.maplibre.geojson.Point;

import java.util.List;

import static org.junit.Assert.*;

public final class NativeWindViewportTest {
    private static final double LON = 30.32, LAT = 59.87;
    private static final int W = 612, H = 1260;

    /** Pinhole projection inverse, independent from the production four-corner fit. */
    private static double[] point(double lon, double lat, double zoom, double tilt,
                                  double bearing, int x, int y, double dpi) {
        double dy = (y - .5 * H) / dpi;
        double dx = (x - .5 * W) / dpi;
        double t = Math.toRadians(tilt), b = Math.toRadians(bearing);
        double depth = 1 / (1 + dy * Math.tan(t) / (H * 1.5 / dpi));
        dy = dy * depth / Math.cos(t);
        dx = dx * depth;
        double world = 512 * Math.pow(2, zoom);
        double u = dx * Math.cos(b) - dy * Math.sin(b);
        double v = dx * Math.sin(b) + dy * Math.cos(b);
        return new double[]{NativeWindViewport.wrap(lon + u / world * 360),
            NativeWindViewport.latitude(NativeWindViewport.mercator(lat) + v / world)};
    }

    private static NativeWindViewport view(double lon, double lat, double zoom,
                                           double tilt, double bearing, double dpi) {
        double[] corners = new double[8];
        for (int i = 0; i < 4; i++) {
            var p = point(lon, lat, zoom, tilt, bearing, i == 1 || i == 2 ? W : 0, i < 2 ? 0 : H, dpi);
            corners[2*i] = p[0];
            corners[2*i+1] = p[1];
        }
        return new NativeWindViewport(lon, lat, zoom, tilt, bearing, W, H, corners);
    }

    @Test public void groundReprojectsAtHighPitchRotationAndDateLine() {
        for (double lon : new double[]{LON, 179.99995, -179.99995}) {
            for (int bearing : new int[]{0, 38, 90, 182, 252, 359}) {
                for (int tilt : new int[]{0, 35, 60}) {
                    var camera = view(lon, LAT, 16.7, tilt, bearing, 1.5);
                    var g = camera.plan(false).grid();
                    var transform = camera.projection(g);
                    for (int x = 0; x <= W; x += W/4) for (int y = 0; y <= H; y += H/4) {
                        var p = point(lon, LAT, 16.7, tilt, bearing, x, y, 1.5);
                        double i = g.x(p[0]), j = g.y(p[1]);
                        assertEquals(x, transform.x(i, j), .35);
                        assertEquals(y, transform.y(i, j), .35);
                        assertTrue(transform.depth(i, j) > 0);
                    }
                }
            }
        }
    }

    @Test public void densityDoesNotChangeDetailThresholdOrParticleScale() {
        for (double zoom : new double[]{12, 14.5, 15, 17, 19}) {
            var one = view(LON, LAT, zoom, 0, 0, 1).plan(false);
            var three = view(LON, LAT, zoom, 0, 0, 3).plan(false);
            assertEquals(one.detail(), three.detail());
            assertEquals(zoom >= 17, one.detail());
            assertEquals(one.units() * one.grid().cell(), three.units() * three.grid().cell(), .001);
        }
    }

    @Test public void solveStaysOnWorldCellsAcrossSmallPansAndRespectsMemoryBound() {
        for (boolean eco : new boolean[]{true, false}) for (double zoom : new double[]{12, 15, 16.5, 18, 19}) {
            var first = view(LON, LAT, zoom, 25, 10, 1.5).plan(eco);
            var g = first.grid();
            int max = eco ? 132 : 192;
            assertTrue(g.width() <= max && g.height() <= max);
            var other = view(LON + 12.5 * g.dx(), LAT - 9.25 * g.dy(), zoom, 25, 10, 1.5).plan(eco);
            var h = other.grid();
            assertEquals(g.cell(), h.cell(), 1e-7);
            double dx = g.x(h.lon()) - g.width() * .5, dy = g.y(h.lat()) - g.height() * .5;
            assertEquals(0, dx - 8*Math.rint(dx/8), 1e-6);
            assertEquals(0, dy - 8*Math.rint(dy/8), 1e-6);
        }
    }

    @Test public void zoomRoundingAndShortPansKeepOnePhysicalVolume() {
        for (double lon : new double[] { LON, 179.99995, -179.99995 }) {
            for (boolean eco : new boolean[] {false, true}) {
                var base = view(lon, LAT, 16.48, 0, 0, 1.5).plan(eco);
                double dx = 11 / (NativeWindViewport.METRES * Math.cos(Math.toRadians(LAT)));
                double dy = 11 / NativeWindViewport.METRES;
                var moved = view(NativeWindViewport.wrap(lon + dx), LAT + dy, 16.50, 47, 68, 1.5);
                assertSame(base, moved.plan(eco, base));
                assertEquals(base.grid(), view(lon, LAT, 16.48, 60, 179, 1.5).plan(eco).grid());
                assertNotEquals(base, moved.plan(!eco, base));
                assertNotEquals(base, view(lon+.025, LAT, 16.5, 0, 0, 1.5).plan(eco, base));
                assertNotEquals(base, view(lon, LAT, 18.5, 0, 0, 1.5).plan(eco, base));
                assertFalse(view(lon, LAT, 12, 0, 0, 1.5).plan(eco, base).detail());
            }
        }
    }

    @Test public void atStreetCloseUpWeSeedTheVisibleAreaButKeepTheUpstreamBlocks() {
        var v = view(LON, LAT, 20, 0, 0, 1.5);
        var p = v.plan(false);
        assertTrue(p.seedWidth() < p.grid().width());
        assertTrue(p.seedHeight() < p.grid().height());
        assertTrue(p.seedHeight()*p.grid().cell() > H/1.5 * v.metresPerDp);
        assertTrue(p.grid().height()*p.grid().cell() >= 130 + H/1.5 * v.metresPerDp);
        var next = view(LON + 40 * p.grid().dx(), LAT, 20, 0, 0, 1.5).plan(false, p);
        assertNotEquals(p, next);
        assertEquals(p.level(), next.level());
    }

    @Test public void oneStreetGridSurvivesZoomInEitherDirectionAndOnlySpacingChanges() {
        for (boolean eco : new boolean[]{false, true}) {
            for (double lon : new double[]{LON, 179.99995, -179.99995}) {
                var initial = view(lon, LAT, 16.48, 0, 0, 1.5).plan(eco);
                assertTrue(initial.detail());
                assertEquals(480, initial.grid().width() * initial.grid().cell(), 0);
                var previous = initial;
                for (int step = 0; step <= 200; step++) {
                    double z = 16.48 + (100-Math.abs(100-step)) * .05;
                    var camera = view(lon, LAT, z, step%2 == 0 ? 0 : 60, 37*step%360, 1.5);
                    var next = camera.plan(eco, previous);
                    assertSame(initial.grid(), next.grid());
                    assertEquals(camera.plan(eco).grid(), next.grid());
                    assertTrue(Math.abs(next.level()-z) <= 1);
                    assertTrue(next.seedHeight()*next.grid().cell() > H/1.5 * camera.metresPerDp);
                    previous = next;
                }
            }
        }
    }

    @Test public void smallPinchKeepsPathsAndNarrowPassageEvenAcrossOldGridBoundaries() throws Exception {
        var base = view(LON, LAT, 16.48, 0, 0, 1.5).plan(false);
        var buildings = List.of(block(1, 13), block(16, 28));
        var field = new NativeOutdoorWindField();
        var original = field.build(base, 270, buildings);
        assertTrue(original.local());
        assertTrue(original.lines().length > 0 && original.trails().length > 0);
        assertTrue(airCells(NativeOutdoorWindSolver.raster(base.grid(), buildings)) > 0);
        for (double zoom : new double[]{16.5, 16.75, 16.9, 16.52, 16.4}) {
            var moved = view(LON, LAT, zoom, 32, 80, 1.5).plan(false, base);
            assertSame(base, moved);
            assertSame(original, field.build(moved, 270, buildings));
        }
        var close = view(LON, LAT, 19, 0, 0, 1.5).plan(false, base);
        var denser = field.build(close, 270, buildings);
        assertSame(original.volume(), denser.volume());
        assertSame(original.ratios(), denser.ratios());
        assertNotSame(original.trails(), denser.trails());
    }

    @Test public void overviewKeepsTheSamePathsThroughSmallZoomsAndWrappedPans() throws Exception {
        for (boolean eco : new boolean[]{true, false}) {
            var field = new NativeOutdoorWindField();
            for (double lon : new double[]{LON, 179.99995, -179.99995}) {
                var base = view(lon, LAT, 14.48, 0, 0, 1.5).plan(eco);
                assertFalse(base.detail());
                var result = field.build(base, 270, List.of());
                assertTrue(result.trails().length > 0);
                for (double zoom : new double[]{14.5, 14.75, 14.9, 14.51, 14.35}) {
                    var camera = view(NativeWindViewport.wrap(lon+.0003), LAT-.00015, zoom, 0, 0, 1.5);
                    var next = camera.plan(eco, base);
                    assertSame(base, next);
                    assertSame(result, field.build(next, 270, List.of()));
                    assertTrue(result.covers(camera.west, camera.north));
                    assertTrue(result.covers(camera.east, camera.south));
                }
                assertNotEquals(base, view(lon+.2, LAT, 14.5, 0, 0, 1.5).plan(eco, base));
            }
        }
    }

    @Test public void pinchingAwayFromCentreKeepsTheSameLatticeAndGroundPoint() {
        for (double zoom : new double[]{14.48, 16.48}) for (double lon : new double[]{LON, 179.99995}) {
            var initial = view(lon, LAT, zoom, 30, 22, 1.5);
            var plan = initial.plan(false);
            for (int x : new int[]{W/4, W*3/4}) for (int y : new int[]{H/4, H*3/4}) {
                // Keep the same map feature between the fingers. The camera target
                // changes longitude and latitude even though this is just a zoom.
                var under = point(lon, LAT, zoom, 30, 22, x, y, 1.5);
                var center = NativePairGesture.Mercator.project(lon, LAT);
                var anchor = NativePairGesture.Mercator.project(under[0], under[1]);
                var shifted = center.anchored(anchor.offsetFrom(center, 0, 0), anchor.offsetFrom(center, .27, 0));
                var after = view(shifted.x(), shifted.latitude(), zoom+.27, 30, 22, 1.5);
                assertSame(plan, after.plan(false, plan));
                var actual = point(after.lon, after.lat, after.zoom, 30, 22, x, y, 1.5);
                assertArrayEquals(under, actual, 1e-9);
            }
        }
    }

    @Test public void modeHasHysteresisAndReturnActionAlwaysReachesStreet() {
        for (double dpi : new double[]{1, 1.5, 3}) {
            var overview = view(LON, LAT, 14, 0, 0, dpi).plan(false);
            double goal = NativeWindViewport.focusScale(W/dpi, H/dpi);
            double focusZoom = 14 + Math.log(view(LON, LAT, 14, 0, 0, dpi).metresPerDp*100/goal)/Math.log(2);
            var street = view(LON, LAT, focusZoom, 60, 75, dpi).plan(false, overview);
            assertTrue(street.detail());
            var edge = view(LON, LAT, focusZoom - Math.log(430./328)/Math.log(2), 35, 42, dpi);
            assertTrue(edge.plan(false, street).detail());
            assertFalse(edge.plan(false, overview).detail());
            assertFalse(view(LON, LAT, 14, 0, 0, dpi).plan(false, street).detail());
        }
    }

    private static NativeOutdoorWindSolver.Footprint block(double left, double right) {
        return new NativeOutdoorWindSolver.Footprint(
            List.of(List.of(offset(left, -20), offset(right, -20), offset(right, 22),
                offset(left, 22), offset(left, -20))), 24, 0);
    }

    private static Point offset(double x, double y) {
        return Point.fromLngLat(LON + x / (NativeWindViewport.METRES * Math.cos(Math.toRadians(LAT))),
            LAT - y / NativeWindViewport.METRES);
    }

    private static int airCells(NativeOutdoorWindSolver.Scene scene) {
        int clear = 0;
        var g = scene.grid();
        for (int m = 0; m < 30; m++) {
            Point p = offset(13.05 + .1*m, 0);
            int x = (int)g.x(p.longitude());
            int y = (int)g.y(p.latitude());
            if ((scene.solid()[y*g.width()+x] & 1) == 0) clear++;
        }
        return clear;
    }

    @Test public void closeZoomRetainsMoreSeedsUnderPitchWithoutChangingResolution() {
        for (boolean eco : new boolean[]{false, true}) for (double z : new double[]{18.5, 19, 20, 22}) {
            var flat = view(LON, LAT, z, 0, 0, 1.5).plan(eco);
            for (int bearing : new int[]{0,45,90,135,180,225,270,315}) {
                var pitched = view(LON, LAT, z, 60, bearing, 1.5);
                assertEquals(flat, pitched.plan(eco));
                var g = flat.grid();
                int seedCount = 0;
                int points = 0;
                for (int y = 2; y < H; y += 12) for (int x = 2; x < W; x += 12) {
                    var p = point(LON, LAT, z, 60, bearing, x, y, 1.5);
                    double dx = Math.abs(g.x(p[0])-g.width()*.5);
                    double dy = Math.abs(g.y(p[1])-g.height()*.5);
                    if (dx < flat.seedWidth()*.5 && dy < flat.seedHeight()*.5) seedCount++;
                    points++;
                }
                // The horizon may exceed the model domain. At these zooms
                // the central neighbourhood must still have seeds over most
                // of the screen even with the smaller economy budget.
                assertTrue("Seed coverage at zoom " + z + " bearing " + bearing,
                    seedCount >= .82*points);
            }
        }
    }

    @Test public void pitchedReturnAnchorStaysInTheDistrictAndAboveTheProfile() {
        for (int pitch : new int[]{0, 30, 45, 60}) for (int bearing : new int[]{0, 45, 150}) {
            int bottom = (int)(H*.56);
            double factor = NativeWindViewport.focusFraction(W, H, 0, bottom, pitch, 42);
            int y = (int)Math.round((H-bottom*factor)*.5);
            assertTrue(y >= 42 && y <= H-bottom-42);
            if (pitch == 0) assertEquals(1, factor, 0);
            double[] p = point(LON, LAT, 16.5, pitch, bearing, W/2, y, 1.5);
            var plan = view(LON, LAT, 16.5, pitch, bearing, 1.5).plan(false);
            var g = plan.grid();
            assertTrue(g.x(p[0]) > 6 && g.x(p[0]) < g.width()-6);
            assertTrue(g.y(p[1]) > 6 && g.y(p[1]) < g.height()-6);
        }
    }

    @Test(expected=IllegalArgumentException.class)
    public void singularFrameCannotGenerateOffscreenInfinity() {
        new NativeWindViewport(LON, LAT, 16, 0, 0, 360, 720, LON,LAT,LON,LAT,LON,LAT,LON,LAT);
    }
}
