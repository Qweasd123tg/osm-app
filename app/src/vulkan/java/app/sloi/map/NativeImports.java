package app.sloi.map;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.RectF;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.google.gson.JsonElement;
import org.json.JSONArray;
import org.json.JSONObject;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.expressions.Expression;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.layers.FillLayer;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.layers.Layer;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.Feature;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.maplibre.android.style.layers.PropertyFactory.*;

/** Local custom layers and data-only extensions, using the shared classic/native library. */
final class NativeImports {
    static final int REQUEST_IMPORT = 1823;
    private static final String CATALOG_FILE = "catalog/spb-drinking-water.sloi.json";
    private static final String[] SUFFIXES = {"-fill", "-line", "-point"};
    private final Activity activity;
    private final MapLibreMap map;
    private final NativeImportsStore store;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Entry> visible = new LinkedHashMap<>();
    private List<Entry> entries = Collections.emptyList();
    private Map<String, Entry> workerEntries = Collections.emptyMap();
    private boolean closed, dark, migrated, loading = true;
    private Style style;
    private AlertDialog dialog;
    private Runnable changed;
    private record Entry(JSONObject record, String id, String data) {
        Entry(JSONObject raw) { this(raw, raw.optString("id"), raw.optJSONObject("data").toString()); }
        boolean enabled() { return record.optBoolean("enabled", true); }
        String name() { return record.optString("name"); }
    }

    NativeImports(Activity activity, MapLibreMap map) {
        this.activity = activity;
        this.map = map;
        store = new NativeImportsStore(activity);
        work(() -> {}, null);
    }

    void attach(Style style, boolean dark) {
        this.style = style;
        this.dark = dark;
        visible.clear();
        reconcile();
    }

    void detach() {
        if (style != null) for (String id : new ArrayList<>(visible.keySet())) remove(id);
        visible.clear();
        style = null;
    }

    void close() {
        closed = true;
        changed = null;
        if (dialog != null) dialog.dismiss();
        style = null;
        visible.clear();
        worker.shutdownNow();
    }

    int count() { int count=0; for (Entry entry:entries) if (entry.enabled()) count++; return count; }
    void setChanged(Runnable callback) { changed = callback; }

    private void reconcile() {
        if (style == null || !style.isFullyLoaded()) return;
        Map<String,Entry> wanted = new HashMap<>();
        for (Entry entry : entries) if (entry.enabled()) wanted.put(entry.id, entry);
        for (String id : new ArrayList<>(visible.keySet())) if (!wanted.containsKey(id)) remove(id);
        for (Entry entry : entries) {
            if (!entry.enabled()) continue;
            Entry old = visible.get(entry.id);
            try {
                if (old == null) add(entry);
                else {
                    if (old.data != entry.data) {
                        GeoJsonSource source = style.getSourceAs(entry.id + "-source");
                        if (source != null) source.setGeoJson(entry.data);
                    }
                    if (!old.record.optString("color").equals(entry.record.optString("color"))
                        || old.record.optDouble("opacity") != entry.record.optDouble("opacity")
                        || !old.record.optString("extension").equals(entry.record.optString("extension"))) paint(entry);
                }
                visible.put(entry.id, entry);
            } catch (RuntimeException failure) { remove(entry.id); }
        }
    }

    private void add(Entry entry) {
        style.addSource(new GeoJsonSource(entry.id + "-source", entry.data));
        String source = entry.id + "-source";
        insert(new FillLayer(entry.id+"-fill", source));
        insert(new LineLayer(entry.id+"-line", source));
        insert(new CircleLayer(entry.id+"-point", source));
        paint(entry);
    }

    private void insert(Layer layer) {
        if (style.getLayer("trip-background") != null) style.addLayerBelow(layer,"trip-background");
        else if (style.getLayer("live-vehicles") != null) style.addLayerBelow(layer,"live-vehicles");
        else style.addLayer(layer);
    }

    private void paint(Entry entry) {
        JSONObject metadata = entry.record.optJSONObject("extension");
        int color = Color.parseColor(entry.record.optString("color"));
        float opacity = (float)entry.record.optDouble("opacity", .7);
        float minZoom = metadata == null ? 0 : metadata.optInt("minZoom", 13);
        FillLayer fill = style.getLayerAs(entry.id+"-fill");
        LineLayer line = style.getLayerAs(entry.id+"-line");
        CircleLayer points = style.getLayerAs(entry.id+"-point");
        if (fill == null || line == null || points == null) return;
        fill.setProperties(fillColor(color),fillOpacity(opacity*.35f));
        fill.setFilter(filter(metadata, "Polygon"));
        line.setProperties(lineColor(color),lineOpacity(opacity),lineWidth(2.5f),lineCap("round"),lineJoin("round"));
        line.setFilter(Expression.any(filter(metadata, "LineString"),filter(metadata,"Polygon")));
        points.setProperties(circleColor(color),circleOpacity(opacity),circleRadius(5.5f));
        points.setFilter(filter(metadata,"Point"));
        fill.setMinZoom(minZoom);
        line.setMinZoom(minZoom);
        points.setMinZoom(minZoom);
    }

    private static Expression filter(JSONObject metadata, String geometry) {
        Expression kind = Expression.eq(Expression.geometryType(),geometry);
        if (metadata != null && metadata.optBoolean("filterEnabled")) {
            JSONObject filter = metadata.optJSONObject("filter");
            if (filter != null) return Expression.all(kind,Expression.has(filter.optString("property")),
                Expression.eq(Expression.get(filter.optString("property")),Expression.literal(filter.opt("value"))));
        }
        return kind;
    }

    private void remove(String id) {
        if (style != null) {
            for (String suffix : SUFFIXES) if (style.getLayer(id+suffix)!=null) style.removeLayer(id+suffix);
            if (style.getSource(id+"-source") != null) style.removeSource(id+"-source");
        }
        visible.remove(id);
    }

    void menu() {
        LinearLayout body = column();
        if (loading) label(body,"Загрузка слоёв…");
        else if (entries.isEmpty()) label(body,"Добавьте точки, линии или области из файла GeoJSON.");
        for (Entry entry : entries) {
            button(body,entry.name() + "\n"+entry.record.optInt("featureCount")+" объектов  ·  "+(entry.enabled() ? "На карте" : "Скрыт"),
                () -> details(entry));
        }
        if (entries.size() < NativeImportsStore.MAX_LAYERS) {
            button(body,"Импорт GeoJSON или .sloi.json",this::picker);
            if (entries.stream().noneMatch(entry -> entry.id.equals("custom-extension-spb-drinking-water"))) {
                button(body,"Каталог · Питьевая вода Петербурга",() -> importCatalog());
            }
        }
        if (!migrated && activity instanceof NativeMapActivity nativeMap) {
            label(body,"Ранее добавленные GeoJSON появятся после первого открытия классической карты.");
            button(body,"Открыть классическую карту",nativeMap::classic);
        }
        show("Мои слои",body);
    }

    private void details(Entry entry) {
        JSONObject record = entry.record;
        JSONObject metadata = record.optJSONObject("extension");
        LinearLayout body = column();
        label(body,record.optInt("featureCount") + " объектов");
        if (metadata != null) {
            label(body,metadata.optString("description"));
            label(body,metadata.optString("attribution")+"  "+metadata.optString("license"));
        }
        Switch enabled = toggle(body,"Показывать на карте",entry.enabled());
        label(body,"Прозрачность");
        SeekBar alpha = seek(body,100,(int)Math.round(record.optDouble("opacity",.7)*100));
        EditText color = new EditText(activity);
        color.setSingleLine();
        color.setText(record.optString("color"));
        color.setHint("#7856bd");
        color.setContentDescription("Цвет");
        label(body,"Цвет");
        body.addView(color);
        Button palette = new Button(activity);
        palette.setText("Выбрать цвет");
        palette.setAllCaps(false);
        body.addView(palette);
        String[] colors = {"#7856bd","#0984a4","#206d3b","#dd6f36","#c53646","#326ad9","#424b59"};
        String[] names = {"Фиолетовый","Бирюзовый","Зелёный","Оранжевый","Красный","Синий","Серый"};
        palette.setOnClickListener(v->new AlertDialog.Builder(activity,NativeSheet.theme(dark))
            .setTitle("Цвет").setSingleChoiceItems(names,-1,(d,i)->{color.setText(colors[i]);d.dismiss();}).show());
        SeekBar minZoom;
        Switch filtered;
        if (metadata != null) {
            label(body,"Минимальное приближение карты");
            minZoom = seek(body,19,metadata.optInt("minZoom",13));
            JSONObject rule = metadata.optJSONObject("filter");
            filtered = rule == null ? null : toggle(body,rule.optString("label"),metadata.optBoolean("filterEnabled"));
        } else { minZoom = null; filtered = null; }
        button(body,"Сохранить",()-> {
            String selected = color.getText().toString().trim();
            if (!selected.matches("#[0-9a-fA-F]{6}")) {
                toast("Укажите цвет в формате #rrggbb");
                details(entry);
                return;
            }
            boolean show = enabled.isChecked();
            double opacity = alpha.getProgress()/100d;
            int zoom = minZoom == null ? 0 : minZoom.getProgress();
            boolean filterEnabled = filtered != null && filtered.isChecked();
            work(()-> {
                JSONObject updated = new JSONObject(record.toString()).put("enabled",show)
                    .put("opacity",opacity).put("color",selected);
                if (metadata != null) {
                    JSONObject extension = updated.getJSONObject("extension");
                    extension.put("minZoom",zoom);
                    if (filtered != null) extension.put("filterEnabled",filterEnabled);
                }
                store.put(updated.toString(),true);
            }, this::menu);
        });
        button(body,"Показать область",()->focus(entry));
        button(body,"Удалить слой",()->confirmDelete(entry));
        show(entry.name(),body);
    }

    private void focus(Entry entry) {
        try {
            JSONArray bounds=entry.record.getJSONArray("bounds");
            JSONArray a=bounds.getJSONArray(0), b=bounds.getJSONArray(1);
            LatLng sw=new LatLng(a.getDouble(1),a.getDouble(0));
            LatLng ne=new LatLng(b.getDouble(1),b.getDouble(0));
            if (Math.abs(sw.getLatitude()-ne.getLatitude()) < 1e-7 && Math.abs(sw.getLongitude()-ne.getLongitude())<1e-7)
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(sw,16));
            else map.animateCamera(CameraUpdateFactory.newLatLngBounds(new LatLngBounds.Builder().include(sw).include(ne).build(),dp(64)));
            if (!entry.enabled()) work(()-> {
                JSONObject updated=new JSONObject(entry.record.toString()).put("enabled",true);
                store.put(updated.toString(),true);
            },null);
        } catch (Exception invalid) { toast("Не удалось показать область"); }
    }

    private void confirmDelete(Entry entry) {
        dialog = new AlertDialog.Builder(activity, NativeSheet.theme(dark)).setTitle("Удалить слой?")
            .setMessage(entry.name()).setNegativeButton("Отмена",null)
            .setPositiveButton("Удалить",(d,w)->work(()->store.delete(entry.id),this::menu)).create();
        NativeSheet.present(activity,dialog,dark);
    }

    private void picker() {
        try {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivityForResult(pick,REQUEST_IMPORT);
        } catch (RuntimeException unavailable) { toast("Не удалось открыть выбор файла"); }
    }

    void result(int request, int result, Intent data) {
        if (request != REQUEST_IMPORT || result != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (!"content".equals(uri.getScheme())) { toast("Выберите локальный файл"); return; }
        work(()-> {
            String filename = "Мой слой.geojson";
            try (Cursor cursor = activity.getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)) {
                if (cursor!=null && cursor.moveToFirst() && !cursor.isNull(0)) filename=cursor.getString(0);
            }
            try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("Файл не найден");
                store.put(NativeImportsStore.importFile(filename,NativeImportsStore.readText(input,NativeImportsStore.MAX_BYTES)).toString());
            }
        },this::menu);
    }

    private void importCatalog() {
        work(()-> {
            try (InputStream input = activity.getAssets().open(CATALOG_FILE)) {
                store.put(NativeImportsStore.importFile(CATALOG_FILE,NativeImportsStore.readText(input,NativeImportsStore.MAX_BYTES)).toString());
            }
        },this::menu);
    }

    boolean tap(LatLng point) {
        if (style == null || visible.isEmpty()) return false;
        android.graphics.PointF pixel = map.getProjection().toScreenLocation(point);
        RectF area = new RectF(pixel.x-dp(6),pixel.y-dp(6),pixel.x+dp(6),pixel.y+dp(6));
        List<String> layers = new ArrayList<>();
        for (String id:visible.keySet()) for (String suffix:SUFFIXES) layers.add(id+suffix);
        if (map.queryRenderedFeatures(area,layers.toArray(new String[0])).isEmpty()) return false;
        List<Entry> topFirst = new ArrayList<>(visible.values());
        Collections.reverse(topFirst);
        for (Entry entry : topFirst) {
            String id = entry.id;
            List<Feature> hits=map.queryRenderedFeatures(area,id+"-point",id+"-line",id+"-fill");
            if (hits.isEmpty()) continue;
            LinearLayout body=column();
            Feature feature = hits.get(0);
            if (feature.properties()!=null) for (Map.Entry<String, JsonElement> property : feature.properties().entrySet()) {
                JsonElement value=property.getValue();
                if (value != null && value.isJsonPrimitive()) label(body,property.getKey()+" · "+value.getAsString());
            }
            if (body.getChildCount()==0) label(body,"Объект локального слоя");
            show(entry.name(),body);
            return true;
        }
        return false;
    }

    @FunctionalInterface private interface Job { void run() throws Exception; }

    private void work(Job job,Runnable done) {
        if (closed) return;
        worker.execute(()-> {
            try {
                job.run();
                JSONObject state = new JSONObject(store.list());
                JSONArray data=state.getJSONArray("entries");
                List<Entry> next=new ArrayList<>();
                Map<String, Entry> retained = new HashMap<>();
                for (int i=0;i<data.length();i++) {
                    Entry entry = new Entry(data.getJSONObject(i));
                    Entry old = workerEntries.get(entry.id);
                    if (old != null && old.data.equals(entry.data)) entry = new Entry(entry.record,entry.id,old.data);
                    next.add(entry);
                    retained.put(entry.id,entry);
                }
                workerEntries = retained;
                activity.runOnUiThread(()-> {
                    if (closed) return;
                    int previousCount = count();
                    entries=Collections.unmodifiableList(new ArrayList<>(next));
                    migrated=state.optBoolean("migrated");
                    loading=false;
                    reconcile();
                    if (previousCount != count() && changed != null) changed.run();
                    if (done!=null) done.run();
                    else if (dialog!=null && dialog.isShowing()) menu();
                });
            } catch (Exception failure) {
                activity.runOnUiThread(()-> {
                    if (closed) return;
                    loading=false;
                    toast(failure.getMessage() == null ? "Не удалось прочитать слой" : failure.getMessage());
                    if (done!=null) menu();
                });
            }
        });
    }

    private int dp(int n){return Math.round(n*activity.getResources().getDisplayMetrics().density);}
    private LinearLayout column(){LinearLayout body=new LinearLayout(activity);body.setOrientation(LinearLayout.VERTICAL);body.setPadding(dp(16),0,dp(16),dp(12));return body;}
    private void label(LinearLayout body,String value) {
        if(value.trim().isEmpty()) return;
        TextView label=new TextView(activity);
        label.setText(value);
        label.setTextSize(14);
        label.setTextColor(dark?0xffe3e8ef:0xff273140);
        label.setPadding(0,dp(7),0,dp(7));
        body.addView(label);
    }
    private void button(LinearLayout body,String text,Runnable action){
        Button btn=new Button(activity);btn.setText(text);btn.setAllCaps(false);
        btn.setOnClickListener(v->{if(dialog!=null)dialog.dismiss();action.run();});
        body.addView(btn);
    }
    private Switch toggle(LinearLayout body,String title,boolean checked){
        Switch sw=new Switch(activity);sw.setText(title);sw.setChecked(checked);sw.setMinHeight(dp(48));
        sw.setTextColor(dark?Color.WHITE:Color.DKGRAY);body.addView(sw); return sw;
    }
    private SeekBar seek(LinearLayout body,int max,int value) {
        SeekBar slider=new SeekBar(activity);slider.setMax(max);slider.setProgress(value);body.addView(slider);return slider;
    }
    private void show(String title,LinearLayout body){
        if(closed)return;
        if(dialog!=null)dialog.dismiss();
        ScrollView scroll=new ScrollView(activity){@Override protected void onMeasure(int width,int height){
            int max=Math.round(activity.getResources().getDisplayMetrics().heightPixels*.69f);
            super.onMeasure(width,MeasureSpec.makeMeasureSpec(Math.min(max,MeasureSpec.getSize(height)),MeasureSpec.AT_MOST));
        }};
        scroll.addView(body);
        dialog=new AlertDialog.Builder(activity,NativeSheet.theme(dark)).setTitle(title).setView(scroll)
            .setPositiveButton("Закрыть",null).create();
        NativeSheet.present(activity,dialog,dark);
    }
    private void toast(String message){Toast.makeText(activity,message,Toast.LENGTH_LONG).show();}
}
