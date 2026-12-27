package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.time.Instant;

import static org.junit.Assert.*;

public final class VehicleWatchLocatorTest {
    private static final long NOW = Instant.parse("2026-11-17T13:22:30Z").toEpochMilli();
    private static final VehicleWatchFeed.Request WATCH = new VehicleWatchFeed.Request(
        "123", "1278", "bus", "49", "Остановка", 30.33, 59.93, "", "");

    private static JSONObject row(String id, String route, String type, String number,
                                  long time, double longitude) throws Exception {
        return new JSONObject().put("VehicleId", id).put("RouteId", route).put("TransportType", type)
            .put("RouteShortName", number).put("DateTime", Instant.ofEpochMilli(time).toString())
            .put("Location", new JSONObject().put("Longitude", longitude).put("Latitude", 59.93));
    }

    private static VehicleWatchFeed.Position select(JSONArray data) {
        return VehicleWatchLocator.select(WATCH, new VehicleWatchFeed.Page(data, NOW, 0));
    }

    @Test public void locatesExactWatchedVehicleEvenFarFromDestination() throws Exception {
        JSONArray rows = new JSONArray()
            .put(row("999", "1278", "bus", "49", NOW, 30.33))
            .put(row("123", "1278", "tram", "49", NOW, 30.33))
            .put(row("123", "1278", "bus", "49", NOW - 10_000, 30.36)
                .put("VehicleLabel", "7052").put("LicencePlate", "Р677ТО198"));
        var fix = select(rows);
        assertNotNull(fix);
        assertEquals(30.36, fix.longitude(), 0);
        assertTrue(fix.distance() > VehicleWatchFeed.RADIUS_METRES);
        assertFalse(fix.near(Long.MIN_VALUE));
        var mapPosition = fix.mapPosition(WATCH.withNumbers(fix), NOW);
        assertEquals("7052", mapPosition.getString("fleetNumber"));
        assertEquals("Р677ТО198", mapPosition.getString("plateNumber"));
    }

    @Test public void rejectsStaleChangedRouteOrConflictingReports() throws Exception {
        assertNull(select(new JSONArray().put(row("123", "1278", "bus", "49", NOW - 60_000, 30.36))));
        assertNull(select(new JSONArray().put(row("123", "1278", "tram", "49", NOW, 30.36))));
        assertNull(select(new JSONArray().put(row("999", "1278", "bus", "49", NOW, 30.36))));
        JSONArray rows = new JSONArray().put(row("123", "1278", "bus", "49", NOW - 10_000, 30.36));
        rows.put(row("123", "9999", "bus", "49", NOW, 30.36));
        assertNull(select(rows));
        rows = new JSONArray().put(row("123", "1278", "bus", "49", NOW - 10_000, 30.36));
        rows.put(row("123", "1278", "bus", "50", NOW, 30.36));
        assertNull(select(rows));
        rows = new JSONArray().put(row("123", "1278", "bus", "49", NOW, 30.36));
        rows.put(row("123", "1278", "bus", "49", NOW, 30.35));
        assertNull(select(rows));
    }

    @Test public void rejectsSaturatedPagesEvenWhenTheyContainTheWatchedVehicle() throws Exception {
        JSONArray rows = new JSONArray().put(row("123", "1278", "bus", "49", NOW, 30.36));
        for (int i = 1; i < VehicleWatchFeed.PAGE_LIMIT - 1; i++) rows.put(JSONObject.NULL);
        assertNotNull(select(rows));
        rows.put(JSONObject.NULL);
        assertNull(select(rows));
    }

    @Test public void skipsLookupWhenNoValidPositionIsAvailable() throws Exception {
        assertNull(VehicleWatchLocator.locate(WATCH, Double.NaN, 59.93));
        assertNull(VehicleWatchLocator.locate(WATCH, 0.0, 0.0));
        assertNull(VehicleWatchLocator.locate(WATCH, 30.33, Double.POSITIVE_INFINITY));
    }
}
