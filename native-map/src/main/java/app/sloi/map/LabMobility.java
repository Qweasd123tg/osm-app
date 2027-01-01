package app.sloi.map;

import android.os.Handler;
import android.content.SharedPreferences;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapView;
import org.maplibre.android.maps.Style;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import app.sloi.map.LabControls.Choice;
import app.sloi.map.LabTransit.Bounds;
import app.sloi.map.LabTransit.Vehicle;

import static java.util.Collections.emptyList;

/** Owns a viewport subscription, the selected line and an independent trip request. */
final class LabMobility {
    private static final String TAG = "SloiMobility";
    private static final Bounds TEST_AREA = new Bounds(30.306, 59.922, 30.36, 59.946);
    private static final int PERIOD = 16_000;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService gps = Executors.newSingleThreadExecutor();
    private final ExecutorService planning = Executors.newSingleThreadExecutor();
    private final LabTransit feed = new LabTransit(), lines = new LabTransit();
    private final LabRouter router;
    private final LabVehicles markers;
    private final LabPath path;
    private final LabControls controls;
    private final MapView view;
    private final MapLibreMap map;
    private final Runnable classic;
    private final SharedPreferences prefs;
    private final Runnable refresh = this::poll;
    private final Runnable reframe = this::viewport;
    private final Runnable expire = this::expireOld;
    private final Runnable deadline = () -> failSample("Нет свежего транспорта или маршрута");
    private Future<?> positionJob, pathJob;
    private Bounds area;
    private long feedVersion, planVersion, lastRefresh;
    private boolean attached, foreground, closed, live = true, filters, trip, busy;
    private boolean buses = true, trams = true, trolleys = true;
    private List<Vehicle> positions = emptyList();
    private Vehicle selected;
    private LabPlatform platform;
    private String lineId, lineName;
    private java.util.Set<String> numbers = Collections.emptySet();
    private boolean navigating;
    private long originRevision;
    private long fitGeneration, fitStartedAt;
    private boolean fitInProgress;
    private boolean cameraHeld;
    private Runnable journeyReturn, lineReturn;

    private LabTransit.Line line;
    private int directionIndex, initialDirection;
    private String initialStop="";
    private String mode = "transit", error = "", feedLabel = "Транспорт";
    private LatLng a, b;
    private String aLabel = "", bLabel = "";
    private boolean gpsOrigin=true;
    private int pickEndpoint;
    private List<LabRouter.Route> routes = emptyList();
    private List<LabRouter.Route> originalRoutes = emptyList();
    // Result set identity is independent from cancellation generations. A
    // background pause cancels workers without replacing the existing plan.
    private long routePlanVersion;
    private int index, replies;
    private String scene;
    private LabRouter.Route sample;
    private Runnable prepared;
    private Consumer<String> failure;

    LabMobility(MapView view, MapLibreMap map, LabControls controls, Runnable classic) {
        this.view = view;
        this.map = map;
        this.controls = controls;
        controls.cameraHold(this::holdCardCamera);
        controls.onJourneyCollapsed(this::returnFromJourney);
        controls.onJourneyExpanded(this::keepJourneyVisible);
        controls.setJourneyStopAction(point -> {
            if (!interactive() || !trip || point == null) return;
            holdCardCamera();
            NativeMapActivity.focusStop(map,view,point,controls.coveredHeight());
        });
        this.classic = classic;
        prefs = view.getContext().getSharedPreferences("vulkan-map", 0);
        live = prefs.getBoolean("live", classic==null);
        numbers = prefs.getStringSet("numbers", Collections.emptySet());
        buses = prefs.getBoolean("buses", true);
        trams = prefs.getBoolean("trams", true);
        trolleys = prefs.getBoolean("trolleys", true);
        mode = prefs.getString("mode", classic==null?"transit":"walk");
        router = new LabRouter(view.getContext().getAssets());
        markers = new LabVehicles(view.getContext());
        java.util.Map<String,String> colors = new java.util.LinkedHashMap<>();
        for (String value : prefs.getStringSet("preset-colors", Collections.emptySet())) {
            int split = value.lastIndexOf('#');
            if (split > 0) colors.put(value.substring(0,split),value.substring(split));
        }
        markers.setPresetColors(colors);
        path = new LabPath(view.getResources().getDisplayMetrics().density);
        map.addOnMapClickListener(this::tap);
        map.addOnMapLongClickListener(point -> {
            if (!interactive()) return false;
            if (pickEndpoint!=0) { setEndpoint(pickEndpoint==1,point,null); return true; }
            if (platform != null) {
                if (!platform.pick(point)) platform.place(point);
            } else {
                reset();
                trip = true;
                choose(point);
            }
            return true;
        });
    }

    void connect(LabPlatform features) { platform = features; }

    void origin(LatLng start) { origin(start,null); }

    void origin(LatLng start,Runnable returnTo) { origin(start,null,returnTo); }

    void origin(LatLng start,String label,Runnable returnTo) {
        if(!interactive()||start==null)return;
        setEndpoint(true,start,label);
        journeyReturn=returnTo;
    }

    void destination(LatLng target) { destination(target,null); }

    void destination(LatLng target,Runnable returnTo) { destination(target,null,returnTo); }

    void destination(LatLng target,String label,Runnable returnTo) {
        if(!interactive()||target==null)return;
        setEndpoint(false,target,label);
        journeyReturn=returnTo;
    }

    private void returnFromJourney(){
        Runnable callback=journeyReturn;
        journeyReturn=null;
        if(callback!=null)callback.run();
    }

    private static String endpointName(LatLng point) {
        if(point==null)return "";
        return String.format(java.util.Locale.ROOT,"%.5f, %.5f",point.getLatitude(),point.getLongitude());
    }

    private void setEndpoint(boolean origin,LatLng point,String name) {
        setEndpoint(origin,point,name,false);
    }

    private void setEndpoint(boolean origin,LatLng point,String name,boolean gps) {
        if(!interactive() || point==null)return;
        if(!trip)reset();
        trip=true;
        filters=false;
        pickEndpoint=0;
        controls.pointPicking(null,null);
        controls.expandPanel();
        cameraHeld=false;
        originRevision++;
        String label=name==null||name.trim().isEmpty()?endpointName(point):name;
        if(origin){a=point;aLabel=label;gpsOrigin=gps;}
        else {b=point;bLabel=label;}
        if(a!=null&&b!=null)requestPath();
        else {
            render();card();
            if(!origin&&a==null&&gpsOrigin&&platform!=null)myPlace();
        }
    }

    void journey(LatLng start, LatLng target, String nextMode) { journey(start,target,nextMode,null); }

    void journey(LatLng start, LatLng target, String nextMode, Runnable returnTo) {
        journey(start,null,target,null,nextMode,returnTo);
    }

    void journey(LatLng start,String fromName,LatLng target,String toName,String nextMode,Runnable returnTo) {
        if (!interactive() || target == null) return;
        reset();
        journeyReturn=returnTo;
        trip = true;
        mode = "bicycle".equals(nextMode) || "bike".equals(nextMode) ? "bike" :
            "walk".equals(nextMode) ? "walk" : "transit";
        a = start;
        b = target;
        gpsOrigin=start==null;
        aLabel=fromName==null||fromName.isBlank()?endpointName(a):fromName;
        bLabel=toName==null||toName.isBlank()?endpointName(b):toName;
        if (a == null) { render(); card(); if(platform!=null)myPlace(); }
        else requestPath();
    }

    private void myPlace() {
        // A denied or timed-out lookup must not replace a manual origin.
        if(a==null)gpsOrigin=true;
        long expected = ++originRevision, cameraAtRequest = fitGeneration;
        platform.origin(point -> {
            if (!trip || expected != originRevision || closed || point == null) return;
            // A late fix can complete the route, but cannot take the camera
            // back from a gesture made while waiting for the origin.
            boolean moved = cameraHeld && cameraAtRequest != fitGeneration;
            setEndpoint(true,point,"Моё место",true);
            if (moved) cameraHeld = true;
        });
    }

    private void editPoint(boolean origin) {
        if(platform==null)return;
        long ticket=++originRevision;
        platform.searchPoint(origin,(point,name,currentLocation)->{
            if(closed||!trip||originRevision!=ticket)return;
            if(point==null)pickPoint(origin);
            else setEndpoint(origin,point,name,origin && currentLocation);
        });
    }

    private void pickPoint(boolean origin) {
        if(platform!=null) {
            long ticket=++originRevision;
            platform.pickPoint(origin,(point,name,currentLocation)->{
                if(!closed&&trip&&originRevision==ticket&&point!=null)setEndpoint(origin,point,name);
            });
            return;
        }
        pickEndpoint=origin?1:2;
        controls.pointPicking(origin?"Выберите начало на карте":"Выберите конец на карте",this::cancelPoint);
    }

    private void cancelPoint() {
        pickEndpoint=0;
        controls.pointPicking(null,null);
        card();
    }

    private void swapPoints() {
        LatLng old=a;a=b;b=old;
        String label=aLabel;aLabel=bLabel;
        // After swapping the old origin is a fixed destination.
        bLabel=gpsOrigin?endpointName(b):label;
        gpsOrigin=false;
        if(a!=null&&b!=null)requestPath();
        else {render();card();}
    }

    boolean collapsePanel() {
        if(pickEndpoint!=0){cancelPoint();return true;}
        return !navigating&&controls.collapsePanel();
    }

    void openLine(String id, String name) { openLine(id,name,null); }

    void openLine(String id, String name,Runnable returnTo) { openLine(id,name,returnTo,0); }

    void openVehicleLine(Vehicle vehicle) {
        if (!interactive() || navigating || vehicle.routeId().isEmpty()) return;
        if (vehicle.routeId().equals(lineId) && line!=null) {
            controls.expandPanel();
            if(vehicle.direction()!=0)chooseDirection(directionIndex(line,vehicle.direction()));
            card();
        } else openLine(vehicle.routeId(),vehicleTitle(vehicle),null,vehicle.direction());
    }

    static int directionIndex(LabTransit.Line line,int requested) {
        if(line!=null && requested>0) {
            for(int i=0;i<line.directions().size();i++)if(line.directions().get(i).id()==requested)return i;
        }
        return 0;
    }

    static String vehicleTitle(Vehicle vehicle) {
        return switch(vehicle.type()){
            case "tram" -> "Трамвай "; case "trolley" -> "Троллейбус "; default -> "Автобус ";
        } + vehicle.number();
    }

    private void openLine(String id,String name,Runnable returnTo,int direction) {
        openLine(id,name,returnTo,"",direction);
    }

    record LineFocus(int directionIndex, LabTransit.Stop stop) {}

    // A shared stop can appear in both directions. Prefer the saved direction,
    // but never guess a platform from its display name or the nearest marker.
    static LineFocus lineFocus(LabTransit.Line line,String stopId,int direction) {
        int preferred=directionIndex(line,direction);
        if(line!=null && stopId!=null && !stopId.isBlank()) {
            List<LabTransit.Direction> directions=line.directions();
            for(int offset=0;offset<Math.max(1,directions.size());offset++) {
                int index=directions.isEmpty()?0:(preferred+offset)%directions.size();
                List<LabTransit.Stop> stops=directions.isEmpty()?line.stops():directions.get(index).stops();
                for(LabTransit.Stop stop:stops)
                    if(stopId.equals(stop.id()))return new LineFocus(index,stop);
            }
        }
        return new LineFocus(preferred,null);
    }

    void openLine(String id,String name,Runnable returnTo,String stopId,int direction) {
        if (!interactive() || id == null || id.isEmpty()) return;
        reset();
        controls.expandPanel();
        lineReturn = returnTo;
        initialDirection=direction;
        initialStop=stopId;
        lineId = id;
        lineName = name;
        requestPath();
    }

    void journeysChanged() { if (interactive() && trip) card(); }

    void routeOptionsChanged() {
        if (interactive() && trip && a != null && b != null) requestPath();
    }

    void routeOrderingChanged(){
        // A plan already in flight will use the new order when it is accepted.
        // Reordering an existing result never clears its path or moves the map.
        if(platform==null||!interactive()||!trip||busy||navigating||routes.isEmpty())return;
        LabRouter.Route activeRoute=routes.get(index);
        List<LabRouter.Route> ordered=platform.orderRoutes(originalRoutes);
        int retained=ordered.indexOf(activeRoute);
        if(retained<0)return;
        routes=ordered;
        index=retained;
        card();
    }

    void setPresetColors(java.util.Map<String,String> colors) {
        java.util.Set<String> values = new java.util.HashSet<>();
        colors.forEach((key,value) -> values.add(key + value));
        prefs.edit().putStringSet("preset-colors",values).apply();
        markers.setPresetColors(colors);
    }

    void setFilters(boolean bus, boolean tram, boolean trolley, java.util.Set<String> routes) {
        buses = bus;
        trams = tram;
        trolleys = trolley;
        live = buses || trams || trolleys;
        numbers = new java.util.HashSet<>(routes);
        prefs.edit().putStringSet("numbers", numbers).putBoolean("live",live).putBoolean("buses",buses)
            .putBoolean("trams",trams).putBoolean("trolleys",trolleys).apply();
        setPositions(positions);
        viewport();
        card();
    }

    java.util.Set<String> numbers() { return new java.util.HashSet<>(numbers); }
    boolean[] types() { return new boolean[]{buses, trams, trolleys}; }

    String routeMode() { return "bike".equals(mode) ? "bicycle" : mode; }
    void initMode(String saved) {
        if (saved!=null) mode="bicycle".equals(saved) ? "bike" : saved;
    }
    private boolean interactive() { return attached && foreground && !closed && scene == null; }

    void attach(Style style) {
        attached = true;
        boolean dark = style.getLayer("base-dark:building") != null;
        path.attach(style, dark);
        markers.attach(style, dark);
        if (foreground) markers.resume();
        card();
        viewport();
    }

    void detach() {
        attached = false;
        stopFeed();
        path.detach();
        markers.pause();
    }

    void resume() {
        foreground = true;
        if (!attached) return;
        expireOld();
        markers.resume();
        viewport();
        if (busy && pathJob == null) requestPath();
    }

    void pause() {
        prefs.edit().putBoolean("live", live).putBoolean("buses", buses).putBoolean("trams", trams)
            .putBoolean("trolleys", trolleys).putString("mode", mode).apply();
        foreground = false;
        stopFeed();
        markers.pause();
        stopPlan();
    }

    void close() {
        closed = true;
        pause();
        markers.close();
        ui.removeCallbacksAndMessages(null);
        gps.shutdownNow();
        planning.shutdownNow();
    }

    void idle() {
        if (!interactive()) return;
        ui.removeCallbacks(reframe);
        ui.postDelayed(reframe, 280);
    }

    private void stopFeed() {
        feedVersion++;
        ui.removeCallbacks(refresh);
        ui.removeCallbacks(reframe);
        ui.removeCallbacks(expire);
        if (positionJob != null) positionJob.cancel(true);
        positionJob = null;
        feed.cancel();
        area = null;
    }

    private void viewport() {
        if (!interactive()) return;
        LatLngBounds bounds = map.getProjection().getVisibleRegion().latLngBounds;
        Bounds visible = Bounds.coverage(bounds.getLonWest(), bounds.getLatSouth(), bounds.getLonEast(), bounds.getLatNorth());
        double zoom = map.getCameraPosition().zoom;
        controls.overview(zoom<8);
        LabLivePreview.Selection selection=vehicleSelection();
        LabRouter.Bounds routeBounds=null;
        if(selection.preview()&&zoom<12) {
            if(!routes.isEmpty())routeBounds=routes.get(index).bounds();
            else if(line!=null)routeBounds=LabLivePreview.stopBounds(visibleStops());
        }
        Bounds next=LabLivePreview.requestArea(visible,zoom,selection,routeBounds);
        if(next==null) {
            stopFeed();
            setPositions(emptyList());
            label(!selection.enabled()?"Транспорт выкл.":visible==null?"Вне Петербурга":"Приблизьте карту");
            return;
        }
        if (area != null && area.contains(next.west(), next.south()) && area.contains(next.east(), next.north())
            && (area.east() - area.west()) < 4 * (next.east() - next.west())) return;
        double dx = Math.min(.015, (next.east() - next.west()) * .38);
        double dy = Math.min(.008, (next.north() - next.south()) * .38);
        stopFeed();
        area = Bounds.coverage(next.west() - dx, next.south() - dy, next.east() + dx, next.north() + dy);
        if (area == null) return;
        expireOld();
        if (positions.isEmpty()) label(selection.preview()?"Транспорт маршрута…":"Транспорт…");
        poll();
    }

    private void poll() {
        if (closed || !attached || !foreground || area == null) return;
        Bounds box = area;
        long ticket = ++feedVersion;
        positionJob = gps.submit(() -> {
            try {
                List<Vehicle> fresh = feed.vehicles(box.west(), box.south(), box.east(), box.north());
                ui.post(() -> {
                    if (closed || ticket != feedVersion) return;
                    replies++;
                    lastRefresh = SystemClock.elapsedRealtime();
                    setPositions(fresh);
                    ui.removeCallbacks(expire);
                    ui.postDelayed(expire, 40_000);
                    ui.postDelayed(refresh, PERIOD);
                    if (scene != null) sampleReady();
                });
            } catch (IOException | RuntimeException problem) {
                ui.post(() -> {
                    if (closed || ticket != feedVersion) return;
                    Log.w(TAG, "Position request failed", problem);
                    expireOld();
                    label(positions.isEmpty() ? "Нет данных" : "Данные устарели");
                    ui.postDelayed(refresh, PERIOD + 4000);
                    failSample("Портал транспорта недоступен");
                });
            }
        });
    }

    private void expireOld() {
        if (positions.isEmpty()) return;
        long remaining = 40_000 - (SystemClock.elapsedRealtime() - lastRefresh);
        ui.removeCallbacks(expire);
        if (remaining > 0) ui.postDelayed(expire, remaining);
        else { setPositions(emptyList()); label("Нет свежих данных"); }
    }

    private boolean enabled(String type) {
        return switch (type) { case "bus" -> buses; case "trolley" -> trolleys; default -> trams; };
    }

    private LabLivePreview.Selection vehicleSelection() {
        return new LabLivePreview.Selection(live,buses,trams,trolleys,numbers,selected,lineId,
            routes.isEmpty()?Collections.emptySet():routes.get(index).services());
    }

    private void setPositions(List<Vehicle> rows) {
        positions = LabVehicles.snapshot(positions, rows);
        // Selection belongs to the card, not to the current viewport packet.
        // Keep the last known fleet and registration identifiers if a newer
        // packet omits them, and never adopt a different service.
        if(scene==null&&selected!=null) {
            for(Vehicle v:positions)if(LabLivePreview.sameVehicle(selected,v))
                selected=LabLivePreview.mergeSelected(selected,v);
        }
        LabLivePreview.Selection selection=vehicleSelection();
        List<Vehicle> display = new ArrayList<>(positions.size());
        for(Vehicle v:positions) {
            if(scene!=null||selection.matches(v)) {
                display.add(scene==null&&LabLivePreview.sameVehicle(selected,v)?selected:v);
            }
        }
        markers.preview(selection.preview());
        markers.update(display);
        if (platform!=null && scene==null) platform.vehicles(display);
        label(scene!=null||selection.enabled()?(selection.preview()?"Транспорт маршрута · ":"Транспорт · ")+display.size()
            :"Транспорт выкл.");
        if(selected!=null&&scene==null&&!filters)card();
    }

    private void label(String text) {
        feedLabel = text;
        controls.transport(text, vehicleSelection().enabled());
        if (filters && scene == null) card();
    }

    void remember(android.graphics.PointF point) {
        if(interactive()){
            if(point!=null)holdCardCamera();
            markers.remember(map,point);
        }
    }

    private boolean tap(LatLng point) {
        if (!interactive()) return false;
        if (controls.hideResults()) return true;
        if (pickEndpoint!=0) { setEndpoint(pickEndpoint==1,point,null); return true; }
        if (platform != null && platform.pick(point)) return true;
        if (trip && (a == null || b == null)) { choose(point); return true; }
        Vehicle v = markers.hit(map, map.getProjection().toScreenLocation(point));
        if (v != null && vehicleSelection().matches(v)) {
            if(platform!=null && platform.inspectVehicle(v,v.routeId().equals(lineId)?line:null,navigating))return true;
            if (LabLivePreview.sameVehicle(selected,v) && !filters) { controls.expandPanel(); card(); return true; }
            if(platform!=null)platform.beforeTrip();
            reset();
            selected = v;
            markers.select(v.id());
            if (v.routeId().isEmpty()) { error = "Нет схемы линии"; render(); card(); }
            else requestPath();
            return true;
        }
        if (platform != null && line != null) {
            LabTransit.Stop stop = path.hitStop(map,point);
            if (stop != null) {
                holdCardCamera();
                controls.revealStop(stop);
                platform.stop(stop,line.type());
                return true;
            }
        }
        if (platform != null && (platform.tap(point) || platform.dismissPopup())) return true;
        if (filters || selected != null || lineId != null) { if(!controls.collapsePanel())dismiss(); return true; }
        return false;
    }

    void toggleTrip() {
        if (!interactive()) return;
        if (trip && !filters) { if(controls.expandPanel()) return; dismiss(); return; }
        if (!trip) reset();
        filters = false;
        trip = true;
        card();
    }

    void toggleFilters() {
        if (!interactive()) return;
        if(platform!=null&&platform.transport())return;
        if(filters){filters=false;card();return;}
        openFilterOptions();
    }

    void openFilterOptions() {
        if(!interactive())return;
        if(!filters){ filters=true; controls.expandPanel(); card(); }
    }

    boolean dismiss() {
        if (filters) { filters = false; card(); return true; }
        if (!trip && selected == null && lineId == null) return false;
        if(trip&&!navigating&&!routes.isEmpty()&&controls.collapsePanel())return true;
        Runnable callback=trip?journeyReturn:lineReturn;
        reset();
        controls.closePanel();
        if(callback!=null)callback.run();
        return true;
    }

    private void stopNavigation() {
        boolean wasNavigating=navigating;
        navigating=false;
        if(wasNavigating&&platform!=null)platform.stopNavigation();
    }

    void navigationEnded(boolean showOverview) {
        if(navigating){
            navigating=false;
            card();
            if(showOverview && interactive() && !routes.isEmpty())fit();
        }
    }

    private void reset() {
        journeyReturn=lineReturn=null;
        originRevision++;
        pickEndpoint=0;
        controls.pointPicking(null,null);
        holdCardCamera();
        cameraHeld=false;
        if (platform!=null) platform.overview(false);
        stopNavigation();
        stopPlan();
        controls.hideResults();
        filters = trip = busy = false;
        selected = null;
        lineId = lineName = null;
        initialDirection=0;
        initialStop="";
        line = null;
        directionIndex=0;
        routes = emptyList();
        originalRoutes = emptyList();
        a = b = null;
        aLabel=bLabel="";
        gpsOrigin=true;
        index = 0;
        error = "";
        markers.select(null);
        path.clear();
        setPositions(positions);
        idle();
    }

    private void choose(LatLng point) {
        originRevision++;
        if(a==null&&b==null&&platform!=null&&gpsOrigin) {
            setEndpoint(false,point,null);
            return;
        }
        if (a == null && b != null) { a = point; aLabel=endpointName(point); gpsOrigin=false; requestPath(); }
        else if (a == null) {
            a = point;
            aLabel=endpointName(point);
            path.show(null, emptyList(), a, null);
            card();
        } else {
            b = point;
            bLabel=endpointName(point);
            requestPath();
        }
    }

    private void mode(String next) {
        if (mode.equals(next)) return;
        mode = next;
        if (a != null && b != null) requestPath();
        else card();
    }

    private void stopPlan() {
        planVersion++;
        if (pathJob != null) pathJob.cancel(true);
        pathJob = null;
        router.cancel();
        lines.cancel();
    }

    private void requestPath() {
        holdCardCamera();
        controls.expandPanel();
        cameraHeld=false;
        originRevision++;
        stopNavigation();
        stopPlan();
        long ticket = planVersion;
        LatLng start = a, end = b;
        String method = mode;
        String requestedLine = selected == null ? lineId : selected.routeId();
        busy = true;
        error = "";
        index = 0;
        routes = emptyList();
        originalRoutes = emptyList();
        line = null;
        render();
        card();
        pathJob = planning.submit(() -> {
            try {
                if (requestedLine != null) {
                    LabTransit.Line result = platform == null ? lines.line(requestedLine) : platform.line(lines, requestedLine);
                    ui.post(() -> {
                        if (closed || ticket != planVersion) return;
                        line = result;
                        LineFocus focus=lineFocus(result,initialStop,initialDirection);
                        directionIndex=focus.directionIndex();
                        busy = false;
                        render();
                        card();
                        if (lineId != null && !filters) {
                            // Selection belongs to the list even when a gesture
                            // has taken control of the map during loading.
                            if(focus.stop()!=null) {
                                controls.revealStop(focus.stop());
                                if(interactive()&&!cameraHeld)focusStopAfterLayout(focus.stop());
                            }else if(interactive()&&!cameraHeld)fit();
                        }
                    });
                } else {
                    List<LabRouter.Route> result = platform != null ? platform.plan(router, method, start, end)
                        : router.plan(method, start.getLongitude(), start.getLatitude(), end.getLongitude(), end.getLatitude());
                    if (result.isEmpty()) throw new IOException("Нет подходящих маршрутов");
                    ui.post(() -> {
                        if (closed || ticket != planVersion) return;
                        originalRoutes = result;
                        routePlanVersion++;
                        routes = platform==null?result:platform.orderRoutes(result);
                        busy = false;
                        render();
                        card();
                        if (interactive() && !filters && !cameraHeld) fit();
                    });
                }
            } catch (IOException | RuntimeException e) {
                ui.post(() -> {
                    if (closed || ticket != planVersion) return;
                    Log.w(TAG, "Route request failed", e);
                    busy = false;
                    String message = e.getMessage();
                    error = message != null && message.matches("[А-ЯЁ].{1,116}") ? message
                        : "Не удалось получить маршрут. Проверьте сеть";
                    card();
                });
            }
        });
    }

    private LabTransit.Direction activeDirection() {
        return line!=null && !line.directions().isEmpty() && directionIndex<line.directions().size()
            ? line.directions().get(directionIndex) : null;
    }

    private List<LabTransit.Stop> visibleStops() {
        LabTransit.Direction direction=activeDirection();
        return direction!=null?direction.stops():line==null?emptyList():line.stops();
    }

    private void chooseDirection(int index) {
        if(line==null||index<0||index>=line.directions().size()||index==directionIndex)return;
        directionIndex=index;
        render();
        card();
        fit();
    }

    private void render() {
        if (line != null) {
            LabTransit.Direction direction=activeDirection();
            path.showLine(direction==null?line.geoJson():direction.geoJson(),visibleStops(),line.type(),
                markers.lineColor(line.type(),line.number()),line.circular());
        }
        else if (!routes.isEmpty()) {
            LabRouter.Route route = routes.get(index);
            path.show(route.geoJson(), emptyList(), a, b, route.bounds());
        } else path.show(null, emptyList(), a, b);
        setPositions(positions);
        idle();
    }

    private void holdCardCamera() {
        cameraHeld=true;
        fitGeneration++;
        if(fitInProgress && SystemClock.uptimeMillis()-fitStartedAt<500) map.cancelTransitions();
        fitInProgress=false;
    }

    void fitNavigation() {
        if(navigating && trip && !routes.isEmpty())fit();
    }

    void finishNavigation() {
        if(!navigating)return;
        reset();
        controls.closePanel();
    }

    private void focusStopAfterLayout(LabTransit.Stop stop) {
        long ticket=planVersion;
        long generation=++fitGeneration;
        // Wait for the new card to measure and respect a pan, collapse, Back
        // or change of direction between the response and the next frame.
        view.postOnAnimation(() -> view.post(() -> {
            if(!interactive() || ticket!=planVersion || generation!=fitGeneration
                    || filters || cameraHeld || controls.isCollapsed())return;
            NativeMapActivity.focusStop(map,view,new LatLng(stop.lat(),stop.lon()),controls.coveredHeight());
        }));
    }

    // Opening details is the only change in card height that may require
    // reframing. Do not recenter after a manual gesture, collapse, passive
    // refresh, or if the new rows fit without hiding either endpoint.
    private void keepJourneyVisible() {
        if(!canReframeJourney())return;
        int before=controls.coveredHeight();
        long generation=fitGeneration,ticket=planVersion;
        long wait=fitInProgress?Math.max(0,fitStartedAt+500-SystemClock.uptimeMillis()):0;
        view.postOnAnimationDelayed(()->view.post(()->{
            if(ticket!=planVersion||generation!=fitGeneration||!canReframeJourney())return;
            int after=controls.coveredHeight();
            if(after<=before)return;
            var projection=map.getProjection();
            float startY=projection.toScreenLocation(a).y;
            float endY=projection.toScreenLocation(b).y;
            if(LabPath.newlyCovered(view.getHeight(),before,after,startY,endY,
                    view.getResources().getDisplayMetrics().density))fit();
        }),wait);
    }

    private boolean canReframeJourney() {
        return interactive() && trip && !navigating && !cameraHeld && !filters && !controls.isCollapsed()
            && !routes.isEmpty() && a!=null && b!=null;
    }

    private void fit() {
        // Wait for actual card geometry. A gesture or a newer fit invalidates
        // this callback even if it was queued after a successful request.
        cameraHeld=false;
        long ticket=planVersion;
        long generation=++fitGeneration;
        view.postOnAnimation(() -> view.post(() -> {
            if(interactive()&&ticket==planVersion&&generation==fitGeneration&&!filters&&!controls.isCollapsed()){
                if (platform!=null) platform.overview(true);
                fitInProgress=true;
                fitStartedAt=SystemClock.uptimeMillis();
                path.fit(map, view.getHeight(), controls.coveredHeight());
            }
        }));
    }

    private Choice option(String title, Runnable action) { return new Choice(title, false, action); }
    private Choice type(String label, String id) {
        return new Choice(label, enabled(id) && live, () -> {
            if (!live) { buses = trolleys = trams = false; }
            switch (id) {
                case "bus" -> buses = !buses;
                case "tram" -> trams = !trams;
                default -> trolleys = !trolleys;
            }
            live = buses || trams || trolleys;
            setPositions(positions);
            viewport();
            card();
        });
    }

    private void card() {
        if (!attached || scene != null || closed) return;
        if (platform != null) platform.stateChanged();
        controls.collapseAllowed(!navigating);
        controls.lineCard(!filters&&!trip&&lineId!=null?lineId:null);
        controls.paging(!navigating && trip && !filters && routes.size()>1 ? this::swipePage : null);
        controls.transportDirections(!filters&&!trip&&line!=null ? line.directions() : emptyList(),
            directionIndex,this::chooseDirection);
        controls.transportStops(!filters&&!trip&&line!=null ? visibleStops() : emptyList(), stop -> {
            LatLng point=new LatLng(stop.lat(),stop.lon());
            holdCardCamera();
            NativeMapActivity.focusStop(map,view,point,controls.coveredHeight());
            // The classic line sheet remains visible while inspecting a stop.
            // Its row stays selected and the map focuses the stop.
            if(platform!=null&&lineId==null)platform.stop(stop,line.type());
        });
        List<Choice> actions = new ArrayList<>();
        if (filters) {
            actions.add(option(live ? "Выключить" : "Включить все", () -> {
                live = !live;
                if (live) {
                    buses = trolleys = trams = true;
                    if (!numbers.isEmpty()) {
                        numbers=Collections.emptySet();
                        setPresetColors(Collections.emptyMap());
                        prefs.edit().remove("numbers").apply();
                    }
                }
                viewport();
                card();
            }));
            if (platform != null) {
                actions.add(option("Номера и наборы", platform::presets));
                actions.add(option("Слежение", platform::watches));
            } else if (classic != null) actions.add(option("Классическая карта", classic));
            controls.showPanel(false, "Транспорт Петербурга", feedLabel
                + "\nНажмите на машину, чтобы открыть линию и остановки. Позиции могут запаздывать.",
                Arrays.asList(type("Автобусы", "bus"), type("Трамваи", "tram"), type("Троллейбусы", "trolley")), actions);
        } else if (lineId != null) {
            if (line != null) {
                if (platform == null) actions.add(option("Вся линия", this::fit));
                if (platform != null && line.directions().isEmpty()) actions.add(option("Остановки", () -> platform.stops(line)));
            } else if (!busy) actions.add(option("Повторить", this::requestPath));
            controls.showPanel(false, line == null ? lineName : line.name(), busy ? "Загружаю линию…" : line == null ? error
                : platform == null ? "Остановок на линии · " + visibleStops().size() : "", emptyList(), actions);
        } else if (selected != null) {
            String title = switch (selected.type()) {
                case "tram" -> "Трамвай "; case "trolley" -> "Троллейбус "; default -> "Автобус ";
            } + selected.number();
            List<String> info = new ArrayList<>();
            if (!selected.fleet().isEmpty()) info.add("Борт № " + selected.fleet());
            if (!selected.plate().isEmpty()) info.add("Госномер " + selected.plate());
            if (info.isEmpty()) info.add("ID " + selected.id().substring(selected.id().indexOf(':') + 1));
            String status = busy ? "Загружаю линию…" : line == null ? error : "Остановок на линии · " + visibleStops().size();
            if (line != null) actions.add(option("Вся линия", this::fit));
            if (!busy && !error.isEmpty() && !selected.routeId().isEmpty()) actions.add(option("Повторить", this::requestPath));
            boolean fresh = LabLivePreview.containsSelected(positions,selected)
                && System.currentTimeMillis() - selected.observedAt() <= 300_000;
            if (fresh) actions.add(option("К машине", () -> map.easeCamera(CameraUpdateFactory.newLatLngZoom(
                new LatLng(selected.lat(), selected.lon()), 16.2), 360)));
            if (platform != null) {
                actions.add(new Choice("Следить", true, () -> platform.watch(selected, line, directionIndex)));
                if (line != null && line.directions().isEmpty()) actions.add(option("Остановки", () -> platform.stops(line)));
            }
            String clock = java.time.Instant.ofEpochMilli(selected.observedAt()).atOffset(java.time.ZoneOffset.ofHours(3))
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
            controls.showPanel(false, title, String.join(" · ", info) + "\n" + status + "\n"
                + (fresh ? "Позиция на " + clock + " МСК · возможна задержка" : "Нет свежей позиции"),
                emptyList(), actions);
        } else if (trip) {
            controls.journeyPages(routes,index);
            controls.journeyFields(a==null?(platform!=null&&gpsOrigin?"Моё место":"Откуда"):aLabel,b==null?"Куда":bLabel,
                ()->editPoint(true),()->editPoint(false),()->pickPoint(true),()->pickPoint(false),
                platform!=null?this::myPlace:null,(a!=null&&b!=null)?this::swapPoints:null,
                a!=null&&b!=null?this::requestPath:null);
            List<Choice> modes = Arrays.asList(new Choice("Транспорт", mode.equals("transit"), () -> mode("transit")),
                new Choice("Пешком", mode.equals("walk"), () -> mode("walk")),
                new Choice("Вело", mode.equals("bike"), () -> mode("bike")));
            String title = a == null ? "Откуда" : b == null ? "Куда" : "Маршрут";
            String body = a == null ? "Нажмите на карте точку отправления."
                : b == null ? "Выберите на карте точку назначения." : busy ? "Считаю варианты…" : error;
            if (!routes.isEmpty()) {
                LabRouter.Route r = routes.get(index);
                title = r.title() + (routes.size() > 1 ? "   " + (index + 1) + "/" + routes.size() : "");
                body = r.description();
                if (routes.size() > 1 || (platform!=null && "transit".equals(mode))) {
                    if (routes.size()>1) actions.add(option("‹ Назад", () -> page(-1)));
                    if(platform!=null)actions.add(option("Все варианты",()->openAlternatives(routePlanVersion)));
                    if(routes.size()>1)actions.add(option("Далее ›", () -> page(1)));
                }
                actions.add(option("Обзор", this::fit));
            } else if (!error.isEmpty()) actions.add(option("Повторить", this::requestPath));
            if (a != null && b != null) actions.add(option("Б → А", this::swapPoints));
            if (platform != null) {
                if (a == null || b == null) {
                    actions.add(option("Поиск", platform::search));
                    actions.add(option("Моё место", this::myPlace));
                    if (b != null) body = "Выберите начало на карте или нажмите «Моё место».";
                }
                if (!routes.isEmpty()) {
                    // Store the request, never a past GPS fix as the origin.
                    LatLng start=gpsOrigin?null:a;
                    actions.add(new Choice("Сохранить", platform.journeySaved(start,b,mode),
                        () -> platform.saveJourney(start,aLabel,b,bLabel,mode)));
                    actions.add(new Choice("В путь", true, () -> {
                        if(navigating)return;
                        navigating = true;
                        controls.collapseAllowed(false);
                        controls.paging(null);
                        platform.navigate(routes.get(index), b);
                    }));
                }
                if ("transit".equals(mode)) {
                    actions.add(option("Фильтры", platform::options));
                    actions.add(option("Порядок", platform::sortOptions));
                }
            }
            if ((a != null || b != null) && routes.isEmpty())
                actions.add(option("Заново", () -> { reset(); trip = true; card(); }));
            controls.showPanel(true, title, body, modes, actions, routes.isEmpty() ? emptyList() : routes.get(index).timeline());
        } else controls.closePanel();
    }

    private void openAlternatives(long plan){
        if(platform==null||plan!=routePlanVersion||!interactive()||!trip||busy||navigating||routes.isEmpty())return;
        List<LabRouter.Route> offered=routes;
        platform.alternatives(plan,offered,index,i->{
            if(interactive()&&plan==routePlanVersion&&offered==routes&&i>=0&&i<routes.size()&&i!=index)
                page(i-index);
        },()->openAlternatives(plan));
    }

    private void swipePage(int delta) {
        if(!interactive()||navigating||routes.size()<2) return;
        int next=Math.max(0,Math.min(routes.size()-1,index+delta));
        if(next!=index)page(next-index);
    }

    private void page(int delta) {
        stopNavigation();
        if(routes.isEmpty()) return;
        index = platform==null?Math.floorMod(index + delta, routes.size()):
            Math.max(0,Math.min(routes.size()-1,index+delta));
        render();
        card();
        fit();
    }

    boolean lineSelected() { return lineId != null || selected!=null; }
    void hideLine() {
        if(lineId!=null||selected!=null) {
            // Disabling the map layer is not a Back action from the line card.
            // Keep the layers sheet open, including when this line came from search.
            reset();
            controls.closePanel();
        }
    }
    boolean liveEnabled() { return live; }
    void toggleLive(boolean on) {
        if (on && !buses && !trams && !trolleys) buses = trams = trolleys = true;
        live = on;
        setPositions(positions);
        viewport();
        card();
    }
    void vehiclesInRange(boolean visible) { markers.setInRange(visible); }
    int movingCount() { return markers.movingCount(); }
    int loadedCount() { return positions.size(); }
    int fixesCount() { return replies; }

    void prepare(String next, Runnable start, Consumer<String> failed) {
        scene = next;
        stopFeed();
        stopPlan();
        path.clear();
        markers.select(null);
        setPositions(emptyList());
        replies = 0;
        if (!"traffic".equals(scene)) { start.run(); return; }
        prepared = start;
        failure = failed;
        ui.postDelayed(deadline, 30_000);
        area = TEST_AREA;
        poll();
        long ticket = planVersion;
        pathJob = planning.submit(() -> {
            try {
                List<LabRouter.Route> choices = router.planSample(30.31794, 59.8981019, 30.335, 59.934);
                if (choices.isEmpty()) throw new IOException("Нет маршрута");
                LabRouter.Route route = choices.get(0);
                ui.post(() -> {
                    if (closed || ticket != planVersion) return;
                    sample = route;
                    path.show(sample.geoJson(), emptyList(), null, null, sample.bounds());
                    sampleReady();
                });
            } catch (IOException | RuntimeException e) {
                ui.post(() -> {
                    if (closed || ticket != planVersion) return;
                    Log.w(TAG, "Benchmark journey failed", e);
                    failSample("Не удалось загрузить маршрут для замера");
                });
            }
        });
    }

    private void sampleReady() {
        if (prepared == null || sample == null || positions.isEmpty()) return;
        ui.removeCallbacks(deadline);
        Runnable run = prepared;
        prepared = null;
        failure = null;
        run.run();
    }

    private void failSample(String message) {
        if (failure != null) failure.accept(message);
    }

    void restore() {
        if (scene == null) return;
        ui.removeCallbacks(deadline);
        scene = null;
        prepared = null;
        failure = null;
        stopFeed();
        stopPlan();
        sample = null;
        setPositions(emptyList());
        markers.select(selected == null ? null : selected.id());
        render();
        card();
        if (foreground) {
            viewport();
            if (busy) requestPath();
        }
    }
}
