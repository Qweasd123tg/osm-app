package app.sloi.map;

import org.junit.Test;
import static org.junit.Assert.*;

public class NativeGuidanceProgressTest {
    private static final String ROUTE = """
        {"type":"FeatureCollection","features":[
          {"type":"Feature","properties":{"mode":"walk","duration":100},"geometry":{"type":"LineString","coordinates":[[30,59],[30.002,59]]}},
          {"type":"Feature","properties":{"mode":"bus","number":"45","duration":300,"waitBefore":600},"geometry":{"type":"LineString","coordinates":[[30.002,59],[30.002,59.004]]}}
        ]}
        """;

    @Test public void progressesThroughWalkingWaitingAndRide() throws Exception {
        NativeGuidanceProgress p = new NativeGuidanceProgress(ROUTE);
        var walk = p.update(30.001, 59, 5);
        assertEquals(NativeGuidanceProgress.State.ON_ROUTE, walk.state());
        assertEquals("walk", walk.mode());
        assertEquals(950, walk.seconds(), 2);
        var transfer = p.update(30.002, 59, 5);
        assertEquals("bus", transfer.mode());
        assertEquals("45", transfer.number());
        assertEquals(900, transfer.seconds(), 1);
        var ride = p.update(30.002, 59.002, 5);
        assertEquals(150, ride.seconds(), 1);
        assertTrue(ride.progress() > walk.progress());
    }

    @Test public void poorFixAndOffRouteKeepLastProgress() throws Exception {
        NativeGuidanceProgress p = new NativeGuidanceProgress(ROUTE);
        var on = p.update(30.001, 59, 5);
        var poor = p.update(30.002, 59.004, 80);
        assertEquals(NativeGuidanceProgress.State.UNCERTAIN, poor.state());
        assertEquals(on.progress(), poor.progress(), .0001);
        var off = p.update(30.02, 59.01, 5);
        assertEquals(NativeGuidanceProgress.State.OFF_ROUTE, off.state());
        assertEquals(on.remaining(), off.remaining(), .0001);
    }

    @Test public void arrivalRequiresNearEndpointAndReliableFix() throws Exception {
        NativeGuidanceProgress p = new NativeGuidanceProgress(ROUTE);
        p.update(30.002, 59.0038, 4);
        assertNotEquals(NativeGuidanceProgress.State.ARRIVED, p.update(30.002, 59.0045, 10).state());
        assertEquals(NativeGuidanceProgress.State.UNCERTAIN, p.update(30.002, 59.004, 30).state());
        var arrived = p.update(30.002, 59.004, 4);
        assertEquals(NativeGuidanceProgress.State.ARRIVED, arrived.state());
        assertEquals(1, arrived.progress(), .0001);
        assertEquals(0, arrived.seconds(), .0001);
    }

    @Test public void preservesFeatureIndexWhenAZeroLengthLegIsSkipped() throws Exception {
        String json=ROUTE.replace("[30.002,59]","[30,59]");
        NativeGuidanceProgress progress=new NativeGuidanceProgress(json);
        var ride=progress.update(30,59.002,5);
        assertEquals(1,ride.legIndex());
        assertTrue(ride.legRemaining()>100);
    }

    @Test public void findsTheNextIntermediateStopOnTheOrderedLine() throws Exception {
        var a=new LabJourneyDetails.Stop("a","A",30.002,59);
        var b=new LabJourneyDetails.Stop("b","B",30.002,59.0015);
        var c=new LabJourneyDetails.Stop("c","C",30.002,59.004);
        var walking=new LabJourneyDetails.Leg("walk","","","","",100,120,0,-1,-1,
                Double.NaN,java.util.List.of(),0,0,false);
        var bus=new LabJourneyDetails.Leg("bus","45","","#1a73f0","",300,450,600,-1,-1,
                Double.NaN,java.util.List.of(a,b,c),0,0,false);
        var p=new NativeGuidanceProgress(ROUTE,java.util.List.of(walking,bus));
        var before=p.update(30.002,59.0005,5);
        assertEquals(1,before.nextStopIndex());
        assertEquals(111,before.nextStopRemaining(),3);
        assertFalse(before.atStart());
        var after=p.update(30.002,59.0025,5);
        assertEquals(2,after.nextStopIndex());
        assertEquals(167,after.nextStopRemaining(),3);
    }

    @Test public void incompatibleStopGeometryLeavesIntermediateCueUnavailable() throws Exception {
        var a=new LabJourneyDetails.Stop("a","A",30.002,59);
        var b=new LabJourneyDetails.Stop("b","B",30.01,59.0015);
        var c=new LabJourneyDetails.Stop("c","C",30.002,59.004);
        var walking=new LabJourneyDetails.Leg("walk","","","","",100,120,0,-1,-1,
                Double.NaN,java.util.List.of(),0,0,false);
        var bus=new LabJourneyDetails.Leg("bus","45","","#1a73f0","",300,450,600,-1,-1,
                Double.NaN,java.util.List.of(a,b,c),0,0,false);
        var p=new NativeGuidanceProgress(ROUTE,java.util.List.of(walking,bus));
        var fix=p.update(30.002,59.0005,5);
        assertEquals(-1,fix.nextStopIndex());
        assertTrue(Double.isNaN(fix.nextStopRemaining()));
    }
}
