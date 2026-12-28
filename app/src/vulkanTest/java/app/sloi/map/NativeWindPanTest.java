package app.sloi.map;

import org.junit.Test;
import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.List;

import static app.sloi.map.NativeOutdoorWindMotion.STRIDE;
import static org.junit.Assert.*;

/**
 * Move a perspective camera across a fixed, calculated streamline. The
 * independent Mercator camera provides a geographical reference for every
 * frame, including when the selected numerical domain changes.
 */
public final class NativeWindPanTest {
    private static final int WIDTH = 612, HEIGHT = 1260;
    private static final double DENSITY = 1.5;
    private static final double FOCAL = 1.5 * HEIGHT / DENSITY;
    private static final double LAT = 59.8755;
    private static final int FRAMES = 180;

    private record Camera(double lon, double lat, double zoom, double pitch, double bearing) {
        double world() { return 512 * Math.pow(2, zoom); }

        Point fromScreen(double x, double y) {
            double tilt = Math.toRadians(pitch), rotation = Math.toRadians(bearing);
            double dx = (x - WIDTH * .5) / DENSITY;
            double dy = (y - HEIGHT * .5) / DENSITY;
            double depth = 1 / (1 + dy * Math.tan(tilt) / FOCAL);
            double right = dx * depth, down = dy * depth / Math.cos(tilt);
            double east = right * Math.cos(rotation) - down * Math.sin(rotation);
            double south = right * Math.sin(rotation) + down * Math.cos(rotation);
            return Point.fromLngLat(wrap(lon + east * 360 / world()),
                latitude(mercator(lat) + south / world()));
        }

        Screen toScreen(Point p) {
            double tilt = Math.toRadians(pitch), rotation = Math.toRadians(bearing);
            double east = wrap(p.longitude() - lon) * world() / 360;
            double south = (mercator(p.latitude()) - mercator(lat)) * world();
            double right = east * Math.cos(rotation) + south * Math.sin(rotation);
            double down = south * Math.cos(rotation) - east * Math.sin(rotation);
            double depth = 1 - down * Math.sin(tilt) / FOCAL;
            return new Screen(WIDTH * .5 + DENSITY * right / depth,
                HEIGHT * .5 + DENSITY * down * Math.cos(tilt) / depth, depth);
        }

        NativeWindViewport viewport() {
            double[] corners = new double[8];
            for (int i = 0; i < 4; i++) {
                Point p = fromScreen(i == 1 || i == 2 ? WIDTH : 0, i < 2 ? 0 : HEIGHT);
                corners[2 * i] = p.longitude();
                corners[2 * i + 1] = p.latitude();
            }
            return new NativeWindViewport(lon, lat, zoom, pitch, bearing, WIDTH, HEIGHT, corners);
        }
    }

    private record Screen(double x, double y, double depth) {
        boolean visible() {
            return depth > 0 && x >= 0 && x <= WIDTH && y >= 0 && y <= HEIGHT;
        }
    }

    private static double wrap(double value) {
        return value - 360 * Math.floor((value + 180) / 360);
    }

    private static double mercator(double lat) {
        double r = Math.toRadians(lat);
        return .5 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / (2 * Math.PI);
    }

    private static double latitude(double y) {
        return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y))));
    }

    private static Point geographic(NativeOutdoorWindSolver.Grid grid, double x, double y) {
        return Point.fromLngLat(wrap(grid.lon() + (x - grid.width() * .5) * grid.dx()),
            grid.lat() - (y - grid.height() * .5) * grid.dy());
    }

    private static Screen project(NativeWindViewport.Projection transform,
                                  NativeOutdoorWindSolver.Grid grid, Point p) {
        double x = grid.x(p.longitude()), y = grid.y(p.latitude());
        return new Screen(transform.x(x, y), transform.y(x, y), transform.depth(x, y));
    }

    private static double distance(Screen a, Screen b) {
        return Math.hypot(a.x() - b.x(), a.y() - b.y());
    }

    /** Inverse of mapping an ImageSource rectangle in Mercator world space. */
    private static Point textureCoordinate(NativeWindPlane plane, Screen pixel) {
        double u = pixel.x() / plane.width(), v = pixel.y() / plane.height();
        double north = mercator(plane.north()), south = mercator(plane.south());
        return Point.fromLngLat(wrap(plane.west() + u * (plane.east() - plane.west())),
            latitude(north + v * (south - north)));
    }

    private static boolean contains(NativeWindPlane plane, Screen pixel) {
        return pixel.x() >= 0 && pixel.x() <= plane.width()
            && pixel.y() >= 0 && pixel.y() <= plane.height();
    }

    @Test public void pathsAndSpeedTintUseTheSameGeographicCellCentres() {
        int crossings = 0;
        for (double longitude : new double[]{30.31973, 179.9999, -179.9999}) {
            for (double lat : new double[]{0, LAT, 80}) {
                for (boolean economy : new boolean[]{false, true}) {
                    for (double zoom : new double[]{12.3, 16.48, 18.5, 20, 23}) {
                        var plan = new Camera(longitude, lat, zoom, 0, 0).viewport().plan(economy);
                        var grid = plan.grid();
                        var tint = NativeWindPlane.tint(grid);
                        assertEquals(grid.width(), tint.width());
                        assertEquals(grid.height(), tint.height());
                        for (float density : new float[]{.75f, 1.5f, 2.5f, 4f}) {
                            var plane = NativeWindPlane.paths(plan, zoom, density);
                            int columns = Math.min(grid.width(), plan.seedWidth() + 16);
                            int rows = Math.min(grid.height(), plan.seedHeight() + 16);
                            int limit = economy ? 1024 : 1536;
                            assertTrue(plane.width() >= 1 && plane.width() <= limit);
                            assertTrue(plane.height() >= 1 && plane.height() <= limit);
                            assertEquals(columns * grid.dx(), plane.east() - plane.west(), 1e-10);
                            assertEquals(grid.lon(), (plane.east() + plane.west()) / 2, 1e-10);
                            assertEquals(mercator(grid.lat()),
                                (mercator(plane.north()) + mercator(plane.south())) / 2, 1e-11);
                            assertTrue(plane.west() >= tint.west() && plane.east() <= tint.east());
                            assertTrue(plane.north() <= tint.north() && plane.south() >= tint.south());
                            if (grid.lon() + columns * .5 * grid.dx() > 180) {
                                assertTrue(plane.east() > 180);
                                crossings++;
                            }
                            if (grid.lon() - columns * .5 * grid.dx() < -180) {
                                assertTrue(plane.west() < -180);
                                crossings++;
                            }

                            var textureView = plane.camera(grid);
                            assertEquals(0, textureView.tilt, 0);
                            assertEquals(0, textureView.bearing, 0);
                            var transform = textureView.projection(grid);
                            double dpWidth = columns * grid.dx() * 512 * Math.pow(2, zoom) / 360;
                            double dpHeight = dpWidth * rows / columns;
                            double dpDensity = Math.min(Math.max(1.5, density),
                                limit / Math.max(dpWidth, dpHeight));
                            assertEquals(dpDensity, plane.density(), 1e-6);
                            assertEquals(dpWidth * plane.density(), plane.width(), .501);
                            assertEquals(dpHeight * plane.density(), plane.height(), .501);

                            double midX = grid.width() / 2., midY = grid.height() / 2.;
                            for (double fractionX : new double[]{-.4, 0, .4})
                                for (double fractionY : new double[]{-.4, 0, .4}) {
                                    double cellX = midX + columns * fractionX;
                                    double cellY = midY + rows * fractionY;
                                    Screen pixel = new Screen(transform.x(cellX, cellY),
                                        transform.y(cellX, cellY), transform.depth(cellX, cellY));
                                    Point pathWorld = textureCoordinate(plane, pixel);
                                    Point tintWorld = textureCoordinate(tint, new Screen(cellX, cellY, 1));
                                    assertEquals(0, wrap(pathWorld.longitude()-tintWorld.longitude()), 1e-9);
                                    assertEquals(mercator(tintWorld.latitude()),
                                        mercator(pathWorld.latitude()), 1e-10);
                                    assertEquals((.5 + fractionX)*plane.width(), pixel.x(), 1e-4);
                                    assertEquals((.5 + fractionY)*plane.height(), pixel.y(), 1e-4);
                                }
                        }
                    }
                }
            }
        }
        assertTrue("Expected textures with unwrapped longitudes", crossings > 20);
    }

    private static List<Point> streamline(NativeWindViewport.Plan plan) throws Exception {
        var grid = plan.grid();
        double x = grid.width() * .5, y = grid.height() * .5;
        List<Point> outline = List.of(geographic(grid, x, y),
            geographic(grid, x + 12, y), geographic(grid, x + 12, y + 18),
            geographic(grid, x, y + 18), geographic(grid, x, y));
        var field = new NativeOutdoorWindField().build(plan, 270,
            List.of(new NativeOutdoorWindSolver.Footprint(List.of(outline), 24, 0)),
            NativeOutdoorWindField.Paths.PARTICLES);
        Point start = geographic(grid, x - 15, y - 3);
        var line = NativeOutdoorWindMotion.through(field, start.longitude(), start.latitude());
        assertNotNull("The urban fixture must produce a probe streamline", line);
        List<Point> points = new ArrayList<>();
        float[] path = line.path();
        for (int i = 0; i < path.length; i += 4 * STRIDE)
            points.add(geographic(grid, path[i], path[i + 1]));
        assertTrue("Expected a substantial calculated path", points.size() >= 20);
        return points;
    }

    @Test public void fixedStreamlineHasTheSameGeographicalMotionAsTheMap() throws Exception {
        for (double origin : new double[]{30.31973, 179.9999}) {
            var initial = new Camera(origin, LAT, 16.48, 0, 0).viewport().plan(false);
            var source = initial.grid();
            List<Point> points = streamline(initial);
            Screen[] previousExpected = new Screen[points.size()];
            Screen[] previousActual = new Screen[points.size()];
            NativeWindViewport.Plan retained = initial;
            int compared = 0, replacements = 0, wrapFrames = 0, textured = 0;
            double largestPositionError = 0, largestStepError = 0, largestRebaseError = 0;
            double largestTextureError = 0;
            for (int frame = 0; frame <= FRAMES; frame++) {
                double t = 2 * Math.PI * frame / FRAMES;
                Camera camera = new Camera(wrap(origin + .0012 * Math.sin(t)),
                    LAT + .00055 * Math.sin(2 * t), 16.48 + .38 * Math.sin(t),
                    30 * (1 - Math.cos(t)), 160 * Math.sin(t));
                if (Math.abs(camera.lon() - origin) > 180) wrapFrames++;
                var viewport = camera.viewport();
                var next = viewport.plan(false, retained);
                if (!next.grid().equals(retained.grid())) replacements++;
                retained = next;
                var currentGrid = retained.grid();
                var transform = viewport.projection(source);
                var currentTransform = viewport.projection(currentGrid);
                var plane = NativeWindPlane.paths(retained, camera.zoom(), 1.5f);
                var textureTransform = plane.camera(currentGrid).projection(currentGrid);
                for (int i = 0; i < points.size(); i++) {
                    Point p = points.get(i);
                    Screen expected = camera.toScreen(p);
                    Screen actual = project(transform, source, p);
                    if (expected.visible()) {
                        assertTrue(actual.depth() > 0);
                        largestPositionError = Math.max(largestPositionError, distance(actual, expected));
                        // A geographic vertex has the same screen position if
                        // the numerical domain was recentered or refined.
                        Screen rebased = project(currentTransform, currentGrid, p);
                        largestRebaseError = Math.max(largestRebaseError, distance(rebased, actual));
                        if (previousExpected[i] != null && previousExpected[i].visible()) {
                            Screen a = previousActual[i], e = previousExpected[i];
                            double errorX = (actual.x() - a.x()) - (expected.x() - e.x());
                            double errorY = (actual.y() - a.y()) - (expected.y() - e.y());
                            largestStepError = Math.max(largestStepError, Math.hypot(errorX, errorY));
                        }
                        Screen texturePixel = project(textureTransform, currentGrid, p);
                        if (contains(plane, texturePixel)) {
                            Screen placed = camera.toScreen(textureCoordinate(plane, texturePixel));
                            largestTextureError = Math.max(largestTextureError, distance(placed, expected));
                            textured++;
                        }
                        compared++;
                    }
                    previousActual[i] = actual;
                    previousExpected[i] = expected;
                }
            }
            assertTrue("The path should remain visible across many frames", compared > 1500);
            assertTrue("The sequence should exercise recentered fields", replacements > 2);
            if (origin > 179) assertTrue("The sequence should cross the date line", wrapFrames > 10);
            assertTrue("Position error in pixels: " + largestPositionError, largestPositionError < .05);
            assertTrue("Inter-frame motion error in pixels: " + largestStepError, largestStepError < .02);
            assertTrue("Domain replacement error in pixels: " + largestRebaseError, largestRebaseError < .05);
            assertTrue("The changing texture must cover most visible streamline vertices",
                textured > compared * .95);
            assertTrue("Georeferenced texture error in pixels: " + largestTextureError,
                largestTextureError < .05);
        }
    }
}
