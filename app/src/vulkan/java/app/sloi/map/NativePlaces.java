package app.sloi.map;

import android.app.Activity;
import android.widget.CheckBox;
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
import android.view.Gravity;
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
        void origin(java.util.function.Consumer<LatLng> callback);
        void locate();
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
    private SlintAlert dialog;
    private boolean editingEndpoint;
    private FrameLayout picker;
    private SearchMode pickingMode;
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
        closeMapPick();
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
    private record SearchMode(String title, String role, java.util.function.BiConsumer<LatLng,String> point) {
        boolean placesOnly() { return point != null || role != null; }
    }

    List<JSONObject> recentTransport() {
        List<JSONObject> recent = new ArrayList<>();
        for (JSONObject entry : store.history()) {
            if ("transport".equals(entry.optString("kind")) && entry.has("routeId")) recent.add(entry);
            if (recent.size() == 6) break;
        }
        return recent;
    }
    void openRecentTransport(JSONObject entry) { history(entry,new SearchMode("Поиск",null,null)); }
    void transportSearch() { openSearch("",0,new SearchMode("Номер маршрута или остановка",null,null)); }
    void search() { search(""); }
    void search(String query) { openSearch(query, 0, new SearchMode("Поиск", null, null)); }
    void pickPoint(boolean origin,java.util.function.BiConsumer<LatLng,String> selected) {
        pickOnMap(new SearchMode(origin?"Откуда":"Куда",null,selected));
    }
    void searchPoint(boolean origin, java.util.function.BiConsumer<LatLng,String> selected) {
        dismiss();
        SearchMode mode=new SearchMode(origin?"Откуда":"Куда",null,selected);
        if (!(activity instanceof NativeMapActivity screen)) { openSearch("",0,mode);return; }
        EditText field=edit(mode.title,"",160);
        field.setSingleLine(true);
        field.setBackground(null);
        field.setMinHeight(0);
        field.setTextSize(14);
        field.setPadding(dp(8),0,dp(2),0);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        LinearLayout box=column(),list=column();
        TextView status=text("",13);
        status.setPadding(dp(10),dp(8),dp(10),dp(8));
        box.addView(status);
        box.addView(list);
        Runnable update=()->{
            if(!editingEndpoint)return;
            cancelSearch();
            list.removeAllViews();
            status.setVisibility(View.GONE);
            String q=field.getText().toString().trim();
            if(q.isEmpty()){
                int count=0;
                for(JSONObject entry:store.places()){
                    if(count++==4)break;
                    searchRow(list,"⌖",entry.optString("name"),entry.optString("address"),
                        ()->pickSaved(entry,mode),null,null);
                }
                for(JSONObject item:store.history()){
                    if(count>=6)break;
                    if(!"place".equals(item.optString("kind")))continue;
                    searchRow(list,"◷",item.optString("title"),item.optString("query"),
                        ()->history(item,mode),null,null);
                    count++;
                }
            } else schedule(q,list,status,null,mode);
        };
        editingEndpoint=screen.controls().editEndpoint(origin,field,box,()->{
            editingEndpoint=false;
            cancelSearch();
        });
        if(!editingEndpoint){openSearch("",0,mode);return;}
        field.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(android.text.Editable e){update.run();}
        });
        field.setOnEditorActionListener((v,id,e)->{
            if(id!=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)return false;
            if(list.getChildCount()>0)list.getChildAt(0).performClick();
            return true;
        });
        update.run();
    }
    private boolean endPointSearch(){
        return editingEndpoint && activity instanceof NativeMapActivity screen && screen.controls().finishInput();
    }

    private void openSearch(String query, int startTab, SearchMode mode) {
        if (closed) return;
        dismiss();
        LinearLayout content = column();
        int muted = dark ? 0xffb6c2d7 : 0xff536276;
        int accent = dark ? 0xffb6ceff : 0xff2457bb;
        int soft = dark ? 0xff303944 : 0xffedf1f8;
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);

        Button close = iconControl("BACK", "Закрыть поиск",dark?0xffe5e9f0:0xff202934,this::dismiss);
        header.addView(close, dp(40), dp(48));
        LinearLayout fieldBar = new LinearLayout(activity);
        fieldBar.setGravity(Gravity.CENTER_VERTICAL);
        fieldBar.setBackground(round(dark?0xff303944:0xffe6eaf1, 24));
        TextView searchIcon = SlintRender.text(activity);
        searchIcon.setGravity(Gravity.CENTER);
        searchIcon.setPadding(dp(11),0,0,0);
        SlintRender.icon(searchIcon,"SEARCH",muted,dp(19));
        searchIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        fieldBar.addView(searchIcon,dp(37),dp(48));
        String placeholder = mode.title;
        if ("home".equals(mode.role)) placeholder = "Адрес дома";
        else if ("work".equals(mode.role)) placeholder = "Адрес работы";
        else if ("favorite".equals(mode.role)) placeholder = "Добавить место";
        EditText field = edit(placeholder, query, 160);
        field.setSingleLine(true);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        field.setPadding(0, 0, dp(4), 0);
        field.setBackgroundColor(Color.TRANSPARENT);
        fieldBar.addView(field, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button clear = iconControl("CLOSE", "Очистить поиск", accent, () -> field.setText(""));
        fieldBar.addView(clear, dp(38), dp(44));
        header.addView(fieldBar, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button location = iconControl("LOCATION", "Моё место", accent, () -> {
            dismiss();
            if (mode.point != null) actions.origin(point -> mode.point.accept(point, "Моё место"));
            else if (mode.role != null) actions.origin(point ->
                editPicked(point, "Моё место", NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude()), mode.role));
            else actions.locate();
        });
        header.addView(location, dp(44), dp(48));
        content.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,dp(52)));

        LinearLayout tabs = new LinearLayout(activity);
        Button[] tabButtons = new Button[3];
        View[] tabIndicators = new View[3];
        String[] tabNames = {"Поиск", "Закладки", "История"};
        for (int i = 0; i < tabNames.length; i++) {
            LinearLayout tab = column();
            Button button = SlintRender.button(activity);
            button.setText(tabNames[i]);
            button.setTextSize(14);
            button.setAllCaps(false);
            button.setPadding(0,0,0,0);
            button.setMinWidth(0);
            button.setMinimumWidth(0);
            button.setBackgroundColor(Color.TRANSPARENT);
            button.setGravity(Gravity.CENTER);
            button.setElevation(0);
            button.setStateListAnimator(null);
            tab.addView(button,ViewGroup.LayoutParams.MATCH_PARENT,dp(42));
            View indicator = new View(activity);
            LinearLayout.LayoutParams indicatorLayout = new LinearLayout.LayoutParams(dp(70),dp(3));
            indicatorLayout.gravity = Gravity.CENTER_HORIZONTAL;
            tab.addView(indicator,indicatorLayout);
            tabButtons[i] = button;
            tabIndicators[i] = indicator;
            tabs.addView(tab,new LinearLayout.LayoutParams(0,dp(45),1));
        }
        LinearLayout.LayoutParams tabLayout=new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,dp(45));
        tabLayout.topMargin=dp(4);
        content.addView(tabs,tabLayout);
        View divider = new View(activity);
        divider.setBackgroundColor(soft);
        content.addView(divider,ViewGroup.LayoutParams.MATCH_PARENT,dp(1));

        LinearLayout fieldBody = column();
        TextView status = text("",13);
        status.setTextColor(muted);
        status.setVisibility(View.GONE);
        fieldBody.addView(status);
        LinearLayout list = column();
        fieldBody.addView(list);
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.addView(fieldBody,ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        FrameLayout bodyHost = new FrameLayout(activity);
        bodyHost.addView(scroll,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout savedScreen = column();
        savedScreen.setVisibility(View.GONE);
        bodyHost.addView(savedScreen,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(bodyHost,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,0,1));
        SlintAlert current = own(new SlintAlert.Builder(activity,dark).setTitle(mode.title)
            .setView(content).setFullScreen(true).setScrollContent(false).create());

        int[] activeTab = {startTab};
        Runnable refresh = () -> {
            clear.setVisibility(field.length() > 0 ? View.VISIBLE : View.GONE);
            cancelSearch();
            list.removeAllViews();
            status.setText("");
            status.setVisibility(View.GONE);
            for (int i = 0; i < tabs.getChildCount(); i++) {
                boolean chosen = i == activeTab[0];
                tabButtons[i].setTextColor(chosen ? accent : muted);
                tabButtons[i].setSelected(chosen);
                tabIndicators[i].setBackground(round(chosen ? accent : Color.TRANSPARENT,2));
            }
            scroll.setVisibility(activeTab[0] == 1 ? View.GONE : View.VISIBLE);
            savedScreen.setVisibility(activeTab[0] == 1 ? View.VISIBLE : View.GONE);
            savedScreen.removeAllViews();
            if (activeTab[0] == 0) {
                schedule(field.getText().toString().trim(),list,status,current,mode);
            } else if (activeTab[0] == 1) {
                renderSaved(savedScreen,mode);
            } else {
                renderHistory(list,mode,true);
            }
            scroll.scrollTo(0,0);
        };
        for (int i = 0; i < tabButtons.length; i++) {
            final int tab = i;
            tabButtons[i].setOnClickListener(view -> {
                activeTab[0] = tab;
                if (tab != 0) {
                    field.clearFocus();
                    android.view.inputmethod.InputMethodManager ime =
                        activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
                    if (ime != null) ime.hideSoftInputFromWindow(field.getWindowToken(),0);
                }
                refresh.run();
            });
        }
        field.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                activeTab[0] = 0;
                refresh.run();
            }
            public void afterTextChanged(Editable e) {}
        });
        field.setOnFocusChangeListener((view,focused) -> {
            if (focused && activeTab[0] != 0) {
                activeTab[0] = 0;
                refresh.run();
            }
        });
        field.setOnEditorActionListener((v, action, event) -> { refresh.run(); return true; });
        refresh.run();
        if (startTab == 0) {
            android.view.Window window=current.getWindow();
            if(window!=null)window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                |android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            field.requestFocus();
            field.setSelection(field.length());
            field.postDelayed(()->{
                if(closed||dialog!=current||!current.isShowing()||!field.hasFocus()||activeTab[0]!=0)return;
                android.view.inputmethod.InputMethodManager keyboard=
                    activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
                if(keyboard!=null)keyboard.showSoftInput(field,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            },100);
        }
    }

    private void schedule(String query, LinearLayout list, TextView status, SlintAlert current, SearchMode mode) {
        if (query.length() < 2 && NativePlacesSearch.routeQuery(query) == null) {
            renderShortcuts(list,mode);
            renderHistory(list,mode,false);
            return;
        }
        status.setText("Поиск…");
        status.setVisibility(View.VISIBLE);
        int request = searchRevision;
        var camera = map.getCameraPosition();
        LatLng center = camera.target == null ? new LatLng(59.934, 30.335) : camera.target;
        pending = () -> worker.execute(() -> {
            try {
                List<NativePlacesSearch.Hit> found = search.search(query, center.getLatitude(), center.getLongitude(), camera.zoom);
                main.post(() -> {
                    if (!active(current, request)) return;
                    list.removeAllViews();
                    int count = 0;
                    for (NativePlacesSearch.Hit hit : found) {
                        if (mode.placesOnly() && hit.route()) continue;
                        searchRow(list, hit.route() ? "↔" : "⌖", hit.title(), hit.subtitle(),
                            () -> select(query, hit, mode), null, null);
                        count++;
                    }
                    status.setText(count == 0 ? "Ничего не найдено" : "");
                    status.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (active(current, request)) status.setText("Поиск недоступен. Уточните запрос или проверьте сеть.");
                });
            }
        });
        main.postDelayed(pending, 350);
    }

    private void renderShortcuts(LinearLayout list,SearchMode mode) {
        if (!mode.placesOnly()) {
            LinearLayout shortcuts = new LinearLayout(activity);
            shortcuts.setPadding(0,dp(14),0,0);
            List<JSONObject> places = store.places();
            for (String role : Arrays.asList("home","work")) {
                JSONObject saved = null;
                for (JSONObject candidate : places) if (role.equals(candidate.optString("role"))) {
                    saved = candidate;
                    break;
                }
                JSONObject target = saved;
                String label = role.equals("home") ? "Дом" : "Работа";
                Button button = actionButton(label + (target == null ? "  +" : ""), () -> {
                    if (target == null) openSearch("",0,new SearchMode(label,role,null));
                    else pickSaved(target,mode);
                });
                SlintRender.icon(button,role.equals("home")?"HOME":"WORK",dark?0xffc1d4ff:0xff2457bb,dp(18));
                button.setTextColor(dark?0xffe5e9f0:0xff202934);
                button.setGravity(Gravity.CENTER);
                button.setCompoundDrawablePadding(dp(5));
                LinearLayout.LayoutParams chip = new LinearLayout.LayoutParams(0,dp(44),1);
                chip.rightMargin = dp(6);
                shortcuts.addView(button,chip);
            }
            Button mapButton = actionButton("На карте", () -> pickOnMap(mode));
            SlintRender.icon(mapButton,"MAP",dark?0xffc1d4ff:0xff2457bb,dp(18));
            mapButton.setTextColor(dark?0xffe5e9f0:0xff202934);
            mapButton.setGravity(Gravity.CENTER);
            mapButton.setCompoundDrawablePadding(dp(5));
            shortcuts.addView(mapButton,new LinearLayout.LayoutParams(0,dp(44),1));
            list.addView(shortcuts);
        } else {
            list.addView(actionButton("Указать на карте", () -> pickOnMap(mode)));
        }
    }

    private void renderHistory(LinearLayout list,SearchMode mode,boolean full) {
        List<JSONObject> entries = new ArrayList<>();
        for (JSONObject entry : store.history()) {
            if (!mode.placesOnly() || "place".equals(entry.optString("kind"))) entries.add(entry);
        }
        if (full && !entries.isEmpty()) {
            list.addView(actionButton("Очистить историю", () -> new SlintAlert.Builder(activity,dark)
                .setTitle("Очистить историю поиска?").setNegativeButton("Отмена",null)
                .setPositiveButton("Очистить",(d,w) -> {
                    if (!store.clearHistory()) notifyMessage("Не удалось очистить историю");
                    list.removeAllViews();
                    renderHistory(list,mode,true);
                }).show()));
        }
        if (entries.isEmpty()) {
            if (full) list.addView(text("История пока пуста",14));
            return;
        }
        if (!full) list.addView(text("Недавние",12));
        int limit = full ? entries.size() : Math.min(entries.size(),5);
        for (int i = 0; i < limit; i++) {
            JSONObject entry = entries.get(i);
            searchRow(list,"◷",entry.optString("title"),entry.optString("query"),
                () -> history(entry,mode),null,full ? () -> {
                    if (!store.removeHistory(entry)) notifyMessage("Не удалось удалить запрос");
                    list.removeAllViews();
                    renderHistory(list,mode,true);
                } : null);
        }
    }

    private record SavedRow(JSONObject entry, boolean journey, String subtitle, String heading) {}
    private void renderSaved(LinearLayout screen,SearchMode mode) {
        List<JSONObject> groups = store.categories();
        LinearLayout chips = new LinearLayout(activity);
        HorizontalScrollView categoryScroll = new HorizontalScrollView(activity);
        categoryScroll.setHorizontalScrollBarEnabled(false);
        categoryScroll.addView(chips);
        screen.addView(categoryScroll);
        ListView list = new ListView(activity);
        list.setDivider(null);
        list.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        screen.addView(list,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,0,1));
        Runnable all = () -> fillSaved(list,null,mode);
        chips.addView(actionButton("Все",all));
        chips.addView(actionButton("Без категории",()->fillSaved(list,"",mode)));
        for (JSONObject group : groups) chips.addView(actionButton(group.optString("name"),
            () -> fillSaved(list,group.optString("id"),mode)));
        if (!mode.placesOnly()) chips.addView(actionButton("Настройки",this::categories));
        all.run();
    }

    private void fillSaved(ListView list,String category,SearchMode mode) {
        List<SavedRow> rows = new ArrayList<>();
        List<JSONObject> groups = store.categories();
        for (JSONObject entry : store.places()) {
            if (category != null && !category.equals(entry.optString("categoryId"))) continue;
            JSONObject group = find(groups,entry.optString("categoryId"));
            String subtitle = (group == null ? "" : group.optString("name") + " · ") + entry.optString("address");
            rows.add(new SavedRow(entry,false,subtitle,null));
        }
        if (!mode.placesOnly()) {
            rows.add(new SavedRow(null,false,"",null));
            List<JSONObject> journeys = store.journeys();
            boolean heading = false;
            for (JSONObject entry : journeys) {
                if (category != null && !category.equals(entry.optString("categoryId"))) continue;
                if (!heading) rows.add(new SavedRow(null,true,"","Маршруты"));
                heading = true;
                rows.add(new SavedRow(entry,true,mode(entry.optString("mode")),null));
            }
        }
        if (rows.isEmpty()) rows.add(new SavedRow(null,false,"","Сохранённых мест пока нет"));

        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return rows.size(); }
            @Override public SavedRow getItem(int position) { return rows.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public int getViewTypeCount() { return 3; }
            @Override public int getItemViewType(int position) {
                SavedRow row = getItem(position);
                return row.entry != null ? 0 : row.heading == null ? 1 : 2;
            }
            @Override public boolean isEnabled(int position) { return getItemViewType(position) != 2; }
            @Override public boolean areAllItemsEnabled() { return false; }
            @Override public View getView(int position,View recycled,ViewGroup parent) {
                SavedRow row = getItem(position);
                switch (getItemViewType(position)) {
                    case 0 -> {
                        SavedTile tile = recycled instanceof SavedTile existing ? existing : new SavedTile();
                        tile.bind(row,mode);
                        return tile;
                    }
                    case 1 -> {
                        Button add = recycled instanceof Button existing ? existing :
                            actionButton("Добавить место",()->openSearch("",0,new SearchMode("Добавить место","favorite",null)));
                        add.setFocusable(false);
                        return add;
                    }
                    default -> {
                        TextView caption = recycled instanceof TextView existing ? existing : text("",12);
                        caption.setText(row.heading);
                        return caption;
                    }
                }
            }
        });
        list.setOnItemClickListener((parent,view,position,id) -> {
            SavedRow row=rows.get(position);
            if (row.entry!=null) {
                if (row.journey) openJourney(row.entry);
                else pickSaved(row.entry,mode);
            } else if (row.heading==null) openSearch("",0,new SearchMode("Добавить место","favorite",null));
        });
    }

    /** Recycling keeps the Slint textures of long saved-route lists bounded by viewport size. */
    private final class SavedTile extends LinearLayout {
        private final TextView icon;
        private final TextView title;
        private final TextView subtitle;
        private final Button edit;

        SavedTile() {
            super(activity);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(3),dp(5),dp(3),dp(5));
            setMinimumHeight(dp(56));
            icon=text("",17);
            icon.setGravity(Gravity.CENTER);
            icon.setBackground(round(dark?0xff303944:0xffedf1f8,14));
            addView(icon,dp(36),dp(36));
            LinearLayout labels=column();
            title=text("",15);
            title.setMaxLines(2);
            title.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            labels.addView(title);
            subtitle=text("",13);
            subtitle.setMaxLines(2);
            subtitle.setTextColor(dark?0xffc3cedc:0xff526174);
            labels.addView(subtitle);
            LinearLayout.LayoutParams labelParams=new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1);
            labelParams.leftMargin=dp(8);
            addView(labels,labelParams);
            edit=iconControl("MORE","Изменить",dark?0xffb6c2d7:0xff536276,()->{});
            edit.setFocusable(false);
            addView(edit,dp(42),dp(48));
        }
        void bind(SavedRow row,SearchMode mode) {
            icon.setText(glyph(row.entry,row.journey));
            title.setText(row.entry.optString("name"));
            subtitle.setText(row.subtitle);
            subtitle.setVisibility(row.subtitle.isEmpty()?View.GONE:View.VISIBLE);
            edit.setVisibility(mode.placesOnly()?View.GONE:View.VISIBLE);
            edit.setOnClickListener(v -> {
                if (row.journey) saved(row.entry,true);
                else editor(row.entry,false,true);
            });
        }
    }

    boolean pick(LatLng point) {
        if(endPointSearch())return true;
        if (pickingMode == null || closed) return false;
        map.animateCamera(CameraUpdateFactory.newLatLng(point),250);
        return true;
    }

    boolean back() {
        if(endPointSearch())return true;
        if (pickingMode == null) return false;
        SearchMode mode = pickingMode;
        closeMapPick();
        if(mode.point==null)openSearch("",0,mode);
        return true;
    }

    private void closeMapPick() {
        pickingMode = null;
        if (picker == null) return;
        if (picker.getParent() instanceof ViewGroup parent) parent.removeView(picker);
        picker = null;
        if (activity instanceof NativeMapActivity screen) screen.controls().setVisibility(View.VISIBLE);
    }

    private void pickOnMap(SearchMode mode) {
        dismiss();
        if (!(activity.findViewById(android.R.id.content) instanceof FrameLayout root)) return;
        closeMapPick();
        pickingMode = mode;
        picker = new FrameLayout(activity);
        TextView crosshair = text("+",36);
        crosshair.setTextColor(dark?0xffcee2ff:0xff2856bb);
        crosshair.setGravity(Gravity.CENTER);
        crosshair.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        picker.addView(crosshair,new FrameLayout.LayoutParams(dp(48),dp(48),Gravity.CENTER));

        LinearLayout panel = column();
        panel.setPadding(dp(14),dp(10),dp(14),dp(12));
        panel.setBackground(round(dark?0xff20252e:Color.WHITE,26));
        panel.setElevation(dp(5));
        TextView title = text(mode.point==null?"Выберите точку на карте":mode.title,16);
        title.setGravity(Gravity.CENTER);
        panel.addView(title,ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        LinearLayout actions = new LinearLayout(activity);
        Button cancel = actionButton("Отмена", () -> back());
        Button confirm = actionButton("Выбрать точку",()-> {
            android.graphics.PointF target=new android.graphics.PointF(picker.getWidth()/2f,picker.getHeight()/2f);
            if(activity instanceof NativeMapActivity screen){
                int[] base=new int[2],overlay=new int[2];
                screen.mapView().getLocationOnScreen(base);picker.getLocationOnScreen(overlay);
                target.offset(overlay[0]-base[0],overlay[1]-base[1]);
            }
            LatLng point = map.getProjection().fromScreenLocation(target);
            if (point == null) return;
            closeMapPick();
            choosePoint(point,"Точка на карте",NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude()),mode);
        });
        confirm.setTextColor(dark?0xff183058:Color.WHITE);
        confirm.setBackground(round(dark?0xffa8c5ff:0xff2856bb,23));
        actions.addView(cancel,new LinearLayout.LayoutParams(0,dp(48),1));
        LinearLayout.LayoutParams confirmParams = new LinearLayout.LayoutParams(0,dp(48),1);
        confirmParams.leftMargin = dp(8);
        actions.addView(confirm,confirmParams);
        panel.addView(actions);
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,Gravity.BOTTOM);
        panelParams.setMargins(dp(14),0,dp(14),dp(30));
        picker.addView(panel,panelParams);
        if (activity instanceof NativeMapActivity screen) screen.controls().setVisibility(View.INVISIBLE);
        root.addView(picker,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void pickSaved(JSONObject entry,SearchMode mode) {
        if (mode.placesOnly()) {
            choosePoint(point(entry),entry.optString("name"),entry.optString("address"),mode);
        } else {
            LatLng point = point(entry);
            dismiss();
            center(point);
            saved(entry,false);
        }
    }

    private void select(String query, NativePlacesSearch.Hit hit, SearchMode mode) {
        store.remember(hit.history(query));
        if (hit.route()) {
            dismiss();
            actions.line(hit.id(), hit.title());
        } else choosePoint(new LatLng(hit.latitude(), hit.longitude()),hit.title(),hit.subtitle(),mode);
    }

    private void history(JSONObject row, SearchMode mode) {
        String kind = row.optString("kind");
        if (!mode.placesOnly() && "transport".equals(kind) && row.has("routeId")) {
            dismiss();
            actions.line(row.optString("routeId"), row.optString("title"));
        } else if ("place".equals(kind)) {
            LatLng point = point(row);
            choosePoint(point,row.optString("title"),NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude()),mode);
        } else openSearch(row.optString("query"),0,mode);
    }

    private void choosePoint(LatLng point,String name,String subtitle,SearchMode mode) {
        dismiss();
        if (mode.point != null) {
            mode.point.accept(point,name);
        } else {
            center(point);
            if (mode.role != null) editPicked(point,name,subtitle,mode.role);
            else details(point,name,subtitle);
        }
    }

    private void editPicked(LatLng point,String name,String subtitle,String role) {
        editor(object("id",id(),"role",role,"name",clip(name,80),"address",clip(subtitle,240),
            "latitude",point.getLatitude(),"longitude",point.getLongitude(),"categoryId","","pinned",false),false,false);
    }

    private Button actionButton(String name,Runnable action) {
        Button button = SlintRender.button(activity);
        button.setText(name);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setPadding(dp(8),0,dp(8),0);
        button.setTextColor(dark?0xffc1d4ff:0xff2457bb);
        button.setElevation(0);
        button.setStateListAnimator(null);
        button.setBackground(round(dark?0xff303944:0xffedf1f8,18));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private Button iconControl(String icon,String label,int color,Runnable callback) {
        Button button = actionButton("",callback);
        SlintRender.icon(button,icon,color,dp(21));
        button.setGravity(Gravity.CENTER);
        button.setContentDescription(label);
        button.setTextColor(color);
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(0,0,0,0);
        return button;
    }

    private GradientDrawable round(int color,int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private void searchRow(LinearLayout list,String glyph,String title,String subtitle,Runnable action,Runnable edit,Runnable remove) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(3),dp(5),dp(3),dp(5));
        TextView icon = text(glyph,17);
        if ("↔".equals(glyph) || "⌖".equals(glyph) || "◷".equals(glyph)) {
            icon.setText("");
            SlintRender.icon(icon,"↔".equals(glyph)?"BUS":"⌖".equals(glyph)?"LOCATION":"HISTORY",
                dark?0xffb6c2d7:0xff536276,dp(20));
        }
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(round(dark?0xff303944:0xffedf1f8,14));
        row.addView(icon,dp(36),dp(36));
        LinearLayout labels = column();
        TextView name = text(title,15);
        name.setMaxLines(2);
        name.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        labels.addView(name);
        if (!subtitle.isEmpty()) {
            TextView description = text(subtitle,13);
            description.setMaxLines(2);
            description.setTextColor(dark?0xffc3cedc:0xff526174);
            labels.addView(description);
        }
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1);
        labelParams.leftMargin = dp(8);
        row.addView(labels,labelParams);
        if (edit != null) row.addView(iconControl("MORE","Изменить",dark?0xffb6c2d7:0xff536276,edit),dp(42),dp(48));
        if (remove != null) row.addView(iconControl("CLOSE","Удалить из истории",dark?0xffb6c2d7:0xff536276,remove),dp(42),dp(48));
        row.setFocusable(true);
        row.setOnClickListener(v -> action.run());
        list.addView(row);
    }
    private boolean active(SlintAlert current, int request) {
        return !closed && request==searchRevision &&
            (current==null ? editingEndpoint : dialog==current && current.isShowing());
    }
    private void cancelSearch() {
        searchRevision++;
        if (pending != null) main.removeCallbacks(pending);
        pending = null;
        search.cancel();
    }
    private void center(LatLng point) {
        map.animateCamera(CameraUpdateFactory.newLatLngZoom(point, Math.max(15, map.getCameraPosition().zoom)), 350);
    }
    void place(LatLng point) {
        if (pick(point)) return;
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
        openSearch("",1,new SearchMode("Поиск",null,null));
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
            new SlintAlert.Builder(activity).setTitle("Удалить «" + entry.optString("name") + "»?")
                .setNegativeButton("Отмена",null).setPositiveButton("Удалить",(d,w) -> change(() -> store.remove(entry.optString("id"),journey))).show();
        });
        show(entry.optString("name"),content);
    }
    private void categories() {
        try {
            JSONObject snapshot = store.read(PLACES);
            LinearLayout content = column();
            CheckBox visible = SlintRender.toggle(activity);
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
        CheckBox show = SlintRender.toggle(activity);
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
            CheckBox pin=SlintRender.toggle(activity); pin.setText("На главный экран"); pin.setChecked(old.optBoolean("pinned"));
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
        TextView label=SlintRender.text(activity);label.setText(value);label.setTextSize(size);
        label.setTextColor(dark?0xffe5e9f0:0xff202934); label.setPadding(dp(4),dp(4),dp(4),dp(4));return label;
    }
    private EditText edit(String hint,String value,int max){
        EditText field=SlintRender.edit(activity);field.setHint(hint);field.setText(value);field.setTextSize(16);
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(max)});
        return field;
    }
    private Spinner spinner(String[] rows,int selection){
        Spinner spinner=SlintRender.spinner(activity);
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
    private void dismiss(){endPointSearch();revision++;cancelSearch();if(dialog!=null){SlintAlert prior=dialog;dialog=null;prior.dismiss();}}
    private SlintAlert.Builder builder(String title,View view){
        dismiss();
        LinearLayout wrapper=column();wrapper.setPadding(dp(18),dp(8),dp(18),dp(8));wrapper.addView(view);
        return new SlintAlert.Builder(activity, dark).setTitle(title).setView(wrapper);
    }
    private SlintAlert show(String title,View view){
        return own(builder(title,view).setNegativeButton("Закрыть",null).create());
    }
    private SlintAlert own(SlintAlert next){
        dialog=next;
        next.setOnDismissListener(v -> {if(dialog==next){dialog=null;cancelSearch();}});
        next.show();return next;
    }
    private void editDialog(String title,View view,Runnable save,Runnable after){
        SlintAlert next=own(builder(title,view).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",null).create());
        Button saveButton = next.getButton(SlintAlert.BUTTON_POSITIVE);
        if (saveButton == null) return;
        saveButton.setOnClickListener(v -> {
            try{save.run();next.dismiss();if(after!=null)after.run();}
            catch(RuntimeException error){notifyMessage(error.getMessage()==null?"Не удалось сохранить":error.getMessage());}
        });
    }
}
