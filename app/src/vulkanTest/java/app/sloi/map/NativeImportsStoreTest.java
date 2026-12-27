package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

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
        assertEquals(13,extension.getInt("minZoom"));
        assertEquals("Оплата",extension.getJSONObject("filter").getString("property"));
        assertFalse(extension.getBoolean("filterEnabled"));
        assertTrue(record.getInt("featureCount")>0);
    }
}
