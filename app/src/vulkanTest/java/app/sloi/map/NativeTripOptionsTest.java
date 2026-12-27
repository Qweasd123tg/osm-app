package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.time.Instant;
import java.time.OffsetDateTime;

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
    @Test public void transferAndAliasModesKeepFilterMeaning() throws Exception {
        NativeTripOptions.Options direct=NativeTripOptions.Options.read(new JSONObject()
            .put("directOnly",true).put("transportTypes",new JSONArray(List.of("tram","subway"))));
        assertTrue(direct.accepts(route("walk","transfer","metro")));
        assertFalse(direct.accepts(route("walk","trolleybus")));
        assertFalse(direct.accepts(route("tram","transfer","subway")));
    }

    @Test public void routeBadgesIncludeBoardingTimeAndSearchUsesOneRide() throws Exception {
        LabJourneyDetails.Leg tram=new LabJourneyDetails.Leg("tram","45","1","#eb5a2b","Трамвай 45",1200,5000,60,
            46_800_000L,-1,300,List.of(),0,0,false);
        LabJourneyDetails.Leg bus=new LabJourneyDetails.Leg("bus","281К","2","#197aff","Автобус 281К",600,1200,60,
            -1,-1,Double.NaN,List.of(),0,0,false);
        LabRouter.Route base=route("tram","wait","bus");
        LabRouter.Route candidate=new LabRouter.Route(base.title(),base.description(),base.geoJson(),base.timeline(),
            base.services(),base.bounds(),List.of(tram,bus));
        JSONArray rides=SlintTripCard.encodeRides(candidate,5);
        assertEquals("45",rides.getJSONObject(0).getString("number"));
        assertEquals("16:00",rides.getJSONObject(0).getString("boarding"));
        assertEquals("",rides.getJSONObject(1).getString("boarding"));
        assertEquals("281К",rides.getJSONObject(1).getString("number"));
        List<List<String>> labels=SlintOptionsView.routeLabels(candidate);
        assertTrue(SlintOptionsView.matchesLabels(labels,SlintOptionsView.words("трам 45")));
        assertTrue(SlintOptionsView.matchesLabels(labels,SlintOptionsView.words("281")));
        assertFalse(SlintOptionsView.matchesLabels(labels,SlintOptionsView.words("трам 281")));
        assertTrue(SlintTripCard.chainHeight(220,1.5,4)>SlintTripCard.chainHeight(400,1,4));

        List<LabRouter.Route> source=List.of(candidate,base);
        SlintOptionsView.SearchState search=new SlintOptionsView.SearchState(10,source);
        assertTrue(search.isFor(10));
        search.query="трам 45";
        search.scroll=200;
        search.updateOrder(source);
        assertEquals("трам 45",search.query);
        assertEquals(200,search.scroll);
        search.updateOrder(List.of(base,candidate));
        assertTrue(search.isFor(10));
        assertEquals("трам 45",search.query);
        assertEquals(0,search.scroll);

        // A new request may reuse the exact cached list object but must not
        // inherit the previous plan's query.
        assertFalse(search.isFor(11));
        SlintOptionsView.SearchState newPlan=new SlintOptionsView.SearchState(11,source);
        assertEquals("",newPlan.query);
        assertEquals(0,newPlan.scroll);
    }

    @Test public void filterDraftRetainsTogglesThroughSortingAndDeparture() throws Exception {
        NativeTripOptions.Options committed=NativeTripOptions.Options.read(null);
        NativeTripOptions.Draft draft=new NativeTripOptions.Draft(committed,null);
        draft.direct=true;
        draft.local=true;
        draft.selectType("bus",false);
        draft.selectType("trolley",false);
        draft.sort="walk";
        assertEquals(List.of("tram","subway"),draft.snapshot().types());
        assertTrue(draft.snapshot().direct());
        assertTrue(draft.snapshot().local());
        assertEquals("walk",draft.snapshot().sort());

        // Cancelled child pages never commit or replace this draft.
        NativeTripOptions.Options beforePicker=draft.snapshot();
        assertEquals(beforePicker,draft.snapshot());
        assertNull(draft.when);
        Instant tomorrow=NativeTripOptions.nextDeparture(OffsetDateTime.parse("2026-12-27T21:30:00+03:00"),9,45);
        assertEquals(Instant.parse("2026-12-28T06:45:00Z"),tomorrow);
        draft.when=tomorrow;
        assertEquals(beforePicker,draft.snapshot());
        assertEquals(tomorrow,draft.when);

        draft.selectType("tram",false);
        draft.selectType("subway",false);
        assertFalse(draft.valid());
        draft.sort="transfers";
        assertTrue(draft.snapshot().types().isEmpty());
        assertEquals("transfers",draft.snapshot().sort());
        assertEquals(tomorrow,draft.when);
        draft.selectType("tram",true);
        assertTrue(draft.valid());
        assertEquals(List.of("tram"),draft.snapshot().types());
        assertEquals(4,committed.types().size());
        assertFalse(committed.direct());
        assertEquals("recommended",committed.sort());
    }

    @Test public void sortReusesEveryOriginalRouteIncludingOfflineAlternatives() throws Exception {
        LabRouter.Route one=route("walk","walk","bus","transfer");
        LabRouter.Route two=route("tram","metro");
        LabRouter.Route offline=route("walk","tram");
        offline=new LabRouter.Route(offline.title(),"По сохранённой схеме",offline.geoJson(),offline.timeline(),
            offline.services(),offline.bounds(),offline.legs());
        List<LabRouter.Route> original=List.of(one,offline,two);
        List<LabRouter.Route> fewerWalk=NativeTripOptions.ordered(original,"walk");
        assertEquals(List.of(two,offline,one),fewerWalk);
        assertEquals(List.of(one,offline,two),original);
        assertSame(original,NativeTripOptions.ordered(original,"recommended"));
        assertSame(one,fewerWalk.get(fewerWalk.indexOf(one)));
        assertTrue(NativeTripOptions.ordered(original,"transfers").contains(offline));

        NativeTripOptions.Options before=NativeTripOptions.Options.read(null);
        NativeTripOptions.Options next=new NativeTripOptions.Options(before.direct(),before.local(),"walk",before.types());
        assertTrue(NativeTripOptions.samePlanFilters(before,next));
        assertFalse(NativeTripOptions.samePlanFilters(before,new NativeTripOptions.Options(
            before.direct(),true,"walk",before.types())));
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
