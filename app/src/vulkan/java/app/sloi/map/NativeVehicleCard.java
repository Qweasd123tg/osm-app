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
    private static final DateTimeFormatter CLOCK=DateTimeFormatter.ofPattern("HH:mm:ss",Locale.ROOT)
        .withZone(ZoneOffset.ofHours(3));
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
        popup=SlintMapPopup.create(screen,screen.night(),this::position,map,()->{},this::showFallback,260);
        if(popup==null){showFallback();return;}
        popup.onDismiss(this::forget);
        render();
    }

    private LatLng position() {
        return new LatLng(current.lat(),current.lon());
    }

    void update(List<LabTransit.Vehicle> rows) {
        if(current==null || popup==null || !popup.isShowing())return;
        LabTransit.Vehicle previous=current;
        boolean lost=missing;
        missing=true;
        for(var row:rows)if(LabLivePreview.sameVehicle(current,row)){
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

    static String status(LabTransit.Vehicle v,boolean missing,long now) {
        String fix=v.confirmed()?"Позиция от "+CLOCK.format(Instant.ofEpochMilli(v.observedAt()))
            :"Время позиции не подтверждено";
        String received=" · Получено "+CLOCK.format(Instant.ofEpochMilli(v.receivedAt()));
        String age=now-v.observedAt()>60_000L?" · Позиция могла устареть":"";
        String course=LabVehicleMotion.hasBearing(v.bearing())?" · Курс "+Math.round(v.bearing())+"°":"";
        return (missing?"Последняя позиция · ":"")+fix+received+age+course;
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
        long until=current.observedAt()+60_001L-now;
        if(until>0)main.postDelayed(ageChanged,until);
        String symbol=switch(current.type()){
            case "tram" -> "TRAM_ROUTE"; case "trolley" -> "TROLLEY_ROUTE"; default -> "BUS";
        };
        int primary=screen.night()?0xff9abbf5:0xff305cc1;
        List<Action> buttons=new ArrayList<>();
        buttons.add(new Action(watchTitle(),"",primary,this::watch,true));
        if(!guiding&&!current.routeId().isEmpty())
            buttons.add(new Action("Маршрут "+current.number(),"",primary,this::route));
        popup.update(title(),symbol,Color.parseColor(LabTransit.color(current.type())),
            identity(current),status(current,missing,now),List.of(),List.of(),false,buttons);
    }

    private void showFallback() {
        popup=null;
        if(current==null || screen.isFinishing() || screen.isDestroyed())return;
        SlintAlert.Builder builder=new SlintAlert.Builder(screen,screen.night()).setTitle(title())
            .setMessage(identity(current)+"\n"+status(current,missing,System.currentTimeMillis()))
            .setPositiveButton(watchTitle(),(d,i)->watch()).setNegativeButton("Закрыть",(d,i)->dismiss())
            .setOnCancelListener(d->dismiss());
        if(!guiding&&!current.routeId().isEmpty())
            builder.setNeutralButton("Маршрут "+current.number(),(d,i)->route());
        fallback=builder.create();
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
            render();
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
                    if(expected==ticket&&current!=null&&id.equals(current.routeId()))chooseStop(chosen);
                });
            });
        }
    }

    private void chooseStop(LabTransit.Line line) {
        LabTransit.Vehicle selected=current;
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
        if(fallback!=null){fallback.dismiss();fallback=null;}
        forget();
        return true;
    }

    void manualMove(){if(guiding)dismiss();}
    void close(){dismiss();worker.shutdownNow();main.removeCallbacksAndMessages(null);}
}
