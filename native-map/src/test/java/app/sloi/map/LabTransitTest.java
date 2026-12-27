package app.sloi.map;

import static org.junit.Assert.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;

public class LabTransitTest {
    @Test public void shortLineCaptionPreservesTheWholeServiceNumber() {
        assertEquals("45",LabTransit.numberCaption("Трамвай 45"));
        assertEquals("К-12А",LabTransit.numberCaption("Автобус К-12А"));
        assertEquals("9Б",LabTransit.numberCaption("Троллейбус 9Б"));
        assertEquals("Линия М1",LabTransit.numberCaption("Линия М1"));
    }

    private static final long NOW = Instant.parse("2026-12-27T07:59:00Z").toEpochMilli();
    private static final LabTransit.Bounds CENTER = new LabTransit.Bounds(30.30, 59.90, 30.40, 60.00);

    @Test public void stopDisplayNamesKeepBoardingRestrictionsAndRawIdentity() {
        String original="Конечная станция «Ст. метро Купчино» (посадки нет)";
        LabTransit.Stop stop=new LabTransit.Stop(original,30.0,59.0);
        assertEquals("Ст. метро Купчино (посадки нет)",stop.displayName());
        assertEquals(original,stop.name());
        assertEquals("Малая Балканская ул.",LabTransit.displayName("МАЛАЯ БАЛКАНСКАЯ УЛ."));
        assertEquals("ЦПКиО",LabTransit.displayName("ЦПКИО"));
        assertEquals("Метро «Лесная»",LabTransit.displayName("Ст. метро \"Лесная\""));
    }

    private JSONObject vehicle(int id, String type, String time, double lon, double lat) throws Exception {
        return new JSONObject().put("VehicleId", id).put("TransportType", type).put("RouteId", 1105)
            .put("RouteShortName", "6").put("Direction", 53).put("DateTime", time)
            .put("Location", new JSONObject().put("Latitude", lat).put("Longitude", lon));
    }

    @Test public void vehiclePopupDistinguishesCourseDirectionAndClockCorrection() throws Exception {
        JSONArray data = new JSONArray()
            .put(vehicle(1,"tram","2026-12-27T10:58:30Z",30.34,59.92).put("RouteDirection",1))
            .put(vehicle(2,"tram","2026-12-27T10:58:00Z",30.36,59.94).put("RouteDirection",0))
            .put(vehicle(3,"bus","2026-12-27T10:58:15Z",30.38,59.94));
        List<LabTransit.Vehicle> vehicles = LabTransit.parseVehicles(data,CENTER,NOW,new HashMap<>());
        assertEquals(3,vehicles.size());
        assertFalse(vehicles.get(0).confirmed());
        assertEquals(53,vehicles.get(0).bearing(),0);
        assertEquals(2,vehicles.get(0).direction());
        assertEquals(1,vehicles.get(1).direction());
        assertEquals(0,vehicles.get(2).direction());
        LabTransit.Line line = new LabTransit.Line("6","",List.of(),List.of(
            new LabTransit.Direction(1,"Туда","",List.of()),new LabTransit.Direction(2,"Обратно","",List.of())));
        assertEquals(1,LabMobility.directionIndex(line,vehicles.get(0).direction()));
        assertEquals(0,LabMobility.directionIndex(line,0));
        assertEquals(0,LabMobility.directionIndex(null,2));
    }

    @Test public void freshPositionsAndNumbersAreDeduplicatedByTypedIdentity() throws Exception {
        JSONArray data = new JSONArray()
            .put(vehicle(12, "tram", "2026-12-27T07:58:50Z", 30.33, 59.95)
                .put("VehicleLabel", "3138").put("LicencePlate", "3138"))
            .put(vehicle(12, "bus", "2026-12-27T07:58:40Z", 30.34, 59.95)
                .put("VehicleLabel", "601").put("LicencePlate", "А123ВС")
                .put("Direction", -1))
            .put(vehicle(12, "tram", "2026-12-27T07:58:20Z", 30.31, 59.95))
            .put(vehicle(12, "tram", "2026-12-27T07:50:20Z", 30.36, 59.95))
            .put(vehicle(13, "trolley", "2026-12-27T08:00:01Z", 30.36, 59.95))
            .put(vehicle(14, "tram", "2026-12-27T07:58:50Z", 30.10, 59.95))
            .put(vehicle(15, "other", "2026-12-27T07:58:50Z", 30.34, 59.95))
            .put(vehicle(16, "trolley", "2026-12-27T07:58:50Z", 30.37, 59.95)
                .put("LicencePlate", "4001"));

        List<LabTransit.Vehicle> result = LabTransit.parseVehicles(data, CENTER, NOW, new HashMap<>());
        assertEquals(3, result.size());
        LabTransit.Vehicle tram = result.get(0), bus = result.get(1), trolley = result.get(2);
        assertEquals("tram:12", tram.id());
        assertEquals("1105", tram.routeId());
        assertEquals(30.33, tram.lon(), 0.00001);
        assertEquals(53, tram.bearing(), 0);
        assertEquals("3138", tram.fleet());
        assertEquals("", tram.plate());
        assertEquals("bus:12", bus.id());
        assertEquals("601", bus.fleet());
        assertEquals("А123ВС", bus.plate());
        assertTrue(Double.isNaN(bus.bearing()));
        assertEquals("4001", trolley.fleet());
        assertEquals("", trolley.plate());
    }

    @Test public void inferredMoscowOffsetUsesOnlyRecentSamples() throws Exception {
        JSONArray data = new JSONArray()
            .put(vehicle(1, "tram", "2026-12-27T10:58:50Z", 30.33, 59.95))
            .put(vehicle(2, "tram", "2026-12-27T08:50:20Z", 30.36, 59.95));
        List<LabTransit.Vehicle> result = LabTransit.parseVehicles(data, CENTER, NOW, new HashMap<>());
        assertEquals(1, result.size());
        assertEquals(NOW - 10_000L, result.get(0).observedAt());
        assertTrue(LabTransit.parseVehicles(new JSONArray().put(data.getJSONObject(1)), CENTER, NOW,
            new HashMap<>()).isEmpty());
    }

    @Test public void viewportClampsCanonicalBoundsAndWorldCopies() {
        LabTransit.Bounds direct = LabTransit.Bounds.coverage(29, 59, 30.4, 60);
        assertEquals(new LabTransit.Bounds(29.3, 59.45, 30.4, 60), direct);
        LabTransit.Bounds repeated = LabTransit.Bounds.coverage(389, 59, 390.4, 60);
        assertEquals(direct.west(), repeated.west(), 1e-9);
        assertEquals(direct.east(), repeated.east(), 1e-9);
        assertNull(LabTransit.Bounds.coverage(-50, 20, -40, 30));
        assertEquals("30.40000,60.00000,29.30000,59.45000", direct.bbox());
    }

    private JSONObject item(int order, String shape, int from, int to,
                            double lon0, double lat0, double lon1, double lat1) throws Exception {
        return new JSONObject().put("Order", order).put("Shape", shape).put("StartStopId", from)
            .put("StartStopName", "Остановка " + from).put("StartStopLongitude", lon0).put("StartStopLatitude", lat0)
            .put("FinishStopId", to).put("FinishStopName", "Остановка " + to)
            .put("FinishStopLongitude", lon1).put("FinishStopLatitude", lat1);
    }

    private JSONObject direction(int id, JSONObject... items) throws Exception {
        JSONArray rows = new JSONArray();
        for (JSONObject item : items) rows.put(item);
        return new JSONObject().put("Direction", id).put("Items", rows);
    }

    private JSONObject route(JSONObject... directions) throws Exception {
        JSONArray rows = new JSONArray();
        for (JSONObject direction : directions) rows.put(direction);
        return new JSONObject().put("RouteId", 1105).put("Number", "6")
            .put("TransportType", "tram").put("Directions", rows);
    }

    @Test public void historyRestoresPlatformEvenWithSameNameInTheOtherDirection() throws Exception {
        JSONObject a=item(1,"30.30 59.95, 30.31 59.95",1,2,30.30,59.95,30.31,59.95);
        JSONObject b=item(1,"30.31 59.95, 30.30 59.95",2,3,30.31,59.95,30.30,59.95)
            .put("FinishStopName","Остановка 1");
        LabTransit.Line line=LabTransit.parseLine(route(direction(1,a),direction(2,b)),"1105");
        LabMobility.LineFocus focus=LabMobility.lineFocus(line,"3",0);
        assertEquals(1,focus.directionIndex());
        assertEquals("3",focus.stop().id());
        assertEquals("Остановка 1",focus.stop().name());
        assertEquals(1,LabMobility.lineFocus(line,"2",2).directionIndex());
        assertEquals(0,LabMobility.lineFocus(line,"2",1).directionIndex());
        assertEquals(1,LabMobility.lineFocus(line,"404",2).directionIndex());
        assertNull(LabMobility.lineFocus(line,"404",2).stop());
        assertNull(LabMobility.lineFocus(line,"",0).stop());
        assertNull(LabMobility.lineFocus(null,"3",0).stop());
        assertEquals(focus.stop(),LabMobility.lineFocus(
            new LabTransit.Line("Линия","",line.stops()),"3",0).stop());
    }

    @Test public void routeOrdersSegmentsJoinsCommonEndpointsAndKeepsGaps() throws Exception {
        JSONObject first = item(1, "30.30 59.95, 30.31 59.95, 30.32 59.95", 1, 2, 30.30, 59.95, 30.32, 59.95);
        JSONObject second = item(2, "30.320001 59.95, 30.33 59.95", 2, 3, 30.320001, 59.95, 30.33, 59.95);
        JSONObject gap = item(3, "", 3, 4, 30.33, 59.95, 30.34, 59.95);
        JSONObject after = item(4, "30.34 59.95, 30.35 59.95", 4, 5, 30.34, 59.95, 30.35, 59.95);
        JSONObject reverse = item(1, "30.35 59.95, 30.30 59.95", 5, 1, 30.35, 59.95, 30.30, 59.95);
        LabTransit.Line line = LabTransit.parseLine(route(direction(1, after, first, gap, second),
            direction(2, reverse)), "1105");
        assertEquals("Трамвай 6", line.name());
        assertEquals(5, line.stops().size());
        JSONArray features = new JSONObject(line.geoJson()).getJSONArray("features");
        assertEquals(3, features.length());
        JSONObject merged = features.getJSONObject(0);
        assertEquals("#eb5a2b", merged.getJSONObject("properties").getString("color"));
        JSONArray points = merged.getJSONObject("geometry").getJSONArray("coordinates");
        assertEquals(4, points.length());
        assertEquals(30.32, points.getJSONArray(2).getDouble(0), 0);
        assertEquals(2, features.getJSONObject(1).getJSONObject("geometry").getJSONArray("coordinates").length());
        assertEquals(2, features.getJSONObject(2).getJSONObject("properties").getInt("direction"));
        assertEquals(2,line.directions().size());
        assertEquals(1,line.directions().get(0).id());
        assertEquals(5,line.directions().get(0).stops().size());
        assertEquals(2,line.directions().get(1).stops().size());
        JSONArray reverseFeatures=new JSONObject(line.directions().get(1).geoJson()).getJSONArray("features");
        assertEquals(1,reverseFeatures.length());
        assertEquals(2,reverseFeatures.getJSONObject(0).getJSONObject("properties").getInt("direction"));
        assertEquals(line.directions().get(1).stops().get(1).name(),line.directions().get(1).terminal());
        assertThrows(IOException.class, () -> LabTransit.parseLine(route(direction(1, first)), "1000"));
    }

    @Test public void routeRemovesConfirmedStopConnectorButKeepsPlatform() throws Exception {
        JSONObject inbound = item(1, "30.3000 59.95, 30.3005 59.95, 30.3005 59.9501",
            1, 2, 30.3000, 59.95, 30.3005, 59.9501);
        JSONObject outbound = item(2, "30.3005 59.9501, 30.3005 59.95, 30.3010 59.95",
            2, 3, 30.3005, 59.9501, 30.3010, 59.95);
        LabTransit.Line line = LabTransit.parseLine(route(direction(1, inbound, outbound)), "1105");
        JSONArray points = new JSONObject(line.geoJson()).getJSONArray("features").getJSONObject(0)
            .getJSONObject("geometry").getJSONArray("coordinates");
        assertEquals(3, points.length());
        assertEquals(59.95, points.getJSONArray(1).getDouble(1), 0);
        assertEquals(59.9501, line.stops().get(1).lat(), 0);
    }

    @Test public void directionKeepsRepeatVisitOnLoop() throws Exception {
        JSONObject there=item(1,"30.30 59.95, 30.31 59.95",1,2,30.30,59.95,30.31,59.95);
        JSONObject back=item(2,"30.31 59.95, 30.30 59.95",2,1,30.31,59.95,30.30,59.95);
        LabTransit.Line line=LabTransit.parseLine(route(direction(1,there,back)).put("Circular",true),"1105");
        assertTrue(line.circular());
        assertEquals(2,line.stops().size());
        assertEquals(3,line.directions().get(0).stops().size());
        assertEquals(line.directions().get(0).stops().get(0),line.directions().get(0).stops().get(2));
    }
}
