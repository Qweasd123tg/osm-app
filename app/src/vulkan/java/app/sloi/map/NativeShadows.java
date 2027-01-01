package app.sloi.map;

import android.app.Activity;
import android.app.Dialog;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.SharedPreferences;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.layers.FillLayer;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.layers.PropertyValue;
import org.maplibre.android.style.layers.Layer;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.Geometry;
import org.maplibre.geojson.Polygon;
import org.maplibre.geojson.MultiPolygon;
import org.maplibre.geojson.Point;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.function.Consumer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.maplibre.android.style.layers.PropertyFactory.*;
import static org.maplibre.android.style.expressions.Expression.*;
import static app.sloi.map.NativePlacesStore.object;
import static app.sloi.map.NativePlacesStore.clip;

/** Sun direction uses the same solar model as the on-device shadow engine. */
final class NativeShadows {
    static final String SHADOW = "native-ground-shadows";
    static final String SUN = "native-sun";
    static final String BUILDING = "native-selected-building";
    private static final String EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}";
    private static final long LIVE_REFRESH = 5 * 60_000L;
    private final Activity activity;
    private final MapLibreMap map;
    private final NativeOffline offline;
    private final SharedPreferences preferences;
    private final NativeModuleState modules;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),
        runnable -> new Thread(runnable,"sloi-native-shadows"),new ThreadPoolExecutor.DiscardOldestPolicy());
    private final File generated;
    private volatile OnDeviceSceneEngine engine;
    private Style style;
    private GeoJsonSource shadowSource, sunSource, selectionSource;
    private FillLayer shadows;
    private boolean enabled, sun, automatic, paused, dark, moving;
    private volatile boolean closed;
    private float opacity;
    private LocalDate manualDate;
    private int manualMinutes;
    private int distanceLimit;
    private volatile int generation;
    private long buildingsRevision;
    private Future<?> job;
    private Request pending, applied, failed;
    private String status = "";
    private NativeSheet menu;
    private Dialog picker;
    private Consumer<String> summary, dateValue, timeValue, statusValue;
    private Consumer<Boolean> liveValue;
    private final Runnable refresh = this::update;

    NativeShadows(Activity activity, MapLibreMap map, NativeOffline offline) {
        this.activity = activity;
        this.map = map;
        this.offline = offline;
        preferences = activity.getSharedPreferences("native-shadows",Activity.MODE_PRIVATE);
        enabled = preferences.getBoolean("enabled",false);
        sun = preferences.getBoolean("sun",false);
        distanceLimit=preferences.getInt("distance",0);
        if(distanceLimit< -1||distanceLimit>100000)distanceLimit=0;
        opacity = Math.max(.08f,Math.min(.75f,preferences.getFloat("opacity",.27f)));
        modules=new NativeModuleState(activity);
        NativeModuleState.Entry saved=modules.read("shadows");
        if(saved!=null){
            if(!saved.enabled()){enabled=false;sun=false;}
            else if(!enabled&&!sun)enabled=true;
        }else if(preferences.contains("enabled")||preferences.contains("sun"))
            modules.migrate("shadows",enabled(),null);
        automatic = preferences.getBoolean("automatic",true);
        manualMinutes = Math.max(0,Math.min(1439,preferences.getInt("minutes",720)));
        try { manualDate = LocalDate.parse(preferences.getString("date",LocalDate.now().toString())); }
        catch(RuntimeException invalid){manualDate=LocalDate.now();}
        generated = new File(activity.getFilesDir(),"native-shadow-scenes");
    }
    boolean enabled(){return enabled||sun;}
    void enable(boolean on){
        if(on==enabled())return;
        enabled=on;sun=on;apply();
    }
    void distance(int meters){
        if(meters< -1||meters>100000||meters==distanceLimit)return;
        distanceLimit=meters;apply();
    }
    static boolean withinDistance(int limit,double latitude,double zoom){
        return limit<0||limit==0||Math.cos(Math.toRadians(latitude))*40075016.68557849/(512*Math.pow(2,zoom))*100<=limit;
    }
    void attach(Style next, boolean dark) {
        if(closed)return;
        this.dark=dark;
        style=next;
        shadowSource=new GeoJsonSource(SHADOW,EMPTY);
        sunSource=new GeoJsonSource(SUN,EMPTY);
        selectionSource=new GeoJsonSource(BUILDING,EMPTY);
        style.addSource(shadowSource);
        style.addSource(sunSource);
        style.addSource(selectionSource);
        shadows=new FillLayer(SHADOW,SHADOW).withProperties(fillColor(dark?"#080d15":"#17231f"),fillOpacity(opacity));
        String above=style.getLayer("basemap-volumes")!=null?"basemap-volumes":
            style.getLayer("base-light:building")!=null?"base-light:building":
            style.getLayer("base-dark:building")!=null?"base-dark:building":null;
        if(above!=null)style.addLayerBelow(shadows,above);else style.addLayer(shadows);
        style.addLayer(new LineLayer(SUN+"-line",SUN).withFilter(eq(get("kind"),"line")).withProperties(
            lineColor("#ed9c13"),lineWidth(3f),lineDasharray(new Float[]{2f,1f}),lineCap("round")));
        style.addLayer(new CircleLayer(SUN+"-head",SUN).withFilter(eq(get("kind"),"head")).withProperties(
            circleColor("#ffba2c"),circleStrokeColor("#fff4cc"),circleStrokeWidth(2f),circleRadius(7f)));
        style.addLayer(new LineLayer(BUILDING,BUILDING).withProperties(lineColor(dark?"#aec8ff":"#315db7"),
            lineWidth(3f),lineOpacity(.9f)));
        applied=null;
        idle();
    }
    void detach(){
        cancel();
        main.removeCallbacks(refresh);
        shadowSource=sunSource=selectionSource=null;
        shadows=null;
        style=null;
        applied=null;
        failed=null;
        closeMenu();
    }
    void pause(){paused=true;cancel();main.removeCallbacks(refresh);closeMenu();}
    void resume(){paused=false;idle();}
    void close(){
        closed=true;detach();
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        if(engine!=null)engine.close();
    }
    void cameraMoving(){
        moving=true;
        main.removeCallbacks(refresh);
        if (pending != null) cancel();
    }
    void idle(){
        moving=false;
        main.removeCallbacks(refresh);
        if(!closed&&!paused&&style!=null&&(enabled||sun))main.postDelayed(refresh,650);
    }
    /** The offline building source can change without a camera or time change. */
    void buildingDataChanged(){
        if(closed||(!enabled&&pending==null&&applied==null&&failed==null))return;
        buildingsRevision++;
        cancel();
        clearShadows();
        failed=null;
        setStatus("");
        // Keep the ordinary camera debounce and leave paused layers dormant.
        if(enabled&&!paused&&!moving&&style!=null)idle();
    }
    private void cancel(){
        generation++;
        if(pending!=null)setStatus("");
        pending=null;
        if(job!=null){job.cancel(true);job=null;}
        OnDeviceSceneEngine current=engine;
        if(current!=null)current.cancelActiveRequests();
    }
    record Moment(LocalDate date,int minute,int offset) {}
    private Moment moment(double lon,double lat) {
        // Petersburg's clock is used for the city's data; elsewhere use the device zone.
        ZoneId zone=lon>=28.5&&lon<=32.5&&lat>=58.5&&lat<=61.5?ZoneId.of("Europe/Moscow"):ZoneId.systemDefault();
        ZonedDateTime when=automatic?ZonedDateTime.now(zone):manualDate.atTime(manualMinutes/60,manualMinutes%60).atZone(zone);
        int minute=when.getHour()*60+when.getMinute();
        if(automatic)minute-=minute%5;
        return new Moment(when.toLocalDate(),minute,when.getOffset().getTotalSeconds()/60);
    }
    record Request(OnDeviceSceneEngine.Bbox bounds,Moment time,long buildingsRevision){
        boolean contains(OnDeviceSceneEngine.Bbox viewport,Moment selected,long revision){return buildingsRevision==revision&&time.equals(selected)&&
            OnDeviceSceneEngine.bboxCovers(bounds,viewport);}
    }
    static OnDeviceSceneEngine.Bbox padded(OnDeviceSceneEngine.Bbox view){
        double dx=(view.east-view.west)*.2,dy=(view.north-view.south)*.2;
        return new OnDeviceSceneEngine.Bbox(Math.max(-85,view.south-dy),Math.max(-180,view.west-dx),
            Math.min(85,view.north+dy),Math.min(180,view.east+dx));
    }
    static OnDeviceSceneEngine.SceneRequest request(Request area){
        Moment moment=area.time();
        return new OnDeviceSceneEngine.SceneRequest(java.util.UUID.randomUUID().toString(),area.bounds(),
            moment.date().toString(),moment.offset(),moment.minute(),"Видимая область");
    }
    private OnDeviceSceneEngine.Bbox bounds(){
        LatLngBounds region=map.getProjection().getVisibleRegion().latLngBounds;
        double west=region.getLonWest(),east=region.getLonEast(),south=region.getLatSouth(),north=region.getLatNorth();
        if(west < -180 || east > 180 || west>=east || south>=north || south< -85 || north>85)return null;
        return new OnDeviceSceneEngine.Bbox(south,west,north,east);
    }
    private void update(){
        if(closed||paused||style==null||map.getStyle()!=style||moving&&(enabled||sun))return;
        main.removeCallbacks(refresh);
        LatLng center=map.getCameraPosition().target;
        if(center==null)return;
        Moment time=moment(center.getLongitude(),center.getLatitude());
        double[] angle=OnDeviceSceneEngine.sunPosition(time.date().atStartOfDay()
            .atOffset(ZoneOffset.ofTotalSeconds(time.offset()*60)).plusMinutes(time.minute()),
            center.getLatitude(),center.getLongitude());
        updateLabels(time,angle);
        if(!withinDistance(distanceLimit,center.getLatitude(),map.getCameraPosition().zoom)){
            cancel();clearShadows();sunSource.setGeoJson(EMPTY);setStatus("Приблизьте карту для расчёта теней");return;
        }
        updateSun(center,angle);
        if(automatic&&(enabled||sun))main.postDelayed(refresh,LIVE_REFRESH);
        if(!enabled){cancel();clearShadows();setStatus("");return;}
        if(angle[0]<=.5){cancel();clearShadows();setStatus("Солнце ниже горизонта");return;}
        OnDeviceSceneEngine.Bbox viewport=bounds();
        if(viewport==null||(distanceLimit==0&&map.getCameraPosition().zoom<14)){cancel();clearShadows();setStatus("Приблизьте карту для расчёта теней");return;}
        if(pending!=null&&pending.contains(viewport,time,buildingsRevision)||applied!=null&&applied.contains(viewport,time,buildingsRevision))return;
        if(failed!=null&&failed.contains(viewport,time,buildingsRevision))return;
        Request request=new Request(padded(viewport),time,buildingsRevision);
        try { request(request).validate(); }
        catch(IllegalArgumentException tooLarge){
            request=new Request(viewport,time,buildingsRevision);
            try {request(request).validate();}
            catch(IllegalArgumentException invalid){cancel();clearShadows();setStatus("Приблизьте карту для расчёта теней");return;}
        }
        cancel();
        // Keep a previous result only where it describes the same moment.
        if(applied==null||!applied.contains(viewport,time,buildingsRevision))clearShadows();
        pending=request;
        final Request requested=request;
        int version=generation;
        setStatus("Рассчитываю тени…");
        job=worker.submit(() -> {
            OnDeviceSceneEngine active=null;
            try{
                active=engine(version);
                OnDeviceSceneEngine.SceneBuildResult result=active.buildScene(request(requested),null);
                checkActive(version);
                JSONObject bundle;
                try(FileInputStream stream=new FileInputStream(new File(generated,result.file))){
                    bundle=new JSONObject(OnDeviceSceneEngine.readUtf8Limited(stream,32*1024*1024));
                }
                JSONObject meta=bundle.getJSONObject("layers").getJSONObject("shadows").getJSONArray("frames").getJSONObject(result.initialFrameIndex);
                JSONObject geometry=meta.optJSONObject("geometry");
                String features=collection(geometry);
                checkActive(version);
                String message=bundle.optBoolean("limitedCoverage")?"Тени · неполное покрытие":"Тени · "+result.buildingCount+" зданий";
                main.post(() -> {
                    if(!current(version,requested))return;
                    job=null;
                    pending=null;failed=null;applied=requested;
                    shadowSource.setGeoJson(features);
                    setStatus(message);
                });
            }catch(OnDeviceSceneEngine.CancelledException cancelled){
                main.post(() -> {
                    if(!current(version,requested))return;
                    job=null;pending=null;
                    setStatus("");
                    idle();
                });
            }catch(Exception failure){
                main.post(() -> {
                    if(!current(version,requested))return;
                    job=null;
                    pending=null;failed=requested;
                    setStatus("Не удалось рассчитать тени. Приблизьте карту или повторите.");
                });
            }finally{
                // Native shadows use only the initial geometry in the bundle.
                // Release scene contexts even if a package change cancelled a build.
                if(active!=null)active.clearMemory();
            }
        });
    }
    private void checkActive(int version){
        if(closed||version!=generation)throw new OnDeviceSceneEngine.CancelledException();
        OnDeviceSceneEngine.checkInterrupted();
    }
    private OnDeviceSceneEngine engine(int version){
        checkActive(version);
        OnDeviceSceneEngine current=engine;
        if(current==null) {
            CityPackStore cities=offline==null?null:offline.cities();
            // Recovery may have been interrupted while waiting for the store.
            // Avoid retaining an engine without its city source after cancellation.
            checkActive(version);
            OnDeviceSceneEngine created=new OnDeviceSceneEngine(new File(activity.getFilesDir(),"scene-cache"),generated,
                new File(generated,"viewport"),cities,offline==null?null:offline.basemap());
            engine=created;
            if(closed){created.close();throw new OnDeviceSceneEngine.CancelledException();}
            current=created;
        }
        checkActive(version);
        return current;
    }
    private boolean current(int version,Request requested){
        return !closed&&!paused&&version==generation&&pending==requested&&
            requested.buildingsRevision()==buildingsRevision&&shadowSource!=null&&map.getStyle()==style;
    }
    private void clearShadows(){
        if(shadowSource!=null&&applied!=null&&map.getStyle()==style)shadowSource.setGeoJson(EMPTY);
        applied=null;
    }
    static String collection(JSONObject geometry){
        if(geometry==null)return EMPTY;
        Object type=geometry.opt("type");
        if(!"Polygon".equals(type)&&!"MultiPolygon".equals(type))return EMPTY;
        return object("type","FeatureCollection","features",new JSONArray(Collections.singletonList(
            object("type","Feature","geometry",geometry,"properties",new JSONObject())))).toString();
    }
    private static JSONArray coordinate(double lon,double lat){return new JSONArray(Arrays.asList(lon,lat));}
    static double[] destination(double lon,double lat,double azimuth){
        double distance=400d/6371000,angle=Math.toRadians(azimuth),phi=Math.toRadians(lat);
        double end=Math.asin(Math.sin(phi)*Math.cos(distance)+Math.cos(phi)*Math.sin(distance)*Math.cos(angle));
        double bearing=Math.toRadians(lon)+Math.atan2(Math.sin(angle)*Math.sin(distance)*Math.cos(phi),Math.cos(distance)-Math.sin(phi)*Math.sin(end));
        double east=((Math.toDegrees(bearing)+540)%360)-180;
        return new double[]{east,Math.toDegrees(end)};
    }
    private void updateSun(LatLng center,double[] angle){
        if(sunSource==null)return;
        if(!sun||angle[0]<=.5){sunSource.setGeoJson(EMPTY);return;}
        double[] endpoint=destination(center.getLongitude(),center.getLatitude(),angle[1]);
        JSONObject line=object("type","Feature","properties",object("kind","line"),"geometry",
            object("type","LineString","coordinates",new JSONArray(Arrays.asList(coordinate(center.getLongitude(),center.getLatitude()),coordinate(endpoint[0],endpoint[1])))));
        JSONObject head=object("type","Feature","properties",object("kind","head"),"geometry",
            object("type","Point","coordinates",coordinate(endpoint[0],endpoint[1])));
        sunSource.setGeoJson(object("type","FeatureCollection","features",new JSONArray(Arrays.asList(line,head))).toString());
    }
    private void persist(){
        preferences.edit().putBoolean("enabled",enabled).putBoolean("sun",sun).putBoolean("automatic",automatic)
            .putInt("distance",distanceLimit).putFloat("opacity",opacity).putString("date",manualDate.toString()).putInt("minutes",manualMinutes).apply();
        modules.save("shadows",enabled(),null);
    }
    private void apply(){
        persist();
        failed=null;
        main.removeCallbacks(refresh);
        update();
    }
    private void setStatus(String value) {
        status=value;
        if(menu!=null&&menu.isShowing()&&statusValue!=null)statusValue.accept(value);
    }
    private static String dayText(Moment time) {
        return time.date().format(DateTimeFormatter.ofPattern("dd.MM.yyyy"));
    }
    private static String clockText(Moment time) {
        return String.format(Locale.ROOT,"%02d:%02d",time.minute()/60,time.minute()%60);
    }
    private static String angleText(double[] angle) {
        return angle[0]<=.5?"Солнце ниже горизонта":String.format(Locale.forLanguageTag("ru-RU"),
            "Высота солнца %.0f° · азимут %.0f°",angle[0],angle[1]);
    }
    private void updateLabels(Moment time,double[] angle) {
        if(menu==null||!menu.isShowing()||summary==null)return;
        dateValue.accept(dayText(time));
        timeValue.accept(clockText(time));
        summary.accept(angleText(angle));
    }
    private Moment currentMoment() {
        LatLng p=map.getCameraPosition().target;
        return moment(p==null?30.3:p.getLongitude(),p==null?59.93:p.getLatitude());
    }
    private String currentSummary(Moment time) {
        LatLng p=map.getCameraPosition().target;
        if(p==null)return "";
        return angleText(OnDeviceSceneEngine.sunPosition(time.date().atStartOfDay()
            .atOffset(ZoneOffset.ofTotalSeconds(time.offset()*60)).plusMinutes(time.minute()),
            p.getLatitude(),p.getLongitude()));
    }
    private boolean editable(NativeSheet owner) {
        return !closed&&!paused&&menu==owner&&owner.isShowing();
    }
    private void showDatePicker(NativeSheet owner,Runnable changed) {
        if(!editable(owner)||picker!=null)return;
        Moment now=currentMoment();
        DatePickerDialog selected=new DatePickerDialog(activity,(dialog,y,m,d)->{
            if(!editable(owner))return;
            manualDate=LocalDate.of(y,m+1,d);
            manualMinutes=now.minute();
            automatic=false;liveValue.accept(false);
            apply();changed.run();
        },now.date().getYear(),now.date().getMonthValue()-1,now.date().getDayOfMonth());
        openPicker(selected);
    }
    private void showTimePicker(NativeSheet owner,Runnable changed) {
        if(!editable(owner)||picker!=null)return;
        Moment now=currentMoment();
        TimePickerDialog selected=new TimePickerDialog(activity,(dialog,h,m)->{
            if(!editable(owner))return;
            manualDate=now.date();manualMinutes=h*60+m;
            automatic=false;liveValue.accept(false);
            apply();changed.run();
        },now.minute()/60,now.minute()%60,true);
        openPicker(selected);
    }
    private void openPicker(Dialog selected) {
        picker=selected;
        selected.setOnDismissListener(d->{if(picker==selected)picker=null;});
        selected.show();
    }
    private void clearMenuFields() {
        if(picker!=null){picker.dismiss();picker=null;}
        summary=dateValue=timeValue=statusValue=null;
        liveValue=null;
    }
    private void closeMenu() {
        NativeSheet previous=menu;
        menu=null;
        clearMenuFields();
        if(previous!=null)previous.dismiss();
    }
    void menu(Runnable back,Runnable changed,String distance,Runnable distancePicker,boolean reverse) {
        if(closed||paused||activity.isFinishing()||activity.isDestroyed()||
                !(activity instanceof NativeMapActivity screen)) return;
        closeMenu();
        NativeSheet sheet=new NativeSheet(screen,"Солнце и тени",back,reverse);
        menu=sheet;
        sheet.onDismiss(()->{if(menu==sheet){menu=null;clearMenuFields();}});
        sheet.setting("Тени от зданий",enabled,next->{enabled=next;apply();changed.run();});
        sheet.setting("Направление на солнце",sun,next->{sun=next;apply();changed.run();});
        sheet.valueLink("Скрывать при отдалении",distance,true,true,distancePicker);
        sheet.section("Время");
        liveValue=sheet.setting("Сейчас",automatic,next->{automatic=next;apply();});
        Moment now=currentMoment();
        dateValue=sheet.valueControl("Дата",dayText(now),true,false,()->showDatePicker(sheet,changed));
        timeValue=sheet.valueControl("Время",clockText(now),false,true,()->showTimePicker(sheet,changed));
        summary=sheet.note(currentSummary(now));
        sheet.range("Прозрачность",8,75,Math.round(opacity*100),percent->{
            opacity=percent/100f;
            if(shadows!=null)shadows.setProperties(fillOpacity(opacity));
            // The opacity does not change any module or geometry settings.
            preferences.edit().putFloat("opacity",opacity).apply();
        });
        statusValue=sheet.note(status);
        sheet.action("Обновить расчёт","REFRESH",()->{cancel();clearShadows();failed=null;apply();});
        sheet.show();
        update();
    }
    boolean tap(LatLng point){
        if(closed||style==null||map.getCameraPosition().zoom<15.5)return false;
        List<String> layerIds=new ArrayList<>();
        for(Layer layer:style.getLayers()){
            String id=layer.getId();
            if(id.equals("basemap-volumes")||id.equals("base-light:building")||id.equals("base-dark:building")||
                id.startsWith("native-city-building")||id.startsWith("viewport-buildings-"))layerIds.add(id);
        }
        if(layerIds.isEmpty())return false;
        PointF screen=map.getProjection().toScreenLocation(point);
        List<Feature> list=map.queryRenderedFeatures(screen,layerIds.toArray(new String[0]));
        for(Feature building:list){
            Geometry geometry=building.geometry();
            if(!(geometry instanceof Polygon)&&!(geometry instanceof MultiPolygon))continue;
            String number=value(building,"house_number");
            if(number.isEmpty())number=value(building,"housenumber");
            if(number.isEmpty())number=containedNumber(geometry);
            String name=value(building,"name"),street=value(building,"street");
            String address=street.isEmpty()||number.isEmpty()?"":street+", "+number;
            String title=!name.isEmpty()?name:!address.isEmpty()?address:!number.isEmpty()?"Дом "+number:"Здание";
            List<String> details=new ArrayList<>();
            if(!address.isEmpty()&&!address.equals(title))details.add(address);
            if(!number.isEmpty()&&address.isEmpty()&&!name.isEmpty())details.add("Номер дома · "+number);
            String levels=value(building,"levels");
            if(!levels.isEmpty())details.add("Этажей · "+levels);
            double exact=numeric(building,"building_height"),estimate=numeric(building,"render_height");
            if(exact<=0&&"height".equals(value(building,"height_source")))exact=numeric(building,"height");
            if(estimate<=0)estimate=numeric(building,"height");
            if(exact>0)details.add("Высота · "+Math.round(exact)+" м");
            else if(estimate>0)details.add("Высота · ≈ "+Math.round(estimate)+" м");
            String buildingUse=value(building,"building_use");
            if(buildingUse.isEmpty())buildingUse=value(building,"building_type");
            String use=switch(buildingUse){
                case "apartments","house","residential","detached"->"Жилой дом";
                case "office","commercial","retail"->"Коммерческое здание";
                case "school"->"Школа";case "kindergarten"->"Детский сад";case "hospital"->"Больница";
                case "church","cathedral"->"Храм";case "garage","garages"->"Гараж";default->"";
            };
            if(!use.isEmpty()&&!title.equals(use))details.add(use);
            if(details.isEmpty())details.add("В источнике нет сведений о высоте и адресе");
            if(selectionSource!=null)selectionSource.setGeoJson(building);
            SlintAlert popup=new SlintAlert.Builder(activity, dark)
                .setTitle(title).setMessage(String.join("\n",details)).setPositiveButton("Закрыть",null).create();
            popup.setOnDismissListener(v->{if(selectionSource!=null)selectionSource.setGeoJson(EMPTY);});
            popup.show();
            return true;
        }
        return false;
    }
    private static String value(Feature feature,String property){
        if(!feature.hasProperty(property)||feature.getProperty(property).isJsonNull()||
            !feature.getProperty(property).isJsonPrimitive())return "";
        return clip(feature.getProperty(property).getAsString(),160);
    }
    private static double numeric(Feature feature,String name){
        try{return Double.parseDouble(value(feature,name).replace(',','.'));}
        catch(RuntimeException invalid){return 0;}
    }
    private String containedNumber(Geometry building){
        List<String> ids=new ArrayList<>();
        for(String layer:new String[]{"base-light:housenumber","base-dark:housenumber","native-city-building-numbers"})
            if(style.getLayer(layer)!=null)ids.add(layer);
        if(ids.isEmpty())return "";
        Set<String> numbers=new HashSet<>();
        RectF region=new RectF(0,0,activity.getResources().getDisplayMetrics().widthPixels,
            activity.getResources().getDisplayMetrics().heightPixels);
        for(Feature feature:map.queryRenderedFeatures(region,ids.toArray(new String[0]))){
            if(!(feature.geometry() instanceof Point))continue;
            Point location=(Point)feature.geometry();
            if(contains(building,location)){
                String number=value(feature,"housenumber");
                if(number.isEmpty())number=value(feature,"house_number");
                if(!number.isEmpty())numbers.add(number);
                if(numbers.size()>1)return "";
            }
        }
        return numbers.size()==1?numbers.iterator().next():"";
    }
    static boolean contains(Geometry geometry,Point point){
        List<List<List<Point>>> polygons=geometry instanceof MultiPolygon?((MultiPolygon)geometry).coordinates():
            geometry instanceof Polygon?Collections.singletonList(((Polygon)geometry).coordinates()):Collections.emptyList();
        for(List<List<Point>> rings:polygons){
            if(rings.isEmpty()||!ring(rings.get(0),point))continue;
            boolean inside=true;
            for(int i=1;i<rings.size();i++)if(ring(rings.get(i),point)){inside=false;break;}
            if(inside)return true;
        }
        return false;
    }
    private static boolean ring(List<Point> points,Point target){
        boolean inside=false;
        for(int i=0,j=points.size()-1;i<points.size();j=i++){
            Point a=points.get(i),b=points.get(j);
            if((a.latitude()>target.latitude())!=(b.latitude()>target.latitude()) &&
                target.longitude()<(b.longitude()-a.longitude())*(target.latitude()-a.latitude())/(b.latitude()-a.latitude())+a.longitude())inside=!inside;
        }
        return inside;
    }
}
