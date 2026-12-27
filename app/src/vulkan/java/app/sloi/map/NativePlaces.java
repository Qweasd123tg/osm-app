package app.sloi.map;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.Typeface;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

import org.json.JSONObject;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.FeatureCollection;
import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import static app.sloi.map.NativePlacesStore.*;
import static org.maplibre.android.style.expressions.Expression.get;
import static org.maplibre.android.style.layers.PropertyFactory.*;

final class NativePlaces {
    interface Actions {
        void origin(LatLng point);
        void destination(LatLng point);
        void journey(LatLng a, LatLng b, String mode);
        void line(String id, String name);
        default void journeyPreferences(JSONObject prefs) {}
        default JSONObject preferences() { return null; }
    }
    static final String LAYER = "native-bookmarks";
    private final Activity activity;
    private final MapLibreMap map;
    private final Actions actions;
    private final NativePlacesStore store;
    private final NativePlacesSearch search;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = PlaceSearchService.newSearchExecutor();
    private final float density;
    private AlertDialog dialog;
    private Style style;
    private GeoJsonSource source;
    private boolean dark, closed;
    private int revision, searchRevision;
    private Runnable pending;
    private final Set<String> images = new HashSet<>();
    private final HashMap<String, JSONObject> rendered = new HashMap<>();

    NativePlaces(Activity activity, MapLibreMap map, Actions actions) {
        this.activity = activity;
        this.map = map;
        this.actions = actions;
        density = activity.getResources().getDisplayMetrics().density;
        SharedPreferences prefs = activity.getSharedPreferences("extension-state", Activity.MODE_PRIVATE);
        store = new NativePlacesStore(new ExtensionStateStore.Backend() {
            @Override public String read(String key) { return prefs.getString(key, null); }
            @Override public boolean write(String key, String value) { return prefs.edit().putString(key, value).commit(); }
        });
        search = new NativePlacesSearch(activity);
    }
    void setOffline(OfflinePlaceStore offline, TransitPackStore pack) { search.offline(offline, pack); }
    void attach(Style value, boolean dark) {
        if (closed) return;
        this.dark = dark;
        if (style != value || source == null) {
            style = value;
            images.clear();
            source = new GeoJsonSource(LAYER);
            style.addSource(source);
            SymbolLayer layer = new SymbolLayer(LAYER, LAYER).withProperties(
                iconImage(get("sprite")), iconAnchor("bottom"), iconAllowOverlap(false),
                iconPitchAlignment("viewport"), iconRotationAlignment("viewport"),
                textField(get("label")), textFont(new String[]{"Noto Sans Regular"}), textSize(11f),
                textColor(dark ? "#d4e3ff" : "#203b67"), textHaloColor(dark ? "#20252d" : "#ffffff"),
                textHaloWidth(1.5f), textAnchor("top"), textOffset(new Float[]{0f, .1f}), textMaxWidth(10f));
            layer.setMinZoom(3f);
            style.addLayer(layer);
        }
        refresh();
    }
    void detach() {
        style = null;
        source = null;
        images.clear();
        rendered.clear();
        cancelSearch();
        dismiss();
    }
    void close() {
        closed = true;
        detach();
        search.close();
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }
    void refresh() {
        if (closed || source == null) return;
        if (activity instanceof NativeMapActivity screen) screen.controls().quickButtons();
        try {
            JSONObject snapshot = store.read(PLACES);
            List<Feature> features = new ArrayList<>();
            Set<String> usedImages = new HashSet<>();
            rendered.clear();
            for (JSONObject entry : rows(snapshot.optJSONArray("places"))) {
                if (visible(snapshot, entry)) addFeature(features, usedImages, snapshot, entry, entry, false, "");
            }
            for (JSONObject entry : store.journeys()) {
                if (!visible(snapshot, entry)) continue;
                JSONObject from = entry.optJSONObject("from"), to = entry.optJSONObject("to");
                if (from != null) addFeature(features, usedImages, snapshot, entry, from, true, ":a");
                if (to != null) addFeature(features, usedImages, snapshot, entry, to, true, ":b");
            }
            source.setGeoJson(FeatureCollection.fromFeatures(features));
            for (String image : new HashSet<>(images)) {
                if (!usedImages.contains(image)) { style.removeImage(image); images.remove(image); }
            }
        } catch (RuntimeException problem) {
            if (source != null) source.setGeoJson(FeatureCollection.fromFeatures(new ArrayList<Feature>()));
            notifyMessage("Не удалось прочитать закладки");
        }
    }
    private void addFeature(List<Feature> features, Set<String> usedImages, JSONObject doc, JSONObject item,
            JSONObject coordinate, boolean journey, String suffix) {
        double lat = coordinate.optDouble("latitude"), lon = coordinate.optDouble("longitude");
        if (!(Math.abs(lat) <= 85 && Math.abs(lon) <= 180)) return;
        String id = (journey ? "j:" : "p:") + item.optString("id") + suffix;
        String text = glyph(item, journey), color = color(doc, item), sprite = "sloi-bookmark-" + color + "-" + text;
        if (!images.contains(sprite)) {
            Bitmap bitmap = marker(text, color);
            style.addImage(sprite, bitmap);
            images.add(sprite);
        }
        usedImages.add(sprite);
        Feature feature = Feature.fromGeometry(Point.fromLngLat(lon, lat));
        feature.addStringProperty("id", id);
        feature.addStringProperty("sprite", sprite);
        feature.addStringProperty("label", item.optString("name") + (suffix.equals(":a") ? " · А" : suffix.equals(":b") ? " · Б" : ""));
        features.add(feature);
        rendered.put(id, item);
    }
    private Bitmap marker(String glyph, String color) {
        int px = dp(42);
        Bitmap image = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        image.setDensity(activity.getResources().getDisplayMetrics().densityDpi);
        Canvas canvas = new Canvas(image);
        canvas.scale(px / 42f, px / 42f);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(dark ? 0xff1d232b : Color.WHITE);
        canvas.drawRoundRect(new RectF(1, 1, 41, 37), 13, 13, paint);
        int fill = Color.parseColor(color);
        paint.setColor(fill);
        canvas.drawRoundRect(new RectF(2.5f, 2.5f, 39.5f, 35.5f), 12, 12, paint);
        paint.setColor(Color.WHITE);
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(19);
        while (paint.measureText(glyph) > 32 && paint.getTextSize() > 7) paint.setTextSize(paint.getTextSize() - 1);
        canvas.drawText(glyph, 21, 19 - (paint.ascent() + paint.descent()) / 2, paint);
        return image;
    }
    boolean tap(LatLng point) {
        if (source == null || map.getStyle() != style || closed) return false;
        PointF screen = map.getProjection().toScreenLocation(point);
        for (Feature feature : map.queryRenderedFeatures(new RectF(screen.x - dp(8), screen.y - dp(8), screen.x + dp(8), screen.y + dp(8)), LAYER)) {
            if (!feature.hasProperty("id")) continue;
            String id = feature.getStringProperty("id");
            JSONObject item = rendered.get(id);
            if (item != null) { saved(item, id.startsWith("j:")); return true; }
        }
        return false;
    }

    List<LabControls.Choice> quick() {
        List<LabControls.Choice> items = new java.util.ArrayList<>();
        try {
            for (JSONObject p : store.places()) if (p.optBoolean("pinned"))
                items.add(new LabControls.Choice(p.optString("name"), false, () -> saved(p, false)));
            for (JSONObject p : store.journeys()) if (p.optBoolean("pinned"))
                items.add(new LabControls.Choice(p.optString("name"), false, () -> openJourney(p)));
        } catch (RuntimeException ignored) { /* Corrupt records remain untouched. */ }
        return items;
    }
    void search() { search(""); }
    void search(String query) {
        if (closed) return;
        LinearLayout content = column();
        EditText field = edit("Адрес, остановка, название или №", query, 160);
        field.setSingleLine();
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        content.addView(field);
        TextView status = text("", 13);
        content.addView(status);
        LinearLayout list = column();
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(false);
        scroll.addView(list);
        content.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));
        AlertDialog current = show("Поиск", content);
        Runnable update = () -> schedule(field.getText().toString().trim(), list, status, current);
        field.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) { update.run(); }
            public void afterTextChanged(Editable e) {}
        });
        field.setOnEditorActionListener((v, action, event) -> { update.run(); return true; });
        update.run();
    }
    private void schedule(String query, LinearLayout list, TextView status, AlertDialog current) {
        cancelSearch();
        list.removeAllViews();
        if (query.length() < 2 && NativePlacesSearch.routeQuery(query) == null) {
            status.setText("Недавние запросы");
            for (JSONObject row : store.history()) addRow(list, row.optString("title"), row.optString("query"), () -> history(row));
            if (list.getChildCount() == 0) status.setText("Введите адрес или номер маршрута");
            return;
        }
        status.setText("Поиск…");
        int request = searchRevision;
        var camera = map.getCameraPosition();
        LatLng center = camera.target == null ? new LatLng(59.934, 30.335) : camera.target;
        pending = () -> worker.execute(() -> {
            try {
                List<NativePlacesSearch.Hit> found = search.search(query, center.getLatitude(), center.getLongitude(), camera.zoom);
                main.post(() -> {
                    if (!active(current, request)) return;
                    status.setText(found.isEmpty() ? "Ничего не найдено" : "");
                    list.removeAllViews();
                    for (NativePlacesSearch.Hit hit : found) addRow(list, hit.title(), hit.subtitle(), () -> select(query, hit));
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (active(current, request)) status.setText("Поиск недоступен. Уточните запрос или проверьте сеть.");
                });
            }
        });
        main.postDelayed(pending, 350);
    }
    private boolean active(AlertDialog current, int request) {
        return !closed && dialog == current && current.isShowing() && request == searchRevision;
    }
    private void cancelSearch() {
        searchRevision++;
        if (pending != null) main.removeCallbacks(pending);
        pending = null;
        search.cancel();
    }
    private void select(String query, NativePlacesSearch.Hit hit) {
        store.remember(hit.history(query));
        dismiss();
        if (hit.route()) actions.line(hit.id(), hit.title());
        else {
            LatLng point = new LatLng(hit.latitude(), hit.longitude());
            center(point);
            details(point, hit.title(), hit.subtitle());
        }
    }
    private void history(JSONObject row) {
        String kind = row.optString("kind");
        if ("transport".equals(kind) && row.has("routeId")) {
            dismiss();
            actions.line(row.optString("routeId"), row.optString("title"));
        } else if ("place".equals(kind)) {
            LatLng point = point(row);
            dismiss();
            center(point);
            details(point, row.optString("title"), NativePlacesSearch.coordinateLabel(point.getLatitude(), point.getLongitude()));
        } else search(row.optString("query"));
    }
    private void center(LatLng point) {
        map.animateCamera(CameraUpdateFactory.newLatLngZoom(point, Math.max(15, map.getCameraPosition().zoom)), 350);
    }
    void place(LatLng point) {
        if (Math.abs(point.getLatitude()) > 85) return;
        details(point, "Точка на карте", NativePlacesSearch.coordinateLabel(point.getLatitude(), point.getLongitude()));
    }
    private void details(LatLng point, String name, String subtitle) {
        LinearLayout content = column();
        content.addView(text(subtitle, 14));
        addRow(content, "Маршрут отсюда", "", () -> { dismiss(); actions.origin(point); });
        addRow(content, "Маршрут сюда", "", () -> { dismiss(); actions.destination(point); });
        addRow(content, "Сохранить место", "", () -> {
            dismiss();
            editor(object("id", id(), "role", "favorite", "name", clip(name,80), "address", clip(subtitle,240),
                "latitude", point.getLatitude(), "longitude", point.getLongitude(), "categoryId", "", "pinned", false), false, false);
        });
        addRow(content, "Поделиться", "", () -> share(name, point));
        show(name, content);
    }
    void saveJourney(LatLng a, LatLng b, String mode) {
        if (b == null) return;
        String wire = "bike".equals(mode) ? "bicycle" : mode;
        if (!Arrays.asList("walk","bicycle","transit").contains(wire)) return;
        Object from = a == null ? JSONObject.NULL : endpoint(a);
        JSONObject preferences = actions.preferences();
        if (preferences == null) preferences = object("directOnly",false,"sort","recommended",
            "transportTypes",new org.json.JSONArray(Arrays.asList("bus","tram","trolley","subway")));
        if (!"transit".equals(wire)) preferences.remove("localOnly");
        JSONObject draft = object("id",id(),"name","Маршрут", "categoryId","", "pinned",false,"from",from,
            "to",endpoint(b),"mode",wire,"preferences",preferences);
        try {
            for (JSONObject item : store.journeys()) {
                if (wire.equals(item.optString("mode")) && equalPoint(a,item.optJSONObject("from"))
                    && equalPoint(b,item.optJSONObject("to")) && preferences.toString().equals(item.optJSONObject("preferences").toString())) {
                    editor(item,true,true);
                    return;
                }
            }
        } catch (RuntimeException ignored) {}
        editor(draft,true,false);
    }
    private static boolean equalPoint(LatLng a, JSONObject b) {
        if (a == null) return b == null;
        return b != null && Math.abs(a.getLatitude() - b.optDouble("latitude")) < .000005
            && Math.abs(a.getLongitude() - b.optDouble("longitude")) < .000005;
    }
    private static JSONObject endpoint(LatLng point) {
        return object("latitude",point.getLatitude(),"longitude",point.getLongitude(),
            "name",NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude()));
    }
    private static LatLng point(JSONObject value) { return value == null ? null : new LatLng(value.optDouble("latitude"),value.optDouble("longitude")); }
    private static String mode(String wire) {
        return switch (wire) { case "walk" -> "Пешком"; case "bicycle" -> "Велосипед"; default -> "Транспорт"; };
    }
    private void openJourney(JSONObject entry) {
        dismiss();
        actions.journeyPreferences(entry.optJSONObject("preferences"));
        actions.journey(point(entry.optJSONObject("from")), point(entry.optJSONObject("to")),
            "bicycle".equals(entry.optString("mode")) ? "bike" : entry.optString("mode"));
    }
    void bookmarks() {
        if (closed) return;
        try {
            JSONObject snapshot = store.read(PLACES);
            List<JSONObject> groups = store.categories(), places = store.places(), journeys = store.journeys();
            LinearLayout content = column();
            addRow(content, "Категории и видимость", "", this::categories);
            ScrollView scroll = new ScrollView(activity);
            LinearLayout list = column();
            scroll.addView(list);
            content.addView(scroll,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,dp(410)));
            for (JSONObject entry : places) {
                JSONObject group = find(groups,entry.optString("categoryId"));
                String subtitle = (group == null ? "" : group.optString("name") + " · ") + entry.optString("address");
                addRow(list,glyph(entry,false) + "   " + entry.optString("name"),subtitle,() -> saved(entry,false));
            }
            for (JSONObject entry : journeys) {
                JSONObject group = find(groups,entry.optString("categoryId"));
                addRow(list,glyph(entry,true) + "   " + entry.optString("name"),mode(entry.optString("mode")) +
                    (group == null ? "" : " · " + group.optString("name")),() -> saved(entry,true));
            }
            if (places.isEmpty() && journeys.isEmpty()) list.addView(text("Сохранённых мест и маршрутов пока нет",14));
            show("Закладки",content);
        } catch (RuntimeException e) { notifyMessage("Не удалось прочитать закладки"); }
    }
    private void saved(JSONObject entry, boolean journey) {
        LinearLayout content = column();
        if (journey) {
            content.addView(text(mode(entry.optString("mode")),14));
            addRow(content,"Построить маршрут","",() -> openJourney(entry));
            addRow(content,"Поделиться точками","",() -> shareJourney(entry));
        } else {
            LatLng point = point(entry);
            content.addView(text(entry.optString("address"),14));
            addRow(content,"Показать на карте","",() -> { dismiss(); center(point); });
            addRow(content,"Маршрут отсюда","",() -> { dismiss(); actions.origin(point); });
            addRow(content,"Маршрут сюда","",() -> { dismiss(); actions.destination(point); });
            addRow(content,"Поделиться","",() -> share(entry.optString("name"),point));
        }
        addRow(content,"Изменить","Цвет, значок, название и категория",() -> editor(entry,journey,true));
        addRow(content,"Удалить","",() -> {
            dismiss();
            new AlertDialog.Builder(activity).setTitle("Удалить «" + entry.optString("name") + "»?")
                .setNegativeButton("Отмена",null).setPositiveButton("Удалить",(d,w) -> change(() -> store.remove(entry.optString("id"),journey))).show();
        });
        show(entry.optString("name"),content);
    }
    private void categories() {
        try {
            JSONObject snapshot = store.read(PLACES);
            LinearLayout content = column();
            Switch visible = new Switch(activity);
            visible.setText("Показывать закладки на карте");
            visible.setChecked(snapshot.optBoolean("mapEnabled",true));
            visible.setOnCheckedChangeListener((v,checked) -> change(() -> store.mapEnabled(checked)));
            content.addView(visible);
            addRow(content,"Создать категорию","",() -> categoryEditor(id(),"",COLORS[0],true));
            JSONObject base = snapshot.optJSONObject("uncategorized");
            addRow(content,"Без категории","",() -> categoryEditor("","Без категории",base == null ? COLORS[0] : base.optString("color",COLORS[0]),base == null || base.optBoolean("visible",true)));
            for (JSONObject group : rows(snapshot.optJSONArray("categories"))) addRow(content,group.optString("name"),
                group.optBoolean("visible",true) ? "Видна на карте" : "Скрыта",
                () -> categoryEditor(group.optString("id"),group.optString("name"),group.optString("color",COLORS[0]),group.optBoolean("visible",true)));
            ScrollView scroll = new ScrollView(activity);
            scroll.addView(content);
            show("Категории",scroll);
        } catch (RuntimeException e) { notifyMessage("Не удалось прочитать категории"); }
    }
    private void categoryEditor(String id, String title, String color, boolean visible) {
        LinearLayout content = column();
        EditText name = edit("Название",title,48);
        if (!id.isEmpty()) content.addView(name);
        Spinner colors = spinner(COLOR_NAMES,Math.max(0,Arrays.asList(COLORS).indexOf(color)));
        content.addView(text("Цвет",13));
        content.addView(colors);
        CheckBox show = new CheckBox(activity);
        show.setText("Видна на карте"); show.setChecked(visible); content.addView(show);
        editDialog("Категория",content,() -> {
            String value = id.isEmpty() ? "Без категории" : clip(name.getText().toString(),48);
            if (value.isEmpty()) throw new IllegalArgumentException("Введите название");
            store.category(id,value,COLORS[colors.getSelectedItemPosition()],show.isChecked());
            refresh();
        }, this::categories);
    }
    private void editor(JSONObject old, boolean journey, boolean existing) {
        try {
            LinearLayout content = column();
            EditText name = edit("Название",old.optString("name"),journey ? 100 : 80);
            content.addView(name);
            String[] roles = {"Закладка","Дом","Работа"};
            String[] roleValues = {"favorite","home","work"};
            Spinner role = spinner(roles,Math.max(0,Arrays.asList(roleValues).indexOf(old.optString("role"))));
            if (!journey) { content.addView(text("Тип места",13)); content.addView(role); }
            List<JSONObject> categories = store.categories();
            String[] names = new String[categories.size()+2];
            names[0] = "Без категории";
            int selected = 0;
            for (int i=0;i<categories.size();i++) {
                JSONObject group=categories.get(i); names[i+1]=group.optString("name");
                if (group.optString("id").equals(old.optString("categoryId"))) selected=i+1;
            }
            names[names.length-1]="Новая категория";
            Spinner group = spinner(names,selected);
            EditText newGroup = edit("Название новой категории","",48);
            newGroup.setVisibility(View.GONE);
            content.addView(text("Категория",13)); content.addView(group); content.addView(newGroup);
            group.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                public void onItemSelected(AdapterView<?> p,View v,int position,long id) {newGroup.setVisibility(position==names.length-1?View.VISIBLE:View.GONE);}
                public void onNothingSelected(AdapterView<?> p) {}
            });
            JSONObject marker = old.optJSONObject("marker");
            String[] iconNames = new String[ICON_NAMES.length + 1]; iconNames[0]="Автоматически";
            System.arraycopy(ICON_NAMES,0,iconNames,1,ICON_NAMES.length);
            Spinner icon = spinner(iconNames,marker==null?0:Math.max(0,Arrays.asList(ICONS).indexOf(marker.optString("icon"))+1));
            content.addView(text("Значок",13)); content.addView(icon);
            EditText custom=edit("Текст или эмодзи, до 4 символов",marker==null?"":marker.optString("text"),128);
            content.addView(custom);
            String[] palette=new String[COLOR_NAMES.length+1]; palette[0]="Из категории";
            System.arraycopy(COLOR_NAMES,0,palette,1,COLOR_NAMES.length);
            Spinner colors=spinner(palette,marker==null?0:Math.max(0,Arrays.asList(COLORS).indexOf(marker.optString("color"))+1));
            content.addView(text("Цвет",13)); content.addView(colors);
            CheckBox pin=new CheckBox(activity); pin.setText("На главный экран"); pin.setChecked(old.optBoolean("pinned"));
            content.addView(pin);
            ScrollView scroll=new ScrollView(activity); scroll.addView(content);
            editDialog(existing?"Изменить закладку":"Новая закладка",scroll,() -> {
                String title=clip(name.getText().toString(),journey?100:80);
                if (title.isEmpty()) throw new IllegalArgumentException("Введите название");
                int index=group.getSelectedItemPosition();
                String category="";
                if (index==names.length-1) {
                    String categoryName=clip(newGroup.getText().toString(),48);
                    if (categoryName.isEmpty()) throw new IllegalArgumentException("Введите название категории");
                    category=id();
                    store.category(category,categoryName,COLORS[categories.size()%COLORS.length],true);
                } else if(index>0) category=categories.get(index-1).optString("id");
                JSONObject item;
                try {item=new JSONObject(old.toString());} catch(Exception malformed){throw new IllegalArgumentException(malformed);}
                String roleValue=roleValues[role.getSelectedItemPosition()];
                if(!journey) {
                    put(item,"role",roleValue);
                    if("home".equals(roleValue)) title="Дом";
                    if("work".equals(roleValue)) title="Работа";
                }
                put(item,"name",title); put(item,"categoryId",category); put(item,"pinned",pin.isChecked());
                JSONObject symbol=new JSONObject();
                String label=cleanMarker(custom.getText().toString());
                if(!label.isEmpty()) put(symbol,"text",label);
                else if(icon.getSelectedItemPosition()>0) put(symbol,"icon",ICONS[icon.getSelectedItemPosition()-1]);
                if(colors.getSelectedItemPosition()>0) put(symbol,"color",COLORS[colors.getSelectedItemPosition()-1]);
                if(symbol.length()>0) put(item,"marker",symbol); else item.remove("marker");
                store.save(item,journey); refresh();
                notifyMessage("Сохранено");
            },null);
        } catch(RuntimeException error) {notifyMessage("Не удалось открыть закладку");}
    }
    private void change(Runnable action) {
        try {action.run();refresh();}
        catch(RuntimeException error){notifyMessage(error.getMessage()==null?"Не удалось сохранить":error.getMessage());}
    }
    private void share(String title,LatLng point) {
        send(title+"\n"+link(point));
    }
    private void shareJourney(JSONObject entry) {
        LatLng from=point(entry.optJSONObject("from")),to=point(entry.optJSONObject("to"));
        send(entry.optString("name")+"\n"+(from==null?"Моё место":link(from))+"\n"+link(to));
    }
    private static String link(LatLng point) {
        return "https://www.openstreetmap.org/?mlat="+point.getLatitude()+"&mlon="+point.getLongitude()+"#map=17/"+point.getLatitude()+"/"+point.getLongitude();
    }
    private void send(String text) {
        Intent intent=new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,text);
        try {activity.startActivity(Intent.createChooser(intent,"Поделиться"));} catch(RuntimeException e){notifyMessage("Не удалось поделиться");}
    }
    private void notifyMessage(String message){if(!closed) Toast.makeText(activity,message,Toast.LENGTH_SHORT).show();}
    private int dp(float value){return Math.round(density*value);}
    private LinearLayout column(){LinearLayout view=new LinearLayout(activity);view.setOrientation(LinearLayout.VERTICAL);return view;}
    private TextView text(String value,float size){
        TextView label=new TextView(activity);label.setText(value);label.setTextSize(size);
        label.setTextColor(dark?0xffe5e9f0:0xff202934); label.setPadding(dp(4),dp(4),dp(4),dp(4));return label;
    }
    private EditText edit(String hint,String value,int max){
        EditText field=new EditText(activity);field.setHint(hint);field.setText(value);field.setTextSize(16);
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(max)});
        return field;
    }
    private Spinner spinner(String[] rows,int selection){
        Spinner spinner=new Spinner(activity);
        ArrayAdapter<String> adapter=new ArrayAdapter<>(activity,android.R.layout.simple_spinner_dropdown_item,rows);
        spinner.setAdapter(adapter);spinner.setSelection(selection);return spinner;
    }
    private void addRow(LinearLayout list,String title,String subtitle,Runnable action){
        LinearLayout row=column();row.setPadding(dp(12),dp(10),dp(12),dp(10));
        GradientDrawable bg=new GradientDrawable();bg.setCornerRadius(dp(14));bg.setColor(dark?0xff303944:0xffedf1f8);
        row.setBackground(bg);
        TextView main=text(title,16);main.setTypeface(Typeface.DEFAULT,Typeface.BOLD);row.addView(main);
        if(!subtitle.isEmpty()){TextView sub=text(subtitle,12);sub.setTextColor(dark?0xffc3cedc:0xff526174);row.addView(sub);}
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        layout.bottomMargin=dp(6);list.addView(row,layout);row.setOnClickListener(v -> action.run());row.setFocusable(true);
    }
    private void dismiss(){revision++;cancelSearch();if(dialog!=null){AlertDialog prior=dialog;dialog=null;prior.dismiss();}}
    private AlertDialog.Builder builder(String title,View view){
        dismiss();
        LinearLayout wrapper=column();wrapper.setPadding(dp(18),dp(8),dp(18),dp(8));wrapper.addView(view);
        return new AlertDialog.Builder(activity,dark?android.R.style.Theme_Material_Dialog_Alert:android.R.style.Theme_Material_Light_Dialog_Alert).setTitle(title).setView(wrapper);
    }
    private AlertDialog show(String title,View view){
        return own(builder(title,view).setNegativeButton("Закрыть",null).create());
    }
    private AlertDialog own(AlertDialog next){
        dialog=next;
        next.setOnDismissListener(v -> {if(dialog==next){dialog=null;cancelSearch();}});
        NativeSheet.present(activity,next,dark);return next;
    }
    private void editDialog(String title,View view,Runnable save,Runnable after){
        AlertDialog next=own(builder(title,view).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",null).create());
        next.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try{save.run();next.dismiss();if(after!=null)after.run();}
            catch(RuntimeException error){notifyMessage(error.getMessage()==null?"Не удалось сохранить":error.getMessage());}
        });
    }
}
