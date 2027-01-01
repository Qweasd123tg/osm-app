package app.sloi.map;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import static org.maplibre.android.style.expressions.Expression.*;
import static org.maplibre.android.style.layers.PropertyFactory.*;

/** Native location, route guidance and foreground-service observation. Main-thread UI state. */
final class NativeGuidance {
    private static final int LOCATION_REQUEST = 6201, NOTIFICATION_REQUEST = 6202;
    private static final long FIX_AGE = 30_000L;
    private static final String SOURCE = "native-guidance";
    private static final String GPS = "native-guidance-gps";
    private static final String GPS_HALO = "native-guidance-gps-halo";
    private static final String TARGET = "native-guidance-target";
    private static final String WATCH = "native-guidance-vehicle";
    private static final String LABEL = "native-guidance-labels";
    private static final String EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}";
    private final Activity activity;
    private final MapLibreMap map;
    private final LocationManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LinearLayout panel, navigation, observation;
    private final TextView navText, watchText;
    private final Button followButton, stopButton, watchButton, cancelWatchButton;
    private final Consumer<JSONObject> watchListener = this::watchChanged;
    private final Runnable expireMarker = this::markerChanged;
    private final NativeWatchTracking tracking;
    private LabTransit.Vehicle permissionVehicle;
    private final Runnable expireFix = this::locationExpired;
    private final Runnable originTimeout = this::locationTimeout;
    private final MapLibreMap.OnCameraMoveStartedListener cameraListener = reason -> {
        if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) manualMove();
    };
    private final LocationListener listener = new LocationListener() {
        @Override public void onLocationChanged(Location position) { fix(position); }
        @Override public void onProviderEnabled(String provider) { startLocation(); }
        @Override public void onProviderDisabled(String provider) {
            if (!locationEnabled()) {
                last = null;
                locationExpired();
            }
        }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
    };

    private GeoJsonSource source;
    private boolean dark, resumed, closed, locating, following, guidance, permissionPending;
    private boolean locationRequested, firstCenter;
    private boolean paddedGuideCamera;
    private Consumer<LatLng> pointCallback;
    private LabTransit.Vehicle draft;
    private VehicleWatchFeed.Request notificationPending;
    private JSONObject watchState = VehicleWatchService.state();
    private String rendered = EMPTY;
    private Location last;
    private NativeGuidanceProgress progress;
    private Future<?> preparing;
    private int generation;
    private String navMessage = "";
    private final FrameLayout guideContainer;
    private NativeGuidePanel guidePanel;
    private LabRouter.Route currentRoute;
    private NativeGuidanceProgress.Snapshot snapshot;
    private Runnable fitNavigation,finishNavigation;
    private android.app.Dialog dialog;

    NativeGuidance(Activity activity, MapLibreMap map, FrameLayout container) {
        this.activity = activity;
        tracking = new NativeWatchTracking((VulkanApplication) activity.getApplication(), main, this::markerChanged);
        guideContainer=container;
        this.map = map;
        manager = activity.getSystemService(LocationManager.class);
        panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClipChildren(false);
        navigation = row();
        observation = row();
        navText = text();
        watchText = text();
        watchText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        followButton = button("Ко мне", v -> follow());
        stopButton = button("×", v -> stopNavigation());
        stopButton.setContentDescription("Завершить навигацию");
        watchButton = button("Показать", v -> watches());
        cancelWatchButton = button("×", v -> cancelObservation());
        cancelWatchButton.setContentDescription("Отменить наблюдение");
        navigation.addView(navText, weighted());
        navigation.addView(followButton);
        navigation.addView(stopButton);
        observation.addView(watchText, weighted());
        observation.addView(watchButton);
        observation.addView(cancelWatchButton);
        panel.addView(navigation, cardParams());
        panel.addView(observation, cardParams());
        int panelWidth = Math.max(dp(240), Math.min(dp(360), activity.getResources().getDisplayMetrics().widthPixels - dp(32)));
        FrameLayout.LayoutParams overlay = new FrameLayout.LayoutParams(
            panelWidth, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        overlay.setMargins(dp(16), dp(72), dp(16), 0);
        panel.setVisibility(View.GONE);
        container.addView(panel, overlay);
        map.addOnCameraMoveStartedListener(cameraListener);
        appearance();
        updatePanel();
    }

    void attach(Style style, boolean dark) {
        this.dark = dark;
        source = new GeoJsonSource(SOURCE, EMPTY);
        style.addSource(source);
        String rim = dark ? "#172339" : "#ffffff";
        style.addLayer(new CircleLayer(GPS_HALO, SOURCE).withFilter(eq(get("kind"), "gps")).withProperties(
            circleRadius(15f), circleColor("#2866da"),circleOpacity(.17f),circlePitchAlignment("viewport")));
        style.addLayer(new CircleLayer(GPS, SOURCE).withFilter(eq(get("kind"), "gps")).withProperties(
            circleRadius(8f), circleColor("#2866da"), circleStrokeColor("#ffffff"), circleStrokeWidth(2.5f),
            circlePitchAlignment("viewport")));
        style.addLayer(new CircleLayer(TARGET, SOURCE).withFilter(eq(get("kind"), "target")).withProperties(
            circleRadius(6f), circleColor("#a855f7"), circleStrokeColor(rim), circleStrokeWidth(2f),
            circlePitchAlignment("viewport")));
        style.addLayer(new CircleLayer(WATCH, SOURCE).withFilter(eq(get("kind"), "vehicle")).withProperties(
            circleRadius(11f), circleColor("#305cc1"), circleStrokeColor(rim), circleStrokeWidth(3f),
            circlePitchAlignment("viewport")));
        style.addLayer(new SymbolLayer(LABEL, SOURCE).withFilter(neq(get("kind"), "gps")).withProperties(
            textField(get("label")), textFont(new String[]{"Noto Sans Bold"}), textSize(12f),
            textAnchor("bottom"), textOffset(new Float[]{0f, -1.25f}), textAllowOverlap(true),
            textIgnorePlacement(true), textColor(dark ? "#eff4ff" : "#18386e"), textHaloColor(rim), textHaloWidth(2f)));
        rendered = EMPTY;
        appearance();
        draw();
        updatePanel();
    }

    void detach() { source = null; rendered = EMPTY; }

    void resume() {
        if (closed) return;
        resumed = true;
        VehicleWatchService.listen(watchListener);
        watchChanged(VehicleWatchService.state());
        if (notificationPending != null && !permissionPending) finishNotificationRequest();
        if (fresh(last, FIX_AGE)) scheduleFixExpiry(last);
        else locationExpired();
        if (needsLocation()) requestLocation();
    }

    void pause() {
        resumed = false;
        VehicleWatchService.unlisten(watchListener);
        tracking.pause();
        stopProviderUpdates();
        main.removeCallbacks(originTimeout);
        main.removeCallbacks(expireFix);
        main.removeCallbacks(expireMarker);
    }

    void close() {
        if (closed) return;
        pause();
        closed = true;
        removeGuide();
        generation++;
        if (preparing != null) preparing.cancel(true);
        worker.shutdownNow();
        tracking.close();
        main.removeCallbacksAndMessages(null);
        pointCallback = null;
        notificationPending = null;
        draft = null;
        if (dialog != null) dialog.dismiss();
        map.removeOnCameraMoveStartedListener(cameraListener);
        detach();
    }

    void manualMove() {
        cancelMapLocate();
        if (!following) return;
        following = false;
        followButtonState();
    }

    void locate() {
        if (closed) return;
        if(locating)return;
        setLocating(true);
        requestLocation();
    }

    private void setLocating(boolean value) {
        locating=value;
        if(activity instanceof NativeMapActivity screen)screen.controls().locationBusy(value);
    }

    void cancelMapLocate() {
        if(!locating)return;
        setLocating(false);
        if(pointCallback==null)main.removeCallbacks(originTimeout);
        stopLocationIfIdle();
    }

    void origin(Consumer<LatLng> callback) {
        if (closed) return;
        pointCallback = callback;
        requestLocation();
    }

    void navigationActions(Runnable fit,Runnable finish) {
        fitNavigation=fit;
        finishNavigation=finish;
    }

    private void guideAction(int command) {
        if(!guidance||closed)return;
        switch(command){
            case 1 -> stopNavigation();
            case 2 -> {
                manualMove();
                if(guidePanel!=null)guidePanel.collapse();
                if(fitNavigation!=null)fitNavigation.run();
            }
            case 3 -> { if(following)manualMove();else follow(); }
            case 4 -> {if(finishNavigation!=null)finishNavigation.run();else stopNavigation();}
            case 6 -> manualMove();
        }
    }

    private void removeGuide() {
        if(guidePanel!=null)guidePanel.close();
        guidePanel=null;
        currentRoute=null;
        snapshot=null;
    }

    private void drawGuide() {
        if(!guidance||currentRoute==null||closed)return;
        if(guidePanel==null && activity instanceof NativeMapActivity screen){
            guidePanel=new NativeGuidePanel(screen,map,guideContainer,this::guideAction,null);
            guidePanel.onViewportChanged(()->{
                if(guidance && resumed && following && fresh(last,FIX_AGE) && last.getAccuracy()<=50)
                    center(last);
            });
        }
        if(guidePanel!=null)guidePanel.update(currentRoute,dark,following,navMessage,snapshot);
    }

    void navigate(LabRouter.Route route, LatLng target) {
        if (closed || route == null) return;
        int token = ++generation;
        if (preparing != null) preparing.cancel(true);
        progress = null;
        guidance = true;
        currentRoute=route;
        snapshot=null;
        following = true;
        firstCenter = true;
        navMessage = "Подготовка маршрута";
        updatePanel();
        preparing = worker.submit(() -> {
            try {
                NativeGuidanceProgress result = new NativeGuidanceProgress(route.geoJson(),route.legs());
                main.post(() -> {
                    if (closed || generation != token || !guidance) return;
                    progress = result;
                    preparing = null;
                    navMessage = "Ожидаем местоположение";
                    if (fresh(last, FIX_AGE)) updateProgress(last);
                    else updatePanel();
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (closed || generation != token) return;
                    stopNavigation();
                    toast("Не удалось подготовить маршрут");
                });
            }
        });
        requestLocation();
    }

    private Consumer<Boolean> onNavigationEnded;
    void setOnNavigationEnded(Consumer<Boolean> callback) { onNavigationEnded=callback; }

    void stopNavigation() { stopNavigation(true); }

    private void stopNavigation(boolean showOverview) {
        if (closed) return;
        boolean active=guidance;
        generation++;
        if (preparing != null) preparing.cancel(true);
        preparing = null;
        guidance = following = firstCenter = false;
        releaseGuidePadding();
        removeGuide();
        progress = null;
        navMessage = "";
        stopLocationIfIdle();
        updatePanel();
        if (active && onNavigationEnded!=null) onNavigationEnded.accept(showOverview);
    }

    private void follow() {
        if (!guidance) return;
        following = true;
        firstCenter = true;
        if (fresh(last, FIX_AGE)) center(last);
        else requestLocation();
        followButtonState();
    }

    private boolean hasFine() {
        return activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }
    private boolean hasLocation() {
        return hasFine() || activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
            == PackageManager.PERMISSION_GRANTED;
    }
    private boolean locationEnabled() {
        if (manager == null) return false;
        if (Build.VERSION.SDK_INT >= 28) return manager.isLocationEnabled();
        return manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private boolean needsLocation() {
        return locating || pointCallback != null || guidance;
    }

    private void stopLocationIfIdle() {
        if (!needsLocation()) stopProviderUpdates();
    }

    private void requestLocation() {
        if (!resumed || closed || !needsLocation()) return;
        if (!hasLocation()) {
            if (!permissionPending) {
                permissionPending = true;
                activity.requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, LOCATION_REQUEST);
            }
            return;
        }
        if (!locationEnabled()) {
            stopProviderUpdates();
            navMessage = "Включите геолокацию";
            updatePanel();
            showDialog(new SlintAlert.Builder(activity, dark).setTitle("Геолокация отключена")
                .setMessage("Включите определение местоположения в Android.")
                .setPositiveButton("Настройки", (d, which) -> activity.startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)))
                .setNegativeButton("Отмена", (d, which) -> cancelUnavailableLocation())
                .setOnCancelListener(d -> cancelUnavailableLocation()));
            return;
        }
        startLocation();
        if (locating || pointCallback != null) scheduleTimeout();
    }

    @SuppressLint("MissingPermission")
    private void startLocation() {
        if (!needsLocation()) {
            stopProviderUpdates();
            return;
        }
        if (!resumed || closed || !hasLocation() || manager == null || !locationEnabled()) {
            if (guidance) {
                navMessage = "Геолокация недоступна";
                updatePanel();
            }
            return;
        }
        stopProviderUpdates();
        locationRequested = true;
        Location cached = fresh(last, FIX_AGE) ? last : null;
        List<String> providers = new ArrayList<>(2);
        for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
            try {
                if (!manager.isProviderEnabled(provider) || (LocationManager.GPS_PROVIDER.equals(provider) && !hasFine()))
                    continue;
                providers.add(provider);
                Location candidate = manager.getLastKnownLocation(provider);
                if (fresh(candidate, FIX_AGE) && better(candidate, cached)) cached = candidate;
            } catch (IllegalArgumentException | SecurityException ignored) {
                // Provider availability and permission can change.
            }
        }
        if (cached != null) fix(cached);
        else if (guidance && progress != null) {
            navMessage = "Поиск местоположения…";
            updatePanel();
        }
        // A sufficiently accurate cached fix may have completed a one-shot
        // request synchronously. Start providers only for demand that remains.
        if (!locationRequested || !needsLocation()) return;
        for (String provider : providers) try {
            manager.requestLocationUpdates(provider, 1000, 1f, listener, Looper.getMainLooper());
        } catch (IllegalArgumentException | SecurityException ignored) {
            // Provider availability and permission can change while registering.
        }
    }

    private void stopProviderUpdates() {
        if (!locationRequested) return;
        locationRequested = false;
        if (manager != null) {
            try { manager.removeUpdates(listener); } catch (SecurityException ignored) { }
        }
    }

    private static boolean fresh(Location value, long maxMillis) {
        if (value == null || !value.hasAccuracy() || !Float.isFinite(value.getAccuracy())
            || value.getAccuracy() < 0 || !Double.isFinite(value.getLatitude()) || !Double.isFinite(value.getLongitude())
            || Math.abs(value.getLatitude()) > 90 || Math.abs(value.getLongitude()) > 180) return false;
        long age = SystemClock.elapsedRealtimeNanos() - value.getElapsedRealtimeNanos();
        return age >= 0 && age <= maxMillis * 1_000_000L;
    }

    private static boolean better(Location candidate, Location previous) {
        if (!fresh(previous, FIX_AGE)) return true;
        long delta = candidate.getElapsedRealtimeNanos() - previous.getElapsedRealtimeNanos();
        if (delta > 10_000_000_000L) return true;
        if (delta < -2_000_000_000L) return false;
        return candidate.getAccuracy() <= previous.getAccuracy() + (delta > 0 ? 20 : 0);
    }

    private void fix(Location point) {
        if (!resumed || closed || !locationRequested || !needsLocation() || !fresh(point, FIX_AGE) || !better(point, last)) return;
        last = new Location(point);
        scheduleFixExpiry(point);
        draw();
        if (locating) {
            setLocating(false);
            map.animateCamera(NativeMapActivity.centerPoint(map,new LatLng(point), Math.max(15.6, map.getCameraPosition().zoom)),520);
        }
        if (pointCallback != null && point.getAccuracy() <= 100) {
            Consumer<LatLng> callback = pointCallback;
            pointCallback = null;
            try {
                callback.accept(new LatLng(point));
            } finally {
                stopLocationIfIdle();
            }
        }
        if (!locating && pointCallback == null) main.removeCallbacks(originTimeout);
        if (guidance) {
            if (following && point.getAccuracy() <= 50) center(point);
            if (progress != null) updateProgress(point);
        }
        stopLocationIfIdle();
    }

    private void scheduleFixExpiry(Location point) {
        main.removeCallbacks(expireFix);
        long remaining = FIX_AGE - (SystemClock.elapsedRealtimeNanos() - point.getElapsedRealtimeNanos()) / 1_000_000L;
        main.postDelayed(expireFix, Math.max(1, remaining + 1));
    }

    private void center(Location point) {
        LatLng position = new LatLng(point);
        double zoom=firstCenter?Math.max(16,map.getZoom()):map.getZoom();
        int duration=firstCenter?300:280;
        firstCenter=false;
        int bottom=0;
        if(guidePanel!=null && activity instanceof NativeMapActivity screen){
            bottom=Math.min(guidePanel.coveredHeight(),Math.max(0,screen.mapView().getHeight()-dp(96)));
        }
        if(bottom>0)paddedGuideCamera=true;
        var placed=new org.maplibre.android.camera.CameraPosition.Builder(map.getCameraPosition())
            .padding(0,0,0,bottom).target(position).zoom(zoom).build();
        var camera=org.maplibre.android.camera.CameraUpdateFactory.newCameraPosition(placed);
        if(android.animation.ValueAnimator.areAnimatorsEnabled())map.easeCamera(camera,duration);
        else map.moveCamera(camera);
    }

    private void releaseGuidePadding() {
        if(!paddedGuideCamera)return;
        paddedGuideCamera=false;
        if(!(activity instanceof NativeMapActivity screen))return;
        int width=screen.mapView().getWidth(),height=screen.mapView().getHeight();
        if(width<=0||height<=0)return;
        // Preserve the coordinate at the unpadded viewport center. Removing
        // the insets should not visibly recenter the map when the route ends.
        LatLng center=map.getProjection().fromScreenLocation(new android.graphics.PointF(width*.5f,height*.5f));
        map.moveCamera(NativeMapActivity.centerPoint(map,center,map.getZoom()));
    }

    private void updateProgress(Location location) {
        NativeGuidanceProgress.Snapshot s = progress.update(location.getLongitude(), location.getLatitude(), location.getAccuracy());
        snapshot=s;
        switch (s.state()) {
            case UNCERTAIN -> navMessage = "Уточняем местоположение";
            case OFF_ROUTE -> navMessage = "Вы отклонились от маршрута";
            case ARRIVED -> {
                // Arrival is automatic: keep the user's view when not following GPS.
                stopNavigation(following);
                toast("Вы прибыли в конец маршрута");
                return;
            }
            case ON_ROUTE -> navMessage = step(s.mode(), s.number()) + "\nОсталось " + distance(s.remaining())
                + (Double.isFinite(s.seconds())&&s.seconds()>=0 ? " · "+LabJourneyDetails.estimate(s.seconds()) : "");
        }
        updatePanel();
    }

    private static String step(String mode, String number) {
        String name = switch (mode) {
            case "walk" -> "Пешком";
            case "bike" -> "На велосипеде";
            case "tram" -> "Трамвай";
            case "bus" -> "Автобус";
            case "trolley" -> "Троллейбус";
            case "metro" -> "Метро";
            default -> "По маршруту";
        };
        return number.isEmpty() ? name : name + " " + number;
    }

    private static String distance(double metres) {
        return metres >= 1000 ? String.format(new Locale("ru"), "%.1f км", metres / 1000)
            : Math.round(Math.max(0, metres)) + " м";
    }

    private void locationExpired() {
        if (!fresh(last, FIX_AGE)) {
            last = null;
            if (guidance) navMessage = "Нет свежего местоположения";
            draw();
            updatePanel();
        }
    }

    private void scheduleTimeout() {
        main.removeCallbacks(originTimeout);
        main.postDelayed(originTimeout, 25_000);
    }

    private void locationTimeout() {
        if (locating || pointCallback != null) {
            cancelLocationRequest();
            toast("Не удалось получить точное местоположение");
        }
    }

    private void cancelLocationRequest() {
        setLocating(false);
        pointCallback = null;
        main.removeCallbacks(originTimeout);
        stopLocationIfIdle();
    }

    private void cancelUnavailableLocation() {
        cancelLocationRequest();
        stopNavigation();
    }

    void permissions(int request, String[] names, int[] results) {
        if (closed) return;
        if (request == LOCATION_REQUEST) {
            permissionPending = false;
            if (!needsLocation()) {
                stopLocationIfIdle();
            } else if (hasLocation()) {
                if (resumed) requestLocation();
            } else {
                cancelUnavailableLocation();
                toast("Разрешите доступ к местоположению в настройках Android");
            }
        } else if (request == NOTIFICATION_REQUEST) {
            permissionPending = false;
            if (resumed) {
                finishNotificationRequest();
                if (needsLocation() && !hasLocation()) requestLocation();
            }
        }
    }

    void watch(LabTransit.Vehicle vehicle, List<LabTransit.Stop> stops) {
        chooseWatch(vehicle,stops,java.util.Collections.emptyList(),0);
    }

    void watch(LabTransit.Vehicle vehicle, LabTransit.Line line, int direction) {
        if(line==null){watch(vehicle,java.util.Collections.emptyList());return;}
        chooseWatch(vehicle,line.stops(),line.directions(),direction);
    }

    private void chooseWatch(LabTransit.Vehicle vehicle,List<LabTransit.Stop> stops,
                             List<LabTransit.Direction> directions,int direction) {
        if (closed || !resumed || vehicle == null) return;
        draft = vehicle;
        updatePanel();
        if(dialog!=null)dialog.dismiss();
        dialog=new SlintWatchPicker(activity,dark,vehicle,stops,directions,direction,chosen->
            confirmWatch(new LatLng(chosen.lat(),chosen.lon()),chosen.name()),this::updatePanel,this::clearDraft);
        dialog.show();
    }

    private void confirmWatch(LatLng point, String name) {
        LabTransit.Vehicle vehicle = draft;
        if (vehicle == null) return;
        try {
            VehicleWatchFeed.Request request = VehicleWatchFeed.Request.parse(new JSONObject()
                .put("vehicleId", rawId(vehicle)).put("routeId", vehicle.routeId())
                .put("type", vehicle.type()).put("number", vehicle.number()).put("name", name)
                .put("coordinates", new JSONArray().put(point.getLongitude()).put(point.getLatitude()))
                .put("fleetNumber", vehicle.fleet()).put("plateNumber", vehicle.plate()));
            showDialog(new SlintAlert.Builder(activity, dark).setTitle("Сообщить о приближении")
                .setMessage(request.title() + "\n" + request.name() + "\n\nУведомление при приближении на "
                    + VehicleWatchFeed.RADIUS_METRES + " м. Наблюдение до двух часов. Возможны задержки GPS."
                    + (activeWatch() ? "\nНовое наблюдение заменит текущее." : ""))
                .setPositiveButton("Начать", (d, which) -> beginWatch(request, vehicle))
                .setNegativeButton("Отмена", (d, which) -> clearDraft())
                .setOnCancelListener(d -> clearDraft()));
        } catch (Exception invalid) {
            clearDraft();
            toast("Выберите точку в зоне транспорта Петербурга");
        }
    }

    static String rawId(LabTransit.Vehicle vehicle) {
        String prefix = vehicle.type() + ":";
        return vehicle.id().startsWith(prefix) ? vehicle.id().substring(prefix.length()) : vehicle.id();
    }

    private void beginWatch(VehicleWatchFeed.Request request, LabTransit.Vehicle vehicle) {
        clearDraft();
        if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            notificationPending = request;
            permissionVehicle = vehicle;
            if (!permissionPending) {
                permissionPending = true;
                activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_REQUEST);
            }
            updatePanel();
        } else if (resumed) {
            tracking.start(request, vehicle);
            VehicleWatchService.start(activity, request);
            watchChanged(VehicleWatchService.state());
        }
    }

    private void finishNotificationRequest() {
        VehicleWatchFeed.Request request = notificationPending;
        notificationPending = null;
        if (request == null) return;
        if (VehicleWatchService.permitted(activity)) {
            tracking.start(request, permissionVehicle);
            VehicleWatchService.start(activity, request);
        }
        else toast("Разрешите уведомления транспорта в настройках Android");
        permissionVehicle = null;
        watchChanged(VehicleWatchService.state());
    }

    private void watchChanged(JSONObject state) {
        if (closed) return;
        String previousError = watchState.optString("error");
        watchState = state;
        if (resumed) tracking.sync(state, activeWatch());
        if (resumed && state.has("error") && !state.optString("error").equals(previousError)) toast(state.optString("error"));
        draw();
        updatePanel();
    }

    void vehicles(List<LabTransit.Vehicle> rows) { tracking.vehicles(rows); }

    private void markerChanged() {
        if (closed || !resumed) return;
        draw();
        updatePanel();
    }

    boolean watches(LabTransit.Vehicle vehicle) {
        JSONObject watch = watchState.optJSONObject("watch");
        return activeWatch() && watch != null && rawId(vehicle).equals(watch.optString("vehicleId"))
            && vehicle.type().equals(watch.optString("type"))
            && vehicle.number().equalsIgnoreCase(watch.optString("number"));
    }

    private boolean activeWatch() {
        return watchState.optBoolean("active") || watchState.optBoolean("pending");
    }

    private String watchStatus() {
        if (watchState.has("error")) return watchState.optString("error");
        if (watchState.optBoolean("pending")) return "Подготовка наблюдения";
        return switch (watchState.optString("status")) {
            case "arrived" -> "Машина приблизилась";
            case "expired" -> "Время наблюдения истекло";
            case "stopped" -> "Наблюдение остановлено";
            case "unavailable" -> "Нет свежих данных";
            case "waiting", "searching" -> "Ожидаем приближения";
            default -> "Наблюдение не включено";
        };
    }

    void watches() {
        if (closed || !resumed) return;
        JSONObject request = watchState.optJSONObject("watch");
        if (request == null) {
            showDialog(new SlintAlert.Builder(activity, dark).setTitle("Наблюдение за транспортом")
                .setMessage("Выберите конкретную машину на карте, затем остановку или точку для уведомления.")
                .setPositiveButton("Понятно", null));
            return;
        }
        try {
            VehicleWatchFeed.Request data = VehicleWatchFeed.Request.parse(request);
            boolean hasPosition = tracking.fresh() != null;
            SlintAlert.Builder builder = new SlintAlert.Builder(activity, dark).setTitle(data.title())
                .setMessage(data.name() + "\n" + watchStatus()
                    + (activeWatch() && !hasPosition ? "\nПока нет свежей позиции машины" : ""));
            if (activeWatch()) builder
                .setPositiveButton(hasPosition ? "К машине" : "К точке", (d, which) -> showWatchOnMap(data, hasPosition))
                .setNeutralButton("Остановить", (d, which) -> cancelObservation());
            showDialog(builder.setNegativeButton("Закрыть", null));
        } catch (JSONException invalid) { toast("Наблюдение недоступно"); }
    }

    private void showWatchOnMap(VehicleWatchFeed.Request request, boolean vehicle) {
        JSONArray fix = vehicle ? freshWatchCoordinates() : null;
        if (vehicle && fix == null) {
            toast("Позиция машины устарела");
            return;
        }
        LatLng point = fix == null ? new LatLng(request.latitude(), request.longitude())
            : new LatLng(fix.optDouble(1), fix.optDouble(0));
        manualMove();
        map.easeCamera(NativeMapActivity.centerPoint(map,point, 15.7), 400);
    }

    boolean tap(LatLng point) {
        if (closed) return false;
        if (draft != null) {
            confirmWatch(point, "Выбранная точка");
            return true;
        }
        if (activeWatch() && source != null && !map.queryRenderedFeatures(
                map.getProjection().toScreenLocation(point), TARGET, WATCH, LABEL).isEmpty()) {
            watches();
            return true;
        }
        return false;
    }

    boolean back() {
        if (draft != null) { clearDraft(); return true; }
        if (notificationPending != null) { notificationPending = null; updatePanel(); return true; }
        if (guidance) { if(guidePanel==null || !guidePanel.collapse())stopNavigation(); return true; }
        if (locating || pointCallback != null) { cancelLocationRequest(); return true; }
        return false;
    }

    private void clearDraft() { draft = null; updatePanel(); }

    private void cancelObservation() {
        if (draft != null) { clearDraft(); return; }
        if (notificationPending != null) { notificationPending = null; permissionVehicle = null; updatePanel(); return; }
        VehicleWatchService.stop();
        watchChanged(VehicleWatchService.state());
    }

    private JSONArray freshWatchCoordinates() {
        JSONObject position = tracking.fresh();
        if (!activeWatch() || position == null || position.optLong("expiresAt") <= System.currentTimeMillis())
            return null;
        return position.optJSONArray("coordinates");
    }

    private void draw() {
        if (closed || source == null) return;
        main.removeCallbacks(expireMarker);
        try {
            JSONArray features = new JSONArray();
            if (fresh(last, FIX_AGE)) features.put(marker(last.getLongitude(), last.getLatitude(), "gps", ""));
            JSONObject request = activeWatch() ? watchState.optJSONObject("watch") : null;
            if (request != null) {
                JSONArray target = request.optJSONArray("coordinates");
                if (target != null) features.put(marker(target.optDouble(0), target.optDouble(1), "target", request.optString("name")));
                JSONObject fix = tracking.fresh();
                JSONArray position = fix == null ? null : fix.optJSONArray("coordinates");
                if (position != null) {
                    String label = step(request.optString("type"), request.optString("number"));
                    String fleet = fix.optString("fleetNumber", request.optString("fleetNumber"));
                    String plate = fix.optString("plateNumber", request.optString("plateNumber"));
                    if (!fleet.isEmpty()) label += " · № " + fleet;
                    if (!plate.isEmpty()) label += " · " + plate;
                    features.put(marker(position.optDouble(0), position.optDouble(1), "vehicle", label));
                    if (resumed) main.postDelayed(expireMarker,
                        Math.max(1, Math.min(fix.optLong("expiresAt"), fix.optLong("observedAt") + 60_000L)
                            - System.currentTimeMillis() + 1));
                }
            }
            String json = new JSONObject().put("type", "FeatureCollection").put("features", features).toString();
            if (!json.equals(rendered)) {
                source.setGeoJson(json);
                rendered = json;
            }
        } catch (JSONException invalid) {
            if (!rendered.equals(EMPTY)) source.setGeoJson(EMPTY);
            rendered = EMPTY;
        }
    }

    private static JSONObject marker(double lon, double lat, String kind, String label) throws JSONException {
        return new JSONObject().put("type", "Feature").put("geometry", new JSONObject()
            .put("type", "Point").put("coordinates", new JSONArray().put(lon).put(lat)))
            .put("properties", new JSONObject().put("kind", kind).put("label", label));
    }

    private void updatePanel() {
        if (closed) return;
        boolean watching = draft != null || notificationPending != null || activeWatch();
        if(activity instanceof NativeMapActivity screen)screen.controls().watching(watching);
        drawGuide();
        boolean topNavigation=guidance&&guidePanel==null;
        navigation.setVisibility(topNavigation ? View.VISIBLE : View.GONE);
        observation.setVisibility(watching ? View.VISIBLE : View.GONE);
        panel.setVisibility(topNavigation || watching ? View.VISIBLE : View.GONE);
        if (topNavigation) {
            if (!navMessage.contentEquals(navText.getText())) navText.setText(navMessage);
            followButtonState();
        }
        if (watching) {
            String text;
            if (draft != null) text = "Выберите остановку или точку на карте";
            else if (notificationPending != null) text = "Разрешите уведомления";
            else {
                JSONObject watch = watchState.optJSONObject("watch");
                text = watch == null ? watchStatus() : step(watch.optString("type"), watch.optString("number"))
                    + "\n" + ("unavailable".equals(watchState.optString("status")) ? watchStatus()
                        : tracking.fresh() == null ? "Уточняем позицию" : watch.optString("name"));
            }
            if (!text.contentEquals(watchText.getText())) watchText.setText(text);
            watchButton.setVisibility(activeWatch() && draft == null ? View.VISIBLE : View.GONE);
        }
    }

    private void followButtonState() {
        if(guidePanel!=null){drawGuide();return;}
        followButton.setEnabled(!following);
        followButton.setText(following ? "GPS" : "Ко мне");
        followButton.setContentDescription(following ? "Следование по GPS" : "Возобновить слежение камеры");
    }

    private void appearance() {
        MaterialPalette colors=MaterialPalette.of(dark);
        int foreground = colors.ink;
        int surface = colors.container;
        for (LinearLayout card : new LinearLayout[]{navigation, observation}) {
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(surface);
            shape.setCornerRadius(dp(22));
            card.setBackground(shape);
        }
        navText.setTextColor(foreground);
        watchText.setTextColor(foreground);
        for (Button button : new Button[]{followButton, stopButton, watchButton, cancelWatchButton}) {
            button.setTextColor(colors.accent);
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(colors.high);
            shape.setCornerRadius(dp(24));
            GradientDrawable mask=new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadius(dp(24));
            button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((colors.accent&0x00ffffff)|0x1a000000),shape,mask));
        }
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(6), dp(6), dp(6));
        row.setElevation(dp(4));
        row.setClickable(true);
        return row;
    }

    private TextView text() {
        TextView result = SlintRender.text(activity);
        result.setTextSize(13);
        result.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
        result.setMaxLines(3);
        result.setPadding(0, 0, dp(6), 0);
        return result;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button result = SlintRender.button(activity);
        result.setText(label);
        result.setTextSize(12);
        result.setAllCaps(false);
        result.setMinWidth(dp(48));
        result.setMinimumWidth(dp(48));
        result.setMinHeight(dp(48));
        result.setMinimumHeight(dp(48));
        result.setPadding(dp(10), 0, dp(10), 0);
        result.setElevation(0);
        result.setStateListAnimator(null);
        result.setOnClickListener(listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(48));
        params.setMargins(dp(4), 0, 0, 0);
        result.setLayoutParams(params);
        return result;
    }

    private LinearLayout.LayoutParams weighted() {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
    }

    private LinearLayout.LayoutParams cardParams() {
        LinearLayout.LayoutParams result = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        result.bottomMargin = dp(6);
        return result;
    }

    private void showDialog(SlintAlert.Builder builder) {
        if (dialog != null) dialog.dismiss();
        dialog = builder.create();
        dialog.show();
    }

    private int dp(float n) { return Math.round(n * activity.getResources().getDisplayMetrics().density); }
    private void toast(String message) { Toast.makeText(activity, message, Toast.LENGTH_LONG).show(); }
}
