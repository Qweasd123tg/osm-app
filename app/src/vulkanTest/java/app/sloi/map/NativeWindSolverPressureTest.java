package app.sloi.map;

import org.junit.Test;
import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public final class NativeWindSolverPressureTest {
    private static NativeOutdoorWindSolver.Grid grid(int cells) {
        return NativeOutdoorWindSolver.grid(179.9999, 59.9, cells * 3, cells * 3, cells);
    }

    private static Point point(NativeOutdoorWindSolver.Grid g, double x, double y) {
        double lon = g.lon() + (x - g.width() / 2.0) * g.dx();
        lon -= 360 * Math.floor((lon + 180) / 360);
        return Point.fromLngLat(lon, g.lat() - (y - g.height() / 2.0) * g.dy());
    }

    private static NativeOutdoorWindSolver.Footprint box(NativeOutdoorWindSolver.Grid g,
                                                        int x, int y, int w, int h, double height) {
        return new NativeOutdoorWindSolver.Footprint(List.of(List.of(
            point(g, x, y), point(g, x + w, y), point(g, x + w, y + h),
            point(g, x, y + h), point(g, x, y))), height, 0);
    }

    private static NativeOutdoorWindSolver.Field solve(NativeOutdoorWindSolver.Grid g, double from,
                                                        NativeOutdoorWindSolver.Footprint... buildings)
            throws InterruptedException {
        return NativeOutdoorWindSolver.solve(NativeOutdoorWindSolver.raster(g, List.of(buildings)), from, 28);
    }

    @Test public void crossingADiagonalDoesNotSwitchTheWakeToAnotherSideOfTheTower() throws Exception {
        var g = NativeOutdoorWindSolver.grid(30, 60, 380, 380, 152);
        var scene = NativeOutdoorWindSolver.raster(g, List.of(box(g, 58, 70, 14, 16, 100)));
        var a = NativeOutdoorWindSolver.solve(scene, 224.99, 34);
        var b = NativeOutdoorWindSolver.solve(scene, 225.01, 34);
        double peak = 0;
        for (int y = 12; y < g.height() - 12; y++) {
            for (int x = 12; x < g.width() - 12; x++) {
                var p = a.sampleGrid(x+.5, y+.5);
                var q = b.sampleGrid(x+.5, y+.5);
                peak = Math.max(peak, Math.hypot(p.east() - q.east(), p.south() - q.south()));
            }
        }
        assertTrue("Jump at 225°: " + peak, peak < .025);
    }

    @Test public void emptyFieldUsesMeteorologicalFromAndCoversItsOpenEdges() throws Exception {
        var g = grid(70);
        var field = solve(g, 270);
        assertEquals(0, field.quality().iterations());
        var sample = field.sampleGrid(.01, g.height() - .01);
        assertEquals(1, sample.east(), 1e-6);
        assertEquals(0, sample.south(), 1e-6);
        Point location = point(g, g.width() - .25, 30.3);
        assertEquals(sample, field.sample(location.longitude(), location.latitude()));
        assertNull(field.sampleGrid(-.1, 12));
        assertNull(field.sampleGrid(g.width(), 12));
        assertTrue(field.passableGridSegment(-2, -2, g.width() + 2, g.height() + 2));
        assertFalse(field.passableGridSegment(Double.NaN, 0, 0, 0));
        var northWind = solve(g, 0).sampleGrid(20, 20);
        assertEquals(0, northWind.east(), 1e-6);
        assertEquals(1, northWind.south(), 1e-6);
    }

    @Test public void normalFaceFluxesAndEveryInterpolatedWallNormalAreZero() throws Exception {
        var g = grid(80);
        var field = solve(g, 270, box(g, 35, 28, 10, 24, 40));
        int w = g.width();
        for (int y = 28; y < 52; y++) {
            for (int x = 35; x < 45; x++) {
                assertTrue(field.sampleGrid(x + .5, y + .5).blocked());
                assertEquals(0, field.eastFaces()[y * (w + 1) + x], 0);
                assertEquals(0, field.eastFaces()[y * (w + 1) + x + 1], 0);
                assertEquals(0, field.southFaces()[y * w + x], 0);
                assertEquals(0, field.southFaces()[(y + 1) * w + x], 0);
            }
        }
        for (double y = 28.02; y < 52; y += .11) {
            var a = field.sampleGrid(35 - 1e-5, y);
            var b = field.sampleGrid(45 + 1e-5, y);
            assertFalse(a.blocked());
            assertFalse(b.blocked());
            assertEquals(0, a.east(), 5e-5);
            assertEquals(0, b.east(), 5e-5);
        }
        for (double x = 35.02; x < 45; x += .11) {
            assertEquals(0, field.sampleGrid(x, 28 - 1e-5).south(), 5e-5);
            assertEquals(0, field.sampleGrid(x, 52 + 1e-5).south(), 5e-5);
        }
    }

    @Test public void openVerticalProfileKeepsTheMeteorologicalDirectionAndHeightReference() throws Exception {
        var g = grid(35);
        var field = solve(g, 225);
        double[] heights = {1.75, 5.25, 10, 17, 27, 42, 66, 103};
        assertEquals(heights.length, NativeOutdoorWindSolver.LEVEL_COUNT);
        assertEquals(0, field.quality().iterations());
        for (int level = 0; level < heights.length; level++) {
            assertEquals(heights[level], NativeOutdoorWindSolver.height(level), 0);
            double ratio = Math.log1p(heights[level] / .5) / Math.log1p(1.75 / .5);
            assertEquals(ratio, NativeOutdoorWindSolver.ambientRatio(level), 0);
            assertEquals((g.width() + 1) * g.height(), field.eastFaces(level).length);
            assertEquals(g.width() * (g.height() + 1), field.southFaces(level).length);
            for (double x : new double[]{.001, 20.2, g.width() - .001}) {
                for (double y : new double[]{.001, 15.6, g.height() - .001}) {
                    var sample = field.sampleGrid(x, y, level);
                    assertFalse(sample.blocked());
                    assertEquals(ratio, sample.ratio(), 1e-6);
                    assertEquals(ratio / Math.sqrt(2), sample.east(), 1e-6);
                    assertEquals(-ratio / Math.sqrt(2), sample.south(), 1e-6);
                }
            }
        }
        var location = point(g, 15.25, 25.6);
        assertEquals(field.sample(location.longitude(), location.latitude()),
            field.sample(location.longitude(), location.latitude(), 0));
        assertSame(field.eastFaces(), field.eastFaces(0));
        assertSame(field.southFaces(), field.southFaces(0));
        assertNull(field.sampleGrid(3.5, 3.5, -1));
        assertNull(field.sampleGrid(3.5, 3.5, heights.length));
        assertNull(field.sampleGrid(-.01, 3.5, 4));
        assertNull(field.sampleGrid(g.width(), 3.5, 4));
        assertNull(field.sampleGrid(Double.NaN, 3.5, 4));
    }

    @Test public void raisedBuildingBlocksOnlyItsOwnSlicesAndPressureCorrectsAirAboveIt() throws Exception {
        var g = grid(72);
        var outline = box(g, 31, 28, 10, 16, 38);
        var building = new NativeOutdoorWindSolver.Footprint(outline.rings(), 38, 8);
        var field = solve(g, 245, building);
        assertTrue(field.quality().iterations() > 0);
        // The underpass, rooftop and all solid floor levels share one pressure
        // field. Signed bits include the highest layer in the tall tower test.
        for (int level = 0; level < NativeOutdoorWindSolver.LEVEL_COUNT; level++) {
            double z = NativeOutdoorWindSolver.height(level);
            boolean blocked = z >= 8 && z < 38;
            assertEquals("at " + z + "m", blocked, field.sampleGrid(35.5, 35.5, level).blocked());
            if (blocked) {
                for (double y = 28.02; y < 44; y += .47) {
                    assertEquals(0, field.sampleGrid(31 - 1e-5, y, level).east(), 1e-4);
                    assertEquals(0, field.sampleGrid(41 + 1e-5, y, level).east(), 1e-4);
                }
                for (double x = 31.02; x < 41; x += .39) {
                    assertEquals(0, field.sampleGrid(x, 28 - 1e-5, level).south(), 1e-4);
                    assertEquals(0, field.sampleGrid(x, 44 + 1e-5, level).south(), 1e-4);
                }
            }
        }
        assertTrue(field.sampleGrid(35.5, 35.5, 0).ratio() > .03);
        assertTrue(field.sampleGrid(35.5, 35.5, 5).ratio() > .20);
        var upperField = field.sampleGrid(35.5, 35.5, 5);
        double referenceEast = -Math.sin(Math.toRadians(245)) * NativeOutdoorWindSolver.ambientRatio(5);
        assertTrue("The rooftop slice must include the shared pressure correction",
            Math.abs(upperField.east() - referenceEast) > .005);
        var tower = solve(g, 270, box(g, 31, 28, 10, 16, 125));
        assertTrue(tower.sampleGrid(35.5, 35.5, 7).blocked());
        assertEquals(0, tower.sampleGrid(31 - 1e-5, 35.5, 7).east(), 1e-4);
        assertFalse(tower.sampleGrid(18.5, 16.5, 7).blocked());
    }

    @Test public void renderingSlicesReuseTheVolumeWithTheirOwnOpenWindReference() throws Exception {
        var g = grid(42);
        var outline = box(g, 16, 12, 5, 14, 42);
        var overhang = new NativeOutdoorWindSolver.Footprint(outline.rings(), 42, 10);
        var field = solve(g, 225, overhang, box(g, 29, 10, 3, 7, 125));
        byte[] originalSolid = field.solid().clone();
        var quality = field.quality();
        assertSame(field, field.slice(0));
        for (int level = 0; level < NativeOutdoorWindSolver.LEVEL_COUNT; level++) {
            var slice = field.slice(level);
            double ambient = NativeOutdoorWindSolver.ambientRatio(level);
            double height = NativeOutdoorWindSolver.height(level);
            assertSame(quality, slice.quality());
            assertEquals(field.blocks(), slice.blocks());
            assertEquals(height >= 10 && height < 42, slice.sampleGrid(18.5, 17.5).blocked());
            assertTrue(slice.sampleGrid(30.5, 13.5).blocked());
            assertEquals(height < 10 || height >= 42, slice.passableGridSegment(12, 17.5, 24, 17.5));
            assertNull(slice.sampleGrid(g.width(), 17.5));
            assertNull(slice.sampleGrid(-1e-5, 17.5));
            float[] u = field.eastFaces(level), v = field.southFaces(level);
            for (int i = 0; i < u.length; i++) assertEquals(u[i] / ambient, slice.eastFaces()[i], 1e-6);
            for (int i = 0; i < v.length; i++) assertEquals(v[i] / ambient, slice.southFaces()[i], 1e-6);
            var velocity = new NativeOutdoorWindSolver.Velocity();
            for (int y = 0; y < g.height(); y++) {
                for (int x = 0; x < g.width(); x++) {
                    int p = y * g.width() + x;
                    var centre = slice.sampleGrid(x + .5, y + .5);
                    assertEquals((originalSolid[p] & (1 << level)) != 0, (slice.solid()[p] & 1) != 0);
                    assertEquals(centre.blocked() ? Double.NaN : centre.east(), slice.east()[p], 1e-6);
                    assertEquals(centre.blocked() ? Double.NaN : centre.south(), slice.south()[p], 1e-6);
                    for (double offset : new double[]{.01, .37, .99}) {
                        double px = x + offset, py = y + 1 - offset;
                        var original = field.sampleGrid(px, py, level);
                        var rendered = slice.sampleGrid(px, py);
                        assertEquals(original.blocked(), rendered.blocked());
                        assertEquals(original.east() / ambient, rendered.east(), 1e-6);
                        assertEquals(original.south() / ambient, rendered.south(), 1e-6);
                        assertEquals(original.ratio() / ambient, rendered.ratio(), 1e-6);
                        assertEquals(!rendered.blocked(), slice.velocityAt(px, py, velocity));
                        if (!rendered.blocked()) {
                            assertEquals(rendered.east(), velocity.east, 1e-12);
                            assertEquals(rendered.south(), velocity.south, 1e-12);
                            assertEquals(rendered.ratio(), velocity.ratio, 1e-12);
                        }
                    }
                }
            }
        }
        assertArrayEquals(originalSolid, field.solid());
    }

    @Test public void elevatedOpenSlicesRemainAmbientAtEveryLevel() throws Exception {
        var field = solve(grid(30), 315);
        for (int level = 0; level < NativeOutdoorWindSolver.LEVEL_COUNT; level++) {
            var slice = field.slice(level);
            var sample = slice.sampleGrid(10.7, 11.3);
            assertEquals(1, sample.ratio(), 1e-6);
            assertEquals(1 / Math.sqrt(2), sample.east(), 1e-6);
            assertEquals(1 / Math.sqrt(2), sample.south(), 1e-6);
            assertEquals(0, slice.blocks());
        }
    }

    @Test public void collisionCheckDetectsCrossingThinWallAndTouchedCorners() throws Exception {
        var g = grid(30);
        var field = solve(g, 270, box(g, 14, 5, 1, 16, 20));
        assertFalse(field.passableGridSegment(2.5, 10.5, 24.5, 10.5));
        assertFalse(field.passableGridSegment(-50, 9.5, 80, 9.5));
        assertFalse(field.passableGridSegment(24.5, 9.5, 2.5, 9.5));
        assertFalse(field.passableGridSegment(13.5, 4.5, 16.5, 7.5));
        assertTrue(field.passableGridSegment(2.5, 24.5, 24.5, 24.5));
        assertTrue(field.passableGridSegment(13.6, 7.5, 13.6, 19));
        assertTrue(field.passableGridSegment(-50, -10, 70, -10));
        Point a = point(g, 10.5, 15.5), b = point(g, 20.5, 15.5);
        assertFalse(field.passableSegment(a.longitude(), a.latitude(), b.longitude(), b.latitude()));
        assertFalse(field.passableSegment(b.longitude(), b.latitude(), a.longitude(), a.latitude()));
    }

    @Test public void weightedProjectionReducesVolumeDivergenceInDenseBlocks() throws Exception {
        var g = grid(96);
        var buildings = new ArrayList<NativeOutdoorWindSolver.Footprint>();
        for (int y = 9; y + 8 < g.height(); y += 12) {
            for (int x = 9; x + 8 < g.width(); x += 11) {
                buildings.add(box(g, x, y, 5, 6, 12 + ((x + y) % 4) * 8));
            }
        }
        var scene = NativeOutdoorWindSolver.raster(g, buildings);
        var field = NativeOutdoorWindSolver.solve(scene, 245, 28);
        var q = field.quality();
        assertTrue(q.initialRms() > .05);
        assertTrue("Final divergence " + q, q.residualRms() < .008);
        assertTrue("Pressure improvement " + q, q.residualRms() < q.initialRms() * .05);
        assertTrue("Worst ground divergence " + q, q.maxGroundDivergence() < .12);
        assertTrue(q.iterations() > 0 && q.iterations() <= 112);
        for (int i = 0; i < field.east().length; i++) {
            if ((scene.solid()[i] & 1) == 0) {
                assertTrue(Float.isFinite(field.east()[i]));
                assertTrue(Float.isFinite(field.south()[i]));
            }
        }
    }

    @Test public void rotatedBuildingsAndIncidentWindRotateTheVelocity() throws Exception {
        var g = grid(76);
        int n = g.width();
        var a = solve(g, 245, box(g, 24, 26, 9, 14, 31), box(g, 48, 37, 7, 9, 17));
        var b = solve(g, 335,
            box(g, n - 26 - 14, 24, 14, 9, 31),
            box(g, n - 37 - 9, 48, 9, 7, 17));
        for (int y = 14; y < n - 12; y += 4) {
            for (int x = 12; x < n - 12; x += 4) {
                var first = a.sampleGrid(x + .3, y + .7);
                var second = b.sampleGrid(n - y - .7, x + .3);
                assertEquals(first.blocked(), second.blocked());
                if (first.blocked()) continue;
                assertEquals(-first.south(), second.east(), .03);
                assertEquals(first.east(), second.south(), .03);
            }
        }
    }

    @Test public void airPocketWithNoOpenFacesStaysCalmWithoutArtificialFlow() throws Exception {
        var g = grid(32);
        int size = g.width() * g.height();
        byte[] solid = new byte[size];
        float[] roofs = new float[size];
        for (int y = 13; y < 18; y++) {
            for (int x = 13; x < 18; x++) {
                int i = y * g.width() + x;
                solid[i] = (byte) 255;
                roofs[i] = 120;
            }
        }
        solid[15 * g.width() + 15] = (byte) 254;
        var field = NativeOutdoorWindSolver.solve(new NativeOutdoorWindSolver.Scene(g, solid, roofs, 25), 270, 28);
        var sample = field.sampleGrid(15.5, 15.5);
        assertFalse(sample.blocked());
        assertEquals(0, sample.ratio(), 0);
        assertTrue(Double.isFinite(field.quality().residualRms()));
    }

    @Test public void terminatedSolveHonoursCancellationEvenInEmptyScene() throws Exception {
        var scene = NativeOutdoorWindSolver.raster(grid(50), List.of());
        Thread.currentThread().interrupt();
        try {
            NativeOutdoorWindSolver.solve(scene, 270, 28);
            fail("Cancellation ignored");
        } catch (InterruptedException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
