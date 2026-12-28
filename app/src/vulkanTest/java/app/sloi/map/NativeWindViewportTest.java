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
            assertEquals(zoom >= 15, one.detail());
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

    @Test public void zoomHistoryPreservesCanonicalGridResolutionInEitherDirection() {
        // Exercise both sides of every cell-size transition. The previous
        // lattice level is allowed to persist for stable line anchors, but
        // the numerical field must have the fresh plan's spatial resolution.
        for (boolean eco : new boolean[]{false, true}) {
            for (double longitude : new double[]{LON, 179.99995, -179.99995}) {
                for (boolean inward : new boolean[]{false, true}) {
                    NativeWindViewport.Plan previous = null;
                    for (int step = 0; step <= 160; step++) {
                        double z = 15 + (inward ? step : 160-step) * .04;
                        var camera = view(longitude, LAT, z, step%2 == 0 ? 0 : 60, 37*step%360, 1.5);
                        var fresh = camera.plan(eco);
                        var next = camera.plan(eco, previous);
                        assertEquals(fresh.grid(), next.grid());
                        assertEquals(fresh.seedWidth(), next.seedWidth());
                        assertEquals(fresh.seedHeight(), next.seedHeight());
                        assertTrue(next.grid().width() <= (eco ? 132 : 192));
                        assertTrue(next.grid().height() <= (eco ? 132 : 192));
                        previous = next;
                    }
                }
            }
        }
    }

    @Test public void zoomingIntoNarrowAlleyUsesTheNewFinerRaster() throws Exception {
        var coarse = view(LON, LAT, 16.48, 0, 0, 1.5).plan(false);
        var camera = view(LON, LAT, 16.75, 0, 0, 1.5);
        var finer = camera.plan(false, coarse);
        assertTrue(finer.grid().cell() < coarse.grid().cell());
        assertEquals(camera.plan(false).grid(), finer.grid());

        // Parallel facades separated by a 3 m pedestrian passage. The
        // exact walls leave it open, but the numerical cells can include
        // part of the walls and the wrong zoom used to retain those cells.
        var buildings = List.of(block(1, 13), block(16, 28));
        var oldRaster = NativeOutdoorWindSolver.raster(coarse.grid(), buildings);
        var newRaster = NativeOutdoorWindSolver.raster(finer.grid(), buildings);
        assertTrue(airCells(newRaster) > airCells(oldRaster) * 1.5);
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
