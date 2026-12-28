package app.sloi.map;

import java.util.List;

import org.junit.Test;

import static app.sloi.map.NativeOutdoorWindField.Reading;
import static app.sloi.map.NativeOutdoorWindSolver.Footprint;
import static app.sloi.map.NativeOutdoorWindSolver.Sample;
import static app.sloi.map.NativeOutdoorWindSolver.ambientRatio;
import static app.sloi.map.NativeWindMotionTest.*;
import static org.junit.Assert.*;

/** The inspector must compare speeds at equal heights, including above the roof. */
public final class NativeWindProfileTest {
    private static final Reading WEST = new Reading(5, 270, 7);

    @Test public void heightsFollowTheActualSliceCentresAndCompareLikeWithLike() {
        Sample[] samples = new Sample[8];
        for (int i = 0; i < samples.length; i++) {
            double open = ambientRatio(i);
            samples[i] = new Sample(open, 0, open, false);
        }
        var rows = NativeWindProfile.rows(samples, WEST);
        String[] expected = {"103", "66", "42", "27", "17", "10", "5,25", "1,75"};
        assertEquals(expected.length, rows.size());
        double previous = 1;
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            assertEquals(expected[i] + " м", row.height());
            assertEquals(1, row.band());
            assertTrue(row.hasReferenceMarker());
            assertEquals(row.fraction(), row.referenceFraction(), 1e-10);
            assertEquals(row.speed(), row.referenceSpeed());
            assertEquals(90, row.bearing(), 1e-8);
            assertTrue(row.fraction() > 0 && row.fraction() < previous);
            previous = row.fraction();
        }
        assertEquals("5 м/с", rows.get(5).speed());
        assertEquals("2,5 м/с", rows.get(7).speed());

        samples[7] = new Sample(0, -8, 8, false);
        samples[6] = new Sample(0, 1, 1, false);
        samples[5] = new Sample(0, 0, 0, false);
        samples[4] = new Sample(0, 0, 0, true);
        samples[3] = null;
        var jet = NativeWindProfile.rows(samples, WEST);
        assertEquals(1, jet.get(0).fraction(), 0);
        assertEquals(.125, jet.get(1).fraction(), 0);
        assertEquals(0, jet.get(0).bearing(), 0);
        assertEquals(180, jet.get(1).bearing(), 0);
        assertEquals(2, jet.get(0).band());
        assertEquals(0, jet.get(1).band());
        assertTrue(jet.get(1).referenceFraction() > jet.get(1).fraction());
        assertTrue(jet.get(0).referenceFraction() < jet.get(0).fraction());
        var card = new NativeWindPanel.Model("Ветер", "", "", "", "", 0, 1, List.of());
        assertEquals("5 м/с · 100 % от фона", card.withProfile(rows, true, 2, false).foldedDetail());
        assertEquals("Здание", card.withProfile(jet, true, 4, false).foldedDetail());
        assertEquals("0 м/с", jet.get(2).speed());
        assertTrue(Double.isNaN(jet.get(2).bearing()));
        assertEquals("Здание", jet.get(3).speed());
        assertEquals("Нет данных", jet.get(4).speed());
        assertFalse(jet.get(3).hasReferenceMarker());
        assertFalse(jet.get(4).hasReferenceMarker());
    }

    @Test public void passageAndRooftopCanBeOpenAtOneCoordinate() throws Exception {
        var g = grid();
        var arch = new Footprint(footprint(g, 62,60, 72,60, 72,73, 62,73).rings(), 35, 8);
        var field = build(g, WEST.from(), List.of(arch, footprint(g, 45,45, 53,45, 53,54, 45,54)));
        var p = point(g, 67.5, 64.5);
        var column = field.column(p.longitude(), p.latitude());
        assertEquals(8, column.length);
        for (int i = 0; i < column.length; i++) {
            assertNotNull("missing level " + i, column[i]);
            assertEquals(i >= 2 && i <= 4, column[i].blocked());
        }
        assertEquals(field.sample(p.longitude(), p.latitude()), column[0]);
        // A wing much thinner than the cell still masks its real floors.
        var wing = new Footprint(footprint(g, 31.1,31, 31.3,31, 31.3,35, 31.1,35).rings(), 17, 10);
        var walls = new NativeWindWalls(g, List.of(wing));
        assertEquals(1 << 2, walls.occupiedLevels(31.2, 33));
        assertEquals(0, walls.occupiedLevels(31.5, 33));
        assertFalse(walls.contains(31.2, 33));
        var thin = build(g, WEST.from(), List.of(wing));
        assertFalse(thin.local());
        var profile = new NativeWindProfile();
        var underneath = point(g, 31.2, 33);
        var rows = profile.at(thin, WEST, underneath.longitude(), underneath.latitude());
        assertEquals("Здание", rows.get(5).speed());
        assertEquals("Нет данных", rows.get(7).speed());
        assertTrue(profile.at(thin, WEST, g.lon(), g.lat()).isEmpty());
    }

    @Test public void rowsInvalidateOnTimePointDirectionCoverageAndCalm() throws Exception {
        var g = grid();
        var field = build(g, WEST.from(), List.of(footprint(g, 61,60, 72,60, 72,72, 61,72)));
        var cache = new NativeWindProfile();
        var first = cache.at(field, WEST, g.lon(), g.lat());
        assertEquals("Здание", first.get(7).speed());
        assertSame(first, cache.at(field, new Reading(5, -90, 12), g.lon(), g.lat()));
        var faster = cache.at(field, new Reading(10, 270, 11), g.lon(), g.lat());
        assertNotEquals(first.get(0).speed(), faster.get(0).speed());
        assertEquals(first.get(0).fraction(), faster.get(0).fraction(), 0);
        var p = point(g, 18, 40);
        var open = cache.at(field, WEST, p.longitude(), p.latitude());
        assertTrue(open.get(7).hasReferenceMarker());
        assertTrue(cache.at(field, WEST, g.lon() + 3, g.lat()).isEmpty());
        assertTrue(cache.at(field, new Reading(5, 45, 6), g.lon(), g.lat()).isEmpty());
        assertTrue(cache.at(field, new Reading(0, 270, 0), g.lon(), g.lat()).isEmpty());
        assertTrue(cache.at(field, null, g.lon(), g.lat()).isEmpty());
        assertTrue(cache.at(null, WEST, g.lon(), g.lat()).isEmpty());
        assertTrue(cache.at(build(g, 270, List.of()), WEST, g.lon(), g.lat()).isEmpty());
        assertNotSame(first, cache.at(field, WEST, g.lon(), g.lat()));
    }
}
