package app.sloi.map;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class LabPathStyleTest {
    @Test public void onlyGrowingDetailsCanCoverPreviouslyVisibleEndpoints() {
        assertEquals(true,LabPath.newlyCovered(900,330,440,100,521,1));
        assertEquals(true,LabPath.newlyCovered(900,330,440,428,100,1.5f));
        assertEquals(false,LabPath.newlyCovered(900,440,330,100,521,1));
        assertEquals(false,LabPath.newlyCovered(900,330,330,100,561,1));
        assertEquals(false,LabPath.newlyCovered(900,330,440,100,400,1));
        assertEquals(false,LabPath.newlyCovered(900,330,440,100,601,1));
    }

    @Test public void finishWaitsForTwentySixPixelsAndIsHiddenOnLoops() {
        var origin=new LabTransit.Stop("Начало",30,60,"a");
        double delta=26*360.0/(512*1024);
        var east=new LabTransit.Stop("Конец",30+delta,60,"b");
        var north=new LabTransit.Stop("Конец",30,60+delta/2,"c");
        assertEquals(10f,LabPath.finishZoom(origin,east,false),.001f);
        assertEquals(10f,LabPath.finishZoom(origin,north,false),.002f);
        assertEquals(15f,LabPath.finishZoom(origin,east,true),0);
        assertEquals(15f,LabPath.finishZoom(origin,new LabTransit.Stop("Возврат",31,60,"a"),false),0);
        assertEquals(15f,LabPath.finishZoom(origin,new LabTransit.Stop("Рядом",30,60),false),0);
    }

    @Test public void selectedLineLabelTintMatchesClassicThemeContrast() {
        assertEquals(0xff1353ad,LabPath.labelColor(0xff1a73f0,false));
        assertEquals(0xff7aaef6,LabPath.labelColor(0xff1a73f0,true));
        assertEquals(0xff485e65,LabPath.labelColor(0xff64828c,false));
        assertEquals(0xffa5b7bc,LabPath.labelColor(0xff64828c,true));
    }

    @Test public void stopCaptionsAreTrimmedAndLimitedWithoutSplittingEmoji() {
        assertEquals("Площадь Восстания",LabPath.caption("  Площадь Восстания "));
        assertEquals("я".repeat(48),LabPath.caption("я".repeat(55)));
        assertEquals("я".repeat(47),LabPath.caption("я".repeat(47)+"🚏"));
    }
}
