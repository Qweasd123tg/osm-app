package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;
import static app.sloi.map.NativeOfflineRoads.distance;

public class NativeOfflineRoutingTest {
    @Test public void directGtfsKeepsActualGeometryAndScheduledTravel() throws Exception {
        JSONObject index = new JSONObject("{\"routes\":[{\"id\":\"12\",\"type\":\"tram\",\"number\":\"6\",\"directions\":[{\"id\":1,\"stops\":[\"1\",\"2\",\"3\"],\"seconds\":[0,60,140]}]}],\"stops\":{\"1\":[\"Первая\",30.3,59.94],\"2\":[\"Вторая\",30.31,59.94],\"3\":[\"Третья\",30.32,59.94]}}");
        LabRouter.Point from = new LabRouter.Point(30.3, 59.94), to = new LabRouter.Point(30.32, 59.94);
        List<NativeOfflineTransit.Candidate> candidates = NativeOfflineTransit.candidates(index, from, to);
        assertTrue(candidates.stream().anyMatch(c -> c.start() == 0 && c.end() == 2));
        NativeOfflineTransit.Candidate whole = candidates.stream().filter(c -> c.start() == 0 && c.end() == 2).findFirst().get();
        JSONObject detail = new JSONObject("{\"RouteId\":12,\"TransportType\":\"tram\",\"Number\":\"6\",\"Directions\":[{\"Direction\":1,\"Items\":[{\"Order\":1,\"StartStopId\":1,\"FinishStopId\":2,\"Shape\":\"30.3 59.94,30.305 59.941,30.31 59.94\"},{\"Order\":2,\"StartStopId\":2,\"FinishStopId\":3,\"Shape\":\"30.31 59.94,30.314 59.939,30.32 59.94\"}]}]}");
        LabRouter.Route route = NativeOfflineTransit.journey(whole, detail, null, null);
        assertNotNull(route);
        assertEquals("tram", route.timeline().get(0).mode());
        assertEquals(140, route.timeline().get(0).seconds(), .01);
        assertEquals(5, new JSONObject(route.geoJson()).getJSONArray("features").getJSONObject(0)
            .getJSONObject("geometry").getJSONArray("coordinates").length());
        assertTrue(route.description().contains("ожидание и отправление неизвестны"));
        assertFalse(NativeOfflineTransit.board("Депо только высадка"));
        assertFalse(NativeOfflineTransit.exit("Платформа (посадка)"));
    }

    @Test public void metroUsesEmbeddedTrackAndOperatorInterchanges() throws Exception {
        Path path = Paths.get("src/main/assets/modules/metro-spb.json");
        if (!Files.exists(path)) path = Paths.get("app").resolve(path);
        JSONObject catalog = new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
        JSONArray rows = catalog.getJSONArray("lines");
        LabRouter.Point from = station(rows, "2", "Московские ворота"), to = station(rows, "2", "Невский проспект");
        NativeOfflineMetro planner = new NativeOfflineMetro(catalog, null);
        List<LabRouter.Route> routes = planner.plan(from, to);
        assertFalse(routes.isEmpty());
        LabRouter.Route best = routes.get(0);
        JSONArray features = new JSONObject(best.geoJson()).getJSONArray("features");
        assertEquals(1, features.length());
        assertTrue(features.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates").length() > 6);
        LabRouter.Point end = station(rows, "3", "Василеостровская");
        List<LabRouter.Route> transfers = planner.plan(from, end);
        assertTrue(transfers.stream().anyMatch(r -> r.description().contains("Переход около 3 мин")));
    }

    private static LabRouter.Point station(JSONArray lines, String id, String name) throws Exception {
        for (int i = 0; i < lines.length(); i++) {
            JSONObject line = lines.getJSONObject(i);
            if (!id.equals(line.getString("id"))) continue;
            JSONArray stations = line.getJSONArray("stations");
            for (int j = 0; j < stations.length(); j++) {
                JSONObject row = stations.getJSONObject(j);
                if (name.equals(row.getString("name"))) return NativeOfflineRoads.point(row.getJSONArray("coordinates"));
            }
        }
        throw new AssertionError(name);
    }

    @Test public void savedRegionExpandsToWholeTileCoverage() {
        OfflineBasemapStore.Bounds area = new OfflineBasemapStore.Bounds(30.32,59.93,30.34,59.95);
        OfflineBasemapStore.Bounds coverage = NativeOffline.tileBounds(area, 17);
        assertTrue(coverage.covers(area));
        assertEquals(NativeOffline.tileBounds(area, 14).west, coverage.west, 1e-9);
    }

    @Test public void savedMapSelectionKeepsActiveCoverageAndFallsBackAfterFailure() {
        OfflineBasemapStore.Bounds limits = new OfflineBasemapStore.Bounds(30.30,59.9,30.36,59.96);
        NativeOffline.Area first = region("first",limits), second = region("second",limits);
        List<NativeOffline.Area> areas = Arrays.asList(first,second);
        OfflineBasemapStore.Bounds viewport = new OfflineBasemapStore.Bounds(30.312,59.924,30.34,59.944);
        assertEquals("second",NativeOffline.chooseSource(areas,null,viewport,15,30.326,59.934,"second",false,Collections.emptySet()));
        assertEquals("first",NativeOffline.chooseSource(areas,null,viewport,15,30.326,59.934,"second",true,Collections.singleton("second")));
        OfflineBasemapStore.Bounds partial = new OfflineBasemapStore.Bounds(30.312,59.924,30.8,59.944);
        assertEquals(OfflineBasemapStore.METADATA_URL,
            NativeOffline.chooseSource(areas,null,partial,15,30.556,59.934,"first",false,Collections.emptySet()));
        assertEquals("first",NativeOffline.chooseSource(areas,null,partial,15,30.556,59.934,"first",true,Collections.emptySet()));
        NativeOffline.CityArea city = new NativeOffline.CityArea(null,
            new OfflineBasemapStore.Bounds(30.0,59.7,30.9,60.1),"city");
        assertEquals("city",NativeOffline.chooseSource(areas,city,partial,15,30.556,59.934,"first",true,Collections.emptySet()));
        assertEquals("first",NativeOffline.chooseSource(areas,city,partial,15,30.556,59.934,"city",true,Collections.singleton("city")));
    }

    @Test public void offlineCitySliverDoesNotHideASavedMapUnderTheCamera() {
        var view = new OfflineBasemapStore.Bounds(30.628,59.89,30.75,59.98);
        var local = region("district", new OfflineBasemapStore.Bounds(30.651,59.93,30.663,59.94));
        var other = region("east", new OfflineBasemapStore.Bounds(30.70,59.89,30.76,59.98));
        var city = new NativeOffline.CityArea(null,
            new OfflineBasemapStore.Bounds(29.8,59.7,30.630,60.1),"city");
        for (var maps : List.of(List.of(local, other), List.of(other, local))) {
            assertEquals("district", NativeOffline.chooseSource(maps,city,view,14,30.655,59.934,
                "city",true,Collections.emptySet()));
            assertEquals("city", NativeOffline.chooseSource(maps,city,view,14,30.629,59.934,
                "district",true,Collections.emptySet()));
        }
    }

    private static NativeOffline.Area region(String url, OfflineBasemapStore.Bounds bounds) {
        OfflineBasemapStore.Bounds[] coverage = new OfflineBasemapStore.Bounds[OfflineBasemapStore.MAX_ZOOM+1];
        for (int z=0; z<coverage.length; z++) coverage[z]=NativeOffline.tileBounds(bounds,z);
        return new NativeOffline.Area(url,url,bounds,url,0,coverage,null);
    }
}
