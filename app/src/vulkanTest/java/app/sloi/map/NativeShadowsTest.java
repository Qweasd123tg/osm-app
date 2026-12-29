package app.sloi.map;

import org.junit.Test;
import org.json.JSONObject;
import org.maplibre.geojson.Point;
import org.maplibre.geojson.Polygon;

import java.time.LocalDate;
import java.util.Arrays;

import static org.junit.Assert.*;

public class NativeShadowsTest {
    @Test public void expandedBoundsPermitSmallCameraChangesAndRespectTheSelectedDate() {
        OnDeviceSceneEngine.Bbox viewport = new OnDeviceSceneEngine.Bbox(59.93,30.31,59.94,30.33);
        NativeShadows.Moment moment = new NativeShadows.Moment(LocalDate.of(2026,6,21),720,180);
        NativeShadows.Request area = new NativeShadows.Request(NativeShadows.padded(viewport),moment,0);
        NativeShadows.request(area).validate();
        assertTrue(area.contains(new OnDeviceSceneEngine.Bbox(59.931,30.311,59.941,30.331),moment,0));
        assertFalse(area.contains(new OnDeviceSceneEngine.Bbox(59.95,30.31,59.96,30.33),moment,0));
        assertFalse(area.contains(viewport,new NativeShadows.Moment(moment.date(),721,180),0));
        assertFalse(area.contains(viewport,new NativeShadows.Moment(moment.date().plusDays(1),720,180),0));
    }
    @Test public void unchangedCameraUsesOnlyTheCurrentBuildingRevision() {
        OnDeviceSceneEngine.Bbox view = new OnDeviceSceneEngine.Bbox(59.93,30.31,59.94,30.33);
        NativeShadows.Moment time = new NativeShadows.Moment(LocalDate.of(2026,6,21),720,180);
        NativeShadows.Request online = new NativeShadows.Request(NativeShadows.padded(view),time,0);
        NativeShadows.Request installed = new NativeShadows.Request(NativeShadows.padded(view),time,1);
        assertTrue(online.contains(view,time,0));
        // Pending, applied and failed requests all use this test for cache reuse.
        assertFalse(online.contains(view,time,1));
        assertTrue(installed.contains(view,time,1));
        assertFalse(installed.contains(view,time,2)); // The offline package was removed.
        assertFalse(online.contains(view,time,2));    // Never revive the older online geometry.
    }
    @Test public void daylightBearingAndGeometryStayWithinTheMapWorld() throws Exception {
        double[] head = NativeShadows.destination(179.999,0,90);
        assertTrue(head[0] < -179.99);
        assertEquals(0,head[1],1e-6);
        double[] north = NativeShadows.destination(30.33,59.93,0);
        assertEquals(30.33,north[0],1e-6);
        assertTrue(north[1] > 59.93);
        JSONObject empty=new JSONObject(NativeShadows.collection(null));
        assertEquals(0,empty.getJSONArray("features").length());
        JSONObject poly=new JSONObject("{\"type\":\"Polygon\",\"coordinates\":[[[0,0],[1,0],[1,1],[0,0]]]}");
        assertEquals("Polygon",new JSONObject(NativeShadows.collection(poly)).getJSONArray("features").getJSONObject(0).getJSONObject("geometry").getString("type"));
    }
    @Test public void buildingNumberMustBeInsideFootprintAndOutsideCourtyard(){
        Polygon building=Polygon.fromLngLats(Arrays.asList(
            Arrays.asList(p(0,0),p(5,0),p(5,5),p(0,5),p(0,0)),
            Arrays.asList(p(1,1),p(3,1),p(3,3),p(1,3),p(1,1))));
        assertTrue(NativeShadows.contains(building,p(.5,.5)));
        assertFalse(NativeShadows.contains(building,p(2,2)));
        assertFalse(NativeShadows.contains(building,p(6,4)));
    }
    @Test public void shadowDistanceRespectsTheMapScale(){
        assertTrue(NativeShadows.withinDistance(500,59.9,14));
        assertFalse(NativeShadows.withinDistance(500,59.9,12));
        assertTrue(NativeShadows.withinDistance(-1,59.9,8));
        assertTrue(NativeShadows.withinDistance(0,59.9,8));
    }
    private static Point p(double lon,double lat){return Point.fromLngLat(lon,lat);}
}
