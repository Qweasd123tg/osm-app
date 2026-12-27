package app.sloi.map;

import static app.sloi.map.NativeOutdoorWindSolver.Grid;

/**
 * Unwrapped Mercator ground plane. All camera geometry is relative to a nearby origin:
 * float world coordinates would lose whole pixels at street zoom.
 */
final class NativeWindViewport {
    static final double METRES = 111320.0;
    static final double MAX_DETAIL_SCALE = 150.0;
    private static final double EARTH = 40075016.68557849;

    record Plan(Grid grid, boolean detail, boolean economy, int level) {
        /** MAP units (cells) per dp at the reference zoom of this streamlet lattice. */
        double units() { return 360.0 / (grid.dx() * (512L << level)); }
    }

    final double lon, lat, zoom, tilt, bearing, metresPerDp;
    final double west, north, east, south;
    private final double[] inverse;
    private final double centerY, world;
    final int width, height;

    /** Each pair is longitude, latitude. Corners run clockwise from top left. */
    NativeWindViewport(double lon, double lat, double zoom, double tilt, double bearing,
                       int width, int height, double... corners) {
        if (width <= 0 || height <= 0 || corners.length != 8 || !Double.isFinite(zoom) || zoom < 0 || zoom > 25
                || !Double.isFinite(lon) || !(Math.abs(lat) <= 85.1)) throw new IllegalArgumentException("camera");
        this.lon = wrap(lon);
        this.lat = lat;
        this.zoom = zoom;
        this.tilt = tilt;
        this.bearing = bearing;
        this.width = width;
        this.height = height;
        world = 512 * Math.pow(2, zoom);
        centerY = mercator(lat);
        metresPerDp = EARTH * Math.cos(Math.toRadians(lat)) / world;
        double left = this.lon, right = this.lon, top = lat, bottom = lat;
        for (int i = 0; i < 8; i += 2) {
            double lng = this.lon + wrap(corners[i] - this.lon), y = corners[i + 1];
            if (!Double.isFinite(lng) || !(Math.abs(y) <= 89.999)) throw new IllegalArgumentException("corners");
            left = Math.min(left, lng);
            right = Math.max(right, lng);
            top = Math.max(top, y);
            bottom = Math.min(bottom, y);
            corners[i] = (lng - this.lon) * world / 360;
            corners[i + 1] = (mercator(y) - centerY) * world;
        }
        west = left;
        east = right;
        north = top;
        south = bottom;
        inverse = inverseQuad(corners);
    }

    static double wrap(double degrees) { return degrees - 360 * Math.floor((degrees + 180) / 360); }
    static double mercator(double lat) {
        return .5 - Math.log(Math.tan(Math.PI / 4 + Math.toRadians(lat) / 2)) / (2 * Math.PI);
    }
    static double latitude(double y) {
        return Math.toDegrees(Math.atan(Math.sinh((.5 - y) * 2 * Math.PI)));
    }

    /**
     * The solve stays fixed to world cells. Snap to a coarse subgrid, leaving room around
     * the viewport for upstream obstacles, wakes and the next pan. In a tilted view the
     * far edge is much wider; prioritize the neighbourhood around the camera target.
     */
    boolean detail() { return metresPerDp * 100 <= MAX_DETAIL_SCALE; }

    Plan plan(boolean economy) {
        boolean local = detail();
        int budget = economy ? 132 : 192;
        double cos = Math.cos(Math.toRadians(Math.rint(lat * 16) / 16));
        double widthM = (east - west) * METRES * cos;
        double heightM = (north - south) * METRES;
        double margin = local ? Math.max(68, 105 * metresPerDp) : 120 * metresPerDp;
        double limit = local ? Math.min(2050, Math.max(470, 1810 * metresPerDp)) : 200000;
        double metresX = Math.min(limit, widthM + 2 * margin);
        double metresY = Math.min(limit, heightM + 2 * margin);
        double minimum = Math.max(1.25, Math.max(metresX, metresY) / budget);
        // Quarter octaves prevent a tiny change of zoom from moving every wall.
        double cell = 1.25 * Math.pow(2, Math.ceil(4 * Math.log(minimum / 1.25) / Math.log(2)) / 4);
        int columns = Math.min(budget, Math.max(32, 8 * (int) Math.ceil(metresX / (8 * cell))));
        int rows = Math.min(budget, Math.max(32, 8 * (int) Math.ceil(metresY / (8 * cell))));
        double dx = cell / (METRES * cos);
        double dy = cell / METRES;
        double x = lon + clamp((west + east) / 2 - lon, columns * dx * .23);
        double y = lat + clamp((north + south) / 2 - lat, rows * dy * .23);
        x = wrap(Math.rint(x / (dx * 8)) * (dx * 8));
        y = Math.rint(y / (dy * 8)) * (dy * 8);
        Grid grid = new Grid(x, y, cell, dx, dy, columns, rows);
        return new Plan(grid, local, economy, (int) Math.floor(zoom + .5));
    }

    private static double clamp(double x, double cap) { return Math.max(-cap, Math.min(cap, x)); }

    /** Inverse of the homography taking the unit screen to the visible ground quadrilateral. */
    private static double[] inverseQuad(double[] p) {
        double x1 = p[2] - p[4], x2 = p[6] - p[4], x3 = p[0] - p[2] + p[4] - p[6];
        double y1 = p[3] - p[5], y2 = p[7] - p[5], y3 = p[1] - p[3] + p[5] - p[7];
        double det = x1 * y2 - x2 * y1;
        if (!Double.isFinite(det) || Math.abs(det) < 1e-10) throw new IllegalArgumentException("empty ground");
        double g = (x3 * y2 - x2 * y3) / det, h = (x1 * y3 - x3 * y1) / det;
        double a = p[2] * (1 + g) - p[0], b = p[6] * (1 + h) - p[0], c = p[0];
        double d = p[3] * (1 + g) - p[1], e = p[7] * (1 + h) - p[1], f = p[1];
        double norm = a * e - b * d;
        if (!Double.isFinite(norm) || Math.abs(norm) < 1e-10) throw new IllegalArgumentException("empty ground");
        return new double[]{(e - f*h) / norm, (c*h - b) / norm, (b*f - e*c) / norm,
            (f*g - d) / norm, (a - c*g) / norm, (c*d - a*f) / norm,
            (d*h - g*e) / norm, (b*g - a*h) / norm, 1};
    }

    Projection projection(Grid grid) {
        double midX = wrap(grid.lon() - lon) * world / 360;
        double midY = (mercator(grid.lat()) - centerY) * world;
        double dx = grid.dx() * world / 360;
        double dy = grid.dy() * world / (360 * Math.cos(Math.toRadians(grid.lat())));
        double x = midX - grid.width() * .5 * dx, y = midY - grid.height() * .5 * dy;
        double[] h = inverse;
        return new Projection(h[0] * dx * width, h[1] * dy * width, (x*h[0] + y*h[1] + h[2]) * width,
            h[3] * dx * height, h[4] * dy * height, (x*h[3] + y*h[4] + h[5]) * height,
            h[6] * dx, h[7] * dy, x*h[6] + y*h[7] + 1);
    }

    /** Map a real ground tangent to screen north. Simply subtracting the map
     * bearing misses foreshortening and the perspective near the screen edges. */
    double screenBearing(double lng, double latitude, double heading) {
        if (!Double.isFinite(heading)) return Double.NaN;
        if (tilt < .01) return NativeOutdoorWindField.normalize(heading - bearing);
        double x = wrap(lng - lon)*world/360;
        double y = (mercator(latitude)-centerY)*world;
        double[] m = inverse;
        double z = m[6]*x + m[7]*y + 1;
        if (z <= .08) return Double.NaN;
        double u = (m[0]*x + m[1]*y + m[2])/z;
        double v = (m[3]*x + m[4]*y + m[5])/z;
        double east = Math.sin(Math.toRadians(heading)), south = -Math.cos(Math.toRadians(heading));
        double dx = width*((m[0]-u*m[6])*east + (m[1]-u*m[7])*south);
        double dy = height*((m[3]-v*m[6])*east + (m[4]-v*m[7])*south);
        return NativeOutdoorWindField.normalize(Math.toDegrees(Math.atan2(dx, -dy)));
    }

    record Projection(double a, double b, double c, double d, double e, double f, double g, double h, double k) {
        double depth(double x, double y) { return g*x + h*y + k; }
        double x(double x, double y) { return (a*x + b*y + c) / depth(x, y); }
        double y(double x, double y) { return (d*x + e*y + f) / depth(x, y); }
    }
}
