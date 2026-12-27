package app.sloi.map;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.sources.VectorSource;
import org.maplibre.geojson.Feature;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeWindViewport.Plan;

/** A single replaceable solve. A late tile can refresh the same viewport without cancelling a valid solve. */
final class NativeWindEngine {
    private static final String SOURCE = "openmaptiles";
    interface Source { List<Feature> read(Style style, String layer); }
    private final Source source;
    private final NativeOffline offline;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread t = new Thread(task, "sloi-wind");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private final Runnable rebuild = this::submit;
    private NativeOutdoorWindField cache = new NativeOutdoorWindField();
    private Future<?> job;
    private int ticket, revision;
    private Request pending, displayed;
    private Style style;
    private List<Feature> streets;
    private Result result;
    private boolean closed, queued, moving;
    private boolean verifiedEmpty;
    private record Request(Plan plan, double from, int revision) {
        boolean sameFlow(Request other) { return other != null && plan.equals(other.plan) && from == other.from; }
    }

    NativeWindEngine(NativeOffline offline, Runnable changed) {
        this(offline, changed, NativeWindEngine::query);
    }

    NativeWindEngine(NativeOffline offline, Runnable changed, Source source) {
        this.offline = offline;
        this.changed = changed;
        this.source = source;
        worker.setRemoveOnCancelPolicy(true);
    }

    void attach(Style next) {
        if (style == next) return;
        clear();
        style = next;
    }

    void tilesChanged(String source) {
        if (closed || style == null || !SOURCE.equals(source)) return;
        releaseStreets();
        geometryChanged();
    }

    void geometryChanged() {
        if (closed || style == null) return;
        revision++;
        if (pending != null && pending.plan.detail()) {
            pending = new Request(pending.plan, pending.from, revision);
            if (!moving && job == null) schedule(190);
        }
    }

    void moving(boolean value) {
        if (moving == value) return;
        moving = value;
        if (moving && queued) {
            main.removeCallbacks(rebuild);
            queued = false;
        }
    }

    void request(Plan plan, double from) {
        if (closed || style == null) return;
        Request next = new Request(plan, from, plan.detail() ? revision : 0);
        boolean newFlow = !next.sameFlow(pending);
        if (newFlow) {
            cancelJob();
            verifiedEmpty = false;
        }
        pending = next;
        if (displayed != null && displayed.from != from) {
            displayed = null;
            result = null;
        }
        if (job == null && !queued && !moving && !pending.equals(displayed))
            schedule(newFlow ? 40 : 140);
    }

    private void schedule(long delay) {
        main.removeCallbacks(rebuild);
        main.postDelayed(rebuild, delay);
        queued = true;
    }

    static List<Feature> query(Style style, String layer) {
        if (style != null && style.getSource(SOURCE) instanceof VectorSource vector)
            return vector.querySourceFeatures(new String[]{layer}, null);
        return Collections.emptyList();
    }

    // MapLibre returns a detached collection. Only keep it while the point
    // inspector is open and the visible tiles remain unchanged. This avoids
    // a JNI round trip and decoding all the road names for each repeated tap.
    NativeWindProbe.Road street(double lon, double lat) {
        if (streets == null) streets = source.read(style, "transportation_name");
        return NativeWindProbe.nearest(lon, lat, streets);
    }

    void releaseStreets() { streets = null; }
    boolean streetsReady() { return streets != null; }

    private void submit() {
        queued = false;
        Request task = pending;
        if (closed || style == null || task == null || job != null || moving || task.equals(displayed)) return;
        // The SDK requires querying map sources on the UI thread. All clipping, indexing,
        // solving and streamline integration happen off it.
        List<Feature> tiles = task.plan.detail() ? source.read(style, "building") : Collections.emptyList();
        int stamp = ++ticket;
        var field = cache;
        job = worker.submit(() -> {
            try {
                var parts = task.plan.detail()
                    ? NativeWindBuildings.collect(task.plan.grid(), tiles, offline)
                    : Collections.<NativeOutdoorWindSolver.Footprint>emptyList();
                var data = field.build(task.plan, task.from, parts);
                main.post(() -> complete(task, stamp, data));
            } catch (InterruptedException canceled) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException invalidGeometry) {
                Log.w("SloiWind", "Wind field unavailable", invalidGeometry);
                main.post(() -> complete(task, stamp, null));
            }
        });
    }

    private void complete(Request task, int stamp, Result data) {
        if (closed || stamp != ticket || !task.sameFlow(pending)) return;
        job = null;
        if (data != null) {
            // Don't show uniform wind across the roofs during the first tile fetch.
            // Confirm an empty urban scene once, then allow a real ambient-only result.
            if (task.plan.detail() && !data.local() && !verifiedEmpty) {
                if (task.equals(pending)) {
                    verifiedEmpty = true;
                    pending = new Request(task.plan, task.from, ++revision);
                    if (!moving) schedule(750);
                }
            } else if (data.local() || task.equals(pending)) {
                // A confirmed empty state only applies until buildings appear.
                // A later tile replacement can briefly present an empty source
                // again, even without a camera or forecast change.
                if (data.local()) verifiedEmpty = false;
                displayed = task;
                result = data;
            }
        }
        if (!task.equals(pending) && !moving && !queued) schedule(70);
        changed.run();
    }

    Result result() { return result; }
    boolean calculating() { return queued || job != null; }

    private void cancelJob() {
        ticket++;
        main.removeCallbacks(rebuild);
        queued = false;
        if (job != null) job.cancel(true);
        job = null;
    }

    void pause() {
        cancelJob();
        releaseStreets();
        moving = false;
    }

    void clear() {
        cancelJob();
        releaseStreets();
        pending = displayed = null;
        result = null;
        cache = new NativeOutdoorWindField();
        verifiedEmpty = false;
    }

    void close() {
        closed = true;
        clear();
        worker.shutdownNow();
        style = null;
        main.removeCallbacksAndMessages(null);
    }
}
