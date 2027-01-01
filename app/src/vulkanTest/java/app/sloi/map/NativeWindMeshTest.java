package app.sloi.map;

import org.junit.Test;

import java.util.List;

import static app.sloi.map.NativeWindMotionTest.build;
import static app.sloi.map.NativeWindMotionTest.footprint;
import static app.sloi.map.NativeWindMotionTest.grid;
import static app.sloi.map.NativeWindMotionTest.viewport;
import static org.junit.Assert.*;

public final class NativeWindMeshTest {
    private static final double ZOOM = NativeWindMotionTest.ZOOM;
    private static final NativeOutdoorWindField.Reading WIND = new NativeOutdoorWindField.Reading(5, 270, 7);

    /** Copies just metadata and fingerprints because the renderer intentionally reuses all arrays. */
    private static final class Frame implements NativeWindMesh.Sink {
        private long hash = 17;
        private long positions = 31;
        private int calls, vertices, triangles, visibleTriangles;
        private int maxAlpha;
        private double visibleArea;
        private final int width, height;
        Frame(NativeWindViewport v) {
            width = v.width;
            height = v.height;
        }
        @Override public void draw(float[] xy, int count, int[] rgba, short[] indices, int length) {
            assertTrue(count > 0 && count % 2 == 0 && count <= xy.length);
            assertTrue(length > 0 && length % 3 == 0 && length <= indices.length);
            int n = count / 2;
            assertTrue(n <= rgba.length);
            calls++;
            vertices += n;
            triangles += length / 3;
            for (int i = 0; i < count; i++) {
                assertTrue("Invalid projected vertex", Float.isFinite(xy[i]));
                // Off-screen padded vertices may remain, but there must be no world-spanning geometry.
                assertTrue("Projection jump: " + xy[i], Math.abs(xy[i]) < 100 * Math.max(width, height));
                positions = Long.rotateLeft(positions, 7) ^ Float.floatToIntBits(xy[i]);
            }
            for (int i = 0; i < n; i++) {
                maxAlpha = Math.max(maxAlpha, rgba[i] >>> 24);
                hash = Long.rotateLeft(hash, 5) ^ rgba[i];
            }
            for (int i = 0; i < length; i += 3) {
                int a = Short.toUnsignedInt(indices[i]);
                int b = Short.toUnsignedInt(indices[i+1]);
                int c = Short.toUnsignedInt(indices[i+2]);
                assertTrue(a < n && b < n && c < n);
                if ((inView(xy, a) || inView(xy, b) || inView(xy, c))
                        && ((rgba[a] | rgba[b] | rgba[c]) >>> 24) != 0
                        && area(xy,a,b,c) > .01) {
                    visibleTriangles++;
                    visibleArea += area(xy,a,b,c);
                }
            }
        }
        private boolean inView(float[] xy, int i) {
            return xy[2*i] >= 0 && xy[2*i] <= width && xy[2*i+1] >= 0 && xy[2*i+1] <= height;
        }
        private static double area(float[] p, int a, int b, int c) {
            return Math.abs((p[b*2]-p[a*2])*(p[c*2+1]-p[a*2+1]) -
                (p[c*2]-p[a*2])*(p[b*2+1]-p[a*2+1])) * .5;
        }
    }

    private static Frame draw(NativeWindMesh mesh, NativeOutdoorWindField.Result result, NativeWindViewport camera,
                              NativeOutdoorWindField.Reading reading, NativeWindMesh.Mode mode, boolean volumes,
                              boolean dark, boolean moving, double time) {
        var frame = new Frame(camera);
        mesh.draw(result, camera, reading, mode, volumes, 1, dark, moving, time, 1, frame);
        return frame;
    }

    @Test public void aSingleFamilyDrawsAndTheFirstModeChangeReusesThePressureField() throws Exception {
        var g = grid();
        var camera = viewport(g.lon(), g.lat(), 0, ZOOM);
        var plan = new NativeWindViewport.Plan(g, true, false, (int) ZOOM);
        var blocks = List.of(footprint(g, 62, 60, 72, 60, 72, 72, 62, 72));
        var solver = new NativeOutdoorWindField(NativeOutdoorWindField.Model.PROJECTED);
        var flow = NativeOutdoorWindField.Paths.STREAMLINES;
        var particles = NativeOutdoorWindField.Paths.PARTICLES;
        var only = solver.build(plan, 270, blocks, flow);
        var mesh = new NativeWindMesh();
        assertEquals(0, only.trails().length);
        assertTrue(only.lines().length > 10);
        assertSame(only, solver.build(plan, 270, blocks, flow));
        for (var mode : NativeWindMesh.Mode.values()) {
            var a = draw(mesh, only, camera, WIND, mode, true, false, true, 14);
            assertTrue(a.visibleTriangles > 100);
        }
        var both = solver.build(plan, 270, blocks, particles);
        assertSame(only.model(), both.model());
        assertSame(only.walls(), both.walls());
        assertSame(only.ratios(), both.ratios());
        assertSame(only.lines(), both.lines());
        assertTrue(both.trails().length > 100);
        assertSame(both, solver.build(plan, 270, blocks, flow));
        var newWind = solver.build(plan, 150, blocks, particles);
        assertNotSame(only.model(), newWind.model());
        assertSame(only.walls(), newWind.walls());
        assertEquals(0, newWind.lines().length);
        assertTrue(newWind.trails().length > 100);
        var reverse = solver.build(plan, 150, blocks, flow);
        assertSame(newWind.model(), reverse.model());
        assertSame(newWind.trails(), reverse.trails());
        assertTrue(reverse.lines().length > 10);
        var far = solver.build(plan, 270, List.of(), flow);
        assertTrue(far.trails().length > 0);
        assertEquals(0, far.lines().length);
    }

    @Test public void animatedFlowChangesAtEachTimeWhileReducedMotionIsStable() throws Exception {
        var g = grid();
        var result = build(g, 270, List.of());
        var camera = viewport(g.lon(), g.lat(), 0, ZOOM);
        var mesh = new NativeWindMesh();
        var a = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, false, false, true, 11);
        var b = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, false, false, true, 15);
        assertTrue(a.visibleTriangles > 100 && b.visibleTriangles > 100);
        assertNotEquals(a.positions, b.positions);
        var c = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, false, false, false, 11);
        var d = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, false, false, false, 15);
        assertTrue(c.visibleTriangles > 100);
        assertEquals(c.positions, d.positions);
        assertEquals(c.hash, d.hash);
        mesh.clear();
        var e = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, false, false, false, 11);
        assertEquals(c.positions, e.positions);
    }

    @Test public void crestsKeepTheirPositionWhenSpeedAndZoomChangeAfterALongRun() throws Exception {
        var g = grid();
        var blocks = List.of(footprint(g, 62, 60, 72, 60, 72, 72, 62, 72));
        var solver = new NativeOutdoorWindField(NativeOutdoorWindField.Model.PROJECTED);
        var flow = NativeOutdoorWindField.Paths.STREAMLINES;
        var initial = solver.build(new NativeWindViewport.Plan(g, true, false, 16), 270, blocks, flow);
        var shifted = solver.build(new NativeWindViewport.Plan(g, true, false, 17), 270, blocks, flow);
        var merged = solver.build(shifted.plan(), 270,
            List.of(blocks.get(0), footprint(g, 50, 31, 57, 31, 57, 48, 50, 48)), flow);
        var first = new NativeWindRibbons();
        var next = new NativeWindRibbons();
        checkCrests(first, next, initial, shifted, 38_051.32);
        checkCrests(next, next, shifted, merged, 38_072.68);
        next.clear();
        for (int i = 0; i < merged.lines().length; i++)
            assertEquals(merged.lines()[i].phase(), next.offset(merged.lines(), i), 0);
    }

    private static void checkCrests(NativeWindRibbons source, NativeWindRibbons target,
                                    NativeOutdoorWindField.Result old, NativeOutdoorWindField.Result update,
                                    double metres) {
        var expected = new java.util.HashMap<Long, Double>();
        for (int i = 0; i < old.lines().length; i++) {
            var line = old.lines()[i];
            expected.put(line.id(), source.offset(old.lines(), i)
                + metres / old.plan().grid().cell() * NativeWindRibbons.rate(line, old.plan()));
        }
        target.inherit(source, old, update, metres);
        int retained = 0;
        for (int i = 0; i < update.lines().length; i++) {
            var line = update.lines()[i];
            var was = expected.get(line.id());
            if (was == null) {
                assertEquals(line.phase(), target.offset(update.lines(), i), 0);
            } else {
                retained++;
                double now = target.offset(update.lines(), i)
                    + metres / update.plan().grid().cell() * NativeWindRibbons.rate(line, update.plan());
                assertEquals(0, Math.IEEEremainder(now-was, 1), 1e-8);
            }
        }
        assertTrue(retained > 10);
    }

    @Test public void staticAndAnimatedMeshesRenderInBothThemesAndAtSteepTilt() throws Exception {
        var g = grid();
        var result = build(g, 270, List.of(footprint(g, 53, 47, 68, 47, 68, 79, 53, 79)));
        var mesh = new NativeWindMesh();
        for (double tilt : new double[] {0, 45, 60}) {
            var camera = viewport(g.lon(), g.lat(), tilt, ZOOM);
            for (var mode : NativeWindMesh.Mode.values()) {
                var light = draw(mesh, result, camera, WIND, mode, true, false, true, 3.14);
                var dark = draw(mesh, result, camera, WIND, mode, true, true, true, 3.14);
                assertTrue("Visible mesh " + tilt + "° " + mode, light.visibleTriangles > 20);
                assertTrue(light.maxAlpha > 100);
                assertEquals(light.positions, dark.positions);
                assertEquals(light.vertices, dark.vertices);
                assertNotEquals(light.hash, dark.hash);
            }
        }
    }

    @Test public void highBuildingsHideSomeGroundTrailsInPitchedView() throws Exception {
        var g = grid();
        var outline = footprint(g, 49, 54, 73, 54, 73, 58, 49, 58);
        var high = new NativeOutdoorWindSolver.Footprint(outline.rings(), 90, 0);
        var result = build(g, 270, List.of(high));
        var camera = viewport(g.lon(), g.lat(), 60, ZOOM);
        var mesh = new NativeWindMesh();
        var visible = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, false, false, true, 3.14);
        var blocked = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, true, false, true, 3.14);
        assertTrue(visible.visibleTriangles > 100);
        assertTrue(blocked.visibleTriangles > 20);
        assertTrue("Building should occlude part of the flow", blocked.visibleArea < visible.visibleArea * .95);
        var restored = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, false, false, true, 3.14);
        assertEquals("Disable building volumes returns identical mesh", visible.positions, restored.positions);
    }

    @Test public void calmWindEmitsNoMeshInAnyMode() throws Exception {
        var g = grid();
        var result = build(g, 270, List.of());
        var camera = viewport(g.lon(), g.lat(), 0, ZOOM);
        var mesh = new NativeWindMesh();
        var calm = new NativeOutdoorWindField.Reading(.049, 270, 0);
        assertTrue(calm.calm());
        for (var mode : NativeWindMesh.Mode.values()) {
            var frame = draw(mesh, result, camera, calm, mode, false, false, true, 1);
            assertEquals(0, frame.calls);
        }
    }

    @Test public void probeLineKeepsItsGeometryWhileChevronsMoveAndCanBeFrozen() throws Exception {
        var g = grid();
        var solution = build(g, 270, List.of(footprint(g, 30, 43, 41, 43, 41, 55, 30, 55)));
        var trace = NativeOutdoorWindMotion.through(solution, g.lon(), g.lat());
        assertNotNull(trace);
        // Isolate the probe geometry from the normal field.
        var focus = new NativeOutdoorWindField.Result(solution.plan(), solution.from(), solution.model(),
            solution.walls(), new NativeOutdoorWindMotion.Trail[0], solution.ratios(),
            new NativeOutdoorWindMotion.Trail[0]);
        var mesh = new NativeWindMesh();
        for (int tilt : new int[]{0,60}) {
            var camera = viewport(g.lon(), g.lat(), tilt, ZOOM);
            var a = new Frame(camera);
            var b = new Frame(camera);
            for (boolean moving : new boolean[]{true, false}) {
                mesh.draw(focus, camera, WIND, NativeWindMesh.Mode.FLOW, true, 1, false, moving, 14.4, 1, a, trace);
                mesh.draw(focus, camera, WIND, NativeWindMesh.Mode.FLOW, true, 1, false, moving, 30.7, 1, b, trace);
                assertTrue(a.visibleArea > 450 && b.visibleArea > 450);
                if (moving) assertNotEquals(a.positions, b.positions);
                else assertEquals(a.positions, b.positions);
                a = new Frame(camera);
                b = new Frame(camera);
            }
            var blank = draw(mesh, focus, camera, WIND, NativeWindMesh.Mode.FLOW, true, false, true, 1);
            assertEquals(0, blank.calls);
        }
    }

    @Test public void overlappingParticlesFadeContinuouslyAcrossScreenBins() {
        var spacing = new NativeWindSeparation();
        spacing.begin(400, 700, 1, false);
        spacing.add(24, 10, .90f);
        assertEquals(0, spacing.opacity(24, 10, 1, 0), .001);
        assertEquals(1, spacing.opacity(24, 18, 1, 0), .001);
        assertTrue(spacing.opacity(24, 18, 0, 1) < .1);
        assertEquals(spacing.opacity(27.999, 15, 1, 0), spacing.opacity(28.001, 15, 1, 0), .001);
        spacing.begin(400, 700, 1, false);
        assertEquals(1, spacing.opacity(24, 10, 1, 0), .001);
        spacing.add(24, 10, .36f);
        assertEquals(.5, spacing.opacity(24, 10, 1, 0), .001);
    }

    @Test public void streamlinesRemainOnTheirPathsAcrossAnimationAndCameraChanges() throws Exception {
        var g = grid();
        var result = build(g, 270, List.of(footprint(g, 48, 55, 55, 55, 55, 79, 48, 79)));
        assertTrue(result.lines().length > 10);
        var camera = viewport(g.lon(), g.lat(), 0, ZOOM);
        var other = viewport(g.lon()+4*g.dx(), g.lat(), 60, ZOOM+.25);
        var mesh = new NativeWindMesh();
        var a = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, true, false, true, 1300);
        var b = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, true, false, true, 1306);
        assertTrue(a.visibleArea > 500 && b.visibleArea > 500);
        assertEquals(a.vertices, b.vertices);
        assertNotEquals("Highlights should advance", a.hash, b.hash);
        var tilt = draw(mesh, result, other, WIND, NativeWindMesh.Mode.FLOW, true, false, true, 1306);
        assertNotEquals(tilt.positions, b.positions);
        var back = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, true, false, true, 1306);
        assertEquals(back.positions, b.positions);
        assertEquals(back.hash, b.hash);
    }

    @Test public void speedLegendMatchesTheSameNumericRampAsTheMesh() {
        double[] levels = {0, .5, 1, 1.24, 1.8, 2, 3.5};
        int[] light = {0x00676e, 0x00989c, 0x175ed5, 0xdb5a0c, 0xc43c25, 0xc43c25, 0xc43c25};
        int[] dark = {0x319b9d, 0x57e1da, 0x95c0ff, 0xffc071, 0xff916f, 0xff916f, 0xff916f};
        for (int i = 0; i < levels.length; i++) {
            assertEquals(light[i], NativeWindMesh.color(levels[i], false));
            assertEquals(dark[i], NativeWindMesh.color(levels[i], true));
        }
    }

    @Test public void coarseCellCannotMoveThePhysicalFacadeOntoThePavement() throws Exception {
        var g = grid();
        var result = build(g, 270, List.of(footprint(g, 61.4, 55, 72, 55, 72, 74, 61.4, 74)));
        var sidewalk = NativeWindMotionTest.point(g, 61.12, 65);
        var inside = NativeWindMotionTest.point(g, 61.75, 65);
        assertTrue(result.model().sample(sidewalk.longitude(), sidewalk.latitude()).blocked());
        assertNull(result.sample(sidewalk.longitude(), sidewalk.latitude()));
        assertTrue(result.sample(inside.longitude(), inside.latitude()).blocked());
        var panel = NativeWindProbe.model(WIND, null, null, true, null, true, false, 0, true, true);
        assertFalse(panel.detail().contains("м/с"));
        assertTrue(panel.detail().contains("детализации"));
        assertFalse(panel.detail().contains("Приблизьте")); // Zoom no longer refines the street grid.
        assertTrue(Double.isNaN(panel.bearing()));
    }

    @Test public void dateLineFlowProducesLocalTrianglesOnBothSidesOfTheCenter() throws Exception {
        var g = NativeOutdoorWindSolver.grid(179.9998, 59.934, 660, 660, 132);
        var result = build(g, 270, List.of());
        var mesh = new NativeWindMesh();
        for (double lon : new double[] {179.9999, -179.9999}) {
            var camera = viewport(lon, g.lat(), 45, ZOOM);
            var frame = draw(mesh, result, camera, WIND, NativeWindMesh.Mode.FLOW, false, false, true, 17);
            assertTrue(frame.visibleTriangles > 100);
            assertTrue(frame.maxAlpha > 100);
        }
    }

    @Test public void speedTintPreservesEveryQuantizedSpeedAndBorderInBothThemes() {
        int w = 276, h = 19;
        byte[] ratios = new byte[w * h];
        for (int i = 0; i < ratios.length; i++) ratios[i] = (byte) (i % w);
        for (boolean dark : new boolean[]{false, true}) {
            int[] actual = NativeWindSurface.pixels(ratios, w, h, dark);
            for (int i = 0; i < ratios.length; i++) {
                int value = ratios[i] & 255;
                double speed = (value - 1) / 127.;
                int x = i % w, y = i / w;
                int edge = Math.min(Math.min(x, w - 1 - x), Math.min(y, h - 1 - y));
                double strength = speed < 1 ? .21 + .16 * speed : .37 + .16 * Math.min(1, (speed - 1) / .6);
                int alpha = (int) Math.round(255 * strength * Math.min(1, edge * .13));
                assertEquals(value == 0 ? 0 : alpha << 24 | NativeWindMesh.color(speed, dark), actual[i]);
            }
        }
    }

    @Test public void speedPaletteSeparatesShelterAmbientAndAcceleratedFlowInBothThemes() {
        for (boolean dark : new boolean[] {false, true}) {
            int weak = NativeWindMesh.color(.4, dark);
            int open = NativeWindMesh.color(1, dark);
            int strong = NativeWindMesh.color(1.5, dark);
            assertTrue((weak >> 8 & 255) > (weak >> 16 & 255));
            assertTrue((open & 255) > (open >> 8 & 255));
            assertTrue((strong >> 16 & 255) > (strong >> 8 & 255));
            assertTrue((strong >> 8 & 255) > (strong & 255));
            assertNotEquals(weak, open);
            assertNotEquals(strong, open);
        }
    }
}
