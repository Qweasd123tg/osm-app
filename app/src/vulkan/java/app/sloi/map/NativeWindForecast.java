package app.sloi.map;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import static app.sloi.map.ExtensionStateStore.WIND_FORECAST_KEY;

/** A main-thread forecast controller with one replaceable, bounded network request. */
final class NativeWindForecast {
    private static final long FRESH_SECONDS = 900;
    private static final long RETRY_SECONDS = 60;
    private static final long SETTLE_MILLIS = 300;
    private static final int MAX_RESPONSE_BYTES = 128 * 1024;

    record Snapshot(JSONObject row, List<JSONObject> rows, int selected, String zone, int offset,
                    boolean pending, boolean cached, boolean failed) {}

    private static final Snapshot HIDDEN = new Snapshot(null, Collections.emptyList(), 0, "", 0, false, false, false);

    interface Scheduler {
        void post(Runnable work, long delayMillis);
        void remove(Runnable work);
    }

    interface Cancel {
        void cancel();
    }

    interface Transport {
        // Completion is delivered on the controller thread. Null indicates failure.
        Cancel request(NativeOutdoorWeather.Area area, Consumer<JSONObject> completion);
        void persist(Runnable work);
        void close();
    }

    private final ExtensionStateStore storage;
    private final Runnable onChanged;
    private final Scheduler scheduler;
    private final Transport transport;
    private final LongSupplier clock;

    private NativeOutdoorWeather.Area anchor;
    private NativeOutdoorWeather.Area area;
    private NativeOutdoorWeather.Area failedArea;
    private long failedAt = Long.MIN_VALUE;
    private JSONObject entry;
    private boolean fromCache, active, closed;
    private long selectedTime;
    private Pending pending;

    NativeWindForecast(ExtensionStateStore storage, Runnable onChanged) {
        this(storage, onChanged, new AndroidScheduler(), new AndroidTransport(),
            () -> System.currentTimeMillis() / 1000);
    }

    NativeWindForecast(ExtensionStateStore storage, Runnable onChanged, Scheduler scheduler,
            Transport transport, LongSupplier clock) {
        this.storage = storage;
        this.onChanged = onChanged;
        this.scheduler = scheduler;
        this.transport = transport;
        this.clock = clock;
    }

    void update(NativeOutdoorWeather.Area next) {
        if (closed) return;
        if (!validArea(next)) {
            active = false;
            cancelPending();
            return;
        }

        boolean opening = !active;
        active = true;
        area = next;
        long now = clock.getAsLong();
        // Compare against the area's original anchor to prevent a series of
        // small pans from carrying a selected forecast hour across the city.
        if (anchor == null || !NativeOutdoorWeather.near(anchor, next)) {
            anchor = next;
            selectedTime = 0;
            entry = null;
            fromCache = false;
        }
        if (pending != null && !NativeOutdoorWeather.near(pending.area, next)) cancelPending();
        if (!usable(entry, area, now)) {
            if (entry != null) selectedTime = 0;
            entry = NativeOutdoorWeather.find(storage.read(WIND_FORECAST_KEY), area, now);
            fromCache = entry != null;
        }
        normalizeSelection(rows(entry, now));
        // No camera debounce before the very first reading. Still coalesce
        // pans between districts and background refreshes of usable data.
        if (pending == null && needsRefresh(entry, now) && !recentFailure(now))
            schedule(opening && entry == null);
    }

    void select(long unixSeconds) {
        if (closed) return;
        selectedTime = unixSeconds > 0 ? unixSeconds : 0;
        normalizeSelection(rows(entry, clock.getAsLong()));
    }

    void retry() {
        if (!active || closed || pending != null) return;
        failedArea = null;
        failedAt = Long.MIN_VALUE;
        schedule(true);
    }

    Snapshot snapshot() {
        if (!active || closed) return HIDDEN;
        long now = clock.getAsLong();
        boolean waiting = pending != null;
        boolean failed = failedArea != null && NativeOutdoorWeather.near(failedArea, area);
        List<JSONObject> options = usable(entry, area, now) ? rows(entry, now) : Collections.emptyList();
        int selected = normalizeSelection(options);
        if (options.isEmpty()) return new Snapshot(null, options, 0, "", 0, waiting, false, failed);
        boolean cached = fromCache || needsRefresh(entry, now) || failed;
        return new Snapshot(options.get(selected), options, selected, entry.optString("timezone", ""),
            entry.optInt("offset", 0), waiting, cached, failed);
    }

    void close() {
        if (closed) return;
        closed = true;
        active = false;
        cancelPending();
        transport.close();
        entry = null;
        selectedTime = 0;
    }

    private void schedule(boolean immediate) {
        Pending request = new Pending(area);
        pending = request;
        scheduler.post(request.launch, immediate ? 0 : SETTLE_MILLIS);
    }

    private final class Pending {
        final NativeOutdoorWeather.Area area;
        final Runnable launch;
        Cancel cancel;
        Pending(NativeOutdoorWeather.Area area) {
            this.area = area;
            launch = () -> start(this);
        }
    }

    private void start(Pending request) {
        if (closed || !active || pending != request) return;
        try {
            request.cancel = transport.request(request.area, response -> complete(request, response));
        } catch (RuntimeException failure) {
            complete(request, null);
        }
    }

    private void cancelPending() {
        Pending previous = pending;
        pending = null;
        if (previous == null) return;
        scheduler.remove(previous.launch);
        if (previous.cancel != null) previous.cancel.cancel();
    }

    private void complete(Pending request, JSONObject response) {
        if (closed || !active || pending != request) return;
        pending = null;
        long now = clock.getAsLong();
        if (!NativeOutdoorWeather.near(request.area, area)) return;
        if (usable(response, area, now)) {
            entry = response;
            fromCache = false;
            failedArea = null;
            failedAt = Long.MIN_VALUE;
            normalizeSelection(rows(entry, now));
            // Only accepted responses reach the durable cache. The write itself
            // runs off the UI thread; CAS protects other activities and bridges.
            try {
                transport.persist(() -> store(storage, response, clock.getAsLong()));
            } catch (RuntimeException ignored) {
                // The validated in-memory forecast still works if disk is unavailable.
            }
        } else {
            failedArea = request.area;
            failedAt = now;
            if (!usable(entry, area, now)) {
                entry = null;
                fromCache = false;
                selectedTime = 0;
            }
        }
        onChanged.run();
    }

    private boolean recentFailure(long now) {
        return failedArea != null && NativeOutdoorWeather.near(failedArea, area)
            && now >= failedAt && now - failedAt < RETRY_SECONDS;
    }

    private int normalizeSelection(List<JSONObject> options) {
        if (selectedTime != 0) {
            for (int i = 1; i < options.size(); i++) {
                if (selectedTime == options.get(i).optLong("time", -1)) return i;
            }
            selectedTime = 0;
        }
        return 0;
    }

    static List<JSONObject> rows(JSONObject entry, long now) {
        JSONObject current = NativeOutdoorWeather.at(entry, now);
        if (current == null) return Collections.emptyList();
        List<JSONObject> rows = new ArrayList<>();
        rows.add(current);
        JSONArray hourly = entry.optJSONArray("hourly");
        long previous = Math.max(now, current.optLong("time"));
        if (hourly != null) {
            for (int i = 0; i < hourly.length(); i++) {
                JSONObject hour = hourly.optJSONObject(i);
                if (hour == null) continue;
                long time = hour.optLong("time", -1);
                if (time <= previous || time > now + 25 * 3600L) continue;
                rows.add(hour);
                previous = time;
            }
        }
        return Collections.unmodifiableList(rows);
    }

    private static boolean validArea(NativeOutdoorWeather.Area area) {
        return area != null && Double.isFinite(area.lng()) && Double.isFinite(area.lat())
            && Math.abs(area.lng()) <= 180 && Math.abs(area.lat()) <= 85.1;
    }

    private static boolean usable(JSONObject entry, NativeOutdoorWeather.Area area, long now) {
        NativeOutdoorWeather.Area location = entry == null ? null : new NativeOutdoorWeather.Area(
            entry.optDouble("lng", Double.NaN), entry.optDouble("lat", Double.NaN));
        return validArea(location) && validArea(area) && NativeOutdoorWeather.near(location, area)
            && NativeOutdoorWeather.at(entry, now) != null;
    }

    private static boolean needsRefresh(JSONObject entry, long now) {
        return entry == null || now - entry.optLong("saved", 0) >= FRESH_SECONDS;
    }

    static void store(ExtensionStateStore storage, JSONObject entry, long now) {
        if (entry == null || !NativeOutdoorWeather.validAge(entry, now)) return;
        NativeOutdoorWeather.Area area = new NativeOutdoorWeather.Area(
            entry.optDouble("lng", Double.NaN), entry.optDouble("lat", Double.NaN));
        if (!validArea(area)) return;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (Thread.currentThread().isInterrupted()) return;
            String raw = storage.read(WIND_FORECAST_KEY);
            JSONObject newer = NativeOutdoorWeather.find(raw, area, now);
            // Several activities may refresh the same area concurrently.
            if (newer != null && newer.optLong("saved") > entry.optLong("saved")) return;
            try {
                String cache = NativeOutdoorWeather.append(raw, entry, now);
                int result = storage.compareAndSet(WIND_FORECAST_KEY, raw, cache);
                if (result != 0) return;
            } catch (JSONException invalid) {
                return;
            }
        }
    }

    private static final class AndroidScheduler implements Scheduler {
        private final Handler main = new Handler(Looper.getMainLooper());
        @Override public void post(Runnable r, long delayMillis) { main.postDelayed(r, delayMillis); }
        @Override public void remove(Runnable r) { main.removeCallbacks(r); }
    }

    private static final class AndroidTransport implements Transport {
        private static final OkHttpClient WEATHER = new OkHttpClient.Builder().followRedirects(false)
            .callTimeout(12, TimeUnit.SECONDS).build();
        private final Handler main = new Handler(Looper.getMainLooper());
        private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
            task -> new Thread(task, "sloi-wind-weather"));

        AndroidTransport() {
            worker.setRemoveOnCancelPolicy(true);
        }

        @Override public Cancel request(NativeOutdoorWeather.Area area, Consumer<JSONObject> completion) {
            Call call = WEATHER.newCall(new Request.Builder().url(NativeOutdoorWeather.url(area)).build());
            Future<?> future = worker.submit(() -> {
                JSONObject entry = null;
                try (Response response = call.execute()) {
                    if (!response.isSuccessful() || response.body() == null)
                        throw new IOException("Open-Meteo");
                    if (response.body().contentLength() > MAX_RESPONSE_BYTES)
                        throw new IOException("Ответ слишком большой");
                    try (InputStream input = response.body().byteStream()) {
                        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                        byte[] block = new byte[4096];
                        for (int count; (count = input.read(block)) >= 0;) {
                            if (Thread.currentThread().isInterrupted() || call.isCanceled())
                                throw new IOException("Запрос отменён");
                            if (count > MAX_RESPONSE_BYTES - bytes.size())
                                throw new IOException("Ответ слишком большой");
                            bytes.write(block, 0, count);
                        }
                        entry = NativeOutdoorWeather.parse(new JSONObject(bytes.toString(StandardCharsets.UTF_8.name())),
                            area, System.currentTimeMillis() / 1000);
                    }
                } catch (Exception invalid) {
                    entry = null;
                }
                if (!call.isCanceled() && !Thread.currentThread().isInterrupted()) {
                    JSONObject result = entry;
                    main.post(() -> completion.accept(result));
                }
            });
            return () -> {
                call.cancel();
                future.cancel(true);
            };
        }

        @Override public void persist(Runnable work) { worker.execute(work); }
        @Override public void close() {
            // The active request has been cancelled by the controller. Allow a
            // previously accepted forecast's bounded durable write to complete.
            worker.shutdown();
        }
    }
}
