package app.sloi.map;

import android.os.Handler;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Foreground map lookup only. VehicleWatchService independently owns arrival decisions. */
final class NativeWatchTracking {
    private final VulkanApplication app;
    private final Handler main;
    private final Runnable changed;
    private final Runnable poll = this::refresh;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private NativeWatchMarker marker;
    private Future<?> running;
    private int generation;
    private boolean scheduled;

    NativeWatchTracking(VulkanApplication app, Handler main, Runnable changed) {
        this.app = app;
        this.main = main;
        this.changed = changed;
    }

    void start(VehicleWatchFeed.Request watch, LabTransit.Vehicle seed) {
        pause();
        app.activeMarker = new NativeWatchMarker(watch, seed, System.currentTimeMillis());
    }

    void sync(JSONObject state, boolean active) {
        if (!active) {
            pause();
            app.activeMarker = null;
            return;
        }
        try {
            var watch = VehicleWatchFeed.Request.parse(state.optJSONObject("watch"));
            if (app.activeMarker == null || !app.activeMarker.matches(watch))
                app.activeMarker = new NativeWatchMarker(watch, null, System.currentTimeMillis());
            if (marker != app.activeMarker) {
                pause();
                marker = app.activeMarker;
            }
            marker.accept(state.optJSONObject("position"), System.currentTimeMillis());
            if (!scheduled && running == null) refresh();
        } catch (JSONException invalid) {
            pause();
        }
    }

    void vehicles(List<LabTransit.Vehicle> vehicles) {
        if (marker == null) return;
        long now = System.currentTimeMillis();
        for (var vehicle : vehicles) {
            if (marker.accept(vehicle, now)) {
                changed.run();
                break;
            }
        }
    }

    JSONObject fresh() { return marker == null ? null : marker.fresh(System.currentTimeMillis()); }

    private void schedule() {
        scheduled = true;
        main.postDelayed(poll, 16_000L);
    }

    private void refresh() {
        scheduled = false;
        if (marker == null || running != null) return;
        // Reuse live layer/foreground-service updates when those are already fresh.
        if (!marker.needsLookup(System.currentTimeMillis())) {
            schedule();
            return;
        }
        var watch = marker.request;
        double lon = marker.longitude(), lat = marker.latitude();
        int ticket = ++generation;
        running = executor.submit(() -> {
            VehicleWatchFeed.Position result = null;
            try { result = VehicleWatchLocator.locate(watch, lon, lat); }
            catch (java.io.IOException | JSONException | RuntimeException unavailable) {
                // Leave the current marker's original expiry intact on transport errors.
            }
            var fix = result;
            long received = System.currentTimeMillis();
            main.post(() -> {
                if (ticket != generation || marker == null) return;
                running = null;
                if (fix != null && marker.accept(fix.mapPosition(watch.withNumbers(fix), received),
                        System.currentTimeMillis())) changed.run();
                schedule();
            });
        });
    }

    void pause() {
        generation++;
        main.removeCallbacks(poll);
        scheduled = false;
        if (running != null) running.cancel(true);
        running = null;
        marker = null;
    }

    void close() {
        pause();
        executor.shutdownNow();
    }
}
