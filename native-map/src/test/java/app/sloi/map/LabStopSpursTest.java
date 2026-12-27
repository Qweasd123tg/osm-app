package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.time.Instant;
import static org.junit.Assert.*;
import app.sloi.map.LabRouter.Point;

public class LabStopSpursTest {
    private static final double LATITUDE_METRES = 111195;
    private static final double LONGITUDE_METRES = LATITUDE_METRES * Math.cos(Math.toRadians(59.91));

    private static Point point(double x, double y) {
        return new Point(30.24 + x / LONGITUDE_METRES, 59.91 + y / LATITUDE_METRES);
    }

    private final Point west = point(-30, 0), approach = point(0, 0), platform = point(0, 11),
        east = point(30, 0), exit = point(1, 0), in1 = point(.15, 3), in2 = point(.05, 8.5),
        out1 = point(.25, 8), out2 = point(.6, 3.5);

    @Test public void removesRoundedAndSampledReturnWithoutMutatingPath() {
        List<Point> path = Arrays.asList(west, approach, in1, in2, platform, out1, out2, exit, east);
        List<Point> expected = Arrays.asList(west, approach, exit, east);
        for (Point stop : Arrays.asList(platform, point(.11, 11), point(.5, 11))) {
            assertEquals(expected, LabStopSpurs.clean(path, Arrays.asList(stop)));
        }
        assertEquals(9, path.size());
        assertSame(path, LabStopSpurs.clean(path, Arrays.asList(point(.85, 11))));
        assertSame(path, LabStopSpurs.clean(path, Arrays.asList(platform, in1)));
        List<Point> split = Arrays.asList(west, approach, in1, platform, point(.11, 11), out1, exit, east);
        assertEquals(expected, LabStopSpurs.clean(split, Arrays.asList(platform)));
    }

    @Test public void preservesRealTurnsBaysAndBentConnectors() {
        List<List<Point>> paths = Arrays.asList(
            Arrays.asList(west, approach, in1, platform, out1, approach, point(0, -20)),
            Arrays.asList(west, approach, in1, platform, out1, approach, west),
            Arrays.asList(west, approach, platform, point(3, 0), east),
            Arrays.asList(west, approach, point(3, 3.5), platform, point(3, 3.5), approach, east),
            Arrays.asList(west, approach, point(0, 6), point(0, 4), platform, approach, east)
        );
        for (List<Point> path : paths) assertSame(path, LabStopSpurs.clean(path, Arrays.asList(platform)));
        Point tooLong = point(0, 20.2);
        List<Point> path = Arrays.asList(west, approach, tooLong, approach, east);
        assertSame(path, LabStopSpurs.clean(path, Arrays.asList(tooLong)));
    }

    @Test public void cleansOnlyIntermediatePlatformLinksInSurfaceTrips() throws Exception {
        List<Point> points = Arrays.asList(west, approach, platform, platform, approach, east);
        for (String mode : Arrays.asList("bus", "tram", "trolley", "subway")) {
            JSONObject stage = new JSONObject().put("type", mode).put("routeNumber", "45")
                .put("time", 600).put("distance", 60);
            JSONArray path = new JSONArray();
            for (Point p : points) path.put(new JSONObject().put("longitude", p.lon()).put("latitude", p.lat()));
            stage.put("path", path);
            JSONArray stops = new JSONArray();
            for (Point p : Arrays.asList(west, platform, east))
                stops.put(new JSONObject().put("stopLongitude", p.lon()).put("stopLatitude", p.lat()));
            stage.put("stops", stops);
            JSONObject trip = new JSONObject().put("sumTime", 600).put("sumDistance", 60)
                .put("stages", new JSONArray().put(stage));
            LabRouter.Candidate candidate = LabRouter.parseTrip(trip, Instant.EPOCH, null, "bus,tram,trolley,subway");
            JSONArray resulting = new JSONObject(candidate.route().geoJson()).getJSONArray("features")
                .getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates");
            List<Point> result = LabRouter.points(resulting, false);
            assertEquals(mode.equals("subway") ? points : Arrays.asList(west, approach, east), result);
        }
    }

    @Test public void indexesLargeThroughRouteWithoutChangingIt() {
        List<Point> points = new ArrayList<>(80_000), stops = new ArrayList<>(500);
        for (int i = 0; i < 80_000; i++) points.add(point(i * .25, 0));
        for (int i = 0; i < 500; i++) stops.add(points.get(i * 159));
        assertSame(points, LabStopSpurs.clean(points, stops));
    }
}
