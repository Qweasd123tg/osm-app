package app.sloi.map;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class LabPathStyleTest {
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
