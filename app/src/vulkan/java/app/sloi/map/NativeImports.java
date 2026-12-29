package app.sloi.map;

import android.app.Activity;
import android.widget.CheckBox;
import android.content.Intent;
import android.content.DialogInterface;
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
import android.widget.TextView;
import android.widget.Toast;

import com.google.gson.JsonElement;
import org.json.JSONArray;
import org.json.JSONObject;
import org.maplibre.android.camera.CameraPosition;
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
import org.maplibre.geojson.Point;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static org.maplibre.android.style.layers.PropertyFactory.*;

/** Local custom layers and data-only extensions, using the shared classic/native library. */
final class NativeImports {
    static final int REQUEST_IMPORT = 1823;
    private static final String WATER_ID = "custom-extension-spb-drinking-water";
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
    private String loadError="";
    private Style style;
    private SlintAlert dialog;
    private SlintAlert nestedDialog;
    private NativeSheet menuSheet;
    private Runnable menuBack;
    private Consumer<String> menuStatus;
    private boolean adding, resumed, pickerOpen, refreshPending;
    private Runnable pendingDetail;
    private Runnable pendingCatalogue;
    private int jobsInFlight;
    private Runnable changed;
    private NativePlaces places;
    private SlintMapPopup popup;
    private String popupOwner;
    private final MapLibreMap.OnCameraIdleListener popupZoom=this::checkPopupZoom;
    private record Entry(JSONObject record, String id, String data) {
        Entry(JSONObject raw) { this(raw, raw.optString("id"), raw.optJSONObject("data").toString()); }
        boolean enabled() { return record.optBoolean("enabled", true); }
        String name() { return record.optString("name"); }
    }

    NativeImports(Activity activity, MapLibreMap map) {
        this.activity = activity;
        this.map = map;
        store = new NativeImportsStore(activity);
        map.addOnCameraIdleListener(popupZoom);
        work(() -> {}, null);
    }

    void attach(Style style, boolean dark) {
        dismissPopup();
        this.style = style;
        this.dark = dark;
        visible.clear();
        reconcile();
    }

    void detach() {
        dismissPopup();
        if (style != null) for (String id : new ArrayList<>(visible.keySet())) remove(id);
        visible.clear();
        style = null;
    }

    void resume() {
        if(closed)return;
        resumed=true;
        Runnable complete=pendingDetail;
        pendingDetail=null;
        if(complete!=null)complete.run();
        if(refreshPending)refreshOpenMenu();
        refreshCatalogue();
    }
    void pause(){resumed=false;}

    void close() {
        map.removeOnCameraIdleListener(popupZoom);
        dismissPopup();
        closed = true;
        resumed=false;pendingDetail=null;pendingCatalogue=null;refreshPending=false;pickerOpen=false;
        changed = null;
        closeDialog();
        if(menuSheet!=null){menuSheet.dismiss();menuSheet=null;}
        menuBack=null;menuStatus=null;
        style = null;
        visible.clear();
        worker.shutdownNow();
    }

    boolean waterInstalled() {
        return entries.stream().anyMatch(entry -> entry.id.equals(WATER_ID));
    }
    void appendInstalled(NativeSheet sheet, Runnable back) {
        // Back can reopen the catalogue while a settings edit is still being written.
        if (loading || jobsInFlight > 0) {
            sheet.note("Загрузка слоёв…");
            pendingCatalogue = () -> {
                if (sheet.isShowing()) {
                    sheet.dismiss();
                    back.run();
                }
            };
            return;
        }
        if (!loadError.isEmpty()) {
            sheet.note(loadError);
            return;
        }
        appendEntries(sheet, back);
    }

    private void appendEntries(NativeSheet sheet, Runnable back) {
        for (Entry entry : entries) {
            String detail = entry.record.optInt("featureCount") + " объектов · "
                + (entry.enabled() ? "Включён" : "Скрыт");
            String glyph = entry.id.equals(WATER_ID) ? "WATER" : "LAYERS";
            sheet.tintedItem(entry.name(), detail, glyph, layerTint(entry), () -> details(entry, back));
        }
    }

    private void refreshCatalogue() {
        if (!resumed || loading || jobsInFlight > 0 || pendingCatalogue == null) return;
        Runnable refresh = pendingCatalogue;
        pendingCatalogue = null;
        refresh.run();
    }
    int count() { int count=0; for (Entry entry:entries) if (entry.enabled()) count++; return count; }
    void setChanged(Runnable callback) { changed = callback; }
    void setPlaces(NativePlaces value) { places = value; }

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
                        if(entry.id.equals(popupOwner))dismissPopup();
                        GeoJsonSource source = style.getSourceAs(entry.id + "-source");
                        if (source != null) source.setGeoJson(entry.data);
                    }
                    if (!old.record.optString("color").equals(entry.record.optString("color"))
                        || old.record.optDouble("opacity") != entry.record.optDouble("opacity")
                        || !old.record.optString("extension").equals(entry.record.optString("extension"))) {
                        if(entry.id.equals(popupOwner))dismissPopup();
                        paint(entry);
                    }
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
        if(id.equals(popupOwner))dismissPopup();
        if (style != null) {
            for (String suffix : SUFFIXES) if (style.getLayer(id+suffix)!=null) style.removeLayer(id+suffix);
            if (style.getSource(id+"-source") != null) style.removeSource(id+"-source");
        }
        visible.remove(id);
    }

    void menu(Runnable back) { menu(back,false); }
    private void menu(Runnable back,boolean reverse) {
        if(closed||activity.isFinishing()||activity.isDestroyed()||
                !(activity instanceof NativeMapActivity screen))return;
        closeDialog();
        if(menuSheet!=null)menuSheet.dismiss();
        NativeSheet sheet=new NativeSheet(screen,"Мои слои",back,reverse);
        menuSheet=sheet;menuBack=back;
        sheet.onDismiss(()->{
            if(menuSheet==sheet){menuSheet=null;menuBack=null;menuStatus=null;}
        });
        menuStatus=sheet.note(loading?"Загрузка слоёв…":adding?"Добавляю слой…":loadError);
        if(!loading&&!loadError.isEmpty())sheet.action("Повторить загрузку","REFRESH",()->{
            if(loading||adding)return;
            loading=true;menuStatus.accept("Загрузка слоёв…");work(()->{},null);
        });
        if(!loading&&loadError.isEmpty()&&entries.isEmpty())
            sheet.note("Добавьте точки, линии или области из файла GeoJSON.");
        appendEntries(sheet,()->menu(back,true));
        if (entries.size() < NativeImportsStore.MAX_LAYERS) {
            sheet.action("Импорт GeoJSON или .sloi.json","DOWNLOAD",this::picker);
            if (!waterInstalled()) sheet.action("Питьевая вода Петербурга","WATER",this::importCatalog);
        } else if (entries.stream().anyMatch(entry -> entry.record.has("extension"))) {
            sheet.action("Обновить из .sloi.json","DOWNLOAD",this::picker);
        }
        if (entries.stream().anyMatch(entry -> entry.id.equals(WATER_ID) && NativeImportsStore.revision(entry.record) == 0))
            sheet.action("Обновить питьевую воду Петербурга","WATER",this::importCatalog);
        if(!migrated){
            sheet.note("Ранее добавленные GeoJSON появятся после первого открытия классической карты.");
            sheet.item("Открыть классическую карту","",screen::classic);
        }
        sheet.show();
    }
    private int layerTint(Entry entry) {
        try{
            int tint=Color.parseColor(entry.record.optString("color"));
            // Preserve the layer color while keeping an adequate contrast on the sheet.
            return androidx.core.graphics.ColorUtils.blendARGB(tint,dark?Color.WHITE:Color.BLACK,.24f);
        }catch(IllegalArgumentException invalid){return 0;}
    }
    private void refreshOpenMenu() {
        if(menuSheet==null||!menuSheet.isShowing()){refreshPending=false;return;}
        if(!resumed||pickerOpen){refreshPending=true;return;}
        refreshPending=false;
        menu(menuBack,true);
    }
    private void completeDetail(SlintAlert owner,Runnable completion) {
        if(!current(owner)){refreshOpenMenu();return;}
        if(!resumed){pendingDetail=()->completeDetail(owner,completion);return;}
        completion.run();
    }
    private boolean current(SlintAlert owner) {
        return !closed&&dialog==owner&&owner!=null&&owner.isShowing()&&!activity.isFinishing()&&!activity.isDestroyed();
    }
    private void details(Entry entry,Runnable back) {
        JSONObject record = entry.record;
        JSONObject metadata = record.optJSONObject("extension");
        LinearLayout body = column();
        label(body,record.optInt("featureCount") + " объектов");
        if (metadata != null) {
            label(body,metadata.optString("description"));
            if (metadata.has("revision")) label(body, "Ревизия " + NativeImportsStore.revision(record));
            label(body,metadata.optString("attribution")+"  "+metadata.optString("license"));
        }
        CheckBox enabled = toggle(body,"Показывать на карте",entry.enabled());
        label(body,"Непрозрачность");
        SeekBar alpha = seek(body,100,(int)Math.round(record.optDouble("opacity",.7)*100));
        EditText color = SlintRender.edit(activity);
        color.setSingleLine();
        color.setText(record.optString("color"));
        color.setHint("#7856bd");
        color.setContentDescription("Цвет");
        label(body,"Цвет");
        body.addView(color);
        Button palette = button(body,"Выбрать цвет");
        String[] colors = {"#7856bd","#0984a4","#206d3b","#dd6f36","#c53646","#326ad9","#424b59"};
        String[] names = {"Фиолетовый","Бирюзовый","Зелёный","Оранжевый","Красный","Синий","Серый"};
        SeekBar minZoom;
        CheckBox filtered;
        if (metadata != null) {
            label(body,"Минимальное приближение карты");
            minZoom = seek(body,19,metadata.optInt("minZoom",13));
            JSONObject rule = metadata.optJSONObject("filter");
            filtered = rule == null ? null : toggle(body,rule.optString("label"),metadata.optBoolean("filterEnabled"));
        } else { minZoom = null; filtered = null; }

        Button save=button(body,"Сохранить");
        Button area=button(body,"Показать область");
        Button delete=button(body,"Удалить слой");
        SlintAlert owner=show(entry.name(),body,back);
        if(owner==null)return;
        palette.setOnClickListener(v->{
            if(!current(owner))return;
            showNested(new SlintAlert.Builder(activity,dark).setTitle("Цвет")
                .setSingleChoiceItems(names,-1,(d,i)->{if(current(owner))color.setText(colors[i]);d.dismiss();})
                .setNegativeButton("Отмена",null));
        });
        Consumer<Boolean> setBusy = busy -> {
            save.setEnabled(!busy);
            area.setEnabled(!busy);
            delete.setEnabled(!busy);
            enabled.setEnabled(!busy);
            alpha.setEnabled(!busy);
            color.setEnabled(!busy);
            palette.setEnabled(!busy);
            if (minZoom != null) minZoom.setEnabled(!busy);
            if (filtered != null) filtered.setEnabled(!busy);
            if (!busy) {
                save.setText("Сохранить");
                area.setText("Показать область");
            }
        };
        Consumer<Boolean> apply = showArea -> {
            if(!current(owner))return;
            String selected = color.getText().toString().trim();
            if (!selected.matches("#[0-9a-fA-F]{6}")) {
                color.setError("Укажите цвет в формате #rrggbb");
                color.requestFocus();
                return;
            }
            boolean visibleLayer=showArea||enabled.isChecked();
            double opacity=alpha.getProgress()/100d;
            int zoom=minZoom==null?0:minZoom.getProgress();
            boolean filterEnabled=filtered!=null&&filtered.isChecked();
            LatLng center = map.getCameraPosition().target;
            if (showArea && opacity == 0) {
                toast("Увеличьте непрозрачность, чтобы увидеть объекты");
                return;
            }
            if (showArea && (center == null || zoom > map.getMaxZoomLevel())) {
                toast("Не удалось показать область на выбранном масштабе");
                return;
            }
            NativeImportFocus.Location[] target = new NativeImportFocus.Location[1];
            JSONObject[] focused = new JSONObject[1];
            setBusy.accept(true);
            if (showArea) area.setText("Поиск объектов…");
            else save.setText("Сохранение…");
            work(()->{
                // Read the existing record again so that deleted layers
                // cannot be recreated by a stale settings dialog.
                JSONObject updated = storedRecord(entry.id);
                if (NativeImportsStore.revision(updated) != NativeImportsStore.revision(record))
                    throw new IOException("Слой изменился. Откройте его заново");
                updated.put("enabled",visibleLayer).put("opacity",opacity).put("color",selected);
                if(metadata!=null){
                    JSONObject extension=updated.getJSONObject("extension");
                    extension.put("minZoom",zoom);
                    if(filtered!=null)extension.put("filterEnabled",filterEnabled);
                }
                if (showArea && metadata != null) {
                    target[0] = NativeImportFocus.nearestVisiblePoint(updated,
                        center.getLongitude(), center.getLatitude());
                    if (target[0] == null) throw new IOException("С этим фильтром нет объектов");
                }
                store.put(updated.toString(),true);
                focused[0] = updated;
            }, success->completeDetail(owner,()->{
                if (!success) { setBusy.accept(false); return; }
                if (showArea) {
                    closeDialog();
                    focus(focused[0], target[0]);
                } else if (back != null) returnFrom(owner,back);
                else closeDialog();
            }));
        };
        save.setOnClickListener(v->apply.accept(false));
        area.setOnClickListener(v->apply.accept(true));
        delete.setOnClickListener(v->{
            if(!current(owner))return;
            showNested(new SlintAlert.Builder(activity,dark).setTitle("Удалить слой?")
                .setMessage(entry.name()).setNegativeButton("Отмена",null)
                .setPositiveButton("Удалить",(d,w)->{
                    if(!current(owner))return;
                    setBusy.accept(true);
                    work(()->store.delete(entry.id),success->completeDetail(owner,()->{
                        if(success){if(back!=null)returnFrom(owner,back);else closeDialog();}
                        else setBusy.accept(false);
                    }));
                }));
        });
    }

    private JSONObject storedRecord(String id) throws Exception {
        JSONArray records = new JSONObject(store.list()).getJSONArray("entries");
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.getJSONObject(i);
            if (id.equals(record.getString("id"))) return record;
        }
        throw new IOException("Слой уже удалён");
    }

    private void focus(JSONObject record, NativeImportFocus.Location target) {
        try {
            JSONObject extension = record.optJSONObject("extension");
            if (extension != null && target != null) {
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(
                    new LatLng(target.latitude(), target.longitude()),
                    NativeImportFocus.zoom(extension.optInt("minZoom", 13), map.getMaxZoomLevel())), 550);
                return;
            }
            JSONArray bounds=record.getJSONArray("bounds");
            JSONArray a=bounds.getJSONArray(0), b=bounds.getJSONArray(1);
            LatLng sw=new LatLng(a.getDouble(1),a.getDouble(0));
            LatLng ne=new LatLng(b.getDouble(1),b.getDouble(0));
            if (Math.abs(sw.getLatitude()-ne.getLatitude()) < 1e-7 && Math.abs(sw.getLongitude()-ne.getLongitude())<1e-7)
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(sw,Math.min(17,map.getMaxZoomLevel())),550);
            else {
                LatLngBounds region = new LatLngBounds.Builder().include(sw).include(ne).build();
                int padding = dp(70);
                CameraPosition fit = map.getCameraForLatLngBounds(region,
                    new int[]{padding, padding, padding, padding});
                if (fit == null) throw new IOException("Не удалось показать область");
                map.animateCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder(fit)
                    .zoom(Math.min(fit.zoom, Math.min(17, map.getMaxZoomLevel()))).build()),550);
            }
        } catch (Exception invalid) { toast("Не удалось показать область"); }
    }

    private void picker() {
        if(adding){toast("Дождитесь завершения добавления слоя");return;}
        if(pickerOpen)return;
        try {
            Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            pickerOpen=true;
            activity.startActivityForResult(pick,REQUEST_IMPORT);
        }catch(RuntimeException unavailable){pickerOpen=false;toast("Не удалось открыть выбор файла");}
    }

    @FunctionalInterface private interface LayerFile { JSONObject read() throws Exception; }
    private record Update(JSONObject incoming, Entry installed, int oldRevision) {}

    private void beginAdd(LayerFile file) {
        if (closed || adding) return;
        adding = true;
        NativeSheet owner = menuSheet;
        if (menuStatus != null) menuStatus.accept("Проверяю слой…");
        class ImportJob implements Job {
            Update preview;
            @Override public void run() throws Exception {
                JSONObject record = file.read();
                Entry old = workerEntries.get(record.getString("id"));
                if (old == null) store.put(record.toString());
                else preview = new Update(record, old, NativeImportsStore.checkUpdate(old.record, record));
            }
        }
        ImportJob job = new ImportJob();
        work(job, success -> {
            adding = false;
            if (success && job.preview != null) confirmUpdate(owner, job.preview);
            else refreshOpenMenu();
        });
    }

    private void confirmUpdate(NativeSheet owner, Update update) {
        if (owner == null || menuSheet != owner || !owner.isShowing()) return;
        if (!resumed) { pendingDetail = () -> confirmUpdate(owner, update); return; }
        refreshPending = false;
        if (menuStatus != null) menuStatus.accept("");
        JSONObject record = update.incoming;
        String message = "Сейчас: " + packageSummary(update.installed.record)
            + "\n\nПосле обновления: " + packageSummary(record)
            + "\n\nНастройки показа сохранятся. Если правило фильтра изменилось, применится настройка из файла.";
        showNested(new SlintAlert.Builder(activity,dark).setTitle("Обновить слой?").setMessage(message)
            .setNegativeButton("Отмена",null).setPositiveButton("Обновить",(d,w) -> {
                if (menuSheet != owner || !owner.isShowing() || adding) return;
                adding = true;
                if (menuStatus != null) menuStatus.accept("Обновляю слой…");
                work(() -> store.updatePackage(record.toString(), update.oldRevision), success -> {
                    adding = false;
                    if (success) toast("Слой обновлён до ревизии " + NativeImportsStore.revision(record));
                    refreshOpenMenu();
                });
            }));
    }

    static String packageSummary(JSONObject record) {
        JSONObject meta = record.optJSONObject("extension");
        int revision = NativeImportsStore.revision(record);
        JSONArray bounds = record.optJSONArray("bounds");
        JSONArray low = bounds.optJSONArray(0), high = bounds.optJSONArray(1);
        String license = meta.optString("license");
        return "«" + record.optString("name") + "», " + (revision == 0 ? "без ревизии" : "ревизия " + revision)
            + "\nИсточник: " + meta.optString("attribution")
            + "\nЛицензия: " + (license.isEmpty() ? "не указана" : license)
            + "\nОбъектов: " + record.optInt("featureCount")
            + String.format(Locale.ROOT, "\nГраницы (долгота, широта): [%.4f, %.4f] — [%.4f, %.4f]",
                low.optDouble(0), low.optDouble(1), high.optDouble(0), high.optDouble(1));
    }

    void result(int request,int result,Intent data) {
        if(request!=REQUEST_IMPORT)return;
        pickerOpen=false;
        if(result!=Activity.RESULT_OK||data==null||data.getData()==null){refreshOpenMenu();return;}
        Uri uri=data.getData();
        if(!"content".equals(uri.getScheme())){toast("Выберите локальный файл");refreshOpenMenu();return;}
        beginAdd(()->{
            String filename="Мой слой.geojson";
            try(Cursor cursor=activity.getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
                if(cursor!=null&&cursor.moveToFirst()&&!cursor.isNull(0))filename=cursor.getString(0);
            }
            try(InputStream input=activity.getContentResolver().openInputStream(uri)){
                if(input==null)throw new IOException("Файл не найден");
                return NativeImportsStore.importFile(filename,
                    NativeImportsStore.readText(input,NativeImportsStore.MAX_BYTES));
            }
        });
    }

    void importCatalog(Runnable back) {
        menu(back,false);
        importCatalog();
    }
    private void importCatalog() {
        beginAdd(()->{
            try(InputStream input=activity.getAssets().open(CATALOG_FILE)){
                return NativeImportsStore.importFile(CATALOG_FILE,
                    NativeImportsStore.readText(input,NativeImportsStore.MAX_BYTES));
            }
        });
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
            showFeature(entry,hits.get(0),point);
            return true;
        }
        return false;
    }

    private void checkPopupZoom(){
        if(popupOwner==null)return;
        Entry entry=visible.get(popupOwner);
        JSONObject extension=entry==null?null:entry.record.optJSONObject("extension");
        if(entry==null||(extension!=null&&map.getCameraPosition().zoom<extension.optInt("minZoom",13)))dismissPopup();
    }

    private void dismissPopup(){
        SlintMapPopup old=popup;
        popup=null;
        popupOwner=null;
        if(old!=null)old.dismiss();
    }

    private static String clipped(String text,int limit){
        if(text.length()<=limit)return text;
        int cut=Character.isHighSurrogate(text.charAt(limit-1))?limit-1:limit;
        return text.substring(0,cut)+"…";
    }

    private void showFeature(Entry entry,Feature feature,LatLng tapped){
        if(closed||style==null||!visible.containsKey(entry.id))return;
        dismissPopup();
        if(dialog!=null&&dialog.isShowing())dialog.dismiss();
        JsonElement titleProperty=feature.properties()!=null?feature.getProperty("name"):null;
        String title=titleProperty!=null&&titleProperty.isJsonPrimitive()
            ?clipped(titleProperty.getAsString(),160).trim():"";
        if(title.isEmpty())title=entry.name();
        String label=title;
        JSONObject metadata = entry.record.optJSONObject("extension");
        String attribution = metadata == null ? "" : String.join(" · ",
            metadata.optString("attribution"), metadata.optString("license")).replaceFirst(" · $", "");
        LatLng point=feature.geometry() instanceof Point anchor?new LatLng(anchor.latitude(),anchor.longitude()):tapped;
        List<String> properties=new ArrayList<>();
        if(feature.properties()!=null)for(Map.Entry<String,JsonElement> property:feature.properties().entrySet()){
            if("name".equals(property.getKey()))continue;
            JsonElement value=property.getValue();
            if(value==null||value.isJsonNull())continue;
            properties.add(clipped(property.getKey(),80)+": "+clipped(value.isJsonPrimitive()?value.getAsString():value.toString(),240));
            if(properties.size()==8)break;
        }
        List<SlintMapPopup.Action> actions=places!=null&&feature.geometry() instanceof Point
            ?places.popupPlaceActions(point,label,entry.name(),()->showFeature(entry,feature,tapped)):List.of();
        Runnable fallback=()->{
            popup=null;
            popupOwner=null;
            LinearLayout body=column();
            for(String property:properties)label(body,property);
            label(body,attribution);
            for(SlintMapPopup.Action action:actions){
                Button control=SlintRender.button(activity);
                control.setText(action.label().isEmpty()?action.description():action.label());
                control.setAllCaps(false);
                if(!action.mark().isEmpty())SlintRender.icon(control,action.mark(),action.tint(),dp(18));
                control.setOnClickListener(v->{if(dialog!=null)dialog.dismiss();action.command().run();});
                body.addView(control);
            }
            show(label,body);
        };
        popup=SlintMapPopup.create(activity,dark,()->point,map,()->{},fallback);
        if(popup==null){fallback.run();return;}
        popupOwner=entry.id;
        popup.onDismiss(()->{
            popup=null;
            popupOwner=null;
        });
        popup.update(label,"",Color.parseColor(entry.record.optString("color")),String.join("\n",properties),attribution,
            actions,List.of(),false,List.of());
    }

    @FunctionalInterface private interface Job { void run() throws Exception; }

    private void work(Job job,Consumer<Boolean> done) {
        if (closed) return;
        jobsInFlight++;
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
                    jobsInFlight--;
                    if (closed) return;
                    int previousCount = count();
                    entries=Collections.unmodifiableList(new ArrayList<>(next));
                    migrated=state.optBoolean("migrated");
                    loading=false;loadError="";
                    reconcile();
                    if (previousCount != count() && changed != null) changed.run();
                    if(done!=null)done.accept(true);
                    else refreshOpenMenu();
                    refreshCatalogue();
                });
            } catch (Exception failure) {
                activity.runOnUiThread(()-> {
                    jobsInFlight--;
                    if (closed) return;
                    String message=failure.getMessage()==null?"Не удалось прочитать слой":failure.getMessage();
                    if(loading)loadError=message;
                    loading=false;
                    toast(message);
                    if(done!=null)done.accept(false);
                    else refreshOpenMenu();
                    refreshCatalogue();
                });
            }
        });
    }

    private int dp(int n){return Math.round(n*activity.getResources().getDisplayMetrics().density);}
    private LinearLayout column(){LinearLayout body=new LinearLayout(activity);body.setOrientation(LinearLayout.VERTICAL);body.setPadding(dp(16),0,dp(16),dp(12));return body;}
    private void label(LinearLayout body,String value) {
        if(value.trim().isEmpty()) return;
        TextView label=SlintRender.text(activity);
        label.setText(value);
        label.setTextSize(14);
        label.setTextColor(dark?0xffe3e8ef:0xff273140);
        label.setPadding(0,dp(7),0,dp(7));
        body.addView(label);
    }
    private Button button(LinearLayout body,String text){
        Button btn=SlintRender.button(activity);btn.setText(text);btn.setAllCaps(false);
        body.addView(btn);
        return btn;
    }
    private CheckBox toggle(LinearLayout body,String title,boolean checked){
        CheckBox sw=SlintRender.toggle(activity);sw.setText(title);sw.setChecked(checked);sw.setMinHeight(dp(48));
        sw.setTextColor(dark?Color.WHITE:Color.DKGRAY);body.addView(sw); return sw;
    }
    private SeekBar seek(LinearLayout body,int max,int value) {
        SeekBar slider=SlintRender.slider(activity);slider.setMax(max);slider.setProgress(value);body.addView(slider);return slider;
    }
    private void show(String title,LinearLayout body){show(title,body,null);}
    private SlintAlert show(String title,LinearLayout body,Runnable back) {
        if(closed||activity.isFinishing()||activity.isDestroyed())return null;
        closeDialog();
        ScrollView scroll=new ScrollView(activity){@Override protected void onMeasure(int width,int height){
            int max=Math.round(activity.getResources().getDisplayMetrics().heightPixels*.69f);
            super.onMeasure(width,MeasureSpec.makeMeasureSpec(Math.min(max,MeasureSpec.getSize(height)),MeasureSpec.AT_MOST));
        }};
        scroll.addView(body);
        SlintAlert.Builder builder=new SlintAlert.Builder(activity,dark).setTitle(title).setView(scroll);
        if(back==null)builder.setPositiveButton("Закрыть",null);
        else builder.setNegativeButton("Назад",(d,w)->returnFrom(d,back)).setOnCancelListener(d->returnFrom(d,back));
        SlintAlert next=builder.create();
        dialog=next;
        next.setOnDismissListener(d->{if(dialog==next){dialog=null;closeNested();}});
        next.show();
        return next;
    }
    private void showNested(SlintAlert.Builder builder) {
        closeNested();
        SlintAlert next=builder.create();
        nestedDialog=next;
        next.setOnDismissListener(d->{if(nestedDialog==next)nestedDialog=null;});
        next.show();
    }
    private void closeNested() {
        if(nestedDialog!=null){SlintAlert old=nestedDialog;nestedDialog=null;old.dismiss();}
    }
    private void closeDialog() {
        closeNested();
        if(dialog!=null){SlintAlert old=dialog;dialog=null;SlintMotion.replace(old);}
    }
    private void returnFrom(DialogInterface expected,Runnable back) {
        if(dialog!=expected)return;
        closeDialog();
        if(!closed&&resumed&&!activity.isFinishing()&&!activity.isDestroyed())back.run();
    }
    private void toast(String message){Toast.makeText(activity,message,Toast.LENGTH_LONG).show();}
}
