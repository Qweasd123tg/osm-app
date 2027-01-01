package app.sloi.map;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.IntSupplier;

import static app.sloi.map.NativeOutdoorWindSolver.Field;
import static app.sloi.map.NativeOutdoorWindSolver.Footprint;
import static app.sloi.map.NativeOutdoorWindSolver.Sample;
import static app.sloi.map.NativeWindViewport.Plan;

/** Immutable geometry shared by map animation and point readings. Built on the wind worker. */
final class NativeOutdoorWindField {
    enum Model {
        CLASSIC, PROJECTED;

        static Model fromSetting(String saved) {
            return "projected".equals(saved) ? PROJECTED : CLASSIC;
        }
    }

    final Model model;

    NativeOutdoorWindField() { this(Model.CLASSIC); }
    NativeOutdoorWindField(Model model) { this.model = model; }

    enum Paths { STREAMLINES, PARTICLES, BOTH }
    private static final NativeOutdoorWindMotion.Trail[] EMPTY = new NativeOutdoorWindMotion.Trail[0];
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
        double atLevel(int level, double factor) {
            return atPedestrianHeight(NativeOutdoorWindSolver.ambientRatio(level) * factor);
        }
        boolean hasDirection(double ratio) { return ratio > STILL && atPedestrianHeight(ratio) >= .10; }
        boolean hasDirection(int level, double ratio) { return ratio > STILL && atLevel(level, ratio) >= .10; }
    }

    /** model is the active horizontal slice relative to open wind at its
     * height; volume holds all eight levels in the pedestrian reference. */
    record Result(Plan plan, double from, Field model, NativeWindWalls walls,
                  NativeOutdoorWindMotion.Trail[] trails, byte[] ratios,
                  NativeOutdoorWindMotion.Trail[] lines, int level, Field volume) {
        Result(Plan plan, double from, Field model, NativeWindWalls walls,
               NativeOutdoorWindMotion.Trail[] trails, byte[] ratios,
               NativeOutdoorWindMotion.Trail[] lines) {
            this(plan, from, model, walls, trails, ratios, lines, 0, model);
        }
        boolean local() { return model.blocks() > 0; }
        boolean hasPaths() { return trails.length != 0 || lines.length != 0; }
        boolean covers(double lon, double lat) {
            var g = model.grid();
            double x = g.x(lon), y = g.y(lat);
            return model.coversGrid(x, y);
        }
        Sample[] column(double lon, double lat) {
            if (!covers(lon, lat)) return null;
            double x = model.grid().x(lon), y = model.grid().y(lat);
            int mask = walls.occupiedLevels(x,y);
            if (!local() && mask == 0) return null;
            Sample[] column = new Sample[NativeOutdoorWindSolver.LEVEL_COUNT];
            for (int i = 0; i < column.length; i++) {
                if ((mask & (1 << i)) != 0) {
                    column[i] = new Sample(0, 0, 0, true);
                } else if (local()) {
                    // A sub-cell building can be the only exact footprint
                    // in the district. Don't fill its open floors with a
                    // fictitious local estimate when no block was resolved.
                    Sample value = volume.sampleGrid(x, y, i);
                    column[i] = value != null && value.blocked() ? null : value;
                }
            }
            return column;
        }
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

    // Worker-local. A completed solve outlives cancellation of any one slice.
    record Solved(Field volume, NativeWindWalls index, List<Footprint> obstacles,
                  double from, boolean economy) {}
    private Solved solved;
    // Bounded to ground + the two most recently viewed elevated slices;
    // no second volume is retained for the slice cache.
    private Result previous, street, upper, alternate;

    Solved solved() { return solved; }

    Result build(Plan plan, double from, List<Footprint> buildings) throws InterruptedException {
        return build(plan, from, buildings, Paths.BOTH);
    }

    Result build(Plan plan, double from, List<Footprint> buildings, Paths paths) throws InterruptedException {
        return build(plan, from, buildings, paths, 0);
    }

    Result build(Plan plan, double from, List<Footprint> buildings, Paths paths, int level)
            throws InterruptedException {
        return build(plan, from, buildings, paths, () -> level);
    }

    Result build(Plan plan, double from, List<Footprint> buildings, Paths paths, IntSupplier chooseLevel)
            throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        var grid = plan.grid();
        boolean same = solved != null && solved.volume.grid().equals(grid) && buildings.equals(solved.obstacles);
        if (!same || solved.from != from || solved.economy != plan.economy()) {
            var index = same ? solved.index : new NativeWindWalls(grid, buildings);
            var scene = NativeOutdoorWindSolver.raster(grid, buildings);
            Field volume = model == Model.CLASSIC
                ? NativeWindClassic.solve(scene, from, plan.economy() ? 18 : 28)
                : NativeOutdoorWindSolver.solve(scene, from, plan.economy() ? 18 : 34);
            var obstacles = same ? solved.obstacles : Collections.unmodifiableList(new ArrayList<>(buildings));
            solved = new Solved(volume, index, obstacles, from, plan.economy());
            street = upper = alternate = null;
        }
        Field volume = solved.volume;
        // A tap during projection only changes which of the eight slices
        // needs trajectories. Read the choice once, just before tracing.
        int level = chooseLevel.getAsInt();
        if (level < 0 || level >= NativeOutdoorWindSolver.LEVEL_COUNT) throw new IllegalArgumentException("level");
        // An older result can still seed line placement, never supply paths or
        // ratios for a newly solved volume whose first trace was cancelled.
        Result cached = level == 0 ? street
            : upper != null && upper.level == level ? upper
            : alternate != null && alternate.level == level ? alternate : null;
        boolean samePlan = cached != null && cached.plan.equals(plan);
        NativeWindWalls walls = cached != null ? cached.walls : solved.index.slice(level);
        var model = cached != null ? cached.model : volume.slice(level);
        // Build only the path family visible in this mode. The first switch
        // to the other family reuses the solved velocities, walls and tint.
        var trails = samePlan ? cached.trails : EMPTY;
        var lines = samePlan ? cached.lines : EMPTY;
        boolean canStream = model.blocks() > 0 && !plan.economy();
        if (trails.length == 0 && (paths != Paths.STREAMLINES || !canStream))
            trails = NativeOutdoorWindMotion.trace(plan, model, walls);
        if (lines.length == 0 && paths != Paths.PARTICLES && canStream) {
            Result prior = previous != null && previous.from == from && previous.level == level ? previous : null;
            lines = trails.length == 0
                ? NativeOutdoorWindMotion.lineField(plan, model, walls, prior)
                : NativeOutdoorWindMotion.streamlines(plan, model, walls, trails, prior);
            if (lines.length == 0 && trails.length == 0)
                trails = NativeOutdoorWindMotion.trace(plan, model, walls);
        }
        Result result = cached;
        if (!samePlan || trails != cached.trails || lines != cached.lines) {
            byte[] ratios = cached != null ? cached.ratios : speeds(model, walls);
            result = new Result(plan, from, model, walls, trails, ratios, lines, level, volume);
        }
        if (level == 0) street = result;
        else {
            if (upper != cached) alternate = upper;
            upper = result;
        }
        previous = result;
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
                if (!field.coversGrid(x + .5, y + .5) || !Float.isFinite(field.east()[i])
                        || walls.contains(x + .5, y + .5)) continue;
                double speed = Math.hypot(field.east()[i], field.south()[i]);
                values[i] = (byte) (1 + Math.min(254, (int) Math.round(127 * speed)));
            }
        }
        return values;
    }
}
