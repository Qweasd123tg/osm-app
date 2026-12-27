package app.sloi.map;

import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;

import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static app.sloi.map.SlintMapPopup.Action;

/** Inspecting a vehicle is independent from the currently displayed route and navigation. */
final class NativeVehicleCard {
    private static final ZoneOffset MOSCOW=ZoneOffset.ofHours(3);
    private static final DateTimeFormatter CLOCK=DateTimeFormatter.ofPattern("HH:mm:ss",Locale.ROOT).withZone(MOSCOW);
    private static final DateTimeFormatter DATED_CLOCK=DateTimeFormatter.ofPattern("dd.MM HH:mm:ss",Locale.ROOT).withZone(MOSCOW);
    private final NativeMapActivity screen;
    private final MapLibreMap map;
    private final LabMobility mobility;
    private final NativeGuidance guidance;
    private final LabPlatform platform;
    private final LabTransit source=new LabTransit();
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private Future<?> request;
    private int ticket;
    private LabTransit.Vehicle current;
    private LabTransit.Line displayed;
    private boolean guiding, missing, loading;
    private SlintMapPopup popup;
    private SlintAlert fallback;
    private final Runnable ageChanged=this::render;

    NativeVehicleCard(NativeMapActivity screen,MapLibreMap map,LabMobility mobility,
                      NativeGuidance guidance,LabPlatform platform) {
        this.screen=screen;
        this.map=map;
        this.mobility=mobility;
        this.guidance=guidance;
        this.platform=platform;
    }

    void open(LabTransit.Vehicle vehicle,LabTransit.Line shown,boolean navigating) {
        dismiss();
        current=vehicle;
        guiding=navigating;
        displayed=shown;
        missing=false;
        popup=SlintMapPopup.create(screen,screen.night(),this::position,map,()->{},this::showFallback,288);
        if(popup==null){showFallback();return;}
        popup.onDismiss(this::forget);
        render();
    }

    private LatLng position() {
        return new LatLng(current.lat(),current.lon());
    }

    void update(List<LabTransit.Vehicle> rows) {
        if(current==null || !inspectionVisible())return;
        LabTransit.Vehicle previous=current;
        boolean lost=missing;
        missing=true;
        for(var row:rows)if(LabLivePreview.sameVehicle(current,row)&&row.observedAt()>=current.observedAt()){
            current=LabLivePreview.mergeSelected(current,row);
            missing=false;
            break;
        }
        if(!previous.equals(current)||lost!=missing) {
            render();
            if(popup!=null)popup.reposition();
        }
    }

    static String identity(LabTransit.Vehicle v) {
        String fleet=v.fleet().isEmpty()?"":"Бортовой № "+v.fleet();
        String plate=v.plate().isEmpty()?"":"Госномер "+v.plate();
        if(!fleet.isEmpty() && !plate.isEmpty())return fleet+" · "+plate;
        if(!fleet.isEmpty() || !plate.isEmpty())return fleet+plate;
        return "ID машины "+NativeGuidance.rawId(v);
    }

    private static String clock(long time,long now){
        Instant fix=Instant.ofEpochMilli(time);
        boolean sameDay=fix.atOffset(MOSCOW).toLocalDate().equals(Instant.ofEpochMilli(now).atOffset(MOSCOW).toLocalDate());
        return (sameDay?CLOCK:DATED_CLOCK).format(fix)+" МСК";
    }

    static String status(LabTransit.Vehicle v,boolean missing,long now) {
        String fix=v.confirmed()?"Позиция от "+clock(v.observedAt(),now):"Время позиции не подтверждено";
        String received="Получено "+clock(v.receivedAt(),now);
        String age=now-v.observedAt()>60_000L||now-v.receivedAt()>60_000L?"\nПозиция могла устареть":"";
        String course=LabVehicleMotion.hasBearing(v.bearing())?" · Курс "+Math.round(v.bearing())+"°":"";
        return (missing?"Последняя известная позиция\n":"")+fix+"\n"+received+age+course;
    }

    private boolean inspectionVisible(){
        return popup!=null&&popup.isShowing() || fallback!=null&&fallback.isShowing();
    }

    private String title() {
        return current.number()+" · "+switch(current.type()) {
            case "tram" -> "Трамвай"; case "trolley" -> "Троллейбус"; default -> "Автобус";
        };
    }

    private String watchTitle() {
        if(loading)return "Загружаю остановки…";
        return guidance.watches(current)?"Управлять наблюдением":"Уведомить о приближении";
    }

    private void render() {
        if(current==null || popup==null)return;
        long now=System.currentTimeMillis();
        main.removeCallbacks(ageChanged);
        long until=Math.min(current.observedAt(),current.receivedAt())+60_001L-now;
        if(until>0)main.postDelayed(ageChanged,until);
        String symbol=switch(current.type()){
            case "tram" -> "TRAM_ROUTE"; case "trolley" -> "TROLLEY_ROUTE"; default -> "BUS";
        };
        int primary=MaterialPalette.of(screen.night()).primary;
        List<Action> buttons=new ArrayList<>();
        buttons.add(new Action(watchTitle(),loading?"CLOCK":"",primary,this::watch,true,false,watchTitle(),!loading));
        if(loading)buttons.add(new Action("Выбрать точку на карте","MAP",primary,()->chooseStop(null)));
        if(!guiding&&!current.routeId().isEmpty())
            buttons.add(new Action("Маршрут "+current.number(),"ROUTE",primary,this::route));
        popup.update(title(),symbol,Color.parseColor(LabTransit.color(current.type())),
            identity(current),status(current,missing,now),List.of(),List.of(),false,buttons);
    }

    private void showFallback() {
        popup=null;
        if(current==null)return;
        if(screen.isFinishing() || screen.isDestroyed()){
            dismiss();
            return;
        }
        if(loading){
            showLoadingFallback();
            return;
        }
        SlintAlert.Builder builder=new SlintAlert.Builder(screen,screen.night()).setTitle(title())
            .setMessage(identity(current)+"\n\nНа момент открытия\n"+status(current,missing,System.currentTimeMillis()))
            .setPositiveButton(watchTitle(),(d,i)->watch()).setNegativeButton("Закрыть",(d,i)->dismiss());
        if(!guiding&&!current.routeId().isEmpty())
            builder.setNeutralButton("Маршрут "+current.number(),(d,i)->route());
        showFallbackDialog(builder);
    }

    private void showLoadingFallback(){
        showFallbackDialog(new SlintAlert.Builder(screen,screen.night())
            .setTitle("Загрузка остановок")
            .setMessage(title()+" · "+identity(current))
            .setPositiveButton("Выбрать точку на карте",(d,i)->chooseStop(null))
            .setNegativeButton("Отмена",(d,i)->dismiss()));
    }

    private void showFallbackDialog(SlintAlert.Builder builder){
        SlintAlert previous=fallback;
        fallback=builder.setOnDismissListener(dialog->{
            // A replaced or explicitly closed alert no longer owns the
            // pending request. A system dismissal still cancels it.
            if(fallback==dialog){
                fallback=null;
                forget();
            }
        }).create();
        if(previous!=null)previous.dismiss();
        fallback.show();
    }

    private void route() {
        LabTransit.Vehicle selected=current;
        if(selected==null || guiding)return;
        dismiss();
        platform.beforeTrip();
        mobility.openVehicleLine(selected);
    }

    private void watch() {
        if(current==null||loading)return;
        if(guidance.watches(current)){
            dismiss();
            guidance.watches();
        }else if(displayed!=null || current.routeId().isEmpty())chooseStop(displayed);
        else {
            loading=true;
            if(popup!=null)render();else showLoadingFallback();
            int expected=++ticket;
            String id=current.routeId();
            // Loading the stop list must never cancel a planner request or a position refresh.
            request=worker.submit(()->{
                LabTransit.Line result;
                try {result=platform.line(source,id);}
                catch(IOException | RuntimeException unavailable){result=null;}
                if(Thread.currentThread().isInterrupted())return;
                LabTransit.Line chosen=result;
                main.post(()->{
                    if(expected!=ticket||current==null||!id.equals(current.routeId()))return;
                    if(!inspectionVisible()||screen.isFinishing()||screen.isDestroyed())dismiss();
                    else chooseStop(chosen);
                });
            });
        }
    }

    private void chooseStop(LabTransit.Line line) {
        LabTransit.Vehicle selected=current;
        if(selected==null)return;
        dismiss();
        guidance.watch(selected,line,LabMobility.directionIndex(line,selected.direction()));
    }

    private void forget() {
        ++ticket;
        if(request!=null) { request.cancel(true);source.cancel();request=null; }
        main.removeCallbacks(ageChanged);
        popup=null;
        current=null;
        displayed=null;
        loading=false;
    }

    boolean dismiss() {
        if(current==null)return false;
        if(popup!=null)popup.dismiss();
        if(fallback!=null){
            SlintAlert closed=fallback;
            fallback=null;
            closed.dismiss();
        }
        forget();
        return true;
    }

    void manualMove(){if(guiding)dismiss();}
    void close(){dismiss();worker.shutdownNow();main.removeCallbacksAndMessages(null);}
}
