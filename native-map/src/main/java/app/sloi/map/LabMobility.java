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
    private LabTransit.Line line;
    private String mode = "transit", error = "", feedLabel = "Транспорт";
    private LatLng a, b;
    private List<LabRouter.Route> routes = emptyList();
    private int index, replies;
    private String scene;
    private LabRouter.Route sample;
    private Runnable prepared;
    private Consumer<String> failure;

    LabMobility(MapView view, MapLibreMap map, LabControls controls, Runnable classic) {
        this.view = view;
        this.map = map;
        this.controls = controls;
        this.classic = classic;
        prefs = view.getContext().getSharedPreferences("vulkan-map", 0);
        live = prefs.getBoolean("live", true);
        numbers = prefs.getStringSet("numbers", Collections.emptySet());
        buses = prefs.getBoolean("buses", true);
        trams = prefs.getBoolean("trams", true);
        trolleys = prefs.getBoolean("trolleys", true);
        mode = prefs.getString("mode", "transit");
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

    void origin(LatLng start) {
        if (!interactive()) return;
        LatLng destination = trip ? b : null;
        reset();
        trip = true;
        a = start;
        b = destination;
        if (a != null && b != null) requestPath();
        else { render(); card(); }
    }

    void destination(LatLng target) {
        journey(trip ? a : null, target, mode);
    }

    void journey(LatLng start, LatLng target, String nextMode) {
        if (!interactive() || target == null) return;
        reset();
        trip = true;
        mode = "bicycle".equals(nextMode) || "bike".equals(nextMode) ? "bike" :
            "walk".equals(nextMode) ? "walk" : "transit";
        a = start;
        b = target;
        if (a == null) { render(); card(); }
        else requestPath();
    }

    private void myPlace() {
        long expected = ++originRevision;
        platform.origin(point -> {
            if (trip && expected == originRevision && !closed && point != null) origin(point);
        });
    }

    void openLine(String id, String name) {
        if (!interactive() || id == null || id.isEmpty()) return;
        reset();
        lineId = id;
        lineName = name;
        requestPath();
    }

    void routeOptionsChanged() {
        if (interactive() && trip && a != null && b != null) requestPath();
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
        Bounds next = Bounds.coverage(bounds.getLonWest(), bounds.getLatSouth(), bounds.getLonEast(), bounds.getLatNorth());
        double zoom = map.getCameraPosition().zoom;
        LabRouter.Route route = routes.isEmpty() ? null : routes.get(index);
        if (route != null && route.services().isEmpty()) {
            stopFeed();
            setPositions(emptyList());
            label(live ? "Транспорт" : "Транспорт выкл.");
            return;
        }
        if (live && selected != null && enabled(selected.type()) && zoom < 12) {
            // Overview may cover the entire city. Keep querying only around the last fix.
            next = Bounds.coverage(selected.lon() - .018, selected.lat() - .009,
                selected.lon() + .018, selected.lat() + .009);
        } else if (route != null && zoom < 12 && next != null) {
            // Stay near the trip when the full route is visible. Don't fetch the whole city.
            LabRouter.Bounds r = route.bounds();
            double x = (r.west() + r.east()) * .5, y = (r.south() + r.north()) * .5;
            next = Bounds.coverage(Math.max(x - .08, r.west() - .015), Math.max(y - .04, r.south() - .008),
                Math.min(x + .08, r.east() + .015), Math.min(y + .04, r.north() + .008));
        }
        if (!live || next == null || (selected == null && route == null && lineId == null && zoom < 12) || zoom < 9) {
            stopFeed();
            setPositions(emptyList());
            label(!live ? "Транспорт выкл." : next == null ? "Вне Петербурга" : "Приблизьте карту");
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
        if (positions.isEmpty()) label("Транспорт…");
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

    private void setPositions(List<Vehicle> rows) {
        positions = rows;
        List<Vehicle> display = new ArrayList<>(rows.size());
        for (Vehicle v : rows) {
            if (scene != null || (enabled(v.type()) && matches(v))) display.add(v);
            if (scene == null && selected != null && v.id().equals(selected.id())
                && selected.routeId().equals(v.routeId()) && v.observedAt() >= selected.observedAt()) selected = v;
        }
        markers.update(display);
        label(live ? "Транспорт · " + display.size() : "Транспорт выкл.");
        if (selected != null && scene == null && !filters) card();
    }

    private boolean matches(Vehicle v) {
        if (selected != null) return selected.routeId().isEmpty() ? selected.id().equals(v.id())
            : selected.routeId().equals(v.routeId()) && selected.type().equals(v.type());
        if (lineId != null) return lineId.equals(v.routeId());
        return routes.isEmpty() ? (numbers.isEmpty() || numbers.contains(v.number().toUpperCase(java.util.Locale.ROOT))
                || numbers.contains(v.type() + ":" + v.number().toUpperCase(java.util.Locale.ROOT)))
            : routes.get(index).services().contains(v.type() + ":" + v.number());
    }

    private void label(String text) {
        feedLabel = text;
        controls.transport(text, live);
        if (filters && scene == null) card();
    }

    private boolean tap(LatLng point) {
        if (!interactive()) return false;
        if (controls.hideResults()) return true;
        if (platform != null && platform.pick(point)) return true;
        if (trip && (a == null || b == null)) { choose(point); return true; }
        String id = markers.hit(map, map.getProjection().toScreenLocation(point));
        if (id != null) {
            for (Vehicle v : positions) if (id.equals(v.id())) {
                reset();
                selected = v;
                markers.select(id);
                if (v.routeId().isEmpty()) { error = "Нет схемы линии"; card(); }
                else requestPath();
                return true;
            }
        }
        if (platform != null && platform.tap(point)) return true;
        if (filters || selected != null || lineId != null) { dismiss(); return true; }
        return false;
    }

    void toggleTrip() {
        if (!interactive()) return;
        if (trip && !filters) { dismiss(); return; }
        if (!trip) reset();
        filters = false;
        trip = true;
        card();
    }

    void toggleFilters() {
        if (!interactive()) return;
        filters = !filters;
        card();
    }

    boolean dismiss() {
        if (filters) { filters = false; card(); return true; }
        if (!trip && selected == null && lineId == null) return false;
        reset();
        controls.closePanel();
        return true;
    }

    private void stopNavigation() {
        if (navigating && platform != null) platform.stopNavigation();
        navigating = false;
    }

    private void reset() {
        originRevision++;
        if (platform!=null) platform.overview(false);
        stopNavigation();
        stopPlan();
        controls.hideResults();
        filters = trip = busy = false;
        selected = null;
        lineId = lineName = null;
        line = null;
        routes = emptyList();
        a = b = null;
        index = 0;
        error = "";
        markers.select(null);
        path.clear();
        setPositions(positions);
        idle();
    }

    private void choose(LatLng point) {
        originRevision++;
        if (a == null && b != null) { a = point; requestPath(); }
        else if (a == null) {
            a = point;
            path.show(null, emptyList(), a, null);
            card();
        } else {
            b = point;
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
                        busy = false;
                        render();
                        card();
                        if (lineId != null && interactive() && !filters) fit();
                    });
                } else {
                    List<LabRouter.Route> result = platform != null ? platform.plan(router, method, start, end)
                        : router.plan(method, start.getLongitude(), start.getLatitude(), end.getLongitude(), end.getLatitude());
                    if (result.isEmpty()) throw new IOException("Нет подходящих маршрутов");
                    ui.post(() -> {
                        if (closed || ticket != planVersion) return;
                        routes = result;
                        busy = false;
                        render();
                        card();
                        if (interactive() && !filters) fit();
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

    private void render() {
        if (line != null) path.show(line.geoJson(), line.stops(), null, null);
        else if (!routes.isEmpty()) {
            LabRouter.Route route = routes.get(index);
            path.show(route.geoJson(), emptyList(), a, b, route.bounds());
        } else path.show(null, emptyList(), a, b);
        setPositions(positions);
        idle();
    }

    private void fit() {
        // Wait for the card's real height, including wrapping and the system navigation inset.
        long ticket = planVersion;
        view.postOnAnimation(() -> view.post(() -> {
            if (interactive() && ticket == planVersion && !filters) {
                if (platform!=null) platform.overview(true);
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
                actions.add(option("Вся линия", this::fit));
                if (platform != null) actions.add(option("Остановки", () -> platform.stops(line)));
            } else if (!busy) actions.add(option("Повторить", this::requestPath));
            controls.showPanel(false, lineName, busy ? "Загружаю линию…" : line == null ? error
                : "Остановок на линии · " + line.stops().size(), emptyList(), actions);
        } else if (selected != null) {
            String title = switch (selected.type()) {
                case "tram" -> "Трамвай "; case "trolley" -> "Троллейбус "; default -> "Автобус ";
            } + selected.number();
            List<String> info = new ArrayList<>();
            if (!selected.fleet().isEmpty()) info.add("Борт № " + selected.fleet());
            if (!selected.plate().isEmpty()) info.add("Госномер " + selected.plate());
            if (info.isEmpty()) info.add("ID " + selected.id().substring(selected.id().indexOf(':') + 1));
            String status = busy ? "Загружаю линию…" : line == null ? error : "Остановок на линии · " + line.stops().size();
            if (line != null) actions.add(option("Вся линия", this::fit));
            if (!busy && !error.isEmpty() && !selected.routeId().isEmpty()) actions.add(option("Повторить", this::requestPath));
            boolean fresh = live && enabled(selected.type()) && positions.contains(selected)
                && System.currentTimeMillis() - selected.observedAt() <= 300_000;
            if (fresh) actions.add(option("К машине", () -> map.easeCamera(CameraUpdateFactory.newLatLngZoom(
                new LatLng(selected.lat(), selected.lon()), 16.2), 360)));
            if (platform != null) {
                actions.add(new Choice("Следить", true, () -> platform.watch(selected, line == null ? emptyList() : line.stops())));
                if (line != null) actions.add(option("Остановки", () -> platform.stops(line)));
            }
            String clock = java.time.Instant.ofEpochMilli(selected.observedAt()).atOffset(java.time.ZoneOffset.ofHours(3))
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
            controls.showPanel(false, title, String.join(" · ", info) + "\n" + status + "\n"
                + (fresh ? "Позиция на " + clock + " МСК · возможна задержка" : "Нет свежей позиции"),
                emptyList(), actions);
        } else if (trip) {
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
                if (routes.size() > 1) {
                    actions.add(option("‹ Назад", () -> page(-1)));
                    if (platform!=null) actions.add(option("Все варианты",()->{
                        List<LabRouter.Route> offered=routes;
                        platform.alternatives(offered,index,i->{
                            if (interactive() && offered==routes && i>=0 && i<routes.size() && i!=index) page(i-index);
                        });
                    }));
                    actions.add(option("Далее ›", () -> page(1)));
                }
                actions.add(option("Обзор", this::fit));
            } else if (!error.isEmpty()) actions.add(option("Повторить", this::requestPath));
            if (a != null && b != null) actions.add(option("Б → А", () -> { LatLng tmp = a; a = b; b = tmp; requestPath(); }));
            if (platform != null) {
                if (a == null || b == null) {
                    actions.add(option("Поиск", platform::search));
                    actions.add(option("Моё место", this::myPlace));
                    if (b != null) body = "Выберите начало на карте или нажмите «Моё место».";
                }
                if (!routes.isEmpty()) {
                    actions.add(option("Сохранить", () -> platform.saveJourney(a, b, mode)));
                    actions.add(new Choice("В путь", true, () -> {
                        navigating = true;
                        platform.navigate(routes.get(index), b);
                    }));
                }
                if (a != null && b != null) actions.add(option("Фильтры", platform::options));
            }
            if ((a != null || b != null) && routes.isEmpty())
                actions.add(option("Заново", () -> { reset(); trip = true; card(); }));
            controls.showPanel(true, title, body, modes, actions, routes.isEmpty() ? emptyList() : routes.get(index).timeline());
        } else controls.closePanel();
    }

    private void page(int delta) {
        stopNavigation();
        index = Math.floorMod(index + delta, routes.size());
        render();
        card();
        fit();
    }

    boolean lineSelected() { return lineId != null || selected!=null; }
    boolean liveEnabled() { return live; }
    void toggleLive(boolean on) {
        if (on && !buses && !trams && !trolleys) buses = trams = trolleys = true;
        live = on;
        viewport();
        card();
    }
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
