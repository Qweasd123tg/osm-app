package app.sloi.map;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.widget.CheckBox;
import android.content.SharedPreferences;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.widget.EditText;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.android.style.sources.VectorSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.Geometry;
import org.maplibre.geojson.LineString;
import org.maplibre.geojson.MultiLineString;
import org.maplibre.geojson.Point;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import static org.maplibre.android.style.expressions.Expression.*;
import static org.maplibre.android.style.layers.PropertyFactory.*;

/** Built-in native implementations of the two separately enabled outdoor extensions. */
final class NativeOutdoor {
    private static final String EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}";
    private static final String SKATE_SOURCE = "native-skate", SKATE_ROAD = "native-skate-road",
        SKATE_WALK = "native-skate-walk", DRAFT_SOURCE = "native-skate-draft",
        DRAFT_LAYER = "native-skate-selection", GUIDES = "native-skate-guides", WIND = "native-wind",
        WIND_MOTION = "native-wind-motion";
    private static final String[] QUALITY = {"smooth", "rough", "bad"};
    private static final String[] QUALITY_LABELS = {"Ровное", "Шероховатое", "Плохое"};
    private static final String[] COLORS = {"#208b61", "#c66c13", "#d84963"};
    private static final OkHttpClient WEATHER = new OkHttpClient.Builder().followRedirects(false)
        .callTimeout(12, TimeUnit.SECONDS).build();
    private final Activity activity;
    private final MapLibreMap map;
    private final InstalledExtensions installed;
    private final ExtensionStateStore storage;
    private final SharedPreferences graphics;
    private final PowerManager power;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor(), worker = Executors.newSingleThreadExecutor();
    private final Runnable renew = this::idle;
    private final Runnable animate = this::animationTick;
    private final SharedPreferences.OnSharedPreferenceChangeListener graphicsChanged = (preferences, key) -> {
        if ("economy".equals(key)) syncMotion();
    };
    private final MapLibreMap.OnCameraMoveStartedListener motionStart = reason -> {
        moving = true;
        stopMotion();
    };
    private final MapLibreMap.OnCameraIdleListener motionIdle = () -> {
        moving = false;
        syncMotion();
    };
    private Style style;
    private boolean dark, moving, motionRunning;
    private long motionStarted;
    private int motionFrame = -1;
    private final NativeOutdoorWindField windField = new NativeOutdoorWindField();
    private GeoJsonSource skateSource, draftSource, windSource;
    private boolean resumed, closed, skateEnabled, windEnabled, manual, editing, windInspect;
    private boolean skateInstalled, windInstalled;
    private int windDistance, skateDistance;
    private Boolean skateVisible;
    private SlintAlert dialog;
    private double speed = 5, from = 270;
    private JSONObject forecast, selectedHour;
    private NativeOutdoorWeather.Area requested;
    private Call weatherCall;
    private long retryAfter;
    private Future<?> fieldTask, roadTask, rememberTask;
    private int windGeneration, skateGeneration;
    private String fieldSignature = "", roadSignature = "", lastSkate = "", draftJson = "", windJson = "";
    private NativeOutdoorWindField.Result field;
    private NativeOutdoorWindField.Reading reading;
    private NativeOutdoorRoads.Selection draft;
    private JSONObject original;
    private final Map<NativeOutdoorRoads.Part, NativeOutdoorRoads.Part> remembered = new LinkedHashMap<>();
    private int rememberedPoints;

    NativeOutdoor(Activity activity, MapLibreMap map) {
        this.activity = activity;
        this.map = map;
        installed = new InstalledExtensions(activity);
        graphics = activity.getSharedPreferences("vulkan-map", Activity.MODE_PRIVATE);
        power = activity.getSystemService(PowerManager.class);
        graphics.registerOnSharedPreferenceChangeListener(graphicsChanged);
        map.addOnCameraMoveStartedListener(motionStart);
        map.addOnCameraIdleListener(motionIdle);
        SharedPreferences prefs = activity.getSharedPreferences("extension-state", Activity.MODE_PRIVATE);
        storage = new ExtensionStateStore(new ExtensionStateStore.Backend() {
            @Override public String read(String key) { return prefs.getString(key, null); }
            @Override public boolean write(String key, String value) { return prefs.edit().putString(key, value).commit(); }
        });
        readSettings();
    }

    private static JSONObject object(String raw, String member) throws JSONException {
        if (raw != null) return new JSONObject(raw);
        return new JSONObject().put("version", 1).put(member, new JSONObject());
    }

    private void readSettings() {
        try {
            JSONObject packages = new JSONObject(installed.installedJson());
            skateInstalled = packages.has("skate");
            windInstalled = packages.has("wind");
            JSONObject modules = object(storage.read(ExtensionStateStore.MODULES_KEY), "modules").getJSONObject("modules");
            JSONObject skate = modules.optJSONObject("skate"), wind = modules.optJSONObject("wind");
            skateEnabled = skateInstalled && skate != null && skate.optBoolean("enabled");
            windEnabled = windInstalled && wind != null && wind.optBoolean("enabled");
            JSONObject settings = wind == null ? null : wind.optJSONObject("settings");
            if (settings != null) {
                manual = settings.optBoolean("manual");
                speed = Math.max(0, Math.min(140, settings.optDouble("speed", 5)));
                from = Math.max(0, Math.min(360, settings.optDouble("from", 270)));
            }
        } catch (JSONException ignored) { }
    }

    private void saveSettings(String module, boolean enabled) {
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                String old = storage.read(ExtensionStateStore.MODULES_KEY);
                JSONObject root = object(old, "modules");
                JSONObject modules = root.getJSONObject("modules");
                JSONObject entry = modules.optJSONObject(module);
                if (entry == null) entry = new JSONObject().put("settings", new JSONObject());
                entry.put("enabled", enabled);
                if ("wind".equals(module)) entry.getJSONObject("settings").put("manual", manual).put("speed", speed).put("from", from);
                modules.put(module, entry);
                int result = storage.compareAndSet(ExtensionStateStore.MODULES_KEY, old, root.toString());
                if (result == 1) return;
                if (result < 0) break;
            }
        } catch (JSONException ignored) { }
        toast("Не удалось сохранить настройки слоя");
    }

    boolean windEnabled() { return windEnabled; }
    boolean skateEnabled() { return skateEnabled; }
    boolean windAvailable() { return windInstalled; }
    boolean skateAvailable() { return skateInstalled; }
    boolean skateEditing() { return editing; }
    void addSkateMark() {
        if(resumed&&!closed&&skateEnabled)startDraft(null);
    }
    private void skateControls() {
        if(activity instanceof NativeMapActivity screen)screen.controls().skateAction(skateEnabled,editing);
    }

    void windEnabled(boolean on) {
        boolean next = on && windInstalled;
        if (windEnabled == next) return;
        windEnabled = next;
        if (!next) {
            windInspect = false;
            selectedHour = null;
            cancelWeather();
            clearField();
        }
        saveSettings("wind", next);
        idle();
    }

    void skateEnabled(boolean on) {
        boolean next = on && skateInstalled;
        if (skateEnabled == next) return;
        skateEnabled = next;
        if (!next) clearDraft();
        else skateControls();
        saveSettings("skate", next);
        renderSkate();
    }

    void distances(int wind, int skate) {
        windDistance = Math.max(0, Math.min(2000, wind));
        skateDistance = Math.max(-1, Math.min(20000, skate));
        updateSkateVisibility();
        idle();
    }

    private double scale() {
        var camera = map.getCameraPosition();
        return camera.target == null ? Double.POSITIVE_INFINITY
            : Math.cos(Math.toRadians(Math.max(-85, Math.min(85, camera.target.getLatitude()))))
                * 40075016.68557849 / (512 * Math.pow(2, camera.zoom)) * 100;
    }

    private boolean windVisible() {
        return windEnabled && windInstalled && scale() <= (windDistance == 0 ? 1500 : windDistance);
    }

    private void updateSkateVisibility() {
        if (style == null) return;
        boolean visible = skateEnabled && (skateDistance <= 0 || scale() <= skateDistance);
        if (skateVisible != null && skateVisible == visible) return;
        skateVisible = visible;
        for (String id : new String[]{SKATE_ROAD, SKATE_WALK}) {
            LineLayer layer = style.getLayerAs(id);
            if (layer != null) layer.setProperties(visibility(visible ? "visible" : "none"));
        }
    }

    void attach(Style style, boolean dark) {
        this.style = style;
        this.dark = dark;
        skateSource = new GeoJsonSource(SKATE_SOURCE, EMPTY);
        draftSource = new GeoJsonSource(DRAFT_SOURCE, EMPTY);
        windSource = new GeoJsonSource(WIND, EMPTY);
        style.addSource(skateSource); style.addSource(draftSource); style.addSource(windSource);
        style.addLayer(new LineLayer(SKATE_WALK, SKATE_SOURCE).withFilter(eq(get("kind"), "sidewalk")).withProperties(
            lineWidth(4f), lineColor(toColor(get("color"))), lineCap("round"), lineJoin("round")));
        style.addLayer(new LineLayer(SKATE_ROAD, SKATE_SOURCE).withFilter(eq(get("kind"), "road")).withProperties(
            lineWidth(4f), lineColor(toColor(get("color"))), lineDasharray(new Float[]{2f, 1.35f}), lineCap("round"), lineJoin("round")));
        HashSet<String> classes = new HashSet<>(NativeOutdoorRoads.ROADS);
        for (String road : NativeOutdoorRoads.ROADS) classes.add(road + "_link");
        classes.addAll(NativeOutdoorRoads.WALKS);
        if (style.getSource("openmaptiles") instanceof VectorSource) {
            LineLayer guides = new LineLayer(GUIDES, "openmaptiles").withSourceLayer("transportation")
                .withFilter(in(coalesce(get("class"), get("highway"), literal("")), literal(classes.toArray())))
                .withProperties(lineColor("#6b9efa"), lineWidth(2f), lineOpacity(.64f), visibility(editing ? "visible" : "none"));
            guides.setMinZoom(14);
            style.addLayer(guides);
        }
        style.addLayer(new LineLayer(DRAFT_LAYER, DRAFT_SOURCE).withProperties(
            lineColor("#347bdd"), lineWidth(6f), lineCap("round"), lineJoin("round")));
        style.addLayer(new LineLayer(WIND, WIND).withFilter(eq(get("motion"), false)).withProperties(lineColor(toColor(get("color"))),
            lineWidth(2.4f), lineOpacity(.8f), lineJoin("round"), lineCap("round")));
        style.addLayer(new LineLayer(WIND_MOTION, WIND).withFilter(eq(get("motion"), true)).withProperties(
            lineColor(toColor(get("color"))), lineWidth(3.5f), lineOpacity(.95f), lineCap("butt"),
            lineDasharray(NativeOutdoorWindMotion.pattern(0)), visibility("none")));
        skateVisible = null;
        lastSkate = draftJson = windJson = "";
        fieldSignature = roadSignature = "";
        renderSkate();
        renderDraft();
        idle();
    }

    void detach() {
        stopMotion();
        style = null;
        skateSource = draftSource = windSource = null;
        cancelWindField();
        skateGeneration++;
        if (roadTask != null) roadTask.cancel(true);
        cancelRemember();
    }

    void resume() {
        if (closed) return;
        resumed = true;
        moving = false;
        readSettings();
        if (!skateInstalled) clearDraft();
        renderSkate();
        idle();
    }

    void pause() {
        resumed = false;
        stopMotion();
        main.removeCallbacks(renew);
        if (weatherCall != null) weatherCall.cancel();
        weatherCall = null;
        requested = null;
        cancelWindField();
        if (roadTask != null) roadTask.cancel(true);
        cancelRemember();
        skateGeneration++;
    }

    void close() {
        if (closed) return;
        pause();
        closed = true;
        if (dialog != null) dialog.dismiss();
        main.removeCallbacksAndMessages(null);
        map.removeOnCameraMoveStartedListener(motionStart);
        map.removeOnCameraIdleListener(motionIdle);
        graphics.unregisterOnSharedPreferenceChangeListener(graphicsChanged);
        worker.shutdownNow();
        network.shutdownNow();
        detach();
    }

    void idle() {
        if (!resumed || closed || style == null) return;
        updateSkateVisibility();
        if (editing && draft != null) rememberRoads(false);
        updateWeather();
        syncMotion();
    }

    private JSONArray segments(String raw) throws JSONException {
        return raw == null ? new JSONArray() : new JSONObject(raw).getJSONArray("segments");
    }

    private static String collection(JSONArray array) throws JSONException {
        return new JSONObject().put("type", "FeatureCollection").put("features", array).toString();
    }

    private static JSONObject line(JSONArray points, JSONObject properties) throws JSONException {
        // The stored format uses canonical longitudes. Split wrapped segments for MapLibre.
        JSONArray parts = new JSONArray(), current = new JSONArray();
        current.put(points.getJSONArray(0));
        for (int i = 1; i < points.length(); i++) {
            JSONArray a = points.getJSONArray(i - 1), b = points.getJSONArray(i);
            double x = a.getDouble(0), y = b.getDouble(0), delta = y - x;
            if (Math.abs(delta) > 180 && Math.abs(delta) < 360) {
                double edge = delta < 0 ? 180 : -180;
                double near = delta < 0 ? y + 360 : y - 360;
                double fraction = (edge - x) / (near - x);
                double lat = a.getDouble(1) + (b.getDouble(1) - a.getDouble(1)) * fraction;
                current.put(new JSONArray().put(edge).put(lat));
                if (current.length() >= 2) parts.put(current);
                current = new JSONArray().put(new JSONArray().put(-edge).put(lat));
            }
            current.put(b);
        }
        if (current.length() >= 2) parts.put(current);
        return new JSONObject().put("type", "Feature").put("geometry", new JSONObject()
            .put("type", "MultiLineString").put("coordinates", parts)).put("properties", properties);
    }

    private void renderSkate() {
        if (skateSource == null) return;
        updateSkateVisibility();
        try {
            JSONArray features = new JSONArray();
            if (skateEnabled) {
                JSONArray list = segments(storage.read(ExtensionStateStore.SKATE_KEY));
                for (int i = 0; i < list.length(); i++) {
                    JSONObject segment = list.getJSONObject(i);
                    features.put(line(segment.getJSONArray("points"), new JSONObject()
                        .put("skateId", segment.getString("id")).put("kind", segment.getString("kind"))
                        .put("color", COLORS[quality(segment.optString("quality"))])));
                }
            }
            String next = collection(features);
            if (!next.equals(lastSkate)) { skateSource.setGeoJson(next); lastSkate = next; }
        } catch (JSONException ignored) { }
    }

    private static int quality(String key) {
        for (int i = 0; i < QUALITY.length; i++) if (QUALITY[i].equals(key)) return i;
        return 0;
    }

    void skate() { skate(null); }
    void skate(Runnable back) {
        if (!resumed || closed || !skateInstalled) return;
        try {
            JSONArray list = segments(storage.read(ExtensionStateStore.SKATE_KEY));
            List<String> choices = new ArrayList<>();
            choices.add("Отметить участок");
            choices.add(skateEnabled ? "Скрыть покрытие" : "Показать покрытие");
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.getJSONObject(i);
                choices.add(QUALITY_LABELS[quality(item.optString("quality"))] + " · "
                    + ("road".equals(item.optString("kind")) ? "Дорога" : "Тротуар")
                    + (item.optString("note").isEmpty() ? "" : "\n" + item.optString("note")));
            }
            show(new SlintAlert.Builder(activity, dark).setTitle("Покрытие для скейта")
                .setItems(choices.toArray(new String[0]), (d, which) -> {
                    if (which == 0) startDraft(null);
                    else if (which == 1) skateEnabled(!skateEnabled);
                    else saved(list.optJSONObject(which - 2),()->skate(back));
                }).setNegativeButton("Закрыть", null),back);
        } catch (JSONException ignored) { toast("Не удалось прочитать участки"); }
    }

    private void saved(JSONObject item) { saved(item,null); }
    private void saved(JSONObject item,Runnable back) {
        if (item == null) return;
        show(new SlintAlert.Builder(activity, dark).setTitle(QUALITY_LABELS[quality(item.optString("quality"))])
            .setItems(new String[]{"На карте", "Изменить оценку", "Изменить границы", "Удалить"}, (d, which) -> {
                switch (which) {
                    case 0 -> {
                        skateEnabled = true; saveSettings("skate", true); renderSkate(); fit(item.optJSONArray("points"));
                    }
                    case 1 -> editReview(item, item.optJSONArray("points"), item.optString("kind"),()->saved(item,back));
                    case 2 -> { fit(item.optJSONArray("points")); startDraft(item); }
                    case 3 -> show(new SlintAlert.Builder(activity, dark).setTitle("Удалить отметку?")
                        .setPositiveButton("Удалить", (confirm, action) -> {if(persist(item,null)&&back!=null)back.run();})
                        .setNegativeButton("Отмена", null),()->saved(item,back));
                }
            }).setNegativeButton("Закрыть", null),back);
    }

    private void fit(JSONArray points) {
        if (points == null || points.length() < 2) return;
        try {
            LatLngBounds.Builder bounds = new LatLngBounds.Builder();
            for (int i = 0; i < points.length(); i++) {
                JSONArray point = points.getJSONArray(i);
                bounds.include(new LatLng(point.getDouble(1), point.getDouble(0)));
            }
            map.easeCamera(CameraUpdateFactory.newLatLngBounds(bounds.build(), dp(64)), 380);
        } catch (Exception ignored) { }
    }

    private void startDraft(JSONObject item) {
        clearDraft();
        editing = true;
        skateControls();
        original = item;
        renderDraft();
        if (map.getCameraPosition().zoom < 14) map.easeCamera(CameraUpdateFactory.zoomTo(15.5), 300);
        toast("Коснитесь дороги или тротуара. Второе касание задаёт конец участка.");
    }

    private void clearDraft() {
        editing = false;
        skateControls();
        skateGeneration++;
        if (roadTask != null) roadTask.cancel(true);
        roadTask = null;
        cancelRemember();
        draft = null;
        original = null;
        remembered.clear();
        rememberedPoints = 0;
        roadSignature = "";
        renderDraft();
    }

    private void renderDraft() {
        if (draftSource == null || style == null) return;
        LineLayer guides = style.getLayerAs(GUIDES);
        if (guides != null) guides.setProperties(visibility(editing ? "visible" : "none"));
        try {
            JSONArray features = new JSONArray();
            if (editing && draft != null) features.put(line(points(draft.points()), new JSONObject()));
            String value = collection(features);
            if (!value.equals(draftJson)) { draftSource.setGeoJson(value); draftJson = value; }
        } catch (JSONException ignored) { }
    }

    private List<Feature> vectorFeatures(String layer) {
        if (style == null) return Collections.emptyList();
        if (!(style.getSource("openmaptiles") instanceof VectorSource vector)) return Collections.emptyList();
        return vector.querySourceFeatures(new String[]{layer}, null);
    }

    private static String property(Feature feature, String key) {
        if (!feature.hasProperty(key)) return "";
        try { return feature.getProperty(key).getAsString(); } catch (RuntimeException ignored) { return ""; }
    }

    private static List<NativeOutdoorRoads.Part> roadParts(List<Feature> features, NativeOutdoorRoads.Tags matching) {
        List<NativeOutdoorRoads.Part> parts = new ArrayList<>();
        int total = 0;
        for (Feature feature : features) {
            if (Thread.currentThread().isInterrupted()) break;
            String type = property(feature, "class"), subtype = property(feature, "subclass");
            if (type.isEmpty()) type = property(feature, "highway");
            if (subtype.isEmpty()) subtype = property(feature, "highway");
            String name = property(feature, "name");
            if (name.isEmpty()) name = property(feature, "ref");
            String grade = property(feature, "brunnel") + ":" + property(feature, "layer");
            NativeOutdoorRoads.Tags tags = NativeOutdoorRoads.describe(type, subtype, grade, name);
            if (tags == null || matching != null && !matching.compatible(tags)) continue;
            Geometry g = feature.geometry();
            List<List<Point>> lines;
            if (g instanceof LineString l) lines = Collections.singletonList(l.coordinates());
            else if (g instanceof MultiLineString m) lines = m.coordinates();
            else continue;
            for (List<Point> list : lines) {
                if (list.size() < 2) continue;
                if (total + list.size() > 100_000) return parts;
                total += list.size();
                List<NativeOutdoorRoads.Point> points = new ArrayList<>(list.size());
                for (Point point : list) {
                    if (!Double.isFinite(point.longitude()) || !Double.isFinite(point.latitude())
                            || Math.abs(point.latitude()) > 85) break;
                    points.add(new NativeOutdoorRoads.Point(point.longitude(), point.latitude()));
                }
                if (points.size() == list.size()) parts.add(new NativeOutdoorRoads.Part(tags, points));
            }
        }
        return parts;
    }

    private String cameraSignature() {
        var camera = map.getCameraPosition();
        LatLng p = camera.target;
        return p == null ? "" : String.format(Locale.US, "%.5f/%.5f/%.2f/%.0f/%.0f",
            p.getLongitude(), p.getLatitude(), camera.zoom, camera.tilt, camera.bearing);
    }

    private void cancelRemember() {
        if (rememberTask != null) rememberTask.cancel(true);
        rememberTask = null;
        roadSignature = "";
    }

    private void rememberRoads(boolean force) {
        if (style == null || draft == null || map.getCameraPosition().zoom < 14) return;
        String signature = cameraSignature();
        if (!force && signature.equals(roadSignature)) return;
        if (rememberTask != null) rememberTask.cancel(true);
        roadSignature = signature;
        List<Feature> features = vectorFeatures("transportation");
        NativeOutdoorRoads.Tags tags = draft.first().part().tags();
        int generation = skateGeneration;
        rememberTask = worker.submit(() -> {
            List<NativeOutdoorRoads.Part> parts = roadParts(features, tags);
            main.post(() -> {
                if (!closed && editing && generation == skateGeneration) remember(parts);
            });
        });
    }

    private void remember(List<NativeOutdoorRoads.Part> parts) {
        for (NativeOutdoorRoads.Part part : parts) {
            if (rememberedPoints + part.points().size() > 100_000) break;
            if (remembered.putIfAbsent(part, part) == null) rememberedPoints += part.points().size();
        }
    }

    private void pick(LatLng touch) {
        if (map.getCameraPosition().zoom < 14) { toast("Приблизьте карту"); return; }
        if (roadTask != null) roadTask.cancel(true);
        cancelRemember();
        int generation = ++skateGeneration;
        List<Feature> features = vectorFeatures("transportation");
        NativeOutdoorRoads.Selection prior = draft;
        List<NativeOutdoorRoads.Part> retained = new ArrayList<>(remembered.keySet());
        NativeOutdoorRoads.Point point = new NativeOutdoorRoads.Point(touch.getLongitude(), touch.getLatitude());
        toast("Выбираем линию…");
        roadTask = worker.submit(() -> {
            List<NativeOutdoorRoads.Part> parts = roadParts(features, null);
            retained.addAll(parts);
            NativeOutdoorRoads.Selection result = prior == null ? NativeOutdoorRoads.preview(point, retained)
                : NativeOutdoorRoads.refine(prior, point, retained);
            main.post(() -> {
                if (closed || !resumed || !editing || generation != skateGeneration) return;
                if (result == null || result.points().size() < 2 || result.points().size() > 128) {
                    toast(prior == null ? "Линия не найдена" : "Не удалось соединить точки по одной линии до 10 км");
                    return;
                }
                draft = result;
                List<NativeOutdoorRoads.Part> matching = new ArrayList<>();
                for (NativeOutdoorRoads.Part part : retained) if (result.first().part().tags().compatible(part.tags())) matching.add(part);
                remember(matching);
                renderDraft();
                show(new SlintAlert.Builder(activity, dark).setTitle("Участок · " + Math.round(NativeOutdoorRoads.length(result.points())) + " м")
                    .setMessage("Можно продолжить выделение вдоль этой линии.")
                    .setPositiveButton("Далее", (d, which) -> reviewDraft())
                    .setNegativeButton("Уточнить границы", null)
                    .setNeutralButton("Сбросить", (d, which) -> startDraft(original)));
            });
        });
    }

    private void reviewDraft() {
        if (draft == null) return;
        try {
            editReview(original, points(draft.points()), draft.first().part().tags().kind());
        } catch (JSONException invalid) { toast("Уточните границы участка"); }
    }

    private static JSONArray points(List<NativeOutdoorRoads.Point> points) throws JSONException {
        JSONArray list = new JSONArray();
        long lon = Long.MIN_VALUE, lat = Long.MIN_VALUE;
        for (NativeOutdoorRoads.Point point : points) {
            long x = Math.round(point.lon() * 1e6), y = Math.round(point.lat() * 1e6);
            if (x == lon && y == lat) continue;
            list.put(new JSONArray().put(x / 1e6).put(y / 1e6));
            lon = x;
            lat = y;
        }
        if (list.length() < 2) throw new JSONException("Участок слишком короткий");
        return list;
    }

    private void editReview(JSONObject old, JSONArray points, String kind) {editReview(old,points,kind,null);}
    private void editReview(JSONObject old, JSONArray points, String kind,Runnable back) {
        if (points == null) return;
        final int[] selected = {old == null ? 0 : quality(old.optString("quality"))};
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), dp(8));
        CheckBox[] ratings = new CheckBox[QUALITY.length];
        for (int i = 0; i < ratings.length; i++) {
            final int index = i;
            CheckBox item = SlintRender.toggle(activity);
            item.setText(QUALITY_LABELS[index]);
            item.setChecked(index == selected[0]);
            item.setOnClickListener(view -> {
                selected[0] = index;
                for (int j = 0; j < ratings.length; j++) ratings[j].setChecked(index == j);
            });
            ratings[index] = item;
            form.addView(item);
        }
        EditText note = SlintRender.edit(activity);
        note.setHint("Заметка");
        note.setFilters(new InputFilter[]{new InputFilter.LengthFilter(180)});
        if (old != null) note.setText(old.optString("note"));
        form.addView(note);
        SlintAlert owner=show(new SlintAlert.Builder(activity,dark).setTitle("Оценка покрытия").setView(form)
            .setPositiveButton("Сохранить",null).setNegativeButton("Отмена",null),back);
        if(owner==null)return;
        Button save=owner.getButton(DialogInterface.BUTTON_POSITIVE);
        if(save==null)return;
        save.setOnClickListener(v->{
            if(!currentDialog(owner))return;
            try {
                JSONObject segment=new JSONObject().put("id",old==null?UUID.randomUUID().toString():old.getString("id"))
                    .put("kind",kind).put("quality",QUALITY[selected[0]]).put("points",points)
                    .put("note",note.getText().toString()).put("updatedAt",System.currentTimeMillis());
                if(persist(old,segment)){
                    clearDraft();skateEnabled=true;saveSettings("skate",true);renderSkate();
                    finishDialog(owner);
                }
            }catch(JSONException invalid){toast("Не удалось сохранить участок");}
        });
    }

    private boolean persist(JSONObject old, JSONObject replacement) {
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                String snapshot = storage.read(ExtensionStateStore.SKATE_KEY);
                JSONArray list = segments(snapshot), next = new JSONArray();
                boolean found = old == null;
                for (int i = 0; i < list.length(); i++) {
                    JSONObject item = list.getJSONObject(i);
                    if (old != null && item.optString("id").equals(old.optString("id"))) {
                        found = item.toString().equals(old.toString());
                        continue;
                    }
                    next.put(item);
                }
                if (!found) { toast("Участок изменился в другом окне"); return false; }
                if (replacement != null) next.put(replacement);
                String value = new JSONObject().put("version", 1).put("segments", next).toString();
                int result = storage.compareAndSet(ExtensionStateStore.SKATE_KEY, snapshot, value);
                if (result == 1) { renderSkate(); toast("Сохранено"); return true; }
                if (result < 0) break;
            }
        } catch (JSONException ignored) { }
        toast("Не удалось сохранить отметку");
        return false;
    }

    void wind() { wind(null); }
    void wind(Runnable back) {
        if (!windInstalled || !resumed || closed) return;
        List<String> choices = new ArrayList<>();
        choices.add(windEnabled ? "Скрыть ветер" : "Показать прогноз");
        choices.add("Прогноз по часам");
        choices.add("Вручную");
        if (windEnabled) choices.add("Сравнить места на карте");
        show(new SlintAlert.Builder(activity, dark).setTitle("Ветер")
            .setItems(choices.toArray(new String[0]), (d, which) -> {
                switch (which) {
                    case 0 -> {
                        if (!windEnabled) manual = false;
                        windEnabled(!windEnabled);
                        windInspect = windEnabled;
                    }
                    case 1 -> { windEnabled = true; manual = false; selectedHour = null; saveSettings("wind", true); idle(); hours(()->wind(back)); }
                    case 2 -> manualDialog(()->wind(back));
                    case 3 -> { windInspect = true; toast("Коснитесь места на карте"); }
                }
            }).setNegativeButton("Закрыть", null),back);
    }

    private void manualDialog(Runnable back) {
        LinearLayout form = new LinearLayout(activity);
        form.setPadding(dp(20), dp(6), dp(20), dp(6));
        form.setOrientation(LinearLayout.VERTICAL);
        EditText direction = number(form, "Откуда, °", from);
        EditText velocity = number(form, "Скорость, м/с", speed);
        SlintAlert owner=show(new SlintAlert.Builder(activity,dark).setTitle("Ручной ветер").setView(form)
            .setPositiveButton("Показать",null).setNegativeButton("Отмена",null),back);
        if(owner==null)return;
        Button apply=owner.getButton(DialogInterface.BUTTON_POSITIVE);
        if(apply==null)return;
        apply.setOnClickListener(v->{
            if(!currentDialog(owner))return;
            double directionValue,velocityValue;
            try{
                directionValue=Double.parseDouble(direction.getText().toString().replace(',','.'));
                if(!Double.isFinite(directionValue)||directionValue<0||directionValue>360)throw new NumberFormatException();
            }catch(NumberFormatException invalid){
                direction.setError("Направление от 0 до 360°");direction.requestFocus();return;
            }
            try{
                velocityValue=Double.parseDouble(velocity.getText().toString().replace(',','.'));
                if(!Double.isFinite(velocityValue)||velocityValue<0||velocityValue>140)throw new NumberFormatException();
            }catch(NumberFormatException invalid){
                velocity.setError("Скорость от 0 до 140 м/с");velocity.requestFocus();return;
            }
            from=directionValue;speed=velocityValue;manual=windEnabled=windInspect=true;selectedHour=null;
            saveSettings("wind",true);idle();
            finishDialog(owner);
        });
    }

    private EditText number(LinearLayout parent, String hint, double value) {
        TextView label = SlintRender.text(activity);
        label.setText(hint);
        parent.addView(label);
        EditText input = SlintRender.edit(activity);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setText(String.valueOf(value));
        parent.addView(input);
        return input;
    }

    private static long now() { return System.currentTimeMillis() / 1000; }

    private void hours() { hours(null); }
    private void hours(Runnable back) {
        if (forecast == null || NativeOutdoorWeather.at(forecast, now()) == null) {
            String message=windVisible()?"Загружаем прогноз. Повторите после загрузки.":"Приблизьте карту, чтобы загрузить прогноз.";
            show(new SlintAlert.Builder(activity,dark).setTitle("Прогноз Open-Meteo").setMessage(message)
                .setPositiveButton("Повторить",(d,w)->{idle();hours(back);})
                .setNegativeButton("Закрыть",null),back);
            return;
        }
        List<JSONObject> rows = new ArrayList<>();
        List<String> names = new ArrayList<>();
        JSONObject current = NativeOutdoorWeather.at(forecast, now());
        rows.add(current); names.add("Сейчас · " + windLabel(current));
        JSONArray hourly = forecast.optJSONArray("hourly");
        if (hourly != null) for (int i = 0; i < hourly.length(); i++) {
            JSONObject row = hourly.optJSONObject(i);
            if (row != null && row.optLong("time") > now()) {
                rows.add(row);
                names.add(clock(forecast, row.optLong("time")) + " · " + windLabel(row));
            }
        }
        show(new SlintAlert.Builder(activity, dark).setTitle("Прогноз Open-Meteo")
            .setItems(names.toArray(new String[0]), (d, which) -> {
                selectedHour = which == 0 ? null : rows.get(which);
                windInspect = true;
                idle();
                toast(windLabel(rows.get(which)));
            }).setNegativeButton("Закрыть", null),back);
    }

    private static String clock(JSONObject entry, long time) {
        ZoneId zone;
        try { zone = ZoneId.of(entry.optString("timezone")); }
        catch (RuntimeException invalid) { zone = ZoneOffset.ofTotalSeconds(entry.optInt("offset", 0)); }
        return DateTimeFormatter.ofPattern("HH:mm", new Locale("ru")).withZone(zone).format(Instant.ofEpochSecond(time));
    }

    private static String windLabel(JSONObject row) {
        return String.format(new Locale("ru"), "%.1f м/с · от %.0f°", row.optDouble("speed"), row.optDouble("from"));
    }

    private void updateWeather() {
        main.removeCallbacks(renew);
        if (!windVisible() || style == null) {
            cancelWeather(); clearField(); return;
        }
        main.postDelayed(renew, 60_000);
        if (manual) {
            cancelWeather();
            drawWind(new NativeOutdoorWindField.Reading(speed, from, Double.NaN));
            return;
        }
        LatLng target = map.getCameraPosition().target;
        if (target == null || map.getCameraPosition().zoom < 8) { cancelWeather(); clearField(); return; }
        NativeOutdoorWeather.Area area = NativeOutdoorWeather.region(target.getLongitude(), target.getLatitude());
        if (area == null) { clearField(); return; }
        JSONObject cached = NativeOutdoorWeather.find(storage.read(ExtensionStateStore.WIND_FORECAST_KEY), area, now());
        if (cached != null) {
            if (forecast == null || forecast.optLong("saved") != cached.optLong("saved")) selectedHour = null;
            forecast = cached;
        } else { forecast = null; selectedHour = null; }
        JSONObject row = selectedHour != null ? selectedHour : NativeOutdoorWeather.at(forecast, now());
        if (row != null) drawWind(new NativeOutdoorWindField.Reading(row.optDouble("speed"), row.optDouble("from"), row.optDouble("gust", Double.NaN)));
        else clearField();
        if (cached != null && now() - cached.optLong("saved") < 900) return;
        if (requested != null && NativeOutdoorWeather.near(requested, area) && weatherCall != null) return;
        if (requested != null && NativeOutdoorWeather.near(requested, area) && now() < retryAfter) return;
        cancelWeather();
        requested = area;
        Call call = WEATHER.newCall(new Request.Builder().url(NativeOutdoorWeather.url(area)).build());
        weatherCall = call;
        network.execute(() -> {
            try (Response response = call.execute()) {
                if (!response.isSuccessful() || response.body() == null) throw new IOException("Open-Meteo");
                if (response.body().contentLength() > 131072) throw new IOException("Ответ слишком большой");
                try (java.io.InputStream input = response.body().byteStream()) {
                    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                    byte[] block = new byte[4096];
                    for (int count; (count = input.read(block)) >= 0;) {
                        if (bytes.size() + count > 131072) throw new IOException("Ответ слишком большой");
                        bytes.write(block, 0, count);
                    }
                    JSONObject entry = NativeOutdoorWeather.parse(new JSONObject(bytes.toString("UTF-8")), area, now());
                    String raw = storage.read(ExtensionStateStore.WIND_FORECAST_KEY);
                    storage.compareAndSet(ExtensionStateStore.WIND_FORECAST_KEY, raw, NativeOutdoorWeather.append(raw, entry, now()));
                }
                main.post(() -> {
                    if (closed || weatherCall != call) return;
                    weatherCall = null;
                    retryAfter = now() + 60;
                    idle();
                });
            } catch (IOException | JSONException error) {
                main.post(() -> {
                    if (closed || weatherCall != call) return;
                    weatherCall = null;
                    retryAfter = now() + 60;
                    if (forecast == null && windInspect) toast("Нет ответа от Open-Meteo");
                });
            }
        });
    }

    private void cancelWeather() {
        if (weatherCall != null) weatherCall.cancel();
        weatherCall = null;
        requested = null;
    }

    private void cancelWindField() {
        windGeneration++;
        if (fieldTask != null) fieldTask.cancel(true);
        fieldTask = null;
        fieldSignature = "";
    }

    private void clearField() {
        stopMotion();
        cancelWindField();
        reading = null;
        field = null;
        if (windSource != null && !EMPTY.equals(windJson)) { windSource.setGeoJson(EMPTY); windJson = EMPTY; }
    }

    private void drawWind(NativeOutdoorWindField.Reading value) {
        if (windSource == null || map.getCameraPosition().zoom < 8) { clearField(); return; }
        reading = value;
        boolean economy = graphics.getBoolean("economy", false) || power != null && power.isPowerSaveMode();
        String signature = cameraSignature() + "/" + value.speed() + "/" + value.from() + "/" + economy;
        if (signature.equals(fieldSignature)) return;
        cancelWindField();
        fieldSignature = signature;
        LatLngBounds b = map.getProjection().getVisibleRegion().latLngBounds;
        LatLng center = map.getCameraPosition().target;
        double spacing = map.getProjection().getMetersPerPixelAtLatitude(center.getLatitude()) * dp(62);
        NativeOutdoorWindField.View view = new NativeOutdoorWindField.View(b.getLonWest(), b.getLatSouth(),
            b.getLonEast(), b.getLatNorth(), spacing, center.getLongitude(), center.getLatitude(),
            economy);
        List<Feature> features = map.getProjection().getMetersPerPixelAtLatitude(center.getLatitude()) * dp(100) <= 150 ? vectorFeatures("building") : Collections.emptyList();
        int generation = windGeneration;
        fieldTask = worker.submit(() -> {
            try {
                NativeOutdoorWindField.Result result = windField.build(view, value, NativeOutdoorWindField.buildings(features));
                main.post(() -> {
                    if (closed || !resumed || generation != windGeneration || windSource == null) return;
                    field = result;
                    if (!result.geoJson().equals(windJson)) { windJson = result.geoJson(); windSource.setGeoJson(windJson); }
                    syncMotion();
                });
            } catch (JSONException | InterruptedException ignored) { }
        });
    }

    private boolean canAnimate() {
        return resumed && !closed && !moving && style != null && windSource != null
            && windVisible() && reading != null && field != null && field.particles() > 0
            && !graphics.getBoolean("economy", false) && ValueAnimator.areAnimatorsEnabled()
            && (power == null || !power.isPowerSaveMode());
    }

    private void syncMotion() {
        if (!canAnimate()) {
            stopMotion();
            return;
        }
        if (motionRunning) return;
        LineLayer motion = style.getLayerAs(WIND_MOTION);
        if (motion == null) return;
        motionRunning = true;
        motionFrame = -1;
        motionStarted = SystemClock.uptimeMillis();
        motion.setProperties(visibility("visible"));
        LineLayer arrows = style.getLayerAs(WIND);
        if (arrows != null) arrows.setProperties(lineOpacity(.36f));
        animationTick();
    }

    private void animationTick() {
        if (!motionRunning || !canAnimate()) { stopMotion(); return; }
        LineLayer motion = style.getLayerAs(WIND_MOTION);
        if (motion == null) { stopMotion(); return; }
        int frame = NativeOutdoorWindMotion.index(SystemClock.uptimeMillis() - motionStarted, reading.speed());
        if (frame != motionFrame) {
            motion.setProperties(lineDasharray(NativeOutdoorWindMotion.pattern(frame)));
            motionFrame = frame;
        }
        main.postDelayed(animate, NativeOutdoorWindMotion.TICK_MS);
    }

    private void stopMotion() {
        main.removeCallbacks(animate);
        if (!motionRunning) return;
        motionRunning = false;
        motionFrame = -1;
        if (style == null) return;
        LineLayer motion = style.getLayerAs(WIND_MOTION), arrows = style.getLayerAs(WIND);
        if (motion != null) motion.setProperties(visibility("none"));
        if (arrows != null) arrows.setProperties(lineOpacity(.8f));
    }

    private void windInfo(LatLng point) {
        if (reading == null) { toast("Нет прогноза для этой области"); return; }
        String message = String.format(new Locale("ru"), "Скорость на высоте 10 м — %.1f м/с\nНаправление от %.0f°",
            reading.speed(), reading.from());
        if (Double.isFinite(reading.gust())) message += String.format(new Locale("ru"), "\nПорывы до %.1f м/с", reading.gust());
        if (field != null && field.local()) {
            NativeOutdoorWindSolver.Sample sample = field.model().sample(point.getLongitude(), point.getLatitude());
            if (sample != null && sample.blocked()) message += "\nВнутри здания";
            else if (sample != null) {
                double ratio = sample.ratio();
                double nearGround = reading.speed() * Math.log1p(1.75 / .5) / Math.log1p(10 / .5) * ratio;
                double bearing = (Math.toDegrees(Math.atan2(sample.east(), -sample.south())) + 360) % 360;
                message += String.format(new Locale("ru"), "\nНа высоте 1,75 м ≈ %.1f м/с · поток к %.0f°\n%.0f%% от открытого места", nearGround, bearing, ratio * 100);
            }
        }
        message += "\n" + (manual ? "Ручные данные" : "Open-Meteo · CC BY 4.0")
            + "\nМодель учитывает застройку в восьми слоях. Оценка приближённая, направление показано по потоку.";
        show(new SlintAlert.Builder(activity, dark).setTitle("Ветер").setMessage(message)
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Прогноз по часам", (d, which) -> hours())
            .setNegativeButton("Настройки", (d, which) -> wind()));
    }

    boolean tap(LatLng point) {
        if (!resumed || closed) return false;
        if (editing) { pick(point); return true; }
        if (Boolean.TRUE.equals(skateVisible) && style != null) {
            List<Feature> hit = map.queryRenderedFeatures(map.getProjection().toScreenLocation(point), SKATE_WALK, SKATE_ROAD);
            if (!hit.isEmpty()) {
                String id = property(hit.get(0), "skateId");
                try {
                    JSONArray list = segments(storage.read(ExtensionStateStore.SKATE_KEY));
                    for (int i = 0; i < list.length(); i++) if (id.equals(list.getJSONObject(i).optString("id"))) {
                        saved(list.getJSONObject(i)); return true;
                    }
                } catch (JSONException ignored) { }
            }
        }
        if (windVisible() && windInspect) { windInfo(point); return true; }
        return false;
    }

    boolean back() {
        if (editing) { clearDraft(); return true; }
        if (windInspect) { windInspect = false; selectedHour = null; idle(); return true; }
        return false;
    }

    private int dp(float n) { return Math.round(n * activity.getResources().getDisplayMetrics().density); }
    private SlintAlert show(SlintAlert.Builder builder) {return show(builder,null);}
    private SlintAlert show(SlintAlert.Builder builder,Runnable back) {
        if (closed || !resumed || activity.isFinishing() || activity.isDestroyed()) return null;
        if(dialog!=null)dialog.dismiss();
        if(back!=null) builder.setNegativeButton("Назад",(d,w)->returnFrom(d,back))
            .setOnCancelListener(d->returnFrom(d,back));
        SlintAlert next=builder.create();
        dialog=next;
        next.setOnDismissListener(d->{if(dialog==next)dialog=null;});
        next.show();
        return next;
    }
    private boolean currentDialog(SlintAlert owner) {
        return dialog==owner&&owner.isShowing()&&!closed&&resumed&&!activity.isFinishing()&&!activity.isDestroyed();
    }
    private void finishDialog(SlintAlert owner) {
        if(dialog!=owner)return;
        dialog=null;
        SlintMotion.replace(owner);
    }
    private void returnFrom(DialogInterface expected,Runnable back) {
        if(dialog!=expected)return;
        SlintAlert current=dialog;
        dialog=null;
        SlintMotion.replace(current);
        if(!closed&&resumed&&!activity.isFinishing()&&!activity.isDestroyed())back.run();
    }
    private void toast(String text) { Toast.makeText(activity, text, Toast.LENGTH_LONG).show(); }
}
