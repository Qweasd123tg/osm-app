package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class NativeMetroLayerTest {
    private NativeMetroLayerData catalogue() throws Exception {
        Path path=Path.of("src/main/assets/modules/metro-spb.json");
        if(!Files.exists(path))path=Path.of("app/src/main/assets/modules/metro-spb.json");
        return new NativeMetroLayerData(new JSONObject(new String(Files.readAllBytes(path),java.nio.charset.StandardCharsets.UTF_8)));
    }
    @Test public void bundledCatalogueIncludesAllLinesStationsAndEntrances() throws Exception {
        var data=catalogue();
        assertEquals(6,data.lines.size());
        assertEquals(75,data.stations.size());
        assertEquals(286,data.entrances.size());
        var all=data.sources("",true);
        assertEquals(6,features(all.lines()).length());
        assertEquals(66,features(all.stations()).length());
        assertEquals(66,all.groups().size());
        assertEquals(286,features(all.entrances()).length());
        assertEquals(2,all.groups().get("interchange-0").stations().size());
        assertEquals("Технологический институт",all.groups().get("interchange-0").name());
        assertEquals(3,all.groups().get("interchange-6").stations().size());
    }
    @Test public void lineFilterKeepsStationsAndSharedEntrances() throws Exception {
        var data=catalogue();
        var selected=data.sources("1",true);
        assertEquals(1,features(selected.lines()).length());
        assertEquals(19,features(selected.stations()).length());
        assertEquals(19,selected.groups().size());
        var station=data.stations.get("node:1669571976");
        assertFalse(data.entrances(station).isEmpty());
        for(var door:data.entrances(station)){
            assertTrue(selected.entrances().contains(door.id()));
        }
        assertEquals(0,features(data.sources("1",false).entrances()).length());
    }
    @Test public void disconnectedRailPartsDoNotBecomeArtificialLinks() throws Exception {
        JSONObject geometry=new JSONObject("""
            {"type":"MultiLineString","coordinates":[
              [[30.0,59.9],[30.1,59.9]],
              [[30.2,59.9],[30.1,59.9]],
              [[30.3,59.9],[30.4,59.9]],
              [[30.6,59.9],[30.7,59.9],[30.6,59.9]]
            ]}
            """);
        JSONArray coordinates=NativeMetroLayerData.displayGeometry(geometry).getJSONArray("coordinates");
        assertEquals(2,coordinates.length());
        assertEquals(3,coordinates.getJSONArray(0).length());
        assertEquals(30.2,coordinates.getJSONArray(0).getJSONArray(2).getDouble(0),0.0001);
        assertEquals(30.3,coordinates.getJSONArray(1).getJSONArray(0).getDouble(0),0.0001);
    }
    @Test public void distanceUsesLatitudeAndZoom() {
        double scale=NativeMetroLayer.scale(59.9,14);
        assertTrue(scale>200&&scale<250);
        assertEquals(scale/2,NativeMetroLayer.scale(59.9,15),0.001);
        assertTrue(NativeMetroLayer.scale(0,14)>scale);
    }
    private static JSONArray features(String json) throws Exception {
        return new JSONObject(json).getJSONArray("features");
    }
}
