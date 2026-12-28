package app.sloi.map;

import org.junit.Test;
import org.maplibre.geojson.Point;

import static app.sloi.map.NativeWindPin.Pose;
import static org.junit.Assert.*;

public class NativeWindPinTest {
    @Test public void equivalentCoordinatesAndHeadingsKeepTheCachedPoint() {
        var initial = Pose.at(-180, -0.0, 90, 1, false);
        assertEquals(initial, Pose.at(180, 0, 450, 1, false));
        assertEquals(initial, Pose.at(540, 0, 89.999999999, 1, false));
        assertEquals(Pose.at(20, 60, 0, 0, false),
            Pose.at(20, 60, -0.000000001, 0, false));

        assertEquals(Pose.at(20, 60, Double.NaN, 2, true),
            Pose.at(20, 60, Double.NEGATIVE_INFINITY, 2, true));
        assertNotEquals(initial, Pose.at(-180, 0, 90.11, 1, false));
        assertNotEquals(initial, Pose.at(-179.999, 0, 90, 1, false));
        assertNotEquals(initial, Pose.at(-180, 0, 90, 2, false));
        assertNotEquals(initial, Pose.at(-180, 0, 90, 1, true));
    }

    @Test public void spriteAndBearingDescribeTheWorldPointAndCurrentPalette() {
        var directional = Pose.at(30.31973, 59.87550, 270, 0, false).feature();
        var stationary = Pose.at(30.31973, 59.87550, Double.NaN, 0, false).feature();
        var night = Pose.at(30.31973, 59.87550, 270, 2, true).feature();
        assertEquals("wind-probe", directional.id());
        assertEquals(directional.id(), stationary.id());
        assertEquals(directional.id(), night.id());
        assertEquals(Point.fromLngLat(30.31973, 59.87550), directional.geometry());
        assertEquals(directional.geometry(), stationary.geometry());
        assertEquals(270f, directional.getNumberProperty("bearing").floatValue(), 0);
        assertEquals(0f, stationary.getNumberProperty("bearing").floatValue(), 0);
        assertTrue(directional.getStringProperty("image").endsWith("-arrow"));
        assertTrue(stationary.getStringProperty("image").endsWith("-dot"));
        assertNotEquals(directional.getStringProperty("image"), night.getStringProperty("image"));
        assertEquals("#00676e", directional.getStringProperty("ink"));
        assertEquals("#ffffff", directional.getStringProperty("surface"));
        assertEquals("#1a202c", night.getStringProperty("surface"));
    }

    @Test public void invalidCoordinatesCannotReachTheStyleSource() {
        assertNull(Pose.at(Double.NaN, 59, 270, 0, false));
        assertNull(Pose.at(30, Double.POSITIVE_INFINITY, 270, 0, false));
        assertNull(Pose.at(30, -90.01, 270, 0, false));
        assertEquals(0, Pose.at(30, 59, 270, -1, false).band());
        assertEquals(2, Pose.at(30, 59, 270, 3, false).band());
    }
}
