package app.sloi.map;

import org.junit.Test;

import static org.junit.Assert.*;

public class LabCardMotionTest {
    @Test public void sheetReleaseUsesClassicDistanceAndSpeedThresholds() {
        assertFalse(LabCardMotion.dismiss(-50, 400, 50));
        assertFalse(LabCardMotion.dismiss(34, 450, 30));
        assertTrue(LabCardMotion.dismiss(35, 450, 60));
        assertFalse(LabCardMotion.dismiss(95, 450, 500));
        assertTrue(LabCardMotion.dismiss(96, 450, 500));
        assertTrue(LabCardMotion.dismiss(48, 200, 500));
    }

    @Test public void routeRailSnapsOnlyToAdjacentCard() {
        assertEquals(0, LabCardMotion.page(52, 360, 1000));
        assertEquals(1, LabCardMotion.page(-48, 360, 80));
        assertEquals(-1, LabCardMotion.page(200, 360, 1000));
        assertEquals(1, LabCardMotion.page(-360, 360, 900));
        assertEquals(0, LabCardMotion.page(12, 360, 15));
    }
}
