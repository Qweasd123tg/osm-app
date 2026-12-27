package app.sloi.map;

import org.junit.Test;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public final class NativeGuidePanelTest {
    private static final String STATUS="По маршруту\nОсталось 2 км";
    private static final LabJourneyDetails.Stop A=new LabJourneyDetails.Stop("a","Площадь",30,59);
    private static final LabJourneyDetails.Stop B=new LabJourneyDetails.Stop("b","Лесная",30,59.002);
    private static final LabJourneyDetails.Stop C=new LabJourneyDetails.Stop("c","Конечная",30,59.004);

    private LabJourneyDetails.Leg leg(String mode,String number,String color,double seconds,double waiting,
                                      long boarding,List<LabJourneyDetails.Stop> stops){
        return new LabJourneyDetails.Leg(mode,number,"",color,"",seconds,400,waiting,boarding,-1,
                Double.NaN,stops,0,0,false);
    }

    private LabRouter.Route route(List<LabJourneyDetails.Leg> legs,List<LabTimeline.Segment> timeline){
        return new LabRouter.Route("15 мин · 3 км","","",timeline,Set.of(),
            new LabRouter.Bounds(30,59,30.004,59.004),legs);
    }

    private NativeGuidanceProgress.Snapshot snapshot(int index,String mode,String number,boolean atStart,int nextStop){
        return new NativeGuidanceProgress.Snapshot(NativeGuidanceProgress.State.ON_ROUTE,.2,2100,540,
                mode,number,index,200,atStart,nextStop,120);
    }

    @Test public void walkingCueUsesTheFollowingTransitAndClearlyLabelsPlannedBoarding(){
        var walk=leg("walk","","",120,0,-1,List.of());
        var tram=leg("tram","45","#eb5a2b",400,30,3_600_000,List.of(A,B,C));
        var shown=NativeGuidePanel.present(route(List.of(walk,tram),List.of()),STATUS,snapshot(0,"walk","",false,-1));
        assertTrue(shown.title().contains("Площадь"));
        assertEquals("Трамвай 45",shown.detail());
        assertTrue(shown.boarding().contains("по плану в"));
        assertEquals("≈ 9 мин",shown.remaining());
        assertEquals("WALK",shown.mark());
    }

    @Test public void transitCueDistinguishesBoardingFromProjectionTowardTheNextStop(){
        var tram=leg("tram","45","#eb5a2b",900,500,7_200_000,List.of(A,B,C));
        var route=route(List.of(tram),List.of());
        var start=NativeGuidePanel.present(route,STATUS,snapshot(0,"tram","45",true,1));
        assertTrue(start.title().contains("Площадь"));
        assertTrue(start.detail().contains("Посадка по плану"));
        assertEquals("TRAM_ROUTE",start.mark());
        var riding=NativeGuidePanel.present(route,STATUS,snapshot(0,"tram","45",false,1));
        assertTrue(riding.title().contains("Конечная"));
        assertTrue(riding.detail().contains("Лесная"));
        assertTrue(riding.detail().contains("120 м"));
        assertFalse(riding.detail().contains("Посадка"));
        var lastStop=NativeGuidePanel.present(route,STATUS,snapshot(0,"tram","45",false,2));
        assertTrue(lastStop.detail().startsWith("До выхода"));
    }

    @Test public void unknownWaitingAndUnexplainedProviderTimeAreNotPresentedAsMinutesRemaining(){
        var walk=leg("walk","","",120,0,-1,List.of());
        var bus=leg("bus","1","#1a73f0",400,Double.NaN,-1,List.of(A,C));
        var route=route(List.of(walk,bus),List.of());
        var approach=NativeGuidePanel.present(route,STATUS,snapshot(0,"walk","",false,-1));
        assertEquals("Время уточняется",approach.remaining());
        assertTrue(approach.boarding().contains("неизвестно"));
        var onBus=NativeGuidePanel.present(route,STATUS,snapshot(1,"bus","1",false,1));
        assertEquals("≈ 9 мин",onBus.remaining());
        var residual=route(List.of(walk,bus),List.of(new LabTimeline.Segment("other","","",120)));
        assertEquals("Время уточняется",
            NativeGuidePanel.present(residual,STATUS,snapshot(1,"bus","1",false,1)).remaining());
    }

    @Test public void stalePositionKeepsProgressButShowsTheOriginalPlan(){
        var tram=leg("tram","45","#eb5a2b",900,0,-1,List.of(A,C));
        var shown=NativeGuidePanel.present(route(List.of(tram),List.of()),"Нет свежего местоположения",
                snapshot(0,"tram","45",false,-1));
        assertEquals("Нет свежего местоположения",shown.title());
        assertTrue(shown.total().contains("По плану"));
        assertFalse(shown.remaining().equals("≈ 9 мин"));
        assertEquals(.2,shown.fraction(),.0001);
    }

    @Test public void exactIndexSeparatesRepeatedTransitNumbersOnDifferentStages(){
        var first=leg("tram","45","#eb5a2b",120,30,-1,List.of(A,B));
        var second=leg("tram","45","#eb5a2b",900,200,-1,List.of(B,C));
        var shown=NativeGuidePanel.present(route(List.of(first,second),List.of()),STATUS,
                snapshot(1,"tram","45",true,-1));
        assertTrue(shown.title().contains("Лесная"));
        assertFalse(shown.title().contains("Площадь"));
    }
}
