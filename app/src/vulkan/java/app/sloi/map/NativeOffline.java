package app.sloi.map;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Shares the installed data and graph indexes with the classic map. UI calls use the main thread. */
final class NativeOffline {
    static final int IMPORT_CITY = 1821, IMPORT_TRANSIT = 1822;
    private final Activity activity;
    private final MapLibreMap map;
    private static final Pattern LOCAL_TILE = Pattern.compile("p-[a-f0-9]{32}/(tilejson\\.json|tiles/[0-9]{1,2}/[0-9]{1,6}/[0-9]{1,6}\\.pbf)");
    private final ConnectivityManager network;
    private final ConnectivityManager.NetworkCallback networkCallback;
    private volatile boolean online = true;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = background("sloi-native-offline");
    private final ExecutorService transitWorker = background("sloi-native-transit-pack");
    private final OfflineBasemapStore basemap;
    private final TransitPackStore transit;
    private final OfflineRouteStore routes;
    private final NativeOfflineTransit localTransit;
    private final NativeOfflineMetro metro;
    private final NativeOfflineConnections connections;
    private volatile boolean closed, mapReady, transitReady;
    private volatile List<Area> areas = Collections.emptyList();
    private volatile String sourceUrl = OfflineBasemapStore.METADATA_URL;
    private volatile CityArea cityArea;
    private volatile Core core;
    private final Future<Core> coreFuture;
    private java.util.function.BiConsumer<OfflinePlaceStore, TransitPackStore> placesReady;
    private Runnable mapChanged;
    private Runnable buildingsChanged;
    private String forceUrl;
    private boolean cityFallback;
    private final Set<String> failedSources = new HashSet<>();
    private Future<?> task, transitTask;
    private volatile CancellationSignal document, transitDocument;
    private volatile long generation, transitGeneration;
    private String status = "Чтение сохранённых данных…", transitStatus = "Чтение каталога…";
    private NativeOfflineScreen menu;
    private volatile JSONObject cityCatalog, indexSnapshot;
    private boolean mapWorking = true, transitWorking = true, mapDeleting, transitDeleting;
    private long mapDone, mapTotal, transitDone, transitTotal;
    private Section section = Section.INDEX;
    enum Section { AREA, CITY, INDEX }
    record ScreenState(boolean mapReady, boolean transitReady, boolean online,
            boolean mapWorking, boolean transitWorking, boolean mapDeleting, boolean transitDeleting, Section section, String status,
            String transitStatus, long mapDone, long mapTotal, long transitDone, long transitTotal,
            List<Area> areas, JSONObject city, JSONObject indexes, JSONObject transit,
            boolean manualSource, String coverage) {}
    private volatile long lastProgress, lastTransitProgress;

    record Area(String id, String name, OfflineBasemapStore.Bounds bounds, String url, long size,
            OfflineBasemapStore.Bounds[] tiles, File directory) {}
    record CityArea(JSONObject record, OfflineBasemapStore.Bounds bounds, String url) {}
    private record Core(CityPackStore cities, OfflinePlaceStore places, CityStreetStore streets, OfflineCityIndexes indexes) {
        void close() {
            indexes.cancel();
            cities.close();
            places.close();
            streets.close();
        }
    }
    @FunctionalInterface private interface Job { void run(long token, Progress progress) throws IOException; }
    @FunctionalInterface private interface Progress { void update(String phase, long done, long total); }

    NativeOffline(Activity activity, MapLibreMap map) {
        this.activity = activity;
        this.map = map;
        network = (ConnectivityManager) activity.getSystemService(Context.CONNECTIVITY_SERVICE);
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network active) { networkChanged(); }
            @Override public void onLost(Network lost) { networkChanged(); }
        };
        if (network != null) try { network.registerDefaultNetworkCallback(networkCallback); }
        catch (RuntimeException unavailable) { /* The map request handles network failure as well. */ }
        File directory = activity.getFilesDir();
        basemap = new OfflineBasemapStore(directory, worker);
        routes = new OfflineRouteStore(directory);
        transit = new TransitPackStore(directory);
        localTransit = new NativeOfflineTransit(transit, routes);
        metro = new NativeOfflineMetro(activity.getAssets(), routes);
        connections = new NativeOfflineConnections(localTransit, metro, routes);
        worker.execute(() -> {
            networkChanged();
            try { readMaps(); }
            catch (RuntimeException invalid) {
                mapReady = true;
                main.post(() -> { if (!closed) cameraIdle(); });
            }
        });
        coreFuture = worker.submit(() -> recoverCity(directory));
        task = worker.submit(() -> {
            try {
                prepareIndexes(0);
                finish(false, 0, "Готово");
            } catch (RuntimeException problem) { finish(false, 0, "Не удалось прочитать данные"); }
        });
        transitTask = transitWorker.submit(() -> {
            transit.restore();
            transitReady = true;
            finish(true, 0, "Готово");
        });
    }

    private static ExecutorService background(String name) {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, name);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
    }

    private Core recoverCity(File directory) {
        CityPackStore cities = null;
        OfflinePlaceStore places = null;
        CityStreetStore streets = null;
        boolean installed = false;
        try {
            if (closed || Thread.currentThread().isInterrupted()) return null;
            cities = new CityPackStore(directory);
            if (closed || Thread.currentThread().isInterrupted()) return null;
            places = new OfflinePlaceStore(directory);
            if (closed || Thread.currentThread().isInterrupted()) return null;
            streets = new CityStreetStore(directory, () -> activity.getAssets().open("vendor/neva.gpb"));
            Core prepared = new Core(cities, places, streets, new OfflineCityIndexes(places, streets, routes));
            synchronized (this) {
                installed = !closed;
                if (installed) core = prepared;
            }
            if (!installed) return null;
            main.post(this::notifyPlaces);
            return prepared;
        } finally {
            if (!installed) {
                if (cities != null) cities.close();
                if (places != null) places.close();
                if (streets != null) streets.close();
            }
        }
    }

    OfflineBasemapStore basemap() { return basemap; }
    /** Used by the shadow worker; none of the camera callbacks waits on recovery. */
    CityPackStore cities() {
        try {
            Core prepared = Looper.myLooper() == Looper.getMainLooper() ? core : coreFuture.get();
            return prepared == null ? null : prepared.cities;
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception invalid) { return null; }
    }
    OfflinePlaceStore places() { Core prepared = core; return prepared == null ? null : prepared.places; }
    TransitPackStore transit() { return transit; }
    OfflineRouteStore routes() { return routes; }

    String sourceUrl() { return sourceUrl; }
    void setMapChanged(Runnable callback) { mapChanged = callback; }
    void setBuildingsChanged(Runnable callback) { buildingsChanged = callback; }

    private void localGeometryChanged() {
        if (closed) return;
        cameraIdle();
        // Installing a city pack can change the solver's geometry even if the
        // base map continues using the very same online tile source.
        if (buildingsChanged != null) buildingsChanged.run();
    }
    void setPlacesReady(java.util.function.BiConsumer<OfflinePlaceStore, TransitPackStore> callback) {
        placesReady = callback;
        if (core == null) callback.accept(null, transit);
        notifyPlaces();
    }
    private void notifyPlaces() {
        if (closed || placesReady == null || core == null) return;
        placesReady.accept(core.places, transit);
        placesReady = null;
    }

    private void networkChanged() {
        boolean connected = network != null && network.getActiveNetwork() != null;
        if (connected == online) return;
        online = connected;
        main.post(() -> {
            if (closed) return;
            if (online) { cityFallback = false; failedSources.clear(); }
            cameraIdle();
            refreshMenu();
        });
    }

    void cameraIdle() {
        if (closed || !mapReady) return;
        LatLngBounds view = map.getProjection().getVisibleRegion().latLngBounds;
        var camera = map.getCameraPosition();
        if (camera.target == null) return;
        OfflineBasemapStore.Bounds visible = bounds(view);
        CityArea city = cityArea;
        if (forceUrl != null && !validForced(city)) forceUrl = null;
        applySource(forceUrl != null ? forceUrl : chooseSource(areas,city,visible,camera.zoom,
            camera.target.getLongitude(), camera.target.getLatitude(), sourceUrl,!online || cityFallback,failedSources));
    }

    static String chooseSource(List<Area> areas, CityArea city, OfflineBasemapStore.Bounds visible,
            double zoom, double lon, double lat, String current, boolean offline, Set<String> failed) {
        int tileZoom = Math.max(0, Math.min(OfflineBasemapStore.MAX_ZOOM, (int)Math.floor(zoom)));
        Area match = null;
        var centre = new OfflineBasemapStore.Bounds(lon,lat,lon,lat);
        boolean centred = false;
        double nearest = 0;
        for (Area area : areas) {
            if (failed.contains(area.url)) continue;
            OfflineBasemapStore.Bounds coverage = area.tiles[tileZoom];
            if (coverage.covers(visible)) {
                if (nearest != Double.POSITIVE_INFINITY || area.url.equals(current)) match = area;
                nearest = Double.POSITIVE_INFINITY;
                if (area.url.equals(current)) break;
                continue;
            }
            double overlap = Math.max(0, Math.min(coverage.east, visible.east) - Math.max(coverage.west, visible.west))
                * Math.max(0, Math.min(coverage.north, visible.north) - Math.max(coverage.south, visible.south));
            boolean atCentre = coverage.covers(centre);
            if (nearest != Double.POSITIVE_INFINITY && overlap > 0
                    && (atCentre != centred ? atCentre : overlap > nearest)) {
                nearest = overlap;
                match = area;
                centred = atCentre;
            }
        }
        if (match != null && nearest == Double.POSITIVE_INFINITY) return match.url;
        if (offline && zoom >= 8 && city != null && !failed.contains(city.url) && cityContains(city.bounds, visible)
                && (!centred || city.bounds.covers(centre)))
            return city.url;
        if (offline && match != null) return match.url;
        return OfflineBasemapStore.METADATA_URL;
    }

    private boolean validForced(CityArea city) {
        if (city != null && forceUrl.equals(city.url)) return true;
        for (Area area : areas) if (forceUrl.equals(area.url)) return true;
        return false;
    }

    /** Called on a genuine map load failure; permit the downloaded street map as a fallback. */
    void fallback() {
        if (closed || !failedSources.add(sourceUrl)) return;
        if (sourceUrl.equals(forceUrl)) forceUrl = null;
        cityFallback = true;
        cameraIdle();
    }

    boolean isStreetMap() { return sourceUrl.startsWith(OfflineBasemapStore.ORIGIN + "/city-map/"); }

    private void applySource(String chosen) {
        if (chosen.equals(sourceUrl)) return;
        sourceUrl = chosen;
        if (mapChanged != null) mapChanged.run();
    }

    private static OfflineBasemapStore.Bounds bounds(LatLngBounds b) {
        return new OfflineBasemapStore.Bounds(b.getLonWest(), b.getLatSouth(), b.getLonEast(), b.getLatNorth());
    }

    private static double latitude(int row, int width) {
        return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2d * row / width))));
    }

    static OfflineBasemapStore.Bounds tileBounds(OfflineBasemapStore.Bounds area, double zoom) {
        int width = 1 << Math.max(0, Math.min(OfflineBasemapStore.MAX_ZOOM, (int) Math.floor(zoom)));
        int west = tileX(area.west, width), east = tileX(area.east, width);
        int north = tileY(area.north, width), south = tileY(area.south, width);
        return new OfflineBasemapStore.Bounds(west * 360d / width - 180, latitude(south + 1, width),
            (east + 1) * 360d / width - 180, latitude(north, width));
    }

    private static int tileX(double lon, int width) {
        return Math.max(0, Math.min(width - 1, (int) Math.floor((lon + 180) / 360 * width)));
    }

    private static int tileY(double lat, int width) {
        double rad = Math.toRadians(lat);
        return Math.max(0, Math.min(width - 1,
            (int) Math.floor((1 - Math.log(Math.tan(rad) + 1 / Math.cos(rad)) / Math.PI) * width / 2)));
    }

    private static boolean cityContains(OfflineBasemapStore.Bounds city, OfflineBasemapStore.Bounds view) {
        return city != null && view.west < city.east && view.east > city.west && view.south < city.north && view.north > city.south;
    }

    private void readMaps() {
        List<Area> items = new ArrayList<>();
        JSONObject inventory = basemap.record();
        JSONArray saved = inventory == null ? null : inventory.optJSONArray("areas");
        if (saved != null) for (int i = 0; i < saved.length(); i++) {
            JSONObject item = saved.optJSONObject(i);
            if (item == null) continue;
            try {
                String id = item.getString("id");
                if (!"installed".equals(item.optString("status")) || !id.matches("p-[a-f0-9]{32}")) continue;
                OfflineBasemapStore.Bounds bounds = OfflineBasemapStore.Bounds.parse(item.getJSONArray("bounds"));
                File root = basemap.directory().getCanonicalFile();
                File expected = new File(root,id);
                File directory = expected.getCanonicalFile();
                if (!directory.equals(expected)) continue;
                OfflineBasemapStore.Bounds[] tiles = new OfflineBasemapStore.Bounds[OfflineBasemapStore.MAX_ZOOM+1];
                for (int z=0; z<tiles.length; z++) tiles[z] = tileBounds(bounds,z);
                items.add(new Area(id, item.optString("name", "Область карты"), bounds,
                    OfflineBasemapStore.ORIGIN + "/basemap/" + id + "/tilejson.json", item.optLong("bytes"),
                    tiles, directory));
            } catch (Exception ignored) { /* Individual invalid regions are excluded. */ }
        }
        areas = Collections.unmodifiableList(items);
        mapReady = true;
        main.post(() -> { if (!closed) { localGeometryChanged(); refreshMenu(); } });
    }

    private void prepareIndexes(long token) {
        Core prepared = core;
        if (prepared == null) throw new IllegalStateException("Не удалось открыть пакет города");
        refreshCatalog();
        prepared.indexes.prepare(prepared.cities.installedSearchSources(), () -> !closed && token == generation && !Thread.currentThread().isInterrupted(), immediate -> {
            if (immediate) {
                indexSnapshot = prepared.indexes.describe();
                cacheCityRecord(prepared.streets.record());
                main.post(() -> { if (!closed) { localGeometryChanged(); refreshMenu(); } });
            }
            progress(false, token, "indexing", 0, 0);
        });
        cacheCityRecord(prepared.streets.record());
        main.post(this::localGeometryChanged);
    }

    private void cacheCityRecord(JSONObject record) {
        OfflineBasemapStore.Bounds bounds = null;
        if (record != null) try {
            bounds = OfflineBasemapStore.Bounds.parse(record.getJSONArray("bounds"));
        } catch (Exception invalid) { record = null; }
        cityArea = record == null ? null : new CityArea(record,bounds,record.optString("tileJsonUrl"));
    }

    /** Handles only the two local resource namespaces. All ordinary API calls keep their network path. */
    Response intercept(Interceptor.Chain chain) throws IOException {
        HttpUrl address = chain.request().url();
        if (!address.isHttps() || !"appassets.androidplatform.net".equals(address.host()) || address.port() != 443)
            return null;
        String path = address.encodedPath();
        boolean localMap = path.startsWith("/basemap/"), cityMap = path.startsWith("/city-map/");
        if (!localMap && !cityMap) return null;
        byte[] bytes = null;
        if (!closed && "GET".equals(chain.request().method()) && address.query() == null) {
            if (localMap) {
                String key = path.substring("/basemap/".length());
                if (LOCAL_TILE.matcher(key).matches()) {
                    for (Area area : areas) if (key.startsWith(area.id + "/")) {
                        File file = new File(area.directory, key.substring(area.id.length()+1)).getCanonicalFile();
                        if (file.getPath().startsWith(area.directory.getPath()+File.separator) && file.isFile()) {
                            try {
                                FileInputStream in = new FileInputStream(file);
                                long length;
                                try { length = in.getChannel().size(); }
                                catch (IOException failure) { in.close(); throw failure; }
                                if (length >= 0 && length <= 4 * 1024 * 1024) {
                                    okio.BufferedSource input = okio.Okio.buffer(okio.Okio.source(in));
                                    MediaType type = MediaType.get(path.endsWith(".pbf") ? "application/x-protobuf" : "application/json");
                                    return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                                        .code(200).message("OK").header("Cache-Control","no-store")
                                        .body(ResponseBody.create(input,type,length)).build();
                                }
                                in.close();
                            } catch (java.io.FileNotFoundException gone) { /* Deleted after selection. */ }
                        }
                        break;
                    }
                }
            } else {
                Core prepared = core;
                try (InputStream in = prepared == null ? null : prepared.streets.open(path.substring("/city-map/".length()))) {
                    if (in != null) bytes = read(in, 4 * 1024 * 1024);
                }
            }
            // Native caches missing tiles as well. An area deletion or failed lookup
            // must never return another source revision in the same namespace.
        }
        boolean found = bytes != null;
        String mime = found ? path.endsWith(".pbf") ? "application/x-protobuf" : "application/json" : "text/plain";
        return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(found ? 200 : 404).message(found ? "OK" : "Not Found")
            .header("Cache-Control", "no-store").body(ResponseBody.create(found ? bytes : new byte[0], MediaType.get(mime))).build();
    }

    static byte[] read(InputStream stream, int limit) throws IOException {
        try (ByteArrayOutputStream result = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16384];
            for (int count; (count = stream.read(buffer)) != -1;) {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                if (count > limit - result.size()) throw new IOException("Файл слишком большой");
                result.write(buffer, 0, count);
            }
            return result.toByteArray();
        }
    }

    List<LabRouter.Route> plan(String mode, double lonA, double latA, double lonB, double latB) throws IOException {
        if ("transit".equals(mode)) {
            LabRouter.Point from = new LabRouter.Point(lonA, latA), to = new LabRouter.Point(lonB, latB);
            List<LabRouter.Route> result = new ArrayList<>();
            IOException failure = null;
            try { result.addAll(metro.plan(from, to)); }
            catch (java.io.InterruptedIOException cancelled) { throw cancelled; }
            catch (IOException error) { failure = error; }
            try { result.addAll(localTransit.plan(lonA, latA, lonB, latB)); }
            catch (java.io.InterruptedIOException cancelled) { throw cancelled; }
            catch (IOException error) { failure = error; }
            try { result.addAll(connections.plan(from, to)); }
            catch (java.io.InterruptedIOException cancelled) { throw cancelled; }
            catch (IOException error) { if (failure == null) failure = error; }
            if (result.isEmpty()) throw failure == null ? new IOException("Офлайн-маршрут не найден") : failure;
            result.sort(java.util.Comparator.comparingDouble(NativeOfflineTransit::seconds));
            return result;
        }
        return NativeOfflineRoads.plan(routes, mode, lonA, latA, lonB, latB);
    }

    void menu() { menu(() -> {}); }

    void menu(Runnable back) {
        if (closed || activity.isFinishing()) return;
        if (menu != null) menu.dismiss();
        OfflineBasemapStore.Bounds visible = bounds(map.getProjection().getVisibleRegion().latLngBounds);
        menu = new NativeOfflineScreen(activity, this, visible, back);
        menu.show();
        refreshMenu();
    }

    void dismissMenu(NativeOfflineScreen screen) {
        if (menu == screen) menu = null;
    }

    private void refreshMenu() {
        if (closed || menu == null) return;
        menu.render(new ScreenState(mapReady, transitReady, online, mapWorking, transitWorking,
            mapDeleting, transitDeleting, section, status, transitStatus, mapDone, mapTotal, transitDone, transitTotal,
            areas, cityCatalog, indexSnapshot, transit.record(), forceUrl != null || cityFallback,
            coverage(menu.visible())));
    }

    private String coverage(OfflineBasemapStore.Bounds visible) {
        if (cityArea != null && cityArea.url.equals(sourceUrl)) return "Улицы из пакета города";
        if (areas.isEmpty()) return "";
        int zoom = Math.max(0, Math.min(OfflineBasemapStore.MAX_ZOOM, (int) Math.floor(map.getCameraPosition().zoom)));
        for (Area area : areas) if (area.tiles[zoom].covers(visible))
            return areas.size() > 1 ? "На экране · " + area.name : "В сохранённой области";
        for (Area area : areas) if (cityContains(area.tiles[zoom], visible)) return "На границе сохранённой области";
        return "Вне сохранённой области";
    }

    void automaticSource() {
        forceUrl = null; cityFallback = false; failedSources.clear(); cameraIdle(); refreshMenu();
    }

    void openArea(Area area) {
        if (menu != null) menu.dismiss();
        forceUrl = area.url;
        failedSources.remove(forceUrl);
        applySource(area.url);
        try { focus(area.bounds.json()); } catch (JSONException ignored) {}
    }

    void openCity() {
        CityArea city = cityArea;
        if (city == null) return;
        if (menu != null) menu.dismiss();
        forceUrl = city.url;
        failedSources.remove(forceUrl);
        applySource(forceUrl);
        focus(city.record.optJSONArray("bounds"));
    }

    void updateArea(Area area) {
        start(false, Section.AREA, (token, progress) -> {
            basemap.download(new OfflineBasemapStore.Request(UUID.randomUUID().toString(), area.name, area.bounds, true, area.id),
                progress::update);
            readMaps();
            main.post(() -> { forceUrl = null; cameraIdle(); });
        });
    }

    void removeArea(Area area) {
        start(false, Section.AREA, true, (token, progress) -> {
            basemap.deleteArea(area.id);
            readMaps();
            main.post(() -> { forceUrl = null; cameraIdle(); });
        });
    }

    private void focus(JSONArray bounds) {
        if (bounds == null) return;
        try {
            OfflineBasemapStore.Bounds b = OfflineBasemapStore.Bounds.parse(bounds);
            map.easeCamera(CameraUpdateFactory.newLatLngBounds(LatLngBounds.from(b.north, b.east, b.south, b.west), 40), 400);
        } catch (Exception ignored) {}
    }

    void downloadArea(String entered, OfflineBasemapStore.Bounds visible) {
        String name = entered.trim();
        if (name.isEmpty()) {
            int index = 1;
            Set<String> names = new HashSet<>();
            for (Area area : areas) names.add(area.name);
            while (names.contains("Область " + index)) index++;
            name = "Область " + index;
        }
        String areaName = name.substring(0, Math.min(name.length(), 52));
        start(false, Section.AREA, (token, progress) -> {
            basemap.download(new OfflineBasemapStore.Request(UUID.randomUUID().toString(), areaName, visible, true, null),
                progress::update);
            readMaps();
        });
    }

    void downloadCity() {
        start(false, Section.CITY, (token, p) -> {
            if (core == null) throw new IOException("Пакет города пока недоступен");
            core.cities.download(CityPackStore.ID, p::update);
            prepareIndexes(token);
        });
    }

    void prepareCity() { start(false, Section.INDEX, (token, p) -> prepareIndexes(token)); }

    void removeCity(boolean installed) {
        start(false, Section.CITY, true, (token, p) -> {
            if (core == null) throw new IOException("Пакет города пока недоступен");
            if (!installed) { core.cities.cancelDownload(CityPackStore.ID); return; }
            core.cities.delete(CityPackStore.ID);
            prepareIndexes(token);
            main.post(() -> { forceUrl = null; cameraIdle(); });
        });
    }

    void downloadTransit() { start(true, Section.CITY, (token, p) -> transit.download(p::update)); }
    void removeTransit() { start(true, Section.CITY, true, (token, p) -> transit.delete()); }

    void openDocument(boolean transport) {
        if (closed || busy(transport ? transitTask : task)) { notice("Дождитесь завершения текущей операции"); return; }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, transport
            ? new String[]{"application/zip", "application/octet-stream", "application/x-zip-compressed"}
            : new String[]{"application/zip", "application/octet-stream", "application/geopackage+sqlite3", "application/x-sqlite3"});
        try { activity.startActivityForResult(intent, transport ? IMPORT_TRANSIT : IMPORT_CITY); }
        catch (RuntimeException unable) { notice("Не удалось открыть выбор файла"); }
    }

    void result(int request, int result, Intent data) {
        if (request != IMPORT_CITY && request != IMPORT_TRANSIT || result != Activity.RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null || !"content".equals(uri.getScheme())) return;
        boolean transport = request == IMPORT_TRANSIT;
        start(transport, Section.CITY, (token, progress) -> {
            CancellationSignal signal = new CancellationSignal();
            if (transport) transitDocument = signal; else document = signal;
            try (AssetFileDescriptor file = activity.getContentResolver().openAssetFileDescriptor(uri, "r", signal)) {
                if (file == null) throw new IOException("Не удалось открыть выбранный файл");
                try (InputStream stream = file.createInputStream()) {
                    if (transport) transit.importPackage(stream, file.getLength(), progress::update);
                    else {
                        if (core == null) throw new IOException("Пакет города пока недоступен");
                        core.cities.importPackage(CityPackStore.ID, stream, "city.gpkg", file.getLength(), progress::update);
                        prepareIndexes(token);
                    }
                }
            } finally { if (transport) transitDocument = null; else document = null; }
        });
    }

    private static boolean busy(Future<?> future) { return future != null && !future.isDone(); }

    private void start(boolean transport, Section group, Job operation) {
        start(transport, group, false, operation);
    }

    private void start(boolean transport, Section group, boolean deleting, Job operation) {
        if (closed || busy(transport ? transitTask : task) || (transport && !transitReady)) {
            notice("Дождитесь завершения текущей операции");
            return;
        }
        long token = transport ? ++transitGeneration : ++generation;
        if (transport) {
            transitWorking = true; transitDeleting = deleting; transitDone = transitTotal = 0;
            transitStatus = deleting ? "Удаляю пакет…" : "Подготовка…";
            lastTransitProgress = 0;
        } else {
            section = group;
            mapWorking = true; mapDeleting = deleting; mapDone = mapTotal = 0;
            status = deleting ? group == Section.AREA ? "Удаляю карту…" : "Удаляю пакет…" : "Подготовка…";
            lastProgress = 0;
        }
        refreshMenu();
        Future<?> future = (transport ? transitWorker : worker).submit(() -> {
            try {
                if (closed || token != (transport ? transitGeneration : generation)) return;
                operation.run(token, (phase, done, total) -> progress(transport, token, phase, done, total));
                finish(transport, token, "Готово");
            } catch (Exception failed) { finish(transport, token, message(failed)); }
        });
        if (transport) transitTask = future; else task = future;
    }

    private void refreshCatalog() {
        Core prepared = core;
        if (prepared == null || closed) return;
        try {
            cityCatalog = new JSONObject(prepared.cities.listPacksJson(false)).getJSONArray("packs").getJSONObject(0);
            indexSnapshot = prepared.indexes.describe();
        } catch (JSONException | RuntimeException ignored) { /* Keep the last complete inventory. */ }
    }

    private void finish(boolean transport, long token, String text) {
        if (!transport) refreshCatalog();
        main.post(() -> {
            if (closed || token != (transport ? transitGeneration : generation)) return;
            if (transport) { transitWorking = false; transitDeleting = false; transitStatus = text; }
            else { mapWorking = false; mapDeleting = false; status = text; }
            refreshMenu();
            if (token != 0 && !"Готово".equals(text)) notice(text);
        });
    }

    private void progress(boolean transport, long token, String phase, long done, long total) {
        if (token != (transport ? transitGeneration : generation)) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - (transport ? lastTransitProgress : lastProgress) < 300) return;
        if (transport) lastTransitProgress = now; else lastProgress = now;
        String name = switch (phase) {
            case "download" -> "Загружено " + size(done) + (total > 0 ? " из " + size(total) : "");
            case "indexing", "index", "build" -> "Подготовка индексов";
            case "extract" -> "Распаковываю пакет…";
            case "metadata" -> "Подключаюсь к источнику…";
            case "import", "import-copy" -> "Читаю файл · " + size(done);
            case "install", "ready" -> "Сохраняю данные…";
            default -> "Подготовка…";
        };
        if (!transport && "indexing".equals(phase) && core != null) indexSnapshot = core.indexes.describe();
        main.post(() -> {
            if (closed || token != (transport ? transitGeneration : generation)) return;
            if (transport) { transitStatus = name; transitDone = done; transitTotal = total; }
            else { status = name; mapDone = done; mapTotal = total; }
            refreshMenu();
        });
    }

    static String size(long bytes) {
        bytes = Math.max(0, bytes);
        if (bytes >= 1_073_741_824L) return String.format(Locale.forLanguageTag("ru"), "%.1f ГБ", bytes / 1_073_741_824d);
        if (bytes >= 1_048_576L) return String.format(Locale.forLanguageTag("ru"), bytes < 10_485_760L ? "%.1f МБ" : "%.0f МБ", bytes / 1_048_576d);
        if (bytes >= 1024L) return Math.round(bytes / 1024d) + " КБ";
        return bytes + " Б";
    }

    private static String message(Exception error) {
        String text = error.getMessage();
        return text != null && text.matches("(?s).*[А-Яа-яЁё].*") ? text : "Не удалось подготовить данные";
    }

    private void notice(String text) {
        if (!closed && !activity.isFinishing()) Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }

    void cancel(boolean transport) {
        if (transport ? transitDeleting : mapDeleting) return;
        if (transport) {
            ++transitGeneration;
            transit.cancel();
            if (transitTask != null) transitTask.cancel(true);
            cancelDocument(transitDocument);
            transitWorking = false; transitDeleting = false;
            transitStatus = "Отменено";
        } else {
            ++generation;
            basemap.cancel();
            Core prepared = core;
            if (prepared != null) {
                prepared.cities.cancelActiveRequests();
                prepared.indexes.cancel();
            }
            if (task != null) task.cancel(true);
            cancelDocument(document);
            mapWorking = false; mapDeleting = false;
            status = "Отменено";
            worker.submit(() -> { refreshCatalog(); main.post(this::refreshMenu); });
        }
        refreshMenu();
        notice("Операция отменена");
    }

    private static void cancelDocument(CancellationSignal signal) {
        if (signal == null) return;
        // Document providers may block inside cancellation; keep it off the UI thread.
        Thread thread = new Thread(signal::cancel, "sloi-native-offline-cancel");
        thread.setDaemon(true); thread.start();
    }

    void close() {
        if (closed) return;
        closed = true;
        if (menu != null) menu.dismiss();
        mapChanged = null; placesReady = null;
        ++generation; ++transitGeneration;
        if (network != null) try { network.unregisterNetworkCallback(networkCallback); }
        catch (RuntimeException unavailable) { /* Callback was not registered. */ }
        basemap.close(); transit.close();
        cancelDocument(document); cancelDocument(transitDocument);
        coreFuture.cancel(true);
        worker.shutdownNow(); transitWorker.shutdownNow();
        Core prepared;
        synchronized (this) { prepared = core; core = null; }
        if (prepared != null) {
            prepared.indexes.cancel();
            prepared.cities.cancelActiveRequests();
        }
        Thread cleanup = new Thread(() -> {
            if (prepared != null) prepared.close();
            routes.close();
        }, "sloi-native-offline-close");
        cleanup.setDaemon(true);
        cleanup.start();
        main.removeCallbacksAndMessages(null);
    }
}
