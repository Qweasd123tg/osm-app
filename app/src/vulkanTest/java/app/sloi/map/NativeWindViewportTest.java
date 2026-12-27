package app.sloi.map;

import org.junit.Test;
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

    @Test(expected=IllegalArgumentException.class)
    public void singularFrameCannotGenerateOffscreenInfinity() {
        new NativeWindViewport(LON, LAT, 16, 0, 0, 360, 720, LON,LAT,LON,LAT,LON,LAT,LON,LAT);
    }
}
