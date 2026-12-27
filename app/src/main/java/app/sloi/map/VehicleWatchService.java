package app.sloi.map;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** One user-initiated, finite observation that can outlive the map Activity. */
public final class VehicleWatchService extends Service {
    private static final String STATUS_CHANNEL = "vehicle-watch";
    private static final String ARRIVAL_CHANNEL = "vehicle-arrival";
    private static final String STOP_ACTION = "app.sloi.map.STOP_VEHICLE_WATCH";
    private static final int STATUS_ID = 0x5101, ARRIVAL_ID = 0x5102;
    private static final long WATCH_MS = 2 * 60 * 60_000L, POLL_MS = 16_000L;

    // All service control and listener updates run on the application's main thread.
    private static VehicleWatchService instance;
    private static VehicleWatchFeed.Request requested;
    private static JSONObject state = state(null, false, false, null, null, 0);
    private static Consumer<JSONObject> listener;
    private static int nextGeneration;

    static void listen(Consumer<JSONObject> observer) { listener = observer; }
    static void unlisten(Consumer<JSONObject> observer) {
        if (listener == observer) listener = null;
    }
    static JSONObject state() { return state; }

    static boolean permitted(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false;
        if (!manager.areNotificationsEnabled()) return false;
        channels(manager);
        return manager.getNotificationChannel(ARRIVAL_CHANNEL).getImportance() != NotificationManager.IMPORTANCE_NONE
            && manager.getNotificationChannel(STATUS_CHANNEL).getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    static void start(Context context, VehicleWatchFeed.Request watch) {
        if (!permitted(context)) {
            error("Разрешите уведомления транспорта в настройках Android");
            return;
        }
        requested = watch;
        if (instance != null && instance.current != null) {
            instance.begin(watch);
            return;
        }
        publish(state(watch, false, true, "searching", null, 0));
        try {
            context.startForegroundService(new Intent(context, VehicleWatchService.class));
        } catch (RuntimeException denied) {
            requested = null;
            publish(state(watch, false, false, null, "Не удалось запустить наблюдение в фоне", 0));
        }
    }

    static void stop() {
        VehicleWatchFeed.Request watch = requested;
        requested = null;
        if (instance != null && instance.current != null) instance.finish("stopped", null);
        else if (watch != null) publish(state(watch, false, false, "stopped", null, 0));
    }

    static void error(String message) {
        try {
            publish(new JSONObject(state.toString()).put("error", message));
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static JSONObject state(VehicleWatchFeed.Request watch, boolean active, boolean pending, String status,
                                    String error, long expiresAt) {
        try {
            JSONObject json = new JSONObject().put("active", active).put("pending", pending);
            if (watch != null) json.put("watch", watch.json());
            if (status != null) json.put("status", status);
            if (error != null) json.put("error", error);
            if (expiresAt > 0) json.put("expiresAt", expiresAt);
            return json;
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void publish(JSONObject next) {
        state = next;
        if (listener != null) listener.accept(next);
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private Future<?> pollTask;
    private VehicleWatchFeed.Request current;
    private long deadline, expiresAt, latestObservation;
    private int generation;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager notifications;
    private final Runnable expiry = () -> finish("expired", null);
    private final Runnable poll = this::poll;

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        notifications = getSystemService(NotificationManager.class);
        channels(notifications);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP_ACTION.equals(intent.getAction())) {
            if (current != null && intent.getIntExtra("generation", -1) == generation) finish("stopped", null);
            else if (current == null && requested == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (requested != null && permitted(this)) {
            if (current != requested) begin(requested);
        } else {
            // A cancellation may arrive between startForegroundService and this
            // callback. Fulfil the foreground-start contract before stopping.
            try { foreground(statusNotification(null, "Наблюдение завершено")); }
            catch (RuntimeException denied) { Log.w("SloiMap", "Cannot enter foreground", denied); }
            finally {
                if (requested != null) {
                    publish(state(requested, false, false, null, "Разрешите уведомления транспорта", 0));
                    requested = null;
                }
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf(startId);
            }
        }
        return START_NOT_STICKY;
    }

    private void begin(VehicleWatchFeed.Request watch) {
        cancelWork();
        generation = ++nextGeneration;
        current = watch;
        deadline = SystemClock.elapsedRealtime() + WATCH_MS;
        expiresAt = System.currentTimeMillis() + WATCH_MS;
        latestObservation = Long.MIN_VALUE;
        try {
            foreground(statusNotification(watch, "Ожидаем приближения"));
            // Keep the finite, explicit foreground observation running when
            // the screen sleeps. Android's idle/network restrictions may still apply.
            PowerManager power = getSystemService(PowerManager.class);
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Sloi:VehicleWatch");
            wakeLock.acquire(WATCH_MS);
            notifications.cancel(ARRIVAL_ID);
            publish(state(watch, true, false, "searching", null, expiresAt));
            handler.postDelayed(expiry, WATCH_MS);
            poll();
        } catch (RuntimeException failed) {
            Log.w("SloiMap", "Cannot start vehicle watch", failed);
            finish(null, "Не удалось запустить наблюдение в фоне");
        }
    }

    private void foreground(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(STATUS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(STATUS_ID, notification);
    }

    private void poll() {
        if (current == null) return;
        if (SystemClock.elapsedRealtime() >= deadline) { expiry.run(); return; }
        if (!permitted(this)) { finish(null, "Уведомления транспорта отключены"); return; }
        VehicleWatchFeed.Request watch = current;
        int token = generation;
        pollTask = executor.submit(() -> {
            VehicleWatchFeed.Position position = null;
            boolean unavailable = false;
            try { position = VehicleWatchFeed.poll(watch); }
            catch (Exception error) { unavailable = true; }
            VehicleWatchFeed.Position result = position;
            boolean failure = unavailable;
            handler.post(() -> accept(token, result, failure));
        });
    }

    @SuppressLint("MissingPermission") // permitted() checks the runtime grant and both channels.
    private void accept(int token, VehicleWatchFeed.Position position, boolean unavailable) {
        if (current == null || generation != token) return;
        pollTask = null;
        if (SystemClock.elapsedRealtime() >= deadline) { expiry.run(); return; }
        if (!permitted(this)) { finish(null, "Уведомления транспорта отключены"); return; }
        JSONObject positionJson = null;
        boolean numbersChanged = false;
        if (position != null) {
            boolean arrived = position.near(latestObservation);
            boolean newest = position.observedAt() >= latestObservation;
            if (newest && position.matching()) {
                VehicleWatchFeed.Request updated = current.withNumbers(position);
                if (updated != current) {
                    if (requested == current) requested = updated;
                    current = updated;
                    numbersChanged = true;
                }
                JSONObject candidate = position.mapPosition(current, System.currentTimeMillis());
                if (position.observedAt() == latestObservation) {
                    // The same GPS observation retains its original expiry.
                    JSONObject previous = state.optJSONObject("position");
                    if (candidate != null && previous != null && previous.optLong("expiresAt") > System.currentTimeMillis()
                        && previous.optJSONArray("coordinates").toString().equals(candidate.optJSONArray("coordinates").toString())) {
                        try {
                            candidate.put("expiresAt", Math.min(previous.optLong("expiresAt"), candidate.optLong("expiresAt")));
                            positionJson = candidate;
                        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
                    }
                } else positionJson = candidate;
            }
            latestObservation = Math.max(latestObservation, position.observedAt());
            if (arrived) {
                notifications.notify(ARRIVAL_ID, arrivalNotification(current, position));
                finish("arrived", null);
                return;
            }
        }
        String status = unavailable ? "unavailable" : "waiting";
        if (numbersChanged || !status.equals(state.optString("status"))) {
            notifications.notify(STATUS_ID, statusNotification(current, unavailable ? "Нет актуальных данных. Повторим автоматически" : "Ожидаем приближения"));
        }
        // An Activity recreated while the watch runs can display the latest
        // fresh position even when the corresponding transport layer is off.
        JSONObject next = state(current, true, false, status, null, expiresAt);
        if (positionJson != null) {
            try { next.put("position", positionJson); }
            catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        if (!next.toString().equals(state.toString())) publish(next);
        handler.postDelayed(poll, POLL_MS);
    }

    private void cancelWork() {
        handler.removeCallbacks(expiry);
        handler.removeCallbacks(poll);
        if (pollTask != null) pollTask.cancel(true);
        pollTask = null;
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    private void finish(String status, String error) {
        VehicleWatchFeed.Request watch = current;
        current = null;
        requested = null;
        generation = ++nextGeneration;
        cancelWork();
        publish(state(watch, false, false, status, error, 0));
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    // Android 15+ can exhaust the process-wide dataSync service runtime budget.
    @Override public void onTimeout(int startId, int fgsType) {
        finish("expired", "Android завершил время фонового наблюдения");
    }

    @Override public void onDestroy() {
        cancelWork();
        executor.shutdownNow();
        if (instance == this) {
            instance = null;
            if (current != null) {
                requested = null;
                publish(state(current, false, false, "stopped", null, 0));
            }
        }
        current = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private static void channels(NotificationManager manager) {
        manager.createNotificationChannel(new NotificationChannel(STATUS_CHANNEL, "Наблюдение за транспортом", NotificationManager.IMPORTANCE_LOW));
        manager.createNotificationChannel(new NotificationChannel(ARRIVAL_CHANNEL, "Транспорт рядом", NotificationManager.IMPORTANCE_HIGH));
    }

    private PendingIntent openApp() {
        return PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class).setAction("app.sloi.map.WATCH")
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification statusNotification(VehicleWatchFeed.Request watch, String description) {
        String compact = watch == null ? description : watch.name() + " · " + description;
        if (watch != null && !watch.fleetNumber().isEmpty() && !watch.plateNumber().isEmpty()) {
            compact = "Госномер " + watch.plateNumber() + " · " + compact;
        }
        String expanded = watch == null ? description : watch.identityDescription() + "\n" + watch.name() + "\n" + description;
        Notification.Builder builder = new Notification.Builder(this, STATUS_CHANNEL)
            .setSmallIcon(R.drawable.ic_vehicle_watch)
            .setContentTitle(watch == null ? "Наблюдение за транспортом" : watch.title())
            .setContentText(compact)
            .setStyle(new Notification.BigTextStyle().bigText(expanded))
            .setContentIntent(openApp())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false);
        if (watch != null) {
            PendingIntent stop = PendingIntent.getService(this, generation,
                new Intent(this, VehicleWatchService.class).setAction(STOP_ACTION).putExtra("generation", generation),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            builder.addAction(new Notification.Action.Builder(null, "Остановить", stop).build());
        }
        return builder.build();
    }

    private Notification arrivalNotification(VehicleWatchFeed.Request watch, VehicleWatchFeed.Position position) {
        String description = watch.name() + " · около " + Math.round(position.distance()) + " м по данным портала";
        String compact = !watch.fleetNumber().isEmpty() && !watch.plateNumber().isEmpty()
            ? "Госномер " + watch.plateNumber() + " · " + description : description;
        return new Notification.Builder(this, ARRIVAL_CHANNEL)
            .setSmallIcon(R.drawable.ic_vehicle_watch)
            .setContentTitle(watch.title() + " рядом")
            .setContentText(compact)
            .setStyle(new Notification.BigTextStyle().bigText(watch.identityDescription() + "\n" + description))
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .build();
    }
}
