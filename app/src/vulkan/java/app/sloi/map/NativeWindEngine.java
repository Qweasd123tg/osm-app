package app.sloi.map;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.sources.VectorSource;
import org.maplibre.geojson.Feature;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeOutdoorWindField.Paths;
import static app.sloi.map.NativeWindBuildings.Selection;
import static app.sloi.map.NativeWindViewport.Plan;

/** A single replaceable solve. A late tile can refresh the same viewport without cancelling a valid solve. */
final class NativeWindEngine {
    private static final String SOURCE = "openmaptiles";
    private static final long CONFIRM_MILLIS = 750;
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
    private NativeOutdoorWindField cache = new NativeOutdoorWindField(NativeOutdoorWindField.Model.CLASSIC);
    // Uniform overview trajectories must not evict an expensive street
    // volume when the user briefly zooms out of the neighbourhood.
    private NativeOutdoorWindField overview = new NativeOutdoorWindField(cache.model);
    private Future<?> job;
    private AtomicInteger levelChoice;
    private int ticket, revision, movementEpoch;
    private Request pending, displayed;
    private Style style;
    private List<Feature> streets;
    private Result result, street;
    private boolean closed, moving;
    private long queuedAt = Long.MAX_VALUE;
    private Selection accepted;
    private Plan acceptedPlan;
    private int acceptedRevision;
    private Candidate candidate;
    private boolean refreshLocal;
    private boolean failed;

    private record Candidate(Selection selection, long readAt) {
        long remaining(long now) { return Math.max(0, CONFIRM_MILLIS - (now - readAt)); }
    }

    private record Observation(Selection selection, Candidate verification, boolean removal, Result data) {}

    private record Request(Plan plan, double from, int revision, Paths paths, int level) {
        Request atRevision(int value) {
            return new Request(plan, from, value, paths, level);
        }
        Request atLevel(int value) {
            return new Request(plan, from, revision, paths, value);
        }
        boolean sameProjection(Request other) {
            return other != null && plan.equals(other.plan) && from == other.from && paths == other.paths;
        }
        boolean sameFlow(Request other) {
            return sameProjection(other) && level == other.level;
        }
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
        // A fully installed district wins over visible vector tiles. Its
        // geometry is invalidated separately by geometryChanged().
        if (!refreshLocal && pending != null && accepted != null && accepted.completeLocal()
                && sameDomain(pending.plan, acceptedPlan)) return;
        revision++;
        if (pending != null && pending.plan.detail()) {
            pending = pending.atRevision(revision);
            if (!moving && job == null) {
                // New tiles can complete a previously incomplete observation
                // early. A burst of notifications cannot push verification
                // past the candidate's existing confirmation deadline.
                schedule(candidate == null ? 190 : Math.min(40, candidate.remaining(SystemClock.uptimeMillis())));
            }
        }
    }

    void geometryChanged() {
        if (closed || style == null) return;
        releaseStreets();
        revision++;
        candidate = null;
        refreshLocal = true;
        if (pending != null && pending.plan.detail()) {
            // An explicit offline dataset update may legitimately remove all
            // buildings. Invalidate in-flight work and load that new source.
            cancelJob();
            pending = pending.atRevision(revision);
            if (!moving) schedule(0);
        }
    }

    void moving(boolean value) {
        if (moving == value) return;
        moving = value;
        if (moving) {
            movementEpoch++;
            candidate = null;
            releaseStreets();
            unschedule();
        } else if (pending != null && pending.plan.detail()
                && (accepted == null || !accepted.completeLocal() || !sameDomain(pending.plan, acceptedPlan))) {
            // Cached visible tiles can change during a gesture without a new
            // EndParse callback. Re-read them on the subsequent idle request.
            // A complete local selection already describes the whole domain.
            pending = pending.atRevision(++revision);
        }
    }

    void request(Plan plan, double from) {
        request(plan, from, Paths.PARTICLES);
    }

    void request(Plan plan, double from, Paths paths) {
        request(plan, from, paths, 0);
    }

    void request(Plan plan, double from, Paths paths, int level) {
        if (closed || style == null) return;
        failed = false;
        Request next = new Request(plan, from, plan.detail() ? revision : 0, paths, plan.detail() ? level : 0);
        boolean newFlow = !next.sameFlow(pending);
        // Do not throw away a new district's pressure solve on a height
        // tap. Once tracing starts the worker closes the choice with -1,
        // and subsequent taps follow the normal supersession path.
        if (newFlow && job != null && levelChoice != null && next.sameProjection(pending)
                && (displayed == null || !displayed.plan.equals(plan))
                && levelChoice.compareAndSet(pending.level, next.level)) {
            pending = next;
            return;
        }
        if (newFlow) {
            // An overview may change the visible tiles even without EndParse.
            // Re-read on return, but keep the last confirmed street outlines
            // so that a temporarily missing building is still protected.
            if (!plan.detail() && pending != null && pending.plan.detail()) revision++;
            cancelJob();
            candidate = null;
        }
        pending = next;
        if (displayed != null && displayed.from != from) {
            displayed = null;
            street = result = null;
        } else if (displayed != null && displayed.level != 0 && next.level == 0 && street != null
                && displayed.plan.equals(plan) && displayed.paths == paths) {
            // Back is a UI navigation action. Re-show the street immediately
            // when it still belongs to the same volume and render mode.
            result = street;
            displayed = next.atRevision(displayed.revision);
        }
        // request() is already gated by settled camera / pair release. Post
        // once to coalesce this UI turn, not an extra 40–140 ms debounce.
        if (!calculating() && !moving && !pending.equals(displayed)) schedule(0);
    }

    private void schedule(long delay) {
        long at = SystemClock.uptimeMillis() + delay;
        // Repeated EndParse notifications must never starve a queued solve.
        if (at >= queuedAt) return;
        unschedule();
        main.postAtTime(rebuild, at);
        queuedAt = at;
    }

    private void unschedule() {
        if (queuedAt != Long.MAX_VALUE) main.removeCallbacks(rebuild);
        queuedAt = Long.MAX_VALUE;
    }

    private static boolean sameDomain(Plan a, Plan b) {
        return b != null && a.detail() == b.detail() && a.grid().equals(b.grid());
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
        queuedAt = Long.MAX_VALUE;
        Request task = pending;
        if (closed || style == null || task == null || job != null || moving || task.equals(displayed)) return;
        // The SDK requires querying map sources on the UI thread. All clipping, indexing,
        // solving and streamline integration happen off it.
        Selection known = accepted;
        Plan knownPlan = acceptedPlan;
        Selection previous = sameDomain(task.plan, knownPlan) ? known : null;
        boolean sameSource = previous != null && !refreshLocal
            && (previous.completeLocal() || acceptedRevision == task.revision);
        List<Feature> tiles = task.plan.detail() && !sameSource
            ? source.read(style, "building") : Collections.emptyList();
        long readAt = SystemClock.uptimeMillis();
        int motion = movementEpoch;
        int stamp = ++ticket;
        var field = task.plan.detail() ? cache : overview;
        Candidate suspect = candidate;
        boolean explicit = refreshLocal && task.plan.detail();
        Result reusable = previous != null && task.sameFlow(displayed) ? result : null;
        var choice = new AtomicInteger(task.level);
        levelChoice = choice;
        job = worker.submit(() -> {
            try {
                Selection parts = sameSource ? previous : task.plan.detail()
                    ? NativeWindBuildings.collectSelection(task.plan.grid(), tiles, offline, explicit)
                    : Selection.EMPTY;
                // Compare canonical source geometry before solving. Empty
                // cold detail tiles also require a second observation.
                boolean lost = task.plan.detail() && (previous != null
                    ? parts.losesBuildingsFrom(previous)
                    : known != null && knownPlan != null && knownPlan.detail()
                        && NativeWindBuildings.losesBuildingsInOverlap(parts, task.plan.grid(),
                            known, knownPlan.grid()));
                boolean coldEmpty = task.plan.detail() && previous == null && !lost && parts.buildings().isEmpty();
                boolean removal = lost || coldEmpty;
                Candidate verification = null;
                if (removal && (!explicit || coldEmpty)) {
                    // Initial discovery of the offline catalog can occur
                    // before MapLibre has loaded its first building tiles.
                    // With no established geometry, still confirm an empty
                    // first urban viewport.
                    verification = suspect != null && suspect.selection.equals(parts)
                        ? suspect : new Candidate(parts, readAt);
                    if (verification.remaining(readAt) > 0) {
                        var observation = new Observation(parts, verification, true, null);
                        main.post(() -> complete(task, stamp, motion, observation));
                        return;
                    }
                }
                // Retain the published result if the transient tiles restored
                // the same buildings, even if the cache contains a superseded
                // (confirmed but never displayed) solve.
                Result data = reusable != null && parts.sameGeometry(previous)
                    ? reusable : field.build(task.plan, task.from, parts.buildings(), task.paths,
                        () -> choice.getAndSet(-1));
                var observation = new Observation(parts, verification, removal, data);
                var rendered = task.atLevel(data.level());
                main.post(() -> complete(rendered, stamp, motion, observation));
            } catch (InterruptedException canceled) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException invalidGeometry) {
                Log.w("SloiWind", "Wind field unavailable", invalidGeometry);
                main.post(() -> complete(task, stamp, motion, null));
            }
        });
    }

    private void complete(Request task, int stamp, int motion, Observation observation) {
        if (closed || stamp != ticket) return;
        job = null;
        levelChoice = null;
        if (!task.sameFlow(pending)) {
            // Verification or a failed source read may return before the
            // worker consumed a changed height. Retry the latest request.
            if (!moving && pending != null && !pending.equals(displayed)) schedule(0);
            return;
        }
        failed = observation == null && task.equals(pending);
        if (observation != null) {
            boolean latest = task.equals(pending);
            if (observation.removal && motion != movementEpoch) {
                // A camera gesture occurred after the source read. Its
                // verification window must begin with settled visible tiles.
                candidate = null;
                if (!moving) schedule(70);
            } else if (observation.data == null) {
                // This read was too early to confirm a destructive tile change.
                candidate = moving ? null : observation.verification;
                if (!moving) {
                    long delay = latest ? candidate.remaining(SystemClock.uptimeMillis()) : 70;
                    schedule(delay);
                }
            } else if (observation.removal && (!latest || moving)) {
                // A replacement tile may have arrived while the confirmed
                // solve was running. Keep the older published geometry until
                // the latest source observation agrees with the replacement.
                candidate = moving ? null : observation.verification;
            } else {
                candidate = null;
                if (task.plan.detail()) {
                    accepted = observation.selection;
                    acceptedPlan = task.plan;
                    acceptedRevision = task.revision;
                    refreshLocal = false;
                }
                displayed = task;
                result = observation.data;
                if (result.level() == 0) street = result;
                else if (street != null && (street.volume() != result.volume()
                        || !street.plan().equals(result.plan()) || !street.hasPaths()
                        || task.paths == Paths.PARTICLES && street.trails().length == 0
                        || task.paths == Paths.STREAMLINES && street.local() && street.lines().length == 0))
                    street = null;
            }
        }
        if (!task.equals(pending) && !moving && !calculating()) schedule(70);
        // A gesture may interrupt verification after reading a candidate. Its
        // next idle request observes the current tiles and starts the window again.
        changed.run();
    }

    Result result() { return result; }
    boolean calculating() { return queuedAt != Long.MAX_VALUE || job != null; }
    boolean failed() { return failed; }

    private void cancelJob() {
        ticket++;
        levelChoice = null;
        unschedule();
        if (job != null) job.cancel(true);
        job = null;
    }

    void pause() {
        cancelJob();
        releaseStreets();
        candidate = null;
        moving = false;
    }

    void clear() {
        reset(cache.model);
    }

    void model(NativeOutdoorWindField.Model next) {
        // In-flight work holds the old cache. Invalidate its completion
        // ticket as well as the displayed volume and cached ground slice.
        if (cache.model != next) reset(next);
    }

    private void reset(NativeOutdoorWindField.Model model) {
        cancelJob();
        failed = false;
        releaseStreets();
        pending = displayed = null;
        street = result = null;
        cache = new NativeOutdoorWindField(model);
        overview = new NativeOutdoorWindField(model);
        accepted = null;
        acceptedPlan = null;
        candidate = null;
        refreshLocal = false;
    }

    void close() {
        closed = true;
        clear();
        worker.shutdownNow();
        style = null;
        main.removeCallbacksAndMessages(null);
    }
}
