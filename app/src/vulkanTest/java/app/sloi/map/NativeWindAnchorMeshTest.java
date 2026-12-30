package app.sloi.map;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static app.sloi.map.NativeOutdoorWindField.Paths.PARTICLES;
import static app.sloi.map.NativeOutdoorWindField.Paths.STREAMLINES;
import static app.sloi.map.NativeWindBackdrop.State.*;
import static app.sloi.map.NativeWindMesh.Mode.ARROWS;
import static app.sloi.map.NativeWindMesh.Mode.FLOW;
import static app.sloi.map.NativeWindMesh.Mode.SPEED;
import static app.sloi.map.NativeWindMesh.Pass.FULL;
import static app.sloi.map.NativeWindMesh.Pass.LIGHT;
import static app.sloi.map.NativeWindMesh.Pass.WORLD;
import static app.sloi.map.NativeWindMotionTest.footprint;
import static app.sloi.map.NativeWindMotionTest.grid;
import static org.junit.Assert.*;

public final class NativeWindAnchorMeshTest {
    private static final NativeOutdoorWindField.Reading WIND = new NativeOutdoorWindField.Reading(5, 270, 7);
    private static final double[] ELAPSED = {15, 3_821.75, 38_274_050.125};

    @Test public void gestureKeepsOnlyMovingHighlightsUnlessCanvasIsTheFallback() {
        for (boolean gesture : new boolean[]{false, true}) {
            assertSame(LIGHT, ANIMATED.canvasPass(gesture, true));
            assertNull(ANIMATED.canvasPass(gesture, false));
            assertNull(FIXED.canvasPass(gesture, false));
            assertSame(FULL, FALLBACK.canvasPass(gesture, true));
            assertSame(FULL, FALLBACK.canvasPass(gesture, false));
        }
        assertSame(LIGHT, PENDING.canvasPass(true, true));
        assertNull(PENDING.canvasPass(true, false));
        assertSame(FULL, PENDING.canvasPass(false, true));
        assertSame(FULL, PENDING.canvasPass(false, false));
    }

    @Test public void panAndZoomAdvanceParticlesEvenAcrossTexturePublication() throws Exception {
        var g = grid();
        var plan = new NativeWindViewport.Plan(g, true, false, 16);
        var field = new NativeOutdoorWindField().build(plan, 270,
            List.of(footprint(g, 30, 43, 41, 43, 41, 55, 30, 55)));
        assertTrue(field.local() && field.lines().length > 0 && field.trails().length > 0);
        for (var mode : new NativeWindMesh.Mode[]{FLOW, SPEED}) {
            var mesh = new NativeWindMesh();
            var clock = new NativeWindOverlay.Clock();
            double distance = 0;
            for (int i = 0; i <= 12; i++) {
                boolean dragging = i > 0 && i < 12;
                var state = i < 4 ? PENDING : ANIMATED;
                var camera = NativeWindMotionTest.viewport(g.lon() + i*g.dx()*.25, g.lat(), 0, 16 + i*.02);
                double before = distance;
                distance = clock.advance(1000 + i*16L, field, WIND, true, camera.metresPerDp);
                assertEquals(i * .016 * WIND.atLevel(0, 1), distance, 1e-10);
                var pass = state.canvasPass(dragging, true);
                var frame = render(mesh, field, camera, 1, mode, false, true, distance, null, pass);
                frame.assertVisible();
                if (i == 0) continue;
                // Compare at the SAME transform. Motion of the camera alone must not pass the test.
                var frozen = render(mesh, field, camera, 1, mode, false, true, before, null, pass);
                assertFalse(mode + " animation stopped at frame " + i, frame.sameContent(frozen));
            }
            clock.pause();
            assertEquals(distance, clock.advance(60_000, field, WIND, true, 1), 0);
        }
    }

    @Test public void visualSpeedIntegratesZoomChangesWithoutRephasingOldMotion() throws Exception {
        var plan = new NativeWindViewport.Plan(grid(), false, false, 16);
        var field = new NativeOutdoorWindField().build(plan, 270, List.of(), PARTICLES);
        var clock = new NativeWindOverlay.Clock();
        double speed = 13.3 * Math.sqrt(WIND.speed());
        assertEquals(0, clock.advance(400, field, WIND, false, .8), 0);
        assertEquals(.02 * .8 * speed, clock.advance(420, field, WIND, false, .8), 1e-10);
        assertEquals(.02 * (.8 + .4) * speed, clock.advance(440, field, WIND, false, .4), 1e-10);
    }

    @Test public void directionThresholdTracksSpeedAndHeightInTextureAndCanvas() throws Exception {
        var g = grid();
        var plan = new NativeWindViewport.Plan(g, true, false, 16);
        var solver = new NativeOutdoorWindField();
        var ground = solver.build(plan, 270, List.of(), PARTICLES);
        var upper = solver.build(plan, 270, List.of(), PARTICLES, 7);
        var weak = new NativeOutdoorWindField.Reading(.1, 270, Double.NaN);
        assertFalse(weak.calm());
        assertFalse(weak.hasDirection(0, 1));
        assertTrue(weak.hasDirection(7, 1));
        assertNotEquals(new NativeWindBackdrop.Key(ground, null, ARROWS, false, false, weak.speed()),
            new NativeWindBackdrop.Key(ground, null, ARROWS, false, false, WIND.speed()));
        var plane = NativeWindPlane.paths(plan, 16, 1.5f);
        var camera = plane.camera(g);
        var mesh = new NativeWindMesh();
        for (var pass : new NativeWindMesh.Pass[]{WORLD, FULL}) {
            for (var mode : new NativeWindMesh.Mode[]{ARROWS, FLOW, SPEED}) {
                var still = new Frame(camera, plane.density());
                mesh.draw(ground, camera, weak, mode, false, plane.density(), false, false, 0, 1,
                    still, null, pass);
                assertEquals(0, still.vertices);
                render(mesh, ground, camera, plane.density(), mode, false, false, 0, null, pass).assertVisible();
            }
            var elevated = new Frame(camera, plane.density());
            mesh.draw(upper, camera, weak, ARROWS, false, plane.density(), false, false, 0, 1,
                elevated, null, pass);
            elevated.assertVisible();
        }

        // Uniform paths as ribbons isolate speed changes from changes of camera or geometry.
        var lines = new NativeOutdoorWindField.Result(plan, 270, ground.model(), ground.walls(),
            new NativeOutdoorWindMotion.Trail[0], null, ground.trails());
        var first = render(mesh, lines, camera, plane.density(), FLOW, false, true, 0, null, FULL);
        first.assertVisible();
        var hidden = new Frame(camera, plane.density());
        mesh.draw(lines, camera, weak, FLOW, false, plane.density(), false, true, 0, 1,
            hidden, ground.trails()[0], FULL);
        assertEquals(0, hidden.vertices);
        first.assertEqualsFrame(render(mesh, lines, camera, plane.density(), FLOW, false, true, 0, null, FULL));
    }

    @Test public void arrowMeasurementsStayAtOneWorldLocationEvenWithMotionEnabled() throws Exception {
        var g = grid();
        var plan = new NativeWindViewport.Plan(g, true, false, 16);
        var field = new NativeOutdoorWindField().build(plan, 270,
            List.of(footprint(g, 30, 43, 41, 43, 41, 55, 30, 55)), PARTICLES);
        var selected = NativeOutdoorWindMotion.through(field, g.lon(), g.lat());
        assertNotNull(selected);
        assertTrue(field.trails().length > 100);
        var plane = NativeWindPlane.paths(plan, 16, 1.5f);
        var camera = plane.camera(g);
        var mesh = new NativeWindMesh();
        Frame lightTheme = null;
        for (boolean dark : new boolean[]{false, true}) {
            // Both the map texture and the fallback overlay must use the
            // same fixed measurements, even if the user enabled motion.
            for (var pass : new NativeWindMesh.Pass[]{WORLD, FULL}) {
                var first = render(mesh, field, camera, plane.density(), ARROWS, dark, true, 0, selected, pass);
                first.assertVisible();
                for (double metres : ELAPSED)
                    first.assertEqualsFrame(render(mesh, field, camera, plane.density(), ARROWS,
                        dark, true, metres, selected, pass));
                first.assertEqualsFrame(render(mesh, field, camera, plane.density(), ARROWS,
                    dark, false, ELAPSED[2], selected, pass));
                if (pass == WORLD) {
                    if (!dark) lightTheme = first;
                    else assertDistinctThemes(lightTheme, first);
                }
            }
        }
    }

    @Test public void longWorldPathsStayFixedWhileLightAndProbeChevronsTravel() throws Exception {
        var g = grid();
        var plan = new NativeWindViewport.Plan(g, true, false, 16);
        var field = new NativeOutdoorWindField().build(plan, 270,
            List.of(footprint(g, 30, 43, 41, 43, 41, 55, 30, 55),
                footprint(g, 73, 70, 90, 70, 90, 80, 73, 80)), STREAMLINES);
        assertEquals(0, field.trails().length);
        assertTrue(field.lines().length > 10);
        var selected = NativeOutdoorWindMotion.through(field, g.lon(), g.lat());
        assertNotNull(selected);
        Frame lightTheme = null;
        for (boolean dark : new boolean[]{false, true}) {
            var plane = NativeWindPlane.paths(plan, 16.5, 1.5f);
            var camera = plane.camera(g);
            var mesh = new NativeWindMesh();
            var background = render(mesh, field, camera, plane.density(), FLOW, dark, true, 0, null, WORLD);
            var first = render(mesh, field, camera, plane.density(), FLOW, dark, true, 0, selected, WORLD);
            first.assertVisible();
            assertTrue("The fixed texture must include the selected line", first.vertices > background.vertices);
            var light = render(mesh, field, camera, plane.density(), FLOW, dark, true, 0, selected, LIGHT);
            light.assertVisible();
            for (double metres : ELAPSED) {
                var next = render(mesh, field, camera, plane.density(), FLOW, dark, true, metres, selected, LIGHT);
                next.assertVisible();
                assertFalse("Light did not move", light.sameContent(next));
                // Interleaving the two passes must never advance the baked-in
                // geometry or change the speed palette.
                first.assertEqualsFrame(render(mesh, field, camera, plane.density(), FLOW,
                    dark, true, metres, selected, WORLD));
            }
            mesh.clear();
            first.assertEqualsFrame(render(mesh, field, camera, plane.density(), FLOW,
                dark, true, ELAPSED[2], selected, WORLD));
            if (!dark) lightTheme = first;
            else assertDistinctThemes(lightTheme, first);

            // Background ribbons alone must not make this test pass if the
            // selected path or its moving chevrons have been lost.
            var probeOnly = new NativeOutdoorWindField.Result(field.plan(), field.from(), field.model(),
                field.walls(), new NativeOutdoorWindMotion.Trail[0], field.ratios(),
                new NativeOutdoorWindMotion.Trail[0]);
            var probeBase = render(mesh, probeOnly, camera, plane.density(), FLOW, dark, true, 0, selected, WORLD);
            var chevrons = render(mesh, probeOnly, camera, plane.density(), FLOW, dark, true, 0, selected, LIGHT);
            assertTrue(probeBase.visibleTriangles > 50 && chevrons.visibleTriangles > 10);
            probeBase.assertEqualsFrame(render(mesh, probeOnly, camera, plane.density(), FLOW,
                dark, true, ELAPSED[2], selected, WORLD));
            var later = render(mesh, probeOnly, camera, plane.density(), FLOW, dark, true, 31, selected, LIGHT);
            assertTrue(later.visibleTriangles > 10);
            assertFalse(chevrons.sameContent(later));
        }
    }

    @Test public void frozenShortPathsSurviveNormalAnimationAndGestureChanges() throws Exception {
        var g = grid();
        var plan = new NativeWindViewport.Plan(g, true, false, 16);
        for (boolean local : new boolean[]{false, true}) {
            var field = new NativeOutdoorWindField().build(plan, 270,
                local ? List.of(footprint(g, 30, 43, 41, 43, 41, 55, 30, 55)) : List.of(), PARTICLES);
            assertEquals(0, field.lines().length);
            assertTrue(field.trails().length > 100);
            var plane = NativeWindPlane.paths(plan, 16, 1.5f);
            var camera = plane.camera(g);
            for (var mode : new NativeWindMesh.Mode[]{SPEED, FLOW}) {
                var mesh = new NativeWindMesh();
                for (boolean dark : new boolean[]{false, true}) {
                    var frozen = render(mesh, field, camera, plane.density(), mode, dark, true, 0, null, WORLD);
                    frozen.assertVisible();
                    var animate = render(mesh, field, camera, plane.density(), mode, dark, true, 0, null, LIGHT);
                    assertFalse("A fixed path cannot contain a moving head", frozen.sameContent(animate));
                    for (double metres : new double[]{15, 68.125}) {
                        var current = render(mesh, field, camera, plane.density(), mode, dark, true, metres,
                            null, LIGHT);
                        current.assertVisible();
                        assertFalse("Short paths stopped animating", animate.sameContent(current));
                        // The base texture has no head or time dependence.
                        frozen.assertEqualsFrame(render(mesh, field, camera, plane.density(), mode, dark,
                            true, metres, null, WORLD));
                    }
                }
            }
        }
    }

    private static Frame render(NativeWindMesh mesh, NativeOutdoorWindField.Result field,
                                NativeWindViewport camera, float density, NativeWindMesh.Mode mode,
                                boolean dark, boolean moving, double metres, NativeOutdoorWindMotion.Trail probe,
                                NativeWindMesh.Pass pass) {
        var image = new Frame(camera, density);
        mesh.draw(field, camera, WIND, mode, false, density, dark, moving, metres, 1, image, probe, pass);
        return image;
    }

    private static void assertDistinctThemes(Frame before, Frame after) {
        assertNotNull(before);
        assertEquals(before.vertices, after.vertices);
        assertEquals(before.batches.size(), after.batches.size());
        for (int i = 0; i < before.batches.size(); i++) {
            assertArrayEquals(before.batches.get(i).xy, after.batches.get(i).xy, 0f);
            assertArrayEquals(before.batches.get(i).indices, after.batches.get(i).indices);
        }
        assertFalse("Theme did not update wind colors", before.sameContent(after));
    }

    private record Batch(float[] xy, int[] colors, short[] indices) {}

    /** Compare the full arrays, including topology and alpha; draw buffers are reused by the mesh. */
    private static final class Frame implements NativeWindMesh.Sink {
        private final int width, height;
        private final float density;
        private final List<Batch> batches = new ArrayList<>();
        private int vertices, visibleTriangles, maxAlpha;

        Frame(NativeWindViewport view, float density) {
            width = view.width;
            height = view.height;
            this.density = density;
        }

        @Override public void draw(float[] xy, int count, int[] rgba, short[] indices, int length) {
            assertTrue(count > 0 && count <= xy.length && count % 2 == 0);
            assertTrue(length > 0 && length <= indices.length && length % 3 == 0);
            int n = count / 2;
            assertTrue(n <= rgba.length);
            vertices += n;
            for (int i = 0; i < count; i++) assertTrue("Nonfinite coordinate", Float.isFinite(xy[i]));
            for (int i = 0; i < length; i += 3) {
                int a = Short.toUnsignedInt(indices[i]);
                int b = Short.toUnsignedInt(indices[i+1]);
                int c = Short.toUnsignedInt(indices[i+2]);
                assertTrue(a < n && b < n && c < n);
                // A stroke strip connects adjacent samples of a single
                // path. A missing separator must not bridge distant paths.
                assertTrue(distance(xy, a, b) < 40 * Math.max(1, density));
                assertTrue(distance(xy, b, c) < 40 * Math.max(1, density));
                assertTrue(distance(xy, c, a) < 40 * Math.max(1, density));
                if (!inside(xy, a) && !inside(xy, b) && !inside(xy, c)) continue;
                int strength = Math.max(rgba[a] >>> 24, Math.max(rgba[b] >>> 24, rgba[c] >>> 24));
                double area = (xy[2*b]-xy[2*a]) * (xy[2*c+1]-xy[2*a+1])
                    - (xy[2*c]-xy[2*a]) * (xy[2*b+1]-xy[2*a+1]);
                if (strength > 0 && Math.abs(area) > .02) {
                    visibleTriangles++;
                    maxAlpha = Math.max(maxAlpha, strength);
                }
            }
            batches.add(new Batch(Arrays.copyOf(xy, count), Arrays.copyOf(rgba, n), Arrays.copyOf(indices, length)));
        }

        private boolean inside(float[] xy, int p) {
            return xy[2*p] >= 0 && xy[2*p] <= width && xy[2*p+1] >= 0 && xy[2*p+1] <= height;
        }

        private static double distance(float[] xy, int a, int b) {
            return Math.hypot(xy[2*a]-xy[2*b], xy[2*a+1]-xy[2*b+1]);
        }

        void assertVisible() {
            assertTrue("Too little visible wind geometry", visibleTriangles > 100);
            assertTrue("Wind is nearly transparent", maxAlpha > 25);
        }

        boolean sameContent(Frame other) {
            if (vertices != other.vertices || batches.size() != other.batches.size()) return false;
            for (int i = 0; i < batches.size(); i++) {
                var a = batches.get(i);
                var b = other.batches.get(i);
                if (!Arrays.equals(a.xy, b.xy) || !Arrays.equals(a.colors, b.colors)
                    || !Arrays.equals(a.indices, b.indices)) return false;
            }
            return true;
        }

        void assertEqualsFrame(Frame other) {
            assertEquals(vertices, other.vertices);
            assertEquals(batches.size(), other.batches.size());
            for (int i = 0; i < batches.size(); i++) {
                var a = batches.get(i);
                var b = other.batches.get(i);
                assertArrayEquals("Positions", a.xy, b.xy, 0f);
                assertArrayEquals("Palette and opacity", a.colors, b.colors);
                assertArrayEquals("Topology", a.indices, b.indices);
            }
        }
    }
}
