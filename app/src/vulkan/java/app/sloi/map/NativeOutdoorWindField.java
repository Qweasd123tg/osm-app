package app.sloi.map;

import java.util.List;

import static app.sloi.map.NativeOutdoorWindSolver.Field;
import static app.sloi.map.NativeOutdoorWindSolver.Footprint;
import static app.sloi.map.NativeOutdoorWindSolver.Sample;
import static app.sloi.map.NativeWindViewport.Plan;

/** Immutable geometry shared by map animation and point readings. Built on the wind worker. */
final class NativeOutdoorWindField {
    static final double PEDESTRIAN = Math.log1p(1.75 / .5) / Math.log1p(10 / .5);
    static final double STILL = .035;
    record Reading(double speed, double from, double gust) {
        Reading {
            if (!(speed >= 0 && speed <= 140) || !Double.isFinite(from))
                throw new IllegalArgumentException("wind");
            from = normalize(from);
        }
        double towards() { return normalize(from + 180); }
        boolean calm() { return speed < .05; }
        double atPedestrianHeight(double factor) { return speed * PEDESTRIAN * factor; }
        boolean hasDirection(double ratio) { return ratio > STILL && atPedestrianHeight(ratio) >= .10; }
    }

    record Result(Plan plan, double from, Field model, NativeWindWalls walls,
                  NativeOutdoorWindMotion.Trail[] trails, byte[] ratios,
                  NativeOutdoorWindMotion.Trail[] lines) {
        boolean local() { return model.blocks() > 0; }
        Sample sample(double lon, double lat) {
            double x = model.grid().x(lon), y = model.grid().y(lat);
            if (walls.contains(x, y)) return new Sample(0, 0, 0, true);
            if (!local()) return null;
            Sample value = model.sampleGrid(x, y);
            // The model can close a narrow street or a strip of pavement next to
            // a facade. Only exact footprints can identify a tap as indoors.
            return value != null && value.blocked() ? null : value;
        }
    }

    static double normalize(double deg) { return deg - 360 * Math.floor(deg / 360); }
    static double towards(Sample sample) {
        if (sample == null || sample.blocked() || sample.ratio() <= STILL) return Double.NaN;
        return normalize(Math.toDegrees(Math.atan2(sample.east(), -sample.south())));
    }

    // Relative to the incident speed at the same height. Keep the old inspector's bands.
    static int band(double ratio) { return ratio < .66 ? 0 : ratio < 1.14 ? 1 : 2; }

    private Result previous;
    private List<Footprint> obstacles;

    Result build(Plan plan, double from, List<Footprint> buildings) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        boolean same = previous != null && previous.plan.grid().equals(plan.grid()) && buildings.equals(obstacles);
        boolean reuse = same && previous.from == from && previous.plan.economy() == plan.economy();
        if (reuse && previous.plan.equals(plan)) return previous;
        var grid = plan.grid();
        NativeWindWalls walls = same ? previous.walls : new NativeWindWalls(grid, buildings);
        var model = reuse ? previous.model : NativeOutdoorWindSolver.solve(
            NativeOutdoorWindSolver.raster(grid, buildings), from, plan.economy() ? 18 : 34);
        var trails = NativeOutdoorWindMotion.trace(plan, model, walls);
        var lines = model.blocks() > 0 && !plan.economy()
            ? NativeOutdoorWindMotion.streamlines(plan, model, walls, trails)
            : new NativeOutdoorWindMotion.Trail[0];
        byte[] ratios = reuse ? previous.ratios : speeds(model, walls);
        var result = new Result(plan, from, model, walls, trails, ratios, lines);
        previous = result;
        obstacles = buildings;
        return result;
    }

    /** 0 = masked, 1..255 encode a continuous ratio at grid centres for the optional scalar layer. */
    private static byte[] speeds(Field field, NativeWindWalls walls) throws InterruptedException {
        if (field.blocks() == 0) return null;
        int w = field.grid().width(), h = field.grid().height();
        byte[] values = new byte[w * h];
        for (int y = 1; y < h - 1; y++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            for (int x = 1; x < w - 1; x++) {
                int i = y * w + x;
                if (!Float.isFinite(field.east()[i]) || walls.contains(x + .5, y + .5)) continue;
                double speed = Math.hypot(field.east()[i], field.south()[i]);
                values[i] = (byte) (1 + Math.min(254, (int) Math.round(127 * speed)));
            }
        }
        return values;
    }
}
