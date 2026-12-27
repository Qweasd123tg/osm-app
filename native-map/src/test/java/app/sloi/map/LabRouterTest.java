package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

import static org.junit.Assert.*;

public class LabRouterTest {
    @Test public void shortWaitNeverCombinesTwoApproximationSigns() {
        assertEquals("Без ожидания",LabJourneyDetails.waiting(0));
        assertEquals("Ждать меньше минуты",LabJourneyDetails.waiting(59));
        assertEquals("Ждать ≈ 1 мин",LabJourneyDetails.waiting(60));
        assertEquals("Ждать ≈ 17 мин",LabJourneyDetails.waiting(1020));
        assertEquals("Ожидание неизвестно",LabJourneyDetails.waiting(Double.NaN));
        assertEquals("Интервал <1 мин",LabJourneyDetails.interval(48));
        assertEquals("≈ 1 ч",LabJourneyDetails.estimate(3600));
        assertEquals("≈ 1 ч 3 мин",LabJourneyDetails.estimate(3780));
        assertEquals("",LabJourneyDetails.estimate(-1));
    }

    @Test public void roadUsesProviderGeometryAndAlternatives() throws Exception {
        JSONObject route = new JSONObject("""
            {"distance":1400,"duration":600,"geometry":{"type":"LineString",
              "coordinates":[[30.3,59.9],[30.31,59.91],[30.33,59.92]]}}
            """);
        JSONObject second = new JSONObject(route.toString()).put("duration", 500);
        JSONObject result = new JSONObject().put("code", "Ok").put("routes", new JSONArray().put(route).put(second));
        List<LabRouter.Route> routes = LabRouter.parseRoad(result, "bike");
        assertEquals(2, routes.size());
        assertEquals("8 мин · 1,4 км", routes.get(0).title());
        JSONObject feature = feature(routes.get(0), 0);
        assertEquals("bike", feature.getJSONObject("properties").getString("mode"));
        assertEquals(30.31, feature.getJSONObject("geometry").getJSONArray("coordinates").getJSONArray(1).getDouble(0), 0);
        assertTrue(LabRouter.parseRoad(new JSONObject().put("code", "NoRoute"), "walk").isEmpty());
    }

    @Test public void boardingWaitFollowsWalkingAndDoesNotCountTransferTwice() throws Exception {
        JSONObject walk = stage("walk", "", 120);
        JSONObject transfer = stage("transfer", "", 75).put("waitTime", 1230);
        JSONObject bus = stage("bus", "45", 1080).put("routeID","1234")
            .put("stops",new JSONArray("""
                [{"stopID":"55","stopName":"СТ. МЕТРО КУПЧИНО","stopLongitude":30.3,"stopLatitude":59.9},
                {"stopID":"56","stopName":"Ул. Димитрова","stopLongitude":30.31,"stopLatitude":59.91}]
                """));
        JSONObject tram = stage("tram", "3", 300);
        JSONObject trip = new JSONObject().put("sumTime", 2805).put("sumDistance", 5000)
            .put("startTime", "2026-12-27T11:17:00").put("endTime","2026-12-27T12:03:45")
            .put("stages", new JSONArray().put(walk).put(bus).put(transfer).put(tram));
        Instant requestedAt = Instant.parse("2026-12-27T08:00:00Z");
        LabRouter.Candidate candidate = LabRouter.parseTrip(trip, requestedAt, null, "bus,tram,trolley,subway");
        assertEquals(3825, candidate.duration(), 0);
        assertEquals(3825,candidate.route().timeline().stream().mapToDouble(LabTimeline.Segment::seconds).sum(),0);
        assertFalse(candidate.route().timeline().stream().anyMatch(part->part.mode().equals("other")));
        LabJourneyDetails.Leg first=candidate.route().legs().get(1),second=candidate.route().legs().get(3);
        assertEquals("11:19",LabJourneyDetails.clock(first.boardingTime()));
        assertEquals("11:58",LabJourneyDetails.clock(second.boardingTime()));
        assertEquals(1020,first.waitSeconds(),0);
        assertEquals(1230,second.waitSeconds(),0);
        assertEquals(300,first.metres(),0);
        assertEquals("55",first.stops().get(0).id());
        assertEquals("Ул. Димитрова",first.stops().get(1).displayName());
        assertTrue(first.canLoadHeadway());
        assertEquals("12:03",LabJourneyDetails.arrival(candidate.route()));
        assertTrue(LabJourneyDetails.summary(candidate.route()).contains("600 м пешком"));
        assertTrue(Double.isNaN(candidate.route().legs().get(0).waitSeconds()));
        assertTrue(candidate.route().description().contains("Пешком 2 мин → Ожидание 17 мин → Автобус 45"));
        assertTrue(candidate.route().description().contains("Переход 1 мин → Ожидание 21 мин → Трамвай 3"));
        assertEquals("walk", feature(candidate.route(), 0).getJSONObject("properties").getString("mode"));
        assertEquals("#eb5a2b", feature(candidate.route(), 3).getJSONObject("properties").getString("color"));
        assertNull(LabRouter.parseTrip(trip, requestedAt, null, "bus"));
        trip.put("sumTime",3105);
        LabRouter.Candidate residual=LabRouter.parseTrip(trip,requestedAt,null,"bus,tram");
        assertEquals(4125,residual.duration(),0);
        assertEquals(-1,residual.route().legs().get(1).boardingTime());
        assertEquals(4125,residual.route().timeline().stream().mapToDouble(LabTimeline.Segment::seconds).sum(),0);
        LabTimeline.Segment other=residual.route().timeline().get(residual.route().timeline().size()-1);
        assertEquals("other",other.mode());
        assertEquals(300,other.seconds(),0);
        assertTrue(LabJourneyDetails.summary(residual.route()).contains("Прочее 5 мин"));
        trip.put("sumTime",2805);
        trip.remove("startTime");
        LabRouter.Route partial=LabRouter.parseTrip(trip,requestedAt,null,"bus,tram").route();
        assertTrue(Double.isNaN(partial.legs().get(1).waitSeconds()));
        assertEquals(-1,partial.legs().get(1).boardingTime());
        assertTrue(LabJourneyDetails.summary(partial).contains("неполные данные"));
        assertTrue(LabJourneyDetails.summary(partial).contains("21 мин"));
        assertEquals(2805,partial.timeline().stream().mapToDouble(LabTimeline.Segment::seconds).sum(),0);
        assertFalse(partial.timeline().stream().anyMatch(part->part.mode().equals("other")));
        assertFalse(LabRouter.parseTrip(trip, requestedAt, null, "bus,tram").route().description().contains("Ожидание 17 мин"));
    }

    @Test public void invalidGeometryIsNeverReplacedWithDirectLine() throws Exception {
        JSONObject result = new JSONObject("""
            {"code":"Ok","routes":[{"duration":120,"distance":300,
            "geometry":{"type":"LineString","coordinates":[[30.3,59.9],[200,59.92]]}}]}
            """);
        try {
            LabRouter.parseRoad(result, "walk");
            fail("Invalid coordinate accepted");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("геометрию"));
        }
    }

    @Test public void metroFollowsKnownRailAndDoesNotBridgeMissingSegments() throws Exception {
        JSONObject data = new JSONObject("""
            {"lines":[{"id":"2","color":"#223af0",
              "stations":[{"coordinates":[30.31,59.9]},{"coordinates":[30.314,59.9]}],
              "geometry":{"type":"MultiLineString","coordinates":[
                [[30.31,59.9],[30.312,59.901],[30.314,59.9]],
                [[30.3101,59.9001],[30.3102,59.9001],[30.3101,59.9001]]
              ]}}]}
            """);
        List<LabRouter.Point> chord = LabRouter.points(new JSONArray("[[30.31,59.9],[30.314,59.9]]"), false);
        LabJourneyMetro metro = new LabJourneyMetro(data);
        LabJourneyMetro.Detail detailed = metro.detail("2", "", chord, null, 315);
        assertNotNull(detailed);
        assertEquals("#223af0", detailed.color());
        assertTrue(detailed.points().contains(new LabRouter.Point(30.312, 59.901)));
        data.getJSONArray("lines").getJSONObject(0).getJSONObject("geometry").put("coordinates",
            new JSONArray("[[[30.31,59.9],[30.311,59.9005]],[[30.313,59.9005],[30.314,59.9]]]"));
        assertEquals(chord, new LabJourneyMetro(data).detail("2", "", chord, null, 315).points());
    }

    private static JSONObject stage(String mode, String number, double seconds) throws Exception {
        return new JSONObject().put("type", mode).put("routeNumber", number).put("time", seconds)
            .put("distance", 300).put("path", new JSONArray("""
                [{"longitude":30.3,"latitude":59.9},{"longitude":30.31,"latitude":59.91}]
                """));
    }

    private static JSONObject feature(LabRouter.Route route, int index) throws Exception {
        return new JSONObject(route.geoJson()).getJSONArray("features").getJSONObject(index);
    }
}
