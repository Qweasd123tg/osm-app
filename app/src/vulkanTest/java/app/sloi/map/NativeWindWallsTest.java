package app.sloi.map;

import org.junit.Test;
import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public final class NativeWindWallsTest {
    private static NativeOutdoorWindSolver.Grid grid(int cells) {
        return NativeOutdoorWindSolver.grid(179.9999, 59.9, cells * 3, cells * 3, cells);
    }

    private static Point point(NativeOutdoorWindSolver.Grid g, double x, double y) {
        double lng = g.lon() + (x - g.width() / 2.0) * g.dx();
        lng -= 360 * Math.floor((lng + 180) / 360);
        return Point.fromLngLat(lng, g.lat() - (y - g.height() / 2.0) * g.dy());
    }

    private static List<Point> rectangle(NativeOutdoorWindSolver.Grid g,
                                         double x0, double y0, double x1, double y1) {
        return List.of(point(g, x0, y0), point(g, x1, y0), point(g, x1, y1),
            point(g, x0, y1), point(g, x0, y0));
    }

    private static NativeOutdoorWindSolver.Footprint building(NativeOutdoorWindSolver.Grid g,
                            double x0, double y0, double x1, double y1, double base, double top) {
        return new NativeOutdoorWindSolver.Footprint(List.of(rectangle(g, x0, y0, x1, y1)), top, base);
    }

    @Test public void wallThinnerThanOneCellStillBlocksExactSegment() throws Exception {
        var g = grid(60);
        var wall = new NativeOutdoorWindSolver.Footprint(List.of(List.of(
            point(g, 10.05, 5.0), point(g, 10.20, 5.0),
            point(g, 23.20, 21.0), point(g, 23.05, 21.0), point(g, 10.05, 5.0))), 20, 0);
        var walls = new NativeWindWalls(g, List.of(wall));
        double x = 10.125 + (10.4 - 5) * 13 / 16;
        assertTrue(walls.contains(x, 10.4));
        assertFalse(walls.contains(x - .2, 10.4));
        assertFalse(walls.contains(x + .2, 10.4));
        assertFalse(walls.clear(x - .2, 10.4, x + .2, 10.4));
        assertFalse(walls.clear(x + .2, 10.4, x - .2, 10.4));
        assertTrue(walls.clear(x - .3, 10.4, x - .2, 10.4));
    }

    @Test public void courtyardAndElevatedArchStayOpenAtPedestrianHeight() throws Exception {
        var g = grid(40);
        var courtyard = new NativeOutdoorWindSolver.Footprint(List.of(
            rectangle(g, 8, 8, 22, 22), rectangle(g, 11.3, 11.3, 18.6, 18.6)), 26, 0);
        var arch = building(g, 11.3, 11.3, 18.6, 18.6, 2.1, 6);
        var walls = new NativeWindWalls(g, List.of(courtyard, arch));
        assertTrue(walls.contains(10, 14));
        assertFalse(walls.contains(14, 14));
        assertTrue(walls.clear(12, 15, 18, 15));
        assertFalse(walls.clear(14, 14, 4, 14));
        assertFalse(walls.clear(11.3, 14, 14, 14));
        assertTrue(walls.occluded(14, 14, 0, 0));
        assertFalse(walls.occluded(24, 14, 0, 0));
    }

    @Test public void verticalAndPitchedCameraRaysUseHeightAndBase() throws Exception {
        var g = grid(40);
        var ordinary = building(g, 10, 10, 15, 15, 0, 12);
        var overhang = building(g, 23, 10, 26, 15, 8, 18);
        var walls = new NativeWindWalls(g, List.of(ordinary, overhang));
        assertTrue(walls.occluded(6, 12, .5, 0)); // enters wall at 8m above slice
        assertFalse(walls.occluded(6, 12, .25, 0)); // passes above roof
        assertFalse(walls.occluded(6, 12, -.5, 0)); // looks away
        assertTrue(walls.occluded(22, 12, .1, 0)); // enters overhang between base and top
        assertFalse(walls.occluded(22, 12, 2, 0)); // passes underneath overhang
        assertFalse(walls.contains(24, 12));
        assertTrue(walls.clear(20, 12, 28, 12));
        assertTrue(walls.occluded(24, 12, 0, 0)); // overhang roof in vertical camera view
    }

    @Test public void everyHeightReusesGeometryAndRetainsTheWholeProfile() throws Exception {
        var g = grid(40);
        var courtyard = new NativeOutdoorWindSolver.Footprint(List.of(
            rectangle(g, 8, 8, 22, 22), rectangle(g, 11.3, 11.3, 18.6, 18.6)), 27, 0);
        var arch = building(g, 11.3, 11.3, 18.6, 18.6, 10, 42);
        var tower = building(g, 30, 8, 35, 16, 81, 125);
        var geometry = List.of(courtyard, arch, tower);
        var walls = new NativeWindWalls(g, geometry);
        assertSame(walls, walls.slice(0));
        for (int level = 0; level < NativeOutdoorWindSolver.LEVEL_COUNT; level++) {
            var slice = walls.slice(level);
            double height = NativeOutdoorWindSolver.height(level);
            boolean archBlocked = height >= 10 && height < 42;
            assertEquals(archBlocked, slice.contains(14, 14));
            assertEquals(!archBlocked, slice.clear(12, 14, 18, 14));
            assertEquals(height < 42, slice.occluded(14, 14, 0, 0));
            assertEquals(height < 27, slice.contains(9, 14));
            assertEquals(height >= 81, slice.contains(32, 14));
            // The exact profile includes heights outside the selected slice,
            // including the courtyard's air under and above its raised arch.
            assertEquals(0b00011100, slice.occupiedLevels(14, 14));
            assertEquals(0b00001111, slice.occupiedLevels(9, 14));
            assertEquals(0b10000000, slice.occupiedLevels(32, 14));
            assertEquals(0, slice.occupiedLevels(-.01, 14));
            assertEquals(0, slice.occupiedLevels(25, 14));
            var direct = new NativeWindWalls(g, geometry, level);
            assertEquals(slice.contains(14, 14), direct.contains(14, 14));
            assertEquals(slice.clear(4, 14, 30, 14), direct.clear(4, 14, 30, 14));
            assertEquals(slice.occluded(24, 14, .5, 0), direct.occluded(24, 14, .5, 0));
            assertEquals(slice.occupiedLevels(32, 14), direct.occupiedLevels(32, 14));
            assertSame(slice, slice.slice(level));
            assertTrue(slice.slice(0).contains(9, 14));
        }
    }

    @Test public void elevatedThinWallAndPitchedRaysUseTheSelectedHeight() throws Exception {
        var g = grid(40);
        var walls = new NativeWindWalls(g, List.of(building(g, 10.1, 10, 10.2, 16, 5.25, 17)));
        assertTrue(walls.clear(10.05, 12, 10.25, 12));
        assertFalse(walls.slice(1).clear(10.05, 12, 10.25, 12));
        assertFalse(walls.slice(2).clear(10.05, 12, 10.25, 12));
        assertTrue(walls.slice(3).clear(10.05, 12, 10.25, 12));
        assertEquals(0b110, walls.slice(7).occupiedLevels(10.15, 12));
        assertTrue(walls.slice(1).occluded(9.1, 12, .2, 0));
        assertFalse(walls.slice(1).occluded(9.1, 12, .05, 0));
        assertFalse(walls.slice(3).occluded(10.15, 12, 0, 0));
    }

    @Test public void gridBoundaryAndPolygonCornerTouchesAreConservativelyBlocked() throws Exception {
        var g = grid(40);
        var walls = new NativeWindWalls(g, List.of(building(g, 10, 10, 16, 16, 0, 30)));
        assertTrue(walls.contains(10, 12));
        assertTrue(walls.contains(16, 16));
        assertFalse(walls.clear(8, 12, 10, 12));
        assertFalse(walls.clear(8, 10, 18, 10));
        assertFalse(walls.clear(8, 8, 10, 10));
        assertFalse(walls.clear(8, 12, 12, 8)); // just touches (10,10)
        assertFalse(walls.clear(10, 10, 10, 10));
        assertTrue(walls.clear(8, 9.999, 18, 9.999));
        assertTrue(walls.clear(8, 12, 9, 12));
    }

    @Test public void fullGridCoverageAndAntimeridianDoNotLosePolygons() throws Exception {
        var g = grid(60);
        var giant = building(g, -8, -10, 70, 70, 0, 30);
        var occupied = new NativeWindWalls(g, List.of(giant));
        assertTrue(occupied.contains(0.5, 0.5));
        assertTrue(occupied.contains(g.width() - .5, g.height() - .5));
        assertFalse(occupied.clear(-10, 23.7, 70, 23.7));
        assertTrue(occupied.clear(-10, -2, 70, -2));
        assertFalse(occupied.contains(-1, -1));

        var acrossDateLine = building(g, 26, 12, 46, 27, 0, 30);
        assertTrue(acrossDateLine.rings().get(0).get(0).longitude() > 179);
        assertTrue(acrossDateLine.rings().get(0).get(1).longitude() < -179);
        var walls = new NativeWindWalls(g, List.of(acrossDateLine));
        assertTrue(walls.contains(35, 20));
        assertFalse(walls.contains(25, 20));
        assertFalse(walls.clear(24, 14, 49, 14));
        assertTrue(walls.clear(24, 8, 49, 8));
    }

    private static boolean rectangleIntersects(double x0, double y0, double x1, double y1, double[] r) {
        double start = 0, stop = 1;
        double dx = x1 - x0, dy = y1 - y0;
        if (dx == 0) {
            if (x0 < r[0] || x0 > r[2]) return false;
        } else {
            double a = (r[0] - x0) / dx, b = (r[2] - x0) / dx;
            start = Math.max(start, Math.min(a, b));
            stop = Math.min(stop, Math.max(a, b));
        }
        if (dy == 0) {
            if (y0 < r[1] || y0 > r[3]) return false;
        } else {
            double a = (r[1] - y0) / dy, b = (r[3] - y0) / dy;
            start = Math.max(start, Math.min(a, b));
            stop = Math.min(stop, Math.max(a, b));
        }
        return start <= stop;
    }

    @Test public void denseRandomizedIndexMatchesIndependentAnalyticSegmentChecks() throws Exception {
        var g = grid(96);
        Random random = new Random(7259);
        var exact = new ArrayList<double[]>();
        var polies = new ArrayList<NativeOutdoorWindSolver.Footprint>();
        for (int i = 0; i < 180; i++) {
            double x = random.nextDouble() * 84 + 2, y = random.nextDouble() * 84 + 2;
            double x1 = x + .05 + random.nextDouble() * 5, y1 = y + .05 + random.nextDouble() * 5;
            exact.add(new double[]{x, y, x1, y1});
            polies.add(building(g, x, y, x1, y1, 0, 20));
        }
        var walls = new NativeWindWalls(g, polies);
        for (int i = 0; i < 10_000; i++) {
            double x = random.nextDouble() * 96, y = random.nextDouble() * 96;
            double x1 = x + (random.nextDouble() - .5) * 8, y1 = y + (random.nextDouble() - .5) * 8;
            boolean blocked = false, contained = false;
            for (double[] r : exact) {
                contained |= x >= r[0] && x <= r[2] && y >= r[1] && y <= r[3];
                blocked |= rectangleIntersects(x, y, x1, y1, r);
            }
            assertEquals("contains sample " + i, contained, walls.contains(x, y));
            assertEquals("segment sample " + i, !blocked, walls.clear(x, y, x1, y1));
        }
    }

    @Test public void constructionChecksCancellationEvenWithoutBuildings() throws Exception {
        Thread.currentThread().interrupt();
        try {
            new NativeWindWalls(grid(30), List.of());
            fail("Cancellation ignored");
        } catch (InterruptedException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
