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

    @Test public void profileSliceUsesOneBoundedScaleAndOmitsDirectionInsideBuildings() {
        var top = new NativeWindPanel.Level("103 м", "8 м/с", 359.9, 3, 1.2);
        assertEquals(1., top.fraction(), 0.);
        assertEquals(2, top.band());
        assertEquals(0., top.bearing(), 0.);
        assertTrue(top.description().contains("0° от севера"));
        var blocked = new NativeWindPanel.Level("17 м", "Здание", 90, 1, -1);
        assertEquals(-1., blocked.fraction(), 0.);
        assertTrue(Double.isNaN(blocked.bearing()));
        assertEquals("На высоте 17 м. Здание", blocked.description());
        var unknown = new NativeWindPanel.Level("10 м", null, 12, -2, Double.NaN);
        assertEquals("Нет данных", unknown.speed());
        assertEquals(0, unknown.band());
        assertEquals(-1., unknown.fraction(), 0.);
        assertTrue(Double.isNaN(unknown.bearing()));
        var calm = new NativeWindPanel.Level("1,75 м", "0 м/с", Double.NaN, 0, 0);
        assertEquals(0., calm.fraction(), 0.);
        assertTrue(Double.isNaN(calm.bearing()));
    }

    @Test public void profileAvailabilityAndReturnChangeOnlyTheIntendedActions() {
        var base = panel(270., 1, List.of(new NativeWindPanel.Hour("Сейчас", "5,5", true)))
            .withScale(2.45);
        assertFalse(base.hasProfile());
        assertEquals(4, base.leftCommand());
        assertEquals(3, base.rightCommand());
        var levels = new ArrayList<NativeWindPanel.Level>();
        for (int i = 0; i < 11; i++) {
            levels.add(new NativeWindPanel.Level((103-i) + " м", "8 м/с", 90, 1, 1));
        }
        var available = base.withProfile(levels, false);
        var profile = available.withProfile(levels, true).withScale(3.2);
        levels.clear();
        assertTrue(available.hasProfile());
        assertFalse(available.profileShowing());
        assertEquals("По высоте", available.leftLabel());
        assertEquals(5, available.leftCommand());
        assertTrue(profile.profileShowing());
        assertEquals(8, profile.levels().size());
        assertEquals("103 м", profile.levels().get(0).height());
        assertEquals("Назад", profile.leftLabel());
        assertEquals(5, profile.leftCommand());
        assertEquals("О модели", profile.rightLabel());
        assertEquals(4, profile.rightCommand());
        assertEquals(3.2, profile.openSpeed(), 0.);
        assertEquals(base.hours(), profile.hours());
        assertEquals(base.title(), profile.title());
        assertFalse(base.withProfile(null, true).profileShowing());

        var offscreen = profile.withReturn();
        assertTrue(offscreen.returnToPoint());
        assertFalse(offscreen.profileShowing());
        assertFalse(offscreen.hasProfile());
        assertEquals("К точке", offscreen.leftLabel());
        assertEquals(6, offscreen.leftCommand());
        assertEquals(3, offscreen.rightCommand());
        assertEquals(profile.openSpeed(), offscreen.openSpeed(), 0.);
        assertEquals(offscreen.leftCommand(), offscreen.withScale(2).leftCommand());
    }

    @Test public void referenceMarkerUsesTheSameBoundedScaleAndAccessibleSpeed() {
        var reference = new NativeWindPanel.Level("66 м", "6 м/с", 45, 1, .60, .8, "8 м/с");
        assertTrue(reference.hasReferenceMarker());
        assertEquals(.8, reference.referenceFraction(), 0.);
        assertEquals("8 м/с", reference.referenceSpeed());
        assertTrue(reference.description().endsWith(". На открытом месте 8 м/с"));
        var blocked = new NativeWindPanel.Level("17 м", "Здание", Double.NaN, 1, -1, .5, "5 м/с");
        assertFalse(blocked.hasReferenceMarker());
        assertTrue(blocked.description().endsWith(". На открытом месте 5 м/с"));
        var old = new NativeWindPanel.Level("1,75 м", "0 м/с", Double.NaN, 0, 0);
        assertEquals(-1., old.referenceFraction(), 0.);
        assertFalse(old.hasReferenceMarker());
        assertEquals("", old.referenceSpeed());
        assertEquals("Риска — ветер на открытом месте · север ↑",
            panel(270, 1, List.of()).withProfile(List.of(reference, old), true).profileNote());
        assertEquals("Стрелки по ветру · север вверху",
            panel(270, 1, List.of()).withProfile(List.of(old, blocked), true).profileNote());
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -.1}) {
            var unknown = new NativeWindPanel.Level("103 м", "8 м/с", 90, 2, 1, invalid, null);
            assertEquals(-1., unknown.referenceFraction(), 0.);
            assertFalse(unknown.hasReferenceMarker());
            assertEquals("", unknown.referenceSpeed());
        }
        var upper = new NativeWindPanel.Level("103 м", "8 м/с", 90, 2, 1, 1.1, "9 м/с");
        assertEquals(1., upper.referenceFraction(), 0.);
    }

    @Test public void profileHeightSelectionHasSeparateCommandsAndPersistsThroughCopies() {
        List<NativeWindPanel.Level> levels = new ArrayList<>();
        String[] heights = {"103 м", "66 м", "42 м", "27 м", "17 м", "10 м", "5,25 м", "1,75 м"};
        for (String height : heights) {
            levels.add(new NativeWindPanel.Level(height, "Здание", Double.NaN, 1, -1));
        }
        var base = panel(90, 1, List.of());
        var ground = base.withProfile(levels, true);
        assertEquals(0, ground.activeLevel());
        assertEquals(7, ground.activeRow());
        assertFalse(ground.pendingLevel());
        assertEquals("Ветер на 1,75 м", ground.profileTitle());
        for (int row = 0; row < 8; row++) {
            assertEquals(207 - row, ground.levelCommand(row));
        }
        assertEquals(0, ground.levelCommand(-1));
        assertEquals(0, ground.levelCommand(8));
        var pending = ground.withProfile(levels, true, 2, true).withScale(4);
        assertEquals(2, pending.activeLevel());
        assertEquals(5, pending.activeRow());
        assertTrue(pending.pendingLevel());
        assertEquals("Считаем ветер на 10 м…", pending.profileTitle());
        assertEquals(202, pending.levelCommand(5));
        var offscreen = pending.withReturn();
        assertEquals(2, offscreen.activeLevel());
        assertTrue(offscreen.pendingLevel());
        assertEquals(0, offscreen.levelCommand(5));
        assertEquals(0, ground.withProfile(levels, false, 0, false).levelCommand(7));
        assertEquals(7, base.withProfile(levels, true, 10, false).activeLevel());
        assertEquals(0, base.withProfile(levels, true, -1, false).activeLevel());
    }

    @Test public void foldedProfilePreservesTheSelectedSliceAndBoundsNeighborActions() {
        var levels = List.of(
            new NativeWindPanel.Level("103 м", "8 м/с", 45, 2, 1),
            new NativeWindPanel.Level("66 м", "6 м/с", 45, 1, .7),
            new NativeWindPanel.Level("42 м", "4 м/с", 45, 1, .5),
            new NativeWindPanel.Level("27 м", "2 м/с", 45, 0, .25),
            new NativeWindPanel.Level("17 м", "Здание", Double.NaN, 1, -1),
            new NativeWindPanel.Level("10 м", "Нет данных", Double.NaN, 1, -1),
            new NativeWindPanel.Level("5,25 м", "0 м/с", Double.NaN, 0, 0),
            new NativeWindPanel.Level("1,75 м", "1 м/с", 90, 0, .125));
        var base = panel(90, 1, List.of());
        assertFalse(base.withFolded(true).folded());
        var ground = base.withProfile(levels, true).withFolded(true);
        assertTrue(ground.profileShowing());
        assertTrue(ground.folded());
        assertEquals("Ветер на 1,75 м", ground.profileTitle());
        assertEquals("1 м/с", ground.foldedDetail());
        assertEquals("Ниже", ground.neighborLabel(-1));
        assertEquals(0, ground.neighborCommand(-1));
        assertEquals("Выше · 5,25 м", ground.neighborLabel(1));
        assertEquals(201, ground.neighborCommand(1));
        var pending = ground.withProfile(levels, true, 3, true).withScale(4);
        assertTrue(pending.folded());
        assertEquals("Здание", pending.foldedDetail());
        assertEquals("Считаем ветер на 17 м…", pending.profileTitle());
        assertEquals("Ниже · 10 м", pending.neighborLabel(-1));
        assertEquals(202, pending.neighborCommand(-1));
        assertEquals(204, pending.neighborCommand(1));
        var top = pending.withProfile(levels, true, 7, false);
        assertEquals(206, top.neighborCommand(-1));
        assertEquals("Выше", top.neighborLabel(1));
        assertEquals(0, top.neighborCommand(1));
        assertFalse(top.withReturn().folded());
        assertFalse(top.withProfile(levels, false).folded());
        var expanded = pending.withFolded(false);
        assertTrue(expanded.profileShowing());
        assertEquals(3, expanded.activeLevel());
        assertTrue(expanded.pendingLevel());
        assertEquals(0, expanded.neighborCommand(1));
    }

    private static NativeWindPanel.Model panel(double bearing, int band, List<NativeWindPanel.Hour> hours) {
        return new NativeWindPanel.Model("5,3 м/с", "Ветер в точке", "2,3 м/с",
            "На 10 м · от СЗ", "Open-Meteo", bearing, band, hours);
    }
}
