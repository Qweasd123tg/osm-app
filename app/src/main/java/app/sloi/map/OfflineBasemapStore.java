package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/** Immutable vector-map areas, published together by an atomic, newest-first index. */
final class OfflineBasemapStore {
    static final int MAX_AREAS = 32;
    private static final String PACKAGE_ID = "p-[a-f0-9]{32}";
    static final int MAX_TILES = 3000;
    static final long MAX_BYTES = 50_000_000L;
    static final int MAX_ZOOM = 14;
    private static final int MAX_SHADOW_TILES = 96;
    static final String ORIGIN = "https://appassets.androidplatform.net";
    static final String HOST = "tiles.openfreemap.org";
    static final String METADATA_URL = "https://" + HOST + "/planet";
    private static final String TOO_LARGE = "Область слишком большая. Выберите меньшую область карты (до 3000 тайлов и 50 МБ).";
    private static final int MAX_RESOURCE_BYTES = 4 * 1024 * 1024;
    interface ConnectionFactory { HttpURLConnection open(URL url) throws IOException; }
    interface Progress { void update(String phase, long current, long total); }
    // Activity recreation can overlap the previous download's cancellation.
    // Serialize recovery and publication across instances, while keeping
    // network reads and socket cancellation outside this lock.
    private static final Object DISK_LOCK = new Object();
    private static final Set<File> ACTIVE_STAGING = new HashSet<>();
    private final FutureTask<Void> restored;
    private final File root;
    private final ConnectionFactory connections;
    private final long byteLimit;
    private final ThreadPoolExecutor disconnectExecutor = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(1), runnable -> {
            Thread thread = new Thread(runnable, "sloi-basemap-disconnect");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private HttpURLConnection activeConnection;
    private long generation;
    private volatile List<Snapshot> active;
    private boolean downloading, closed, unreadableIndex;
    private String retiredId;

    OfflineBasemapStore(File filesDir) {
        this(filesDir, null);
    }

    OfflineBasemapStore(File filesDir, Executor executor) {
        this(new File(filesDir, "offline-basemap"), url -> (HttpURLConnection) url.openConnection(), MAX_BYTES, executor);
    }

    OfflineBasemapStore(File root, ConnectionFactory connections, long byteLimit) {
        this(root, connections, byteLimit, null);
    }

    OfflineBasemapStore(File root, ConnectionFactory connections, long byteLimit, Executor executor) {
        this.root = root.getAbsoluteFile();
        this.connections = connections;
        this.byteLimit = Math.min(MAX_BYTES, Math.max(1, byteLimit));
        disconnectExecutor.allowCoreThreadTimeOut(true);
        if (!this.root.isDirectory() && !this.root.mkdirs() && !this.root.isDirectory())
            throw new IllegalArgumentException("Cannot create offline basemap directory");
        restored = new FutureTask<>(() -> { restore(); return null; });
        if (executor == null) {
            restored.run();
            requireRestored();
        } else {
            executor.execute(restored);
        }
    }

    private void restore() {
        synchronized (DISK_LOCK) {
            checkRestoreInterrupted();
            active = readActive();
            // A previous process may have been killed before publishing its index.
            // Another live store may still own a staging directory.
            for (File file : children(root)) {
                checkRestoreInterrupted();
                if (file.isDirectory() && ((file.getName().startsWith("staging-") && !ACTIVE_STAGING.contains(file))
                    || (!unreadableIndex && file.getName().matches(PACKAGE_ID) && find(file.getName()) == null))) {
                    deleteTree(file, true);
                }
            }
        }
    }

    private static void checkRestoreInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("Загрузка карты отменена");
    }

    private void awaitRestored() throws IOException {
        try { restored.get(); }
        catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Загрузка карты отменена", error);
        } catch (CancellationException error) {
            throw new IOException("Загрузка карты отменена", error);
        } catch (ExecutionException error) {
            throw new IOException("Не удалось прочитать список сохранённых карт", error.getCause());
        }
    }

    private void requireRestored() {
        try { awaitRestored(); }
        catch (IOException error) { throw new IllegalStateException(error); }
    }

    File directory() { return root; }

    void cancel() {
        synchronized (this) {
            generation++;
            HttpURLConnection connection = activeConnection;
            activeConnection = null;
            // Android disconnect() can wait behind its current read. The JS
            // bridge must still accept the next action.
            if (connection != null) disconnectExecutor.execute(() -> {
                try { connection.disconnect(); } catch (RuntimeException ignored) { /* Socket timed out or closed. */ }
            });
        }
    }

    synchronized void close() {
        closed = true;
        restored.cancel(true);
        cancel();
        disconnectExecutor.shutdown();
    }

    JSONObject record() {
        requireRestored();
        List<Snapshot> snapshots = active;
        if (snapshots.isEmpty()) return null;
        try {
            JSONArray areas = new JSONArray();
            for (Snapshot snapshot : snapshots) areas.put(new JSONObject(snapshot.record.toString()));
            return new JSONObject(snapshots.get(0).record.toString()).put("areas", areas);
        } catch (JSONException error) { throw new IllegalStateException(error); }
    }

    /**
     * Capture one immutable package and enumerate its building tiles. The tiles
     * cover their full cells, so coverage can extend beyond the saved bounds.
     * The viewport must fit entirely. Only the extra shadow margin may be clipped.
     */
    BuildingTiles buildingTiles(Bounds display, Bounds query) throws IOException {
        awaitRestored();
        List<Snapshot> snapshots = active;
        if (snapshots.isEmpty()) return null;
        display.validate();
        BuildingTiles fallback = null;
        IOException failure = null;
        for (Snapshot snapshot : snapshots) {
            try {
                BuildingTiles result = buildingTiles(snapshot, display, query);
                if (result == null) continue;
                if (!result.limitedCoverage) return result;
                if (fallback == null) fallback = result;
            } catch (IOException error) {
                // Try another overlapping map before reporting a local data error.
                // Returning null here would send the scene engine to the network.
                if (failure == null) failure = error;
            }
        }
        if (fallback == null && failure != null) throw failure;
        return fallback;
    }

    private BuildingTiles buildingTiles(Snapshot snapshot, Bounds display, Bounds query) throws IOException {
        TileRange installed = new TileRange(snapshot.bounds, MAX_ZOOM);
        Bounds coverage = installed.coverage(MAX_ZOOM);
        if (!coverage.covers(display)) return null;
        Bounds selectedBounds = coverage.intersect(query);
        TileRange selected = new TileRange(selectedBounds, MAX_ZOOM);
        int minX = Math.max(installed.minX, selected.minX);
        int maxX = Math.min(installed.maxX, selected.maxX);
        int minY = Math.max(installed.minY, selected.minY);
        int maxY = Math.min(installed.maxY, selected.maxY);
        if ((long) (maxX - minX + 1) * (maxY - minY + 1) > MAX_SHADOW_TILES) {
            throw new IOException("Приблизьте карту для расчёта теней: слишком много тайлов");
        }
        File directory = new File(root, snapshot.id);
        List<Tile> tiles = new ArrayList<>();
        for (int x = minX; x <= maxX; x++) for (int y = minY; y <= maxY; y++) {
            Tile tile = new Tile(MAX_ZOOM, x, y);
            if (!new File(directory, tile.path()).isFile()) throw new IOException("В сохранённой карте не хватает тайлов. Скачайте область ещё раз");
            tiles.add(tile);
        }
        return new BuildingTiles(snapshot.id, directory, tiles, !coverage.covers(query));
    }

    JSONObject download(Request request, Progress listener) throws IOException {
        awaitRestored();
        final long operation;
        final Snapshot replaced;
        synchronized (this) {
            operation = generation;
            check(operation);
            request.validate();
            if (downloading) throw new IOException("Карта уже загружается");
            if (unreadableIndex) throw new IOException("Не удалось прочитать список сохранённых карт");
            if (request.replaceId != null) replaced = requireArea(request.replaceId);
            else replaced = request.keepExisting || active.isEmpty() ? null : active.get(0);
            if (replaced == null && active.size() >= MAX_AREAS)
                throw new IOException("Уже сохранено " + MAX_AREAS + " областей. Удалите одну из них или обновите существующую.");
            downloading = true;
        }
        try {
            return download(request, listener, operation, replaced);
        } finally {
            synchronized (this) { downloading = false; }
        }
    }

    private JSONObject download(Request request, Progress listener, long operation, Snapshot replaced) throws IOException {
        final List<Tile> tiles = tiles(request.bounds);
        check(operation);
        String id = "p-" + UUID.randomUUID().toString().replace("-", "");
        File staging = new File(root, "staging-" + id), installed = new File(root, id);
        synchronized (DISK_LOCK) {
            check(operation);
            if (!staging.mkdirs()) throw new IOException("Не удалось создать каталог карты");
            ACTIVE_STAGING.add(staging);
        }
        Budget budget = new Budget(byteLimit, Math.min(3, MAX_TILES - tiles.size()));
        Throttle progress = new Throttle(listener);
        boolean committed = false;
        try {
            progress.send("metadata", 0, 0, true);
            byte[] metadataBytes = fetch(METADATA_URL, operation, budget, 1024 * 1024, false,
                () -> progress.send("download", budget.bytes, 0, false));
            JSONObject metadata;
            String template;
            try {
                metadata = new JSONObject(new String(metadataBytes, StandardCharsets.UTF_8));
                JSONArray templates = metadata.getJSONArray("tiles");
                if (templates.length() != 1 || metadata.getInt("maxzoom") < MAX_ZOOM || metadata.optInt("minzoom", 0) != 0)
                    throw new IOException("Источник не содержит нужные масштабы карты");
                template = templates.getString(0);
                validateTemplate(template);
            } catch (JSONException error) { throw new IOException("Источник вернул повреждённое описание карты", error); }
            write(new File(staging, "source.json"), metadataBytes);
            for (Tile tile : tiles) {
                check(operation);
                String url = template.replace("{z}", Integer.toString(tile.z))
                    .replace("{x}", Integer.toString(tile.x)).replace("{y}", Integer.toString(tile.y));
                byte[] bytes = fetch(url, operation, budget, MAX_RESOURCE_BYTES, true,
                    () -> progress.send("download", budget.bytes, 0, false));
                write(new File(staging, tile.path()), bytes);
                progress.send("download", budget.bytes, 0, false);
            }
            check(operation);
            String localPrefix = ORIGIN + "/basemap/" + id + "/";
            JSONObject tileJson = new JSONObject();
            JSONObject record = new JSONObject();
            try {
                tileJson.put("tilejson", "3.0.0").put("name", request.name).put("minzoom", 0).put("maxzoom", MAX_ZOOM)
                    .put("scheme", "xyz").put("tiles", new JSONArray().put(localPrefix + "tiles/{z}/{x}/{y}.pbf"))
                    .put("bounds", new JSONArray().put(request.bounds.west).put(request.bounds.south).put(request.bounds.east).put(request.bounds.north))
                    .put("attribution", metadata.optString("attribution", "© OpenMapTiles © OpenStreetMap contributors"));
                if (metadata.optJSONArray("vector_layers") != null) tileJson.put("vector_layers", metadata.getJSONArray("vector_layers"));
                byte[] localJsonBytes = tileJson.toString().getBytes(StandardCharsets.UTF_8);
                budget.add(localJsonBytes.length);
                write(new File(staging, "tilejson.json"), localJsonBytes);
                record.put("id", id).put("name", request.name).put("bounds", request.bounds.json())
                    .put("tileCount", tiles.size()).put("bytes", budget.bytes).put("revision", template)
                    .put("tileJsonUrl", localPrefix + "tilejson.json").put("status", "installed")
                    .put("maxZoom", MAX_ZOOM);
                // Include the generated manifest in the size budget as well.
                byte[] manifest = record.toString().getBytes(StandardCharsets.UTF_8);
                long total = budget.bytes + manifest.length;
                record.put("bytes", total);
                manifest = record.toString().getBytes(StandardCharsets.UTF_8);
                record.put("bytes", budget.bytes + manifest.length);
                manifest = record.toString().getBytes(StandardCharsets.UTF_8);
                budget.add(manifest.length);
                write(new File(staging, "manifest.json"), manifest);
                progress.send("install", budget.bytes, budget.bytes, true);
                synchronized (DISK_LOCK) {
                    String oldRetired;
                    synchronized (this) {
                        check(operation);
                        if (!staging.renameTo(installed)) throw new IOException("Не удалось сохранить карту");
                        List<Snapshot> next = new ArrayList<>(active);
                        if (replaced != null) next.remove(replaced);
                        next.add(0, new Snapshot(id, record, request.bounds));
                        publish(next);
                        committed = true;
                        // Keep the replaced URL through the WebView source handover.
                        oldRetired = retiredId;
                        retiredId = replaced == null ? null : replaced.id;
                    }
                    if (oldRetired != null) deleteTree(new File(root, oldRetired));
                }
                progress.send("ready", budget.bytes, budget.bytes, true);
                return record();
            } catch (JSONException error) { throw new IOException("Не удалось сохранить описание карты", error); }
        } finally {
            synchronized (DISK_LOCK) {
                ACTIVE_STAGING.remove(staging);
                if (!committed) { deleteTree(staging); deleteTree(installed); }
            }
        }
    }

    private Snapshot find(String id) {
        for (Snapshot snapshot : active) if (snapshot.id.equals(id)) return snapshot;
        return null;
    }

    private Snapshot requireArea(String id) throws IOException {
        Snapshot area = find(id);
        if (area == null) throw new IOException("Сохранённая область карты не найдена");
        return area;
    }

    // Called under the store lock. Never expose the new list before the atomic move.
    private void publish(List<Snapshot> next) throws IOException {
        File pointer = new File(root, "active.json");
        if (next.isEmpty()) {
            Files.deleteIfExists(pointer.toPath());
        } else {
            JSONArray ids = new JSONArray();
            for (Snapshot snapshot : next) ids.put(snapshot.id);
            File temp = new File(root, "active.tmp");
            try {
                JSONObject index = new JSONObject().put("id", next.get(0).id).put("ids", ids);
                write(temp, index.toString().getBytes(StandardCharsets.UTF_8));
                Files.move(temp.toPath(), pointer.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (JSONException error) {
                throw new IOException("Не удалось сохранить список карт", error);
            }
        }
        active = Collections.unmodifiableList(next);
        unreadableIndex = false;
    }

    void deleteArea(String id) throws IOException {
        awaitRestored();
        synchronized (DISK_LOCK) {
            Snapshot area;
            String oldRetired;
            synchronized (this) {
                check(generation);
                area = requireArea(id);
                cancel();
                List<Snapshot> next = new ArrayList<>(active);
                next.remove(area);
                publish(next);
                oldRetired = retiredId;
                retiredId = null;
            }
            deleteTree(new File(root, area.id));
            if (oldRetired != null) deleteTree(new File(root, oldRetired));
        }
    }

    void delete() throws IOException {
        awaitRestored();
        synchronized (DISK_LOCK) {
            synchronized (this) {
                check(generation);
                cancel();
                publish(Collections.emptyList());
                retiredId = null;
            }
            for (File file : children(root)) {
                if (file.isDirectory() && file.getName().matches(PACKAGE_ID)) deleteTree(file);
            }
        }
    }

    private byte[] fetch(String url, long operation, Budget budget, int resourceLimit,
            boolean protobuf, Tick tick) throws IOException {
        long startBytes = budget.bytes;
        try { return fetchOnce(url, operation, budget, resourceLimit, protobuf, tick); }
        catch (SocketTimeoutException | TemporaryResponse error) {
            check(operation);
            // Only repeat before any body bytes arrived and when the download
            // still fits its total request limit. No retry on provider throttling.
            if (budget.bytes != startBytes || budget.remainingRetries == 0) throw error;
            budget.remainingRetries--;
            return fetchOnce(url, operation, budget, resourceLimit, protobuf, tick);
        }
    }

    private byte[] fetchOnce(String url, long operation, Budget budget, int resourceLimit,
            boolean protobuf, Tick tick) throws IOException {
        validateUrl(url);
        check(operation);
        HttpURLConnection connection = connections.open(new URL(url));
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(15_000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "Sloi/" + BuildConfig.VERSION_NAME + " (+https://github.com/Qweasd123tg/osm-app)");
        connection.setRequestProperty("Accept", protobuf ? "application/x-protobuf, application/vnd.mapbox-vector-tile, application/octet-stream" : "application/json");
        connection.setRequestProperty("Accept-Encoding", "identity");
        boolean registered = false;
        try {
            synchronized (this) {
                check(operation);
                activeConnection = connection;
                registered = true;
            }
            int status = connection.getResponseCode();
            check(operation);
            if (status == 204 && protobuf) return new byte[0]; // Empty protobuf is a valid empty vector tile.
            if (status == 408 || status == 502 || status == 503 || status == 504)
                throw new TemporaryResponse("Не удалось скачать карту: HTTP " + status);
            if (status != 200) throw new IOException(status == 429
                ? "Источник карты занят. Повторите позже." : "Не удалось скачать карту: HTTP " + status);
            String type = connection.getContentType();
            if (protobuf && type != null && (type.toLowerCase(java.util.Locale.ROOT).contains("text/")
                || type.toLowerCase(java.util.Locale.ROOT).contains("json"))) throw new IOException("Источник вернул текст вместо данных карты");
            long expected = connection.getContentLengthLong();
            if (expected > resourceLimit) throw new IOException("Ресурс карты слишком большой");
            if (expected > budget.remaining()) throw new IOException(TOO_LARGE);
            try (InputStream raw = connection.getInputStream();
                 InputStream input = "gzip".equalsIgnoreCase(connection.getContentEncoding()) ? new GZIPInputStream(raw) : raw;
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int count; (count = input.read(buffer)) != -1;) {
                    check(operation);
                    if (output.size() + count > resourceLimit) throw new IOException("Ресурс карты слишком большой");
                    budget.add(count);
                    output.write(buffer, 0, count);
                    tick.run();
                }
                byte[] bytes = output.toByteArray();
                if (expected >= 0 && connection.getContentEncoding() == null && bytes.length != expected)
                    throw new IOException("Загрузка карты оборвалась");
                if (protobuf && !validProtobuf(bytes)) throw new IOException("Источник вернул повреждённые данные карты");
                return bytes;
            }
        } finally {
            final boolean owned;
            synchronized (this) {
                owned = activeConnection == connection;
                if (owned) activeConnection = null;
            }
            if (!registered || owned) connection.disconnect();
        }
    }

    private static final class TemporaryResponse extends IOException {
        TemporaryResponse(String message) { super(message); }
    }

    private synchronized void check(long operation) throws IOException {
        if (closed || operation != generation || Thread.currentThread().isInterrupted()) throw new IOException("Загрузка карты отменена");
    }

    private List<Snapshot> readActive() {
        File pointer = new File(root, "active.json");
        if (!pointer.exists()) return Collections.emptyList();
        try {
            if (!pointer.isFile() || pointer.length() > 64 * 1024) throw new IOException("Invalid map index");
            JSONObject index = new JSONObject(readSmall(pointer));
            // Legacy single-area pointers are upgraded on the next successful write.
            JSONArray ids = index.has("ids") ? index.getJSONArray("ids") : new JSONArray().put(index.getString("id"));
            List<Snapshot> snapshots = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < ids.length(); i++) {
                checkRestoreInterrupted();
                String id = ids.optString(i);
                if (!id.matches(PACKAGE_ID) || !seen.add(id)) continue;
                Snapshot snapshot = readSnapshot(id);
                if (snapshot != null) snapshots.add(snapshot);
            }
            if (seen.isEmpty()) throw new IOException("Invalid map index");
            return Collections.unmodifiableList(snapshots);
        } catch (IOException | JSONException error) {
            // A damaged index is not proof that every package is an orphan.
            unreadableIndex = true;
            return Collections.emptyList();
        }
    }

    private Snapshot readSnapshot(String id) {
        try {
            File directory = new File(root, id), manifest = new File(directory, "manifest.json");
            if (!manifest.isFile() || manifest.length() > 1024 * 1024) return null;
            JSONObject record = new JSONObject(readSmall(manifest));
            Bounds bounds = Bounds.parse(record.getJSONArray("bounds"));
            List<Tile> tiles = tiles(bounds);
            if (!id.equals(record.getString("id")) || !"installed".equals(record.getString("status"))
                || record.getInt("tileCount") != tiles.size() || record.getLong("bytes") > MAX_BYTES
                || !new File(directory, "tilejson.json").isFile()) return null;
            for (Tile tile : tiles) {
                checkRestoreInterrupted();
                if (!new File(directory, tile.path()).isFile()) return null;
            }
            return new Snapshot(id, record, bounds);
        } catch (CancellationException error) { throw error; }
        catch (Exception error) { return null; }
    }

    static void validateTemplate(String template) throws IOException {
        if (template == null || !template.matches("https://tiles\\.openfreemap\\.org/planet/[A-Za-z0-9_-]+/\\{z\\}/\\{x\\}/\\{y\\}\\.pbf"))
            throw new IOException("Источник карты содержит недопустимый адрес тайлов");
        validateUrl(template.replace("{z}", "0").replace("{x}", "0").replace("{y}", "0"));
    }

    private static void validateUrl(String url) throws IOException {
        try {
            URI uri = new URI(url);
            if (!trusted(uri) || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getPath().contains("..")) throw new IOException("Недопустимый адрес карты");
        } catch (java.net.URISyntaxException error) { throw new IOException("Недопустимый адрес карты", error); }
    }

    private static boolean trusted(URI uri) {
        return "https".equals(uri.getScheme()) && HOST.equals(uri.getHost())
            && (uri.getPort() == -1 || uri.getPort() == 443) && uri.getUserInfo() == null;
    }

    static List<Tile> tiles(Bounds bounds) throws IOException {
        bounds.validate();
        ArrayList<Tile> result = new ArrayList<>();
        for (int z = 0; z <= MAX_ZOOM; z++) {
            TileRange range = new TileRange(bounds, z);
            if (result.size() + range.size() > MAX_TILES) throw new IOException(TOO_LARGE);
            for (int x = range.minX; x <= range.maxX; x++) for (int y = range.minY; y <= range.maxY; y++) {
                result.add(new Tile(z, x, y));
            }
        }
        return result;
    }

    private static int latitudeY(double latitude, int z) {
        double rad = Math.toRadians(latitude);
        double y = (1 - Math.log(Math.tan(rad) + 1 / Math.cos(rad)) / Math.PI) / 2 * (1 << z);
        return Math.max(0, Math.min((1 << z) - 1, (int) Math.floor(y)));
    }

    private static final class TileRange {
        final int minX, minY, maxX, maxY;

        TileRange(Bounds bounds, int zoom) {
            int width = 1 << zoom;
            minX = longitudeX(bounds.west, width);
            maxX = longitudeX(bounds.east, width);
            minY = latitudeY(bounds.north, zoom);
            maxY = latitudeY(bounds.south, zoom);
        }

        long size() { return (long) (maxX - minX + 1) * (maxY - minY + 1); }

        Bounds coverage(int zoom) {
            double width = 1 << zoom;
            return new Bounds(minX / width * 360 - 180, tileLatitude(maxY + 1d, width),
                (maxX + 1d) / width * 360 - 180, tileLatitude(minY, width));
        }

        private static int longitudeX(double longitude, int width) {
            return Math.max(0, Math.min(width - 1, (int) Math.floor((longitude + 180) / 360 * width)));
        }

        private static double tileLatitude(double y, double width) {
            return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y / width))));
        }
    }

    static boolean validProtobuf(byte[] bytes) {
        // Reject truncated / textual error bodies without parsing whole MVT layers.
        int[] at = {0};
        try {
            while (at[0] < bytes.length) {
                long key = varint(bytes, at);
                if (key < 0 || (key >>> 3) == 0 || (key >>> 3) > 0x1fffffffL) return false;
                switch ((int) (key & 7)) {
                    case 0: varint(bytes, at); break;
                    case 1: at[0] += 8; break;
                    case 2:
                        long count = varint(bytes, at);
                        if (count < 0 || count > bytes.length - at[0]) return false;
                        at[0] += (int) count; break;
                    case 5: at[0] += 4; break;
                    default: return false;
                }
                if (at[0] > bytes.length) return false;
            }
            return true;
        } catch (IllegalArgumentException error) { return false; }
    }

    private static long varint(byte[] bytes, int[] at) {
        long result = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (at[0] >= bytes.length) throw new IllegalArgumentException("truncated varint");
            int value = bytes[at[0]++] & 255;
            if (shift == 63 && value > 1) throw new IllegalArgumentException("overflow varint");
            result |= (long) (value & 127) << shift;
            if ((value & 128) == 0) return result;
        }
        throw new IllegalArgumentException("overflow varint");
    }

    private static String readSmall(File file) throws IOException { return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8); }
    private static void write(File file, byte[] bytes) throws IOException {
        File parent = file.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Не удалось сохранить карту");
        try (FileOutputStream output = new FileOutputStream(file)) { output.write(bytes); output.getFD().sync(); }
    }
    private static File[] children(File directory) { File[] files = directory.listFiles(); return files == null ? new File[0] : files; }
    private static void deleteTree(File file) { deleteTree(file, false); }
    private static void deleteTree(File file, boolean interruptible) {
        if (interruptible) checkRestoreInterrupted();
        if (file.isDirectory()) for (File child : children(file)) deleteTree(child, interruptible);
        file.delete();
    }
    private interface Tick { void run(); }
    private static final class Snapshot {
        final String id; final JSONObject record;
        final Bounds bounds;
        Snapshot(String id, JSONObject record, Bounds bounds) {
            this.id = id;
            this.record = record;
            this.bounds = bounds;
        }
    }
    static final class BuildingTiles {
        final String id;
        final File directory;
        final List<Tile> tiles;
        final boolean limitedCoverage;

        BuildingTiles(String id, File directory, List<Tile> tiles, boolean limitedCoverage) {
            this.id = id;
            this.directory = directory;
            this.tiles = Collections.unmodifiableList(tiles);
            this.limitedCoverage = limitedCoverage;
        }
    }
    private static final class Budget {
        final long limit; long bytes;
        int remainingRetries;
        Budget(long limit, int remainingRetries) {
            this.limit = limit;
            this.remainingRetries = remainingRetries;
        }
        long remaining() { return limit - bytes; }
        void add(long count) throws IOException { if (count < 0 || count > remaining()) throw new IOException(TOO_LARGE); bytes += count; }
    }
    private static final class Throttle {
        final Progress listener; long last; String phase;
        Throttle(Progress listener) { this.listener = listener; }
        void send(String phase, long current, long total, boolean force) {
            long now = System.nanoTime();
            if (listener != null && (force || !phase.equals(this.phase) || now - last >= 150_000_000L)) {
                last = now; this.phase = phase; listener.update(phase, current, total);
            }
        }
    }
    static final class Tile {
        final int z, x, y;
        Tile(int z, int x, int y) { this.z = z; this.x = x; this.y = y; }
        String path() { return "tiles/" + z + "/" + x + "/" + y + ".pbf"; }
    }
    static final class Bounds {
        final double west, south, east, north;
        Bounds(double west, double south, double east, double north) { this.west = west; this.south = south; this.east = east; this.north = north; }
        static Bounds parse(JSONArray value) throws JSONException, IOException {
            if (value.length() != 2 || value.getJSONArray(0).length() != 2 || value.getJSONArray(1).length() != 2) throw new IOException("Некорректная область карты");
            JSONArray sw = value.getJSONArray(0), ne = value.getJSONArray(1);
            for (Object coordinate : new Object[]{sw.get(0), sw.get(1), ne.get(0), ne.get(1)})
                if (!(coordinate instanceof Number)) throw new IOException("Некорректная область карты");
            Bounds bounds = new Bounds(sw.getDouble(0), sw.getDouble(1), ne.getDouble(0), ne.getDouble(1));
            bounds.validate(); return bounds;
        }
        void validate() throws IOException {
            if (!Double.isFinite(west) || !Double.isFinite(south) || !Double.isFinite(east) || !Double.isFinite(north)
                || west < -180 || east > 180 || south < -85.05112878 || north > 85.05112878 || west >= east || south >= north)
                throw new IOException("Некорректная область карты");
        }
        JSONArray json() throws JSONException { return new JSONArray().put(new JSONArray().put(west).put(south)).put(new JSONArray().put(east).put(north)); }

        boolean covers(Bounds other) {
            return west <= other.west && south <= other.south && east >= other.east && north >= other.north;
        }

        Bounds intersect(Bounds other) {
            return new Bounds(Math.max(west, other.west), Math.max(south, other.south),
                Math.min(east, other.east), Math.min(north, other.north));
        }
    }
    static final class Request {
        final String requestId, name, replaceId;
        final Bounds bounds;
        final boolean keepExisting;
        Request(String requestId, String name, Bounds bounds) { this(requestId, name, bounds, false, null); }
        Request(String requestId, String name, Bounds bounds, boolean keepExisting, String replaceId) {
            this.requestId = requestId;
            this.name = name;
            this.bounds = bounds;
            this.keepExisting = keepExisting;
            this.replaceId = replaceId;
        }
        static Request parse(String text) throws IOException {
            if (text == null || text.length() > 16 * 1024) throw new IOException("Некорректный запрос карты");
            try {
                JSONObject json = new JSONObject(text);
                if ((json.has("keepExisting") && !(json.get("keepExisting") instanceof Boolean))
                    || (json.has("replaceId") && !(json.get("replaceId") instanceof String)))
                    throw new IOException("Некорректный запрос карты");
                Request request = new Request(json.getString("requestId"), json.optString("name", "Область карты"),
                    Bounds.parse(json.getJSONArray("bounds")), json.optBoolean("keepExisting", false),
                    json.has("replaceId") ? json.getString("replaceId") : null);
                request.validate(); return request;
            } catch (JSONException error) { throw new IOException("Некорректный запрос карты", error); }
        }
        void validate() throws IOException {
            if (requestId == null || requestId.length() > 120 || requestId.isEmpty() || name == null || name.length() > 120 || bounds == null
                || (replaceId != null && !replaceId.matches(PACKAGE_ID)))
                throw new IOException("Некорректный запрос карты");
            bounds.validate();
        }
    }
}
