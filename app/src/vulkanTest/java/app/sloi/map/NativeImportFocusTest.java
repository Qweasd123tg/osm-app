package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class NativeImportFocusTest {
    private static JSONObject record(String features, Object expected, boolean filtered) throws Exception {
        return new JSONObject()
            .put("data", new JSONObject().put("type", "FeatureCollection")
                .put("features", new JSONArray(features)))
            .put("extension", new JSONObject().put("filterEnabled", filtered)
                .put("filter", new JSONObject().put("property", "show").put("value", expected)));
    }

    @Test public void focusUsesPendingFilterAndStrictPropertyTypes() throws Exception {
        var data = record("""
            [
              {"properties":{"show":"true"},"geometry":{"type":"Point","coordinates":[30,59]}},
              {"properties":{"show":1},"geometry":{"type":"Point","coordinates":[30.001,59]}},
              {"properties":{},"geometry":{"type":"Point","coordinates":[30.002,59]}},
              {"properties":{"show":true},"geometry":{"type":"Point","coordinates":[30.1,59]}}
            ]
            """, true, true);
        var visible = NativeImportFocus.nearestVisiblePoint(data, 30, 59);
        assertEquals(30.1, visible.longitude(), 1e-9);
        assertEquals(59, visible.latitude(), 1e-9);
        data.getJSONObject("extension").getJSONObject("filter").put("value", 1.0);
        assertEquals(30.001, NativeImportFocus.nearestVisiblePoint(data, 30, 59).longitude(), 1e-9);
        data.getJSONObject("extension").getJSONObject("filter").put("value", false);
        assertNull(NativeImportFocus.nearestVisiblePoint(data, 30, 59));
        data.getJSONObject("extension").put("filterEnabled", false);
        assertEquals(30, NativeImportFocus.nearestVisiblePoint(data, 30, 59).longitude(), 1e-9);
    }

    @Test public void nearestLinePointUsesMercatorSpaceAndWrapsNeighbouringWorlds() throws Exception {
        var line = record("""
            [
              {"properties":{},"geometry":{"type":"MultiLineString","coordinates":[
                [[-150,40],[-140,60]],[[-179,55],[-179,65]]
              ]}}
            ]
            """, true, false);
        var focus = NativeImportFocus.nearestVisiblePoint(line, 179.98, 59.95);
        assertEquals(-179, focus.longitude(), 1e-9);
        assertEquals(59.95, focus.latitude(), 1e-9);
        var diagonal = record("""
            [
              {"properties":{},"geometry":{"type":"LineString","coordinates":[[0,60],[25,80]]}}
            ]
            """, true, false);
        var point = NativeImportFocus.nearestVisiblePoint(diagonal, 0, 75);
        double fraction = point.longitude() / 25;
        double projectedY = mercator(60) + (mercator(80) - mercator(60)) * fraction;
        assertTrue(fraction > 0 && fraction < 1);
        assertEquals(projectedY, mercator(point.latitude()), 1e-9);
    }

    @Test public void polygonInteriorKeepsCameraWhileHolesChooseTheirNearestBoundary() throws Exception {
        var data = record("""
            [
              {"properties":{"show":true},"geometry":{"type":"MultiPolygon","coordinates":[
                [[[1,1],[5,1],[5,5],[1,5],[1,1]],[[2,2],[4,2],[4,4],[2,4],[2,2]]],
                [[[10,10],[15,10],[15,15],[10,15],[10,10]]]
              ]}}
            ]
            """, true, true);
        var interior = NativeImportFocus.nearestVisiblePoint(data, 12, 12);
        assertEquals(12, interior.longitude(), 1e-9);
        assertEquals(12, interior.latitude(), 1e-9);
        var hole = NativeImportFocus.nearestVisiblePoint(data, 2.25, 3);
        assertEquals(2, hole.longitude(), 1e-9);
        assertEquals(3, hole.latitude(), 1e-9);
    }

    @Test public void multipointAndMaximumCameraZoom() throws Exception {
        var data = record("""
            [
              {"properties":{},"geometry":{"type":"MultiPoint","coordinates":[[16,15],[18,19],[21,17]]}}
            ]
            """, "", false);
        var target = NativeImportFocus.nearestVisiblePoint(data, 18, 19);
        assertEquals(18, target.longitude(), 1e-9);
        assertEquals(19, target.latitude(), 1e-9);
        assertEquals(14, NativeImportFocus.zoom(0,19),1e-9);
        assertEquals(17.2, NativeImportFocus.zoom(17,19),1e-9);
        assertEquals(19, NativeImportFocus.zoom(19,19),1e-9);
    }

    private static double mercator(double degrees) {
        return Math.log(Math.tan(Math.PI / 4 + Math.toRadians(degrees) / 2));
    }
}
