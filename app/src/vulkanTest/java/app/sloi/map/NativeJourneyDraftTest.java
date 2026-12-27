package app.sloi.map;

import org.json.JSONObject;
import org.junit.Test;
import org.maplibre.android.geometry.LatLng;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public final class NativeJourneyDraftTest {
    @Test public void destinationAndManualOriginHaveMeaningfulNames(){
        LatLng point=new LatLng(59.873,30.321);
        JSONObject to=NativePlaces.endpoint(point,"Дом");
        assertEquals("Дом",to.optString("name"));
        assertEquals("Моё местоположение → Дом",NativePlaces.journeyTitle(null,to));
        assertEquals("Ул. Ленсовета → Дом",NativePlaces.journeyTitle(
            NativePlaces.endpoint(point," Ул.   Ленсовета "),to));
        assertEquals(NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude()),
            NativePlaces.endpoint(point,null).optString("name"));
    }

    @Test public void fixedPlaceWithGpsNameIsStillAFixedPlace(){
        List<Boolean> results=new ArrayList<>();
        LabPlatform.PointResult callback=(point,label,gps)->results.add(gps);
        LatLng place=new LatLng(59.9,30.3);
        callback.accept(place,"Моё место");
        callback.accept(place,"Моё место",true);
        assertEquals(List.of(false,true),results);
    }

    @Test public void titlesAndLabelsFitSharedStorageWithoutSplittingSurrogates(){
        LatLng point=new LatLng(59.9,30.3);
        JSONObject from=NativePlaces.endpoint(point,"Я".repeat(47)+"🏡");
        JSONObject to=NativePlaces.endpoint(point,"🚌".repeat(100));
        assertEquals(160,to.optString("name").length());
        String title=NativePlaces.journeyTitle(from,to);
        assertTrue(title.length()<=100);
        assertFalse(title.codePoints().anyMatch(ch->ch>=0xd800 && ch<=0xdfff));
    }
}
