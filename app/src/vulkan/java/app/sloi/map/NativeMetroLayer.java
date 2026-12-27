package app.sloi.map;

import android.app.Activity;
import android.widget.CheckBox;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.Layer;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonOptions;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.Feature;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.maplibre.android.style.layers.PropertyFactory.*;
import static org.maplibre.android.style.expressions.Expression.*;
import static app.sloi.map.NativeMetroLayerData.*;

/** The offline metro map keeps its static rail paths in independent native vector sources. */
final class NativeMetroLayer {
    static final String LINES="native-metro-lines", STATIONS="native-metro-stations", ENTRANCES="native-metro-entrances";
    private static final String STATION_NAMES=STATIONS+"-names",ENTRANCE_NAMES=ENTRANCES+"-labels";
    private static final String SPRITE="native-metro-symbol";
    private static final String EMPTY="{\"type\":\"FeatureCollection\",\"features\":[]}";
    private final Activity activity;
    private final MapLibreMap map;
    private final NativePlaces places;
    private int stationSearch;
    private final SharedPreferences preferences;
    private final NativeModuleState modules;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),
        runnable->new Thread(runnable,"sloi-native-metro"),new ThreadPoolExecutor.DiscardOldestPolicy());
    private final MapLibreMap.OnCameraMoveListener movement=this::updateVisibility;
    private Style style;
    private GeoJsonSource rails,stops,doors;
    private final List<Layer> layers=new ArrayList<>();
    private volatile NativeMetroLayerData catalog;
    private Map<String,Group> groups=Collections.emptyMap();
    private boolean on,showEntrances,dark,closed,currentlyVisible;
    private String chosen="";
    private int limit,generation;
    private Future<?> pending;
    private SlintAlert dialog;
    private NativeSheet settingsSheet;

    NativeMetroLayer(Activity activity,MapLibreMap map,NativePlaces places){
        this.activity=activity;this.map=map;this.places=places;
        preferences=activity.getSharedPreferences("native-metro",Activity.MODE_PRIVATE);
        on=preferences.getBoolean("enabled",false);
        showEntrances=preferences.getBoolean("entrances",true);
        modules=new NativeModuleState(activity);
        NativeModuleState.Entry saved=modules.read("spb-metro");
        if(saved!=null){on=saved.enabled();showEntrances=saved.settings().optBoolean("entrances",true);}
        else if(preferences.contains("enabled")||preferences.contains("entrances"))
            modules.migrate("spb-metro",on,NativePlacesStore.object("entrances",showEntrances));
        chosen=saved!=null?saved.settings().optString("selectedLine",preferences.getString("line",""))
            :preferences.getString("line","");
        if(!chosen.isEmpty()&&!chosen.matches("[1-6]"))chosen="";
        limit=preferences.getInt("distance",0);
        if(limit< -1||limit>100000)limit=0;
        map.addOnCameraMoveListener(movement);
    }
    boolean enabled(){return on;}
    void enable(boolean value){
        if(on==value)return;
        on=value;persist();updateVisibility();
        if(on)rebuild();
        else cancel();
    }
    void distance(int meters){
        if(meters< -1||meters>100000)return;
        limit=meters;preferences.edit().putInt("distance",limit).apply();configureZoom();updateVisibility();
    }
    void attach(Style newStyle,boolean dark){
        if(closed)return;
        if(style==newStyle&&rails!=null)return;
        this.dark=dark;style=newStyle;layers.clear();
        rails=new GeoJsonSource(LINES,EMPTY,new GeoJsonOptions().withTolerance(0f));
        stops=new GeoJsonSource(STATIONS,EMPTY);
        doors=new GeoJsonSource(ENTRANCES,EMPTY);
        style.addSource(rails);style.addSource(stops);style.addSource(doors);
        style.addImage(SPRITE,icon());
        LineLayer lines=new LineLayer(LINES,LINES).withProperties(lineColor(toColor(get("color"))),lineOpacity(.9f),
            lineWidth(3f),lineJoin("round"),lineCap("round"));
        // The route planner must retain the visible priority when it follows rail tracks.
        if(style.getLayer("trip-background")!=null)style.addLayerBelow(lines,"trip-background");else style.addLayer(lines);
        layers.add(lines);
        SymbolLayer symbols=new SymbolLayer(STATIONS,STATIONS).withProperties(
            iconImage(SPRITE),iconAnchor("center"),iconAllowOverlap(true),iconIgnorePlacement(true),iconPadding(0f),iconOpacity(get("opacity")),
            iconPitchAlignment("viewport"),iconRotationAlignment("viewport"),iconSize(1f));
        SymbolLayer names=new SymbolLayer(STATION_NAMES,STATIONS).withProperties(textField(get("name")),
            textFont(new String[]{"Noto Sans Regular"}),textSize(12f),textColor(dark?"#d8e7fa":"#253e58"),
            textHaloColor(dark?"#20252f":"#ffffff"),textHaloWidth(1.5f),textAnchor("top"),
            textOffset(new Float[]{0f,.84f}),textMaxWidth(12f),textOpacity(get("opacity")));
        SymbolLayer entrances=new SymbolLayer(ENTRANCES,ENTRANCES).withProperties(iconImage(SPRITE),iconSize(1f),
            iconAllowOverlap(true),iconIgnorePlacement(true),iconPadding(0f),iconPitchAlignment("viewport"),iconRotationAlignment("viewport"));
        SymbolLayer refs=new SymbolLayer(ENTRANCE_NAMES,ENTRANCES).withProperties(textField(get("ref")),
            textSize(12f),textColor(dark?"#b5d2ff":"#253e58"),textHaloColor(dark?"#20252f":"#ffffff"),
            textHaloWidth(1.5f),textAnchor("left"),textOffset(new Float[]{.78f,0f}),textFont(new String[]{"Noto Sans Bold"}));
        // A metro entrance must not cover the selected tram or its badge.
        for(Layer layer:new Layer[]{symbols,names,entrances,refs}){
            if(style.getLayer("trip-background")!=null)style.addLayerBelow(layer,"trip-background");
            else style.addLayer(layer);
            layers.add(layer);
        }
        for(Layer layer:layers)layer.setProperties(visibility("none"));
        currentlyVisible=false;
        configureZoom();
        updateVisibility();
        if(on)rebuild();
    }
    private Bitmap icon(){
        int px=48;
        Bitmap image=Bitmap.createBitmap(px,px,Bitmap.Config.ARGB_8888);
        image.setDensity(480);
        Canvas canvas=new Canvas(image);
        ClassicMapIcons.draw(canvas,dark?"MAP_METRO_NIGHT":"MAP_METRO_DAY",
            dark?0xff326995:0xff005da8,0,0,px);
        return image;
    }
    private void configureZoom(){
        if(style==null)return;
        Layer line=style.getLayer(LINES),station=style.getLayer(STATIONS),name=style.getLayer(STATION_NAMES);
        Layer entrance=style.getLayer(ENTRANCES),ref=style.getLayer(ENTRANCE_NAMES);
        line.setMinZoom(limit==0?8:0);
        station.setMinZoom(limit==0?10:0);
        station.setMaxZoom(showEntrances?15:24);
        name.setMinZoom(10f);name.setMaxZoom(showEntrances?15:24);
        entrance.setMinZoom(15f);ref.setMinZoom(16f);
    }
    static double scale(double latitude,double zoom){
        return Math.cos(Math.toRadians(Math.max(-85,Math.min(85,latitude))))*40075016.68557849/(512*Math.pow(2,zoom))*100;
    }
    private void updateVisibility(){
        if(closed||style==null||map.getStyle()!=style)return;
        var camera=map.getCameraPosition();
        boolean show=on&&(limit<=0||camera.target!=null&&scale(camera.target.getLatitude(),camera.zoom)<=limit);
        if(show!=currentlyVisible){
            currentlyVisible=show;
            for(Layer layer:layers)layer.setProperties(visibility(show?"visible":"none"));
        }
    }
    private void cancel(){generation++;if(pending!=null){pending.cancel(true);pending=null;}}
    void detach(){
        cancelStationSearch();
        cancel();
        if(dialog!=null){dialog.dismiss();dialog=null;}
        if(settingsSheet!=null){settingsSheet.dismiss();settingsSheet=null;}
        layers.clear();rails=stops=doors=null;style=null;groups=Collections.emptyMap();
    }
    void close(){closed=true;detach();map.removeOnCameraMoveListener(movement);worker.shutdownNow();main.removeCallbacksAndMessages(null);}
    private void persist(){
        preferences.edit().putBoolean("enabled",on).putBoolean("entrances",showEntrances)
            .putString("line",chosen).putInt("distance",limit).apply();
        modules.save("spb-metro",on,NativePlacesStore.object("entrances",showEntrances,"selectedLine",chosen));
    }
    private void rebuild(){
        cancel();
        final int version=generation;
        final String selected=chosen;
        final boolean showDoors=showEntrances;
        pending=worker.submit(()->{
            try{
                NativeMetroLayerData data=catalog;
                if(data==null){
                    try(InputStream stream=activity.getAssets().open("modules/metro-spb.json")){
                        data=new NativeMetroLayerData(new JSONObject(OnDeviceSceneEngine.readUtf8Limited(stream,256*1024)));
                        catalog=data;
                    }
                }
                Sources sources=data.sources(selected,showDoors);
                if(Thread.currentThread().isInterrupted())return;
                main.post(()->{
                    if(closed||version!=generation)return;
                    if(rails!=null&&map.getStyle()==style){
                        configureZoom();
                        rails.setGeoJson(sources.lines());stops.setGeoJson(sources.stations());doors.setGeoJson(sources.entrances());
                        groups=sources.groups();updateVisibility();
                    }
                });
            }catch(Exception error){
                main.post(()->{
                    if(!closed&&version==generation)Toast.makeText(activity,"Не удалось загрузить схему метро",Toast.LENGTH_SHORT).show();
                });
            }
        });
    }
    boolean tap(LatLng point){
        if(closed||!on||!currentlyVisible||style==null||catalog==null||map.getStyle()!=style)return false;
        PointF pixel=map.getProjection().toScreenLocation(point);
        float margin=8*activity.getResources().getDisplayMetrics().density;
        RectF target=new RectF(pixel.x-margin,pixel.y-margin,pixel.x+margin,pixel.y+margin);
        for(Feature hit:map.queryRenderedFeatures(target,ENTRANCES,ENTRANCE_NAMES)){
            Entrance entrance=catalog.entrances.get(id(hit));
            if(entrance!=null){showEntrance(entrance,null);return true;}
        }
        for(Feature hit:map.queryRenderedFeatures(target,STATIONS,STATION_NAMES)){
            Group group=groups.get(id(hit));if(group!=null){showStation(group,point,null);return true;}
        }
        for(Feature hit:map.queryRenderedFeatures(pixel,LINES)){
            String id=hit.hasProperty("line")?hit.getStringProperty("line"):"";
            Line line=catalog.lines.get(id);
            if(line!=null){line(line);return true;}
        }
        return false;
    }
    private static String id(Feature feature){return feature.hasProperty("id")?feature.getStringProperty("id"):"";}
    private void show(String title,LinearLayout content){
        if(dialog!=null)dialog.dismiss();
        ScrollView scroll=new ScrollView(activity);
        scroll.addView(content);
        scroll.setFillViewport(false);
        SlintAlert next=new SlintAlert.Builder(activity, dark).setTitle(title).setView(scroll)
            .setNegativeButton("Закрыть",null).create();
        dialog=next;next.setOnDismissListener(v->{if(dialog==next)dialog=null;});
        next.show();
    }
    private void dismiss(){if(dialog!=null){dialog.dismiss();dialog=null;}}
    private int dp(float unit){return Math.round(activity.getResources().getDisplayMetrics().density*unit);}
    private LinearLayout content(){
        LinearLayout view=new LinearLayout(activity);
        view.setOrientation(LinearLayout.VERTICAL);view.setPadding(dp(18),dp(8),dp(18),dp(12));return view;
    }
    private void hint(LinearLayout list,String text){
        TextView label=SlintRender.text(activity);label.setText(text);label.setTextColor(dark?0xffbbc8de:0xff526174);
        label.setTextSize(13);label.setPadding(dp(8),dp(7),dp(8),dp(7));list.addView(label);
    }
    private void row(LinearLayout list,String title,String subtitle,String color,Runnable action){
        LinearLayout row=new LinearLayout(activity);row.setOrientation(LinearLayout.VERTICAL);row.setPadding(dp(12),dp(9),dp(12),dp(9));
        GradientDrawable shape=new GradientDrawable();shape.setCornerRadius(dp(14));shape.setColor(dark?0xff303944:0xffedf1f8);
        row.setBackground(shape);row.setMinimumHeight(dp(48));
        TextView name=SlintRender.text(activity);name.setText(title);name.setTextSize(16);name.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        name.setTextColor(color==null?(dark?0xffecf0f7:0xff212934):colorText(color));row.addView(name);
        if(!subtitle.isEmpty()){TextView sub=SlintRender.text(activity);sub.setText(subtitle);sub.setTextSize(12);
            sub.setTextColor(dark?0xffbdc9da:0xff526174);row.addView(sub);}
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        p.bottomMargin=dp(6);list.addView(row,p);row.setOnClickListener(v->action.run());row.setFocusable(true);
    }
    private int colorText(String color){
        int parsed=Color.parseColor(color);
        if(!dark){
            int r=(int)(Color.red(parsed)*.7),g=(int)(Color.green(parsed)*.7),b=(int)(Color.blue(parsed)*.7);
            return Color.rgb(r,g,b);
        }
        return Color.rgb(Color.red(parsed)+(255-Color.red(parsed))/3,Color.green(parsed)+(255-Color.green(parsed))/3,
            Color.blue(parsed)+(255-Color.blue(parsed))/3);
    }
    String panelSelected() { return chosen; }
    // Leaving the metro panel returns to showing every line. The layer itself
    // stays enabled, exactly like resetMetroSelection in transport-ui.js.
    void panelResetSelection() {
        if(chosen.isEmpty())return;
        chosen="";
        persist();
        if(on)rebuild();
    }

    void panelFocusStation(Station station,int bottomPadding){
        if(activity instanceof NativeMapActivity screen)
            NativeMapActivity.focusStop(map,screen.mapView(),latLng(station.point()),bottomPadding);
    }
    void panelHide() {
        chosen="";
        if(on)enable(false);else persist();
    }
    void panelLines(Consumer<List<Line>> callback) {
        if(closed) return;
        NativeMetroLayerData existing=catalog;
        if(existing!=null){callback.accept(new ArrayList<>(existing.lines.values()));return;}
        worker.execute(()->{
            try {
                NativeMetroLayerData loaded=catalog;
                if(loaded==null) {
                    try(InputStream stream=activity.getAssets().open("modules/metro-spb.json")) {
                        loaded=new NativeMetroLayerData(new JSONObject(OnDeviceSceneEngine.readUtf8Limited(stream,256*1024)));
                        catalog=loaded;
                    }
                }
                List<Line> lines=new ArrayList<>(loaded.lines.values());
                main.post(()->{if(!closed)callback.accept(lines);});
            } catch(Exception error) {
                main.post(()->{if(!closed)callback.accept(Collections.emptyList());});
            }
        });
    }
    void panelChoose(String id,int bottomPadding, boolean fit) {
        if(closed||catalog==null||(!id.isEmpty()&&!catalog.lines.containsKey(id)))return;
        chosen=id;
        on=true;
        persist();
        updateVisibility();
        rebuild();
        if(fit) {
            LatLngBounds.Builder bounds=new LatLngBounds.Builder();
            for(Line line:catalog.lines.values()) if(id.isEmpty()||id.equals(line.id())) {
                bounds.include(latLng(line.sw())).include(latLng(line.ne()));
            }
            int height=activity instanceof NativeMapActivity screen ? screen.mapView().getHeight()
                : activity.getResources().getDisplayMetrics().heightPixels;
            int top=Math.min(dp(87),height/4);
            int bottom=Math.min(Math.max(dp(64),bottomPadding),Math.max(0,height-top-dp(80)));
            var camera=map.getCameraPosition();
            var update=CameraUpdateFactory.newLatLngBounds(bounds.build(),camera.bearing,camera.tilt,
                dp(32),top,dp(32),bottom);
            if(android.animation.ValueAnimator.areAnimatorsEnabled())map.animateCamera(update,450);
            else map.moveCamera(update);
        }
    }
    void menu(Runnable back,Runnable changed) { menu(back,changed,false); }
    private void menu(Runnable back,Runnable changed,boolean reverse) {
        if(closed || activity.isFinishing() || activity.isDestroyed()) return;
        if(!(activity instanceof NativeMapActivity screen))return;
        NativeSheet sheet=settingsPage(screen,"Метро Петербурга",back,reverse);
        sheet.setting("Показывать на карте",on,next->{enable(next);changed.run();});
        sheet.setting("Показывать входы",showEntrances,next->{
            showEntrances=next;
            persist();configureZoom();rebuild();changed.run();
        });
        NativeMetroLayerData loaded=catalog;
        if(loaded!=null) {
            sheet.note("Схема, станции и входы доступны без сети.");
            addSettingsLines(sheet,screen,new ArrayList<>(loaded.lines.values()),back,changed);
            sheet.show();
            return;
        }

        Consumer<String> status=sheet.note("Загружаю схему метро…");
        sheet.show();
        // Keep the loading page visible and update that same page. A queued
        // data request must never reopen settings after Android Back.
        final boolean[] completed={false};
        Consumer<List<Line>> complete=lines->{
            if(completed[0]) return;
            completed[0]=true;
            if(closed || settingsSheet!=sheet || !sheet.isShowing())return;
            if(lines.isEmpty()) {
                sheet.item("Повторить загрузку","",()->menu(back,changed,true));
                status.accept("Не удалось загрузить схему метро.");
            } else {
                addSettingsLines(sheet,screen,lines,back,changed);
                status.accept("Схема, станции и входы доступны без сети.");
            }
        };
        panelLines(complete);
        // The bounded worker queue can replace a waiting catalog request
        // with a rebuild. That rebuild may still have populated the catalog.
        main.postDelayed(()->{
            if(completed[0] || settingsSheet!=sheet || !sheet.isShowing())return;
            NativeMetroLayerData available=catalog;
            complete.accept(available==null?Collections.emptyList():new ArrayList<>(available.lines.values()));
        },3500);
    }
    private NativeSheet settingsPage(NativeMapActivity screen,String title,Runnable back,boolean reverse) {
        dismiss();
        if(settingsSheet!=null)settingsSheet.dismiss();
        NativeSheet sheet=new NativeSheet(screen,title,back,reverse);
        settingsSheet=sheet;
        sheet.onDismiss(()->{if(settingsSheet==sheet)settingsSheet=null;});
        return sheet;
    }
    private void addSettingsLines(NativeSheet sheet,NativeMapActivity screen,List<Line> lines,Runnable back,Runnable changed) {
        sheet.section("Линии метро");
        sheet.tintedItem("Все линии",chosen.isEmpty()?"Выбрано":"Показать всю схему","METROTAB",0,()->{
            panelChoose("",0,false);changed.run();
            menu(back,changed,true);
        });
        for(Line line:lines) {
            String detail=(chosen.equals(line.id())?"Выбрано · ":"")+line.stations().size()+" станций";
            sheet.tintedItem(line.id()+" · "+line.name(),detail,"SUBWAY",colorText(line.color()),
                ()->settingsLine(screen,line,back,changed,false));
        }
        sheet.note("© OpenStreetMap contributors · ODbL");
    }
    private void settingsLine(NativeMapActivity screen,Line line,Runnable back,Runnable changed,boolean reverse) {
        NativeSheet page=settingsPage(screen,line.id()+" · "+line.name(),()->menu(back,changed,true),reverse);
        int tint=colorText(line.color());
        page.tintedItem("Вся линия на карте","","MAP",tint,()->{
            panelChoose(line.id(),0,true);changed.run();
        });
        page.section("Станции");
        for(Station stop:line.stations()) {
            String detail=stop.closed()?("Закрыта"+(stop.note().isEmpty()?"":" · "+stop.note())):stop.note();
            page.tintedItem(stop.name(),detail,"SUBWAY",tint,
                ()->settingsStation(screen,line,stop,()->settingsLine(screen,line,back,changed,true)));
        }
        page.show();
    }
    private void settingsStation(NativeMapActivity screen,Line line,Station stop,Runnable back) {
        NativeSheet page=settingsPage(screen,stop.name(),back,false);
        int tint=colorText(line.color());
        page.note("Линия "+line.id()+" · "+line.name()+(stop.closed()?" · Закрыта":""));
        if(!stop.note().isEmpty())page.note(stop.note());
        page.tintedItem("К станции","Маршрут к станции или сохранение точки","MAP",tint,()->go(stop.point()));
        List<Entrance> entrances=catalog.entrances(stop);
        page.section("Входы и выходы");
        if(entrances.isEmpty())page.note("Входы не отмечены в данных OpenStreetMap.");
        else for(Entrance entrance:entrances)
            page.tintedItem(entrance.label(),"Показать точку входа","METROTAB",tint,()->go(entrance.point()));
        page.show();
    }
    private void line(Line line){
        LinearLayout list=content();
        row(list,"Вся линия на карте","",line.color(),()->{
            chosen=line.id();enable(true);persist();rebuild();dismiss();
            map.animateCamera(CameraUpdateFactory.newLatLngBounds(new LatLngBounds.Builder().include(latLng(line.sw()))
                .include(latLng(line.ne())).build(),dp(55)),450);
        });
        for(Station stop:line.stations())row(list,stop.name(),stop.closed()?"Закрыта · "+stop.note():stop.note(),line.color(),
            ()->station(new Group(stop.id(),stop.name(),Collections.singletonList(stop))));
        show(line.id()+" · "+line.name(),list);
    }
    void cancelStationSearch(){stationSearch++;}

    boolean searchStation(String id,LatLng point,Runnable returnTo) {
        if(closed||point==null||id==null||id.isEmpty()||!SlintRender.available(activity))return false;
        if(catalog!=null&&!catalog.stations.containsKey(id))return false;
        int token=++stationSearch;
        panelLines(ignored->{
            if(closed||stationSearch!=token)return;
            Station station=catalog==null?null:catalog.stations.get(id);
            if(station==null) {places.place(point);return;}
            LatLng center=latLng(station.point());
            map.easeCamera(NativeMapActivity.centerPoint(map,center,Math.max(16.4,map.getZoom())),400);
            showStation(new Group(station.id(),station.name(),List.of(station)),center,returnTo);
        });
        return true;
    }

    private void showStation(Group group,LatLng tap,Runnable returnTo){
        if(group.stations().isEmpty())return;
        places.closePlace();
        Station first=group.stations().get(0);
        LatLng center=latLng(first.point());
        for(Station station:group.stations()){
            LatLng position=latLng(station.point());
            if(position.distanceTo(tap)<center.distanceTo(tap))center=position;
        }
        LatLng anchor=center;
        SlintMapPopup popup=SlintMapPopup.create(activity,dark,()->anchor,map,
            ()->{if(returnTo!=null)returnTo.run();},()->station(group));
        if(popup==null){station(group);return;}
        popup.limitHeight(324);
        Runnable reopen=()->showStation(group,anchor,returnTo);
        List<SlintMapPopup.Action> items=new ArrayList<>();
        List<String> details=new ArrayList<>();
        java.util.Set<String> seen=new java.util.HashSet<>();
        for(Station station:group.stations()){
            Line line=catalog.lines.get(station.line());
            if(line==null)continue;
            details.add("Линия "+line.id()+" · "+line.name()+(station.note().isBlank()?"":" · "+station.note()));
            int color=Color.parseColor(line.color());
            items.add(new SlintMapPopup.Action("Станции линии "+line.id(),"LIST",color,()->{
                popup.dismiss();line(line);
            }));
            List<Entrance> entrances=catalog.entrances(station);
            for(Entrance entry:entrances){
                if(!seen.add(entry.id()))continue;
                String caption=entry.label();
                if(entrances.stream().filter(e->e.label().equals(entry.label())).limit(2).count()>1){
                    String offset=NativePlacesSearch.stationOffset(entry.point().lat(),entry.point().lon(),
                        station.point().lat(),station.point().lon());
                    if(!offset.isEmpty())caption+=" · "+offset;
                }
                items.add(new SlintMapPopup.Action(caption,"METROTAB",color,()->{
                    popup.dismiss();
                    map.easeCamera(NativeMapActivity.centerPoint(map,latLng(entry.point()),Math.max(17,map.getZoom())),350);
                    showEntrance(entry,reopen);
                }));
            }
        }
        popup.update(group.name(),"SUBWAY",Color.parseColor(catalog.lines.get(first.line()).color()),
            String.join("\n",details),"",places.popupPlaceActions(anchor,group.name(),"Метро",reopen),
            items,false,List.of());
    }

    private void showEntrance(Entrance entrance,Runnable returnTo){
        places.closePlace();
        Station station=catalog.stations.get(entrance.station());
        Line line=catalog.lines.get(entrance.line());
        LatLng point=latLng(entrance.point());
        SlintMapPopup popup=SlintMapPopup.create(activity,dark,()->point,map,
            ()->{if(returnTo!=null)returnTo.run();},()->entrance(entrance));
        if(popup==null){entrance(entrance);return;}
        Runnable reopen=()->showEntrance(entrance,returnTo);
        String name=station.name()+" · "+entrance.label();
        int color=Color.parseColor(line.color());
        popup.update(name,"METROTAB",color,"Линия "+line.id()+" · "+line.name(),"",
            places.popupPlaceActions(point,name,"Метро",reopen),List.of(),false,
            List.of(new SlintMapPopup.Action("Все входы станции","LIST",color,()->{
                popup.dismiss();
                if(returnTo!=null)returnTo.run();
                else showStation(new Group(station.id(),station.name(),List.of(station)),point,null);
            })));
    }

    private void station(Group group){
        LinearLayout list=content();
        for(Station stop:group.stations()){
            Line line=catalog.lines.get(stop.line());
            hint(list,"Линия "+line.id()+" · "+line.name()+(stop.closed()?" · Закрыта":""));
            if(!stop.note().isEmpty())hint(list,stop.note());
            row(list,"К станции",stop.name(),line.color(),()->{dismiss();go(stop.point());});
            row(list,"Список станций линии","",line.color(),()->line(line));
            List<Entrance> entrances=catalog.entrances(stop);
            if(entrances.isEmpty())hint(list,"Входы не отмечены в данных OpenStreetMap");
            else hint(list,"Входы и выходы");
            for(Entrance entrance:entrances)row(list,entrance.label(),"Показать точку входа",line.color(),()->entrance(entrance));
        }
        show(group.name(),list);
    }
    private void entrance(Entrance entrance){
        LinearLayout list=content();
        Station stop=catalog.stations.get(entrance.station());
        Line line=catalog.lines.get(entrance.line());
        hint(list,"Линия "+line.id()+" · "+stop.name());
        row(list,"Точка на карте","Построить маршрут к входу или сохранить точку",line.color(),()->{dismiss();go(entrance.point());});
        row(list,"Все входы станции","",null,()->station(new Group(stop.id(),stop.name(),Collections.singletonList(stop))));
        show(entrance.label(),list);
    }
    private static LatLng latLng(Coordinate point){return new LatLng(point.lat(),point.lon());}
    private void go(Coordinate point){
        LatLng location=latLng(point);
        map.animateCamera(CameraUpdateFactory.newLatLngZoom(location,16.8),350);
        places.place(location);
    }
}
