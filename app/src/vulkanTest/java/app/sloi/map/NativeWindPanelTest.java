package app.sloi.map;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class NativeWindPanelTest {
    @Test public void flowBearingNormalizesAndSuppressesMissingDirection() {
        var east = panel(450.1, 1, List.of());
        assertEquals(90., east.bearing(), 0.);
        assertEquals(0., panel(359.9, 1, List.of()).bearing(), 0.);
        assertTrue(Double.isNaN(panel(Double.NaN, 1, List.of()).bearing()));
        assertTrue(Double.isNaN(panel(Double.POSITIVE_INFINITY, 1, List.of()).bearing()));
        assertTrue(Double.isNaN(panel(-1., 1, List.of()).bearing()));
    }

    @Test public void modelProtectsTheForecastFromLaterCallerMutations() {
        var hours = new ArrayList<NativeWindPanel.Hour>();
        for (int i = 0; i < 31; i++) {
            hours.add(new NativeWindPanel.Hour("Час " + i, "4,5", i == 0));
        }
        var result = panel(270., 10, hours);
        hours.clear();
        assertEquals(25, result.hours().size());
        assertEquals("Час 0", result.hours().get(0).label());
        assertTrue(result.hours().get(0).selected());
        assertFalse(result.hours().get(1).selected());
        assertEquals(2, result.band());
        assertEquals(0, panel(0., -10, null).band());
        assertTrue(panel(0., 1, null).hours().isEmpty());
    }

    @Test public void missingWeatherTextCanStillPresentAStatusAndSettings() {
        var model = new NativeWindPanel.Model("Нет данных", null, null, null, null,
            -1, 1, null);
        assertEquals("Нет данных", model.chip());
        assertEquals("", model.title());
        assertEquals("", model.detail());
        assertEquals("", model.reference());
        assertEquals("", model.source());
        assertTrue(model.hours().isEmpty());
    }

    @Test public void quantitativeScaleUsesTheUnroundedOpenGroundSpeed() {
        var base = panel(180., 1, List.of(new NativeWindPanel.Hour("Сейчас", "3,4", true)));
        assertFalse(base.hasScale());
        assertEquals("", base.scaleMiddle());
        var scaled = base.withScale(2.45);
        assertTrue(scaled.hasScale());
        assertEquals(2.45, scaled.openSpeed(), 0.);
        assertEquals("2,5 м/с", scaled.scaleMiddle());
        assertEquals("≥ 4,9 м/с", scaled.scaleHigh());
        assertTrue(scaled.scaleDescription().contains("На открытом месте " + scaled.scaleMiddle()));
        assertEquals(base.chip(), scaled.chip());
        assertEquals(base.hours(), scaled.hours());
        assertEquals(base.bearing(), scaled.bearing(), 0.);
        assertEquals(base.band(), scaled.band());
    }

    @Test public void scaleRequiresAFiniteMeaningfulReferenceSpeed() {
        var model = panel(0., 1, List.of());
        for (double unavailable : new double[]{Double.NaN, Double.POSITIVE_INFINITY, 0., -.1, .099, Double.MAX_VALUE}) {
            var scaled = model.withScale(unavailable);
            assertFalse(scaled.hasScale());
            assertTrue(Double.isNaN(scaled.openSpeed()));
            assertEquals("", scaled.scaleMiddle());
            assertEquals("", scaled.scaleHigh());
            assertEquals("", scaled.scaleDescription());
        }
        assertTrue(model.withScale(.1).hasScale());
        assertEquals("≥ 0,2 м/с", model.withScale(.1).scaleHigh());
    }

    private static NativeWindPanel.Model panel(double bearing, int band, List<NativeWindPanel.Hour> hours) {
        return new NativeWindPanel.Model("5,3 м/с", "Ветер в точке", "2,3 м/с",
            "На 10 м · от СЗ", "Open-Meteo", bearing, band, hours);
    }
}
