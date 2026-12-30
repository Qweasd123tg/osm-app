package app.sloi.map;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.maplibre.android.maps.Style;

import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static app.sloi.map.NativeOutdoorWindField.Reading;
import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeOutdoorWindMotion.Trail;
import static app.sloi.map.NativeWindMesh.Mode;
import static app.sloi.map.NativeWindMesh.Pass;

/**
 * The camera transforms the base paths and the city in the same MapLibre
 * render pass. Android adds moving light using the latest camera transform.
 * Each field/selection makes one texture, never one per gesture or frame.
 */
final class NativeWindBackdrop {
    private final NativeWindRaster raster = new NativeWindRaster("native-wind-paths", true);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable changed;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "sloi-wind-paths");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    record Key(Result field, Trail selected, Mode mode, boolean dark, boolean motion, double speed) {}

    enum State {
        PENDING, FIXED, ANIMATED, FALLBACK;

        Pass canvasPass(boolean gesture, boolean motion) {
            // While dragging, even a texture still being prepared must not
            // stop the particles or force a full redraw of the fixed paths.
            if (this == FALLBACK || this == PENDING && !gesture) return Pass.FULL;
            return motion && this != FIXED ? Pass.LIGHT : null;
        }
    }

    private Key requested;
    private Future<?> job;
    private Style style;
    private boolean installed, failed;

    NativeWindBackdrop(Runnable changed) {
        this.changed = changed;
        worker.setRemoveOnCancelPolicy(true);
        worker.setKeepAliveTime(10, TimeUnit.SECONDS);
        worker.allowCoreThreadTimeOut(true);
    }

    void attach(Style next) {
        if (style == next) return;
        cancel();
        raster.detach();
        style = next;
        failed = false;
    }

    State state() {
        if (job != null) return State.PENDING;
        if (!installed || !raster.visible()) return State.FALLBACK;
        return requested.motion ? State.ANIMATED : State.FIXED;
    }

    void update(Result field, Reading wind, Mode mode, boolean night, boolean motion,
                Trail selected, double zoom, float density) {
        if (style == null || failed || worker.isShutdown()) return;
        if (field == null || wind == null || wind.calm() || !field.hasPaths() && selected == null) {
            clear();
            return;
        }
        // Speed can change which anchors have a direction without a new solve.
        Key task = new Key(field, selected, mode, night, motion, wind.speed());
        if (task.equals(requested)) return;
        cancel();
        try {
            raster.visible(false);
        } catch (RuntimeException | LinkageError invalid) {
            fallback(invalid);
            return;
        }
        requested = task;
        job = worker.submit(() -> {
            try {
                NativeWindPlane area = NativeWindPlane.paths(field.plan(), zoom, density);
                if (Thread.interrupted()) return;
                Bitmap pixels = render(task, area, wind);
                if (!Thread.interrupted()) main.post(() -> publish(task, area, pixels));
            } catch (RuntimeException | OutOfMemoryError | LinkageError invalid) {
                main.post(() -> {
                    if (requested != task) return;
                    fallback(invalid);
                    changed.run();
                });
            }
        });
    }

    private static Bitmap render(Key key, NativeWindPlane area, Reading reading) {
        var view = area.camera(key.field.plan().grid());
        Bitmap result = Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(result);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xffffffff);
        var mesh = new NativeWindMesh();
        mesh.draw(key.field, view, reading, key.mode, false, area.density(), key.dark, key.motion,
            0, 1, (xy, count, rgba, indices, n) -> canvas.drawVertices(Canvas.VertexMode.TRIANGLES,
                count, xy, 0, null, 0, rgba, 0, indices, 0, n, paint), key.selected, NativeWindMesh.Pass.WORLD);
        return result;
    }

    private void publish(Key task, NativeWindPlane area, Bitmap pixels) {
        if (task != requested || style == null) return;
        job = null;
        try {
            installed = raster.put(style, area, pixels, task.field.level() > 0);
            if (!installed) requested = null;
        } catch (RuntimeException | LinkageError invalid) {
            fallback(invalid);
        }
        changed.run();
    }

    private void cancel() {
        if (job != null) job.cancel(true);
        job = null;
        requested = null;
        installed = false;
    }

    void clear() {
        cancel();
        try {
            raster.clear();
        } catch (RuntimeException | LinkageError invalid) {
            fallback(invalid);
        }
    }

    void close() {
        clear();
        style = null;
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }

    private void fallback(Throwable cause) {
        failed = true;
        cancel();
        try { raster.clear(); } catch (RuntimeException | LinkageError ignored) { raster.detach(); }
        Log.w("SloiWind", "Falling back to the screen wind renderer", cause);
    }
}
