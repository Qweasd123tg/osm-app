package app.sloi.map;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.AtomicFile;
import android.util.Log;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.MapLibre;
import org.maplibre.android.RenderingEngine;
import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapLibreMapOptions;
import org.maplibre.android.maps.MapView;
import org.maplibre.android.maps.Style;
import org.maplibre.android.module.http.HttpRequestUtil;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.MediaType;
import org.maplibre.android.style.layers.FillExtrusionLayer;
import org.maplibre.android.style.layers.PropertyFactory;
import org.maplibre.android.style.layers.TransitionOptions;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class NativeMapActivity extends Activity implements LabControls.Actions {
    private static final String TAG = "SloiNative";
    private static final String GLYPHS = "https://tiles.openfreemap.org/fonts/";
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private MapView view;
    private MapLibreMap map;
    private LabControls controls;
    private LabStops stops;
    private CameraTrial trial;
    private LabMobility mobility;
    private volatile LabPlatform platform;
    private boolean pendingReload, failed;
    private Boolean pendingTilt;
    private Intent opening;
    private String scene = "base";
    private boolean preparing;
    private boolean integrated;
    private String pending;
    private String backend;
    private int revision;
    private boolean dark, ready, resumed;
    private volatile boolean full;
    private FillExtrusionLayer volumes;
    private float opacity = -1;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        MapLibre.getInstance(getApplicationContext());
        backend = RenderingEngine.getCurrentType().name().toLowerCase(Locale.ROOT);
        installResources(getApplicationContext().getAssets(), new java.lang.ref.WeakReference<>(this));
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        android.content.SharedPreferences prefs = getSharedPreferences("vulkan-map", MODE_PRIVATE);
        dark = systemTheme(prefs);
        FrameLayout root = new FrameLayout(this);
        view = new MapView(this, new MapLibreMapOptions().textureMode(false)
            .camera(new CameraPosition.Builder().target(new org.maplibre.android.geometry.LatLng(
                prefs.getFloat("lat", getApplication() instanceof LabPlatform.Provider ? 20f : 59.9344f),
                prefs.getFloat("lon", getApplication() instanceof LabPlatform.Provider ? 0f : 30.334f)))
                .zoom(prefs.getFloat("zoom", getApplication() instanceof LabPlatform.Provider ? 2f : 14.5f)).tilt(prefs.getFloat("tilt", 0))
                .bearing(prefs.getFloat("bearing", 0)).build()).minZoomPreference(1).maxZoomPreference(19)
            .maxPitchPreference(60).foregroundLoadColor(Color.rgb(237, 240, 244)));
        view.onCreate(saved);
        stops = new LabStops(getAssets());
        root.addView(view);
        controls = new LabControls(this, backend.equals("vulkan") ? "Vulkan" : "OpenGL ES", this);
        integrated = "app.sloi.map".equals(getPackageName());
        root.addView(controls);
        setContentView(root);
        root.setOnApplyWindowInsetsListener((parent, insets) -> {
            int bottom = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT>=30) bottom=Math.max(bottom,insets.getInsets(WindowInsets.Type.ime()).bottom);
            parent.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(), 0);
            controls.setPadding(0, 0, 0, bottom);
            positionAttribution();
            return insets.consumeSystemWindowInsets();
        });
        root.requestApplyInsets();
        controls.setStatus("Загрузка карты");
        if (saved == null) { opening = getIntent(); accept(getIntent()); }
        view.addOnDidFinishRenderingFrameListener((boolean fully, double encoding, double rendering) -> full = fully);
        view.addOnDidFailLoadingMapListener(message -> {
            Log.e(TAG, message);
            failed = true;
            controls.setStatus("Ошибка карты · проверьте сеть");
            if (trial != null) trial.cancel("Ошибка загрузки карты");
            if (pending != null) failPending("Ошибка загрузки карты");
            if (platform != null) platform.fallback();
            if (pendingReload && resumed && !preparing && trial == null) refreshMap();
        });
        view.getMapAsync(renderer -> {
            map = renderer;
            mobility = new LabMobility(view, map, controls, integrated ? this::classic : null);
            if (getApplication() instanceof LabPlatform.Provider provider) {
                platform = provider.create(this, root, map, mobility);
                controls.integrate(platform);
                mobility.connect(platform);
                if (resumed) platform.resume();
            }
            if (resumed) mobility.resume();
            positionAttribution();
            map.addOnCameraMoveListener(this::updateBuildings);
            map.addOnCameraIdleListener(() -> {
                if (ready) {
                    updateBuildings();
                    stops.update(map);
                    mobility.idle();
                    if (platform != null && !preparing && trial == null) platform.idle();
                }
            });
            loadTheme();
        });
    }

    // Keep the same local glyph blocks and external fallback as basemap.js.
    private static void installResources(android.content.res.AssetManager assets,
            java.lang.ref.WeakReference<NativeMapActivity> owner) {
        HttpRequestUtil.setOkHttpClient(new OkHttpClient.Builder().addInterceptor(chain -> {
            String url = chain.request().url().toString();
            if (url.startsWith(GLYPHS)) {
                String path = url.substring(GLYPHS.length()).replace("%20", " ");
                if (path.matches("Noto Sans (Regular|Bold|Italic)/(0-255|256-511|1024-1279|1280-1535|8192-8447|8448-8703)\\.pbf")) {
                    try (java.io.InputStream stream = assets.open("vendor/map-fonts/" + path)) {
                        return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK").body(ResponseBody.create(
                                StopNameLayer.readCatalogue(stream), MediaType.get("application/x-protobuf"))).build();
                    }
                }
            }
            NativeMapActivity screen = owner.get();
            LabPlatform features = screen != null ? screen.platform : null;
            if (features != null) {
                Response local = features.intercept(chain);
                if (local != null) return local;
            }
            return chain.proceed(chain.request());
        }).build());
    }

    private void positionAttribution() {
        if (map == null) return;
        int edge = Math.round(8 * getResources().getDisplayMetrics().density);
        if (integrated) {
            map.getUiSettings().setLogoEnabled(false);
            map.getUiSettings().setAttributionGravity(android.view.Gravity.TOP | android.view.Gravity.START);
            map.getUiSettings().setAttributionMargins(2 * edge, 2 * edge, edge, edge);
            map.getUiSettings().setCompassGravity(android.view.Gravity.TOP | android.view.Gravity.START);
            map.getUiSettings().setCompassMargins(2 * edge, 7 * edge, edge, edge);
            return;
        }
        int bottom = controls.getPaddingBottom() + edge;
        map.getUiSettings().setLogoMargins(edge, edge, edge, bottom);
        map.getUiSettings().setAttributionMargins(edge * 12, edge, edge, bottom);
    }

    private void loadTheme() {
        pendingReload = failed = false;
        ready = full = false;
        mobility.detach();
        if (platform != null) platform.detach();
        volumes = null;
        opacity = -1;
        int token = ++revision;
        String name = dark ? "dark" : "light";
        if(integrated) dark=systemTheme(getSharedPreferences("vulkan-map",MODE_PRIVATE));
        controls.setTheme(dark);
        controls.setReady(false);
        controls.setStatus("Загрузка карты");
        getWindow().getDecorView().setSystemUiVisibility(dark
            ? getWindow().getDecorView().getSystemUiVisibility() & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            : getWindow().getDecorView().getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        ((View) view.getParent()).setBackgroundColor(dark ? 0xff1d232b : 0xfff7f8fa);
        String source = platform == null ? null : platform.sourceUrl();
        io.execute(() -> {
            try (BufferedReader input = new BufferedReader(new InputStreamReader(
                    getAssets().open(name + ".json"), StandardCharsets.UTF_8))) {
                String raw = input.readLine();
                String json;
                if (source == null || source.isEmpty()) json = raw;
                else {
                    JSONObject config = new JSONObject(raw);
                    config.getJSONObject("sources").getJSONObject("openmaptiles").put("url", source);
                    json = config.toString();
                }
                runOnUiThread(() -> {
                    if (revision != token) return;
                    map.setStyle(new Style.Builder().fromJson(json), style -> {
                        if (revision != token) return;
                        volumes = style.getLayerAs("basemap-volumes");
                        if (volumes == null || style.getLayer("base-" + name + ":building") == null) {
                            failPending("Не удалось открыть стиль");
                            return;
                        }
                        volumes.setFillExtrusionOpacityTransition(new TransitionOptions(0, 0));
                        stops.attach(style, dark);
                        mobility.attach(style);
                        if (platform != null) platform.attach(style, dark);
                        ready = true;
                        rememberRenderer();
                        controls.setReady(true);
                        controls.setStatus("");
                        updateBuildings();
                        stops.update(map);
                        if (platform != null && opening != null) {
                            platform.open(opening);
                            opening = null;
                        }
                        if(integrated && systemTheme(getSharedPreferences("vulkan-map",MODE_PRIVATE))!=dark)
                            pendingReload=true;
                        if (pendingReload && resumed) { loadTheme(); return; }
                        if(pendingTilt!=null) setTilt(pendingTilt);
                        startPending();
                    });
                });
            } catch (IOException | JSONException error) {
                runOnUiThread(() -> { if (revision == token) failPending("Стиль недоступен"); });
            }
        });
    }

    void refreshMap() {
        if (isFinishing() || isDestroyed()) return;
        if ((!ready && !failed) || trial != null || preparing || !resumed) pendingReload = true;
        else loadTheme();
    }

    boolean night() { return dark; }
    LabControls controls() { return controls; }
    MapView mapView() { return view; }

    void updateBuildings() {
        if (!ready) return;
        CameraPosition camera = map.getCameraPosition();
        if (camera.target == null) return;
        boolean tilted = camera.tilt > .1;
        controls.setTilted(tilted);
        double meters = Math.cos(Math.toRadians(camera.target.getLatitude())) * 40075016.68557849
            * 100 / (512 * Math.pow(2, camera.zoom));
        controls.updateScale(meters);
        double limit = platform != null ? platform.buildingLimit() : 250;
        double t = limit <= 0 ? 0 : Math.min(1, Math.max(0, (limit - meters) / (limit * .2)));
        float next = tilted ? (platform!=null?platform.buildingOpacity():.65f) * Math.round(48 * t * t * (3 - 2 * t)) / 48f : 0;
        if (next != opacity) {
            opacity = next;
            volumes.setProperties(PropertyFactory.fillExtrusionOpacity(next));
        }
    }

    @Override public void toggleTilt() {
        if (!ready || trial != null) return;
        setTilt(map.getCameraPosition().tilt<=.1);
    }

    void setTilt(boolean on) {
        if(!ready){pendingTilt=on;return;}
        pendingTilt=null;
        if(trial!=null)return;
        CameraPosition camera = map.getCameraPosition();
        CameraPosition next = new CameraPosition.Builder(camera).tilt(on?45:0).build();
        map.easeCamera(CameraUpdateFactory.newCameraPosition(next), 360);
    }

    private boolean systemTheme(android.content.SharedPreferences prefs) {
        int selection=prefs.getInt("appearance",prefs.contains("dark")?(prefs.getBoolean("dark",false)?2:1):0);
        return selection==0 ? (getResources().getConfiguration().uiMode
            & android.content.res.Configuration.UI_MODE_NIGHT_MASK)==android.content.res.Configuration.UI_MODE_NIGHT_YES
            : selection==2;
    }

    void appearance(int value) {
        android.content.SharedPreferences prefs=getSharedPreferences("vulkan-map",MODE_PRIVATE);
        prefs.edit().putInt("appearance",value).apply();
        if (systemTheme(prefs)!=dark) toggleTheme();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration value) {
        super.onConfigurationChanged(value);
        if (ready && systemTheme(getSharedPreferences("vulkan-map",MODE_PRIVATE))!=dark) toggleTheme();
    }

    @Override public void toggleTheme() {
        if (!ready || trial != null) return;
        dark = !dark;
        getSharedPreferences("vulkan-map",MODE_PRIVATE).edit().putBoolean("dark",dark).apply();
        loadTheme();
    }

    @Override public void toggleBenchmark() {
        if (trial != null) trial.cancel("Замер отменён");
        else if (preparing) failPending("Замер отменён");
        else if (ready) {
            scene = mobility.liveEnabled() ? "traffic" : "center";
            pending = "manual";
            startPending();
        }
    }

    @Override public void toggleTrip() { if (ready) mobility.toggleTrip(); }
    @Override public void toggleLivePanel() { if (ready) mobility.toggleFilters(); }
    @Override public void dismissPanel() { if (mobility != null) mobility.dismiss(); }

    @Override public void onBackPressed() {
        if (trial != null || preparing) toggleBenchmark();
        else if (!controls.hideResults() && (platform == null || !platform.back())
                && (mobility == null || (!mobility.collapsePanel() && !mobility.dismiss()))) super.onBackPressed();
    }

    void classic() {
        if (!integrated || trial != null || preparing) return;
        getSharedPreferences("renderer", MODE_PRIVATE).edit().putBoolean("vulkan", false).apply();
        startActivity(new Intent("app.sloi.map.CLASSIC").setClassName(this, "app.sloi.map.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    private void rememberRenderer() {
        if (integrated && ready && "app.sloi.map.OPEN_VULKAN".equals(getIntent().getAction())) {
            getSharedPreferences("renderer", MODE_PRIVATE).edit().putBoolean("vulkan", true).apply();
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (platform != null && ready) platform.open(intent); else opening = intent;
        rememberRenderer();
        accept(intent);
    }

    private void accept(Intent intent) {
        String id = intent.getStringExtra("benchmarkId");
        if (!BuildConfig.DEBUG || id == null || !id.matches("[a-f0-9]{16}")) return;
        if (trial != null) trial.cancel("Запрошен новый замер");
        if (preparing) failPending("Запрошен новый замер");
        String requested = intent.getStringExtra("benchmarkScene");
        scene = "traffic".equals(requested) || "center".equals(requested) ? requested : "base";
        pending = id;
        startPending();
    }

    private void startPending() {
        if (!resumed || !ready || pending == null || trial != null || preparing) return;
        preparing = true;
        controls.setRunning(true);
        if (platform != null) platform.benchmark(true);
        controls.setStatus("traffic".equals(scene) ? "Загружаю транспорт" : "Подготовка");
        map.cancelTransitions();
        mobility.prepare(scene, () -> {
            preparing = false;
            String id = pending;
            pending = null;
            trial = new CameraTrial(id, backend, dark ? "dark" : "light", scene, mobility,
                view, map, stops, () -> full, controls::setStatus, this::completed);
            trial.start();
        }, this::failPending);
    }

    private void failPending(String message) {
        controls.setStatus(message);
        if (pending == null) return;
        try { completed(new JSONObject().put("id", pending).put("error", message)); }
        catch (JSONException invalid) { Log.e(TAG, message, invalid); }
        pending = null;
    }

    private void completed(JSONObject report) {
        trial = null;
        preparing = false;
        if (mobility != null) mobility.restore();
        controls.setRunning(false);
        if (platform != null) platform.benchmark(false);
        if (pendingReload && resumed) refreshMap();
        String text = report.toString();
        Log.i(TAG, text);
        if (report.has("error")) {
            controls.setStatus(report.optString("error"));
        } else {
            JSONArray runs = report.optJSONArray("runs");
            JSONObject flat = runs.optJSONObject(0), tilt = runs.optJSONObject(1);
            controls.setStatus("");
            controls.showResults(flat.optDouble("fps"), flat.optDouble("p95Ms"),
                tilt.optDouble("fps"), tilt.optDouble("p95Ms"));
        }
        io.execute(() -> {
            AtomicFile target = new AtomicFile(new File(getFilesDir(), "measurement.json"));
            FileOutputStream out = null;
            try {
                out = target.startWrite();
                out.write(text.getBytes(StandardCharsets.UTF_8));
                target.finishWrite(out);
            } catch (IOException failure) {
                target.failWrite(out);
                Log.e(TAG, "Measurement not saved", failure);
            }
        });
    }

    @Override protected void onStart() { super.onStart(); view.onStart(); }
    @Override protected void onResume() {
        super.onResume();
        view.onResume();
        resumed = true;
        if (mobility != null) mobility.resume();
        if (platform != null) platform.resume();
        if (pendingReload && (ready || failed)) refreshMap();
        startPending();
    }
    @Override protected void onPause() {
        resumed = false;
        if (mobility != null) mobility.pause();
        if (trial != null) trial.cancel("Замер прерван");
        if (preparing) failPending("Замер прерван");
        if (platform != null) platform.pause();
        if (ready && map != null) {
            CameraPosition camera = map.getCameraPosition();
            if (camera.target != null) getSharedPreferences("vulkan-map", MODE_PRIVATE).edit()
                .putFloat("lat", (float) camera.target.getLatitude())
                .putFloat("lon", (float) camera.target.getLongitude())
                .putFloat("zoom", (float) camera.zoom).putFloat("tilt", (float) camera.tilt)
                .putFloat("bearing", (float) camera.bearing).apply();
        }
        view.onPause();
        super.onPause();
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (platform != null) platform.result(request, result, data);
    }
    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (platform != null) platform.permissions(code, names, results);
    }
    @Override protected void onStop() { view.onStop(); super.onStop(); }
    @Override public void onLowMemory() { super.onLowMemory(); view.onLowMemory(); }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        view.onSaveInstanceState(out);
        out.putBoolean("dark", dark);
    }
    @Override protected void onDestroy() {
        revision++;
        ready = false;
        if (mobility != null) mobility.close();
        if (platform != null) { platform.close(); platform = null; }
        stops.close();
        io.shutdown();
        view.onDestroy();
        super.onDestroy();
    }
}
