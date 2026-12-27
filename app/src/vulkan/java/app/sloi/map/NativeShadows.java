package app.sloi.map;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.SharedPreferences;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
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
    private boolean enabled, sun, automatic, paused, dark;
    private volatile boolean closed;
    private float opacity;
    private LocalDate manualDate;
    private int manualMinutes;
    private int distanceLimit;
    private int generation;
    private Future<?> job;
    private Request pending, applied, failed;
    private String status = "";
    private AlertDialog menu;
    private TextView summary, timeLabel, statusLabel;
    private Button dateButton, timeButton;
    private SeekBar alpha;
    private final Runnable refresh = this::update;
    private final float density;

    NativeShadows(Activity activity, MapLibreMap map, NativeOffline offline) {
        this.activity = activity;
        this.map = map;
        this.offline = offline;
        preferences = activity.getSharedPreferences("native-shadows",Activity.MODE_PRIVATE);
        density = activity.getResources().getDisplayMetrics().density;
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
        if(menu!=null){menu.dismiss();menu=null;}
    }
    void pause(){paused=true;cancel();main.removeCallbacks(refresh);if(menu!=null){menu.dismiss();menu=null;}}
    void resume(){paused=false;idle();}
    void close(){
        closed=true;detach();
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        if(engine!=null)engine.close();
    }
    void idle(){
        main.removeCallbacks(refresh);
        if(!closed&&!paused&&style!=null&&(enabled||sun))main.postDelayed(refresh,650);
    }
    private void cancel(){
        generation++;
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
    record Request(OnDeviceSceneEngine.Bbox bounds,Moment time){
        boolean contains(OnDeviceSceneEngine.Bbox viewport,Moment selected){return time.equals(selected)&&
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
        if(closed||paused||style==null||map.getStyle()!=style)return;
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
        if(pending!=null&&pending.contains(viewport,time)||applied!=null&&applied.contains(viewport,time))return;
        if(failed!=null&&failed.contains(viewport,time))return;
        Request request=new Request(padded(viewport),time);
        try { request(request).validate(); }
        catch(IllegalArgumentException tooLarge){
            request=new Request(viewport,time);
            try {request(request).validate();}
            catch(IllegalArgumentException invalid){cancel();clearShadows();setStatus("Приблизьте карту для расчёта теней");return;}
        }
        cancel();
        // Keep a previous result only where it describes the same moment.
        if(applied==null||!applied.time().equals(time)||!applied.contains(viewport,time))clearShadows();
        pending=request;
        final Request requested=request;
        int version=generation;
        setStatus("Рассчитываю тени…");
        job=worker.submit(() -> {
            try{
                OnDeviceSceneEngine active=engine();
                OnDeviceSceneEngine.SceneBuildResult result=active.buildScene(request(requested),null);
                if(Thread.currentThread().isInterrupted())return;
                JSONObject bundle;
                try(FileInputStream stream=new FileInputStream(new File(generated,result.file))){
                    bundle=new JSONObject(OnDeviceSceneEngine.readUtf8Limited(stream,32*1024*1024));
                }
                JSONObject meta=bundle.getJSONObject("layers").getJSONObject("shadows").getJSONArray("frames").getJSONObject(result.initialFrameIndex);
                JSONObject geometry=meta.optJSONObject("geometry");
                String features=collection(geometry);
                active.acceptScene(result.sceneId);
                String message=bundle.optBoolean("limitedCoverage")?"Тени · неполное покрытие":"Тени · "+result.buildingCount+" зданий";
                main.post(() -> {
                    if(!current(version))return;
                    pending=null;failed=null;applied=requested;
                    shadowSource.setGeoJson(features);
                    setStatus(message);
                });
            }catch(Exception failure){
                main.post(() -> {
                    if(!current(version))return;
                    pending=null;failed=requested;
                    setStatus("Не удалось рассчитать тени. Приблизьте карту или повторите.");
                });
            }
        });
    }
    private OnDeviceSceneEngine engine(){
        if(closed)throw new IllegalStateException("Экран закрыт");
        if(engine==null) {
            OnDeviceSceneEngine created=new OnDeviceSceneEngine(new File(activity.getFilesDir(),"scene-cache"),generated,
                new File(generated,"viewport"),offline==null?null:offline.cities(),offline==null?null:offline.basemap());
            engine=created;
            if(closed){created.close();throw new IllegalStateException("Экран закрыт");}
        }
        return engine;
    }
    private boolean current(int version){return !closed&&!paused&&version==generation&&shadowSource!=null&&map.getStyle()==style;}
    private void clearShadows(){
        if(shadowSource!=null&&applied!=null)shadowSource.setGeoJson(EMPTY);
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
    private void setStatus(String value){status=value;if(statusLabel!=null)statusLabel.setText(value);}
    private void updateLabels(Moment time,double[] angle){
        if(summary==null)return;
        String timeText=String.format(Locale.ROOT,"%02d:%02d",time.minute()/60,time.minute()%60);
        timeLabel.setText(automatic?"Текущее время": "Выбранное время");
        timeButton.setText(timeText);
        dateButton.setText(time.date().toString());
        summary.setText(angle[0]<=.5?"Солнце ниже горизонта":String.format(Locale.forLanguageTag("ru-RU"),
            "Высота солнца %.0f° · азимут %.0f°",angle[0],angle[1]));
    }
    void menu(){
        if(closed)return;
        if(menu!=null)menu.dismiss();
        LinearLayout content=new LinearLayout(activity);content.setOrientation(LinearLayout.VERTICAL);
        int edge=Math.round(density*22);content.setPadding(edge,Math.round(density*8),edge,edge);
        Switch cast=new Switch(activity);cast.setText("Тени от зданий");cast.setChecked(enabled);content.addView(cast);
        Switch arrow=new Switch(activity);arrow.setText("Направление на солнце");arrow.setChecked(sun);content.addView(arrow);
        Switch live=new Switch(activity);live.setText("Сейчас");live.setChecked(automatic);content.addView(live);
        timeLabel=new TextView(activity);content.addView(timeLabel);
        dateButton=new Button(activity);content.addView(dateButton);
        timeButton=new Button(activity);content.addView(timeButton);
        summary=new TextView(activity);summary.setPadding(0,edge/2,0,edge/2);content.addView(summary);
        TextView opacityLabel=new TextView(activity);content.addView(opacityLabel);
        alpha=new SeekBar(activity);alpha.setMax(67);alpha.setProgress(Math.round(opacity*100)-8);content.addView(alpha);
        opacityLabel.setText("Прозрачность · "+Math.round(opacity*100)+"%");
        statusLabel=new TextView(activity);statusLabel.setPadding(0,edge/2,0,edge/2);statusLabel.setText(status);content.addView(statusLabel);
        Button retry=new Button(activity);retry.setText("Обновить расчёт");content.addView(retry);
        dateButton.setOnClickListener(v -> {
            LatLng p=map.getCameraPosition().target;
            Moment now=moment(p==null?30.3:p.getLongitude(),p==null?59.93:p.getLatitude());
            new DatePickerDialog(activity,(dialog,y,m,d)->{
                manualDate=LocalDate.of(y,m+1,d);manualMinutes=now.minute();automatic=false;live.setChecked(false);apply();
            },now.date().getYear(),now.date().getMonthValue()-1,now.date().getDayOfMonth()).show();
        });
        timeButton.setOnClickListener(v -> {
            LatLng p=map.getCameraPosition().target;
            Moment now=moment(p==null?30.3:p.getLongitude(),p==null?59.93:p.getLatitude());
            new TimePickerDialog(activity,(dialog,h,m)->{
                manualDate=now.date();manualMinutes=h*60+m;automatic=false;live.setChecked(false);apply();
            },now.minute()/60,now.minute()%60,true).show();
        });
        cast.setOnCheckedChangeListener((v,checked)->{enabled=checked;apply();});
        arrow.setOnCheckedChangeListener((v,checked)->{sun=checked;apply();});
        live.setOnCheckedChangeListener((v,checked)->{if(automatic==checked)return;automatic=checked;apply();});
        alpha.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar bar,int progress,boolean fromUser){
                opacity=(progress+8)/100f;opacityLabel.setText("Прозрачность · "+(progress+8)+"%");
                if(shadows!=null)shadows.setProperties(fillOpacity(opacity));
            }
            public void onStartTrackingTouch(SeekBar bar){}
            public void onStopTrackingTouch(SeekBar bar){persist();}
        });
        retry.setOnClickListener(v->{cancel();clearShadows();failed=null;apply();});
        AlertDialog current=new AlertDialog.Builder(activity,NativeSheet.theme(dark))
            .setTitle("Солнце и тени").setView(content).setNegativeButton("Готово",(d,w)->{}).create();
        menu=current;
        current.setOnDismissListener(v->{if(menu==current){menu=null;summary=timeLabel=statusLabel=null;dateButton=timeButton=null;alpha=null;}});
        NativeSheet.present(activity,current,dark);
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
            AlertDialog popup=new AlertDialog.Builder(activity,NativeSheet.theme(dark))
                .setTitle(title).setMessage(String.join("\n",details)).setPositiveButton("Закрыть",null).create();
            popup.setOnDismissListener(v->{if(selectionSource!=null)selectionSource.setGeoJson(EMPTY);});
            NativeSheet.present(activity,popup,dark);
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
