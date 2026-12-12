package app.sloi.map;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collections;

import static org.junit.Assert.*;

public final class OfflineRouteStoreTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final String TRIP = "{\"mode\":\"walk\",\"from\":[30.321,59.93],\"to\":[30.339,59.93]}";
    private static final ZoneId ZONE = ZoneId.of("Europe/Moscow");

    private OfflinePlaceStore.Source source(String revision) throws IOException {
        File file = temporary.newFile();
        Files.write(file.toPath(), new byte[]{9, 8, 7});
        return new OfflinePlaceStore.Source("test", "Петербург", file, revision, CityPackStore.PETERSBURG_BOUNDS);
    }

    private static int build(OfflinePlaceStore.Source source, File file, CityRoutingIndex.Progress progress) throws IOException {
        try (StreetGraph.Builder graph = new StreetGraph.Builder(file)) {
            graph.addSegment(303200000, 599300000, 303250000, 599300000, 100, 100, 100, 0);
            graph.addSegment(303250000, 599300000, 303350000, 599300000, 100, 100, 100, 0, true);
            graph.addSegment(303350000, 599300000, 303400000, 599300000, 100, 100, 100, 0);
            progress.update(3, 3);
            return graph.finish();
        }
    }

    private static OfflineRouteStore store(File directory, String localTime) {
        Clock clock = Clock.fixed(ZonedDateTime.parse(localTime + ":00+03:00").toInstant(), ZoneId.of("UTC"));
        return new OfflineRouteStore(directory, OfflineRouteStoreTest::build, clock);
    }

    @Test public void validRequestUsesDirectedGraphAndReloadsWithoutImporter() throws Exception {
        File directory = temporary.newFolder();
        OfflineRouteStore routes = store(directory, "2026-07-02T17:43");
        OfflinePlaceStore.Source city = source("one");
        routes.retain(Collections.singletonList(city));
        assertNull(routes.record());
        routes.ensure(city, null);
        assertEquals(4, routes.record().getInt("vertices"));
        assertEquals("test", routes.record().getString("id"));
        JSONObject result = new JSONObject(routes.plan(TRIP));
        assertEquals(4, result.getJSONArray("coordinates").length());
        assertEquals(1003, result.getDouble("distance"), 4);
        assertEquals(0, result.getDouble("startGap"), 0.01);
        assertTrue(result.getBoolean("drawbridge"));
        String bike = TRIP.replace("walk", "bicycle");
        assertTrue(new JSONObject(routes.plan(bike)).getDouble("distance") > 990);
        String backwards = bike.replace("[30.321,59.93]", "[30.3394,59.93]").replace("[30.339,59.93]", "[30.321,59.93]");
        assertThrows(IOException.class, () -> routes.plan(backwards));
        String version = routes.record().getString("version");
        routes.close();
        assertNull(routes.record());
        OfflineRouteStore cold = new OfflineRouteStore(directory, (s, f, p) -> { throw new AssertionError("unexpected rebuild"); });
        cold.retain(Collections.singletonList(city));
        cold.ensure(city, null);
        assertEquals(version, cold.record().getString("version"));
        cold.retain(Collections.emptyList());
        assertNull(cold.record());
        assertEquals(0, directory.list().length);
        assertThrows(IOException.class, () -> cold.plan(TRIP));
    }

    @Test public void validatesOriginDestinationAndProfile() throws Exception {
        OfflineRouteStore routes = store(temporary.newFolder(), "2026-12-01T17:45");
        OfflinePlaceStore.Source city = source("one");
        routes.retain(Collections.singletonList(city));
        routes.ensure(city, null);
        for (String payload : new String[]{null, "{}", TRIP.replace("walk", "transit"), TRIP.replace("30.339", "30.9"),
                TRIP.replace("30.321", "\"30.321\""), TRIP.replace("59.93", "59.93,0"), TRIP.replace("30.339", "30.321"),
                TRIP.replace("59.93", "59.97"), TRIP + " ".repeat(1025)}) {
            assertThrows(IOException.class, () -> routes.plan(payload));
        }
    }

    @Test public void cannotPublishCancelledOrReplacedGraph() throws Exception {
        File directory = temporary.newFolder();
        OfflineRouteStore routes = store(directory, "2026-07-02T17:43");
        OfflinePlaceStore.Source old = source("one"), next = source("two");
        routes.retain(Collections.singletonList(old));
        assertThrows(InterruptedIOException.class, () -> routes.ensure(old, (i, n) -> routes.cancel()));
        assertNull(routes.record());
        assertEquals(0, directory.list().length);
        routes.retain(Collections.singletonList(old));
        routes.ensure(old, null);
        String key = routes.record().getString("version");
        routes.retain(Collections.singletonList(next));
        assertNull(routes.record());
        assertThrows(IOException.class, () -> routes.ensure(old, null));
        routes.ensure(next, null);
        assertNotEquals(key, routes.record().getString("version"));
        assertEquals(1, directory.list().length);
        routes.close();
        File graph = directory.listFiles()[0];
        byte[] bytes = Files.readAllBytes(graph.toPath());
        bytes[bytes.length - 1] ^= 1;
        Files.write(graph.toPath(), bytes);
        OfflineRouteStore cold = store(directory, "2026-07-02T17:43");
        cold.retain(Collections.singletonList(next));
        assertNull(cold.record());
        cold.ensure(next, null);
        assertEquals(4, cold.record().getInt("vertices"));
    }

    @Test public void nightClosuresIncludeTravelTimeAndUsePetersburgClock() throws Exception {
        OfflinePlaceStore.Source city = source("one");
        File directory = temporary.newFolder();
        for (String date : new String[]{"2026-07-02T01:00", "2026-07-02T00:58", "2026-11-30T05:59"}) {
            OfflineRouteStore routes = store(directory, date);
            routes.retain(Collections.singletonList(city));
            routes.ensure(city, null);
            assertTrue(assertThrows(IOException.class, () -> routes.plan(TRIP)).getMessage().contains("разводка"));
            routes.close();
        }
        for (String date : new String[]{"2026-07-02T06:00", "2026-07-02T00:15", "2026-12-01T04:00"}) {
            OfflineRouteStore routes = store(directory, date);
            routes.retain(Collections.singletonList(city));
            routes.ensure(city, null);
            assertTrue(new JSONObject(routes.plan(TRIP)).getBoolean("drawbridge"));
            routes.close();
        }
        ZonedDateTime start = ZonedDateTime.of(2026, 3, 31, 23, 40, 0, 0, ZONE);
        assertFalse(OfflineRouteStore.drawbridgeWindow(start, 70 * 60));
        assertTrue(OfflineRouteStore.drawbridgeWindow(start, 80 * 60));
    }
}
