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
        buses = prefs.getBoolean("buses", true);
        trams = prefs.getBoolean("trams", true);
        trolleys = prefs.getBoolean("trolleys", true);
        mode = prefs.getString("mode", "transit");
        router = new LabRouter(view.getContext().getAssets());
        markers = new LabVehicles(view.getContext());
        path = new LabPath(view.getResources().getDisplayMetrics().density);
        map.addOnMapClickListener(this::tap);
        map.addOnMapLongClickListener(point -> {
            if (!interactive()) return false;
            reset();
            trip = true;
            choose(point);
            return true;
        });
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
        if (!live || next == null || (selected == null && route == null && zoom < 12)) {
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
        return routes.isEmpty() || routes.get(index).services().contains(v.type() + ":" + v.number());
    }

    private void label(String text) {
        feedLabel = text;
        controls.transport(text, live);
        if (filters && scene == null) card();
    }

    private boolean tap(LatLng point) {
        if (!interactive()) return false;
        if (controls.hideResults()) return true;
        if (trip && b == null) { choose(point); return true; }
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
        if (filters || selected != null) { dismiss(); return true; }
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
        if (!trip && selected == null) return false;
        reset();
        controls.closePanel();
        return true;
    }

    private void reset() {
        stopPlan();
        controls.hideResults();
        filters = trip = busy = false;
        selected = null;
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
        if (a == null) {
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
        if (b != null) requestPath();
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
        stopPlan();
        long ticket = planVersion;
        LatLng start = a, end = b;
        String method = mode;
        Vehicle vehicle = selected;
        busy = true;
        error = "";
        index = 0;
        routes = emptyList();
        line = null;
        render();
        card();
        pathJob = planning.submit(() -> {
            try {
                if (vehicle != null) {
                    LabTransit.Line result = lines.line(vehicle.routeId());
                    ui.post(() -> {
                        if (closed || ticket != planVersion) return;
                        line = result;
                        busy = false;
                        render();
                        card();
                    });
                } else {
                    List<LabRouter.Route> result = router.plan(method, start.getLongitude(), start.getLatitude(),
                        end.getLongitude(), end.getLatitude());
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
            if (interactive() && ticket == planVersion && !filters)
                path.fit(map, view.getHeight(), controls.coveredHeight());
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
        List<Choice> actions = new ArrayList<>();
        if (filters) {
            actions.add(option(live ? "Выключить" : "Включить все", () -> {
                live = !live;
                if (live) buses = trolleys = trams = true;
                viewport();
                card();
            }));
            if (classic != null) actions.add(option("Классическая карта", classic));
            controls.showPanel(false, "Транспорт Петербурга", feedLabel
                + "\nНажмите на машину, чтобы открыть линию и остановки. Позиции могут запаздывать.",
                Arrays.asList(type("Автобусы", "bus"), type("Трамваи", "tram"), type("Троллейбусы", "trolley")), actions);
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
                    actions.add(option("Далее ›", () -> page(1)));
                }
                actions.add(option("Обзор", this::fit));
            } else if (!error.isEmpty()) actions.add(option("Повторить", this::requestPath));
            if (b != null) actions.add(option("Б → А", () -> { LatLng tmp = a; a = b; b = tmp; requestPath(); }));
            if (a != null && routes.size() < 2) actions.add(option("Заново", () -> { reset(); trip = true; card(); }));
            controls.showPanel(true, title, body, modes, actions, routes.isEmpty() ? emptyList() : routes.get(index).timeline());
        } else controls.closePanel();
    }

    private void page(int delta) {
        index = Math.floorMod(index + delta, routes.size());
        render();
        card();
        fit();
    }

    boolean liveEnabled() { return live; }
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
