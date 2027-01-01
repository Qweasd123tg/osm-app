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
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.sources.GeoJsonOptions;
import org.maplibre.android.style.expressions.Expression;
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
        default void origin(LatLng point,Runnable returnTo) { origin(point); }
        default void origin(LatLng point,String name,Runnable returnTo) { origin(point,returnTo); }
        void origin(java.util.function.Consumer<LatLng> callback);
        void locate();
        void destination(LatLng point);
        default void destination(LatLng point,Runnable returnTo) { destination(point); }
        default void destination(LatLng point,String name,Runnable returnTo) { destination(point,returnTo); }
        void journey(LatLng a, LatLng b, String mode);
        default void journey(LatLng a,LatLng b,String mode,Runnable returnTo) { journey(a,b,mode); }
        default void journey(LatLng a,String fromName,LatLng b,String toName,String mode,Runnable returnTo) {
            journey(a,b,mode,returnTo);
        }
        default boolean metroStation(String id,LatLng point,Runnable returnTo) { return false; }
        void line(String id, String name);
        default void line(String id,String name,Runnable returnTo) { line(id,name); }
        default void line(String id,String name,Runnable returnTo,String stopId,int direction) { line(id,name,returnTo); }
        default void journeyPreferences(JSONObject prefs) {}
        default void journeysChanged() {}
        default void markersChanged() {}
        default JSONObject preferences() { return null; }
    }
    static final String LAYER = "native-bookmarks";
    private static final String GROUPS = LAYER + "-groups", COUNTS = LAYER + "-counts", NAMES = LAYER + "-names";
    static final String[] LAYERS = { LAYER, NAMES, COUNTS, GROUPS };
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
    private boolean bookmarksVisible=true;
    private int revision, searchCatalogRevision;
    private volatile int searchRevision;
    private OfflinePlaceStore placeCatalog;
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
        try { bookmarksVisible=store.read(PLACES).optBoolean("mapEnabled",true); }
        catch(RuntimeException ignored) { /* Keep the legacy default if the document cannot be read. */ }
        search = new NativePlacesSearch(activity);
    }
    void setOffline(OfflinePlaceStore offline, TransitPackStore pack) {
        searchCatalogRevision++;
        search.offline(offline, pack);
        placeCatalog=offline;
        routePack=pack;
    }

    private String searchCatalogToken() {
        JSONObject pack=routePack==null?null:routePack.record();
        return searchCatalogRevision + ":" + (placeCatalog==null?0:placeCatalog.catalogRevision())
            + ":" + (pack==null?"":pack.optString("version"));
    }
    void attach(Style value, boolean dark) {
        if (closed) return;
        this.dark = dark;
        if (style != value || source == null) {
            style = value;
            images.clear();
            int max = (int) Math.floor(map.getMaxZoomLevel());
            source = new GeoJsonSource(LAYER, new GeoJsonOptions()
                .withMaxZoom(max + 1).withCluster(true).withClusterRadius(30).withClusterMaxZoom(max)
                .withClusterProperty("low",Expression.literal("min"),get("tone"))
                .withClusterProperty("high",Expression.literal("max"),get("tone")));
            style.addSource(source);
            Expression group = Expression.has("point_count");
            Expression single = Expression.not(group);
            Expression tone = Expression.at(Expression.toNumber(get("low")),Expression.literal((Object[])COLORS));
            // Bookmarks keep their labels while planning a trip to a pinned
            // place, but their icon must never cover the A / Б endpoint.
            style.addLayerBelow(new CircleLayer(GROUPS,LAYER).withFilter(group).withProperties(
                circlePitchAlignment("viewport"), circlePitchScale("viewport"),
                circleRadius(Expression.switchCase(Expression.gte(get("point_count"),100),
                    Expression.literal(16),Expression.literal(13))),
                circleColor(Expression.toColor(Expression.switchCase(Expression.eq(get("low"),get("high")),
                    tone, Expression.literal("#455672"))))),LabPath.ENDS);
            style.addLayerBelow(new SymbolLayer(COUNTS,LAYER).withFilter(group).withProperties(
                textField(Expression.toString(get("point_count"))), textAllowOverlap(true), textPadding(8f),
                textFont(new String[]{"Noto Sans Bold"}),textSize(12f),textColor(Color.WHITE),
                textPitchAlignment("viewport"),textRotationAlignment("viewport")),LabPath.ENDS);
            SymbolLayer names = new SymbolLayer(NAMES,LAYER).withFilter(single).withProperties(
                textField(get("label")),textFont(new String[]{"Noto Sans Bold"}),textSize(12f),
                textPitchAlignment("viewport"),textRotationAlignment("viewport"),textMaxWidth(10f),
                textVariableAnchor(new String[]{"top","bottom","left","right"}),textRadialOffset(1.75f),
                textPadding(3f),textLineHeight(1.1f),textHaloWidth(1.7f),
                textColor(dark ? "#f5f6fa" : "#26324a"),textHaloColor(dark ? "#191f28" : "#ffffff"));
            names.setMinZoom(13f);
            style.addLayerBelow(names,LabPath.ENDS);
            style.addLayerBelow(new SymbolLayer(LAYER,LAYER).withFilter(single).withProperties(
                iconImage(get("sprite")),iconPadding(1f),iconAllowOverlap(true),
                iconPitchAlignment("viewport"),iconRotationAlignment("viewport")),LabPath.ENDS);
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
    boolean hasMarkers() { return !rendered.isEmpty(); }
    boolean mapEnabled() { return bookmarksVisible; }
    boolean mapEnabled(boolean enabled) {
        try {
            store.mapEnabled(enabled);
        }catch(RuntimeException failure){
            notifyMessage(failure.getMessage()==null?"Не удалось изменить видимость закладок":failure.getMessage());
            return false;
        }
        bookmarksVisible=enabled;
        refresh();
        return true;
    }

    void refresh() {
        if (closed || source == null) return;
        boolean wasVisible=hasMarkers();
        if (activity instanceof NativeMapActivity screen) screen.controls().quickButtons();
        try {
            JSONObject snapshot = store.read(PLACES);
            bookmarksVisible=snapshot.optBoolean("mapEnabled",true);
            List<Feature> features = new ArrayList<>();
            Set<String> usedImages = new HashSet<>();
            rendered.clear();
            for (JSONObject entry : rows(snapshot.optJSONArray("places"))) {
                if (visible(snapshot, entry)) addFeature(features, usedImages, snapshot, entry, entry, false);
            }
            for (JSONObject entry : store.journeys()) {
                if (!visible(snapshot, entry)) continue;
                JSONObject to = entry.optJSONObject("to");
                if (to != null) addFeature(features, usedImages, snapshot, entry, to, true);
            }
            source.setGeoJson(FeatureCollection.fromFeatures(features));
            for (String image : new HashSet<>(images)) {
                if (!usedImages.contains(image)) { style.removeImage(image); images.remove(image); }
            }
        } catch (RuntimeException problem) {
            rendered.clear();
            if (source != null) source.setGeoJson(FeatureCollection.fromFeatures(new ArrayList<Feature>()));
            notifyMessage("Не удалось прочитать закладки");
        } finally {
            if(wasVisible!=hasMarkers())actions.markersChanged();
        }
    }
    private void addFeature(List<Feature> features, Set<String> usedImages, JSONObject doc, JSONObject item,
            JSONObject coordinate, boolean journey) {
        double lat = coordinate.optDouble("latitude"), lon = coordinate.optDouble("longitude");
        if (!(Math.abs(lat) <= 85 && Math.abs(lon) <= 180)) return;
        String id = (journey ? "j:" : "p:") + item.optString("id");
        String text = markerText(item,journey), icon = markerIcon(item,journey), color = color(doc,item);
        StringBuilder key = new StringBuilder("sloi-bookmark-").append(color).append('-');
        if (text.isEmpty()) key.append(icon);
        else for(int i=0;i<text.length();i++) key.append(Integer.toHexString(text.charAt(i))).append('_');
        String sprite = key.toString();
        if(!images.contains(sprite)){
            style.addImage(sprite,marker(text,icon,color));
            images.add(sprite);
        }
        usedImages.add(sprite);
        Feature feature = Feature.fromGeometry(Point.fromLngLat(lon, lat));
        feature.addStringProperty("id", id);
        feature.addStringProperty("sprite", sprite);
        int tone = Arrays.asList(COLORS).indexOf(color.toLowerCase(Locale.ROOT));
        feature.addNumberProperty("tone",Math.max(0,tone));
        String name = item.optString("name");
        if (name.codePointCount(0,name.length()) > 30) name = name.substring(0,name.offsetByCodePoints(0,29)) + "…";
        feature.addStringProperty("label", name);
        features.add(feature);
        rendered.put(id, item);
    }

    private Bitmap marker(String text, String icon, String color) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(15);
        float advance = paint.measureText(text);
        int width = Math.max(32,Math.min(64,(int)Math.ceil(advance)+16));
        Bitmap image = Bitmap.createBitmap(width*3,96,Bitmap.Config.ARGB_8888);
        image.setDensity(480);
        Canvas canvas = new Canvas(image);
        canvas.scale(3,3);
        int fill = Color.parseColor(color);
        paint.setColor(fill);
        canvas.drawRoundRect(2,2,width-2,30,14,14,paint);
        int ink = Color.luminance(fill) > .2f ? 0xff16181c : Color.WHITE;
        if (text.isEmpty()) ClassicMapIcons.draw(canvas,icon,ink,7,7,18);
        else {
            paint.setColor(ink);
            if (advance > width-10) paint.setTextScaleX((width-10)/advance);
            canvas.drawText(text,width/2f,16.5f-(paint.ascent()+paint.descent())/2,paint);
        }
        return image;
    }

    boolean tap(LatLng point) {
        if (source == null || map.getStyle() != style || closed) return false;
        PointF screen = map.getProjection().toScreenLocation(point);
        for (Feature feature : map.queryRenderedFeatures(new RectF(screen.x - dp(8), screen.y - dp(8),
                screen.x + dp(8), screen.y + dp(8)), LAYERS)) {
            if (feature.hasProperty("point_count")) return group(feature);
            if (!feature.hasProperty("id")) continue;
            String id = feature.getStringProperty("id");
            JSONObject item = rendered.get(id);
            if (item != null) { saved(item, id.startsWith("j:")); return true; }
        }
        return false;
    }

    private boolean group(Feature cluster) {
        if (!(cluster.geometry() instanceof Point center)) return false;
        try {
            int zoom = source.getClusterExpansionZoom(cluster);
            if (zoom <= map.getMaxZoomLevel() && zoom > map.getZoom()) {
                map.easeCamera(NativeMapActivity.centerPoint(map,new LatLng(center.latitude(),center.longitude()),
                    Math.min(map.getMaxZoomLevel(),zoom+.3)),350);
                return true;
            }
            // A trip and a bookmark can have identical coordinates at every zoom.
            List<Feature> leaves = source.getClusterLeaves(cluster,cluster.getNumberProperty("point_count").longValue(),0).features();
            if (leaves == null) return false;
            List<String> keys = new ArrayList<>(), names = new ArrayList<>();
            for (Feature leaf : leaves) {
                String key = leaf.getStringProperty("id");
                JSONObject item = rendered.get(key);
                if (item == null) continue;
                keys.add(key);
                names.add((key.startsWith("j:") ? "Маршрут · " : "") + item.optString("name"));
            }
            if (keys.isEmpty()) return false;
            new SlintAlert.Builder(activity,dark).setTitle("Закладки").setItems(names.toArray(new String[0]),(d,w)->{
                String key = keys.get(w);
                JSONObject item = rendered.get(key);
                if (item != null) saved(item,key.startsWith("j:"));
            }).show();
            return true;
        } catch (RuntimeException obsoleteCluster) { return false; }
    }

    List<LabControls.QuickChoice> quick() {
        List<LabControls.QuickChoice> items = new ArrayList<>();
        try {
            JSONObject snapshot=store.read(PLACES);
            for (JSONObject p : store.places()) if (p.optBoolean("pinned"))
                items.add(quickChoice(snapshot,p,false,()->actions.destination(point(p),p.optString("name"),null)));
            for (JSONObject p : store.journeys()) if (p.optBoolean("pinned"))
                items.add(quickChoice(snapshot,p,true,()->openJourney(p)));
        } catch (RuntimeException ignored) { /* Corrupt records remain untouched. */ }
        return items;
    }
    private static LabControls.QuickChoice quickChoice(JSONObject snapshot,JSONObject entry,boolean journey,Runnable action) {
        JSONObject marker=entry.optJSONObject("marker");
        String fill=marker!=null ? color(snapshot,entry) : "";
        return new LabControls.QuickChoice(entry.optString("name"),markerIcon(entry,journey),
            markerText(entry,journey),fill,action);
    }
    private volatile TransitPackStore routePack;
    private static final okhttp3.OkHttpClient STOP_HTTP=new okhttp3.OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(8,java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(8,java.util.concurrent.TimeUnit.SECONDS).build();

    private record SearchMode(String title, String role, LabPlatform.PointResult point,
                              Runnable returnTo,String categoryId) {
        SearchMode(String title,String role,LabPlatform.PointResult point,Runnable returnTo) {
            this(title,role,point,returnTo,null);
        }
        SearchMode(String title,String role,LabPlatform.PointResult point) {
            this(title,role,point,null);
        }
        boolean placesOnly() { return point != null || role != null; }
    }

    List<JSONObject> recentTransport() {
        List<JSONObject> recent = new ArrayList<>();
        for (JSONObject entry : store.history()) {
            if ("transport".equals(entry.optString("kind")) && entry.has("routeId"))
                recent.add(entry);
            if (recent.size() == 6) break;
        }
        return recent;
    }
    void openRecentTransport(JSONObject entry) { openRecentTransport(entry,null); }
    void openRecentTransport(JSONObject entry,Runnable returnTo) {
        history(entry,new SearchMode("Поиск",null,null,returnTo),returnTo);
    }
    void transportSearch() { transportSearch(null); }
    void transportSearch(Runnable returnTo) {
        openSearch("",0,new SearchMode("Номер маршрута или остановка",null,null,returnTo));
    }
    void search() { search(""); }
    void search(String query) { openSearch(query, 0, new SearchMode("Поиск", null, null)); }
    void pickPoint(boolean origin,LabPlatform.PointResult selected) {
        pickOnMap(new SearchMode(origin?"Откуда":"Куда",null,selected));
    }
    void searchPoint(boolean origin, LabPlatform.PointResult selected) {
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
                try {
                    JSONObject snapshot=store.read(PLACES);
                    for(JSONObject entry:rows(snapshot.optJSONArray("places"))){
                        if(count>=4)break;
                        String label=markerText(entry,false);
                        JSONObject mark=object("icon",markerIcon(entry,false),"badge",label,"badgeCount",graphemeCount(label),
                            "color",entry.optJSONObject("marker")==null?0:Color.parseColor(color(snapshot,entry)),"accented",true);
                        searchRow(list,mark,entry.optString("name"),entry.optString("address"),
                            ()->pickSaved(entry,mode));
                        count++;
                    }
                }catch(RuntimeException failure){
                    status.setText("Не удалось открыть закладки");status.setVisibility(View.VISIBLE);
                }
                inlineHistory(list,mode,6-count);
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
            String query=field.getText().toString().trim();
            if(query.length()==1)return true;
            for(int i=0;i<list.getChildCount();i++){
                View row=list.getChildAt(i);
                if("endpoint-result".equals(row.getTag())&&row.performClick())return true;
            }
            if(query.length()>=2&&!"Поиск…".contentEquals(status.getText()))update.run();
            return true;
        });
        update.run();
    }
    private boolean endPointSearch(){
        return editingEndpoint && activity instanceof NativeMapActivity screen && screen.controls().finishInput();
    }

    private void openSearch(String query, int startTab, SearchMode mode) {
        openSearch(query,startTab,mode,null);
    }

    private enum SearchState { PENDING, READY, UNAVAILABLE }

    private record SearchResults(String query,String catalog,List<NativePlacesSearch.Hit> hits,SearchState state) {
        boolean current(String text,String currentCatalog) {
            return query.equals(text) && catalog.equals(currentCatalog);
        }
    }
    private record SearchTrail(String category,int[] scroll,NativeSearchPage.Anchor[] nativeScroll,SearchResults results) {}

    private void openSearch(String query,int startTab,SearchMode mode,SearchTrail trail) {
        openSearch(query,startTab,mode,trail,false);
    }

    private void openSearch(String query,int startTab,SearchMode mode,SearchTrail trail,boolean androidOnly) {
        if (closed) return;
        dismiss();
        SearchPage page = new SearchPage(query,startTab,mode,androidOnly);
        if (trail!=null) {
            page.category=trail.category;
            System.arraycopy(trail.scroll,0,page.tabScroll,0,page.tabScroll.length);
            System.arraycopy(trail.nativeScroll,0,page.nativeTabScroll,0,page.nativeTabScroll.length);
            page.restoreScroll=page.tabScroll[page.tab];
            page.results=trail.results;
        }
        page.returning=trail!=null;
        page.open();
    }

    /**
     * Search state is shared by the Slint scene and the accessible Android
     * renderer. Both use the system IME and the same content/action model,
     * and preserve the query and visible tab when a card opens above the map.
     */
    private final class SearchPage {
        final SearchMode mode;
        final FrameLayout content = new FrameLayout(activity);
        final EditText field = new EditText(activity);
        final SlintScene scene;
        final NativeSearchPage nativePage;
        final boolean androidOnly;
        SlintAlert current;
        int tab;
        int scrollRevision;
        int scrollPosition;
        int restoreScroll;
        final int[] tabScroll=new int[3];
        final NativeSearchPage.Anchor[] nativeTabScroll=new NativeSearchPage.Anchor[3];
        SearchResults results;
        boolean returning;
        boolean loading;
        int scrollStart;
        int nextAction = 100;
        String category;
        boolean touching;
        Runnable deferred;
        org.json.JSONArray rows = new org.json.JSONArray();
        final HashMap<Integer,Runnable> callbacks = new HashMap<>();

        SearchPage(String query,int startTab,SearchMode mode,boolean androidOnly) {
            this.mode = mode;
            this.androidOnly=androidOnly;
            tab = Math.max(0,Math.min(2,startTab));
            scene = androidOnly?null:SlintScene.create(activity, SlintScene.PLACES, this::action, () -> {
                // A failure in the optional scene renderer must preserve the
                // whole search trail even if it occurs after opening.
                if (!closed && dialog==current && current!=null) {
                    openSearch(field.getText().toString(),tab,mode,captureTrail(),true);
                }
            });
            String hint = switch(mode.role == null ? "" : mode.role) {
                case "home" -> "Адрес дома";
                case "work" -> "Адрес работы";
                case "favorite" -> "Добавить место";
                default -> mode.title;
            };
            field.setHint(hint);
            field.setText(query);
            field.setTextColor(MaterialPalette.of(dark).ink);
            field.setHintTextColor(MaterialPalette.of(dark).muted);
            field.setTextSize(16);
            field.setSingleLine(true);
            field.setBackground(null);
            field.setPadding(0,0,dp(4),0);
            field.setFilters(new android.text.InputFilter[]{
                new android.text.InputFilter.LengthFilter(160)
            });
            field.setInputType(android.text.InputType.TYPE_CLASS_TEXT |
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
            if(scene!=null){
                nativePage=null;
                content.addView(scene,new FrameLayout.LayoutParams(-1,-1));
                scene.setOnTouchListener((view,event)->{holdResults(event.getActionMasked());return false;});
                FrameLayout.LayoutParams input = new FrameLayout.LayoutParams(-1,dp(48),Gravity.TOP);
                input.setMargins(dp(94),dp(7),dp(query.isEmpty()?52:94),0);
                content.addView(field,input);
            }else{
                nativePage=new NativeSearchPage(activity,dark,field,new NativeSearchPage.Listener(){
                    @Override public void action(int id){SearchPage.this.action(id);}
                    @Override public void scroll(int revision,NativeSearchPage.Anchor anchor,int offset){
                        if(revision!=scrollRevision)return;
                        nativeTabScroll[tab]=anchor;
                        scrollPosition=offset;
                        tabScroll[tab]=offset;
                    }
                    @Override public void touch(int action){holdResults(action);}
                });
                content.addView(nativePage,new FrameLayout.LayoutParams(-1,-1));
            }
            content.setFocusableInTouchMode(true);
            content.addOnLayoutChangeListener((view,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom)->{
                if(right-left!=oldRight-oldLeft && current!=null && dialog==current)publish();
            });
            field.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
                public void onTextChanged(CharSequence s,int start,int before,int count) {}
                public void afterTextChanged(Editable e) {
                    if(tab!=0)tabScroll[tab]=scrollPosition;
                    tab=0;
                    tabScroll[0]=0;
                    nativeTabScroll[0]=NativeSearchPage.Anchor.TOP;
                    restoreScroll=0;
                    results=null;
                    refreshAt(0);
                }
            });
            field.setOnFocusChangeListener((view,focused)->{
                if (current==null || dialog!=current) return;
                if (focused && tab!=0) switchTab(0);
                else publish();
            });
            field.setOnEditorActionListener((v,action,event)->{
                if(action!=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                    && (event==null||event.getKeyCode()!=android.view.KeyEvent.KEYCODE_ENTER))return false;
                if(event!=null&&event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return true;
                if(tab!=0)switchTab(0);
                if(!mode.placesOnly()) {
                    String queryText=field.getText().toString().trim();
                    if(!queryText.isEmpty())store.remember(object("kind","query","query",clip(queryText,160),"title",clip(queryText,160)));
                }
                hideKeyboard();
                String queryText=field.getText().toString().trim();
                if(!loading) {
                    if(results!=null && results.state==SearchState.UNAVAILABLE)retry();
                    else if(results==null||!results.current(queryText,searchCatalogToken()))refresh();
                }
                return true;
            });
        }

        private void holdResults(int action) {
            if(action==android.view.MotionEvent.ACTION_DOWN){
                touching=true;
                // A new touch takes precedence over a saved scroll offset
                // that was waiting for a partially loaded list.
                restoreScroll=0;
            }
            if(action==android.view.MotionEvent.ACTION_UP||action==android.view.MotionEvent.ACTION_CANCEL){
                touching=false;
                Runnable pendingResult=deferred;
                deferred=null;
                if(pendingResult!=null)content.post(pendingResult);
            }
        }

        void open() {
            SlintAlert candidate = new SlintAlert.Builder(activity,dark).setTitle(mode.title)
                .setView(content).setFullScreen(true).setScrollContent(false).create();
            current=candidate;
            candidate.setOnCancelListener(d->{
                if(dialog==candidate) closeSearch(mode);
            });
            // Assign the owner before the first Slint frame or focus callback.
            own(candidate);
            if (dialog!=candidate) return;
            refreshAt(restoreScroll);
            if (!returning && tab==0 && field.length()==0) focusField();
            else hideKeyboard();
        }

        void focusField() {
            android.view.Window window=current.getWindow();
            if(window!=null)window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                |android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            field.requestFocus();
            field.setSelection(field.length());
            field.postDelayed(()->{
                if(closed||dialog!=current||!current.isShowing()||!field.hasFocus()||tab!=0)return;
                android.view.inputmethod.InputMethodManager keyboard=
                    activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
                if(keyboard!=null)keyboard.showSoftInput(field,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            },100);
        }

        void hideKeyboard() {
            android.view.Window window=current==null?null:current.getWindow();
            if(window!=null)window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                |android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            content.requestFocus();
            field.clearFocus();
            var ime=activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
            if(ime!=null)ime.hideSoftInputFromWindow(field.getWindowToken(),0);
        }

        int callback(Runnable callback) {
            if (callback==null) return 0;
            int id=nextAction++;
            callbacks.put(id,callback);
            return id;
        }

        void action(int id) {
            if (closed || dialog!=current || !current.isShowing()) return;
            if(id<0){
                scrollPosition=-id-1;tabScroll[tab]=scrollPosition;
                nativeTabScroll[tab]=scrollPosition==0?NativeSearchPage.Anchor.TOP:null;
                return;
            }
            if (id>=10 && id<=12) {
                switchTab(id-10);
                return;
            }
            switch(id) {
                case 1 -> closeSearch(mode);
                case 2 -> location();
                case 3 -> { field.setText(""); focusField(); }
                case 4 -> { switchTab(0); focusField(); }
                default -> {
                    Runnable action=callbacks.get(id);
                    if (action!=null) action.run();
                }
            }
        }

        void switchTab(int selected) {
            if(selected==tab)return;
            tabScroll[tab]=scrollPosition;
            tab=selected;
            restoreScroll=tabScroll[tab];
            if(tab!=0)hideKeyboard();
            refreshAt(tabScroll[tab]);
        }

        void location() {
            Runnable returnTo=returnToSearch();
            hideKeyboard();
            dismiss();
            if (mode.point!=null) actions.origin(point->mode.point.accept(point,"Моё место",true));
            else if (mode.role!=null) actions.origin(point->
                editPicked(point,"Моё место",NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude()),mode.role,returnTo,mode.categoryId));
            else actions.locate();
        }

        void resetRows() {
            rows=new org.json.JSONArray();
            callbacks.clear();
        }

        void refresh() { refreshAt(scrollPosition); }

        void retry() {
            if(results!=null)results=new SearchResults(results.query,results.catalog,results.hits,SearchState.PENDING);
            refresh();
        }

        void refreshAt(int scroll) {
            if(closed || current==null || dialog!=current) return;
            cancelSearch();
            deferred=null;
            loading=false;
            scrollRevision++;
            restoreScroll=Math.max(0,scroll);
            scrollStart=restoreScroll;
            scrollPosition=scrollStart;
            if(scrollStart==0)nativeTabScroll[tab]=NativeSearchPage.Anchor.TOP;
            if(tab!=0||field.length()==0)restoreScroll=0;
            resetRows();
            try {
                if(tab==1) bookmarks();
                else if(tab==2) historyRows(true);
                else {
                    String query=field.getText().toString().trim();
                    if(query.length()<2 && NativePlacesSearch.routeQuery(query,!mode.placesOnly())==null) {
                        shortcuts();
                        historyRows(false);
                    } else {
                        if(results!=null && results.current(query,searchCatalogToken())){
                            renderResults(query,results.hits);
                            switch(results.state) {
                                case READY -> {
                                    if(rows.length()==0)note("Ничего не найдено");
                                    restoreScroll=0;
                                }
                                case UNAVAILABLE -> {
                                    unavailableNote(results.hits);
                                    restoreScroll=0;
                                }
                                case PENDING -> {
                                    note("Поиск…");loading=true;find(query);
                                }
                            }
                        }else{
                            renderResults(query,List.of());
                            note("Поиск…");
                            loading=true;
                            find(query);
                        }
                    }
                }
            } catch(RuntimeException problem) {
                resetRows();
                note("Не удалось открыть сохранённые данные");
            }
            publish();
        }

        void publish() {
            if(nativePage!=null){
                nativePage.update(tab,field.length()>0,field.hasFocus(),rows,scrollRevision,scrollStart,nativeTabScroll[tab]);
                return;
            }
            FrameLayout.LayoutParams input=(FrameLayout.LayoutParams)field.getLayoutParams();
            int margin=dp(field.length()==0?52:94);
            if(input.rightMargin!=margin) {
                input.rightMargin=margin;
                field.setLayoutParams(input);
            }
            float width=content.getWidth()>0?content.getWidth()/density:
                Math.min(640,activity.getResources().getConfiguration().screenWidthDp-28);
            scene.update(object("tab",tab,"revision",scrollRevision,"scrollStart",scrollStart,"width",width,
                "focused",field.hasFocus(),"hasQuery",field.length()>0,"rows",rows).toString(),dark);
        }

        void add(JSONObject row) { rows.put(row); }
        void note(String title) { add(object("kind",5,"title",title)); }
        void unavailableNote(List<NativePlacesSearch.Hit> hits) {
            String label=hits.isEmpty()&&rows.length()==0?"Не удалось получить результаты. Попробуйте ещё раз.":
                "Сетевой поиск недоступен. Доступны местные или недавние результаты.";
            add(object("kind",9,"title",label));
            button("Повторить","REFRESH",this::retry);
        }
        void heading(String title) { add(object("kind",2,"title",title)); }
        void button(String title,String icon,Runnable action) {
            add(object("kind",3,"title",title,"icon",icon,"action",callback(action)));
        }
        void result(String title,String subtitle,String icon,String badge,int color,Runnable action,
                    String sideIcon,Runnable side,Runnable trailing) {
            result(title,subtitle,icon,badge,color,false,action,sideIcon,side,trailing);
        }
        void result(String title,String subtitle,String icon,String badge,int color,boolean accented,Runnable action,
                    String sideIcon,Runnable side,Runnable trailing) {
            String[] label=splitLabel(title,subtitle);
            add(object("kind",0,"title",label[0],"subtitle",label[1],"icon",icon,
                "badge",badge,"badgeCount",graphemeCount(badge),"color",color,"accented",accented,"action",callback(action),"secondary",callback(side),
                "secondaryIcon",sideIcon,"tertiary",callback(trailing),"tertiaryIcon",tab==2?"CLOSE":"EDIT"));
        }
        void savedResult(JSONObject snapshot,JSONObject entry,boolean journey,String subtitle,Runnable action,Runnable directions,Runnable edit) {
            boolean hasMarker=tab==1||entry.optJSONObject("marker")!=null;
            result(entry.optString("name"),subtitle,markerIcon(entry,journey),markerText(entry,journey),
                hasMarker?Color.parseColor(color(snapshot,entry)):0,true,action,"DIRECTIONS",directions,edit);
        }

        JSONObject chip(String title,String icon,JSONObject place,JSONObject snapshot,Runnable action,boolean plus) {
            String badge=place==null?"":markerText(place,false);
            int color=place==null?0:Color.parseColor(color(snapshot,place));
            if(place!=null && badge.isEmpty()) icon=markerIcon(place,false);
            return object("title",title,"icon",icon,"badge",badge,"color",color,
                "badgeCount",graphemeCount(badge),"action",callback(action),"plus",plus);
        }

        void shortcuts() {
            if (mode.placesOnly()) {
                button("Указать на карте","MAP",()->pickOnMap(new SearchMode(mode.title,mode.role,mode.point,returnToSearch(),mode.categoryId)));
                return;
            }
            JSONObject snapshot=store.read(PLACES);
            List<JSONObject> places=rows(snapshot.optJSONArray("places"));
            org.json.JSONArray chips=new org.json.JSONArray();
            for(String role:List.of("home","work")) {
                JSONObject target=null;
                for(JSONObject entry:places)if(role.equals(entry.optString("role"))) { target=entry; break; }
                JSONObject saved=target;
                String label=role.equals("home")?"Дом":"Работа";
                chips.put(chip(label,role.equals("home")?"HOME":"WORK",saved,snapshot,
                    ()->{if(saved==null)openSearch("",0,new SearchMode(label,role,null,returnToSearch()));else pickSaved(saved,mode,returnToSearch());},
                    saved==null));
            }
            chips.put(chip("На карте","MAP",null,snapshot,()->pickOnMap(new SearchMode(mode.title,mode.role,mode.point,returnToSearch(),mode.categoryId)),false));
            add(object("kind",1,"chips",chips));
        }

        void historyRows(boolean full) {
            List<JSONObject> entries=new ArrayList<>();
            for(JSONObject entry:store.history()) {
                if(!mode.placesOnly() || "place".equals(entry.optString("kind")))entries.add(entry);
            }
            if(entries.isEmpty()) {
                if(full)note("История пока пуста");
                return;
            }
            if(full) {
                add(object("kind",6,"title","Очистить историю","action",callback(()->
                    new SlintAlert.Builder(activity,dark).setTitle("Очистить историю поиска?")
                        .setNegativeButton("Отмена",null).setPositiveButton("Очистить",(d,w)->{
                            if(!store.clearHistory())notifyMessage("Не удалось очистить историю");
                            refresh();
                        }).show())));
            } else heading("Недавние");
            for(int i=0;i<(full?entries.size():Math.min(5,entries.size()));i++) {
                JSONObject entry=entries.get(i);
                boolean direct=!mode.placesOnly() && "place".equals(entry.optString("kind"));
                String icon=historyIcon(entry);
                Runnable remove=full?()->{
                    if(!store.removeHistory(entry))notifyMessage("Не удалось удалить запрос");
                    refresh();
                }:null;
                if(direct) result(entry.optString("title"),"",icon,"",0,
                    ()->activateHistory(entry),"DIRECTIONS",()->routeTo(point(entry),endpointName(entry.optString("title"))),remove);
                else result(entry.optString("title"),"",icon,"",0,
                    ()->activateHistory(entry),"CLOSE",remove,null);
            }
        }

        void activateHistory(JSONObject entry) {
            if("query".equals(entry.optString("kind"))){
                String query=entry.optString("query");
                if(field.getText().toString().equals(query)){
                    switchTab(0);
                    if(results==null||!results.current(query,searchCatalogToken()))refresh();
                    else if(results.state==SearchState.UNAVAILABLE)retry();
                }else field.setText(query);
                hideKeyboard();
                return;
            }
            history(entry,mode,returnToSearch());
        }

        SearchTrail captureTrail() {
            int[] scroll=tabScroll.clone();
            scroll[tab]=scrollPosition;
            NativeSearchPage.Anchor[] anchors=nativeTabScroll.clone();
            if(nativePage!=null)anchors[tab]=nativePage.currentAnchor();
            return new SearchTrail(category,scroll,anchors,results);
        }

        Runnable returnToSearch() {
            String query=field.getText().toString();
            int previousTab=tab;
            SearchTrail trail=captureTrail();
            return ()->openSearch(query,previousTab,mode,trail,androidOnly);
        }

        void routeTo(LatLng point,String name) {
            Runnable returnTo=returnToSearch();
            dismiss();
            actions.destination(point,name,returnTo);
        }

        void selectCategory(List<JSONObject> groups) {
            String[] names=new String[groups.size()+2];
            names[0]="Все категории";
            names[1]="Без категории";
            for(int i=0;i<groups.size();i++)names[i+2]=groups.get(i).optString("name");
            new SlintAlert.Builder(activity,dark).setTitle("Категория")
                .setItems(names,(d,w)->{
                    category=w==0?null:w==1?"":groups.get(w-2).optString("id");
                    tabScroll[tab]=0;
                    nativeTabScroll[tab]=NativeSearchPage.Anchor.TOP;
                    refreshAt(0);
                }).show();
        }

        void editCategory(JSONObject group) {
            JSONObject item=group==null?object("id",id(),"name","","color",nextCategoryColor(store.read(PLACES)),"visible",true):group;
            java.util.function.Consumer<String> changed=saved->{
                category=saved.isEmpty()?null:saved;
                tabScroll[tab]=0;
                nativeTabScroll[tab]=NativeSearchPage.Anchor.TOP;
                refreshAt(0);
            };
            if(!openCategoryForm(item,group!=null,true,changed))nativeCategoryPopup(item,changed);
        }

        void bookmarks() {
            JSONObject snapshot=store.read(PLACES);
            List<JSONObject> groups=rows(snapshot.optJSONArray("categories"));
            if(category!=null&&!category.isEmpty()&&NativePlacesStore.find(groups,category)==null)category=null;
            if(!mode.placesOnly()) {
                Runnable create=()->editCategory(null);
                if(groups.isEmpty()) add(object("kind",7,"title","Создать категорию","icon","PLUS","action",callback(create)));
                else {
                    JSONObject selected=category==null?null:NativePlacesStore.find(groups,category);
                    Runnable edit=selected==null?null:()->editCategory(selected);
                    String title=category==null?"Все категории":category.isEmpty()?"Без категории":selected.optString("name");
                    add(object("kind",4,"title",title,"action",callback(()->selectCategory(groups)),
                        "color",category==null?0:Color.parseColor(color(snapshot,object("categoryId",category))),
                        "secondary",callback(edit),"secondaryIcon","EDIT","tertiary",callback(create)));
                }
            } else if(!groups.isEmpty()) {
                JSONObject selected=category==null?null:NativePlacesStore.find(groups,category);
                String title=category==null?"Все категории":category.isEmpty()?"Без категории":selected.optString("name");
                add(object("kind",4,"title",title,"action",callback(()->selectCategory(groups)),
                    "color",category==null?0:Color.parseColor(color(snapshot,object("categoryId",category)))));
            }
            boolean hasPlaces=false;
            for(JSONObject entry:rows(snapshot.optJSONArray("places"))) {
                if(category!=null&&!category.equals(entry.optString("categoryId")))continue;
                JSONObject group=NativePlacesStore.find(groups,entry.optString("categoryId"));
                String address=entry.optString("address");
                if(address.isEmpty())address=NativePlacesSearch.coordinateLabel(entry.optDouble("latitude"),entry.optDouble("longitude"));
                String subtitle=(category==null && group!=null?group.optString("name")+" · ":"")+address;
                hasPlaces=true;
                boolean direct=!mode.placesOnly();
                savedResult(snapshot,entry,false,subtitle,()->pickSaved(entry,mode,returnToSearch()),
                    direct?()->routeTo(point(entry),entry.optString("name")):null,direct?()->editor(entry,false,true,returnToSearch()):null);
            }
            if(!mode.placesOnly()) {
                if(!hasPlaces)note(category==null?"Сохранённых мест пока нет":"В этой категории пока нет мест");
                button("Добавить место","PLUS",()->openSearch("",0,new SearchMode("Добавить место","favorite",null,returnToSearch(),category)));
                boolean first=true;
                for(JSONObject entry:store.journeys()) {
                    if(category!=null&&!category.equals(entry.optString("categoryId")))continue;
                    if(first){heading("Маршруты");first=false;}
                    savedResult(snapshot,entry,true,mode(entry.optString("mode")),()->openJourney(entry,returnToSearch()),null,
                        ()->editor(entry,true,true,returnToSearch()));
                }
            } else if(!hasPlaces)note("Сохранённых мест пока нет");
        }

        List<JSONObject> matchingSaved(JSONObject snapshot,String query) {
            List<String> tokens=words(query);
            List<JSONObject> matches=new ArrayList<>();
            if(tokens.isEmpty())return matches;
            List<JSONObject> groups=rows(snapshot.optJSONArray("categories"));
            for(JSONObject entry:rows(snapshot.optJSONArray("places"))){
                JSONObject group=NativePlacesStore.find(groups,entry.optString("categoryId"));
                List<String> labels=words(entry.optString("name")+" "+entry.optString("address")+" "+
                    (group==null?"":group.optString("name")));
                if(tokens.stream().allMatch(token->labels.stream().anyMatch(label->label.startsWith(token)))){
                    matches.add(entry);
                    if(matches.size()==5)break;
                }
            }
            return matches;
        }

        void placeResult(String query,NativePlacesSearch.Hit hit){
            String icon=placeIcon(hit.kind());
            boolean direct=!mode.placesOnly();
            int stationColor="metro_station".equals(hit.kind())?metroColor(hit.subtitle()):0;
            result(hit.title(),hit.subtitle(),icon,"",stationColor,"bus_stop".equals(hit.kind()),
                ()->select(query,hit,mode,returnToSearch()),"DIRECTIONS",direct?()->{
                    store.remember(hit.history(query));
                    routeTo(new LatLng(hit.latitude(),hit.longitude()),endpointName(hit.title()));
                }:null,null);
        }

        void renderResults(String query,List<NativePlacesSearch.Hit> found){
            JSONObject snapshot=store.read(PLACES);
            List<JSONObject> bookmarks=matchingSaved(snapshot,query);
            List<NativePlacesSearch.Hit> routes=new ArrayList<>(),stations=new ArrayList<>(),addresses=new ArrayList<>();
            for(NativePlacesSearch.Hit hit:found){
                if(hit.route()){
                    if(!mode.placesOnly())routes.add(hit);
                }else if("metro_station".equals(hit.kind())||"bus_stop".equals(hit.kind())){
                    stations.add(hit);
                }else if(bookmarks.stream().noneMatch(p->equalPoint(new LatLng(hit.latitude(),hit.longitude()),p)))addresses.add(hit);
            }
            NativePlacesSearch.RouteQuery routeQuery=NativePlacesSearch.routeQuery(query,!mode.placesOnly());
            boolean recentOnly=routes.isEmpty()&&routeQuery!=null;
            List<JSONObject> history=routeQuery==null?List.of():store.history();
            if(routeQuery!=null) {
                List<NativePlacesSearch.Hit> merged=NativePlacesSearch.mergeRecentRoutes(routeQuery,routes,
                    NativePlacesSearch.recentRoutes(routeQuery,history));
                routes.clear();
                routes.addAll(merged);
            }
            boolean transitFirst=NativePlacesSearch.prioritiseTransit(query,stations);
            if(transitFirst)addresses.removeIf(address->stations.stream().anyMatch(station->
                Math.abs(address.latitude()-station.latitude())<.00001
                && Math.abs(address.longitude()-station.longitude())<.00001));
            Runnable locations=()->{
                if(!bookmarks.isEmpty()){
                    heading("Закладки");
                    for(JSONObject entry:bookmarks)
                        savedResult(snapshot,entry,false,entry.optString("address"),
                            ()->pickSaved(entry,mode,returnToSearch()),
                            mode.placesOnly()?null:()->routeTo(point(entry),entry.optString("name")),null);
                }
                if(!addresses.isEmpty()&&(!bookmarks.isEmpty()||(transitFirst&&(!routes.isEmpty()||!stations.isEmpty()))))heading("Места");
                for(NativePlacesSearch.Hit hit:addresses)placeResult(query,hit);
            };
            if(!transitFirst)locations.run();
            if(!routes.isEmpty()||!stations.isEmpty())heading(recentOnly?"Недавние маршруты":"Транспорт");
            for(NativePlacesSearch.Hit hit:routes){
                String kind=switch(hit.type()){
                    case "tram" -> "Трамвай";
                    case "trolley","trolleybus" -> "Троллейбус";
                    default -> "Автобус";
                };
                boolean recent="Из истории".equals(hit.subtitle());
                if(recent&&!recentOnly)kind+=" · Из истории";
                if(!recent&&routes.stream().anyMatch(other->other!=hit&&other.type().equals(hit.type())&&other.number().equals(hit.number())))
                    kind+=" · "+hit.subtitle();
                add(object("kind",8,"title",hit.number(),"subtitle",kind,"icon",transportIcon(hit.type()),
                    "action",callback(()->{
                        if(recent) {
                            for(JSONObject entry:history)if(hit.id().equals(entry.optString("routeId"))
                                && hit.type().equals(entry.optString("transportType"))){
                                history(entry,mode,returnToSearch());return;
                            }
                        }
                        select(query,hit,mode,returnToSearch());
                    })));
            }
            for(NativePlacesSearch.Hit hit:stations)placeResult(query,hit);
            if(transitFirst)locations.run();
        }

        void publishHits(String query,String catalog,int request,List<NativePlacesSearch.Hit> found,SearchState state) {
            if(!active(current,request))return;
            Runnable apply=()->{
                if(!active(current,request))return;
                if(!catalog.equals(searchCatalogToken())){refresh();return;}
                List<NativePlacesSearch.Hit> hits=state==SearchState.UNAVAILABLE&&found.isEmpty()
                    &&results!=null&&results.current(query,catalog)?results.hits:found;
                loading=state==SearchState.PENDING;
                results=new SearchResults(query,catalog,hits,state);
                resetRows();
                renderResults(query,hits);
                switch(state) {
                    case READY -> { if(rows.length()==0)note("Ничего не найдено"); }
                    case PENDING -> note("Поиск…");
                    case UNAVAILABLE -> unavailableNote(hits);
                }
                scrollStart=restoreScroll>0?restoreScroll:scrollPosition;
                if(state!=SearchState.PENDING)restoreScroll=0;
                scrollRevision++;
                publish();
            };
            if(touching)deferred=apply;else apply.run();
        }

        void find(String query) {
            int request=searchRevision;
            String catalog=searchCatalogToken();
            long version=search.generation();
            var camera=map.getCameraPosition();
            LatLng center=camera.target==null?new LatLng(59.934,30.335):camera.target;
            pending=()->worker.execute(()->{
                if(searchRevision!=request)return;
                try {
                    NativePlacesSearch.Answer found=search.query(query,center.getLatitude(),center.getLongitude(),camera.zoom,
                        !mode.placesOnly(),version,local->main.post(()->publishHits(query,catalog,request,local,SearchState.PENDING)));
                    main.post(()->publishHits(query,catalog,request,List.copyOf(found.hits()),
                        found.partial()?SearchState.UNAVAILABLE:SearchState.READY));
                }catch(Exception problem){
                    main.post(()->publishHits(query,catalog,request,List.of(),SearchState.UNAVAILABLE));
                }
            });
            main.postDelayed(pending,125);
        }
    }

    private static List<String> words(String text){
        List<String> result=new ArrayList<>();
        for(String word:text.toLowerCase(Locale.ROOT).replace('ё','е').split("[^\\p{L}\\p{N}]+"))
            if(!word.isEmpty())result.add(word);
        return result;
    }

    private static String endpointName(String name) {
        if(name==null)return "";
        String label=name.trim();
        if("Точка на карте".equals(label)||NativePlacesSearch.coordinate(label)!=null)return "";
        return label;
    }

    private static String[] splitLabel(String name,String subtitle){
        if(subtitle==null||subtitle.equals(name))subtitle="";
        if(subtitle.isEmpty()){
            var split=java.util.regex.Pattern.compile("^(.+?(?:,\\s*\\d+[\\p{L}\\d/\\-]*)?),\\s+([^\\d].*)$").matcher(name);
            if(split.matches())return new String[]{split.group(1),split.group(2)};
        }
        return new String[]{name,subtitle};
    }

    private static int metroColor(String subtitle){
        return switch(subtitle){
            case "Метро · Кировско-Выборгская" -> 0xffd9534f;
            case "Метро · Московско-Петроградская" -> 0xff223af0;
            case "Метро · Невско-Василеостровская" -> 0xff5cb85c;
            case "Метро · Лахтинско-Правобережная" -> 0xfff0ad4e;
            case "Метро · Фрунзенско-Приморская" -> 0xff6f5499;
            case "Метро · Красносельско-Калининская" -> 0xff8b5a35;
            default -> 0;
        };
    }

    private static String transportIcon(String type) {
        return switch(type) {
            case "tram" -> "TRAM";
            case "trolley","trolleybus" -> "TROLLEY";
            case "metro","subway" -> "METRO";
            default -> "CITYBUS";
        };
    }

    private static String placeIcon(String kind) {
        return switch(kind){
            case "metro_station" -> "METRO";
            case "bus_stop" -> "CITYBUS";
            default -> "PIN";
        };
    }

    private static String historyIcon(JSONObject entry) {
        return switch(entry.optString("kind")){
            case "transport" -> transportIcon(entry.optString("transportType"));
            case "place" -> placeIcon(entry.optString("placeKind"));
            default -> "HISTORY";
        };
    }

    private static String markerText(JSONObject entry,boolean journey) {
        JSONObject marker=entry.optJSONObject("marker");
        if(marker==null)return "";
        String custom=cleanMarker(marker.optString("text"));
        if(!custom.isEmpty())return custom;
        String icon=marker.optString("icon");
        return !icon.isEmpty()&&markerSymbol(icon).isEmpty()?glyph(entry,journey):"";
    }

    private static String markerIcon(JSONObject entry,boolean journey) {
        JSONObject marker=entry.optJSONObject("marker");
        if(marker!=null) {
            String icon=markerSymbol(marker.optString("icon"));
            if(!icon.isEmpty())return icon;
        }
        if(journey)return "ROUTE";
        return switch(entry.optString("role")) {
            case "home" -> "HOME";
            case "work" -> "WORK";
            default -> "BOOKMARK";
        };
    }

    private static String markerSymbol(String key) {
        return switch(key) {
            case "home" -> "HOME";
            case "work" -> "WORK";
            case "favorite" -> "BOOKMARK";
            case "pin" -> "PIN";
            case "bus" -> "BUS";
            case "bicycle" -> "BIKE";
            case "star" -> "STAR";
            case "restaurant" -> "RESTAURANT";
            case "local_cafe" -> "CAFE";
            case "shopping_cart" -> "CART";
            case "school" -> "SCHOOL";
            case "park" -> "PARK";
            case "local_hospital" -> "HOSPITAL";
            case "sports_soccer" -> "SOCCER";
            case "train" -> "TRAIN";
            case "hotel" -> "HOTEL";
            case "local_gas_station" -> "GAS";
            default -> "";
        };
    }

    private void closeSearch(SearchMode mode) {
        dismiss();
        if(mode.returnTo!=null)mode.returnTo.run();
    }

    private void schedule(String query, LinearLayout list, TextView status, SlintAlert current, SearchMode mode) {
        if (query.length() < 2 && NativePlacesSearch.routeQuery(query,!mode.placesOnly()) == null) {
            list.addView(actionButton("Указать на карте",()->pickOnMap(mode)));
            inlineHistory(list,mode,5);
            return;
        }
        status.setText("Поиск…");
        status.setVisibility(View.VISIBLE);
        int request = searchRevision;
        long version=search.generation();
        var camera = map.getCameraPosition();
        LatLng center = camera.target == null ? new LatLng(59.934, 30.335) : camera.target;
        pending = () -> worker.execute(() -> {
            if(searchRevision!=request)return;
            try {
                NativePlacesSearch.Answer answer=search.query(query,center.getLatitude(),center.getLongitude(),camera.zoom,
                    !mode.placesOnly(),version,null);
                List<NativePlacesSearch.Hit> found = answer.hits();
                main.post(() -> {
                    if (!active(current, request)) return;
                    list.removeAllViews();
                    int count = 0;
                    for (NativePlacesSearch.Hit hit : found) {
                        if (mode.placesOnly() && hit.route()) continue;
                        JSONObject mark=object("icon",hit.route()?transportIcon(hit.type()):placeIcon(hit.kind()),
                            "accented","bus_stop".equals(hit.kind()),
                            "color","metro_station".equals(hit.kind())?metroColor(hit.subtitle()):0);
                        searchRow(list,mark,hit.title(),hit.subtitle(),()->select(query,hit,mode));
                        count++;
                    }
                    status.setText(answer.partial()?"Сетевой поиск недоступен":count == 0 ? "Ничего не найдено" : "");
                    status.setVisibility(answer.partial()||count == 0 ? View.VISIBLE : View.GONE);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (active(current, request)) status.setText("Поиск недоступен. Уточните запрос или проверьте сеть.");
                });
            }
        });
        main.postDelayed(pending, 150);
    }

    private void inlineHistory(LinearLayout list,SearchMode mode,int limit) {
        if(limit<=0)return;
        int count=0;
        for(JSONObject entry:store.history()){
            if(!"place".equals(entry.optString("kind")))continue;
            if(count==0){
                TextView heading=text("Недавние",13);
                heading.setTextColor(MaterialPalette.of(dark).muted);
                heading.setPadding(dp(4),dp(6),dp(4),dp(4));
                list.addView(heading);
            }
            searchRow(list,object("icon",historyIcon(entry)),entry.optString("title"),entry.optString("query"),
                ()->history(entry,mode));
            if(++count>=limit)break;
        }
    }

    boolean pick(LatLng point) {
        if(endPointSearch())return true;
        if (pickingMode == null || closed) return false;
        map.animateCamera(NativeMapActivity.centerPoint(map,point,map.getZoom()),250);
        return true;
    }

    boolean back() {
        if(SlintPointCard.back(activity))return true;
        if(endPointSearch())return true;
        if (pickingMode == null) return false;
        SearchMode mode = pickingMode;
        closeMapPick();
        if(mode.returnTo!=null)mode.returnTo.run();
        else if(mode.point==null)openSearch("",0,mode);
        return true;
    }

    void cancelPointSelection() {
        endPointSearch();
        closeMapPick();
    }

    private void closeMapPick() {
        pickingMode = null;
        if (picker == null) return;
        if (picker.getParent() instanceof ViewGroup parent) parent.removeView(picker);
        picker = null;
        if (activity instanceof NativeMapActivity screen) screen.controls().pointPicking(false);
    }

    private void pickOnMap(SearchMode mode) {
        dismiss();
        closePlace();
        if (!(activity.findViewById(android.R.id.content) instanceof FrameLayout root)) return;
        closeMapPick();
        pickingMode = mode;
        picker = new FrameLayout(activity);
        View mark=new View(activity){
            final Paint fill=new Paint(Paint.ANTI_ALIAS_FLAG);
            final android.graphics.Path outline=new android.graphics.Path();
            @Override protected void onDraw(Canvas canvas){
                super.onDraw(canvas);
                canvas.save();
                canvas.scale(getWidth()/48f,getHeight()/48f);
                outline.reset();
                outline.moveTo(24,43);
                outline.cubicTo(19,37,9,29,9,20);
                outline.cubicTo(9,0,39,0,39,20);
                outline.cubicTo(39,29,29,37,24,43);
                outline.close();
                fill.setColor(0xff2866da);
                fill.setStyle(Paint.Style.FILL);
                canvas.drawPath(outline,fill);
                fill.setStyle(Paint.Style.STROKE);
                fill.setStrokeWidth(3);
                fill.setColor(Color.WHITE);
                canvas.drawPath(outline,fill);
                fill.setStyle(Paint.Style.FILL);
                canvas.drawCircle(24,20,6.5f,fill);
                canvas.restore();
            }
        };
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        mark.setTranslationY(-dp(19));
        picker.addView(mark,new FrameLayout.LayoutParams(dp(48),dp(48),Gravity.CENTER));
        picker.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(activity instanceof NativeMapActivity screen){
                int[] overlay=new int[2],mapOrigin=new int[2];
                v.getLocationOnScreen(overlay);screen.mapView().getLocationOnScreen(mapOrigin);
                mark.setTranslationX(mapOrigin[0]-overlay[0]+(screen.mapView().getWidth()-v.getWidth())/2f);
                mark.setTranslationY(mapOrigin[1]-overlay[1]+(screen.mapView().getHeight()-v.getHeight())/2f-dp(19));
            }
        });

        LinearLayout panel = new LinearLayout(activity);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(7),dp(7),dp(7),dp(7));
        panel.setBackground(round(dark?0xff1e2127:Color.WHITE,26));
        panel.setElevation(dp(5));
        Button cancel=iconControl("CLOSE","Отменить выбор",dark?0xffe7e9ed:0xff1e2430,()->back());
        Button confirm = actionButton("Выбрать точку",()-> {
            // Guidance can pad the camera, but the pin stays at the physical map centre.
            View viewport=activity instanceof NativeMapActivity screen ? screen.mapView() : root;
            LatLng point=map.getProjection().fromScreenLocation(new PointF(viewport.getWidth()/2f,viewport.getHeight()/2f));
            if(point==null)return;
            closeMapPick();
            choosePoint(point,"Точка на карте",NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude()),
                mode,mode.returnTo,false);
        });
        confirm.setTextColor(dark?0xff183058:Color.WHITE);
        confirm.setBackground(round(dark?0xff9abbf5:0xff305fbc,18));
        confirm.setTextSize(15);
        panel.addView(cancel,new LinearLayout.LayoutParams(dp(44),dp(44)));
        LinearLayout.LayoutParams confirmParams = new LinearLayout.LayoutParams(0,dp(48),1);
        confirmParams.leftMargin = dp(8);
        panel.addView(confirm,confirmParams);
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,Gravity.BOTTOM);
        int bottom=root.getRootWindowInsets()==null?dp(24):root.getRootWindowInsets().getSystemWindowInsetBottom();
        panelParams.setMargins(dp(10),0,dp(10),Math.max(bottom,dp(12)));
        picker.addView(panel,panelParams);
        if (activity instanceof NativeMapActivity screen) screen.controls().pointPicking(true);
        root.addView(picker,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void pickSaved(JSONObject entry,SearchMode mode) {
        pickSaved(entry,mode,mode.returnTo);
    }

    private void pickSaved(JSONObject entry,SearchMode mode,Runnable returnTo) {
        choosePoint(point(entry),entry.optString("name"),entry.optString("address"),mode,returnTo);
    }

    private void select(String query, NativePlacesSearch.Hit hit, SearchMode mode) {
        select(query,hit,mode,mode.returnTo);
    }

    private void select(String query, NativePlacesSearch.Hit hit, SearchMode mode,Runnable returnTo) {
        store.remember(hit.history(query));
        if (hit.route()) {
            dismiss();
            actions.line(hit.id(),hit.title(),returnTo);
        } else if(!mode.placesOnly()&&"bus_stop".equals(hit.kind())){
            LatLng point=new LatLng(hit.latitude(),hit.longitude());
            center(point);
            stop(point,hit.title(),returnTo,true);
        } else {
            LatLng point=new LatLng(hit.latitude(),hit.longitude());
            if(!mode.placesOnly()&&"metro_station".equals(hit.kind())){
                dismiss();
                if(actions.metroStation(hit.id(),point,returnTo))return;
            }
            choosePoint(point,hit.title(),hit.subtitle(),mode,returnTo);
        }
    }

    private void history(JSONObject row,SearchMode mode) { history(row,mode,mode.returnTo); }

    private void history(JSONObject row,SearchMode mode,Runnable returnTo) {
        String kind=row.optString("kind");
        if (!mode.placesOnly() && "transport".equals(kind) && row.has("routeId")) {
            store.remember(row);
            dismiss();
            String stopId=row.optString("stopId");
            int direction=row.optInt("direction");
            actions.line(row.optString("routeId"),row.optString("title"),returnTo,
                stopId.matches("[1-9][0-9]{0,15}")?stopId:"",direction==1||direction==2?direction:0);
        } else if ("place".equals(kind)) {
            store.remember(row);
            LatLng point=point(row);
            if(!mode.placesOnly()&&"bus_stop".equals(row.optString("placeKind"))){
                center(point);
                stop(point,row.optString("title"),returnTo,true);
                return;
            }
            if(!mode.placesOnly()&&"metro_station".equals(row.optString("placeKind"))){
                dismiss();
                if(actions.metroStation(row.optString("placeId"),point,returnTo))return;
            }
            choosePoint(point,row.optString("title"),row.optString("subtitle",
                NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude())),mode,returnTo);
        } else openSearch(row.optString("query"),0,mode);
    }

    private void choosePoint(LatLng point,String name,String subtitle,SearchMode mode) {
        choosePoint(point,name,subtitle,mode,mode.returnTo);
    }

    private void choosePoint(LatLng point,String name,String subtitle,SearchMode mode,Runnable returnTo) {
        choosePoint(point,name,subtitle,mode,returnTo,true);
    }

    private void choosePoint(LatLng point,String name,String subtitle,SearchMode mode,Runnable returnTo,boolean move) {
        dismiss();
        if(mode.point!=null) {
            mode.point.accept(point,endpointName(name));
        } else {
            if(move)center(point);
            if(mode.role!=null)editPicked(point,name,subtitle,mode.role,returnTo,mode.categoryId);
            else details(point,name,subtitle,returnTo);
        }
    }

    private void editPicked(LatLng point,String name,String subtitle,String role) {
        editPicked(point,name,subtitle,role,null);
    }

    private void editPicked(LatLng point,String name,String subtitle,String role,Runnable returnTo) {
        editPicked(point,name,subtitle,role,returnTo,null);
    }

    private void editPicked(LatLng point,String name,String subtitle,String role,Runnable returnTo,String category) {
        editor(object("id",id(),"role",role,"name",clip(name,80),"address",clip(subtitle,240),
            "latitude",point.getLatitude(),"longitude",point.getLongitude(),"categoryId",category==null?"":category,
            "pinned",false),false,false,returnTo);
    }

    private Button actionButton(String name,Runnable action) {
        Button button = SlintRender.button(activity);
        button.setText(name);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setPadding(dp(8),0,dp(8),0);
        MaterialPalette colors=MaterialPalette.of(dark);
        button.setTextColor(colors.accent);
        button.setElevation(0);
        button.setStateListAnimator(null);
        button.setBackground(pressSurface(colors.container,22));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private Button iconControl(String icon,String label,int color,Runnable callback) {
        Button button = actionButton("",callback);
        SlintRender.icon(button,icon,color,dp(21));
        button.setGravity(Gravity.CENTER);
        button.setContentDescription(label);
        button.setTextColor(color);
        button.setBackground(pressSurface(Color.TRANSPARENT,24));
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

    private android.graphics.drawable.RippleDrawable pressSurface(int fill,int radius) {
        return new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(dark?0x24ffffff:0x18000000),
            round(fill,radius),round(Color.WHITE,radius));
    }

    private void searchRow(LinearLayout list,JSONObject badge,String title,String subtitle,Runnable action) {
        String[] labelsText=splitLabel(title,subtitle);
        title=labelsText[0];subtitle=labelsText[1];
        MaterialPalette colors=MaterialPalette.of(dark);
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setTag("endpoint-result");
        row.setMinimumHeight(dp(subtitle.isEmpty()?56:64));
        row.setPadding(dp(4),dp(6),dp(4),dp(6));
        row.setBackground(pressSurface(Color.TRANSPARENT,14));
        row.addView(NativeSearchPage.placeBadge(activity,dark,badge,36,
            badge.optInt("color")!=0&&!"METRO".equals(badge.optString("icon"))));
        LinearLayout labels = column();
        TextView name = text(title,16);
        name.setMaxLines(2);
        name.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        labels.addView(name);
        if (!subtitle.isEmpty()) {
            TextView description = text(subtitle,14);
            description.setMaxLines(2);
            description.setTextColor(colors.muted);
            description.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            labels.addView(description);
        }
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1);
        labelParams.leftMargin = dp(12);
        row.addView(labels,labelParams);
        row.setContentDescription(subtitle.isEmpty()?title:title+" · "+subtitle);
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
        map.animateCamera(NativeMapActivity.centerPoint(map,point, Math.max(15.6, map.getCameraPosition().zoom)), 570);
    }
    void place(LatLng point) {
        if (pick(point)) return;
        if (Math.abs(point.getLatitude()) > 85) return;
        details(point, "Точка на карте", NativePlacesSearch.coordinateLabel(point.getLatitude(), point.getLongitude()));
    }
    void stop(LatLng point,String name,String type){stop(point,name,null,false,type);}

    private void stop(LatLng point,String name,Runnable returnTo,boolean pinned){
        stop(point,name,returnTo,pinned,"");
    }

    private void stop(LatLng point,String name,Runnable returnTo,boolean pinned,String type){
        stop(point,name,returnTo,pinned,type,"");
    }

    void stop(LatLng point,String name,Runnable returnTo,boolean pinned,String type,String platformId){
        dismiss();
        closePlace();
        if(activity instanceof NativeMapActivity screen&&pinned)screen.selectMapPlace(point,LabTransit.displayName(name));
        new StopPanel(point,name,returnTo,pinned,type,platformId).open();
    }

    private record StopRoute(String id,String type,String number,String detail,int direction){
        StopRoute withDirection(int value) {
            return new StopRoute(id,type,number,detail,value==1||value==2?value:0);
        }
    }
    private record StopPlatform(String id,String name,String type,LatLng point,List<StopRoute> routes){}
    private static double stopDistance(LatLng a,LatLng b){
        return Math.hypot((a.getLongitude()-b.getLongitude())*111320*Math.cos(Math.toRadians(
            (a.getLatitude()+b.getLatitude())/2)),(a.getLatitude()-b.getLatitude())*111320);
    }
    private static String stopKey(String name){
        List<String> words=new ArrayList<>();
        for(String word:words(name.replaceAll("(?iu)пр\\s*-\\s*кт","проспект"))){
            words.add(switch(word){
                case "ул" -> "улица";
                case "пр","просп" -> "проспект";
                case "пл" -> "площадь";
                case "наб" -> "набережная";
                case "пер" -> "переулок";
                case "ст" -> "станция";
                default -> word;
            });
        }
        java.util.Collections.sort(words);
        return String.join(" ",words);
    }
    private static List<StopPlatform> nearbyPlatforms(LatLng point,String name,List<StopPlatform> all,boolean complete){
        List<StopPlatform> nearby=new ArrayList<>(),exact=new ArrayList<>(),close=new ArrayList<>();
        String key=stopKey(name);
        for(StopPlatform platform:all){
            double meters=stopDistance(point,platform.point);
            if(meters>70)continue;
            nearby.add(platform);
            if(!key.isEmpty()&&key.equals(stopKey(platform.name))){
                exact.add(platform);
                if(meters<=35)close.add(platform);
            }
        }
        if(complete&&close.size()==1)return close;
        List<StopPlatform> result=exact.isEmpty()?nearby:exact;
        result.sort(java.util.Comparator.comparingDouble(platform->stopDistance(point,platform.point)));
        return result;
    }
    private static boolean surfaceType(String type){
        return "bus".equals(type)||"tram".equals(type)||"trolley".equals(type);
    }
    private static String stopType(String type){
        return switch(type){case "tram"->"Трамвай";case "trolley"->"Троллейбус";default->"Автобус";};
    }
    private static String readStopData(java.io.InputStream stream,int limit) throws java.io.IOException {
        try(java.io.InputStream in=stream;java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream()){
            byte[] buffer=new byte[8192];
            int count;
            while((count=in.read(buffer))!=-1){
                if(out.size()+count>limit)throw new java.io.IOException("Слишком большой ответ");
                out.write(buffer,0,count);
            }
            return out.toString(java.nio.charset.StandardCharsets.UTF_8.name());
        }
    }

    /** The compact place controls also appear on map-anchored custom objects. */
    List<SlintMapPopup.Action> popupPlaceActions(LatLng point,String name,String subtitle,Runnable reopen){
        int accent=dark?0xffbdd2f8:0xff224f9e;
        boolean saved=false;
        try{saved=store.places().stream().anyMatch(entry->equalPoint(point,entry));}catch(RuntimeException ignored){}
        return List.of(
            new SlintMapPopup.Action("Сюда","DIRECTIONS",accent,()->{
                dismiss();actions.destination(point,endpointName(name),reopen);
            },true),
            new SlintMapPopup.Action("","FROM",accent,()->{
                dismiss();actions.origin(point,endpointName(name),reopen);
            },false,false,"Отсюда"),
            new SlintMapPopup.Action("",saved?"BOOKMARK":"BOOKMARK_ADD",accent,
                ()->savePoint(point,name,subtitle,reopen),false,saved,saved?"Изменить закладку":"Сохранить место"));
    }

    private final class StopPanel {
        private LatLng point;
        private String name,type;
        private final LatLng initialPoint;
        private final String initialName,initialType,initialPlatform;
        private String currentPlatform;
        private final Runnable returnTo;
        private final boolean pinned;
        private final LinearLayout card=column(),body=column();
        private final TextView heading=text("",16),status=text("",12);
        private final LinearLayout controls=new LinearLayout(activity);
        private List<StopPlatform> alternatives=List.of();
        private volatile boolean detached;
        private volatile okhttp3.Call call;
        private SlintMapPopup popup;
        private String message="";
        private List<SlintMapPopup.Action> entries=List.of(),footer=List.of();
        private boolean chips;
        private boolean fallbackShown;

        StopPanel(LatLng point,String name,Runnable returnTo,boolean pinned,String type,String platformId){
            initialPlatform=platformId==null?"":platformId;
            currentPlatform=initialPlatform;
            this.point=initialPoint=point;
            this.name=initialName=name;
            this.type=initialType=type;
            this.returnTo=returnTo;
            this.pinned=pinned;
        }
        void open(){
            popup=SlintMapPopup.create(activity,dark,()->point,map,this::close,this::openFallback);
            if(popup!=null)popup.onDismiss(this::cancel);
            else openFallback();
            if(!detached)load();
        }
        private void close(){
            if(pinned&&activity instanceof NativeMapActivity screen)screen.clearMapPlace();
            if(returnTo!=null)returnTo.run();
        }
        private void cancel(){
            detached=true;
            okhttp3.Call pending=call;
            if(pending!=null)pending.cancel();
        }
        private void openFallback(){
            if(fallbackShown)return;
            popup=null;
            fallbackShown=true;
            card.setPadding(dp(12),dp(6),dp(12),dp(12));
            LinearLayout header=new LinearLayout(activity);
            header.setGravity(Gravity.CENTER_VERTICAL);
            heading.setCompoundDrawablePadding(dp(9));
            heading.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
            heading.setMaxLines(3);
            header.addView(heading,new LinearLayout.LayoutParams(0,dp(46),1));
            header.addView(iconControl("CLOSE","Закрыть остановку",dark?0xffe7e9ed:0xff1e2430,
                ()->SlintPointCard.back(activity)),dp(44),dp(44));
            card.addView(header);
            card.addView(controls);
            status.setTextColor(dark?0xffa6adb9:0xff606a7b);
            card.addView(status);
            ScrollView scroll=new ScrollView(activity){
                @Override protected void onMeasure(int width,int height){
                    int available=dp(180);
                    if(MeasureSpec.getMode(height)!=MeasureSpec.UNSPECIFIED)available=Math.min(available,MeasureSpec.getSize(height));
                    super.onMeasure(width,MeasureSpec.makeMeasureSpec(available,MeasureSpec.AT_MOST));
                }
            };
            scroll.setVerticalScrollBarEnabled(false);
            scroll.addView(body);
            card.addView(scroll,new LinearLayout.LayoutParams(-1,-2));
            card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
                public void onViewAttachedToWindow(View v){}
                public void onViewDetachedFromWindow(View v){cancel();}
            });
            if(!SlintPointCard.showStop(activity,card,dark,()->point,map,this::close)){
                cancel();
                return;
            }
            publish();
        }

        private int tint(String mode){
            String value=LabTransit.color(mode);
            return value==null?(dark?0xffbdd2f8:0xff224f9e):Color.parseColor(value);
        }

        private List<SlintMapPopup.Action> placeActions(){
            LatLng location=point;
            String title=name,kind=type,platform=currentPlatform;
            return popupPlaceActions(location,title,"",()->stop(location,title,returnTo,pinned,kind,platform));
        }

        private void publish(){
            if(detached||closed)return;
            String mark=switch(type){
                case "bus" -> "BUS";
                case "tram" -> "TRAM_ROUTE";
                case "trolley","trolleybus" -> "TROLLEY_ROUTE";
                default -> "STOP";
            };
            String title=name.trim().isEmpty()?"Остановка":LabTransit.displayName(name);
            List<SlintMapPopup.Action> actions=placeActions();
            if(popup!=null){
                popup.update(title,mark,tint(type),"",message,actions,entries,chips,footer);
                return;
            }
            // Android controls are kept for TalkBack, enlarged text and devices
            // where the Slint renderer is unavailable.
            SlintRender.icon(heading,mark,tint(type),dp(19));
            heading.setText(title);
            controls.removeAllViews();
            for(SlintMapPopup.Action action:actions){
                Button button=fallbackButton(action,false);
                LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(
                    action.label().isEmpty()?dp(44):0,dp(44),action.label().isEmpty()?0:1);
                params.rightMargin=dp(5);
                controls.addView(button,params);
            }
            status.setText(message);
            status.setVisibility(message.isEmpty()?View.GONE:View.VISIBLE);
            body.removeAllViews();
            if(chips){
                LinearLayout row=null;
                int count=0;
                for(SlintMapPopup.Action entry:entries){
                    if(count%4==0){
                        row=new LinearLayout(activity);
                        body.addView(row,-1,dp(42));
                    }
                    LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(0,dp(36),1);
                    params.rightMargin=dp(4);
                    row.addView(fallbackButton(entry,true),params);
                    count++;
                }
            }else for(SlintMapPopup.Action entry:entries)body.addView(fallbackButton(entry,false),-1,dp(44));
            for(SlintMapPopup.Action action:footer)body.addView(fallbackButton(action,false),-1,dp(44));
            card.requestLayout();
            SlintPointCard.repositionStop(card);
        }

        private Button fallbackButton(SlintMapPopup.Action action,boolean chip){
            Button button=actionButton(action.label(),action.command());
            button.setContentDescription(action.description());
            int foreground=action.primary()?(dark?0xff142d54:Color.WHITE):chip?(dark?0xffe7e9ed:0xff1e2430):action.tint();
            button.setTextColor(foreground);
            button.setBackground(round(action.primary()?(dark?0xff9abbf5:0xff305fbc):
                action.active()?(dark?0xff2c3b54:0xffe4edff):(dark?0xff2a2f38:0xfff0f3f8),chip?8:17));
            if(!action.mark().isEmpty())SlintRender.icon(button,action.mark(),chip?action.tint():foreground,dp(18));
            button.setCompoundDrawablePadding(dp(5));
            button.setMinWidth(0);
            return button;
        }

        private void setContent(String text,List<SlintMapPopup.Action> list,boolean asChips,List<SlintMapPopup.Action> buttons){
            message=text;
            entries=List.copyOf(list);
            chips=asChips;
            footer=List.copyOf(buttons);
            publish();
        }
        void load(){
            setContent("Загружаю маршруты…",List.of(),false,List.of());
            LatLng requested=point;
            String requestedName=name;
            worker.execute(()->{
                try{
                    List<StopPlatform> platforms=localPlatforms(requested,requestedName);
                    boolean local=!platforms.isEmpty();
                    boolean exactLocal=!initialPlatform.isEmpty() && platforms.stream()
                        .anyMatch(candidate->initialPlatform.equals(candidate.id));
                    if(!exactLocal && initialPlatform.matches("[1-9][0-9]{0,15}")){
                        // The selected line already has the exact boarding platform.
                        // Prefer it over an approximate name / radius match.
                        try{
                            JSONObject raw=(JSONObject)request("/"+initialPlatform,null);
                            StopPlatform exact=portalPlatform(raw);
                            if(exact!=null && initialPlatform.equals(exact.id)
                                    && stopDistance(requested,exact.point)<=75){
                                List<StopRoute> routes=portalRoutes(raw.optJSONArray("Routes"));
                                main.post(()->{
                                    if(detached||closed)return;
                                    alternatives=List.of(exact);
                                    point=exact.point;
                                    name=exact.name;
                                    if(!exact.type.isEmpty())type=exact.type;
                                    if(pinned&&activity instanceof NativeMapActivity screen)
                                        screen.selectMapPlace(point,LabTransit.displayName(name));
                                    renderRoutes(routes,false,exact);
                                });
                                return;
                            }
                        }catch(Exception unavailable){
                            if(detached||closed)return;
                        }
                    }
                    if(!local)platforms=onlinePlatforms(requested,requestedName);
                    List<StopPlatform> result=platforms;
                    main.post(()->{
                        if(detached||closed)return;
                        alternatives=result;
                        StopPlatform exact=initialPlatform.isEmpty()?null:result.stream()
                            .filter(candidate->initialPlatform.equals(candidate.id)).findFirst().orElse(null);
                        if(exact!=null)select(exact,local);
                        else if(result.isEmpty())failure("Площадка не найдена");
                        else if(initialPlatform.isEmpty()&&result.size()==1&&stopDistance(requested,result.get(0).point)<=35
                            &&stopKey(requestedName).equals(stopKey(result.get(0).name)))select(result.get(0),local);
                        else showPlatforms(local);
                    });
                }catch(Exception failure){
                    main.post(()->{if(!detached&&!closed)failure("Не удалось загрузить маршруты");});
                }
            });
        }
        void failure(String message){
            setContent(message,List.of(),false,List.of(
                new SlintMapPopup.Action("Повторить","",tint(""),this::load)));
        }
        void showPlatforms(boolean local){
            currentPlatform="";
            point=initialPoint;
            name=initialName;
            type=initialType;
            if(pinned&&activity instanceof NativeMapActivity screen)screen.selectMapPlace(point,LabTransit.displayName(name));
            List<SlintMapPopup.Action> buttons=new ArrayList<>();
            for(StopPlatform candidate:alternatives){
                String label=LabTransit.displayName(candidate.name)+" · "+Math.round(stopDistance(point,candidate.point))+" м";
                buttons.add(new SlintMapPopup.Action(label,transportIcon(candidate.type),tint(candidate.type),
                    ()->select(candidate,local),false,false,stopType(candidate.type)+", "+label));
            }
            setContent(local?"Площадки из сохранённых схем":"Выберите площадку",buttons,false,List.of());
        }
        void select(StopPlatform platform,boolean local){
            currentPlatform=platform.id;
            point=platform.point;
            name=platform.name;
            if(platform.type!=null&&!platform.type.isEmpty())type=platform.type;
            if(pinned&&activity instanceof NativeMapActivity screen)screen.selectMapPlace(point,LabTransit.displayName(name));
            setContent("Загружаю маршруты…",List.of(),false,List.of());
            if(local){renderRoutes(platform.routes,true,platform);return;}
            worker.execute(()->{
                try{
                    JSONObject answer=(JSONObject)request("/"+platform.id,null);
                    StopPlatform actual=portalPlatform(answer);
                    if(actual==null||!platform.id.equals(actual.id)||stopDistance(platform.point,actual.point)>75)
                        throw new java.io.IOException("Площадка не найдена");
                    List<StopRoute> result=portalRoutes(answer.optJSONArray("Routes"));
                    main.post(()->{
                        if(closed||detached)return;
                        point=actual.point;
                        name=actual.name;
                        type=actual.type;
                        if(pinned&&activity instanceof NativeMapActivity screen)screen.selectMapPlace(point,LabTransit.displayName(name));
                        renderRoutes(result,false,actual);
                    });
                }catch(Exception error){
                    main.post(()->{
                        if(closed||detached)return;
                        // A request for more routes preserves the saved list
                        // when the portal is unavailable.
                        if(!platform.routes.isEmpty())renderRoutes(platform.routes,true,platform);
                        else failure("Не удалось загрузить маршруты");
                    });
                }
            });
        }
        void renderRoutes(List<StopRoute> routes,boolean local,StopPlatform platform){
            currentPlatform=platform.id;
            List<SlintMapPopup.Action> items=new ArrayList<>(),buttons=new ArrayList<>();
            for(StopRoute route:routes){
                String label=stopType(route.type)+" "+route.number;
                Runnable back=()->stop(point,name,returnTo,pinned,type,platform.id);
                items.add(new SlintMapPopup.Action(route.number,transportIcon(route.type),tint(route.type),
                    ()->{
                        JSONObject entry=NativePlacesSearch.Hit.route(label,route.detail,route.id,route.type,route.number).history(label);
                        String stopId=platform.id.matches("[1-9][0-9]{0,15}")?platform.id:"";
                        if("transport".equals(entry.optString("kind"))){
                            if(!stopId.isEmpty())put(entry,"stopId",stopId);
                            if(route.direction!=0)put(entry,"direction",route.direction);
                        }
                        store.remember(entry);
                        dismiss();
                        actions.line(route.id,label,back,stopId,route.direction);
                    },false,false,
                    label+(route.detail.isEmpty()?"":" · "+route.detail)));
            }
            if(local)buttons.add(new SlintMapPopup.Action("Запросить все","",tint(""),()->select(platform,false)));
            if(alternatives.size()>1)buttons.add(new SlintMapPopup.Action("Другие площадки","",tint(""),()->showPlatforms(local)));
            setContent(routes.isEmpty()?"Портал не указал маршруты":local?"Сохранённые маршруты":"",items,true,buttons);
        }
        Object request(String path,okhttp3.RequestBody body) throws Exception{
            if(detached)throw new java.io.IOException("Загрузка отменена");
            var builder=new okhttp3.Request.Builder().url("https://transport.orgp.spb.ru/api/visary/stop"+path)
                .header("Accept","application/json");
            if(body!=null)builder.post(body);
            okhttp3.Call pending=STOP_HTTP.newCall(builder.build());
            call=pending;
            if(detached)pending.cancel();
            try(okhttp3.Response response=pending.execute()){
                if(response.code()==204)return null;
                if(!response.isSuccessful()||response.body()==null)throw new java.io.IOException("Ошибка портала");
                if(response.body().contentLength()>1024*1024)throw new java.io.IOException("Слишком большой ответ");
                return new org.json.JSONTokener(readStopData(response.body().byteStream(),1024*1024)).nextValue();
            }finally{if(call==pending)call=null;}
        }
        List<StopPlatform> onlinePlatforms(LatLng location,String title) throws Exception{
            double dy=70./111320,dx=dy/Math.max(.1,Math.cos(Math.toRadians(location.getLatitude())));
            var query=new okhttp3.FormBody.Builder().add("skip","0").add("take","50")
                .add("topLeftLat",decimal(location.getLatitude()+dy)).add("topLeftLon",decimal(location.getLongitude()-dx))
                .add("bottomRightLat",decimal(location.getLatitude()-dy)).add("bottomRightLon",decimal(location.getLongitude()+dx)).build();
            Object data=request("/all",query);
            if(data==null)return List.of();
            if(!(data instanceof org.json.JSONArray entries)||entries.length()>50)throw new java.io.IOException("Ошибка портала");
            List<StopPlatform> found=new ArrayList<>();
            for(JSONObject item:rows(entries)){
                StopPlatform candidate=portalPlatform(item);
                if(candidate!=null)found.add(candidate);
            }
            return nearbyPlatforms(location,title,found,entries.length()<50);
        }
        List<StopPlatform> localPlatforms(LatLng location,String title){
            TransitPackStore pack=routePack;
            if(pack==null)return List.of();
            try{
                JSONObject record=pack.record();
                if(record==null)return List.of();
                java.io.InputStream in=pack.open(record.getString("version")+"/index.json");
                if(in==null)return List.of();
                JSONObject index=new JSONObject(readStopData(in,16*1024*1024));
                JSONObject stops=index.getJSONObject("stops");
                HashMap<String,StopPlatform> nearby=new HashMap<>();
                var ids=stops.keys();
                while(ids.hasNext()){
                    if(detached)return List.of();
                    String id=ids.next();
                    org.json.JSONArray stop=stops.optJSONArray(id);
                    if(stop==null||stop.length()<3)continue;
                    LatLng coordinates=new LatLng(stop.optDouble(2),stop.optDouble(1));
                    if(stopDistance(location,coordinates)<=70)
                        nearby.put(id,new StopPlatform(id,stop.optString(0),"bus",coordinates,new ArrayList<>()));
                }
                for(JSONObject route:rows(index.optJSONArray("routes"))){
                    if(detached)return List.of();
                    StopRoute info=routeInfo(route.optString("id"),route.optString("type"),route.optString("number"),"");
                    if(info==null)continue;
                    for(JSONObject direction:rows(route.optJSONArray("directions"))){
                        org.json.JSONArray served=direction.optJSONArray("stops");
                        if(served==null)continue;
                        StopRoute service=info.withDirection(direction.optInt("id"));
                        for(int i=0;i<served.length();i++){
                            String id=served.optString(i);
                            StopPlatform platform=nearby.get(id);
                            if(platform==null)continue;
                            if(platform.routes.isEmpty()){
                                platform=new StopPlatform(platform.id,platform.name,info.type,platform.point,platform.routes);
                                nearby.put(id,platform);
                            }
                            int existing=0;
                            while(existing<platform.routes.size()&&!platform.routes.get(existing).id.equals(info.id))existing++;
                            if(existing==platform.routes.size())platform.routes.add(service);
                            else if(platform.routes.get(existing).direction!=service.direction)
                                platform.routes.set(existing,info.withDirection(0));
                        }
                    }
                }
                List<StopPlatform> candidates=new ArrayList<>(nearby.values());
                candidates.removeIf(platform->platform.routes.isEmpty());
                for(StopPlatform platform:candidates)sortRoutes(platform.routes);
                return nearbyPlatforms(location,title,candidates,true);
            }catch(Exception error){return List.of();}
        }
    }

    private static String decimal(double coordinate){
        return String.format(Locale.ROOT,"%.6f",coordinate).replace('.',',');
    }
    private static StopPlatform portalPlatform(JSONObject item){
        if(item==null)return null;
        String id=item.optString("Id"),type=item.optString("TransportType"),name=item.optString("Name");
        double lat=item.optDouble("Latitude"),lon=item.optDouble("Longitude");
        return id.matches("[1-9][0-9]{0,15}")&&surfaceType(type)&&!name.trim().isEmpty()&&Math.abs(lat)<=85&&Math.abs(lon)<=180?
            new StopPlatform(id,clip(name,240),type,new LatLng(lat,lon),List.of()):null;
    }
    private static StopRoute routeInfo(String id,String type,String number,String detail){
        if(!id.matches("[1-9][0-9]{0,15}")||!surfaceType(type)||!number.matches("[\\p{L}\\p{N}][\\p{L}\\p{N} .-]{0,11}"))return null;
        return new StopRoute(id,type,number,clip(detail,160),0);
    }
    private static List<StopRoute> portalRoutes(org.json.JSONArray entries){
        List<StopRoute> result=new ArrayList<>();
        Set<String> ids=new HashSet<>();
        for(JSONObject item:rows(entries)){
            StopRoute route=routeInfo(item.optString("Id"),item.optString("TransportType"),item.optString("ShortName"),item.optString("LongName"));
            if(route!=null&&ids.add(route.id))result.add(route);
        }
        sortRoutes(result);
        return result;
    }
    private static void sortRoutes(List<StopRoute> routes){
        routes.sort(java.util.Comparator.comparingInt((StopRoute route)->{
            try{return Integer.parseInt(route.number.replaceAll("[^0-9]",""));}catch(NumberFormatException e){return Integer.MAX_VALUE;}
        }).thenComparing(StopRoute::number).thenComparing(StopRoute::type));
    }

    private void details(LatLng point,String name,String subtitle) {
        details(point,name,subtitle,null);
    }

    void closePlace(){
        SlintPointCard.dismiss(activity);
        if(activity instanceof NativeMapActivity screen)screen.clearMapPlace();
    }

    private void details(LatLng point,String name,String subtitle,Runnable returnTo) {
        dismiss();
        JSONObject bookmark=null;
        try {
            for(JSONObject item:store.places())if(equalPoint(point,item)){bookmark=item;break;}
        } catch(RuntimeException ignored){}
        String[] label=splitLabel(bookmark==null?name:bookmark.optString("name",name),
            bookmark==null?subtitle:bookmark.optString("address",subtitle));
        String title=label[0];
        if(activity instanceof NativeMapActivity screen)screen.selectMapPlace(point,title);
        String detail=label[1];
        Runnable reopen=()->details(point,name,subtitle,returnTo);
        Runnable close=()->{
            if(activity instanceof NativeMapActivity screen)screen.clearMapPlace();
            if(returnTo!=null)returnTo.run();
        };
        String routeLabel=bookmark==null?endpointName(title):title;
        Runnable from=()->actions.origin(point,routeLabel,reopen);
        Runnable to=()->actions.destination(point,routeLabel,reopen);
        Runnable save=()->savePoint(point,title,detail,reopen);
        Runnable share=()->share(title,point);
        if(SlintPointCard.show(activity,dark,title,detail,point,bookmark!=null,close,from,to,save,share))return;
        LinearLayout content=column();
        content.addView(text(detail,14));
        addRow(content,"Маршрут отсюда","",()->{dismiss();from.run();});
        addRow(content,"Маршрут сюда","",()->{dismiss();to.run();});
        addRow(content,"Сохранить место","",save);
        addRow(content,"Поделиться","",share);
        SlintAlert card=own(builder(title,content).setNegativeButton("Закрыть",(d,which)->d.cancel()).create());
        card.setOnCancelListener(d->close.run());
    }

    void savePoint(LatLng point,String name,String subtitle,Runnable returnTo) {
        dismiss();
        try{
            for(JSONObject entry:store.places()) {
                if(equalPoint(point,entry)) {
                    editor(entry,false,true,returnTo);return;
                }
            }
        }catch(RuntimeException failure){
            notifyMessage("Не удалось прочитать закладки");
            if(returnTo!=null)returnTo.run();
            return;
        }
        editor(object("id",id(),"role","favorite","name",clip(name,80),"address",clip(subtitle,240),
            "latitude",point.getLatitude(),"longitude",point.getLongitude(),"categoryId","","pinned",false),false,false,returnTo);
    }
    private static String journeyMode(String mode){
        return "bike".equals(mode)?"bicycle":mode;
    }

    private JSONObject journeyPreferences(String wire){
        JSONObject preferences=NativeTripOptions.Options.read(actions.preferences()).json();
        if(!"transit".equals(wire))preferences.remove("localOnly");
        return preferences;
    }

    private JSONObject matchingJourney(LatLng a,LatLng b,String wire,JSONObject preferences){
        NativeTripOptions.Options options=NativeTripOptions.Options.read(preferences);
        try {
            for(JSONObject item:store.journeys()){
                if(wire.equals(item.optString("mode"))&&equalPoint(a,item.optJSONObject("from"))
                    &&equalPoint(b,item.optJSONObject("to"))&&options.equals(NativeTripOptions.Options.read(item.optJSONObject("preferences"))))
                    return item;
            }
        }catch(RuntimeException ignored){}
        return null;
    }

    boolean journeySaved(LatLng a,LatLng b,String mode){
        String wire=journeyMode(mode);
        return b!=null&&Arrays.asList("walk","bicycle","transit").contains(wire)&&
            matchingJourney(a,b,wire,journeyPreferences(wire))!=null;
    }

    void saveJourney(LatLng a,String fromName,LatLng b,String toName,String mode){
        if(b==null)return;
        String wire=journeyMode(mode);
        if(!Arrays.asList("walk","bicycle","transit").contains(wire))return;
        JSONObject preferences=journeyPreferences(wire);
        JSONObject existing=matchingJourney(a,b,wire,preferences);
        if(existing!=null){
            editor(existing,true,true);
            return;
        }
        JSONObject from=a==null?null:endpoint(a,fromName);
        JSONObject to=endpoint(b,toName);
        JSONObject draft=object("id",id(),"name",journeyTitle(from,to),"categoryId","","pinned",false,
            "from",from==null?JSONObject.NULL:from,"to",to,"mode",wire,"preferences",preferences);
        editor(draft,true,false);
    }
    private static boolean equalPoint(LatLng a, JSONObject b) {
        if (a == null) return b == null;
        return b != null && Math.abs(a.getLatitude() - b.optDouble("latitude")) < .000005
            && Math.abs(a.getLongitude() - b.optDouble("longitude")) < .000005;
    }
    static String journeyTitle(JSONObject from,JSONObject to) {
        String origin=from==null?"Моё местоположение":from.optString("name");
        return boundedLabel(origin,48)+" → "+boundedLabel(to.optString("name"),48);
    }

    private static String boundedLabel(String value,int limit) {
        String clean=value.replaceAll("\\s+"," ").trim();
        if(clean.length()<=limit)return clean;
        int end=Character.isHighSurrogate(clean.charAt(limit-1))?limit-1:limit;
        return clean.substring(0,end).trim();
    }

    static JSONObject endpoint(LatLng point,String name) {
        String caption=name==null?"":boundedLabel(name,160);
        return object("latitude",point.getLatitude(),"longitude",point.getLongitude(),
            "name",caption.isEmpty()?NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude()):caption);
    }
    private static LatLng point(JSONObject value) { return value == null ? null : new LatLng(value.optDouble("latitude"),value.optDouble("longitude")); }
    private static String mode(String wire) {
        return switch (wire) { case "walk" -> "Пешком"; case "bicycle" -> "Велосипед"; default -> "Транспорт"; };
    }
    private void openJourney(JSONObject entry) { openJourney(entry,null); }
    private void openJourney(JSONObject entry,Runnable returnTo) {
        dismiss();
        actions.journeyPreferences(entry.optJSONObject("preferences"));
        JSONObject from=entry.optJSONObject("from"),to=entry.optJSONObject("to");
        if(to!=null)actions.journey(point(from),from==null?"":from.optString("name"),point(to),to.optString("name"),
            "bicycle".equals(entry.optString("mode"))?"bike":entry.optString("mode"),returnTo);
    }
    void bookmarks() {
        openSearch("",1,new SearchMode("Поиск",null,null));
    }
    void saved(JSONObject entry, boolean journey) {
        if(!journey){
            LatLng point=point(entry);
            center(point);
            details(point,entry.optString("name"),entry.optString("address"));
            return;
        }
        LinearLayout content = column();
        content.addView(text(mode(entry.optString("mode")),14));
        addRow(content,"Построить маршрут","",() -> openJourney(entry));
        addRow(content,"Поделиться точками","",() -> shareJourney(entry));
        addRow(content,"Изменить","Цвет, значок, название и категория",() -> editor(entry,journey,true));
        addRow(content,"Удалить","",() -> {
            dismiss();
            new SlintAlert.Builder(activity).setTitle("Удалить «" + entry.optString("name") + "»?")
                .setNegativeButton("Отмена",null).setPositiveButton("Удалить",(d,w) -> change(() -> {store.remove(entry.optString("id"),journey);if(journey)actions.journeysChanged();})).show();
        });
        show(entry.optString("name"),content);
    }
    void categories() { categories(null); }

    void categories(Runnable back) {
        try {
            JSONObject snapshot = store.read(PLACES);
            LinearLayout content = column();
            CheckBox visible = SlintRender.toggle(activity);
            visible.setText("Показывать закладки на карте");
            bookmarksVisible=snapshot.optBoolean("mapEnabled",true);
            visible.setChecked(bookmarksVisible);
            final boolean[] changing={false};
            visible.setOnCheckedChangeListener((v,checked) -> {
                if(changing[0])return;
                if(!mapEnabled(checked)){
                    changing[0]=true;visible.setChecked(mapEnabled());changing[0]=false;
                }
            });
            content.addView(visible);
            addRow(content,"Создать категорию","",() -> categoryEditor(id(),"",nextCategoryColor(store.read(PLACES)),true,back));
            JSONObject base = snapshot.optJSONObject("uncategorized");
            addRow(content,"Без категории","",() -> categoryEditor("","Без категории",base == null ? COLORS[0] : base.optString("color",COLORS[0]),base == null || base.optBoolean("visible",true),back));
            for (JSONObject group : rows(snapshot.optJSONArray("categories"))) addRow(content,group.optString("name"),
                group.optBoolean("visible",true) ? "Видна на карте" : "Скрыта",
                () -> categoryEditor(group.optString("id"),group.optString("name"),group.optString("color",COLORS[0]),group.optBoolean("visible",true),back));
            ScrollView scroll = new ScrollView(activity);
            scroll.addView(content);
            SlintAlert panel=show("Категории",scroll);
            if(back!=null)panel.setOnDismissListener(v->{
                if(dialog==panel){
                    dialog=null;cancelSearch();
                    if(!closed)back.run();
                }
            });
        } catch (RuntimeException e) { notifyMessage("Не удалось прочитать категории"); }
    }
    /**
     * A single declarative Slint form with real Android text editors over its
     * three input rectangles. The whole form scrolls together with those
     * fields, including when the keyboard resizes the window.
     */
    private final class BookmarkForm {
        private final String[] roles={"favorite","home","work"};
        private final JSONObject original;
        private final boolean categoryMode,journey,existing,nested;
        private final Runnable after;
        private final java.util.function.Consumer<String> categoryChanged;
        private final LinearLayout form=column();
        private final ScrollView scroll=new ScrollView(activity);
        private final FrameLayout content=new FrameLayout(activity);
        private final EditText name=new EditText(activity);
        private final EditText custom=new EditText(activity);
        private final EditText newGroup=new EditText(activity);
        private final SlintScene scene,footer;
        private List<JSONObject> groups=new ArrayList<>();
        private String selectedGroup="",error="";
        private static final int ERROR_GENERAL=0,ERROR_NAME=1,ERROR_CATEGORY=2;
        private int errorField=ERROR_GENERAL;
        private String customColor="";
        private boolean expanded,addingCategory,pinned,deleting,updating;
        private int role,icon,colorIndex,totalHeight,columns=6;
        private SlintAlert current;
        private android.animation.ValueAnimator resize;

        BookmarkForm(JSONObject original,boolean categoryMode,boolean journey,boolean existing,
                     boolean nested,Runnable after,java.util.function.Consumer<String> categoryChanged) {
            this.original=original;this.categoryMode=categoryMode;this.journey=journey;
            this.existing=existing;this.nested=nested;this.after=after;this.categoryChanged=categoryChanged;
            scene=SlintScene.create(activity,SlintScene.BOOKMARK_EDITOR,this::action,this::fallback);
            footer=SlintScene.create(activity,SlintScene.BOOKMARK_EDITOR,this::action,this::fallback);
            if(scene==null||footer==null)return;
            groups=store.categories();
            selectedGroup=original.optString("categoryId");
            if(find(groups,selectedGroup)==null)selectedGroup="";
            role=Math.max(0,Arrays.asList(roles).indexOf(original.optString("role")));
            pinned=categoryMode?original.optBoolean("visible",true):original.optBoolean("pinned");
            JSONObject marker=original.optJSONObject("marker");
            icon=marker==null?0:Math.max(0,Arrays.asList(ICONS).indexOf(marker.optString("icon"))+1);
            String storedColor=categoryMode?original.optString("color"):marker==null?"":marker.optString("color");
            colorIndex=Arrays.asList(COLORS).indexOf(storedColor.toLowerCase(Locale.ROOT))+1;
            if(colorIndex==0&&storedColor.matches("#[a-fA-F0-9]{6}")) {
                colorIndex=-1;
                customColor=storedColor;
            } else if(categoryMode&&colorIndex==0)colorIndex=1;
            setField(name,categoryMode?"Название категории":journey?"Название маршрута":"Название места",
                original.optString("name"),categoryMode?48:journey?100:80);
            setField(custom,"Например ☕",marker==null?"":marker.optString("text"),128);
            custom.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(128),
                (source,start,end,dest,dstart,dend)->limitMarker(source,start,end,dest,dstart,dend)});
            setField(newGroup,"Название новой категории","",48);
            content.setFocusableInTouchMode(true);
            content.addView(scene,new FrameLayout.LayoutParams(-1,1));
            content.addView(name,new FrameLayout.LayoutParams(-1,dp(46)));
            content.addView(custom,new FrameLayout.LayoutParams(-1,dp(44)));
            content.addView(newGroup,new FrameLayout.LayoutParams(-1,dp(44)));
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setFillViewport(false);
            scroll.addView(content,new FrameLayout.LayoutParams(-1,1));
            form.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
            form.addView(footer,new LinearLayout.LayoutParams(-1,dp(52)));
            content.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
                if(r-l!=or-ol && current!=null) render(false);
            });
            render(false);
        }

        private void setField(EditText field,String hint,String value,int max) {
            field.setSingleLine(true);
            field.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
            field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
            field.setHint(hint);
            field.setText(value);
            field.setTextSize(16);
            field.setTextColor(MaterialPalette.of(dark).ink);
            field.setHintTextColor(MaterialPalette.of(dark).muted);
            field.setPadding(0,0,0,0);
            field.setBackground(null);
            field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(max)});
            field.setOnFocusChangeListener((v,focused)->{if(current!=null&&!updating)render(false);});
            field.addTextChangedListener(new TextWatcher(){
                public void beforeTextChanged(CharSequence s,int a,int c,int n){}
                public void onTextChanged(CharSequence s,int a,int before,int count){}
                public void afterTextChanged(Editable value){
                    if(current==null||updating)return;
                    if(field==custom&&!cleanMarker(value.toString()).isEmpty())icon=0;
                    error="";
                    render(false);
                }
            });
            field.setOnEditorActionListener((v,action,event)->{
                if(action!=android.view.inputmethod.EditorInfo.IME_ACTION_DONE)return false;
                if(field==newGroup&&addingCategory)createInlineCategory();
                else if(field==name&&categoryMode)save();
                else hideKeyboard();
                return true;
            });
        }

        void open() {
            String title=categoryMode?(existing?"Изменить категорию":"Создать категорию"):
                journey?(existing?"Изменить маршрут":"Сохранить маршрут"):
                existing?"Изменить закладку":"Новая закладка";
            SlintAlert next=new SlintAlert.Builder(activity,dark).setTitle(title).setView(form)
                .setScrollContent(false).create();
            current=next;
            if(nested)next.show();
            else {
                dismiss();
                own(next);
                next.setOnDismissListener(v->{
                    if(resize!=null)resize.cancel();
                    if(dialog==next){
                        dialog=null;cancelSearch();
                        if(after!=null&&!closed)after.run();
                    }
                });
            }
            render(false);
            if(nameVisible()){
                focus(name);
                name.selectAll();
            }
        }

        private boolean nameVisible() {
            return categoryMode?!original.optString("id").isEmpty():journey||role==0;
        }

        private String autoIcon() {
            if(journey)return "ROUTE";
            return switch(role){case 1->"HOME";case 2->"WORK";default->"BOOKMARK";};
        }

        private int inheritedColor() {
            JSONObject doc=store.read(PLACES);
            JSONObject group=selectedGroup.isEmpty()?doc.optJSONObject("uncategorized"):find(groups,selectedGroup);
            return Color.parseColor(addingCategory?nextCategoryColor(doc):
                group==null?COLORS[0]:group.optString("color",COLORS[0]));
        }

        private String selectedColor() {
            return colorIndex<0?customColor:colorIndex>0?COLORS[colorIndex-1]:"";
        }

        private String replacementNote() {
            if(deleting)return categoryMode?"Закладки останутся без категории":"Удалить сохранённую закладку?";
            if(categoryMode||journey||role==0)return "";
            for(JSONObject place:store.places()) {
                if(!place.optString("id").equals(original.optString("id"))&&
                   roles[role].equals(place.optString("role")))
                    return "Сейчас — "+place.optString("address",place.optString("name"));
            }
            return "";
        }

        private void rowHeight(int y,int height,View field,int left,int right,boolean visible) {
            FrameLayout.LayoutParams p=(FrameLayout.LayoutParams)field.getLayoutParams();
            if(p.topMargin!=dp(y)||p.height!=dp(height)||p.leftMargin!=dp(left)||p.rightMargin!=dp(right)) {
                p.topMargin=dp(y);p.height=dp(height);
                p.leftMargin=dp(left);p.rightMargin=dp(right);
                field.setLayoutParams(p);
            }
            field.setVisibility(visible?View.VISIBLE:View.GONE);
        }

        private int supportingHeight(String value,int width) {
            if(value.isEmpty())return 0;
            android.text.TextPaint paint=new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
            paint.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                13,activity.getResources().getDisplayMetrics()));
            int measured=android.text.StaticLayout.Builder.obtain(value,0,value.length(),paint,Math.max(1,dp(width-8)))
                .setIncludePad(false).build().getHeight();
            return Math.max(24,(int)Math.ceil(measured/density)+8);
        }

        private void render(boolean animate) {
            if(scene==null||footer==null||updating)return;
            updating=true;
            try {
                String replacement=replacementNote();
                boolean hasName=nameVisible();
                int width=content.getWidth()>0?Math.round(content.getWidth()/density):
                    Math.min(560,activity.getResources().getConfiguration().screenWidthDp)-28;
                float scale=activity.getResources().getConfiguration().fontScale;
                int labelHeight=Math.max(20,(int)Math.ceil(18*scale)+2);
                int fieldHeight=Math.max(46,(int)Math.ceil(24*scale)+16);
                int controlHeight=Math.max(44,(int)Math.ceil(22*scale)+16);
                int pinHeight=Math.max(controlHeight,(int)Math.ceil(19*scale*(scale>1.35f?2:1))+8);
                int styleHeight=Math.max(54,(int)Math.ceil(19*scale*(scale>1.35f?2:1))+12);
                int noteHeight=supportingHeight(replacement,width);
                int errorHeight=supportingHeight(error,width);
                int footerHeight=controlHeight;
                columns=Math.max(1,Math.min(12,(width-16+2)/46));
                int labelY=!categoryMode&&!journey?controlHeight+12:0;
                int nameY=labelY+labelHeight+1;
                int categoryLabel=labelY+(hasName?labelHeight+fieldHeight+13+(errorField==ERROR_NAME?errorHeight:0):0);
                int categoryY=categoryLabel+labelHeight+1;
                int pinY=categoryMode?categoryY+100:categoryY+controlHeight+6+(errorField==ERROR_CATEGORY?errorHeight:0);
                int styleY=pinY+pinHeight+8;
                int iconGridY=styleY+styleHeight+2;
                int iconGridHeight=((ICONS.length+1+columns-1)/columns)*46;
                int textY=iconGridY+iconGridHeight+8+labelHeight+1;
                int swatchesY=textY+controlHeight+10+labelHeight+1+controlHeight+2;
                int baseEnd=categoryMode?pinY+pinHeight:expanded?swatchesY+100:styleY+styleHeight;
                int footerY=baseEnd+8+noteHeight+(errorField==ERROR_GENERAL?errorHeight:0)+8;
                int height=footerY;
                rowHeight(nameY,fieldHeight,name,13,13,hasName);
                rowHeight(categoryY,controlHeight,newGroup,13,113,!categoryMode&&addingCategory);
                rowHeight(textY,controlHeight,custom,20,20,!categoryMode&&expanded);
                if(footer.getLayoutParams().height!=dp(footerHeight+8)){
                    footer.getLayoutParams().height=dp(footerHeight+8);footer.requestLayout();
                }
                FrameLayout.LayoutParams sp=(FrameLayout.LayoutParams)scene.getLayoutParams();
                if(sp.height!=dp(height)){sp.height=dp(height);scene.setLayoutParams(sp);}
                if(totalHeight!=height) {
                    if(resize!=null){resize.cancel();resize=null;}
                    ViewGroup.LayoutParams layout=content.getLayoutParams();
                    int from=layout.height;
                    int target=dp(height);
                    if(animate&&from>1&&android.animation.ValueAnimator.areAnimatorsEnabled()){
                        resize=android.animation.ValueAnimator.ofInt(from,target);
                        resize.setDuration(200);
                        resize.setInterpolator(new android.view.animation.PathInterpolator(.2f,.85f,.25f,1f));
                        resize.addUpdateListener(a->{
                            layout.height=(int)a.getAnimatedValue();content.requestLayout();
                        });
                        resize.start();
                    }else{layout.height=target;content.requestLayout();}
                    totalHeight=height;
                }
                JSONObject group=find(groups,selectedGroup);
                String selected=addingCategory?"Новая категория":group==null?"Без категории":group.optString("name");
                int inherited=inheritedColor();
                int previewColor=colorIndex==0?inherited:Color.parseColor(selectedColor());
                org.json.JSONArray iconList=new org.json.JSONArray().put("");
                for(String key:ICONS)iconList.put(markerSymbol(key));
                org.json.JSONArray palette=new org.json.JSONArray();
                for(String value:COLORS)palette.put(Color.parseColor(value));
                String label=cleanMarker(custom.getText().toString());
                String saveTitle=!deleting&&!categoryMode&&!replacement.isEmpty()?"Заменить":"Сохранить";
                scene.update(object("hideFooter",true,"categoryMode",categoryMode,"journey",journey,"nameVisible",hasName,
                    "nameFocused",name.hasFocus(),"customFocused",custom.hasFocus(),"groupFocused",newGroup.hasFocus(),
                    "existing",existing&&(!categoryMode||!original.optString("id").isEmpty()),"deleting",deleting,
                    "expanded",expanded,"newCategory",addingCategory,"categoryEditable",group!=null,
                    "pinned",pinned,"role",role,"icon",icon,"color",colorIndex,"columns",columns,
                    "textCount",graphemeCount(label),"categoryLabel",selected,
                    "previewIcon",icon==0?autoIcon():markerSymbol(ICONS[icon-1]),"previewText",label,
                    "previewColor",previewColor,"categoryColor",inherited,
                    "icons",iconList,"palette",palette,"note",replacement,"error",error,"errorField",errorField,
                    "labelHeight",labelHeight,"fieldHeight",fieldHeight,"controlHeight",controlHeight,
                    "pinHeight",pinHeight,"styleHeight",styleHeight,"noteHeight",noteHeight,"errorHeight",errorHeight,
                    "footerHeight",footerHeight,"saveTitle",saveTitle).toString(),dark);
                footer.update(object("footerOnly",true,"existing",existing&&(!categoryMode||!original.optString("id").isEmpty()),
                    "deleting",deleting,"footerHeight",footerHeight,"saveTitle",saveTitle).toString(),dark);
            }catch(RuntimeException failure){
                if(current!=null)content.post(this::fallback);
            }finally{updating=false;}
        }

        private void hideKeyboard() {
            boolean previous=updating;
            updating=true;
            content.requestFocus();
            var ime=activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
            if(ime!=null)ime.hideSoftInputFromWindow(content.getWindowToken(),0);
            updating=previous;
        }

        private void focus(EditText field) {
            field.requestFocus();
            field.postDelayed(()->{
                if(current==null||!current.isShowing()||!field.hasFocus())return;
                boolean fieldError=field==name&&errorField==ERROR_NAME||field==newGroup&&errorField==ERROR_CATEGORY;
                int supporting=fieldError?dp(supportingHeight(error,Math.round(content.getWidth()/density))+4):0;
                field.requestRectangleOnScreen(new android.graphics.Rect(0,0,field.getWidth(),field.getHeight()+supporting),false);
                var ime=activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
                if(ime!=null)ime.showSoftInput(field,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            },100);
        }

        private void action(int id) {
            if(current==null||!current.isShowing()||closed)return;
            if(id>=10&&id<=12){
                role=id-10;deleting=false;error="";
                if(!nameVisible()&&name.hasFocus())hideKeyboard();
                render(true);return;
            }
            if(id>=100&&id<100+ICONS.length+1){
                updating=true;custom.setText("");updating=false;
                icon=id-100;error="";render(false);return;
            }
            if(id>=200&&id<=200+COLORS.length){
                colorIndex=id-200;customColor="";error="";render(false);return;
            }
            switch(id){
                case 1 -> save();
                case 2 -> {
                    if(!deleting){hideKeyboard();deleting=true;error="";render(true);showSupportingNote();}
                    else remove();
                }
                case 3 -> {pinned=!pinned;render(false);}
                case 4 -> {
                    expanded=!expanded;
                    if(!expanded&&custom.hasFocus())hideKeyboard();
                    render(true);
                }
                case 5 -> chooseCategory();
                case 6 -> {addingCategory=true;error="";render(true);focus(newGroup);}
                case 7 -> {if(newGroup.hasFocus())hideKeyboard();addingCategory=false;error="";render(true);}
                case 8 -> {
                    JSONObject group=find(groups,selectedGroup);
                    if(group!=null)openCategoryForm(group,true,true,category->{
                        groups=store.categories();
                        selectedGroup=category;render(true);
                    });
                }
                case 9 -> {deleting=false;error="";render(true);}
                case 13 -> createInlineCategory();
                default -> {}
            }
        }

        private void chooseCategory() {
            hideKeyboard();
            groups=store.categories();
            String[] titles=new String[groups.size()+1];
            titles[0]="Без категории";
            for(int i=0;i<groups.size();i++)titles[i+1]=groups.get(i).optString("name");
            new SlintAlert.Builder(activity,dark).setTitle("Категория места")
                .setItems(titles,(d,index)->{
                    selectedGroup=index==0?"":groups.get(index-1).optString("id");
                    addingCategory=false;render(true);
                }).show();
        }

        private String categoryName() {
            return original.optString("id").isEmpty()?"Без категории":clip(name.getText().toString(),48);
        }

        private void showSupportingNote() {
            scroll.postDelayed(()->{
                if(current!=null&&current.isShowing())scroll.smoothScrollTo(0,content.getHeight());
            },android.animation.ValueAnimator.areAnimatorsEnabled()?210:0);
        }

        private boolean createInlineCategory() {
            if(!addingCategory)return true;
            String label=clip(newGroup.getText().toString(),48);
            if(label.isEmpty()){
                error="Введите название категории";errorField=ERROR_CATEGORY;render(true);focus(newGroup);return false;
            }
            try {
                String key=id();
                store.category(key,label,nextCategoryColor(store.read(PLACES)),true);
                selectedGroup=key;
                addingCategory=false;
                groups=store.categories();
                updating=true;newGroup.setText("");updating=false;
                hideKeyboard();
                error="";
                render(true);
                NativePlaces.this.refresh();
                return true;
            }catch(RuntimeException failure){
                error=failure.getMessage()==null?"Не удалось создать категорию":failure.getMessage();
                errorField=addingCategory?ERROR_CATEGORY:ERROR_GENERAL;render(true);
                if(addingCategory)focus(newGroup);else showSupportingNote();
                return false;
            }
        }

        private JSONObject draft() {
            JSONObject item;
            try{item=new JSONObject(original.toString());}
            catch(Exception failure){throw new IllegalStateException("Не удалось прочитать закладку",failure);}
            String title=clip(name.getText().toString(),journey?100:80);
            if(!journey){
                put(item,"role",roles[role]);
                if(role==1)title="Дом";
                else if(role==2)title="Работа";
            }
            put(item,"name",title);put(item,"categoryId",selectedGroup);put(item,"pinned",pinned);
            JSONObject marker=new JSONObject();
            String label=cleanMarker(custom.getText().toString());
            if(!label.isEmpty())put(marker,"text",label);
            else if(icon>0)put(marker,"icon",ICONS[icon-1]);
            if(colorIndex!=0)put(marker,"color",selectedColor());
            if(marker.length()>0)put(item,"marker",marker);else item.remove("marker");
            return item;
        }

        private void save() {
            try{
                if(categoryMode){
                    String value=categoryName();
                    if(value.isEmpty()){
                        error="Введите название категории";errorField=ERROR_NAME;render(true);focus(name);return;
                    }
                    store.category(original.optString("id"),value,selectedColor(),pinned);
                    NativePlaces.this.refresh();
                    if(categoryChanged!=null)categoryChanged.accept(original.optString("id"));
                }else{
                    if(nameVisible()&&clip(name.getText().toString(),journey?100:80).isEmpty()){
                        error="Введите название";errorField=ERROR_NAME;render(true);focus(name);return;
                    }
                    if(!createInlineCategory())return;
                    store.save(draft(),journey);
                    NativePlaces.this.refresh();
                    if(journey)actions.journeysChanged();
                }
                notifyMessage(categoryMode?"Категория сохранена":journey?"Маршрут сохранён":"Место сохранено");
                hideKeyboard();
                current.dismiss();
            }catch(RuntimeException failure){
                error=failure.getMessage()==null?"Не удалось сохранить":failure.getMessage();
                errorField=categoryMode&&nameVisible()&&failure instanceof IllegalArgumentException?ERROR_NAME:ERROR_GENERAL;
                render(true);
                if(errorField==ERROR_NAME)focus(name);else showSupportingNote();
            }
        }

        private void remove() {
            try{
                if(categoryMode){
                    store.removeCategory(original.optString("id"));
                    if(categoryChanged!=null)categoryChanged.accept("");
                }else store.remove(original.optString("id"),journey);
                NativePlaces.this.refresh();
                if(!categoryMode&&journey)actions.journeysChanged();
                notifyMessage(categoryMode?"Категория удалена":journey?"Маршрут удалён":"Закладка удалена");
                hideKeyboard();current.dismiss();
            }catch(RuntimeException failure){error="Не удалось удалить";errorField=ERROR_GENERAL;deleting=false;render(true);showSupportingNote();}
        }

        private void fallback() {
            if(current==null||!current.isShowing()||closed)return;
            SlintAlert prior=current;current=null;
            if(resize!=null)resize.cancel();
            // Keep the user's input if accessibility or the renderer requires
            // the native form. The dialog is still a draft until save.
            if(!nested&&dialog==prior)dialog=null;
            prior.dismiss();
            if(categoryMode){
                JSONObject group=object("id",original.optString("id"),"name",categoryName(),
                    "color",selectedColor(),"visible",pinned);
                if(nested)nativeCategoryPopup(group,categoryChanged);
                else categoryEditorAndroid(group.optString("id"),group.optString("name"),
                    group.optString("color"),group.optBoolean("visible",true),after);
            }else editorAndroid(draft(),journey,existing,addingCategory,newGroup.getText().toString(),after);
        }
    }

    private static int graphemeCount(String text) {
        if(text.isEmpty())return 0;
        android.icu.text.BreakIterator iterator=android.icu.text.BreakIterator.getCharacterInstance();
        iterator.setText(text);
        int count=0;
        for(int next=iterator.first();(next=iterator.next())!=android.icu.text.BreakIterator.DONE;)count++;
        return count;
    }

    private static CharSequence limitMarker(CharSequence source,int start,int end,
        android.text.Spanned dest,int dstart,int dend) {
        if(start==end)return null;
        String prefix=dest.subSequence(0,dstart).toString(), suffix=dest.subSequence(dend,dest.length()).toString();
        String input=source.subSequence(start,end).toString();
        if(graphemeCount(prefix+input+suffix)<=4)return null;
        android.icu.text.BreakIterator iterator=android.icu.text.BreakIterator.getCharacterInstance();
        iterator.setText(input);
        for(int offset=iterator.last();(offset=iterator.previous())!=android.icu.text.BreakIterator.DONE;){
            if(graphemeCount(prefix+input.substring(0,offset)+suffix)<=4)
                return source.subSequence(start,start+offset);
        }
        return "";
    }

    private record ColorChoice(Spinner spinner,List<String> values) {
        String selected(){return values.get(Math.max(0,spinner.getSelectedItemPosition()));}
    }

    private ColorChoice colorChoices(String original,boolean inherited) {
        List<String> labels=new ArrayList<>(),values=new ArrayList<>();
        if(inherited){labels.add("Из категории");values.add("");}
        labels.addAll(Arrays.asList(COLOR_NAMES));
        values.addAll(Arrays.asList(COLORS));
        String normalized=original==null?"":original.toLowerCase(Locale.ROOT);
        int chosen=values.indexOf(normalized);
        if(chosen<0&&normalized.matches("#[a-f0-9]{6}")){
            chosen=labels.size();
            labels.add("Текущий цвет · "+original);
            values.add(original);
        }
        return new ColorChoice(spinner(labels.toArray(new String[0]),Math.max(0,chosen)),values);
    }

    private void nativeCategoryPopup(JSONObject group,java.util.function.Consumer<String> changed) {
        LinearLayout form=column();
        EditText name=edit("Название категории",group.optString("name"),48);
        ColorChoice colors=colorChoices(group.optString("color"),false);
        CheckBox visible=SlintRender.toggle(activity);
        visible.setText("Видна на карте");visible.setChecked(group.optBoolean("visible",true));
        form.addView(name);form.addView(colors.spinner());form.addView(visible);
        SlintAlert.Builder builder=new SlintAlert.Builder(activity,dark).setTitle("Категория")
            .setView(form).setPositiveButton("Сохранить",null).setNegativeButton("Отмена",null);
        String key=group.optString("id");
        if(!key.isEmpty()&&find(store.categories(),key)!=null){
            builder.setNeutralButton("Удалить",(dialog,which)->
                confirmCategoryRemoval(key,changed));
        }
        SlintAlert popup=builder.show();
        Button save=popup.getButton(SlintAlert.BUTTON_POSITIVE);
        if(save==null)return;
        save.setOnClickListener(v->{
            try{
                String title=clip(name.getText().toString(),48);
                if(title.isEmpty()){notifyMessage("Введите название категории");return;}
                String id=group.optString("id");
                store.category(id,title,colors.selected(),visible.isChecked());
                refresh();
                if(changed!=null)changed.accept(id);
                popup.dismiss();
            }catch(RuntimeException problem){notifyMessage(problem.getMessage()==null?"Не удалось сохранить категорию":problem.getMessage());}
        });
    }

    private void confirmCategoryRemoval(String key,java.util.function.Consumer<String> changed) {
        new SlintAlert.Builder(activity,dark)
            .setTitle("Удалить категорию?")
            .setMessage("Закладки останутся без категории")
            .setNegativeButton("Отмена",null).setPositiveButton("Удалить",(dialog,which)->{
                try{
                    store.removeCategory(key);refresh();
                    if(changed!=null)changed.accept("");
                }catch(RuntimeException failure){notifyMessage("Не удалось удалить категорию");}
            }).show();
    }

    private boolean openCategoryForm(JSONObject group,boolean existing,boolean nested,
                                     java.util.function.Consumer<String> changed) {
        return openCategoryForm(group,existing,nested,changed,null);
    }

    private boolean openCategoryForm(JSONObject group,boolean existing,boolean nested,
                                     java.util.function.Consumer<String> changed,Runnable after) {
        try{
            BookmarkForm form=new BookmarkForm(group,true,false,existing,nested,after,changed);
            if(form.scene==null||form.footer==null)return false;
            form.open();return true;
        }catch(RuntimeException failure){return false;}
    }

    private boolean openBookmarkForm(JSONObject old,boolean journey,boolean existing,Runnable after) {
        try{
            BookmarkForm form=new BookmarkForm(old,false,journey,existing,false,after,null);
            if(form.scene==null||form.footer==null)return false;
            form.open();return true;
        }catch(RuntimeException failure){return false;}
    }

    private void categoryEditor(String id, String title, String color, boolean visible,Runnable back) {
        boolean existing=title!=null&&!title.isEmpty();
        Runnable reopen=()->categories(back);
        if(openCategoryForm(object("id",id,"name",title,"color",color,"visible",visible),
            existing,false,null,reopen))return;
        categoryEditorAndroid(id,title,color,visible,reopen);
    }

    private void categoryEditorAndroid(String id, String title, String color, boolean visible,Runnable after) {
        LinearLayout content = column();
        EditText name = edit("Название",title,48);
        if (!id.isEmpty()) content.addView(name);
        ColorChoice colors = colorChoices(color,false);
        content.addView(text("Цвет",13));
        content.addView(colors.spinner());
        CheckBox show = SlintRender.toggle(activity);
        show.setText("Видна на карте"); show.setChecked(visible); content.addView(show);
        if(!id.isEmpty()&&find(store.categories(),id)!=null){
            addRow(content,"Удалить категорию","Закладки останутся без категории",()->{
                SlintAlert editor=dialog;
                confirmCategoryRemoval(id,key->{if(dialog==editor&&editor!=null)editor.dismiss();});
            });
        }
        editDialog("Категория",content,() -> {
            String value = id.isEmpty() ? "Без категории" : clip(name.getText().toString(),48);
            if (value.isEmpty()) throw new IllegalArgumentException("Введите название");
            store.category(id,value,colors.selected(),show.isChecked());
            refresh();
        }, after);
    }
    private void editor(JSONObject old, boolean journey, boolean existing) {
        editor(old,journey,existing,null);
    }

    private void editor(JSONObject old, boolean journey, boolean existing,Runnable after) {
        if(openBookmarkForm(old,journey,existing,after))return;
        editorAndroid(old,journey,existing,false,"",after);
    }

    private void editorAndroid(JSONObject old, boolean journey, boolean existing,
                               boolean pendingNewCategory,String pendingCategoryName,Runnable after) {
        try {
            LinearLayout content = column();
            EditText name = edit(journey?"Название маршрута":"Название места",old.optString("name"),journey ? 100 : 80);
            String[] roles = {"Закладка","Дом","Работа"};
            String[] roleValues = {"favorite","home","work"};
            Spinner role = spinner(roles,Math.max(0,Arrays.asList(roleValues).indexOf(old.optString("role"))));
            role.setPrompt("Тип места");
            if (!journey) { content.addView(text("Тип места",13)); content.addView(role); }
            content.addView(name);
            TextView replacement=text("",13);
            replacement.setTextColor(MaterialPalette.of(dark).muted);
            content.addView(replacement);
            List<JSONObject> categories = store.categories();
            String[] names = new String[categories.size()+2];
            names[0] = "Без категории";
            int selected = 0;
            for (int i=0;i<categories.size();i++) {
                JSONObject group=categories.get(i); names[i+1]=group.optString("name");
                if (group.optString("id").equals(old.optString("categoryId"))) selected=i+1;
            }
            names[names.length-1]="Новая категория";
            if(pendingNewCategory)selected=names.length-1;
            Spinner group = spinner(names,selected);
            group.setPrompt("Категория");
            EditText newGroup = edit("Название новой категории",pendingCategoryName,48);
            newGroup.setVisibility(pendingNewCategory?View.VISIBLE:View.GONE);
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
            custom.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(128),
                (source,start,end,dest,dstart,dend)->limitMarker(source,start,end,dest,dstart,dend)});
            LinearLayout.LayoutParams customLayout=new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
            customLayout.topMargin=dp(8);
            content.addView(custom,customLayout);
            if(!cleanMarker(custom.getText().toString()).isEmpty())icon.setSelection(0);
            int[] lastIcon={icon.getSelectedItemPosition()};
            icon.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
                public void onItemSelected(AdapterView<?> p,View v,int position,long id){
                    if(position!=lastIcon[0]){lastIcon[0]=position;custom.setText("");}
                }
                public void onNothingSelected(AdapterView<?> p){}
            });
            custom.addTextChangedListener(new TextWatcher(){
                public void beforeTextChanged(CharSequence s,int start,int count,int after){}
                public void onTextChanged(CharSequence s,int start,int before,int count){}
                public void afterTextChanged(Editable text){
                    if(!cleanMarker(text.toString()).isEmpty()&&icon.getSelectedItemPosition()!=0){
                        lastIcon[0]=0;icon.setSelection(0);
                    }
                }
            });
            ColorChoice colors=colorChoices(marker==null?"":marker.optString("color"),true);
            icon.setPrompt("Значок");
            colors.spinner().setPrompt("Цвет");
            content.addView(text("Цвет",13)); content.addView(colors.spinner());
            CheckBox pin=SlintRender.toggle(activity); pin.setText("На главный экран"); pin.setChecked(old.optBoolean("pinned"));
            content.addView(pin);
            if(existing){
                Button remove=actionButton(journey?"Удалить маршрут":"Удалить закладку",()->{
                    SlintAlert editor=dialog;
                    new SlintAlert.Builder(activity,dark).setTitle(journey?"Удалить маршрут?":"Удалить закладку?")
                        .setNegativeButton("Отмена",null).setPositiveButton("Удалить",(dialog,which)->{
                            try{
                                store.remove(old.optString("id"),journey);
                                refresh();if(journey)actions.journeysChanged();
                                notifyMessage(journey?"Маршрут удалён":"Закладка удалена");
                                if(NativePlaces.this.dialog==editor&&editor!=null)editor.dismiss();
                            }catch(RuntimeException failure){notifyMessage("Не удалось удалить закладку");}
                        }).show();
                });
                remove.setTextColor(MaterialPalette.of(dark).error);
                content.addView(remove,new LinearLayout.LayoutParams(-1,dp(44)));
            }
            ScrollView scroll=new ScrollView(activity); scroll.addView(content);
            String[] createdGroup={null,null};
            SlintAlert editor=editDialog(journey?existing?"Изменить маршрут":"Сохранить маршрут":existing?"Изменить закладку":"Новая закладка",scroll,() -> {
                String title=clip(name.getText().toString(),journey?100:80);
                String roleValue=roleValues[role.getSelectedItemPosition()];
                if(!journey){
                    if("home".equals(roleValue))title="Дом";
                    if("work".equals(roleValue))title="Работа";
                }
                if(title.isEmpty())throw new IllegalArgumentException("Введите название");
                int index=group.getSelectedItemPosition();
                String category="";
                if (index==names.length-1) {
                    String categoryName=clip(newGroup.getText().toString(),48);
                    if (categoryName.isEmpty()) throw new IllegalArgumentException("Введите название категории");
                    if(createdGroup[0]!=null&&categoryName.equals(createdGroup[1]))category=createdGroup[0];
                    else {
                        category=id();
                        store.category(category,categoryName,nextCategoryColor(store.read(PLACES)),true);
                        createdGroup[0]=category;createdGroup[1]=categoryName;
                    }
                } else if(index>0) category=categories.get(index-1).optString("id");
                JSONObject item;
                try {item=new JSONObject(old.toString());} catch(Exception malformed){throw new IllegalArgumentException(malformed);}
                if(!journey) {
                    put(item,"role",roleValue);
                }
                put(item,"name",title); put(item,"categoryId",category); put(item,"pinned",pin.isChecked());
                JSONObject symbol=new JSONObject();
                String label=cleanMarker(custom.getText().toString());
                if(!label.isEmpty()) put(symbol,"text",label);
                else if(icon.getSelectedItemPosition()>0) put(symbol,"icon",ICONS[icon.getSelectedItemPosition()-1]);
                if(!colors.selected().isEmpty())put(symbol,"color",colors.selected());
                if(symbol.length()>0) put(item,"marker",symbol); else item.remove("marker");
                store.save(item,journey); refresh();
                if(journey)actions.journeysChanged();
                notifyMessage("Сохранено");
            },after);
            if(!journey){
                Runnable updateRole=()->{
                    String selectedRole=roleValues[role.getSelectedItemPosition()];
                    name.setVisibility("favorite".equals(selectedRole)?View.VISIBLE:View.GONE);
                    String note="";
                    boolean replacing=false;
                    if(!"favorite".equals(selectedRole)){
                        try {
                            for(JSONObject place:store.places()){
                                if(!old.optString("id").equals(place.optString("id"))&&selectedRole.equals(place.optString("role"))){
                                    note="Сейчас — "+place.optString("address",place.optString("name"));
                                    replacing=true;break;
                                }
                            }
                        }catch(RuntimeException ignored){note="Не удалось прочитать закладки";}
                    }
                    replacement.setText(note);
                    replacement.setVisibility(note.isEmpty()?View.GONE:View.VISIBLE);
                    Button save=editor.getButton(SlintAlert.BUTTON_POSITIVE);
                    if(save!=null)save.setText(replacing?"Заменить":"Сохранить");
                };
                role.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
                    public void onItemSelected(AdapterView<?> p,View v,int position,long id){updateRole.run();}
                    public void onNothingSelected(AdapterView<?> p){}
                });
                updateRole.run();
            }else replacement.setVisibility(View.GONE);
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
        ArrayAdapter<String> adapter=new ArrayAdapter<>(activity,android.R.layout.simple_spinner_item,rows);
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
    private void dismiss(){
        SlintPointCard.dismiss(activity);
        endPointSearch();
        revision++;
        cancelSearch();
        if(dialog!=null){
            SlintAlert prior=dialog;
            dialog=null;
            View focused=prior.getCurrentFocus();
            if(focused instanceof EditText){
                var ime=activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
                if(ime!=null)ime.hideSoftInputFromWindow(focused.getWindowToken(),0);
                focused.clearFocus();
            }
            prior.dismiss();
        }
    }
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
    private SlintAlert editDialog(String title,View view,Runnable save,Runnable after){
        SlintAlert next=own(builder(title,view).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",null).create());
        next.setOnDismissListener(v->{
            if(dialog==next){
                dialog=null;cancelSearch();
                if(after!=null&&!closed)after.run();
            }
        });
        Button saveButton = next.getButton(SlintAlert.BUTTON_POSITIVE);
        if (saveButton == null) return next;
        saveButton.setOnClickListener(v -> {
            try{save.run();next.dismiss();}
            catch(RuntimeException error){notifyMessage(error.getMessage()==null?"Не удалось сохранить":error.getMessage());}
        });
        return next;
    }
}
