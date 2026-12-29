package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static app.sloi.map.NativeImportsStore.Edit.*;
import static org.junit.Assert.*;

public class NativeImportsStoreTest {
    @Test public void importsGeometryWithBoundedPlainProperties() throws Exception {
        JSONObject record=NativeImportsStore.importFile("park.geojson", """
            {"type":"FeatureCollection","features":[
              {"type":"Feature","geometry":{"type":"Point","coordinates":[30.2,59.9,100]},
               "properties":{"name":"Сквер","__proto__":{"polluted":true},"constructor":"bad",
               "script":"<script>void(0)</script>","nested":{"ignored":true},"count":3}},
              {"type":"Feature","geometry":{"type":"LineString","coordinates":[[30.3,59.91],[30.4,59.92]]}}]}
            """);
        assertEquals("park",record.getString("name"));
        assertEquals(2,record.getInt("featureCount"));
        JSONArray features=record.getJSONObject("data").getJSONArray("features");
        JSONObject properties=features.getJSONObject(0).getJSONObject("properties");
        assertFalse(properties.has("__proto__"));
        assertFalse(properties.has("constructor"));
        assertFalse(properties.has("nested"));
        assertEquals("<script>void(0)</script>",properties.getString("script"));
        assertEquals(3,properties.getInt("count"));
        assertEquals(2,features.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates").length());
        assertEquals(30.2,record.getJSONArray("bounds").getJSONArray(0).getDouble(0),1e-9);
        assertEquals(59.92,record.getJSONArray("bounds").getJSONArray(1).getDouble(1),1e-9);
    }

    @Test public void rejectsBadGeometryAndNestingBeforeDecoding() throws Exception {
        assertThrows(IOException.class,()->NativeImportsStore.importFile("x.json",
            "{\"type\":\"Point\",\"coordinates\":[30.0,89.0]}"));
        assertThrows(IOException.class,()->NativeImportsStore.importFile("x.json",
            "{\"type\":\"LineString\",\"coordinates\":[[30.0,59.9]]}"));
        assertThrows(IOException.class,()->NativeImportsStore.importFile("x.json",
            "{\"type\":\"Polygon\",\"coordinates\":[[[30,59],[31,59],[31,60],[30,60]]]}"));
        assertThrows(IOException.class,()->NativeImportsStore.parse(
            "{\"x\":"+"[".repeat(100)+"0"+"]".repeat(100)+"}",1024));
        assertThrows(IOException.class,()->NativeImportsStore.parse("{\"x\":/* \" */[]}",1024));
        assertThrows(IOException.class,()->NativeImportsStore.parse("{\"x\":\"abc\"}",5));
    }

    @Test public void builtInDataPackageKeepsMetadata() throws Exception {
        Path path=Paths.get("src/main/assets/catalog/spb-drinking-water.sloi.json");
        if (!Files.exists(path)) path=Paths.get("app").resolve(path);
        JSONObject record=NativeImportsStore.importFile(path.getFileName().toString(),new String(Files.readAllBytes(path),java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("custom-extension-spb-drinking-water",record.getString("id"));
        JSONObject extension=record.getJSONObject("extension");
        assertEquals(1,extension.getInt("revision"));
        assertEquals(13,extension.getInt("minZoom"));
        assertEquals("Оплата",extension.getJSONObject("filter").getString("property"));
        assertFalse(extension.getBoolean("filterEnabled"));
        assertTrue(record.getInt("featureCount")>0);
    }

    private static JSONObject manifest() throws org.json.JSONException {
        return new JSONObject("""
            {"type":"SloiDataExtension","version":1,"id":"demo","name":"Площадки",
             "attribution":"Снимок 1","license":"CC0","filter":{"property":"free","value":1,"label":"Без оплаты"},
             "data":{"type":"Point","coordinates":[30,60]}}
            """);
    }

    private static JSONObject layer(JSONObject manifest) throws IOException {
        return NativeImportsStore.importFile("demo.sloi.json", manifest.toString());
    }

    @Test public void revisionIsOptionalButMustBeAnExplicitPositiveIntegerWithLicense() throws Exception {
        assertFalse(layer(manifest().put("license", "")).getJSONObject("extension").has("revision"));
        for (Object bad : new Object[] {JSONObject.NULL, "1", 0, -1, 1.5, 2147483648L, true}) {
            assertThrows(IOException.class, () -> layer(manifest().put("revision", bad)));
        }
        assertEquals(Integer.MAX_VALUE, NativeImportsStore.revision(layer(manifest().put("revision", Integer.MAX_VALUE))));
        assertThrows(IOException.class, () -> layer(manifest().put("revision", 1).put("license", "   ")));
        assertThrows(IOException.class, () -> layer(manifest().put("revision", 1).put("license", 9)));
        assertThrows(IOException.class, () -> layer(manifest().put("version", 1.2)));
        assertThrows(IOException.class, () -> layer(manifest().put("style", new JSONObject().put("minZoom", 2.5))));
        assertThrows(IOException.class, () -> layer(manifest().put("filter", "broken")));
    }

    @Test public void updateFromLegacyKeepsSlotAndPreferencesAtCapacityButReplacesDataAndCredits() throws Exception {
        JSONObject previous = layer(manifest()).put("color", "#cc2200").put("opacity", .38).put("enabled", false);
        previous.getJSONObject("extension").put("minZoom", 7).put("filterEnabled", true);
        JSONArray entries = new JSONArray().put(previous);
        while (entries.length() < NativeImportsStore.MAX_LAYERS)
            entries.put(layer(manifest().put("id", "other-" + entries.length())));
        JSONObject file = manifest().put("revision", 2).put("name", "Обновлённый слой")
            .put("attribution", "Снимок 2").put("license", "ODbL");
        file.getJSONObject("filter").put("label", "Бесплатные").put("value", 1.0);
        file.getJSONObject("data").put("coordinates", new JSONArray("[31,61]"));
        assertThrows(IOException.class, () -> NativeImportsStore.applyEdit(entries, layer(file), INSTALL, 0));
        JSONObject saved = NativeImportsStore.applyEdit(entries, layer(file), UPDATE_PACKAGE, 0);
        assertEquals(NativeImportsStore.MAX_LAYERS, entries.length());
        assertSame(saved, entries.get(0));
        assertEquals("#cc2200", saved.getString("color"));
        assertFalse(saved.getBoolean("enabled"));
        assertEquals(.38, saved.getDouble("opacity"), 1e-6);
        assertEquals("Обновлённый слой", saved.getString("name"));
        assertEquals(31, saved.getJSONArray("bounds").getJSONArray(0).getDouble(0), 1e-6);
        JSONObject extension = saved.getJSONObject("extension");
        assertEquals("Снимок 2", extension.getString("attribution"));
        assertEquals("ODbL", extension.getString("license"));
        assertEquals(2, extension.getInt("revision"));
        assertEquals(7, extension.getInt("minZoom"));
        assertEquals("Бесплатные", extension.getJSONObject("filter").getString("label"));
        assertTrue(extension.getBoolean("filterEnabled"));
    }

    @Test public void updateSummaryIncludesRealCoverageAndCredits() throws Exception {
        JSONObject file = manifest().put("revision", 3).put("bounds", new JSONArray("[[0,0],[1,1]]"));
        file.put("data", new JSONObject("{\"type\":\"LineString\",\"coordinates\":[[31,60],[30,61]]}"));
        String preview = NativeImports.packageSummary(layer(file));
        assertTrue(preview.contains("«Площадки», ревизия 3"));
        assertTrue(preview.contains("Снимок 1"));
        assertTrue(preview.contains("CC0"));
        assertTrue(preview.contains("[30.0000, 60.0000] — [31.0000, 61.0000]"));
        assertTrue(NativeImports.packageSummary(layer(manifest())).contains("без ревизии"));
    }

    @Test public void changedFilterUsesNewDefaultRatherThanReinterpretingUserChoice() throws Exception {
        JSONObject previous = layer(manifest());
        previous.getJSONObject("extension").put("filterEnabled", true);
        for (JSONObject rule : new JSONObject[] {
            manifest().getJSONObject("filter").put("property", "other"),
            manifest().getJSONObject("filter").put("value", "1"), null }) {
            JSONObject next = layer(manifest().put("revision", 1).put("filter", rule));
            NativeImportsStore.applyEdit(new JSONArray().put(previous), next, UPDATE_PACKAGE, 0);
            assertFalse(next.getJSONObject("extension").getBoolean("filterEnabled"));
        }
    }

    @Test public void staleEditsDowngradesAndUnconfirmedUpdatesDoNotOverwriteRecords() throws Exception {
        JSONObject previous = layer(manifest().put("revision", 4));
        JSONArray entries = new JSONArray().put(previous);
        String original = entries.toString();
        for (int revision : new int[] {0, 2, 4, 6}) {
            JSONObject next = layer(manifest().put("revision", revision == 0 ? null : revision));
            int expected = revision == 6 ? 3 : 4;
            assertThrows(IOException.class, () -> NativeImportsStore.applyEdit(entries, next, UPDATE_PACKAGE, expected));
        }
        JSONObject newer = layer(manifest().put("revision", 5));
        assertThrows(IOException.class, () -> NativeImportsStore.applyEdit(entries, newer, SETTINGS, 0));
        assertThrows(IOException.class, () -> NativeImportsStore.applyEdit(new JSONArray(), newer, UPDATE_PACKAGE, 4));
        assertThrows(IOException.class, () -> NativeImportsStore.applyEdit(new JSONArray(), previous, SETTINGS, 0));
        assertThrows(IOException.class, () -> NativeImportsStore.checkUpdate(previous, layer(manifest().put("id", "other").put("revision", 5))));
        assertEquals(original, entries.toString());
        JSONObject settings = layer(manifest().put("name", "Подмена").put("revision", 4)).put("enabled", false);
        JSONObject changed = NativeImportsStore.applyEdit(entries, settings, SETTINGS, 0);
        assertEquals("Площадки", changed.getString("name"));
        assertFalse(changed.getBoolean("enabled"));
    }
}
