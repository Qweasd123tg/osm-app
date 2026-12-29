package app.sloi.map;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static app.sloi.map.NativeOutdoorRoads.*;
import static org.junit.Assert.*;

public final class NativeSkateRoadsTest {
    private static final Tags ROAD = describe("primary","","0","Проспект");
    private static final Tags CROSS = describe("secondary","","0","Улица");
    private static final Tags BRIDGE = describe("secondary","","bridge:1","Мост");
    private static final Tags WALK = describe("footway","","0","");

    private static Point p(double x,double y) {
        return new Point(30+x/(111195*.5),60+y/111195);
    }

    private static Part part(Tags tags,double... xy) {
        List<Point> points = new ArrayList<>();
        for (int i = 0; i < xy.length; i += 2) points.add(p(xy[i],xy[i+1]));
        return new Part(tags,List.copyOf(points));
    }

    @Test public void previewStopsAtJunctionButIgnoresTheBridge() {
        var avenue = part(ROAD,-400,0,400,0);
        var branch = part(CROSS,75,0,75,100);
        var bridge = part(BRIDGE,-35,-100,-35,100);
        var preview = preview(p(0,0),List.of(avenue,branch,bridge));
        assertNotNull(preview);
        assertEquals(215,length(preview.points()),.02);
        assertEquals(0,distance(p(-140,0),preview.points().get(0)),.01);
        assertEquals(0,distance(p(75,0),preview.points().get(preview.points().size()-1)),.01);
    }

    @Test public void firstTapAtJunctionCanRefineEitherNamedBranch() {
        var avenue = part(ROAD,-200,0,0,0,150,0);
        var branch = part(CROSS,0,-150,0,0,0,180,35,250);
        var preview = preview(p(0,0),List.of(avenue,branch));
        assertNotNull(preview);
        assertTrue(preview.accepts(CROSS));
        assertTrue(preview.accepts(branch));
        var refined = refine(preview,p(35,250),List.of(avenue,branch));
        assertNotNull(refined);
        assertEquals(CROSS,refined.first().part().tags());
        assertEquals(0,distance(p(0,0),refined.points().get(0)),.01);
        assertEquals(258.3,length(refined.points()),.1);
        assertFalse(refined.accepts(ROAD));
        assertNull(refine(refined,p(100,0),List.of(avenue,branch)));
        var other = refine(preview,p(100,0),List.of(avenue,branch));
        assertNotNull(other);
        assertEquals(ROAD,other.first().part().tags());
    }

    @Test public void noSwitchFromAFirstTapAwayFromTheJunction() {
        var avenue = part(ROAD,-200,0,0,0,150,0);
        var branch = part(CROSS,0,0,0,180);
        var preview = preview(p(-5,0),List.of(avenue,branch));
        assertNotNull(preview);
        assertFalse(preview.accepts(CROSS));
        assertNull(refine(preview,p(0,100),List.of(avenue,branch)));
    }

    @Test public void noSnappingToGradeSeparatedOrParallelLine() {
        var road = part(ROAD,0,0,200,0,400,0);
        var bridge = part(BRIDGE,200,0,200,200);
        var parallel = part(ROAD,0,4,400,4);
        var sidewalk = part(WALK,0,-4,400,-4);
        var preview = preview(p(200,0),List.of(road,bridge,parallel,sidewalk));
        assertNotNull(preview);
        assertFalse(preview.accepts(BRIDGE));
        assertNull(refine(preview,p(200,150),List.of(road,bridge)));
        assertNull(refine(preview,p(300,4),List.of(road,parallel)));
        assertNull(refine(preview,p(300,-4),List.of(road,sidewalk)));
    }

    @Test public void chainFollowsLongOverlappingTilesInBothDirections() {
        var left = part(ROAD,-4000,0,100,0);
        var middle = part(ROAD,-100,0,1100,0);
        var east = part(ROAD,1000,0,2000,0,3500,20,5000,30);
        var preview = preview(p(0,0),List.of(left,middle));
        assertNotNull(preview);
        // Original tile copies have gone from the viewport.
        var refined = refine(preview,p(5000,30),List.of(east));
        assertNotNull(refined);
        assertEquals(0,distance(p(0,0),refined.points().get(0)),.02);
        assertEquals(0,distance(p(5000,30),refined.points().get(refined.points().size()-1)),.02);
        assertEquals(5000.2,length(refined.points()),.15);
        var backward = refine(refined,p(-4000,0),List.of());
        assertNotNull(backward);
        assertEquals(4000,length(backward.points()),.01);
    }

    @Test public void ambiguousContinuationDoesNotJumpAtTheFork() {
        var road = part(ROAD,0,0,100,0);
        var left = part(ROAD,100,0,200,30);
        var right = part(ROAD,100,0,200,-30);
        var preview = preview(p(50,0),List.of(road,left,right));
        assertNotNull(preview);
        assertEquals(100,length(preview.points()),.01);
        assertNull(refine(preview,p(180,24),List.of(left,right)));
    }

    @Test public void doesNotJumpBetweenDisconnectedRoadsOrExceedTenKilometres() {
        var road = part(ROAD,0,0,2000,0);
        var next = part(ROAD,2001,0,3000,0);
        var preview = preview(p(0,0),List.of(road,next));
        assertNotNull(preview);
        assertNull(refine(preview,p(3000,0),List.of(road,next)));
        var longRoad = part(ROAD,0,0,12000,0);
        var start = preview(p(0,0),List.of(longRoad));
        var valid = refine(start,p(9900,0),List.of(longRoad));
        assertNotNull(valid);
        assertEquals(9900,length(valid.points()),.02);
        assertNull(refine(start,p(10010,0),List.of(longRoad)));
    }

    @Test public void storesLongStraightLineWithFewerThan128Points() {
        List<Point> points = new ArrayList<>();
        for (int i = 0; i <= 800; i++) points.add(p(i*10,0));
        var road = new Part(ROAD,points);
        var start = preview(p(0,0),List.of(road));
        var result = refine(start,p(8000,0),List.of(road));
        assertNotNull(result);
        assertTrue(result.points().size() <= 128);
        assertEquals(8000,length(result.points()),.01);
    }

    @Test public void worksAcrossTheDateLine() {
        var road = new Part(ROAD,List.of(new Point(179.99,60),new Point(-179.99,60)));
        var preview = preview(new Point(179.995,60),List.of(road));
        var result = refine(preview,new Point(-179.995,60),List.of(road));
        assertNotNull(result);
        assertEquals(555.975,length(result.points()),.01);
    }
}
