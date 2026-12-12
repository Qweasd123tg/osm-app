package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class GtfsCatalogTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    private Map<String, String> tables() {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("routes.txt", "\ufeffroute_id,transport_type,route_short_name,circular\r\n"
                + "1135,tram,45,0\r\n2313,trolley,126,1\r\n");
        data.put("stops.txt", "stop_id,stop_name,stop_lat,stop_lon\n"
                + "11,\"Метро, \"\"Восток\"\"\",59.95,30.35\n12,Парк,59.96,30.36\n13,Мост,59.97,30.37\n");
        data.put("trips.txt", "trip_id,route_id,direction_id,shape_id\n"
                + "90,1135,0,track-7\n91,1135,1,track-8\n92,1135,0,track-7\n93,2313,0,track-9\n");
        data.put("stop_times.txt", "trip_id,stop_sequence,stop_id,shape_id\n"
                + "90,2,13,stage-b\n90,0,11,\n90,1,12,stage-a\n91,0,13,\n91,1,12,stage-c\n"
                + "92,0,11,\n92,1,12,stage-a\n93,0,11,\n93,1,12,stage-a");
        data.put("shapes.txt", "shape_id,shape_pt_sequence,shape_pt_lon,shape_pt_lat\n"
                + "stage-a,0,30.35,59.95\nstage-a,1,30.355,59.951\nstage-a,2,30.36,59.96\n"
                + "stage-b,0,30.36,59.96\nstage-b,1,30.37,59.97\n"
                + "stage-c,0,30.37,59.97\nstage-c,1,30.36,59.96");
        return data;
    }

    private File zip(Map<String, String> data) throws IOException {
        File file = temporary.newFile();
        try (ZipOutputStream output = new ZipOutputStream(new FileOutputStream(file))) {
            for (Map.Entry<String, String> entry : data.entrySet()) {
                output.putNextEntry(new ZipEntry(entry.getKey()));
                output.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        return file;
    }

    private JSONObject json(File directory, String name) throws Exception {
        return new JSONObject(new String(Files.readAllBytes(new File(directory, name).toPath()), StandardCharsets.UTF_8));
    }

    @Test public void preservesRealStagesStopOrderDirectionAndQuotedNames() throws Exception {
        File output = temporary.newFolder();
        ArrayList<Integer> progress = new ArrayList<>();
        GtfsCatalog.Stats result = GtfsCatalog.build(zip(tables()), output, () -> false, progress::add);
        assertEquals(2, result.routes);
        assertEquals(3, result.directions);
        assertEquals(3, result.stops);
        assertEquals(0, (int) progress.get(0));
        assertEquals(100, (int) progress.get(progress.size() - 1));
        for (int i = 1; i < progress.size(); i++) assertTrue(progress.get(i) > progress.get(i - 1));
        JSONObject index = json(output, "index.json");
        assertEquals("Метро, \"Восток\"", index.getJSONObject("stops").getJSONArray("11").getString(0));
        JSONObject route = index.getJSONArray("routes").getJSONObject(0);
        assertEquals("1135", route.get("id"));
        assertEquals("45", route.get("number"));
        assertEquals("[\"11\",\"12\",\"13\"]", route.getJSONArray("directions").getJSONObject(0).getJSONArray("stops").toString());
        JSONArray directions = json(output, "1135.json").getJSONArray("Directions");
        assertEquals(2, directions.getJSONObject(1).getInt("Direction"));
        JSONObject item = directions.getJSONObject(0).getJSONArray("Items").getJSONObject(0);
        assertEquals(11, item.getInt("StartStopId"));
        assertEquals(12, item.getInt("FinishStopId"));
        assertEquals("30.35 59.95,30.355 59.951,30.36 59.96", item.getString("Shape"));
        assertTrue(json(output, "2313.json").getBoolean("Circular"));
        assertEquals("trolley", json(output, "2313.json").getString("TransportType"));
    }

    @Test public void dropsIncompleteDirectionWithoutDrawingAConnector() throws Exception {
        Map<String, String> data = tables();
        data.put("stop_times.txt", data.get("stop_times.txt").replace("stage-b", "missing"));
        File out = temporary.newFolder();
        GtfsCatalog.Stats result = GtfsCatalog.build(zip(data), out, () -> false, ignored -> {});
        assertEquals(2, result.directions);
        JSONArray directions = json(out, "1135.json").getJSONArray("Directions");
        assertEquals(1, directions.length());
        assertEquals(2, directions.getJSONObject(0).getInt("Direction"));
    }

    @Test public void keepsOnlyMonotonicRelativeTimesIncludingNextDay() throws Exception {
        Map<String, String> data = tables();
        data.put("stop_times.txt", "trip_id,stop_sequence,stop_id,shape_id,arrival_time,departure_time,timepoint\n"
                + "90,2,13,stage-b,24:05:11,24:06:00,1\n90,0,11,,23:51:00,23:59:00,1\n"
                + "90,1,12,stage-a,24:00:15,24:00:45,1\n91,0,13,,23:53:00,23:54:00,1\n"
                + "91,1,12,stage-c,00:02:00,00:03:00,1\n93,0,11,,10:01:00,10:01:00,1\n"
                + "93,1,12,stage-a,10:02:00,10:02:00,0");
        File out = temporary.newFolder();
        GtfsCatalog.build(zip(data), out, () -> false, ignored -> {});
        JSONArray routes = json(out, "index.json").getJSONArray("routes");
        JSONArray directions = routes.getJSONObject(0).getJSONArray("directions");
        assertEquals("[0,75,371]", directions.getJSONObject(0).getJSONArray("seconds").toString());
        assertFalse(directions.getJSONObject(1).has("seconds"));
        assertFalse(routes.getJSONObject(1).getJSONArray("directions").getJSONObject(0).has("seconds"));
    }

    @Test public void rejectsCorruptTablesUnsafeIdsAndMissingData() throws Exception {
        for (String id : new String[]{"../outside", "0", "1/2", "1234567890123456"}) {
            Map<String, String> data = tables();
            data.put("routes.txt", data.get("routes.txt").replace("1135", id));
            assertInvalid(data);
        }
        Map<String, String> data = tables();
        data.put("shapes.txt", data.get("shapes.txt").replace("30.355", "NaN"));
        assertInvalid(data);
        data.put("stops.txt", "stop_id,stop_name,stop_lat,stop_lon\n11,\"unclosed");
        assertInvalid(data);
        data.remove("routes.txt");
        assertInvalid(data);
    }

    private void assertInvalid(Map<String, String> data) throws IOException {
        File out = temporary.newFolder();
        File archive = zip(data);
        assertThrows(IOException.class, () -> GtfsCatalog.build(archive, out, () -> false, ignored -> {}));
        assertFalse(new File(out, "index.json").exists());
    }

    @Test public void checksCentralDirectoryCrcEvenWhenCsvIsReadable() throws Exception {
        File archive = zip(tables());
        byte[] bytes = Files.readAllBytes(archive.toPath());
        int central = 0;
        while (central + 16 < bytes.length && !(bytes[central] == 'P' && bytes[central + 1] == 'K'
                && bytes[central + 2] == 1 && bytes[central + 3] == 2)) central++;
        assertTrue(central + 16 < bytes.length);
        bytes[central + 16] ^= 1;
        Files.write(archive.toPath(), bytes);
        File out = temporary.newFolder();
        assertThrows(IOException.class, () -> GtfsCatalog.build(archive, out, () -> false, ignored -> {}));
        assertFalse(new File(out, "index.json").exists());
    }

    @Test public void cancellationLeavesNoPublishedIndex() throws Exception {
        File out = temporary.newFolder();
        ArrayList<Integer> progress = new ArrayList<>();
        File archive = zip(tables());
        assertThrows(InterruptedIOException.class, () -> GtfsCatalog.build(archive, out,
                () -> progress.contains(8), progress::add));
        assertFalse(new File(out, "index.json").exists());
        assertFalse(progress.contains(100));
    }
}
