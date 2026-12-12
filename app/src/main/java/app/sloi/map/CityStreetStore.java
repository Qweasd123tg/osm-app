package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** An immutable vector tile source derived from the installed GeoPackage.
 * No disk/network fallback is attempted for unknown or retired URLs.
 */
final class CityStreetStore {
    private static final String ORIGIN = "https://appassets.androidplatform.net/city-map/";
    private static final long MAX_FILE = 128L * 1024 * 1024;
    private static final int MAX_CACHE = 6 * 1024 * 1024, MAX_ENTRIES = 80;
    private static final Pattern TILE = Pattern.compile("(tiles|overview)/([89]|1[0-4])/(0|[1-9][0-9]{0,4})/(0|[1-9][0-9]{0,4})\\.pbf");
    private static final byte[] HEADER = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EMPTY = new byte[0];
    private final File directory;
    private final Builder builder;
    private final Renderer renderer;
    private final Semaphore workers = new Semaphore(2, true);
    private final LinkedHashMap<String, byte[]> cache = new LinkedHashMap<>(64, .75f, true);
    // Guarded by this, like the LRU. Readers share a byte array, never a stream.
    private final HashMap<String, Pending> pending = new HashMap<>();
    private static final class Pending {
        byte[] bytes;
        IOException failure;
    }
    private int cachedBytes;
    private volatile Snapshot active;
    private volatile boolean closed;
    private volatile long generation;
    private String allowed;

    interface Builder { long build(OfflinePlaceStore.Source source, File target, CityStreetIndex.Progress progress) throws IOException; }
    interface Renderer { byte[] tile(File index, int zoom, int x, int y, boolean overview) throws IOException; }

    private static final class Snapshot {
        final String token;
        final File file;
        final CityPackStore.Bbox bounds;
        final byte[] tileJson;
        final String record;

        Snapshot(OfflinePlaceStore.Source source, File file, String token) throws IOException {
            this.token = token; this.file = file; this.bounds = source.bounds;
            String prefix = ORIGIN + token + "/";
            try {
                JSONArray sw = new JSONArray().put(bounds.west).put(bounds.south);
                JSONArray ne = new JSONArray().put(bounds.east).put(bounds.north);
                record = new JSONObject().put("id", source.id).put("name", source.name)
                    .put("bounds", new JSONArray().put(sw).put(ne)).put("bytes", file.length())
                    .put("tileJsonUrl", prefix + "tilejson.json").toString();
                tileJson = new JSONObject().put("tilejson", "3.0.0").put("scheme", "xyz")
                    .put("tiles", new JSONArray().put(prefix + "tiles/{z}/{x}/{y}.pbf"))
                    .put("minzoom", 8).put("maxzoom", 14).put("name", source.name)
                    .put("bounds", new JSONArray().put(bounds.west).put(bounds.south).put(bounds.east).put(bounds.north))
                    .put("attribution", "© OpenStreetMap contributors · BBBike")
                    .toString().getBytes(StandardCharsets.UTF_8);
            } catch (JSONException error) { throw new IOException("Не удалось подготовить описание карты", error); }
        }
    }

    CityStreetStore(File filesDir, CityStreetIndex.WaterAsset water) {
        this(new File(filesDir, "city-streets"),
            (source, file, progress) -> CityStreetIndex.build(source, file, progress, water), CityStreetIndex::tile);
    }

    CityStreetStore(File directory, Builder builder, Renderer renderer) {
        this.directory = directory; this.builder = builder; this.renderer = renderer;
        // Unique temporary names let two Activity lifetimes hand over safely.
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) {
            if (file.getName().contains(".tmp-") && file.lastModified() < System.currentTimeMillis() - 300_000L) file.delete();
        }
    }

    private static String token(OfflinePlaceStore.Source source) {
        String key = "streets-3\n" + source.id + "\n" + source.revision;
        return "v1-" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }

    private static boolean validFile(File file) {
        if (!file.isFile() || file.length() < 512 || file.length() > MAX_FILE) return false;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] header = new byte[HEADER.length];
            return in.read(header) == header.length && Arrays.equals(header, HEADER);
        } catch (IOException ignored) { return false; }
    }

    /** The catalog currently installs one public city pack. The area picker is independent. */
    synchronized void retain(List<OfflinePlaceStore.Source> sources) throws IOException {
        if (closed) return;
        OfflinePlaceStore.Source source = sources.isEmpty() ? null : sources.get(0);
        String key = source == null ? null : token(source);
        if (key == null || !key.equals(allowed)) {
            generation++;
            allowed = key;
            reset();
        }
        String filename = key == null ? "" : key + ".sqlite";
        if (source != null && active == null) {
            File index = new File(directory, filename);
            if (validFile(index) && source.unchanged()) active = new Snapshot(source, index, key);
        }
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) {
            if (file.getName().matches("v[0-9]+-[a-f0-9]{32}\\.sqlite") && !file.getName().equals(filename)) file.delete();
        }
    }

    void ensure(OfflinePlaceStore.Source source, CityStreetIndex.Progress progress) throws IOException {
        String key = token(source);
        long operation;
        synchronized (this) {
            if (closed || !key.equals(allowed)) throw new IOException("Пакет города изменился");
            if (active != null && active.token.equals(key)) return;
            operation = generation;
        }
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Не удалось создать каталог улиц");
        if (!source.unchanged()) throw new IOException("Данные города изменились");
        File temp = new File(directory, key + ".tmp-" + UUID.randomUUID());
        File installed = new File(directory, key + ".sqlite");
        try {
            long rows = builder.build(source, temp, (current, total) -> {
                check(operation);
                if (progress != null) progress.update(current, total);
            });
            check(operation);
            if (rows <= 0 || !validFile(temp)) throw new IOException("В пакете нет подходящих данных улиц");
            synchronized (this) {
                check(operation);
                if (!source.unchanged() || !key.equals(allowed)) throw new IOException("Данные города изменились");
                if (!temp.renameTo(installed)) throw new IOException("Не удалось сохранить карту города");
                active = new Snapshot(source, installed, key);
            }
        } finally {
            temp.delete();
            for (String suffix : new String[]{"-wal", "-shm", "-journal"}) new File(temp.getPath() + suffix).delete();
        }
    }

    private void check(long operation) throws IOException {
        if (closed || generation != operation || Thread.currentThread().isInterrupted()) throw new IOException("Подготовка карты отменена");
    }

    synchronized void cancel() { generation++; }

    private void reset() {
        cache.clear(); cachedBytes = 0; active = null;
        pending.clear();
        notifyAll();
    }

    synchronized void close() { closed = true; cancel(); reset(); }

    JSONObject record() {
        Snapshot snapshot = active;
        if (snapshot == null) return null;
        try { return new JSONObject(snapshot.record); }
        catch (JSONException error) { throw new IllegalStateException(error); }
    }

    InputStream open(String path) {
        final Snapshot snapshot = active;
        if (snapshot == null || path == null || path.length() > 96 || !path.startsWith(snapshot.token + "/")) return null;
        String name = path.substring(snapshot.token.length() + 1);
        if ("tilejson.json".equals(name)) return new ByteArrayInputStream(snapshot.tileJson);
        Matcher tile = TILE.matcher(name);
        if (!tile.matches()) return null;
        int z = Integer.parseInt(tile.group(2)), x = Integer.parseInt(tile.group(3)), y = Integer.parseInt(tile.group(4));
        if ("overview".equals(tile.group(1)) && z != CityStreetIndex.OVERVIEW_ZOOM) return null;
        int width = 1 << z;
        if (x >= width || y >= width) return null;
        if (!snapshot.bounds.intersects(new CityPackStore.Bbox(latitude(y + 1, width), x * 360d / width - 180,
            latitude(y, width), (x + 1) * 360d / width - 180))) return new ByteArrayInputStream(EMPTY);
        // The WebView interceptor also serves scripts and UI assets. Defer
        // SQLite and geometry work until Chromium consumes the tile body.
        return new InputStream() {
            private volatile boolean cancelled;
            private ByteArrayInputStream payload;
            private boolean readStarted;

            private ByteArrayInputStream body() throws IOException {
                if (cancelled || snapshot != active) throw new IOException("Область карты изменилась");
                if (payload == null) {
                    if (readStarted) throw new IOException("Не удалось прочитать карту");
                    readStarted = true;
                    try {
                        byte[] bytes = tileBytes(snapshot, name, z, x, y, () -> cancelled);
                        if (bytes == null || cancelled || snapshot != active) throw new IOException("Область карты изменилась");
                        payload = new ByteArrayInputStream(bytes);
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Запрос карты отменён", failure);
                    } catch (RuntimeException failure) { throw new IOException("Не удалось открыть участок карты", failure); }
                }
                return payload;
            }

            @Override public int read() throws IOException { return body().read(); }
            @Override public int read(byte[] buffer, int offset, int count) throws IOException { return body().read(buffer, offset, count); }
            @Override public void close() {
                cancelled = true;
                if (payload == null) synchronized (CityStreetStore.this) {
                    if (pending.containsKey(name)) CityStreetStore.this.notifyAll();
                }
            }
        };
    }

    private static double latitude(int tile, int width) {
        return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2.0 * tile / width))));
    }

    private byte[] tileBytes(Snapshot snapshot, String name, int z, int x, int y, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        Pending job;
        synchronized (this) {
            while (true) {
                if (snapshot != active || cancelled.getAsBoolean()) throw new IOException("Область карты изменилась");
                byte[] cached = cache.get(name);
                if (cached != null) return cached;
                job = pending.get(name);
                if (job == null) {
                    job = new Pending();
                    pending.put(name, job);
                    break;
                }
                while (pending.get(name) == job && !cancelled.getAsBoolean()) wait();
                if (snapshot != active || cancelled.getAsBoolean()) throw new IOException("Область карты изменилась");
                if (job.failure != null) throw new IOException(job.failure.getMessage(), job.failure);
                if (job.bytes != null) return job.bytes;
                // The producer was cancelled before rendering. Elect another reader.
            }
        }
        try {
            workers.acquire();
            try {
                if (snapshot != active || cancelled.getAsBoolean()) return null;
                // Once started, finish for other readers even if the first stream closes.
                job.bytes = render(snapshot, name, z, x, y);
                return job.bytes;
            } finally { workers.release(); }
        } catch (IOException | RuntimeException failure) {
            if (!Thread.currentThread().isInterrupted()) {
                job.failure = failure instanceof IOException ? (IOException) failure
                    : new IOException("Не удалось открыть участок карты", failure);
            }
            throw failure;
        } finally {
            synchronized (this) {
                // A new snapshot can have an in-flight tile with the same XYZ.
                pending.remove(name, job);
                notifyAll();
            }
        }
    }

    private byte[] render(Snapshot snapshot, String name, int z, int x, int y) throws IOException {
        byte[] bytes = renderer.tile(snapshot.file, z, x, y, name.startsWith("overview/"));
        if (bytes == null || bytes.length > 4 * 1024 * 1024) throw new IOException("Слишком большой участок карты");
        synchronized (this) {
            if (snapshot != active) throw new IOException("Область карты изменилась");
            byte[] previous = cache.put(name, bytes);
            cachedBytes += bytes.length - (previous == null ? 0 : previous.length);
            Iterator<byte[]> iterator = cache.values().iterator();
            while (cachedBytes > MAX_CACHE || cache.size() > MAX_ENTRIES) {
                cachedBytes -= iterator.next().length; iterator.remove();
            }
        }
        return bytes;
    }
}
