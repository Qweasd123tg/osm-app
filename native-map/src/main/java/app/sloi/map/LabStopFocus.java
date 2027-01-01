package app.sloi.map;

/** Unpadded camera centre that places the stop at ((width-right)/2, (height-bottom)/2). */
record LabStopFocus(double latitude, double longitude) {
    static LabStopFocus center(double lat, double lon, double zoom, double tilt, double bearing,
                               double density, int height, int right, int bottom) {
        if (height <= 0) return new LabStopFocus(lat, lon);
        // Invert MapLibre perspective (focal length 1.5 heights) at the destination zoom.
        double pitch = Math.toRadians(tilt), angle = Math.toRadians(bearing);
        double depth = 1 - bottom * Math.tan(pitch) / (3 * height);
        double radiansPerPixel = 2 * Math.PI / (512 * Math.pow(2, zoom) * density);
        double x = right * .5 * radiansPerPixel / depth;
        double y = bottom * .5 * radiansPerPixel / (depth * Math.cos(pitch));
        // Rotate the stop-to-centre vector into east/south Mercator axes.
        double east = x * Math.cos(angle) - y * Math.sin(angle);
        double south = x * Math.sin(angle) + y * Math.cos(angle);
        double north = Math.log(Math.tan(Math.toRadians(45 + lat / 2))) - south;
        north = Math.max(-Math.PI, Math.min(Math.PI, north));
        return new LabStopFocus(Math.toDegrees(Math.atan(Math.sinh(north))),
                Math.IEEEremainder(lon + Math.toDegrees(east), 360));
    }
}
