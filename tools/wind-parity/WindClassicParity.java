package app.sloi.map;

import com.google.gson.Gson;
import org.maplibre.geojson.Point;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import static app.sloi.map.NativeOutdoorWindSolver.*;

/** Host-side regression fixture for the historical wind-field.js calculation. */
final class WindClassicParity {
    private record GridInput(double lng, double lat, double cell, double dx, double dy,
                             int width, int height) {
        Grid grid() { return new Grid(lng, lat, cell, dx, dy, width, height); }
    }

    private record ObstacleInput(double[][][] rings, double top, double base) {
        Footprint footprint() {
            var result = new ArrayList<List<Point>>();
            for (double[][] vertices : rings) {
                var ring = new ArrayList<Point>();
                for (double[] vertex : vertices) ring.add(Point.fromLngLat(vertex[0], vertex[1]));
                result.add(List.copyOf(ring));
            }
            return new Footprint(List.copyOf(result), top, base);
        }
    }

    private record Case(String name, GridInput grid, ObstacleInput[] footprints, double from,
                        int iterations, double[][] offsets) {
        List<Footprint> buildings() {
            return Arrays.stream(footprints).map(ObstacleInput::footprint).toList();
        }
    }

    public static void main(String[] args) throws Exception {
        Case[] tests = new Gson().fromJson(Files.readString(Path.of(args[0])), Case[].class);
        if (args.length == 3 && args[2].equals("snapshot")) {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(Path.of(args[1]))))) {
                for (Case test : tests) {
                    var scene = raster(test.grid().grid(), test.buildings());
                    Field volume = NativeWindClassic.solve(scene, test.from(), test.iterations());
                    for (int z = 0; z < LEVEL_COUNT; z++) {
                        for (float value : volume.eastLevels()[z]) out.writeInt(Float.floatToRawIntBits(value));
                        for (float value : volume.southLevels()[z]) out.writeInt(Float.floatToRawIntBits(value));
                    }
                }
            }
            return;
        }
        if (args[1].equals("benchmark")) {
            for (Case test : tests) if (test.name().equals("grid-192-37") || test.name().equals("grid-128-37"))
                benchmark(test);
            return;
        }
        Path output = Path.of(args[1]);
        for (Case test : tests) writeCase(test, Files.createDirectory(output.resolve(test.name())));
    }

    // Keep the results observable even when a previous run is already hot.
    private static volatile Object sink;

    private static void benchmark(Case test) throws Exception {
        Grid g = test.grid().grid();
        List<Footprint> buildings = test.buildings();
        var plan = new NativeWindViewport.Plan(g, true, test.iterations() == 18, 17);
        var mode = NativeOutdoorWindField.Paths.STREAMLINES;
        Scene scene = raster(g, buildings);
        long[][] times = new long[3][30];
        for (int i = -10; i < times[0].length; i++) {
            double from = test.from() + (i & 1) * 100;
            long start = System.nanoTime();
            sink = NativeWindClassic.solve(scene, from, test.iterations());
            long solved = System.nanoTime();
            var builder = new NativeOutdoorWindField(NativeOutdoorWindField.Model.CLASSIC);
            var ground = builder.build(plan, from, buildings, mode, 0);
            long traced = System.nanoTime();
            var upper = builder.build(plan, from, buildings, mode, 3);
            if (builder.build(plan, from, buildings, mode, 0) != ground) throw new AssertionError("Lost street");
            long back = System.nanoTime();
            var repeated = builder.build(plan, from, buildings, mode, 3);
            long end = System.nanoTime();
            if (upper.volume() != repeated.volume() || repeated.level() != 3) throw new AssertionError("Lost volume");
            sink = repeated;
            if (i < 0) continue;
            times[0][i] = solved - start;
            times[1][i] = traced - solved;
            times[2][i] = end - back;
        }
        String[] labels = {"solve", "fresh field with paths", "repeat height"};
        for (int i = 0; i < labels.length; i++) {
            Arrays.sort(times[i]);
            System.out.printf(java.util.Locale.ROOT, "%dx%d (%d buildings) %s: p50 %.3f ms, p90 %.3f ms%n",
                g.width(), g.height(), buildings.size(), labels[i], times[i][14] / 1e6, times[i][26] / 1e6);
        }
    }

    private static void writeCase(Case test, Path output) throws Exception {
        Grid grid = test.grid().grid();
        List<Footprint> obstacles = test.buildings();
        Scene scene = raster(grid, obstacles);
        Field field = NativeWindClassic.solve(scene, test.from(), test.iterations());

        // Test the same entry point as the native map. This includes its
        // normal particle path and its iteration budget for economy mode.
        boolean economy = test.iterations() == 18;
        var plan = new NativeWindViewport.Plan(grid, true, economy, 17);
        var result = new NativeOutdoorWindField(NativeOutdoorWindField.Model.CLASSIC)
            .build(plan, test.from(), obstacles, NativeOutdoorWindField.Paths.PARTICLES);
        if (!Arrays.equals(field.east(), result.model().east())
                || !Arrays.equals(field.south(), result.model().south()))
            throw new AssertionError("Production classic field differs: " + test.name());
        inspectProfile(field, scene, test);

        Files.write(output.resolve("solid.b"), scene.solid());
        try (var roofs = stream(output, "roofs.f")) {
            // Classic shelter caps obstacle roofs at 90 m as in the JS
            // release. The shared raster also supports the newer solver.
            for (float roof : scene.roofs()) roofs.writeFloat(Math.min(roof, 90f));
        }
        try (var east = stream(output, "east.f"); var south = stream(output, "south.f")) {
            for (int y = 1; y < grid.height() - 1; y++) {
                for (int x = 1; x < grid.width() - 1; x++) {
                    int p = y * grid.width() + x;
                    east.writeFloat(field.east()[p]);
                    south.writeFloat(field.south()[p]);
                }
            }
        }

        var velocity = new Velocity();
        try (var samples = stream(output, "samples.bin"); var fast = stream(output, "velocity.bin")) {
            for (int y = 0; y < grid.height(); y++) {
                for (int x = 0; x < grid.width(); x++) {
                    for (double[] offset : test.offsets()) {
                        double px = x + offset[0], py = y + offset[1];
                        Sample sample = field.sampleGrid(px, py);
                        Sample integrated = result.model().sampleGrid(px, py);
                        if (!Objects.equals(sample, integrated))
                            throw new AssertionError("Production classic interpolation differs: " + test.name());
                        // The historical stencil starts exactly 1.5 cells
                        // from the boundary. Avoid round-tripping this exact
                        // cutoff through geographic floating-point coordinates.
                        if (offset[0] != .5 && offset[1] != .5)
                            inspectGeographic(field, grid, px, py, sample, test);
                        writeSample(samples, sample);
                        boolean moving = field.velocityAt(px, py, velocity);
                        fast.writeByte(moving ? 1 : 0);
                        writeVector(fast, moving ? velocity.east : 0, moving ? velocity.south : 0,
                            moving ? velocity.ratio : 0);
                    }
                }
            }
        }
        System.out.printf("%s %dx%d, buildings=%d, raster cells=%d, trails=%d%n", test.name(),
            grid.width(), grid.height(), obstacles.size(), scene.blocks(), result.trails().length);
    }

    private static void inspectGeographic(Field field, Grid g, double x, double y,
                                          Sample gridSample, Case test) {
        double longitude = NativeWindViewport.wrap(g.lon() + (x - g.width() / 2.) * g.dx());
        double latitude = g.lat() - (y - g.height() / 2.) * g.dy();
        Sample geographic = field.sample(longitude, latitude);
        if (gridSample == null && geographic == null) return;
        if (gridSample == null || geographic == null || gridSample.blocked() != geographic.blocked()
                || Math.abs(gridSample.east() - geographic.east()) > 2e-8
                || Math.abs(gridSample.south() - geographic.south()) > 2e-8
                || Math.abs(gridSample.ratio() - geographic.ratio()) > 2e-8)
            throw new AssertionError("Geographic sample differs: " + test.name());
    }

    private static void inspectProfile(Field volume, Scene scene, Case test) {
        Grid g = scene.grid();
        for (int level = 0; level < LEVEL_COUNT; level++) {
            // The classic JS solver only published the street-level slice.
            // The higher native slices must respect the same layer masks,
            // normalization and cap used to extend that original model.
            Field slice = volume.slice(level);
            int bit = 1 << level;
            double ambient = ambientRatio(level);
            for (int y = 2; y < g.height() - 2; y++) {
                for (int x = 2; x < g.width() - 2; x++) {
                    int p = y * g.width() + x;
                    boolean blocked = (scene.solid()[p] & bit) != 0;
                    Sample sample = volume.sampleGrid(x + .5, y + .5, level);
                    Sample relative = slice.sampleGrid(x + .5, y + .5);
                    if (sample == null || relative == null || sample.blocked() != blocked
                            || relative.blocked() != blocked)
                        throw new AssertionError("Incorrect vertical mask " + test.name() + " @" + level);
                    if (blocked) continue;
                    if (!Double.isFinite(sample.ratio()) || sample.ratio() > 2 * ambient + 2e-6
                            || Math.abs(sample.east() / ambient - relative.east()) > 2e-6
                            || Math.abs(sample.south() / ambient - relative.south()) > 2e-6
                            || Math.abs(sample.ratio() / ambient - relative.ratio()) > 2e-6)
                        throw new AssertionError("Invalid vertical velocity " + test.name() + " @" + level);
                }
            }
        }
    }

    private static void writeSample(DataOutputStream out, Sample sample) throws IOException {
        int status = sample == null ? 0 : sample.blocked() ? 1 : 2;
        out.writeByte(status);
        writeVector(out, status == 2 ? sample.east() : 0, status == 2 ? sample.south() : 0,
            status == 2 ? sample.ratio() : 0);
    }

    private static void writeVector(DataOutputStream out, double east, double south, double ratio) throws IOException {
        out.writeDouble(east);
        out.writeDouble(south);
        out.writeDouble(ratio);
    }

    private static DataOutputStream stream(Path directory, String filename) throws IOException {
        return new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(directory.resolve(filename))));
    }
}
