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

    record Plan(Grid grid, boolean detail, boolean economy, int level, int seedSide) {
        Plan(Grid grid, boolean detail, boolean economy, int level) {
            this(grid, detail, economy, level, Math.max(grid.width(), grid.height()));
        }
        int seedWidth() { return Math.min(grid.width(), seedSide); }
        int seedHeight() { return Math.min(grid.height(), seedSide); }
        /** MAP units (cells) per dp at the reference zoom of this streamlet lattice. */
        double units() { return 360.0 / (grid.dx() * (512L << level)); }
    }

    final double lon, lat, zoom, tilt, bearing, metresPerDp;
    final double west, north, east, south;
    private final double[] inverse;
    private final double centerY, world, flatWidth, flatHeight;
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
        // The two edges of a pitched viewport have reciprocal depth factors
        // 1-k and 1+k. Their harmonic mean recovers the unpitched map span
        // in logical pixels, independently of both rotation and density.
        double far = Math.hypot(corners[2]-corners[0], corners[3]-corners[1]);
        double near = Math.hypot(corners[4]-corners[6], corners[5]-corners[7]);
        flatWidth = Math.rint(4 * far * near / (far + near)) * .5;
        flatHeight = flatWidth * height / width;
        if (!(flatWidth > 0 && Double.isFinite(flatHeight))) throw new IllegalArgumentException("empty view");
    }

    static double wrap(double degrees) { return degrees - 360 * Math.floor((degrees + 180) / 360); }
    static double mercator(double lat) {
        return .5 - Math.log(Math.tan(Math.PI / 4 + Math.toRadians(lat) / 2)) / (2 * Math.PI);
    }
    static double latitude(double y) {
        return Math.toDegrees(Math.atan(Math.sinh((.5 - y) * 2 * Math.PI)));
    }

    boolean detail() { return metresPerDp * 100 <= MAX_DETAIL_SCALE; }

    /**
     * A marker halfway above a tall sheet can be more than a screen away
     * on the ground at 60° pitch. Move it towards the optical centre, leaving
     * room for the whole pin. The focal length is 1.5 viewport heights.
     */
    static double focusFraction(int width, int height, int right, int bottom, double tilt, double inset) {
        double angle = Math.toRadians(tilt);
        double radius = .40 * Math.max(width, height);
        double ground = Math.hypot(right*.5, bottom*.5 / Math.cos(angle));
        double factor = Math.min(1, radius / (ground + radius*bottom*Math.tan(angle)/(3*height)));
        if (right > 0) factor = Math.max(factor, (2*right-width+2*inset) / right);
        if (bottom > 0) factor = Math.max(factor, (2*bottom-height+2*inset) / bottom);
        return Math.min(1, factor);
    }

    Plan plan(boolean economy) { return plan(economy, null); }

    /** Keep the same physical volume while the camera can use its interior.
     * Only the projection, not street resolution, follows bearing and pitch.
     * The old field still refreshes whenever its geometry or forecast changes. */
    Plan plan(boolean economy, Plan previous) {
        boolean local = detail();
        int budget = economy ? 132 : 192;
        double cos = Math.cos(Math.toRadians(Math.rint(lat * 16) / 16));
        int level = (int) Math.floor(zoom + .5);
        if (local) {
            // Use the same latitude band as the grid spacing. Sampling
            // minute latitude changes exactly could toggle the resolution
            // at a quarter-octave boundary during an ordinary pan.
            double planningScale = EARTH * cos / world;
            double longest = Math.max(flatWidth, flatHeight) * planningScale;
            double diagonal = Math.hypot(flatWidth, flatHeight) * planningScale;
            double margin = Math.max(68, 105*planningScale);
            double side = Math.min(2050, Math.max(longest + 2*margin, 1.13*diagonal));
            double cell = resolution(side, budget);
            double dx = cell / (METRES*cos), dy = cell / METRES;

            // Reserve seeds for the centre and most of the visible ground
            // at maximum pitch, in any orientation. The ray through y=15%
            // of the screen at pitch 60° has depth factor 1/(1-.35*tan(60)/1.5).
            // Keep the original local resolution. At the minimum cell size
            // the unused cells of the budget can extend the useful area.
            double farY = .35 * flatHeight;
            double pitchRadius = Math.hypot(flatWidth*.5, farY*2) * planningScale
                / (1 - .35*Math.sqrt(3)/1.5);
            double seedSpan = Math.max(longest*1.78, 2*pitchRadius) + 16*cell;
            int n = cell <= 1.25
                ? Math.min(budget, roundCells(Math.max(side, seedSpan+16*cell) / cell))
                : budget;
            int seeds = Math.min(n, roundCells(seedSpan / cell));

            if (previous != null && previous.detail() && previous.economy() == economy
                    && Math.abs(zoom - previous.level()) <= .85) {
                var g = previous.grid();
                // Preserve the world anchors across a nearby grid change.
                // Reuse the pressure field only at the canonical resolution:
                // a coarse cell that no longer fits the zoom can close a
                // narrow street, and a smaller domain may cut it short.
                level = previous.level();
                if (g.cell() == cell && g.dx() == dx && g.dy() == dy
                        && g.width() == n && g.height() == n
                        && previous.seedWidth() == seeds && previous.seedHeight() == seeds) {
                    double x = Math.abs(g.x(lon) - g.width()*.5);
                    double y = Math.abs(g.y(lat) - g.height()*.5);
                    double radius = diagonal * .5 / cell + 8;
                    if (x+radius <= previous.seedWidth()*.5 && y+radius <= previous.seedHeight()*.5)
                        return previous;
                }
            }
            double x = wrap(Math.rint(lon/(dx*8)) * dx*8);
            double y = Math.rint(lat/(dy*8)) * dy*8;
            return new Plan(new Grid(x,y,cell,dx,dy,n,n), true, economy, level, seeds);
        }
        // The ambient overview has no street model. Cover the full projected area.
        double widthM = (east - west) * METRES * cos;
        double heightM = (north - south) * METRES;
        double margin = 120 * metresPerDp;
        double limit = 200000;
        double metresX = Math.min(limit, widthM + 2 * margin);
        double metresY = Math.min(limit, heightM + 2 * margin);
        double cell = resolution(Math.max(metresX, metresY), budget);
        int columns = Math.min(budget, roundCells(metresX / cell));
        int rows = Math.min(budget, roundCells(metresY / cell));
        double dx = cell / (METRES * cos);
        double dy = cell / METRES;
        double x = lon + clamp((west + east) / 2 - lon, columns * dx * .23);
        double y = lat + clamp((north + south) / 2 - lat, rows * dy * .23);
        x = wrap(Math.rint(x / (dx * 8)) * (dx * 8));
        y = Math.rint(y / (dy * 8)) * (dy * 8);
        Grid grid = new Grid(x, y, cell, dx, dy, columns, rows);
        return new Plan(grid, false, economy, level);
    }

    private static int roundCells(double value) { return Math.max(32, 8 * (int)Math.ceil(value / 8)); }

    private static double resolution(double span, int budget) {
        double minimum = Math.max(1.25, span / budget);
        return 1.25 * Math.pow(2, Math.ceil(4 * Math.log(minimum / 1.25) / Math.log(2)) / 4);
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
