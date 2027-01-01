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
    private SlintOptionsView.SearchState alternativeSearch;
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
        // Older native builds also kept a per-renderer visibility bit.
        // Preserve its effective hidden state while moving to shared bookmarks.
        if(prefs.contains("show-places") &&
            (prefs.getBoolean("show-places",true) || places.mapEnabled(false)))
            prefs.edit().remove("show-places").apply();
        offline.setPlacesReady(places::setOffline);
        guidance = new NativeGuidance(screen,map,root);
        vehicleCard = new NativeVehicleCard(screen,map,mobility,guidance,this);
        guidance.setOnNavigationEnded(mobility::navigationEnded);
        guidance.navigationActions(mobility::fitNavigation,mobility::finishNavigation);
        options = new NativeTripOptions(screen,offline,mobility::routeOptionsChanged,mobility::routeOrderingChanged);
        NativeWindLayer wind = new NativeWindLayer(screen,root,map,offline,state,this::layerSettingsChanged,this::inspectWind,
            back -> distance("wind","Ветер",back));
        outdoor = new NativeOutdoor(screen,map,state,wind,this::layerSettingsChanged,this::packagesChanged,
            this::prepareSkate,back -> distance("skate","Покрытие для скейта",back));
        shadows = new NativeShadows(screen,map,offline);
        offline.setBuildingsChanged(() -> {
            wind.buildingDataChanged();
            shadows.buildingDataChanged();
        });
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
        transportPanel.setFilterAction(()->liveOptions(null));
        gestures=new NativeMapGestures(screen,map);
        gestures.setOnTouchDown(mobility::remember);
        gestures.setOnManualInput(()->{overview(false);outdoor.manualMove();guidance.manualMove();vehicleCard.manualMove();});
        gestures.setOnActiveChange(active -> {
            wind.pairGesture(active);
            if (!active) idle();
        });
        readDistances();
        frameLimit();
        map.addOnCameraMoveStartedListener(reason -> {
            shadows.cameraMoving();
            if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                overview(false);
                outdoor.manualMove();
            }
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
        imports.resume();
        if (testing) return;
        gestures.resume();
        guidance.resume();
        shadows.resume();
        outdoor.resume();
        idle();
    }
    public void pause() {
        resumed = false;
        imports.pause();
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
            if (style != null) vehiclesInRange(true);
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
    @Override public void topToolReserved(boolean reserved) { outdoor.reserveChipSpace(reserved); }
    private void inspectWind(boolean show) {
        if (show) {
            cancelMapLocate();
            metro.cancelStationSearch();
            vehicleCard.dismiss();
            places.closePlace();
        }
        transportPanel.inspectingWind(show);
    }
    public boolean back() {
        return outdoor.back() || outdoor.windBack() || places.back() || transportPanel.back() || guidance.back();
    }
    public boolean inspectVehicle(LabTransit.Vehicle vehicle,LabTransit.Line line,boolean navigating) {
        cancelMapLocate();
        metro.cancelStationSearch();
        places.closePlace();
        vehicleCard.open(vehicle,line,navigating);
        return true;
    }
    public void vehicles(List<LabTransit.Vehicle> display) { vehicleCard.update(display); guidance.vehicles(display); }
    public boolean dismissPopup() { return vehicleCard.dismiss() || SlintPointCard.dismissPopup(screen); }
    public boolean metroStation(String id,LatLng point,Runnable returnTo) {
        beforeTrip();
        return metro.searchStation(id,point,returnTo);
    }
    public boolean pick(LatLng point) {
        if (outdoor.skateEditing()) return outdoor.tap(point);
        return places.pick(point) || outdoor.measureWind(point) || guidance.tap(point) || outdoor.tap(point);
    }
    public boolean tap(LatLng point) {
        return places.tap(point) || metro.tap(point) || imports.tap(point) || shadows.tap(point);
    }
    public void stop(LatLng point,String name,String type) { cancelMapLocate(); places.stop(point,name,type); }
    @Override public void stop(LabTransit.Stop stop,String type) {
        cancelMapLocate();
        places.stop(new LatLng(stop.lat(),stop.lon()),stop.name(),null,false,type,stop.id());
    }
    public void place(LatLng point) { cancelMapLocate(); places.place(point); }
    public void search() { beforeTrip(); places.search(); }
    public void pickPoint(boolean origin,LabPlatform.PointResult selected) {
        beforeTrip();
        places.pickPoint(origin,selected);
    }
    public void searchPoint(boolean origin,LabPlatform.PointResult selected) {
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
    public void beforeTrip() { outdoor.collapseWind(); cancelMapLocate(); metro.cancelStationSearch(); vehicleCard.dismiss(); places.closePlace(); transportPanel.close(); }
    public void addSkateMark() { outdoor.addSkateMark(); }

    private void prepareSkate() {
        places.cancelPointSelection();
        beforeTrip();
    }
    public void origin(Consumer<LatLng> action) { guidance.origin(action); }
    public void origin(LatLng point) { origin(point,null); }
    public void origin(LatLng point,Runnable returnTo) { beforeTrip(); mobility.origin(point,returnTo); }
    @Override public void origin(LatLng point,String label,Runnable returnTo) {
        beforeTrip();
        mobility.origin(point,label,returnTo);
    }
    public void destination(LatLng point) { destination(point,null); }
    public void destination(LatLng point,Runnable returnTo) { beforeTrip(); mobility.destination(point,returnTo); }
    @Override public void destination(LatLng point,String label,Runnable returnTo) {
        beforeTrip();
        mobility.destination(point,label,returnTo);
    }
    public void journey(LatLng a,LatLng b,String mode) { journey(a,b,mode,null); }
    public void journey(LatLng a,LatLng b,String mode,Runnable returnTo) { beforeTrip(); mobility.journey(a,b,mode,returnTo); }
    @Override public void journey(LatLng a,String fromName,LatLng b,String toName,String mode,Runnable returnTo) {
        beforeTrip();
        mobility.journey(a,fromName,b,toName,mode,returnTo);
    }
    public void journeyPreferences(JSONObject value) { options.load(value); }
    public JSONObject preferences() { return options.json(); }
    public void line(String id,String name) { line(id,name,null); }
    public void line(String id,String name,Runnable returnTo) { beforeTrip(); mobility.openLine(id,name,returnTo); }
    @Override public void line(String id,String name,Runnable returnTo,String stopId,int direction) {
        beforeTrip();
        mobility.openLine(id,name,returnTo,stopId,direction);
    }
    public void bookmarks() { places.bookmarks(); }
    public List<LabControls.QuickChoice> quick() { return places.quick(); }
    public void saveJourney(LatLng a,String fromName,LatLng b,String toName,String mode) {
        places.saveJourney(a,fromName,b,toName,mode);
    }
    public boolean journeySaved(LatLng a,LatLng b,String mode) { return places.journeySaved(a,b,mode); }
    public void journeysChanged() { mobility.journeysChanged(); }
    public void navigate(LabRouter.Route route,LatLng destination) { guidance.navigate(route,destination); }
    public void stopNavigation() { guidance.stopNavigation(); }
    public void watch(LabTransit.Vehicle vehicle,LabTransit.Line line,int direction) { guidance.watch(vehicle,line,direction); }
    public void watches() { guidance.watches(); }
    public void options() { options.menu(); }
    public void sortOptions() { options.sortMenu(); }
    public float buildingOpacity() {return buildingOpacity;}
    public void alternatives(long plan,List<LabRouter.Route> routes,int selected,
                             java.util.function.IntConsumer select,Runnable reopen) {
        NativeSheet choices=new NativeSheet(screen,"Все варианты");
        choices.headerAction("Фильтры",()->options.menu(reopen));
        if(alternativeSearch==null||!alternativeSearch.isFor(plan))
            alternativeSearch=new SlintOptionsView.SearchState(plan,routes);
        else alternativeSearch.updateOrder(routes);
        choices.routes(routes,selected,alternativeSearch,select);
        choices.show();
    }
    public void presets() { presets.menu(); }
    public String sourceUrl() { return offline.sourceUrl(); }
    public void fallback() { offline.fallback(); }
    public Response intercept(Interceptor.Chain chain) throws IOException { return offline.intercept(chain); }
    public List<LabRouter.Route> plan(LabRouter router,String mode,LatLng a,LatLng b) throws IOException {
        return options.plan(router,mode,a,b);
    }
    public List<LabRouter.Route> orderRoutes(List<LabRouter.Route> original){return options.order(original);}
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
            stop(stop,line.type());
        });
        sheet.show();
    }

    private NativeSheet layerPage, extensionPage;
    private void packagesChanged() {
        if (closed) return;
        layerSettingsChanged();
        if (extensionPage != null && extensionPage.isShowing()) {
            extensionPage.dismiss();
            extensions(true);
        } else if (layerPage != null && layerPage.isShowing()) {
            layerPage.dismiss();
            layers(true);
        }
    }

    public void layers() { layers(false); }
    private void layers(boolean reverse) {
        cancelMapLocate();
        metro.cancelStationSearch();
        vehicleCard.dismiss();
        places.closePlace();
        // Layer/settings dialogs temporarily cover the map. Keep the current
        // route and metro selection intact until a deliberate map action.
        if(reverse)transportPanel.layersChanged();
        NativeSheet sheet=new NativeSheet(screen,"Слои карты",null,reverse);
        layerPage=sheet;
        sheet.onDismiss(() -> { if (layerPage==sheet) layerPage=null; });
        sheet.headerAction("Настройки",this::settings);
        sheet.section("Расширения");
        Runnable searchRoutes=()->places.transportSearch(()->layers(true));
        sheet.item("Маршруты Петербурга","",mobility.lineSelected(),searchRoutes,on->{
            if (on) {
                sheet.dismiss();
                searchRoutes.run();
            } else mobility.hideLine();
            layerSettingsChanged();
        });
        sheet.item("Транспорт сейчас",SlintSheetModel.transportFilterCaption(mobility.types(),mobility.numbers()),
            mobility.liveEnabled(),()->liveOptions(()->layers(true)),on->{
            mobility.toggleLive(on);
            layerSettingsChanged();
        });
        sheet.item("Метро Петербурга","",metro.enabled(),()->metro.menu(()->layers(true),this::layerSettingsChanged),
            on->{metro.enable(on);layerSettingsChanged();});
        sheet.item("Тени","",shadows.enabled(),()->shadowOptions(()->layers(true),false),
            on->{shadows.enable(on);layerSettingsChanged();});
        if (outdoor.windAvailable()) sheet.item("Ветер","",outdoor.windEnabled(),()->outdoor.wind(()->layers(true)),
            outdoor::windEnabled);
        if (outdoor.skateAvailable()) sheet.item("Покрытие для скейта","",outdoor.skateEnabled(),()->outdoor.skate(()->layers(true)),
            on->{if(!outdoor.skateEnabled(on)){sheet.dismiss();layers(true);}});
        sheet.section("На карте");
        sheet.item("Закладки","",bookmarksVisible(),()->places.categories(()->layers(true)),on->{
            if(places.mapEnabled(on)) {
                prefs.edit().remove("show-places").apply();
                layerSettingsChanged();
            } else {
                sheet.dismiss();
                layers(true);
            }
        });
        sheet.item("Здания","",buildingLimit>0,this::buildingOptions,this::buildingsVisible);
        sheet.section("Свои данные");
        sheet.item("Слои GeoJSON","Добавить или настроить",()->imports.menu(()->layers(true)));
        sheet.show();
    }

    private void liveOptions(Runnable back) {
        if(closed||screen.isFinishing()||screen.isDestroyed())return;
        // Cover the current view, including a selected metro line or trip.
        // Replacing that view with the lab filter card used to hide both.
        NativeSheet sheet=new NativeSheet(screen,"Транспорт сейчас",back);
        boolean[] types=mobility.types();
        if(!mobility.liveEnabled())java.util.Arrays.fill(types,false);
        sheet.section("Показывать на карте");
        String[] names={"Автобусы","Трамваи","Троллейбусы"};
        for(int i=0;i<names.length;i++){
            int index=i;
            sheet.item(names[i],"",types[i],null,value->{
                types[index]=value;
                if(!presets.selectTypes(types)){
                    sheet.dismiss();
                    liveOptions(back);
                    return;
                }
                layerSettingsChanged();
            });
        }
        if(!mobility.numbers().isEmpty())
            sheet.note("При выборе видов транспорта будут видны все их маршруты, включая те, что вне набора.");
        sheet.note("Позиции могут запаздывать. Не все машины передают данные.");
        sheet.section("Маршруты и уведомления");
        sheet.item("Наборы маршрутов","",()->presets.menu(()->{
            layerSettingsChanged();
            liveOptions(back);
        }));
        sheet.item("Слежение","",this::watches);
        sheet.show();
    }

    private void layerSettingsChanged() {
        updateLayers();
        transportPanel.layersChanged();
    }

    private void settings(){ settings(false); }
    private void settings(boolean reverse){
        NativeSheet sheet=new NativeSheet(screen,"Настройки",()->layers(true),reverse);
        sheet.group(new String[]{"Офлайн-карты","Расширения","Дальность показа"},
            new String[]{"DOWNLOAD","LAYERS","RULER"},this::offlinePage,this::extensions,this::distances);
        sheet.section("Вид карты");
        sheet.segment(new String[]{"2D","3D"},map.getCameraPosition().tilt>.1?1:0,
            i->screen.setTilt(i==1));
        sheet.section("Оформление");
        int choice=prefs.getInt("appearance",prefs.contains("dark")?(prefs.getBoolean("dark",false)?2:1):0);
        sheet.segment(new String[]{"Системная","Светлая","Тёмная"},choice,i->{
            boolean wasDark=screen.night();
            screen.appearance(i);
            if (screen.night()!=wasDark) {
                transportPanel.layersChanged();
                sheet.dismiss();
                settings(false);
            }
        });
        sheet.setting("Режим экономии",prefs.getBoolean("economy",false),on->{
            prefs.edit().putBoolean("economy",on).apply(); frameLimit();
        });
        sheet.version(this::interfacePage);
        sheet.show();
    }
    private void offlinePage(){offline.menu(()->settings(true));}
    private void interfacePage(){
        NativeSheet sheet=new NativeSheet(screen,"Интерфейс и карта",()->settings(true));
        if (BuildConfig.SLOI_SLINT) {
            boolean slint=prefs.getBoolean("slint",true);
            sheet.setting("Интерфейс Slint",slint,on->{
                prefs.edit().putBoolean("slint",on).apply();
                screen.controls().configureDock();
                screen.controls().invalidate();
                sheet.dismiss();
                interfacePage();
            });
            if (slint && !screen.controls().useDock())
                sheet.note("Временно используется интерфейс Android. Так бывает при включённом TalkBack или крупном шрифте.");
        }
        sheet.group(new String[]{"Классическая карта","Проверить плавность карты"},
            new String[]{"MAP","CLOCK"},screen::classic,screen::toggleBenchmark);
        sheet.note("Слои "+BuildConfig.VERSION_NAME+" · MapLibre Native Vulkan");
        sheet.show();
    }
    private void extensions(){ extensions(false); }
    private void extensions(boolean reverse){
        NativeSheet sheet=new NativeSheet(screen,"Расширения",()->settings(true),reverse);
        extensionPage=sheet;
        sheet.onDismiss(() -> { if (extensionPage==sheet) extensionPage=null; });
        sheet.section("Установлены");
        List<String> titles=new java.util.ArrayList<>(),marks=new java.util.ArrayList<>();
        List<Runnable> actions=new java.util.ArrayList<>();
        java.util.Collections.addAll(titles,"Маршруты Петербурга","Транспорт сейчас","Метро Петербурга","Тени");
        java.util.Collections.addAll(marks,"ROUTE","CITYBUS","METRO","SHADOW");
        actions.add(()->places.transportSearch(()->extensions(true)));
        actions.add(()->liveOptions(()->extensions(true)));
        actions.add(()->metro.menu(()->extensions(true),this::layerSettingsChanged));
        actions.add(()->shadowOptions(()->extensions(true),false));
        if (outdoor.windAvailable()) { titles.add("Ветер");marks.add("WIND");actions.add(()->outdoor.wind(()->extensions(true))); }
        if (outdoor.skateAvailable()) { titles.add("Покрытие для скейта");marks.add("SKATE");actions.add(()->outdoor.skate(()->extensions(true))); }
        sheet.group(titles.toArray(new String[0]),marks.toArray(new String[0]),actions.toArray(new Runnable[0]));
        imports.appendInstalled(sheet,()->extensions(true));
        if (!imports.waterInstalled() || !outdoor.windAvailable() || !outdoor.skateAvailable())
            sheet.section("Доступно");
        if (!outdoor.windAvailable()) sheet.tintedItem("Ветер","Скачать APK 1.1 с GitHub","WIND",0,
            ()->extensionDownload("sloi-wind-1.1.apk"));
        if (!outdoor.skateAvailable()) sheet.tintedItem("Покрытие для скейта","Скачать APK 1.2 с GitHub","SKATE",0,
            ()->extensionDownload("sloi-skate-1.2.apk"));
        if (!imports.waterInstalled()) {
            sheet.install("Питьевая вода · Петербург","179 точек из OpenStreetMap",()->imports.importCatalog(()->extensions(true)));
        }
        sheet.show();
    }

    private void extensionDownload(String apk) {
        try {
            Uri uri=Uri.parse("https://github.com/Qweasd123tg/osm-app/releases/download/v0.7.38/" + apk);
            screen.startActivity(new Intent(Intent.ACTION_VIEW,uri));
        } catch (android.content.ActivityNotFoundException | SecurityException failure) {
            Toast.makeText(screen,"Не удалось открыть ссылку GitHub",Toast.LENGTH_SHORT).show();
            extensions(true);
        }
    }

    private void shadowOptions(Runnable back,boolean reverse) {
        shadows.menu(back,this::updateLayers,label(ranges.optInt("shadows")),
            ()->distance("shadows","Тени",()->shadowOptions(back,true)),reverse);
    }
    private void buildingsVisible(boolean on) {
        prefs.edit().putBoolean("buildings",on).apply();
        readDistances(); applyBuildings(); updateLayers();
    }
    private void buildingOptions(){ buildingOptions(false); }
    private void buildingOptions(boolean reverse){
        NativeSheet sheet=new NativeSheet(screen,"Здания",()->layers(true),reverse);
        sheet.setting("Показывать на карте",buildingLimit>0,this::buildingsVisible);
        sheet.valueLink("Скрывать объём при отдалении",label(ranges.optInt("buildings")),true,true,
            ()->distance("buildings","3D-здания",()->buildingOptions(true)));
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
    private void distances() { distances(false); }
    private void distances(boolean reverse) {
        NativeSheet sheet=new NativeSheet(screen,"Дальность показа",()->settings(true),reverse);
        sheet.section("Скрывать при отдалении");
        List<String[]> available=new java.util.ArrayList<>();
        for (String[] row:OVERLAYS) {
            if ("wind".equals(row[0]) && !outdoor.windAvailable()) continue;
            if ("skate".equals(row[0]) && !outdoor.skateAvailable()) continue;
            available.add(row);
        }
        for (int i=0;i<available.size();i++) {
            String[] row=available.get(i);
            sheet.valueLink(row[1],label(ranges.optInt(row[0])),i==0,i==available.size()-1,
                ()->distance(row[0],row[1],()->distances(true)));
        }
        sheet.note("Слой виден, пока расстояние на шкале карты не превышает выбранное.");
        sheet.show();
    }
    private void distance(String key,String title,Runnable back) {
        // A single layer's choices are a separate page. It always returns to
        // the opener, including Android Back without any selection.
        NativeSheet sheet=new NativeSheet(screen,title,back,false,null);
        int cap=switch(key) { case "wind"->2000; case "buildings"->250; case "shadows"->500; default->0; };
        List<Integer> allowed=new java.util.ArrayList<>();
        for (int meters:LIMITS) {
            if (cap>0 && (meters>cap || meters<0)) continue;
            allowed.add(meters);
        }
        String[] values=allowed.stream().map(NativeFeatures::label).toArray(String[]::new);
        int current=ranges.optInt(key);
        int selected=allowed.indexOf(current);
        sheet.startScrollDp(Math.max(0,selected*59-screen.getResources().getConfiguration().screenHeightDp/3));
        sheet.choices(values,selected,index->{
            int meters=allowed.get(index);
            if(meters!=current) updateDistance(key,meters);
            back.run();
        });
        sheet.show();
    }
    private void updateDistance(String key,int meters) {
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
        readDistances(); screen.updateBuildings(); updateLayers();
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
    @Override public void markersChanged() {
        if (!closed && style!=null) updateLayers();
    }
    private boolean bookmarksVisible() {
        // Keep the legacy bit as a fallback only when migration could not be saved.
        return prefs.getBoolean("show-places",true)&&places.mapEnabled();
    }
    private void updateLayers() {
        screen.controls().skateAction(outdoor.skateEnabled(),outdoor.skateEditing());
        boolean saved=bookmarksVisible();
        screen.controls().updateCount((mobility.liveEnabled()?1:0)+(mobility.lineSelected()?1:0)+(shadows.enabled()?1:0)
            +(metro.enabled()?1:0)+(outdoor.windEnabled()?1:0)+(outdoor.skateEnabled()?1:0)
            +(saved&&places.hasMarkers()?1:0)+imports.count());
        if (style==null || testing) return;
        CameraPosition camera=map.getCameraPosition();
        if (camera.target==null) return;
        double scale=NativeMetroLayer.scale(camera.target.getLatitude(),camera.zoom);
        vehiclesInRange(inRange("spb-live",scale));
        for (String id:NativePlaces.LAYERS) show(id,saved && inRange("bookmarks",scale));
        boolean path=overview || inRange(mobility.lineSelected()?"spb-bus":"journey",scale);
        for (String id:LabPath.LAYERS) show(id,path);
    }
    private void vehiclesInRange(boolean visible) {
        mobility.vehiclesInRange(visible);
        for (String id:LabVehicles.LAYERS) show(id,visible);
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
