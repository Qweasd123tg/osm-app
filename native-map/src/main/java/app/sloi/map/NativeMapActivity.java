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
import org.maplibre.android.geometry.LatLng;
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
    private LatLng mapPlace;
    private View startupProgress;
    private org.maplibre.android.style.sources.GeoJsonSource selectedPlaceSource;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if(getApplication() instanceof LabPlatform.Provider host) host.opening(this);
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
        applyWindowTheme(root);
        view = new MapView(this, new MapLibreMapOptions().textureMode(false)
            .camera(new CameraPosition.Builder().target(new org.maplibre.android.geometry.LatLng(
                prefs.getFloat("lat", getApplication() instanceof LabPlatform.Provider ? 20f : 59.9344f),
                prefs.getFloat("lon", getApplication() instanceof LabPlatform.Provider ? 0f : 30.334f)))
                .zoom(prefs.getFloat("zoom", getApplication() instanceof LabPlatform.Provider ? 2f : 14.5f)).tilt(prefs.getFloat("tilt", 0))
                .bearing(prefs.getFloat("bearing", 0)).build()).minZoomPreference(1).maxZoomPreference(19)
            .maxPitchPreference(60).foregroundLoadColor(MaterialPalette.of(dark).container));
        view.onCreate(saved);
        stops = new LabStops(getAssets());
        root.addView(view);
        controls = new LabControls(this, backend.equals("vulkan") ? "Vulkan" : "OpenGL ES", this);
        integrated = getApplication() instanceof LabPlatform.Provider;
        // getMapAsync can take a few frames. Never expose the renderer
        // comparison buttons before the application dock is connected.
        if(integrated)controls.setVisibility(View.INVISIBLE);
        root.addView(controls);
        if(integrated) {
            android.widget.ProgressBar loading=new android.widget.ProgressBar(this,null,
                    android.R.attr.progressBarStyleHorizontal);
            loading.setContentDescription("Загрузка карты");
            loading.setIndeterminate(true);
            loading.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(MaterialPalette.of(dark).primary));
            root.addView(loading,new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                    Math.round(4*getResources().getDisplayMetrics().density),android.view.Gravity.TOP));
            startupProgress=loading;
        }
        setContentView(root);
        root.setOnApplyWindowInsetsListener((parent, insets) -> {
            int bottom = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT>=30) bottom=Math.max(bottom,insets.getInsets(WindowInsets.Type.ime()).bottom);
            parent.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(), 0);
            controls.setPadding(0, 0, 0, bottom);
            controls.applyMapInsets();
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
                controls.setVisibility(View.VISIBLE);
                root.removeView(startupProgress);
                startupProgress=null;
                controls.mapCameraActions(this::resetBearing,this::recenterPlace);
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
            map.getUiSettings().setAttributionMargins(Math.round(1.75f*edge), Math.round(1.75f*edge), edge, edge);
            map.getUiSettings().setCompassEnabled(false);
            // Keep MapLibre's own click listener, accessibility label and attribution dialog.
            android.widget.ImageView attribution = view.findViewWithTag("attrView");
            if (attribution != null) {
                float density = getResources().getDisplayMetrics().density;
                int size = Math.round(24 * density);
                android.graphics.Bitmap image = android.graphics.Bitmap.createBitmap(size,size,android.graphics.Bitmap.Config.ARGB_8888);
                image.setDensity(getResources().getDisplayMetrics().densityDpi);
                android.graphics.Canvas canvas = new android.graphics.Canvas(image);
                android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                paint.setColor(dark ? 0xff1e2127 : Color.WHITE);
                canvas.drawRoundRect(0,0,size,size,7*density,7*density,paint);
                ClassicMapIcons.draw(canvas,"INFO",dark ? Color.WHITE : Color.BLACK,3.5f*density,3.5f*density,17*density);
                attribution.setImageBitmap(image);
                attribution.setImageTintList(null);
                attribution.clearColorFilter();
            }
            return;
        }
        int bottom = controls.getPaddingBottom() + edge;
        map.getUiSettings().setLogoMargins(edge, edge, edge, bottom);
        map.getUiSettings().setAttributionMargins(edge * 12, edge, edge, bottom);
    }

    private void applyWindowTheme(View root) {
        root.setBackgroundColor(MaterialPalette.of(dark).low);
        View decor=getWindow().getDecorView();
        int light=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        decor.setSystemUiVisibility(dark ? decor.getSystemUiVisibility() & ~light
                : decor.getSystemUiVisibility() | light);
    }

    private void loadTheme() {
        pendingReload = failed = false;
        ready = full = false;
        mobility.detach();
        if (platform != null) platform.detach();
        volumes = null;
        selectedPlaceSource=null;
        opacity = -1;
        int token = ++revision;
        if(integrated) dark=systemTheme(getSharedPreferences("vulkan-map",MODE_PRIVATE));
        String name = dark ? "dark" : "light";
        controls.setTheme(dark);
        positionAttribution();
        controls.setReady(false);
        controls.setStatus("Загрузка карты");
        applyWindowTheme((View)view.getParent());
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
                        if(integrated) attachSelectedPlace(style);
                        ready = true;
                        rememberRenderer();
                        controls.setReady(true);
                        controls.setStatus("");
                        updateBuildings();
                        stops.update(map);
                        dispatchOpening();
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

    void selectMapPlace(LatLng point) { selectMapPlace(point,"Точка на карте"); }

    void selectMapPlace(LatLng point, String name) {
        mapPlace=point;
        controls.placeName(point == null ? "" : name);
        drawSelectedPlace();
        updateMapControls();
    }
    void clearMapPlace() { if (mapPlace != null) selectMapPlace(null); }
    void placeCardHeight(int heightPx) { controls.placeCardHeight(heightPx); }

    private void attachSelectedPlace(Style style) {
        final String id="native-selected-place",image="native-selected-pin";
        float density=getResources().getDisplayMetrics().density;
        android.graphics.Bitmap bitmap=android.graphics.Bitmap.createBitmap(Math.round(36*density),Math.round(42*density),android.graphics.Bitmap.Config.ARGB_8888);
        bitmap.setDensity(getResources().getDisplayMetrics().densityDpi);
        android.graphics.Canvas canvas=new android.graphics.Canvas(bitmap);
        canvas.scale(density,density);
        android.graphics.Path pin=new android.graphics.Path();
        pin.moveTo(18,40);
        pin.cubicTo(15,35,3.5f,25.8f,3.5f,17);
        pin.arcTo(3.5f,2.5f,32.5f,31.5f,180,180,false);
        pin.cubicTo(32.5f,25.8f,21,35,18,40);
        pin.close();
        android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xff2866da);
        paint.setShadowLayer(2.8f,0,1f,0x5c001437);
        canvas.drawPath(pin,paint);
        paint.clearShadowLayer();
        paint.setStyle(android.graphics.Paint.Style.STROKE);
        paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        paint.setStrokeWidth(2.2f);
        paint.setColor(Color.WHITE);
        canvas.drawPath(pin,paint);
        paint.setStyle(android.graphics.Paint.Style.FILL);
        canvas.drawCircle(18,17,5,paint);
        style.addImage(image,bitmap);
        selectedPlaceSource=new org.maplibre.android.style.sources.GeoJsonSource(id);
        style.addSource(selectedPlaceSource);
        style.addLayer(new org.maplibre.android.style.layers.SymbolLayer(id,id).withProperties(
            PropertyFactory.iconImage(image),PropertyFactory.iconAnchor("bottom"),
            PropertyFactory.iconAllowOverlap(true),PropertyFactory.iconIgnorePlacement(false),
            PropertyFactory.iconRotationAlignment("viewport"),PropertyFactory.iconPitchAlignment("viewport"),
            PropertyFactory.iconPadding(0f)));
        drawSelectedPlace();
    }

    private void drawSelectedPlace() {
        if(selectedPlaceSource==null)return;
        if(mapPlace==null)selectedPlaceSource.setGeoJson("{\"type\":\"FeatureCollection\",\"features\":[]}");
        else selectedPlaceSource.setGeoJson(org.maplibre.geojson.Feature.fromGeometry(
            org.maplibre.geojson.Point.fromLngLat(mapPlace.getLongitude(),mapPlace.getLatitude())));
    }

    private void updateMapControls() {
        if(map==null||!integrated)return;
        controls.cameraBearing(map.getCameraPosition().bearing);
        boolean far=false;
        if(mapPlace!=null) {
            android.graphics.PointF point=map.getProjection().toScreenLocation(mapPlace);
            float threshold=56*getResources().getDisplayMetrics().density;
            far=Math.hypot(point.x-view.getWidth()/2f,point.y-view.getHeight()/2f)>=threshold;
        }
        controls.selectedPlace(mapPlace!=null,far);
    }

    private void resetBearing() {
        if(!ready)return;
        CameraPosition next=new CameraPosition.Builder(map.getCameraPosition()).bearing(0).build();
        if(android.animation.ValueAnimator.areAnimatorsEnabled())map.easeCamera(CameraUpdateFactory.newCameraPosition(next),300);
        else map.moveCamera(CameraUpdateFactory.newCameraPosition(next));
    }
    /** Line fits pad the camera above the sheet. Free-standing markers use the whole viewport. */
    static org.maplibre.android.camera.CameraUpdate centerPoint(MapLibreMap map,LatLng point,double zoom) {
        return CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder(map.getCameraPosition())
            .padding(0,0,0,0).target(point).zoom(zoom).build());
    }

    static void focusStop(MapLibreMap map, MapView view, LatLng point, int covered) {
        // Keep the selected stop in the visible part of the map, above the sheet.
        float density = view.getResources().getDisplayMetrics().density;
        int bottom = Math.max(0,Math.min(covered,view.getHeight()-Math.round(96*density)));
        int right = Math.min(Math.round(64*density),view.getWidth()/4);
        CameraPosition camera = map.getCameraPosition();
        double zoom = Math.max(16.25,camera.zoom);
        var center = LabStopFocus.center(point.getLatitude(),point.getLongitude(),zoom,camera.tilt,
                camera.bearing,density,view.getHeight(),right,bottom);
        var target = centerPoint(map,new LatLng(center.latitude(),center.longitude()),zoom);
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) map.easeCamera(target,400);
        else map.moveCamera(target);
    }

    private void recenterPlace() {
        if(!ready||mapPlace==null)return;
        var next=centerPoint(map,mapPlace,Math.max(15.6,map.getCameraPosition().zoom));
        if(android.animation.ValueAnimator.areAnimatorsEnabled()) map.animateCamera(next,520);
        else map.moveCamera(next);
    }

    boolean hasVisibleVolumes() { return ready && opacity > 0; }

    void updateBuildings() {
        if (!ready) return;
        updateMapControls();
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
        opening = intent;
        dispatchOpening();
        rememberRenderer();
        accept(intent);
    }

    private void dispatchOpening() {
        if (!ready || !resumed || platform == null || opening == null) return;
        Intent intent = opening;
        opening = null;
        platform.open(intent);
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
        dispatchOpening();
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
