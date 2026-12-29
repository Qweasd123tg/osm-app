package app.sloi.map;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public class LabLivePreviewTest {
    private static Set<String> set(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    private static LabTransit.Vehicle vehicle(String id,String route,String type,String number) {
        return new LabTransit.Vehicle(id,route,type,number,"1513","Е159ОК198",30.35,59.94,45,100);
    }

    @Test public void lineOverridesDisabledLiveAndGlobalFiltersTemporarily() {
        LabTransit.Vehicle tram=vehicle("tram:1","1105","tram","45");
        LabTransit.Vehicle another=vehicle("tram:2","1106","tram","45");
        LabTransit.Vehicle bus=vehicle("bus:1","500","bus","7");
        Set<String> saved=set("bus:7");
        LabLivePreview.Selection global=new LabLivePreview.Selection(false,true,false,false,saved,null,null,set());
        LabLivePreview.Selection preview=new LabLivePreview.Selection(false,true,false,false,saved,null,"1105",set());
        assertFalse(global.enabled());
        assertFalse(global.matches(bus));
        assertTrue(preview.preview());
        assertTrue(preview.enabled());
        assertTrue(preview.matches(tram));
        assertFalse(preview.matches(another));
        assertFalse(preview.matches(bus));
        assertEquals(set("bus:7"),saved);
        assertFalse(global.matches(tram));
        assertFalse(global.enabled());
    }

    @Test public void activeJourneyUsesTypedNumbersAndRestoresGlobalPresets() {
        Set<String> saved=set("bus:7","15");
        LabLivePreview.Selection global=new LabLivePreview.Selection(true,true,false,true,saved,null,null,set());
        LabLivePreview.Selection trip=new LabLivePreview.Selection(true,true,false,true,saved,null,null,set("tram:45а","trolleybus:22"));
        LabTransit.Vehicle tram=vehicle("tram:1","300","tram","45А");
        LabTransit.Vehicle bus=vehicle("bus:1","500","bus","45А");
        LabTransit.Vehicle trolley=vehicle("trolley:1","400","trolley","22");
        LabTransit.Vehicle savedBus=vehicle("bus:2","100","bus","7");
        assertTrue(trip.matches(tram));
        assertTrue(trip.matches(trolley));
        assertFalse(trip.matches(bus));
        assertFalse(trip.matches(savedBus));
        assertTrue(global.matches(savedBus));
        assertFalse(global.matches(trolley));
        assertFalse(global.matches(tram));
        // A walking/metro-only itinerary owns no road-vehicle preview.
        LabLivePreview.Selection walking=new LabLivePreview.Selection(true,true,false,true,saved,null,null,set("metro:2"));
        assertFalse(walking.preview());
        assertTrue(walking.matches(savedBus));
    }

    @Test public void overviewPreviewNeverRequestsWholeCity() {
        LabTransit.Bounds visible=LabTransit.Bounds.coverage(29.3,59.45,31.4,60.45);
        LabLivePreview.Selection line=new LabLivePreview.Selection(false,false,false,false,set(),null,"100",set());
        LabLivePreview.Selection journey=new LabLivePreview.Selection(false,false,false,false,set(),null,null,set("tram:45"));
        LabLivePreview.Selection ordinary=new LabLivePreview.Selection(true,true,true,true,set(),null,null,set());
        assertNull(LabLivePreview.requestArea(visible,2,line,null));
        assertNull(LabLivePreview.requestArea(visible,2,journey,null));
        assertNull(LabLivePreview.requestArea(visible,11,ordinary,null));
        LabTransit.Bounds limited=LabLivePreview.requestArea(visible,8,line,null);
        assertNotNull(limited);
        assertTrue(limited.east()-limited.west()<.17);
        assertTrue(limited.north()-limited.south()<.09);
        LabRouter.Bounds route=new LabRouter.Bounds(30.15,59.81,30.6,60.02);
        LabTransit.Bounds path=LabLivePreview.requestArea(visible,10,journey,route);
        assertNotNull(path);
        assertTrue(path.east()-path.west()<.17);
        assertTrue(path.north()-path.south()<.09);
        LabTransit.Vehicle tram=vehicle("tram:1","1105","tram","45");
        LabLivePreview.Selection selected=new LabLivePreview.Selection(false,false,false,false,set(),tram,null,set());
        LabTransit.Bounds position=LabLivePreview.requestArea(visible,10,selected,null);
        assertNotNull(position);
        assertTrue(position.contains(tram.lon(),tram.lat()));
        assertTrue(position.east()-position.west()<.04);
        assertSame(visible,LabLivePreview.requestArea(visible,14,ordinary,null));
    }

    @Test public void olderRouteCannotReplaceMarkerOrCardBeforeFiltering() {
        LabTransit.Vehicle bus26=new LabTransit.Vehicle("bus:1","526","bus","26","","",30.36,59.95,10,200);
        LabTransit.Vehicle stale10=vehicle("bus:1","510","bus","10");
        LabTransit.Vehicle gone=vehicle("bus:2","510","bus","10");
        List<LabTransit.Vehicle> rows=LabVehicles.snapshot(Arrays.asList(bus26,gone),Collections.singletonList(stale10));
        assertEquals(Collections.singletonList(bus26),rows);
        LabLivePreview.Selection only26=new LabLivePreview.Selection(true,true,false,false,set("bus:26"),null,null,set());
        LabLivePreview.Selection only10=new LabLivePreview.Selection(true,true,false,false,set("bus:10"),null,null,set());
        assertTrue(only26.matches(rows.get(0)));
        assertFalse(only10.matches(rows.get(0)));

        LabTransit.Vehicle newer10=new LabTransit.Vehicle("bus:1","510","bus","10","","",30.37,59.96,20,300);
        LabTransit.Vehicle invalid=new LabTransit.Vehicle("bus:1","510","bus","10","","",Double.NaN,59.96,20,400);
        assertEquals(rows,LabVehicles.snapshot(Collections.emptyList(), Arrays.asList(bus26,invalid,stale10)));
        rows=LabVehicles.snapshot(rows,Collections.singletonList(newer10));
        assertEquals(Collections.singletonList(newer10),rows);
        assertTrue(only10.matches(rows.get(0)));
        assertFalse(only26.matches(rows.get(0)));
    }

    @Test public void selectionRetainsIdentityWhenLatestFixOmitsLabels() {
        LabTransit.Vehicle old=vehicle("tram:1","1105","tram","45");
        LabTransit.Vehicle next=new LabTransit.Vehicle(old.id(),"",old.type(),old.number(),"","",30.36,59.95,10,200);
        LabTransit.Vehicle merged=LabLivePreview.mergeSelected(old,next);
        assertEquals(old.routeId(),merged.routeId());
        assertEquals(old.fleet(),merged.fleet());
        assertEquals(old.plate(),merged.plate());
        assertEquals(next.lon(),merged.lon(),0);
        assertEquals(next.observedAt(),merged.observedAt());
        assertTrue(LabLivePreview.containsSelected(Collections.singletonList(next),merged));
        LabTransit.Vehicle reused=new LabTransit.Vehicle(old.id(),"1106",old.type(),old.number(),"","",30.4,59.9,20,300);
        assertSame(merged,LabLivePreview.mergeSelected(merged,reused));
        assertFalse(LabLivePreview.containsSelected(Collections.singletonList(reused),merged));
        assertSame(merged,LabLivePreview.mergeSelected(merged,old));
        LabLivePreview.Selection selection=new LabLivePreview.Selection(false,false,false,false,set(),merged,null,set());
        assertTrue(selection.matches(next));
        assertTrue(selection.matches(vehicle("tram:2","1105","tram","45")));
        assertFalse(selection.matches(reused));
    }
}
