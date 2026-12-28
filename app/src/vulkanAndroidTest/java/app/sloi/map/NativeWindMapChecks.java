package app.sloi.map;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PointF;
import android.os.SystemClock;

import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapView;
import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/** Numerical, projection and pixel checks for a debug APK. Does not require the online weather service. */
final class NativeWindMapChecks {
    private final Instrumentation test;
    private final MapLibreMap map;
    private final MapView view;
    private final StringBuilder log;

    NativeWindMapChecks(Instrumentation test, MapLibreMap map, MapView view, StringBuilder log) {
        this.test = test;
        this.map = map;
        this.view = view;
        this.log = log;
    }

    void run() throws Exception {
        projection();
        compareKernels(72, 54);
        // Alternate the order to avoid attributing VM startup to one implementation.
        compareKernels(144, 120);
        compareKernels(144, 120);
        pixels();
        NativeWindPanelChecks.check(test, (NativeMapActivity)view.getContext());
        log.append("Wind inspector and touch routing OK\n");
    }

    private void projection() throws Exception {
        for (double[] pose : new double[][]{{0, 0}, {45, 30}, {60, 91}, {60, 253}}) {
            NativeWindViewport frame = camera(pose[0], pose[1], 16.35);
            var grid = frame.plan(false).grid();
            var transform = frame.projection(grid);
            double[] error = ui(() -> {
                double max = 0, angle = 0;
                for (int y = 1; y <= 9; y++) for (int x = 1; x <= 9; x++) {
                    PointF px = new PointF(view.getWidth() * x / 10f, view.getHeight() * y / 10f);
                    LatLng p = map.getProjection().fromScreenLocation(px);
                    double i = grid.x(p.getLongitude()), j = grid.y(p.getLatitude());
                    double delta = Math.hypot(transform.x(i,j) - px.x, transform.y(i,j) - px.y);
                    max = Math.max(max, delta);
                    // Compare a short ground segment with the local Jacobian used
                    // by the probe icon, including both sides of a tilted view.
                    double heading = (y * 9 + x) * 73 % 360;
                    double rad = Math.toRadians(heading), d = 7 / NativeWindViewport.METRES;
                    LatLng next = new LatLng(p.getLatitude()+Math.cos(rad)*d,
                        p.getLongitude()+Math.sin(rad)*d/Math.cos(Math.toRadians(p.getLatitude())));
                    PointF end = map.getProjection().toScreenLocation(next);
                    double observed = Math.toDegrees(Math.atan2(end.x-px.x, px.y-end.y));
                    double predicted = frame.screenBearing(p.getLongitude(), p.getLatitude(), heading);
                    angle = Math.max(angle, Math.abs(NativeWindViewport.wrap(predicted-observed)));
                }
                return new double[]{max, angle};
            });
            log.append(String.format(Locale.US,"Tilt %.0f bearing %.0f maximum position error %.3f px heading %.3f°\n",
                frame.tilt, frame.bearing, error[0], error[1]));
            check(error[0] < 1.5, "Wind ground transform diverged from the MapLibre camera");
            check(error[1] < 1, "Wind probe heading diverged from the map tangent");
        }
    }

    private NativeWindViewport camera(double tilt, double bearing, double zoom) throws Exception {
        ui(() -> {
            map.cancelAllVelocityAnimations();
            map.cancelTransitions();
            map.moveCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder()
                .target(new LatLng(59.87481,30.31973)).zoom(zoom).tilt(tilt).bearing(bearing).build()));
            return null;
        });
        SystemClock.sleep(160);
        return ui(() -> {
            var position = map.getCameraPosition();
            var b = map.getProjection().getVisibleRegion();
            return new NativeWindViewport(position.target.getLongitude(), position.target.getLatitude(),
                position.zoom, position.tilt, position.bearing, view.getWidth(), view.getHeight(),
                b.farLeft.getLongitude(), b.farLeft.getLatitude(), b.farRight.getLongitude(), b.farRight.getLatitude(),
                b.nearRight.getLongitude(), b.nearRight.getLatitude(), b.nearLeft.getLongitude(), b.nearLeft.getLatitude());
        });
    }

    private void compareKernels(int w, int h) throws Exception {
        int stride = w*h;
        double[] levels = {0,3.5,7,13,21,33,51,81,125};
        float[] speed = new float[stride*8], mobility = new float[speed.length];
        for (int z = 0; z < 8; z++) for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int i = z*stride + y*w + x;
            if (x > 6 && y > 6 && x < w-3 && y < h-3 && x%17 < 8 && y%19 < 9 && z < 2+(x/17)%4) continue;
            mobility[i] = z == 0 && x%17 == 9 ? .55f : 1;
            speed[i] = mobility[i] * (1 + z*.16f);
        }
        var g = NativeOutdoorWindSolver.grid(30.31973,59.87481,w*3,h*3,w);
        long t = SystemClock.elapsedRealtimeNanos();
        var nativeField = NativeWindProjection.solveNative(g, levels, speed, mobility, .8, .6, 28);
        long n = SystemClock.elapsedRealtimeNanos();
        check(nativeField != null, "Native solver unavailable");
        var fallback = new NativeOutdoorWindPressure(g, levels, speed, mobility, .8, .6).solve(28);
        long f = SystemClock.elapsedRealtimeNanos();
        int layerCount = levels.length - 1;
        check(nativeField.eastLevels().length == layerCount && nativeField.southLevels().length == layerCount,
            "Native wind returned an incomplete vertical profile");
        double delta = 0;
        for (int level = 0; level < layerCount; level++) {
            delta = Math.max(delta, difference(nativeField.eastFaces(level), fallback.eastFaces(level)));
            delta = Math.max(delta, difference(nativeField.southFaces(level), fallback.southFaces(level)));
        }
        var q = nativeField.quality();
        log.append(String.format(Locale.US,
            "%dx%dx8 field projection Rust %.2f ms Java %.2f ms max velocity delta across all levels %.7f residual %.6f -> %.6f\n",
            w,h,(n-t)*1e-6,(f-n)*1e-6,delta,q.initialRms(),q.residualRms()));
        check(delta < .002, "Rust/JVM wind velocities diverge");
        check(q.residualRms() < q.initialRms() * .10 && q.maxGroundDivergence() < .20,
            "Unconverged native pressure");
    }

    private static double difference(float[] nativeData, float[] javaData) {
        check(nativeData.length == javaData.length, "Face grids have different dimensions");
        double max = 0;
        for (int i = 0; i < nativeData.length; i++) max = Math.max(max, Math.abs(nativeData[i] - javaData[i]));
        return max;
    }

    private static NativeOutdoorWindSolver.Footprint block(NativeOutdoorWindSolver.Grid g) {
        double half = 22/g.cell();
        List<Point> points = new ArrayList<>();
        for (int[] edge : new int[][]{{-1,-1},{1,-1},{1,1},{-1,1},{-1,-1}}) {
            points.add(Point.fromLngLat(g.lon()+half*edge[0]*g.dx(), g.lat()+half*edge[1]*g.dy()));
        }
        return new NativeOutdoorWindSolver.Footprint(Collections.singletonList(points),36,0);
    }

    private void pixels() throws Exception {
        for (int tilt : new int[]{0,60}) {
            var frame = camera(tilt, 18, 16.5);
            var plan = frame.plan(false);
            var grid = plan.grid();
            var field = new NativeOutdoorWindField(NativeOutdoorWindField.Model.PROJECTED);
            var buildings = Collections.singletonList(block(grid));
            long start = SystemClock.elapsedRealtimeNanos();
            var flow = field.build(plan, 270, buildings, NativeOutdoorWindField.Paths.STREAMLINES);
            long built = SystemClock.elapsedRealtimeNanos();
            check(flow.lines().length > 10 && flow.trails().length == 0, "Expected only long flow lines");
            var combined = field.build(plan, 270, buildings, NativeOutdoorWindField.Paths.PARTICLES);
            long switched = SystemClock.elapsedRealtimeNanos();
            check(combined.model() == flow.model() && combined.lines() == flow.lines()
                    && combined.trails().length > 10, "Changing modes lost the solved flow");
            check(combined == field.build(plan, 270, buildings, NativeOutdoorWindField.Paths.STREAMLINES),
                "Switching back rebuilt the wind");
            log.append(String.format(Locale.US,"Tilt %d, %dx%d, %.1f ms solve and %d long lines, "
                    + "%.1f ms to add %d trails on first mode switch\n",
                tilt,grid.width(),grid.height(),(built-start)*1e-6,flow.lines().length,
                (switched-built)*1e-6,combined.trails().length));
            for (NativeWindMesh.Mode mode : NativeWindMesh.Mode.values()) {
                var result = mode == NativeWindMesh.Mode.FLOW ? flow : combined;
                int count = ui(() -> {
                    NativeWindOverlay overlay = new NativeWindOverlay(view.getContext());
                    overlay.layout(0,0,frame.width,frame.height);
                    overlay.active(true);
                    overlay.camera(frame,true);
                    overlay.display(result,new NativeOutdoorWindField.Reading(5,270,7),mode,false,true,false);
                    Bitmap target = Bitmap.createBitmap(frame.width,frame.height,Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(target);
                    overlay.draw(canvas);
                    int[] rgba = new int[frame.width*frame.height];
                    target.getPixels(rgba,0,frame.width,0,0,frame.width,frame.height);
                    int visible = 0;
                    for (int c : rgba) if ((c >>> 24) > 64) visible++;
                    overlay.clear();
                    target.recycle();
                    return visible;
                });
                log.append(mode.name()).append(" visible pixels ").append(count).append('\n');
                check(count > frame.width * frame.height / 1000, "Wind surface is almost invisible");
            }
        }
    }

    private <T> T ui(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        test.runOnMainSync(task);
        return task.get();
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
