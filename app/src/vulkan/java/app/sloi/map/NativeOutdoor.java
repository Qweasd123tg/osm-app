package app.sloi.map;

import android.graphics.Color;
import android.graphics.PointF;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.widget.EditText;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapView;
import org.maplibre.android.maps.Style;
import org.maplibre.android.tile.TileOperation;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.android.style.sources.VectorSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.Geometry;
import org.maplibre.geojson.LineString;
import org.maplibre.geojson.MultiLineString;
import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.maplibre.android.style.expressions.Expression.*;
import static org.maplibre.android.style.layers.PropertyFactory.*;

/** Built-in native implementations of the two separately enabled outdoor extensions. */
final class NativeOutdoor {
    private static final String EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}";
    private static final String SKATE_SOURCE = "native-skate", SKATE_ROAD = "native-skate-road",
        SKATE_WALK = "native-skate-walk", DRAFT_SOURCE = "native-skate-draft",
        DRAFT_LAYER = "native-skate-selection", GUIDES = "native-skate-guides";
    private static final String[] QUALITY = {"smooth", "rough", "bad"};
    private static final String[] QUALITY_LABELS = {"Ровное", "Шероховатое", "Плохое"};
    private static final String[] COLORS = {"#208b61", "#c66c13", "#d84963"};
    private final NativeMapActivity activity;
    private final MapLibreMap map;
    private final InstalledExtensions installed;
    private final ExtensionStateStore storage;
    private final NativeWindLayer windLayer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable roadsReady = this::refreshRoads;
    private final MapView.OnTileActionListener onTile = (op, x, y, z, wrap, zoom, source) -> {
        if (op == TileOperation.EndParse && "openmaptiles".equals(source)) {
            main.removeCallbacks(roadsReady);
            main.postDelayed(roadsReady,170);
        }
    };
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Style style;
    private boolean dark;
    private GeoJsonSource skateSource, draftSource;
    private boolean resumed, closed, skateEnabled, editing;
    private boolean skateInstalled, windInstalled, cataloguePending, skateOverview;
    private int skateDistance;
    private Boolean skateVisible;
    private SlintAlert dialog;
    private Future<?> roadTask, rememberTask;
    private final NativeSkateDraft history = new NativeSkateDraft();
    private final NativeSkateStore skateStore;
    private final NativeSkatePanel panel;
    private final NativeModuleState modules;
    private final Runnable layersChanged, packagesChanged, prepareEditor;
    private final Consumer<Runnable> chooseDistance;
    private NativeSheet skatePage;
    private LatLng queuedTap;
    private String pickError;
    private int reviewQuality = -1;
    private String reviewNote = "";
    private String roadSignature = "", lastSkate = "", draftJson = "";
    private JSONObject original;
    private final Map<NativeOutdoorRoads.Part, NativeOutdoorRoads.Part> remembered = new LinkedHashMap<>();
    private int rememberedPoints;

    NativeOutdoor(NativeMapActivity activity, MapLibreMap map, ExtensionStateStore storage,
                  NativeWindLayer windLayer, Runnable layersChanged, Runnable packagesChanged,
                  Runnable prepareEditor, Consumer<Runnable> chooseDistance) {
        this.activity = activity;
        this.map = map;
        this.storage = storage;
        this.windLayer = windLayer;
        this.layersChanged = layersChanged;
        this.packagesChanged = packagesChanged;
        this.prepareEditor = prepareEditor;
        this.chooseDistance = chooseDistance;
        modules = new NativeModuleState(activity);
        skateStore = new NativeSkateStore(storage);
        panel = new NativeSkatePanel(activity, this::clearDraft, () -> revise(true),
            () -> revise(false), this::reviewDraft);
        installed = new InstalledExtensions(activity);
        readSettings();
        installed.watch(this::packagesUpdated);
    }

    private void readSettings() {
        try {
            JSONObject packages = new JSONObject(installed.installedJson());
            skateInstalled = packages.has("skate");
            windInstalled = packages.has("wind");
        } catch (JSONException invalid) { return; }
        if (!skateInstalled) {
            if (skatePage != null) skatePage.dismiss();
            if (dialog != null) dialog.dismiss();
            if (editing) clearDraft();
        }
        windLayer.installed(windInstalled);
        boolean windSaved = modules.disableMissing("wind", windInstalled);
        if (!modules.disableMissing("skate", skateInstalled) || !windSaved)
            toast("Не удалось сохранить настройки расширений");
        skateEnabled = skateInstalled && modules.enabled("skate", false);
    }

    private void packagesUpdated() {
        if (closed) return;
        boolean hadWind = windInstalled, hadSkate = skateInstalled;
        readSettings();
        cataloguePending |= hadWind != windInstalled || hadSkate != skateInstalled;
        if (!resumed) return;
        renderSkate();
        skateControls();
        idle();
        if (cataloguePending) {
            cataloguePending = false;
            packagesChanged.run();
        }
    }

    boolean windEnabled() { return windLayer.enabled(); }
    boolean skateEnabled() { return skateEnabled; }
    boolean windAvailable() { return windInstalled; }
    boolean skateAvailable() { return skateInstalled; }
    boolean skateEditing() { return editing; }
    void addSkateMark() {
        if(resumed&&!closed&&skateEnabled)startDraft(null);
    }
    private void skateControls() {
        activity.controls().skateAction(skateEnabled,editing);
    }

    void windEnabled(boolean on) { windLayer.enabled(on); }
    void wind(Runnable back) { windLayer.settings(back); }
    boolean collapseWind() { return windLayer.collapse(); }
    boolean windBack() { return windLayer.back(); }
    void reserveChipSpace(boolean reserved) { windLayer.reserveChipSpace(reserved); }

    boolean skateEnabled(boolean on) {
        boolean next = on && skateInstalled;
        if (skateEnabled == next) return true;
        if (!modules.save("skate", next, null)) {
            toast("Не удалось сохранить настройки покрытия");
            return false;
        }
        skateEnabled = next;
        skateOverview = false;
        if (!next) clearDraft();
        else skateControls();
        renderSkate();
        layersChanged.run();
        return true;
    }

    void distances(int wind, int skate) {
        windLayer.distance(wind);
        if (skateDistance != skate) skateOverview = false;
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

    void manualMove() {
        // A deliberate overview of a long saved path may exceed the user's
        // scale threshold. Restore it at the next ordinary map movement.
        skateOverview = false;
    }

    private void updateSkateVisibility() {
        if (style == null) return;
        boolean visible = skateEnabled && (skateOverview || skateDistance <= 0 || scale() <= skateDistance);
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
        style.addSource(skateSource); style.addSource(draftSource);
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
        style.addLayer(new LineLayer(DRAFT_LAYER, DRAFT_SOURCE).withFilter(has("path")).withProperties(
            lineColor("#347bdd"), lineWidth(6f), lineCap("round"), lineJoin("round")));
        style.addLayer(new CircleLayer(DRAFT_LAYER + "-points", DRAFT_SOURCE)
            .withFilter(has("marker")).withProperties(circleRadius(5.5f),
                circleColor(dark ? "#a8c7fa" : "#104994"),
                circleStrokeColor(dark ? "#1b2943" : "#ffffff"), circleStrokeWidth(2f)));
        windLayer.attach(style, dark);
        if (editing) refreshPanel();
        skateVisible = null;
        lastSkate = draftJson = "";
        roadSignature = "";
        renderSkate();
        renderDraft();
        idle();
    }

    void detach() {
        windLayer.detach();
        style = null;
        skateSource = draftSource = null;
        stopPick();
    }

    void resume() {
        if (closed) return;
        resumed = true;
        packagesUpdated();
        windLayer.resume();
        if (editing) refreshPanel();
    }

    void pause() {
        resumed = false;
        windLayer.pause();
        stopPick();
    }

    void close() {
        if (closed) return;
        pause();
        closed = true;
        installed.unwatch();
        if (editing) activity.mapView().removeOnTileActionListener(onTile);
        panel.hide();
        if (skatePage != null) skatePage.dismiss();
        if (dialog != null) dialog.dismiss();
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        detach();
        windLayer.close();
    }

    void idle() {
        if (!resumed || closed || style == null) return;
        updateSkateVisibility();
        if (editing && history.selection() != null && !history.busy()) rememberRoads(false);
        windLayer.idle();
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

    private static double length(JSONArray points) throws JSONException {
        double length = 0;
        NativeOutdoorRoads.Point previous = null;
        for (int i = 0; i < points.length(); i++) {
            JSONArray p = points.getJSONArray(i);
            var next = new NativeOutdoorRoads.Point(p.getDouble(0), p.getDouble(1));
            if (previous != null) length += NativeOutdoorRoads.distance(previous,next);
            previous = next;
        }
        return length;
    }

    private static String heading(JSONObject item) throws JSONException {
        return NativeSkateDraft.kind(item.getString("kind")) + " · "
            + NativeSkateDraft.distance(length(item.getJSONArray("points")));
    }

    private static String details(JSONObject item) {
        String note = item.optString("note").trim();
        return QUALITY_LABELS[quality(item.optString("quality"))] + (note.isEmpty() ? "" : " · " + note);
    }

    void skate(Runnable back) {
        if (!resumed || closed || !skateInstalled) return;
        try {
            JSONArray list = segments(storage.read(ExtensionStateStore.SKATE_KEY));
            List<JSONObject> sorted = new ArrayList<>(list.length());
            for (int i = 0; i < list.length(); i++) sorted.add(list.getJSONObject(i));
            sorted.sort((a,b) -> Long.compare(b.optLong("updatedAt"),a.optLong("updatedAt")));
            NativeSheet sheet = new NativeSheet(activity,"Покрытие для скейта",back);
            skatePage = sheet;
            sheet.onDismiss(() -> { if (skatePage == sheet) skatePage = null; });
            sheet.setting("Показывать на карте", skateEnabled, visible -> {
                if (!skateEnabled(visible)) { sheet.dismiss(); skate(back); }
            });
            sheet.action("Отметить участок", "SKATE", () -> {
                sheet.dismiss();
                startDraft(null);
            });
            sheet.note("Сплошная линия обозначает тротуар, пунктирная — проезжую часть.");
            sheet.valueLink("Скрывать при отдалении", NativeFeatures.label(skateDistance), true, true,
                () -> chooseDistance.accept(() -> skate(back)));
            Runnable reopen = () -> skate(back);
            sheet.section("Мои участки · " + sorted.size());
            if (sorted.isEmpty()) sheet.note("Здесь появятся ваши оценки и заметки. Они хранятся на устройстве.");
            for (int i = 0; i < Math.min(5,sorted.size()); i++) {
                JSONObject item = sorted.get(i);
                int tint = Color.parseColor(COLORS[quality(item.optString("quality"))]);
                sheet.tintedItem(heading(item),details(item),"road".equals(item.optString("kind")) ? "ROUTE" : "WALK",
                    tint, () -> saved(item,reopen));
            }
            if (sorted.size() > 5) sheet.item("Все участки","Поиск по заметкам и покрытию",
                () -> allMarks(sorted,reopen));
            sheet.show();
        } catch (JSONException ignored) { toast("Не удалось прочитать участки"); }
    }

    private void allMarks(List<JSONObject> sorted, Runnable back) {
        try {
            String[] rows = new String[sorted.size()];
            for (int i = 0; i < rows.length; i++)
                rows[i] = heading(sorted.get(i)) + "\n" + details(sorted.get(i));
            show(new SlintAlert.Builder(activity,dark).setTitle("Мои участки")
                .setFilterable("Заметка, покрытие или длина")
                .setItems(rows,(d,which) -> saved(sorted.get(which),back)),back);
        } catch (JSONException invalid) { toast("Не удалось прочитать участки"); }
    }

    private void saved(JSONObject item) { saved(item,null); }
    private void saved(JSONObject item,Runnable back) {
        if (item == null || !skateInstalled) return;
        String title;
        try { title = heading(item); }
        catch (JSONException invalid) { toast("Не удалось прочитать участок"); return; }
        show(new SlintAlert.Builder(activity, dark).setTitle(title).setMessage(details(item))
            .setItems(new String[]{"На карте", "Изменить оценку", "Изменить границы", "Удалить"}, (d, which) -> {
                switch (which) {
                    case 0 -> {
                        if (skateEnabled(true)) {
                            skateOverview = true;
                            renderSkate();
                            fit(item.optJSONArray("points"));
                        }
                    }
                    case 1 -> editReview(item, item.optJSONArray("points"), item.optString("kind"),()->saved(item,back));
                    case 2 -> { startDraft(item); fit(item.optJSONArray("points")); }
                    case 3 -> show(new SlintAlert.Builder(activity, dark).setTitle("Удалить отметку?")
                        .setMessage(title + "\n" + details(item))
                        .setPositiveButton("Удалить", (confirm, action) -> {
                            var status = skateStore.persist(item,null);
                            renderSkate();
                            if (status == NativeSkateStore.Result.SAVED) toast("Отметка удалена");
                            else toast(status == NativeSkateStore.Result.CONFLICT
                                ? "Участок изменился в другом окне" : "Не удалось удалить участок");
                            if (back != null) back.run();
                        }).setNegativeButton("Отмена", null),()->saved(item,back));
                }
            }).setNegativeButton("Закрыть", null),back);
    }

    private void fit(JSONArray points) {
        if (points == null || points.length() < 2) return;
        try {
            LatLngBounds.Builder bounds = new LatLngBounds.Builder();
            double anchor = points.getJSONArray(0).getDouble(0);
            for (int i = 0; i < points.length(); i++) {
                JSONArray point = points.getJSONArray(i);
                double lon = point.getDouble(0);
                lon -= 360 * Math.rint((lon - anchor)/360);
                bounds.include(new LatLng(point.getDouble(1), lon));
            }
            int bottom = Math.min(activity.mapView().getHeight()/2, dp(editing ? 180 : 100));
            map.easeCamera(CameraUpdateFactory.newLatLngBounds(bounds.build(), dp(36), dp(56), dp(36), bottom), 380);
        } catch (RuntimeException | JSONException invalid) { toast("Не удалось показать участок"); }
    }

    private void startDraft(JSONObject item) {
        if (!resumed || !skateInstalled || closed) return;
        prepareEditor.run();
        clearDraft();
        editing = true;
        activity.mapView().addOnTileActionListener(onTile);
        original = item;
        reviewQuality = item == null ? -1 : quality(item.optString("quality"));
        reviewNote = item == null ? "" : item.optString("note");
        skateControls();
        renderDraft();
        refreshPanel();
        if (item == null && map.getCameraPosition().zoom < 14)
            map.easeCamera(CameraUpdateFactory.zoomTo(15.5), 300);
    }

    private void stopPick() {
        history.cancel();
        queuedTap = null;
        if (roadTask != null) roadTask.cancel(true);
        roadTask = null;
        cancelRemember();
    }

    private void clearDraft() {
        if (editing) activity.mapView().removeOnTileActionListener(onTile);
        stopPick();
        editing = false;
        panel.hide();
        skateControls();
        history.reset();
        original = null;
        pickError = null;
        remembered.clear();
        rememberedPoints = 0;
        renderDraft();
    }

    private void revise(boolean undo) {
        if (!editing) return;
        stopPick();
        if (undo) history.undo(); else history.clear();
        pickError = null;
        renderDraft();
        refreshPanel();
        rememberRoads(true);
    }

    private void refreshPanel() {
        if (editing && resumed && !closed) panel.show(dark, history, original != null, pickError);
    }

    private static JSONObject marker(JSONArray xy) throws JSONException {
        return new JSONObject().put("type","Feature").put("properties",new JSONObject().put("marker",true))
            .put("geometry",new JSONObject().put("type","Point").put("coordinates",xy));
    }

    private void renderDraft() {
        if (draftSource == null || style == null) return;
        LineLayer guides = style.getLayerAs(GUIDES);
        if (guides != null) guides.setProperties(visibility(editing ? "visible" : "none"));
        try {
            JSONArray features = new JSONArray();
            var draft = history.selection();
            if (editing && (draft != null || original != null)) {
                JSONArray path = draft != null ? points(draft.points()) : original.getJSONArray("points");
                features.put(line(path,new JSONObject().put("path",true)));
                if (draft != null && !history.refined()) {
                    var first = draft.first().point();
                    features.put(marker(new JSONArray().put(first.lon()).put(first.lat())));
                } else {
                    features.put(marker(path.getJSONArray(0)));
                    features.put(marker(path.getJSONArray(path.length()-1)));
                }
            }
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

    private static List<NativeOutdoorRoads.Part> roadParts(List<Feature> features, NativeOutdoorRoads.Selection matching) {
        List<NativeOutdoorRoads.Part> parts = new ArrayList<>();
        int total = 0;
        for (Feature feature : features) {
            if (Thread.currentThread().isInterrupted()) break;
            String type = property(feature, "class"), subtype = property(feature, "subclass");
            if (type.isEmpty()) type = property(feature, "highway");
            if (subtype.isEmpty()) subtype = property(feature, "highway");
            String name = property(feature, "name");
            if (name.isEmpty()) name = property(feature, "ref");
            String grade = NativeSkateDraft.grade(property(feature, "brunnel"),property(feature, "bridge"),
                property(feature, "tunnel"),property(feature, "layer"),property(feature, "level"));
            NativeOutdoorRoads.Tags tags = NativeOutdoorRoads.describe(type, subtype, grade, name);
            if (tags == null || matching != null && !matching.accepts(tags)) continue;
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
        main.removeCallbacks(roadsReady);
        if (rememberTask != null) rememberTask.cancel(true);
        rememberTask = null;
        roadSignature = "";
    }

    private void refreshRoads() {
        if (!editing || !resumed || closed || style == null) return;
        if (history.busy()) {
            main.postDelayed(roadsReady,170);
            return;
        }
        rememberRoads(true);
    }

    private void rememberRoads(boolean force) {
        var draft = history.selection();
        if (style == null || !style.isFullyLoaded() || draft == null || map.getCameraPosition().zoom < 14) return;
        String signature = cameraSignature();
        if (!force && signature.equals(roadSignature)) return;
        if (rememberTask != null) rememberTask.cancel(true);
        roadSignature = signature;
        List<Feature> features = vectorFeatures("transportation");
        int generation = history.generation();
        rememberTask = worker.submit(() -> {
            List<NativeOutdoorRoads.Part> parts = roadParts(features, draft);
            main.post(() -> {
                if (!closed && editing && generation == history.generation()) remember(parts);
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
        if (map.getCameraPosition().zoom < 14) {
            pickError = "Приблизьте карту, чтобы выбрать линию";
            refreshPanel();
            return;
        }
        if (history.busy()) {
            // Two quick taps must not replace the first endpoint. Keep
            // only the latest destination while the worker finds the start.
            queuedTap = touch;
            return;
        }
        cancelRemember();
        int generation = history.begin();
        pickError = null;
        refreshPanel();
        String camera = cameraSignature();
        List<Feature> features = vectorFeatures("transportation");
        NativeOutdoorRoads.Selection prior = history.selection();
        List<NativeOutdoorRoads.Part> retained = prior == null ? new ArrayList<>()
            : new ArrayList<>(remembered.keySet());
        NativeOutdoorRoads.Point point = new NativeOutdoorRoads.Point(touch.getLongitude(), touch.getLatitude());
        roadTask = worker.submit(() -> {
            retained.addAll(roadParts(features, null));
            if (Thread.currentThread().isInterrupted()) return;
            NativeOutdoorRoads.Selection result = prior == null ? NativeOutdoorRoads.preview(point, retained)
                : NativeOutdoorRoads.refine(prior, point, retained);
            if (Thread.currentThread().isInterrupted()) return;
            if (result != null) retained.removeIf(part -> !result.accepts(part));
            main.post(() -> {
                if (closed || !resumed || !editing || generation != history.generation()) return;
                roadTask = null;
                LatLng follow = queuedTap;
                queuedTap = null;
                boolean near = result != null && (!camera.equals(cameraSignature())
                    || nearTouch(touch, prior == null ? result.first().point() : result.points().get(result.points().size()-1)));
                if (!history.complete(generation, near ? result : null)) {
                    pickError = prior == null ? "Коснитесь подсвеченной дороги или тротуара"
                        : "Выберите точку на той же линии в пределах 10 км";
                } else {
                    if (prior == null) {
                        remembered.clear();
                        rememberedPoints = 0;
                    }
                    remember(retained);
                    renderDraft();
                }
                refreshPanel();
                if (follow != null && history.selection() != null) pick(follow);
                else if (!camera.equals(cameraSignature())) rememberRoads(true);
            });
        });
    }

    private boolean nearTouch(LatLng touch, NativeOutdoorRoads.Point end) {
        var projection = map.getProjection();
        PointF first = projection.toScreenLocation(touch);
        PointF second = projection.toScreenLocation(new LatLng(end.lat(),end.lon()));
        return Math.hypot(first.x - second.x, first.y - second.y) <= dp(24);
    }

    private void reviewDraft() {
        var draft = history.selection();
        if (draft == null || history.busy()) return;
        try {
            editReview(original, points(draft.points()), draft.first().part().tags().kind(), null);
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

    private void rating(Button button, int index, boolean checked) {
        MaterialPalette palette = MaterialPalette.of(dark);
        int color = Color.parseColor(COLORS[index]);
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(checked ? 24 : 12));
        background.setColor(checked ? (color & 0xffffff) | 0x33000000 : palette.container);
        button.setBackground(background);
        button.setSelected(checked);
        button.setTextColor(palette.ink);
        SlintRender.icon(button, checked ? "CHECK" : "SKATE", color, dp(22));
    }

    private void editReview(JSONObject old, JSONArray points, String kind, Runnable back) {
        if (points == null || !skateInstalled) return;
        int[] selected = {editing ? reviewQuality : old == null ? -1 : quality(old.optString("quality"))};
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), dp(8));
        Button[] ratings = new Button[QUALITY.length];
        for (int i = 0; i < ratings.length; i++) {
            Button item = SlintRender.button(activity);
            item.setText(QUALITY_LABELS[i]);
            item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            rating(item,i,i == selected[0]);
            ratings[i] = item;
            var params = new LinearLayout.LayoutParams(-1,-2);
            params.bottomMargin = dp(4);
            form.addView(item,params);
        }
        EditText note = SlintRender.edit(activity);
        note.setHint("Заметка");
        note.setFilters(new InputFilter[]{new InputFilter.LengthFilter(180)});
        note.setText(editing ? reviewNote : old == null ? "" : old.optString("note"));
        form.addView(note);
        String title;
        try { title = NativeSkateDraft.kind(kind) + " · " + NativeSkateDraft.distance(length(points)); }
        catch (JSONException invalid) { toast("Уточните границы участка"); return; }
        var builder = new SlintAlert.Builder(activity,dark).setTitle(title).setView(form)
            .setPositiveButton("Сохранить",null).setNegativeButton(editing ? "Границы" : "Отмена",null);
        if (editing) {
            Runnable retain = () -> {
                if (editing && old == original) {
                    reviewQuality = selected[0];
                    reviewNote = note.getText().toString();
                }
            };
            builder.setOnCancelListener(d -> retain.run());
            builder.setNegativeButton("Границы",(d,w) -> retain.run());
        }
        SlintAlert owner = show(builder,back);
        if (owner == null) return;
        Button save = owner.getButton(DialogInterface.BUTTON_POSITIVE);
        if (save == null) return;
        save.setEnabled(selected[0] >= 0);
        for (int i = 0; i < ratings.length; i++) {
            final int index = i;
            ratings[i].setOnClickListener(view -> {
                selected[0] = index;
                for (int j = 0; j < ratings.length; j++) rating(ratings[j],j,index == j);
                save.setEnabled(true);
            });
        }
        boolean[] copy = {false};
        save.setOnClickListener(v -> {
            if (!currentDialog(owner) || !skateInstalled || selected[0] < 0) return;
            try {
                JSONObject segment = new JSONObject().put("id",old == null ? UUID.randomUUID().toString() : old.getString("id"))
                    .put("kind",kind).put("quality",QUALITY[selected[0]]).put("points",points)
                    .put("note",note.getText().toString()).put("updatedAt",System.currentTimeMillis());
                var status = copy[0] ? skateStore.saveCopy(segment) : skateStore.persist(old,segment);
                if (status == NativeSkateStore.Result.CONFLICT) {
                    copy[0] = true;
                    save.setText("Сохранить копию");
                    toast("Исходный участок изменился. Можно сохранить свою версию отдельно.");
                } else if (status == NativeSkateStore.Result.SAVED) {
                    if (editing) clearDraft();
                    finishDialog(owner);
                    if (skateEnabled(true)) {
                        skateOverview = true;
                        renderSkate();
                        toast(copy[0] ? "Копия сохранена" : "Участок сохранён");
                    } else toast("Отметка сохранена. Покрытие скрыто.");
                } else toast("Не удалось сохранить участок. Проверьте свободное место и число отметок.");
            } catch (JSONException invalid) { toast("Не удалось сохранить участок"); }
        });
    }

    boolean measureWind(LatLng point) {
        return resumed && !closed && !editing && windLayer.tap(point);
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
        return false;
    }

    boolean back() {
        if (editing) { clearDraft(); return true; }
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
