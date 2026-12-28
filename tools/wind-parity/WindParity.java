package app.sloi.map;

import org.maplibre.geojson.Point;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static app.sloi.map.NativeOutdoorWindSolver.*;

final class WindParity {
    private static final double[] DIRECTIONS = {0, 49, 137, 270};
    private static final double[] LEVELS = {0, 3.5, 7, 13, 21, 33, 51, 81, 125};
    private static final NativeOutdoorWindField.Reading READING =
        new NativeOutdoorWindField.Reading(5, 270, 7);
    private static final int SEED = 8675309;

    private record District(String name, Grid grid, int zoom, List<Footprint> buildings) {}

    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[0]);
        boolean nativeBackend = Boolean.parseBoolean(args[1]);
        if (NativeWindProjection.available() != nativeBackend)
            throw new AssertionError("Unexpected pressure backend: " + NativeWindProjection.available());

        for (District district : districts()) {
            for (double from : DIRECTIONS) {
                writeCase(output, district, from, false, nativeBackend);
                if (from == 270) writeCase(output, district, from, true, nativeBackend);
            }
        }
        if (NativeWindProjection.available() != nativeBackend)
            throw new AssertionError("Native pressure library became unavailable");
    }

    private static List<District> districts() {
        Grid dense = grid(30.32, 59.934, 540, 405, 144);
        var blocks = new ArrayList<Footprint>();
        // Alternating 20–47 metre apartments on an asymmetric street grid.
        // Narrow diagonal passages are deliberately smaller than a numerical cell.
        for (int y = 9; y < dense.height() - 12; y += 16) {
            for (int x = 10; x < dense.width() - 13; x += 19) {
                blocks.add(rectangle(dense, x + .2, y + .45, x + 10.4, y + 7.8,
                    0, 20 + (x + y) % 28));
                blocks.add(rectangle(dense, x + .4, y + 8.55, x + 10.1, y + 15.1,
                    3.0, 29));
            }
        }
        blocks.add(rectangle(dense, 28.1, 25.1, 29, 38.9, 0, 12));

        Grid towers = grid(30.44, 59.91, 420, 525, 120);
        var arches = List.of(
            rectangle(towers, 13.3, 13.4, 27.9, 55.5, 0, 24),
            rectangle(towers, 28, 28, 52, 38, 7.5, 30),
            rectangle(towers, 53, 19, 73, 54, 0, 85),
            rectangle(towers, 31, 61, 45, 98, 4.3, 103),
            rectangle(towers, 9.1, 77.2, 26.7, 102, 0, 136),
            new Footprint(List.of(
                ring(towers, 50.1, 64, 84, 61.5, 86, 101, 53.2, 106),
                ring(towers, 58.4, 71.1, 75.2, 70.7, 77.9, 93, 60, 95)),
                22, 0),
            rectangle(towers, 11.05, 67, 11.2, 74.2, 0, 18),
            rectangle(towers, 17.12, 68, 17.8, 72.1, 0, 1.75));

        Grid dateLine = grid(179.9992, 42.5, 720, 360, 96);
        var datelineBlocks = List.of(
            rectangle(dateLine, 38.1, 7.1, 56.4, 20.2, 0, 32),
            rectangle(dateLine, 32.3, 21.7, 46.2, 38.9, 4, 81),
            rectangle(dateLine, 22.2, 21.3, 31.7, 37.5, 0, 36),
            rectangle(dateLine, 59.1, 8.6, 70.4, 24.2, 10, 110));
        Grid open = grid(30.21, 59.89, 480, 360, 72);
        Grid thin = grid(30.21, 59.89, 360, 300, 64);
        return List.of(
            new District("dense", dense, 17, List.copyOf(blocks)),
            new District("arch-towers-courtyard", towers, 17, arches),
            new District("dateline", dateLine, 16, datelineBlocks),
            new District("open", open, 17, List.of()),
            new District("unresolved-wall", thin, 17,
                List.of(rectangle(thin, 17.05, 17.2, 17.2, 26.4, 0, 18))));
    }

    private static NativeOutdoorWindField projected() throws ReflectiveOperationException {
        try {
            Class<?> model = Class.forName("app.sloi.map.NativeOutdoorWindField$Model");
            return NativeOutdoorWindField.class.getDeclaredConstructor(model)
                .newInstance(model.getField("PROJECTED").get(null));
        } catch (ClassNotFoundException beforeModelChoice) {
            return new NativeOutdoorWindField();
        }
    }

    private static void writeCase(Path output, District d, double from, boolean economy,
                                  boolean nativeBackend) throws Exception {
        String name = d.name() + "-" + (int) from + (economy ? "-eco" : "");
        Path dir = Files.createDirectory(output.resolve(name));
        Grid g = d.grid();
        var plan = new NativeWindViewport.Plan(g, true, economy, d.zoom());
        var result = projected().build(plan, from, d.buildings());
        Field field = result.model();
        var scene = raster(g, d.buildings());
        writeBytes(dir, "solid.b", scene.solid());
        writeFloats(dir, "roof.f", scene.roofs());
        writeFloats(dir, "east-faces.f", field.eastFaces());
        writeFloats(dir, "south-faces.f", field.southFaces());
        writeFloats(dir, "east-centres.f", field.east());
        writeFloats(dir, "south-centres.f", field.south());
        writeBytes(dir, "tint.b", result.ratios());
        try (var out = stream(dir, "quality.d")) {
            out.writeDouble(field.quality().iterations());
            out.writeDouble(field.quality().initialRms());
            out.writeDouble(field.quality().residualRms());
            out.writeDouble(field.quality().maxGroundDivergence());
        }

        // Inspect both the pressure sampler (cell masks) and public point
        // inspector (exact polygons). Report vector components in m/s using
        // the 5 m/s reference at 10 m in both releases.
        var walls = result.walls();
        var motion = new Velocity();
        var offsets = new double[][] {{.5, .5}, {.19, .71}, {.88, .03}};
        var random = new Random(SEED);
        try (var masks = stream(dir, "sample-mask.b");
             var sampled = stream(dir, "pedestrian-samples.d");
             var fast = stream(dir, "motion-samples.d")) {
            for (int y = 0; y < g.height(); y++) {
                for (int x = 0; x < g.width(); x++) {
                    for (double[] offset : offsets) {
                        double a = x + offset[0], b = y + offset[1];
                        Sample sample = field.sampleGrid(a, b);
                        Point location = point(g, a, b);
                        Sample publicSample = result.sample(location.longitude(), location.latitude());
                        boolean allowed = field.velocityAt(a, b, motion);
                        double c = a + random.nextDouble() * 3 - 1.5;
                        double e = b + random.nextDouble() * 3 - 1.5;
                        masks.writeByte(mask(sample, publicSample, walls.contains(a, b), allowed,
                            walls.clear(a, b, c, e), walls.occluded(a, b, .21, -.23),
                            field.passableGridSegment(a, b, c, e)));
                        writeSample(sampled, sample);
                        writeSample(sampled, publicSample);
                        if (allowed) {
                            fast.writeDouble(READING.atPedestrianHeight(motion.east));
                            fast.writeDouble(READING.atPedestrianHeight(motion.south));
                            fast.writeDouble(READING.atPedestrianHeight(motion.ratio));
                        } else writeSample(fast, null);
                    }
                }
            }
        }

        writePaths(dir, "particles.paths", result.trails());
        writePaths(dir, "streamlines.paths", result.lines());
        var focused = new ArrayList<NativeOutdoorWindMotion.Trail>();
        for (int y = 5; y < g.height() - 2; y += 9) {
            for (int x = 6; x < g.width() - 2; x += 8) {
                Point p = point(g, x + .15, y + .81);
                var line = NativeOutdoorWindMotion.through(result, p.longitude(), p.latitude());
                if (line != null) focused.add(line);
            }
        }
        writePaths(dir, "focused.paths", focused.toArray(NativeOutdoorWindMotion.Trail[]::new));

        // New releases may offer direct streamlines without short paths.
        // Build them on this same input as a separate fresh result.
        writePaths(dir, "selected-flow.paths", selectedFlow(plan, from, d.buildings(), result));

        // Prove JNI executes successfully on the actual input of this case
        // rather than silently invoking the Java fallback for local geometry.
        if (nativeBackend && scene.blocks() > 0) {
            var ground = runNativeProjection(scene, from, economy);
            if (ground == null) throw new AssertionError("Native projection declined " + name);
            writeFloats(dir, "native-east.f", ground.eastFaces());
            writeFloats(dir, "native-south.f", ground.southFaces());
        }
        System.out.println(name + " " + g.width() + "x" + g.height() + " cell=" + g.cell()
            + " obstacles=" + d.buildings().size() + " raster=" + scene.blocks()
            + " particles=" + result.trails().length + " lines=" + result.lines().length);
    }

    private static int mask(Sample s, Sample publicSample, boolean wall, boolean allowed,
                            boolean clear, boolean occluded, boolean passable) {
        int value = s != null && s.blocked() ? 1 : 0;
        if (publicSample == null) value |= 2;
        else if (publicSample.blocked()) value |= 4;
        if (wall) value |= 8;
        if (allowed) value |= 16;
        if (clear) value |= 32;
        if (occluded) value |= 64;
        if (passable) value |= 128;
        return value;
    }

    private static void writeSample(DataOutputStream out, Sample sample) throws IOException {
        out.writeDouble(sample == null ? Double.NaN : READING.atPedestrianHeight(sample.east()));
        out.writeDouble(sample == null ? Double.NaN : READING.atPedestrianHeight(sample.south()));
        out.writeDouble(sample == null ? Double.NaN : READING.atPedestrianHeight(sample.ratio()));
    }

    private static NativeOutdoorWindMotion.Trail[] selectedFlow(NativeWindViewport.Plan plan, double from,
            List<Footprint> buildings, NativeOutdoorWindField.Result reference) throws Exception {
        Class<?> paths;
        try {
            paths = Class.forName("app.sloi.map.NativeOutdoorWindField$Paths");
        } catch (ClassNotFoundException oldRelease) {
            return reference.lines();
        }
        Method build = NativeOutdoorWindField.class.getDeclaredMethod("build",
            NativeWindViewport.Plan.class, double.class, List.class, paths);
        Object streamlines = paths.getField("STREAMLINES").get(null);
        var field = (NativeOutdoorWindField.Result) build.invoke(projected(), plan, from,
            buildings, streamlines);
        return field.lines();
    }

    private static NativeOutdoorWindPressure.Ground runNativeProjection(Scene scene, double from, boolean economy)
            throws ReflectiveOperationException, InterruptedException {
        Grid g = scene.grid();
        int size = g.width() * g.height();
        double u = -Math.sin(Math.toRadians(from)), v = Math.cos(Math.toRadians(from));
        Method shelter = NativeOutdoorWindSolver.class.getDeclaredMethod("shelter",
            Grid.class, float[].class, double.class, double.class);
        shelter.setAccessible(true);
        float[] wake = (float[]) shelter.invoke(null, g, scene.roofs(), u, v);
        float[] speed = new float[size * (LEVELS.length - 1)];
        float[] mobility = new float[speed.length];
        for (int z = 0; z < LEVELS.length - 1; z++) {
            double height = (LEVELS[z] + LEVELS[z + 1]) / 2;
            double ambient = Math.log1p(height / .5) / Math.log1p(1.75 / .5);
            for (int p = 0; p < size; p++) {
                if ((scene.solid()[p] & (1 << z)) == 0) {
                    double shade = wake[p] > height ? 1 - Math.sqrt(height / wake[p]) : 0;
                    int i = z * size + p;
                    mobility[i] = (float) (1 - .85 * shade);
                    speed[i] = (float) ambient * mobility[i];
                }
            }
        }
        var nativeGround = NativeWindProjection.solveNative(g, LEVELS, speed, mobility, u, v, economy ? 18 : 34);
        if (nativeGround == null) throw new AssertionError("Missing native field");
        return nativeGround;
    }

    private static Point point(Grid g, double x, double y) {
        return Point.fromLngLat(NativeWindViewport.wrap(g.lon() + (x - g.width() / 2.) * g.dx()),
            g.lat() - (y - g.height() / 2.) * g.dy());
    }

    private static List<Point> ring(Grid g, double... xy) {
        var points = new ArrayList<Point>();
        for (int i = 0; i < xy.length; i += 2) points.add(point(g, xy[i], xy[i+1]));
        points.add(points.get(0));
        return points;
    }

    private static Footprint rectangle(Grid g, double x, double y, double right, double bottom,
                                       double base, double roof) {
        return new Footprint(List.of(ring(g, x, y, right, y, right, bottom, x, bottom)), roof, base);
    }

    private static DataOutputStream stream(Path dir, String name) throws IOException {
        return new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(dir.resolve(name))));
    }

    private static void writeBytes(Path dir, String name, byte[] values) throws IOException {
        Files.write(dir.resolve(name), values == null ? new byte[0] : values);
    }

    private static void writeFloats(Path dir, String name, float[] values) throws IOException {
        try (var out = stream(dir, name)) {
            for (float value : values) out.writeFloat(value);
        }
    }

    private static void writePaths(Path dir, String name, NativeOutdoorWindMotion.Trail[] trails) throws IOException {
        try (var out = stream(dir, name)) {
            for (var trail : trails) {
                out.writeLong(trail.id());
                out.writeFloat(trail.phase());
                out.writeFloat(trail.density());
                out.writeInt(trail.path().length);
                for (float value : trail.path()) out.writeFloat(value);
            }
        }
    }
}
