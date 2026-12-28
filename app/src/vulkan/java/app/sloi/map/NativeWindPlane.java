package app.sloi.map;

import static app.sloi.map.NativeOutdoorWindSolver.Grid;
import static app.sloi.map.NativeWindViewport.Plan;
import static app.sloi.map.NativeWindViewport.latitude;
import static app.sloi.map.NativeWindViewport.mercator;

/** North-up plane shared by the solver, speed tint and fixed paths.
 * Its pixels are independent of camera bearing and pitch. Longitudes
 * stay unwrapped across the date line. */
record NativeWindPlane(double west, double north, double east, double south,
                       int width, int height, float density, double zoom) {
    static NativeWindPlane tint(Grid grid) {
        double zoom = Math.log(360 / (512 * grid.dx())) / Math.log(2);
        return around(grid, grid.width(), grid.height(), grid.width(), grid.height(), 1,
            Math.max(0, Math.min(25, zoom)));
    }

    static NativeWindPlane paths(Plan plan, double zoom, float density) {
        Grid grid = plan.grid();
        // At close zoom the solver includes a large upstream margin. Use
        // the texture budget on the seeded region and a small guard band.
        double width = Math.min(grid.width(), plan.seedWidth() + 16);
        double height = Math.min(grid.height(), plan.seedHeight() + 16);
        double cellsPerDp = 360 / (grid.dx() * 512 * Math.pow(2, zoom));
        int limit = plan.economy() ? 1024 : 1536;
        double scale = Math.min(limit / Math.max(width, height), Math.max(1.5, density) / cellsPerDp);
        int pixelsX = Math.max(1, (int)Math.round(width*scale));
        int pixelsY = Math.max(1, (int)Math.round(height*scale));
        return around(grid, width, height, pixelsX, pixelsY, (float)(scale*cellsPerDp), zoom);
    }

    private static NativeWindPlane around(Grid g, double columns, double rows, int w, int h,
                                          float density, double zoom) {
        double dx = columns * .5 * g.dx();
        double dy = rows * .5 * g.dy() / (360 * Math.cos(Math.toRadians(g.lat())));
        double y = mercator(g.lat());
        return new NativeWindPlane(g.lon()-dx, latitude(y-dy), g.lon()+dx, latitude(y+dy),
            w, h, density, zoom);
    }

    NativeWindViewport camera(Grid g) {
        return new NativeWindViewport(g.lon(), g.lat(), zoom, 0, 0, width, height,
            west,north, east,north, east,south, west,south);
    }
}
