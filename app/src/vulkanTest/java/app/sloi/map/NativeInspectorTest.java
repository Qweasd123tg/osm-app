package app.sloi.map;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class NativeInspectorTest {
    @Test public void stationOffsetsUseTrueEastAndNorthAndRejectRemoteStops() {
        assertEquals("110 м к северу от метро",NativePlacesSearch.stationOffset(60.001,30,60,30));
        assertEquals("55 м к западу от метро",NativePlacesSearch.stationOffset(60,29.999,60,30));
        assertEquals("",NativePlacesSearch.stationOffset(59,30,60,30));
    }

    @Test public void exactStationKeepsItsPositionWhenAddressesArrive() {
        var metro=NativePlacesSearch.Hit.place("Девяткино","Метро",60.05,30.44,"metro_station","metro1");
        var address=NativePlacesSearch.Hit.place("Девяткино","Мурино",60.05,30.44,"place","");
        assertTrue(NativePlacesSearch.prioritiseTransit("девяткино",List.of(metro)));
        assertTrue(NativePlacesSearch.prioritiseTransit("Девяткино",List.of(metro,address)));
        assertFalse(NativePlacesSearch.prioritiseTransit("Девяткино",List.of(address)));
        assertFalse(NativePlacesSearch.prioritiseTransit("девятк",List.of(metro)));
    }

    @Test public void recentRoutesKeepVehicleKindsSeparateAndRespectTypedQueries() {
        var tram=NativePlacesSearch.Hit.route("Трамвай 45","","127","tram","45").history("45");
        var bus=NativePlacesSearch.Hit.route("Автобус 45","","123","bus","45").history("45");
        var backup=List.of(tram,bus,tram);
        assertEquals(2,NativePlacesSearch.recentRoutes(NativePlacesSearch.routeQuery("45"),backup).size());
        var typed=NativePlacesSearch.recentRoutes(NativePlacesSearch.routeQuery("автобус 45"),backup);
        assertEquals(1,typed.size());
        assertEquals("123",typed.get(0).id());
        assertTrue(NativePlacesSearch.recentRoutes(NativePlacesSearch.routeQuery("трамвай 5"),backup).isEmpty());
    }

    @Test public void vehicleIdentityAndUncertainClockSurviveARefresh() {
        var first=new LabTransit.Vehicle("bus:47","10","bus","26","224","А222АА",30.31,59.96,126,1000,1200,false,2);
        var repeated=new LabTransit.Vehicle("bus:47","10","bus","26","","",30.31,59.96,126,1000,2000,false,2);
        var merged=LabLivePreview.mergeSelected(first,repeated);
        assertEquals(1200,merged.receivedAt());
        assertEquals("Бортовой № 224 · Госномер А222АА", NativeVehicleCard.identity(merged));
        String label=NativeVehicleCard.status(merged,true,62000);
        assertTrue(label.contains("Время позиции не подтверждено"));
        assertTrue(label.contains("Позиция могла устареть"));
        assertTrue(label.contains("Курс 126°"));
        assertFalse(label.contains("Позиция от"));
    }
}
