package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class NativeTripOptionsTest {
    private LabRouter.Route route(String... modes) {
        ArrayList<LabTimeline.Segment> segments = new ArrayList<>();
        for (String mode : modes) segments.add(new LabTimeline.Segment(mode, "45", "#197aff", 60));
        return new LabRouter.Route("тест", "", "{}", segments, Collections.emptySet(), null);
    }
    @Test public void oneBoardingExcludesWaitAndWalking() throws Exception {
        JSONObject input = new JSONObject().put("transportTypes",new JSONArray(Arrays.asList("tram","subway")))
            .put("sort","walk").put("directOnly",true).put("localOnly",true);
        NativeTripOptions.Options choice = NativeTripOptions.Options.read(input);
        assertTrue(choice.accepts(route("walk","wait","tram","walk")));
        assertTrue(choice.accepts(route("walk","metro")));
        assertFalse(choice.accepts(route("walk","wait","bus")));
        assertFalse(choice.accepts(route("tram","walk","wait","metro")));
        assertEquals(choice, NativeTripOptions.Options.read(choice.json()));
    }
    @Test public void missingOrUnknownOptionsChooseAllModes() throws Exception {
        NativeTripOptions.Options defaults=NativeTripOptions.Options.read(null);
        assertEquals(4,defaults.types().size());
        assertEquals(defaults,NativeTripOptions.Options.read(new JSONObject("{\"transportTypes\":[\"boat\"],\"sort\":\"bad\"}")));
        assertTrue(defaults.accepts(route("trolley","wait","bus")));
    }
    @Test public void singleCharacterRoutesAndMapScales() {
        assertEquals("3",NativePlacesSearch.routeQuery("3").number());
        assertEquals("А",NativePlacesSearch.routeQuery("А").number());
        assertNull(NativePlacesSearch.routeQuery(" "));
        assertEquals("1,5 км",NativeFeatures.label(1500));
        assertEquals("Авто",NativeFeatures.label(0));
        assertEquals("Не скрывать",NativeFeatures.label(-1));
    }
}
