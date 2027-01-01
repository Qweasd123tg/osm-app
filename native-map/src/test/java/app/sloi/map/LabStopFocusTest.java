package app.sloi.map;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class LabStopFocusTest {
    @Test public void stopProjectsToVisibleCenter() {
        check(16.25, 0, 0, 3);
        check(18.5, 45, 72, 2.625);
        check(16.25, 60, 315, 1);
    }

    private static void check(double zoom, double tilt, double bearing, double density) {
        int height = 2000, bottom = 780, right = (int)Math.round(64 * density);
        double lat = 59.93, lon = 179.999999;
        var center = LabStopFocus.center(lat, lon, zoom, tilt, bearing, density, height, right, bottom);
        // Forward-project the stop relative to the new camera, including the date line.
        double world = 512 * Math.pow(2, zoom) * density;
        double east = Math.IEEEremainder(lon - center.longitude(), 360) * world / 360;
        double south = world * Math.log(Math.tan(Math.toRadians(45 + center.latitude()/2))
                / Math.tan(Math.toRadians(45 + lat/2))) / (2 * Math.PI);
        double angle = Math.toRadians(bearing), pitch = Math.toRadians(tilt);
        double x = east * Math.cos(angle) + south * Math.sin(angle);
        double y = south * Math.cos(angle) - east * Math.sin(angle);
        double scale = 1.5 * height / (1.5 * height - y * Math.sin(pitch));
        assertEquals(-right / 2., x * scale, .001);
        assertEquals(-bottom / 2., y * Math.cos(pitch) * scale, .001);
    }
}
