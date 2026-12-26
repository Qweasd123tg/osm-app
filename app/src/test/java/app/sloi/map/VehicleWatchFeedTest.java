package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.function.Function;

import static org.junit.Assert.*;

public final class VehicleWatchFeedTest {
    private static final long NOW = Instant.parse("2026-11-17T13:22:30Z").toEpochMilli();

    private static JSONObject input() throws JSONException {
        return new JSONObject().put("vehicleId", "123").put("routeId", "1278").put("type", "bus")
            .put("number", "49").put("name", "Остановка").put("coordinates", new JSONArray().put(30.33).put(59.93));
    }

    private static JSONObject row(String id, String route, String type, String number, long time, double longitude) throws JSONException {
        return new JSONObject().put("VehicleId", id).put("RouteId", route).put("TransportType", type)
            .put("RouteShortName", number).put("DateTime", Instant.ofEpochMilli(time).toString())
            .put("Location", new JSONObject().put("Longitude", longitude).put("Latitude", 59.93));
    }

    @Test public void matchesOnlySelectedVehicleRouteAndType() throws Exception {
        var watch = VehicleWatchFeed.Request.parse(input());
        var rows = new JSONArray().put(row("999", "1278", "bus", "49", NOW, 30.33))
            .put(row("123", "1278", "trolley", "49", NOW, 30.33));
        assertNull(VehicleWatchFeed.latest(watch, rows, NOW));
        rows.put(row("123", "999", "bus", "49", NOW, 30.33));
        assertFalse(VehicleWatchFeed.latest(watch, rows, NOW).near(Long.MIN_VALUE));
        watch = VehicleWatchFeed.Request.parse(input().put("routeId", ""));
        assertTrue(VehicleWatchFeed.latest(watch, rows, NOW).near(Long.MIN_VALUE));
        rows.put(row("123", "999", "bus", "50", NOW + 1, 30.33));
        assertFalse(VehicleWatchFeed.latest(watch, rows, NOW).near(Long.MIN_VALUE));
    }

    @Test public void correctsMoscowWallTimeAndRejectsStaleAndReplayedPositions() throws Exception {
        var watch = VehicleWatchFeed.Request.parse(input());
        var rows = new JSONArray().put(row("123", "1278", "bus", "49", NOW + 3 * 3_600_000L - 10_000, 30.33));
        var latest = VehicleWatchFeed.latest(watch, rows, NOW);
        assertEquals(NOW - 10_000, latest.observedAt());
        assertTrue(latest.near(Long.MIN_VALUE));
        assertFalse(latest.near(latest.observedAt()));
        rows = new JSONArray().put(row("123", "1278", "bus", "49", NOW - 61_000, 30.33));
        assertFalse(VehicleWatchFeed.latest(watch, rows, NOW).near(Long.MIN_VALUE));
        rows = new JSONArray().put(row("123", "1278", "bus", "49", NOW - 301_000, 30.33));
        assertNull(VehicleWatchFeed.latest(watch, rows, NOW));
    }

    @Test public void choosesNewestReportAndUsesActualRadius() throws Exception {
        var watch = VehicleWatchFeed.Request.parse(input());
        var rows = new JSONArray().put(row("123", "1278", "bus", "49", NOW - 10_000, 30.33))
            .put(row("123", "1278", "bus", "49", NOW, 30.338));
        var latest = VehicleWatchFeed.latest(watch, rows, NOW);
        assertEquals(NOW, latest.observedAt());
        assertTrue(latest.distance() > VehicleWatchFeed.RADIUS_METRES);
        assertFalse(latest.near(Long.MIN_VALUE));
        rows.put(row("123", "1278", "bus", "49", NOW, 30.33));
        assertFalse(VehicleWatchFeed.latest(watch, rows, NOW).near(Long.MIN_VALUE));
    }

    @Test public void reusesRawTimestampsWithoutSharingPageClockCorrection() throws Exception {
        var watch = VehicleWatchFeed.Request.parse(input());
        String utc = Instant.ofEpochMilli(NOW).toString();
        String local = Instant.ofEpochMilli(NOW + 3 * 3_600_000L).toString();
        JSONArray rows = new JSONArray();
        for (int i = 0; i < 1000; i++) {
            JSONObject fix = row(String.valueOf(i), "1278", "bus", "49", NOW, 30.33);
            fix.put("DateTime", i < 800 ? local : i < 900 ? utc : "invalid time");
            rows.put(fix);
        }
        class TimestampCache extends HashMap<String, Long> {
            int parses;
            @Override public Long computeIfAbsent(String key, Function<? super String, ? extends Long> mapping) {
                return super.computeIfAbsent(key, timestamp -> { parses++; return mapping.apply(timestamp); });
            }
        }
        TimestampCache cache = new TimestampCache();
        var position = VehicleWatchFeed.latest(watch, rows, NOW, cache);
        assertTrue(position.near(Long.MIN_VALUE));
        assertEquals(NOW, position.observedAt());
        assertEquals(3, cache.parses);

        // A smaller refinement with UTC votes must choose its own offset.
        JSONArray refined = new JSONArray().put(row("1", "1278", "bus", "49", NOW, 30.33))
            .put(row("2", "1278", "bus", "49", NOW, 30.33))
            .put(row("123", "1278", "bus", "49", NOW, 30.338))
            .put(row("123", "1278", "bus", "49", NOW, 30.33).put("DateTime", local));
        var refinedPosition = VehicleWatchFeed.latest(watch, refined, NOW, cache);
        assertEquals(NOW, refinedPosition.observedAt());
        assertFalse(refinedPosition.near(Long.MIN_VALUE));
        assertEquals(3, cache.parses);
        assertEquals(refinedPosition, VehicleWatchFeed.latest(watch, refined, NOW));
    }

    @Test public void keepsIdentityNormalizationAndNumberValidation() throws Exception {
        var watch = VehicleWatchFeed.Request.parse(input().put("type", "tram")
            .put("vehicleId", "  A\u202f\u2003 123  ").put("number", "45 А"));
        JSONArray rows = new JSONArray().put(row("\tA\u00a0123  ", " 1278 ", "tram", "45\u2009а", NOW, 30.33)
            .put("VehicleLabel", " \u2002 1234").put("LicencePlate", "А001\u00a0\u2002ВВ178"));
        var fix = VehicleWatchFeed.latest(watch, rows, NOW);
        assertTrue(fix.near(Long.MIN_VALUE));
        // trim() runs before whitespace normalization, including for Unicode
        // spaces at the boundaries. Keep the same normalized result.
        assertEquals(" 1234", fix.fleetNumber());
        assertEquals("А001 ВВ178", fix.plateNumber());
        rows.getJSONObject(0).put("VehicleLabel", "AB\u0001CD").put("LicencePlate", "X\u007fZ");
        fix = VehicleWatchFeed.latest(watch, rows, NOW);
        assertEquals("", fix.fleetNumber());
        assertEquals("", fix.plateNumber());
    }

    @Test public void decodesOnlyUsedBytesAndRejectsMalformedUtf8() throws Exception {
        var page = new VehicleWatchFeed.PageBuffer();
        byte[] valid = "[\"Трамвай 🚋\",123]".getBytes(StandardCharsets.UTF_8);
        for (byte value : valid) page.write(value);
        assertEquals("Трамвай 🚋", page.decode().getString(0));
        assertEquals(123, page.decode().getInt(1));
        assertEquals(valid.length, page.size());
        page.reset();
        page.write('[');
        page.write('"');
        page.write(0xe0);
        page.write('"');
        page.write(']');
        try { page.decode(); fail("Accepted malformed UTF-8"); }
        catch (CharacterCodingException expected) {}
    }

    @Test public void preservesFleetAndRegistrationInWatchAndFreshMarker() throws Exception {
        var watch = VehicleWatchFeed.Request.parse(input().put("fleetNumber", "7052").put("plateNumber", "Р677ТО198"));
        assertEquals("7052", watch.fleetNumber());
        assertEquals("Р677ТО198", watch.plateNumber());
        assertEquals(watch, VehicleWatchFeed.Request.parse(watch.json()));
        assertEquals("Автобус 49 · борт № 7052 · госномер Р677ТО198", watch.title());

        var olderWatch = VehicleWatchFeed.Request.parse(input());
        var rows = new JSONArray().put(row("123", "1278", "bus", "49", NOW - 50_000, 30.338)
            .put("VehicleLabel", "7052").put("LicencePlate", "Р677ТО198"));
        var latest = VehicleWatchFeed.latest(olderWatch, rows, NOW);
        var updated = olderWatch.withNumbers(latest);
        assertEquals(watch, updated);
        JSONObject marker = latest.mapPosition(updated, NOW);
        assertEquals("7052", marker.getString("fleetNumber"));
        assertEquals("Р677ТО198", marker.getString("plateNumber"));
        assertEquals(NOW + 10_000, marker.getLong("expiresAt"));
        assertEquals(30.338, marker.getJSONArray("coordinates").getDouble(0), 0);
        assertNull(VehicleWatchFeed.latest(updated, rows, NOW + 10_000).mapPosition(updated, NOW + 10_000));

        var tram = VehicleWatchFeed.Request.parse(input().put("type", "tram").put("number", "45"));
        var tramRows = new JSONArray().put(row("123", "1278", "tram", "45", NOW, 30.33)
            .put("VehicleLabel", "5555").put("LicencePlate", "5555"));
        tram = tram.withNumbers(VehicleWatchFeed.latest(tram, tramRows, NOW));
        assertEquals("5555", tram.fleetNumber());
        assertEquals("", tram.plateNumber());
        assertFalse(tram.json().has("plateNumber"));

        var trolley = VehicleWatchFeed.Request.parse(input().put("type", "trolley").put("number", "10"));
        var trolleyRows = new JSONArray().put(row("123", "1278", "trolley", "10", NOW, 30.33)
            .put("VehicleLabel", "4321").put("LicencePlate", "А123ВС178"));
        trolley = trolley.withNumbers(VehicleWatchFeed.latest(trolley, trolleyRows, NOW));
        assertEquals("Троллейбус 10 · борт № 4321 · госномер А123ВС178", trolley.title());
    }

    @Test public void rejectsInvalidRequest() throws Exception {
        for (JSONObject invalid : new JSONObject[] {
            input().put("vehicleId", ""), input().put("routeId", "1e4"), input().put("number", "1234567890123"),
            input().put("type", "subway"), input().put("name", "Точка\nНазначения"),
            input().put("coordinates", new JSONArray().put(0).put(0))
        }) {
            try {
                VehicleWatchFeed.Request.parse(invalid);
                fail("Accepted invalid request " + invalid);
            } catch (JSONException expected) {}
        }
    }
}
