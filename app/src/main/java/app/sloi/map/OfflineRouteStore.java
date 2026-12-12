package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

/** Offline route data follows the installed extract, independently of the map
 * and address indexes. A failed build must not prevent using those indexes. */
final class OfflineRouteStore {
    interface Builder { int build(OfflinePlaceStore.Source source, File target, CityRoutingIndex.Progress callback) throws IOException; }

    private static final String FORMAT = "walk-bike-3";
    private static final ZoneId CITY_ZONE = ZoneId.of("Europe/Moscow");
    private final Clock clock;
    private final File directory;
    private final Builder builder;
    private volatile long generation;
    private volatile boolean closed;
    private volatile Snapshot active;
    private String desired;

    // A reader can finish its current A* expansion while a city is replaced.
    // Closing the mapping is deferred until its last reader has returned.
    private static final class Snapshot {
        final StreetGraph graph;
        final CityPackStore.Bbox bounds;
        final String filename, id;
        final long bytes;
        private int readers;
        private boolean retired;

        Snapshot(OfflinePlaceStore.Source source, File file, String filename) throws IOException {
            this.graph = new StreetGraph(file);
            if (graph.vertices() == 0) { graph.close(); throw new IOException("Нет доступных путей"); }
            bounds = source.bounds; id = source.id; this.filename = filename; bytes = file.length();
        }
        synchronized boolean borrow() {
            if (retired) return false;
            readers++; return true;
        }
        synchronized void release() {
            if (--readers == 0 && retired) graph.close();
        }
        synchronized void retire() {
            retired = true;
            if (readers == 0) graph.close();
        }
    }

    OfflineRouteStore(File filesDir) {
        this(new File(filesDir, "offline-routing"), CityRoutingIndex::build);
    }

    OfflineRouteStore(File directory, Builder builder) {
        this(directory, builder, Clock.systemUTC());
    }

    OfflineRouteStore(File directory, Builder builder, Clock clock) {
        this.directory = directory; this.builder = builder; this.clock = clock;
    }

    private static String filename(OfflinePlaceStore.Source source) {
        String key = source.id + "\n" + source.revision;
        return FORMAT + "-" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)) + ".graph";
    }

    synchronized void cancel() { generation++; }

    synchronized void close() {
        closed = true; generation++;
        releaseSnapshot();
    }

    private void releaseSnapshot() {
        Snapshot previous = active;
        active = null;
        if (previous != null) previous.retire();
    }

    private void check(long current) throws IOException {
        if (closed || generation != current || Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Подготовка маршрутов отменена");
        }
    }

    void retain(List<OfflinePlaceStore.Source> sources) throws IOException {
        OfflinePlaceStore.Source source = sources.isEmpty() ? null : sources.get(0);
        String name = source == null ? "" : filename(source);
        long current;
        synchronized (this) {
            if (closed || Thread.currentThread().isInterrupted()) return;
            current = ++generation;
            desired = name;
            if (active != null && name.equals(active.filename) && new File(directory, name).isFile()) return;
            releaseSnapshot();
        }
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) {
            check(current);
            if ((file.getName().endsWith(".graph") && !name.equals(file.getName()))
                || (file.getName().endsWith(".tmp") && file.lastModified() < System.currentTimeMillis() - 300_000L)) file.delete();
        }
        if (source == null || !source.unchanged()) return;
        File file = new File(directory, name);
        if (!file.isFile()) return;
        Snapshot previous;
        try { previous = new Snapshot(source, file, name); }
        catch (InterruptedIOException stopped) { throw stopped; }
        catch (IOException invalid) { return; } // Rebuild on truncation or a CRC mismatch.
        synchronized (this) {
            if (closed || generation != current || !source.unchanged()) { previous.retire(); return; }
            active = previous;
        }
    }

    void ensure(OfflinePlaceStore.Source source, CityRoutingIndex.Progress progress) throws IOException {
        final long current;
        final String name = filename(source);
        synchronized (this) {
            current = generation;
            check(current);
            if (!name.equals(desired) || !source.unchanged()) throw new IOException("Пакет города изменился");
            if (active != null) return;
        }
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Не удалось создать каталог маршрутов");
        File temporary = File.createTempFile(FORMAT + "-", ".tmp", directory);
        Snapshot prepared = null;
        try {
            int vertices = builder.build(source, temporary, (scanned, total) -> {
                check(current);
                if (progress != null) progress.update(scanned, total);
            });
            check(current);
            if (vertices < 2) throw new IOException("В пакете нет доступных путей");
            prepared = new Snapshot(source, temporary, name);
            synchronized (this) {
                check(current);
                if (!source.unchanged() || !name.equals(desired) || prepared.graph.vertices() != vertices) {
                    throw new IOException("Пакет города изменился");
                }
                Files.move(temporary.toPath(), new File(directory, name).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                active = prepared;
                prepared = null;
            }
        } finally {
            if (prepared != null) prepared.retire();
            temporary.delete();
        }
    }

    JSONObject record() {
        Snapshot snapshot = active;
        if (snapshot == null) return null;
        CityPackStore.Bbox b = snapshot.bounds;
        try {
            return new JSONObject().put("id", snapshot.id).put("version", snapshot.filename).put("bytes", snapshot.bytes)
                .put("vertices", snapshot.graph.vertices()).put("bounds", new JSONArray()
                    .put(new JSONArray().put(b.west).put(b.south))
                    .put(new JSONArray().put(b.east).put(b.north)));
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static double[] point(JSONArray pair, CityPackStore.Bbox b) throws JSONException, IOException {
        if (pair.length() != 2 || !(pair.get(0) instanceof Number) || !(pair.get(1) instanceof Number))
            throw new IOException("Выберите точку на карте");
        double x = pair.getDouble(0), y = pair.getDouble(1);
        if (!(x >= b.west && x <= b.east && y >= b.south && y <= b.north))
            throw new IOException("Точка за пределами скачанного города");
        return new double[]{x, y};
    }

    // The extract contains scheduled closures, not a live bridge feed.
    // Exclude the whole local window if this trip could overlap any part of it.
    static boolean drawbridgeWindow(ZonedDateTime start, long travelSeconds) {
        ZonedDateTime end = start.plusSeconds(travelSeconds);
        for (ZonedDateTime day = start.toLocalDate().atStartOfDay(start.getZone());
             !day.isAfter(end); day = day.plusDays(1)) {
            if (day.getMonthValue() >= 4 && day.getMonthValue() <= 11
                    && start.isBefore(day.plusHours(6)) && !end.isBefore(day.plusHours(1))) return true;
        }
        return false;
    }

    String plan(String payload) throws IOException {
        Snapshot snapshot = active;
        if (snapshot == null || !snapshot.borrow()) throw new IOException("Локальные маршруты ещё не готовы");
        try {
            if (payload == null || payload.length() > 1024) throw new IOException("Некорректный запрос маршрута");
            JSONObject request = new JSONObject(payload);
            String mode = request.getString("mode");
            if (!"walk".equals(mode) && !"bicycle".equals(mode)) throw new IOException("Этот способ требует сети");
            double[] from = point(request.getJSONArray("from"), snapshot.bounds);
            double[] to = point(request.getJSONArray("to"), snapshot.bounds);
            boolean bike = "bicycle".equals(mode);
            ZonedDateTime departure = ZonedDateTime.now(clock.withZone(CITY_ZONE));
            LocalPathfinder.Result result = LocalPathfinder.find(snapshot.graph, bike, from[0], from[1], to[0], to[1]);
            if (result == null) throw new IOException("В скачанной карте путь не найден. Попробуйте точку ближе к улице.");
            if (result.drawbridge && drawbridgeWindow(departure, (long) Math.ceil(result.distance / (bike ? 4 : 1.32)))) {
                result = LocalPathfinder.find(snapshot.graph, bike, from[0], from[1], to[0], to[1], true);
                if (result == null) throw new IOException("Возможна разводка мостов. В скачанной карте обход не найден.");
            }
            if (result.coordinates.length < 2 || result.coordinates.length > 20_000) throw new IOException("Слишком длинный путь");
            StringBuilder points = new StringBuilder(result.coordinates.length * 28);
            points.append("{\"distance\":").append(result.distance)
                .append(",\"drawbridge\":").append(result.drawbridge)
                .append(",\"startGap\":").append(result.startGap).append(",\"endGap\":").append(result.endGap)
                .append(",\"coordinates\":[");
            for (int i = 0; i < result.coordinates.length; i++) {
                double[] p = result.coordinates[i];
                if (i != 0) points.append(',');
                points.append('[').append(p[0]).append(',').append(p[1]).append(']');
            }
            if (snapshot != active || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Маршрут отменён");
            return points.append("]}").toString();
        } catch (JSONException invalid) { throw new IOException("Некорректные точки маршрута", invalid); }
        finally { snapshot.release(); }
    }
}
