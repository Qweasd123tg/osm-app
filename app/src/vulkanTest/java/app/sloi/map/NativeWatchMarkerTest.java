package app.sloi.map;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public final class NativeWatchMarkerTest {
    private static final long NOW = 1_800_000_000_000L;
    private static final double SEED_LON = 30.31;
    private static final double SEED_LAT = 59.86;
    private static final double MOVED_LON = 30.315;
    private static final double MOVED_LAT = 59.865;
    private static final double EPS = 1e-9;

    private static VehicleWatchFeed.Request request(String id, String route, String type,
                                                     String number, String name, double lon,
                                                     double lat, String fleet, String plate) {
        return new VehicleWatchFeed.Request(id, route, type, number, name, lon, lat, fleet, plate);
    }

    private static VehicleWatchFeed.Request request() {
        return request("123", "456", "bus", "26", "Остановка", 30.33, 59.89, "001", "");
    }

    private static LabTransit.Vehicle vehicle(String id, String route, String type, String number,
                                              double lon, double lat, long observed, long received,
                                              String fleet, String plate) {
        return new LabTransit.Vehicle(type + ":" + id, route, type, number, fleet, plate,
            lon, lat, 0, observed, received, true, 0);
    }

    private static LabTransit.Vehicle seed(long observed) {
        return vehicle("123", "456", "bus", "26", SEED_LON, SEED_LAT, observed, NOW, "001", "");
    }

    private static JSONObject fix(VehicleWatchFeed.Request watch, long observed, long now,
                                  double lon, double lat, String fleet, String plate) {
        var position = new VehicleWatchFeed.Position(observed, now - observed, 500, true,
            lon, lat, fleet, plate);
        return position.mapPosition(watch.withNumbers(position), now);
    }

    @Test public void markerExpiresAfterFortySecondsWithoutNewReport() {
        var marker = new NativeWatchMarker(request(), seed(NOW), NOW);
        assertNotNull(marker.fresh(NOW + 39_999));
        assertNull(marker.fresh(NOW + 40_000));
        assertEquals(SEED_LON, marker.longitude(), EPS);
        assertEquals(SEED_LAT, marker.latitude(), EPS);
    }

    @Test public void markerExpiresWhenReportReachesSixtySeconds() {
        var marker = new NativeWatchMarker(request(), seed(NOW - 50_000), NOW);
        assertNotNull(marker.fresh(NOW + 9_999));
        assertNull(marker.fresh(NOW + 10_000));
    }

    @Test public void duplicateReportsFromBothSourcesCannotExtendExpiry() {
        var watch = request();
        var marker = new NativeWatchMarker(watch, seed(NOW), NOW);

        long pollTime = NOW + 25_000;
        var repeatedVehicle = vehicle("123", "456", "bus", "26", SEED_LON, SEED_LAT,
            NOW, pollTime, "001", "");
        marker.accept(repeatedVehicle, pollTime);
        marker.accept(fix(watch, NOW, pollTime, SEED_LON, SEED_LAT, "001", ""), pollTime);

        assertNotNull(marker.fresh(NOW + 39_999));
        assertNull(marker.fresh(NOW + 40_000));
        marker.accept(repeatedVehicle, NOW + 41_000);
        marker.accept(fix(watch, NOW, NOW + 41_000, SEED_LON, SEED_LAT, "001", ""), NOW + 41_000);
        assertNull(marker.fresh(NOW + 41_000));
    }

    @Test public void staleSeedRetainsSearchAnchorWithoutDrawingMarker() {
        var marker = new NativeWatchMarker(request(), seed(NOW - 60_000), NOW);
        assertNull(marker.fresh(NOW));
        assertEquals(SEED_LON, marker.longitude(), EPS);
        assertEquals(SEED_LAT, marker.latitude(), EPS);

        long pollTime = NOW + 1_000;
        assertTrue(marker.accept(fix(request(), pollTime, pollTime, MOVED_LON, MOVED_LAT, "001", ""),
            pollTime));
        assertNotNull(marker.fresh(pollTime));
        assertEquals(MOVED_LON, marker.longitude(), EPS);
        assertEquals(MOVED_LAT, marker.latitude(), EPS);
    }

    @Test public void mismatchedVehiclesAndReportsDoNotReplaceSelectedPosition() {
        var marker = new NativeWatchMarker(request(), seed(NOW), NOW);
        long pollTime = NOW + 10_000;
        String[][] mismatches = {
            {"999", "456", "bus", "26"},
            {"123", "999", "bus", "26"},
            {"123", "456", "tram", "26"},
            {"123", "456", "bus", "99"},
        };
        for (String[] mismatch : mismatches) {
            var differentVehicle = vehicle(mismatch[0], mismatch[1], mismatch[2], mismatch[3],
                MOVED_LON, MOVED_LAT, pollTime, pollTime, "002", "");
            assertFalse(marker.accept(differentVehicle, pollTime));

            var differentWatch = request(mismatch[0], mismatch[1], mismatch[2], mismatch[3],
                "Остановка", 30.33, 59.89, "002", "");
            assertFalse(marker.accept(fix(differentWatch, pollTime, pollTime,
                MOVED_LON, MOVED_LAT, "002", ""), pollTime));
        }
        assertEquals(SEED_LON, marker.longitude(), EPS);
        assertEquals(SEED_LAT, marker.latitude(), EPS);
        assertEquals(NOW, marker.fresh(pollTime).optLong("observedAt"));
    }

    @Test public void newlyObservedPositionUpdatesCoordinatesNumbersAndExpiry() {
        var watch = request();
        var marker = new NativeWatchMarker(watch, seed(NOW), NOW);
        long pollTime = NOW + 25_000;
        var report = fix(watch, pollTime, pollTime, MOVED_LON, MOVED_LAT, "002", "А001ВС198");
        assertTrue(marker.accept(report, pollTime));

        JSONObject fresh = marker.fresh(NOW + 50_000);
        assertNotNull(fresh);
        assertEquals(MOVED_LON, marker.longitude(), EPS);
        assertEquals(MOVED_LAT, marker.latitude(), EPS);
        assertEquals(MOVED_LON, fresh.optJSONArray("coordinates").optDouble(0), EPS);
        assertEquals(MOVED_LAT, fresh.optJSONArray("coordinates").optDouble(1), EPS);
        assertEquals("002", fresh.optString("fleetNumber"));
        assertEquals("А001ВС198", fresh.optString("plateNumber"));
        assertEquals(pollTime, fresh.optLong("observedAt"));
        assertFalse(marker.accept(seed(NOW), NOW + 51_000));
        assertEquals(MOVED_LON, marker.longitude(), EPS);
        assertEquals(MOVED_LAT, marker.latitude(), EPS);
        assertNull(marker.fresh(pollTime + 40_000));
    }

    @Test public void freshLiveLayerPositionUpdatesSelectedMarker() {
        var marker = new NativeWatchMarker(request(), seed(NOW), NOW);
        long received = NOW + 10_000;
        var next = vehicle("123", "456", "bus", "26", MOVED_LON, MOVED_LAT,
            received - 500, received, "003", "А002ВС198");
        assertTrue(marker.accept(next, received));
        JSONObject fresh = marker.fresh(received);
        assertNotNull(fresh);
        assertEquals(MOVED_LON, marker.longitude(), EPS);
        assertEquals(MOVED_LAT, marker.latitude(), EPS);
        assertEquals("003", fresh.optString("fleetNumber"));
        assertEquals("А002ВС198", fresh.optString("plateNumber"));
    }

    @Test public void matchingObservationAllowsIdentityNumberUpdatesOnly() {
        var marker = new NativeWatchMarker(request(), seed(NOW), NOW);

        assertTrue(marker.matches(request("123", "456", "bus", "26",
            "Остановка", 30.33, 59.89, "002", "А001ВС198")));
        assertFalse(marker.matches(request("123", "456", "bus", "26",
            "Другая остановка", 30.33, 59.89, "001", "")));
        assertFalse(marker.matches(request("123", "456", "bus", "26",
            "Остановка", 30.32, 59.89, "001", "")));
        assertFalse(marker.matches(request("999", "456", "bus", "26",
            "Остановка", 30.33, 59.89, "001", "")));
        assertFalse(marker.matches(request("123", "999", "bus", "26",
            "Остановка", 30.33, 59.89, "001", "")));
        assertFalse(marker.matches(request("123", "456", "tram", "26",
            "Остановка", 30.33, 59.89, "001", "")));
        assertFalse(marker.matches(request("123", "456", "bus", "99",
            "Остановка", 30.33, 59.89, "001", "")));
        assertNotNull(marker.fresh(NOW));
    }
}
