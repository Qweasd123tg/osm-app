package app.sloi.map;

import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.Layer;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import okhttp3.Interceptor;
import okhttp3.Response;

import static org.maplibre.android.style.layers.PropertyFactory.visibility;

/** Owns one native screen. No Activity or Style is retained across activity recreation. */
final class NativeFeatures implements LabPlatform, NativePlaces.Actions {
    private final NativeMapActivity screen;
    private final MapLibreMap map;
    private final LabMobility mobility;
    private final NativePlaces places;
    private final NativeGuidance guidance;
    private final NativeVehicleCard vehicleCard;
    private final NativeOffline offline;
    private final NativeTripOptions options;
    private final NativeShadows shadows;
    private final NativeOutdoor outdoor;
    private final NativeImports imports;
    private final NativeMetroLayer metro;
    private final NativePresets presets;
    private final NativeMapGestures gestures;
    private final NativeTransportPanel transportPanel;
    private final SharedPreferences prefs;
    private final ExtensionStateStore state;
    private final NativeModuleState modules;
    private boolean lastLive;
    private boolean[] lastTypes;
    private java.util.Set<String> lastNumbers;
    private String lastMode;
    private final Map<String,Boolean> visible = new HashMap<>();
    private Style style;
    private org.maplibre.android.style.layers.PropertyValue<String> defaultRoof;
    private boolean resumed, testing, closed, overview;
    private int buildingLimit;
    private float buildingOpacity;
    private JSONObject ranges;
    private static final String DISTANCES = ExtensionStateStore.LAYER_DISTANCES_KEY;
    private static final String[][] OVERLAYS = {
        {"spb-live","Транспорт сейчас"}, {"spb-bus","Маршруты Петербурга"},
        {"spb-metro","Метро Петербурга"}, {"journey","Маршрут А → Б"},
        {"bookmarks","Закладки"}, {"buildings","3D-здания"}, {"shadows","Тени"},
        {"wind","Ветер"}, {"skate","Покрытие для скейта"}
    };
    private static final int[] LIMITS = {0,50,100,150,200,250,300,500,750,1000,1500,2000,3000,5000,10000,20000,-1};
    private static final String[] PATH = {"trip-background",LabPath.RIDE,LabPath.WALK,"trip-stops",
        "trip-names",LabPath.STOP_ICON,LabPath.NAVIGATION_STOP_NAMES,"trip-ends","trip-letters"};

    NativeFeatures(NativeMapActivity screen, FrameLayout root, MapLibreMap map, LabMobility mobility) {
        this.screen = screen;
        this.map = map;
        this.mobility = mobility;
        prefs = screen.getSharedPreferences("vulkan-map", 0);
        SharedPreferences shared = screen.getSharedPreferences("extension-state", 0);
        state = new ExtensionStateStore(new ExtensionStateStore.Backend() {
            public String read(String key) { return shared.getString(key,null); }
            public boolean write(String key,String value) { return shared.edit().putString(key,value).commit(); }
        });
        offline = new NativeOffline(screen,map);
        offline.setMapChanged(screen::refreshMap);
        places = new NativePlaces(screen,map,this);
        offline.setPlacesReady(places::setOffline);
        guidance = new NativeGuidance(screen,map,root);
        vehicleCard = new NativeVehicleCard(screen,map,mobility,guidance,this);
        guidance.setOnNavigationEnded(mobility::navigationEnded);
        guidance.navigationActions(mobility::fitNavigation,mobility::finishNavigation);
        options = new NativeTripOptions(screen,offline,mobility::routeOptionsChanged);
        outdoor = new NativeOutdoor(screen,map);
        shadows = new NativeShadows(screen,map,offline);
        metro = new NativeMetroLayer(screen,map,places);
        imports = new NativeImports(screen,map);
        imports.setPlaces(places);
        imports.setChanged(this::updateLayers);
        modules=new NativeModuleState(screen);
        mobility.initMode(state.read(ExtensionStateStore.ROUTE_MODE_KEY));
        presets = new NativePresets(screen,mobility);
        restoreTransport();
        transportPanel=new NativeTransportPanel(screen,map,places,metro,presets,mobility,this::updateLayers);
        transportPanel.setWatches(this::watches);
        gestures=new NativeMapGestures(screen,map);
        gestures.setOnTouchDown(mobility::remember);
        gestures.setOnManualInput(()->{overview(false);guidance.manualMove();vehicleCard.manualMove();});
        gestures.setOnActiveChange(active->{if(!active)idle();});
        readDistances();
        frameLimit();
        map.addOnCameraMoveStartedListener(reason -> {
            if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) overview(false);
        });
    }

    private void restoreTransport() {
        NativeModuleState.Entry live=modules.read("spb-live");
        if (live!=null) {
            JSONObject saved=live.settings();
            String packed=saved.optString("routes","");
            try {
                if (!packed.isEmpty()) {
                    JSONArray rows=new JSONArray(packed);
                    List<NativePresets.Route> entries=new java.util.ArrayList<>();
                    for (int i=0;i<rows.length();i++) {
                        JSONObject row=rows.getJSONObject(i);
                        entries.add(new NativePresets.Route(row.getString("type"),row.getString("number"),row.getString("color")));
                    }
                    NativePresets.Preset preset=NativePresets.normalize("live","Транспорт",entries);
                    boolean[] types=NativePresets.types(preset);
                    mobility.setPresetColors(NativePresets.colors(preset));
                    mobility.setFilters(types[0],types[1],types[2],NativePresets.keys(preset));
                } else {
                    String number=saved.optString("route","").trim().toUpperCase(java.util.Locale.ROOT);
                    mobility.setPresetColors(java.util.Collections.emptyMap());
                    mobility.setFilters(saved.optBoolean("bus",true),saved.optBoolean("tram",true),
                        saved.optBoolean("trolley",true),number.isEmpty()?java.util.Collections.emptySet():java.util.Collections.singleton(number));
                }
            } catch (JSONException | IllegalArgumentException invalid) {
                android.util.Log.w("SloiNative","Не прочитаны фильтры транспорта");
            }
            mobility.toggleLive(live.enabled());
        }
        lastTypes=mobility.types();
        lastNumbers=mobility.numbers();
        lastLive=mobility.liveEnabled();
        lastMode=mobility.routeMode();
    }
    private void saveTransport() {
        boolean[] types=mobility.types();
        boolean live=mobility.liveEnabled();
        java.util.Set<String> numbers=mobility.numbers();
        if (live!=lastLive || !java.util.Arrays.equals(lastTypes,types) || !lastNumbers.equals(numbers)) {
            JSONObject patch=NativePlacesStore.object("bus",types[0],"tram",types[1],"trolley",types[2]);
            if (numbers.isEmpty() && !lastNumbers.isEmpty()) {
                NativePlacesStore.put(patch,"route","");
                NativePlacesStore.put(patch,"routes","");
            }
            if (modules.save("spb-live",live,patch)) {
                lastTypes=types;
                lastNumbers=numbers;
                lastLive=live;
            }
        }
        String mode=mobility.routeMode();
        if (!mode.equals(lastMode) && state.write(ExtensionStateStore.ROUTE_MODE_KEY,mode)) lastMode=mode;
    }
    public Dock dock(java.util.function.IntConsumer action,Runnable fallback) {
        return prefs.getBoolean("slint",true) ? SlintDock.create(screen,action,fallback) : null;
    }

    public void attach(Style style,boolean dark) {
        this.style = style;
        defaultRoof=null;
        applyBuildings();
        imports.attach(style,dark);
        metro.attach(style,dark);
        shadows.attach(style,dark);
        outdoor.attach(style,dark);
        places.attach(style,dark);
        guidance.attach(style,dark);
        updateLayers();
    }
    public void detach() {
        style = null;
        defaultRoof=null;
        visible.clear();
        vehicleCard.dismiss();
        guidance.detach();
        places.detach();
        outdoor.detach();
        shadows.detach();
        metro.detach();
        imports.detach();
    }
    public void resume() {
        if (closed || resumed) return;
        resumed = true;
        if (testing) return;
        gestures.resume();
        guidance.resume();
        shadows.resume();
        outdoor.resume();
        idle();
    }
    public void pause() {
        resumed = false;
        gestures.pause();
        guidance.pause();
        shadows.pause();
        outdoor.pause();
    }
    public void benchmark(boolean running) {
        testing = running;
        if (running) gestures.pause();
        else if (resumed) gestures.resume();
        frameLimit();
        if (running) {
            guidance.pause();
            shadows.pause();
            outdoor.pause();
        } else if (resumed) {
            guidance.resume();
            shadows.resume();
            outdoor.resume();
            idle();
        }
    }
    public void close() {
        closed = true;
        gestures.close();
        transportPanel.close();
        style = null;
        defaultRoof=null;
        vehicleCard.close();
        guidance.close();
        outdoor.close();
        shadows.close();
        places.close();
        metro.close();
        imports.close();
        offline.close();
        SlintRender.trim();
    }
    public void idle() {
        if (!resumed || closed || testing || style == null || gestures.active()) return;
        offline.cameraIdle();
        if (style == null) return;
        shadows.idle();
        outdoor.idle();
        updateLayers();
    }
    public void permissions(int request,String[] names,int[] results) { guidance.permissions(request,names,results); }
    public void result(int request,int result,Intent data) {
        offline.result(request,result,data);
        imports.result(request,result,data);
    }
    public void open(Intent intent) {
        if (intent.getBooleanExtra("watch",false)) { watches(); return; }
        Uri uri = intent.getData();
        if (uri == null || !"geo".equalsIgnoreCase(uri.getScheme())) return;
        beforeTrip();
        String data = uri.getEncodedSchemeSpecificPart();
        if (data == null || data.length() > 4096) return;
        int split = data.indexOf('?');
        Uri params = Uri.parse("https://localhost/?" + (split >= 0 ? data.substring(split+1) : ""));
        String query = params.getQueryParameter("q");
        String value = query == null || query.trim().isEmpty() ? Uri.decode(split < 0 ? data : data.substring(0,split)) : query;
        LatLng point = coordinate(value);
        if (point == null) { places.search(value); return; }
        int zoom = 16;
        try { zoom = Math.max(1,Math.min(19,Integer.parseInt(params.getQueryParameter("z")))); }
        catch (NumberFormatException ignored) {}
        map.animateCamera(NativeMapActivity.centerPoint(map,point,zoom));
        places.place(point);
    }
    static LatLng coordinate(String raw) {
        int suffix=raw.indexOf('(');
        String[] values=(suffix < 0 ? raw : raw.substring(0,suffix)).trim().split(",",-1);
        if (values.length != 2 && values.length != 3) return null;
        try {
            double lat=Double.parseDouble(values[0].trim()), lon=Double.parseDouble(values[1].trim());
            if (Math.abs(lat)<=85.051129 && Math.abs(lon)<=180) return new LatLng(lat,lon);
        } catch (NumberFormatException ignored) {}
        return null;
    }
    public boolean back() { return places.back() || transportPanel.back() || guidance.back() || outdoor.back(); }
    public boolean inspectVehicle(LabTransit.Vehicle vehicle,LabTransit.Line line,boolean navigating) {
        cancelMapLocate();
        metro.cancelStationSearch();
        places.closePlace();
        vehicleCard.open(vehicle,line,navigating);
        return true;
    }
    public void vehicles(List<LabTransit.Vehicle> display) { vehicleCard.update(display); }
    public boolean dismissPopup() { return vehicleCard.dismiss() || SlintPointCard.dismissPopup(screen); }
    public boolean metroStation(String id,LatLng point,Runnable returnTo) {
        beforeTrip();
        return metro.searchStation(id,point,returnTo);
    }
    public boolean pick(LatLng point) { return places.pick(point) || guidance.tap(point) || outdoor.tap(point); }
    public boolean tap(LatLng point) {
        return places.tap(point) || metro.tap(point) || imports.tap(point) || shadows.tap(point);
    }
    public void stop(LatLng point,String name,String type) { cancelMapLocate(); places.stop(point,name,type); }
    public void place(LatLng point) { cancelMapLocate(); places.place(point); }
    public void search() { beforeTrip(); places.search(); }
    public void pickPoint(boolean origin,java.util.function.BiConsumer<LatLng,String> selected) {
        beforeTrip();
        places.pickPoint(origin,selected);
    }
    public void searchPoint(boolean origin,java.util.function.BiConsumer<LatLng,String> selected) {
        beforeTrip();
        places.searchPoint(origin,selected);
    }
    public boolean transport() {
        cancelMapLocate();
        places.closePlace();
        if (transportPanel.visible()) transportPanel.back(); else transportPanel.open();
        return true;
    }
    public void locate() { places.closePlace(); guidance.locate(); }
    public void cancelMapLocate() { guidance.cancelMapLocate(); }
    public void beforeTrip() { cancelMapLocate(); metro.cancelStationSearch(); vehicleCard.dismiss(); places.closePlace(); transportPanel.close(); }
    public void addSkateMark() { beforeTrip(); outdoor.addSkateMark(); }
    public void origin(Consumer<LatLng> action) { guidance.origin(action); }
    public void origin(LatLng point) { origin(point,null); }
    public void origin(LatLng point,Runnable returnTo) { beforeTrip(); mobility.origin(point,returnTo); }
    public void destination(LatLng point) { destination(point,null); }
    public void destination(LatLng point,Runnable returnTo) { beforeTrip(); mobility.destination(point,returnTo); }
    public void journey(LatLng a,LatLng b,String mode) { journey(a,b,mode,null); }
    public void journey(LatLng a,LatLng b,String mode,Runnable returnTo) { beforeTrip(); mobility.journey(a,b,mode,returnTo); }
    public void journeyPreferences(JSONObject value) { options.load(value); }
    public JSONObject preferences() { return options.json(); }
    public void line(String id,String name) { line(id,name,null); }
    public void line(String id,String name,Runnable returnTo) { beforeTrip(); mobility.openLine(id,name,returnTo); }
    public void bookmarks() { places.bookmarks(); }
    public List<LabControls.QuickChoice> quick() { return places.quick(); }
    public void saveJourney(LatLng a,LatLng b,String mode) { places.saveJourney(a,b,mode); }
    public boolean journeySaved(LatLng a,LatLng b,String mode) { return places.journeySaved(a,b,mode); }
    public void journeysChanged() { mobility.journeysChanged(); }
    public void navigate(LabRouter.Route route,LatLng destination) { guidance.navigate(route,destination); }
    public void stopNavigation() { guidance.stopNavigation(); }
    public void watch(LabTransit.Vehicle vehicle,LabTransit.Line line,int direction) { guidance.watch(vehicle,line,direction); }
    public void watches() { guidance.watches(); }
    public void options() { options.menu(); }
    public void sortOptions() { options.sortMenu(); }
    public float buildingOpacity() {return buildingOpacity;}
    public void alternatives(List<LabRouter.Route> routes,int selected,java.util.function.IntConsumer select) {
        NativeSheet choices=new NativeSheet(screen,"Все варианты");
        choices.headerAction("Фильтры",this::options);
        choices.routes(routes,selected,select);
        choices.show();
    }
    public void presets() { presets.menu(); }
    public String sourceUrl() { return offline.sourceUrl(); }
    public void fallback() { offline.fallback(); }
    public Response intercept(Interceptor.Chain chain) throws IOException { return offline.intercept(chain); }
    public List<LabRouter.Route> plan(LabRouter router,String mode,LatLng a,LatLng b) throws IOException {
        return options.plan(router,mode,a,b);
    }
    public LabTransit.Line line(LabTransit source,String id) throws IOException {
        if (id.matches("[0-9]{1,18}")) {
            NativeOfflineTransit local = new NativeOfflineTransit(offline.transit(),offline.routes());
            String version = local.version();
            if (!version.isEmpty()) {
                try { return LabTransit.parseLine(local.read(version,id+".json",2*1024*1024),id); }
                catch (InterruptedIOException cancelled) { throw cancelled; }
                catch (IOException | JSONException unavailable) { /* The catalogue may contain only some lines. */ }
            }
        }
        return source.line(id);
    }
    public void stops(LabTransit.Line line) {
        NativeSheet sheet = new NativeSheet(screen,line.name());
        sheet.section("Остановки");
        for (LabTransit.Stop stop:line.stops()) sheet.item(stop.name(),"",()->{
            LatLng point=new LatLng(stop.lat(),stop.lon());
            map.animateCamera(NativeMapActivity.centerPoint(map,point,17));
            stop(point,stop.name(),line.type());
        });
        sheet.show();
    }

    public void layers() {
        beforeTrip();
        NativeSheet sheet=new NativeSheet(screen,"Слои карты");
        sheet.headerAction("Настройки",this::settings);
        sheet.section("Расширения");
        sheet.item("Маршруты Петербурга","",mobility.lineSelected(),places::transportSearch,on->{
            if (on) {
                sheet.dismiss();
                places.transportSearch();
            } else mobility.hideLine();
            updateLayers();
        });
        sheet.item("Транспорт сейчас","",mobility.liveEnabled(),mobility::openFilterOptions,on->{
            mobility.toggleLive(on);
            updateLayers();
        });
        sheet.item("Метро Петербурга","",metro.enabled(),metro::menu,on->{metro.enable(on);updateLayers();});
        sheet.item("Тени","",shadows.enabled(),shadows::menu,on->{shadows.enable(on);updateLayers();});
        if (outdoor.windAvailable()) sheet.item("Ветер","",outdoor.windEnabled(),outdoor::wind,on->{outdoor.windEnabled(on);updateLayers();});
        if (outdoor.skateAvailable()) sheet.item("Покрытие для скейта","",outdoor.skateEnabled(),outdoor::skate,on->{outdoor.skateEnabled(on);updateLayers();});
        sheet.section("На карте");
        sheet.item("Закладки","",prefs.getBoolean("show-places",true),places::categories,on->{
            prefs.edit().putBoolean("show-places",on).apply(); updateLayers();
        });
        sheet.item("Здания","",buildingLimit>0,this::buildingOptions,on->{
            prefs.edit().putBoolean("buildings",on).apply();
            readDistances(); applyBuildings(); updateLayers();
        });
        sheet.section("Свои данные");
        sheet.item("Слои GeoJSON","Добавить или настроить",imports::menu);
        sheet.show();
    }

    private void settings(){
        NativeSheet sheet=new NativeSheet(screen,"Настройки",this::layers);
        sheet.group(new String[]{"Офлайн-карты","Расширения","Дальность показа"},
            new String[]{"DOWNLOAD","LAYERS","RULER"},this::offlinePage,this::extensions,this::distances);
        sheet.section("Вид карты");
        sheet.segment(new String[]{"2D","3D"},map.getCameraPosition().tilt>.1?1:0,
            i->screen.setTilt(i==1));
        sheet.section("Оформление");
        int choice=prefs.getInt("appearance",prefs.contains("dark")?(prefs.getBoolean("dark",false)?2:1):0);
        sheet.segment(new String[]{"Системная","Светлая","Тёмная"},choice,i->{
            screen.appearance(i);
            settings();
        });
        sheet.setting("Режим экономии",prefs.getBoolean("economy",false),on->{
            prefs.edit().putBoolean("economy",on).apply(); frameLimit();
        });
        sheet.version(this::interfacePage);
        sheet.show();
    }
    private void offlinePage(){offline.menu(this::settings);}
    private void interfacePage(){
        NativeSheet sheet=new NativeSheet(screen,"Интерфейс и карта",this::settings);
        if (BuildConfig.SLOI_SLINT) sheet.setting("Интерфейс Slint",screen.controls().useDock(),on->{
            prefs.edit().putBoolean("slint",on).apply();
            screen.controls().configureDock();
            screen.controls().invalidate();
            if(on&&!screen.controls().useDock())
                Toast.makeText(screen,"Для текущих настроек доступности включён интерфейс Android",Toast.LENGTH_SHORT).show();
            sheet.dismiss();
            interfacePage();
        });
        sheet.group(new String[]{"Классическая карта","Проверить плавность карты"},
            new String[]{"MAP","CLOCK"},screen::classic,screen::toggleBenchmark);
        sheet.note("Слои "+BuildConfig.VERSION_NAME+" · MapLibre Native Vulkan");
        sheet.show();
    }
    private void extensions(){
        NativeSheet sheet=new NativeSheet(screen,"Расширения",this::settings);
        sheet.section("Установлены");
        List<String> titles=new java.util.ArrayList<>(),marks=new java.util.ArrayList<>();
        List<Runnable> actions=new java.util.ArrayList<>();
        java.util.Collections.addAll(titles,"Маршруты Петербурга","Транспорт сейчас","Метро Петербурга","Тени");
        java.util.Collections.addAll(marks,"ROUTE","CITYBUS","METRO","SHADOW");
        actions.add(places::transportSearch);actions.add(mobility::openFilterOptions);
        actions.add(metro::menu);actions.add(shadows::menu);
        if (outdoor.windAvailable()) { titles.add("Ветер");marks.add("WIND");actions.add(outdoor::wind); }
        if (outdoor.skateAvailable()) { titles.add("Покрытие для скейта");marks.add("SKATE");actions.add(outdoor::skate); }
        if (imports.waterInstalled()) { titles.add("Питьевая вода · Петербург");marks.add("WATER");actions.add(imports::menu); }
        sheet.group(titles.toArray(new String[0]),marks.toArray(new String[0]),actions.toArray(new Runnable[0]));
        if (!imports.waterInstalled()) {
            sheet.section("Доступно");
            sheet.install("Питьевая вода · Петербург","179 точек из OpenStreetMap",imports::importCatalog);
        }
        sheet.show();
    }

    private void buildingOptions(){
        NativeSheet sheet=new NativeSheet(screen,"Здания");
        sheet.range("Прозрачность зданий",10,100,Math.round(buildingOpacity*100),percent->{
            buildingOpacity=percent/100f;
            prefs.edit().putInt("building-opacity",percent).apply();
            applyBuildings();
        });
        sheet.setting("Цвет по достоверности высоты",prefs.getBoolean("height-source",false),on->{
            prefs.edit().putBoolean("height-source",on).apply();
            applyBuildings();
        });
        sheet.note("Зелёный — высота указана в OSM. Жёлтый — рассчитана по этажам. Красный — оценка по типу здания.");
        sheet.show();
    }
    private void applyBuildings(){
        screen.updateBuildings();
        if(style==null)return;
        String id=screen.night()?"base-dark:building":"base-light:building";
        show(id,buildingLimit>0);
        Layer footprint=style.getLayer(id);
        if (footprint!=null) footprint.setProperties(org.maplibre.android.style.layers.PropertyFactory.fillOpacity(
            org.maplibre.android.style.expressions.Expression.interpolate(
                org.maplibre.android.style.expressions.Expression.linear(),org.maplibre.android.style.expressions.Expression.zoom(),
                org.maplibre.android.style.expressions.Expression.stop(13,buildingOpacity*.24f),
                org.maplibre.android.style.expressions.Expression.stop(15,buildingOpacity))));
        org.maplibre.android.style.layers.FillExtrusionLayer volumes=style.getLayerAs("basemap-volumes");
        if (volumes==null) return;
        if (defaultRoof==null) defaultRoof=volumes.getFillExtrusionColor();
        if(prefs.getBoolean("height-source",false)) {
            volumes.setProperties(org.maplibre.android.style.layers.PropertyFactory.fillExtrusionColor(
                org.maplibre.android.style.expressions.Expression.match(
                    org.maplibre.android.style.expressions.Expression.get("height_source"),
                    org.maplibre.android.style.expressions.Expression.literal("#c76357"),
                    org.maplibre.android.style.expressions.Expression.stop("height","#3f8b67"),
                    org.maplibre.android.style.expressions.Expression.stop("levels","#e0a22f"))));
        } else if (defaultRoof!=null) volumes.setProperties(defaultRoof);
    }
    private void frameLimit() {
        screen.mapView().setMaximumFps(!testing && prefs.getBoolean("economy",false) ? 30 : Integer.MAX_VALUE);
    }
    public int buildingLimit() { return buildingLimit; }
    private void readDistances() {
        String saved = state.read(DISTANCES);
        ranges = null;
        try { if (saved!=null) ranges=new JSONObject(saved).optJSONObject("ranges"); }
        catch (JSONException ignored) {}
        if (ranges==null) ranges=new JSONObject();
        buildingOpacity=prefs.getInt("building-opacity",65)/100f;
        buildingLimit = prefs.getBoolean("buildings",true) ? ranges.optInt("buildings",250) : 0;
        metro.distance(ranges.optInt("spb-metro"));
        shadows.distance(ranges.optInt("shadows"));
        outdoor.distances(ranges.optInt("wind"),ranges.optInt("skate"));
    }
    static String label(int meters) {
        if (meters==0) return "Авто";
        if (meters==-1) return "Не скрывать";
        if (meters<1000) return meters+" м";
        return (meters%1000==0 ? String.valueOf(meters/1000) : String.valueOf(meters/1000.0).replace('.',','))+" км";
    }
    private void distances() {
        NativeSheet sheet=new NativeSheet(screen,"Дальность показа",this::settings);
        sheet.note("Слой виден, пока расстояние на шкале карты не превышает выбранное.");
        for (String[] row:OVERLAYS) {
            sheet.item(row[1],label(ranges.optInt(row[0])),()->distance(row[0],row[1]));
        }
        sheet.show();
    }
    private void distance(String key,String title) {
        NativeSheet sheet=new NativeSheet(screen,title);
        int cap=switch (key) { case "wind"->2000; case "buildings"->250; case "shadows"->500; default->0; };
        for (int meters:LIMITS) {
            if (cap>0 && (meters>cap || meters<0)) continue;
            sheet.item(label(meters),meters==ranges.optInt(key)?"Выбрано":"",()->{
                String raw=state.read(DISTANCES);
                try {
                    JSONObject value=raw==null ? new JSONObject().put("version",1).put("ranges",new JSONObject())
                        : new JSONObject(raw);
                    JSONObject current=value.getJSONObject("ranges");
                    if (meters==0) current.remove(key); else current.put(key,meters);
                    if (state.compareAndSet(DISTANCES,raw,value.toString())!=1) throw new JSONException("write");
                } catch (JSONException err) {
                    Toast.makeText(screen,"Не удалось сохранить дальность",Toast.LENGTH_SHORT).show();
                }
                readDistances(); screen.updateBuildings(); updateLayers(); distances();
            });
        }
        sheet.show();
    }
    private boolean inRange(String key,double meters) {
        int max=ranges.optInt(key);
        return max<=0 || meters<=max;
    }
    public void overview(boolean show) {
        if (overview==show || closed) return;
        overview=show;
        if (show) updateLayers();
    }
    public void stateChanged() {
        if (closed) return;
        saveTransport();
        if (style!=null) updateLayers();
    }
    private void updateLayers() {
        screen.controls().skateAction(outdoor.skateEnabled(),outdoor.skateEditing());
        boolean saved=prefs.getBoolean("show-places",true);
        screen.controls().updateCount((mobility.liveEnabled()?1:0)+(mobility.lineSelected()?1:0)+(shadows.enabled()?1:0)
            +(metro.enabled()?1:0)+(outdoor.windEnabled()?1:0)+(outdoor.skateEnabled()?1:0)
            +imports.count());
        if (style==null || testing) return;
        CameraPosition camera=map.getCameraPosition();
        if (camera.target==null) return;
        double scale=NativeMetroLayer.scale(camera.target.getLatitude(),camera.zoom);
        for (String id:LabVehicles.LAYERS) show(id,inRange("spb-live",scale));
        for (String id:NativePlaces.LAYERS) show(id,saved && inRange("bookmarks",scale));
        boolean path=overview || inRange(mobility.lineSelected()?"spb-bus":"journey",scale);
        for (String id:PATH) show(id,path);
    }
    private void show(String id,boolean on) {
        if (Boolean.valueOf(on).equals(visible.get(id))) return;
        Layer layer=style.getLayer(id);
        if (layer!=null) {
            layer.setProperties(visibility(on?"visible":"none"));
            visible.put(id,on);
        }
    }
}
