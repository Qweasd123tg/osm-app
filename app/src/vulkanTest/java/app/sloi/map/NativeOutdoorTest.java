package app.sloi.map;

import org.junit.Test;
import org.json.JSONObject;
import org.maplibre.geojson.Point;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class NativeOutdoorTest {
    private static NativeOutdoorRoads.Point point(double lon, double lat) {
        return new NativeOutdoorRoads.Point(lon, lat);
    }
    private static NativeOutdoorRoads.Part street(double start, double end, String name) {
        return new NativeOutdoorRoads.Part(NativeOutdoorRoads.describe("primary", "", "0", name),
            Arrays.asList(point(start, 60), point(end, 60)));
    }

    @Test public void roadSelectionContinuesAcrossOverlappingClippedTiles() {
        NativeOutdoorRoads.Part first = street(30, 30.02, "Проспект");
        NativeOutdoorRoads.Part second = street(30.019, 30.04, "Проспект");
        var preview = NativeOutdoorRoads.preview(point(30.002, 60), Collections.singletonList(first));
        assertNotNull(preview);
        var refined = NativeOutdoorRoads.refine(preview, point(30.039, 60), Arrays.asList(first, second));
        assertNotNull(refined);
        assertTrue(NativeOutdoorRoads.length(refined.points()) > 2000);
        assertEquals(30.002, refined.points().get(0).lon(), .00001);
        assertEquals(30.039, refined.points().get(refined.points().size() - 1).lon(), .00001);
        assertNull(NativeOutdoorRoads.refine(preview, point(30.039, 60),
            Arrays.asList(first, street(30.019, 30.04, "Другая улица"))));
    }

    @Test public void disconnectedRoadDoesNotCreateShortcut() {
        var first = street(30, 30.02, "");
        var second = street(30.021, 30.04, "");
        var preview = NativeOutdoorRoads.preview(point(30.002, 60), Collections.singletonList(first));
        assertNull(NativeOutdoorRoads.refine(preview, point(30.039, 60), Arrays.asList(first, second)));
    }

    @Test public void forecastCacheUsesExistingValidatedFormat() throws Exception {
        long now = 1798000000;
        JSONObject payload = new JSONObject("""
            {"current_units":{"time":"unixtime","wind_speed_10m":"m/s","wind_direction_10m":"°","wind_gusts_10m":"m/s"},
             "current":{"time":1798000000,"wind_speed_10m":4.1,"wind_direction_10m":270,"wind_gusts_10m":11},
             "timezone":"Europe/Moscow","utc_offset_seconds":10800}
            """);
        var area = NativeOutdoorWeather.region(30.32495, 59.93461);
        JSONObject entry = NativeOutdoorWeather.parse(payload, area, now);
        String cache = NativeOutdoorWeather.append(null, entry, now);
        ExtensionStateStore.validate(ExtensionStateStore.WIND_FORECAST_KEY, cache);
        assertNotNull(NativeOutdoorWeather.find(cache, area, now + 10));
        assertNull(NativeOutdoorWeather.find(cache, area, now + 86_400));
        assertTrue(NativeOutdoorWeather.near(new NativeOutdoorWeather.Area(179.996, 60),
            new NativeOutdoorWeather.Area(-179.998, 60)));
    }

    @Test public void movingWindUsesBoundedTracksAlongTheFlow() throws Exception {
        var view = new NativeOutdoorWindField.View(30, 59, 30.04, 59.04, 5, 30.02, 59.02, false);
        var result = new NativeOutdoorWindField().build(view,
            new NativeOutdoorWindField.Reading(8, 270, 10), Collections.emptyList());
        var features = new JSONObject(result.geoJson()).getJSONArray("features");
        int tracks = 0;
        for (int i = 0; i < features.length(); i++) {
            JSONObject f = features.getJSONObject(i);
            if (!f.getJSONObject("properties").getBoolean("motion")) continue;
            tracks++;
            var points = f.getJSONObject("geometry").getJSONArray("coordinates");
            assertTrue(points.getJSONArray(1).getDouble(0) > points.getJSONArray(0).getDouble(0));
            assertEquals(points.getJSONArray(0).getDouble(1), points.getJSONArray(1).getDouble(1), .000001);
        }
        assertEquals(NativeOutdoorWindMotion.MAX_TRACKS, tracks);
        assertEquals(tracks, result.particles());
    }

    @Test public void motionDashesUseConstantSizeAndMoveForward() {
        float previous = -1;
        for (int frame = 0; frame < NativeOutdoorWindMotion.FRAMES; frame++) {
            Float[] pattern = NativeOutdoorWindMotion.pattern(frame);
            assertEquals(12, pattern[0] + pattern[1] + pattern[2] + pattern[3], .0001);
            assertEquals(3, pattern[0] + pattern[2], .0001);
            for (float part : pattern) assertTrue(part >= 0);
            if (frame <= 18) assertTrue(pattern[1] > previous);
            previous = pattern[1];
        }
        assertEquals(0, NativeOutdoorWindMotion.index(0, 10));
        assertEquals(0, NativeOutdoorWindMotion.index(900, 100));
        assertTrue(NativeOutdoorWindMotion.index(450, 20) > NativeOutdoorWindMotion.index(450, .25));
    }

    private static Point position(NativeOutdoorWindSolver.Grid g, double x, double y) {
        return Point.fromLngLat(g.lon() + (x - g.width() / 2.0) * g.dx(), g.lat() - (y - g.height() / 2.0) * g.dy());
    }
    private static List<Point> ring(NativeOutdoorWindSolver.Grid g, int x, int y, int w, int h) {
        return Arrays.asList(position(g,x,y), position(g,x+w,y), position(g,x+w,y+h), position(g,x,y+h), position(g,x,y));
    }
    private static NativeOutdoorWindSolver.Sample sample(NativeOutdoorWindSolver.Field field, double x, double y) {
        Point p = position(field.grid(), x, y);
        return field.sample(p.longitude(), p.latitude());
    }

    @Test public void windProjectionPreservesCourtyardsAndBuildingBases() throws Exception {
        var g = NativeOutdoorWindSolver.grid(179.9999, 59.934, 300, 300, 100);
        List<Point> box = ring(g, 44, 42, 12, 16), hole = ring(g, 47, 46, 6, 8);
        var plain = NativeOutdoorWindSolver.solve(NativeOutdoorWindSolver.raster(g, Collections.emptyList()), 225, 28);
        assertEquals(Math.sqrt(.5), sample(plain,51,47).east(), .0001);
        assertEquals(-Math.sqrt(.5), sample(plain,51,47).south(), .0001);
        var courtyard = NativeOutdoorWindSolver.raster(g, Collections.singletonList(
            new NativeOutdoorWindSolver.Footprint(Arrays.asList(box, hole), 26, 0)));
        assertEquals(12 * 16 - 6 * 8, courtyard.blocks());
        var field = NativeOutdoorWindSolver.solve(courtyard, 270, 28);
        assertTrue(sample(field,45,50).blocked());
        assertTrue(sample(field,50,50).ratio() < .5);
        var arch = NativeOutdoorWindSolver.solve(NativeOutdoorWindSolver.raster(g, Collections.singletonList(
            new NativeOutdoorWindSolver.Footprint(Collections.singletonList(box),26,4))),270,28);
        assertFalse(sample(arch,45,50).blocked());
    }

    @Test public void windProjectionReversesWakeAndDivertsFlow() throws Exception {
        var g = NativeOutdoorWindSolver.grid(30, 59.934, 300, 300, 100);
        List<Point> box = ring(g, 44, 42, 12, 16);
        var tall = NativeOutdoorWindSolver.raster(g, Collections.singletonList(
            new NativeOutdoorWindSolver.Footprint(Collections.singletonList(box),38,0)));
        var low = NativeOutdoorWindSolver.raster(g, Collections.singletonList(
            new NativeOutdoorWindSolver.Footprint(Collections.singletonList(box),6,0)));
        var east = NativeOutdoorWindSolver.solve(tall,270,28);
        var west = NativeOutdoorWindSolver.solve(tall,90,28);
        assertTrue(sample(east,65,50).ratio() < sample(east,35,50).ratio());
        assertTrue(sample(west,35,50).ratio() < sample(west,65,50).ratio());
        assertTrue(sample(east,68,50).ratio() < sample(NativeOutdoorWindSolver.solve(low,270,28),68,50).ratio());
        assertTrue(sample(east,47,41).ratio() > 1.1);
        assertTrue(sample(east,41,41).south() < -.05 && sample(east,41,59).south() > .05);
    }
}
