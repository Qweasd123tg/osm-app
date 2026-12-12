package app.sloi.map;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

/** Private, immutable GTFS catalogues. Only the atomic current.json selects a revision. */
final class TransitPackStore {
    interface Progress { void update(String phase, long done, long total); }
    interface Builder {
        GtfsCatalog.Stats build(File archive, File output, BooleanSupplier cancelled, IntConsumer progress) throws IOException;
    }
    interface Connections { HttpURLConnection open(URL url) throws IOException; }

    private static final String FEED = "https://transport.orgp.spb.ru/Portal/transport/internalapi/gtfs/feed.zip";
    private static final int MIB = 1024 * 1024;
    private static final long LIMIT = 96L * MIB;
    private static final Pattern VERSION = Pattern.compile("t-[a-f0-9]{32}");
    private static final Pattern ROUTE = Pattern.compile("[1-9][0-9]{0,14}\\.json");
    // A recreated Activity may already own another executor while its predecessor exits.
    private static final Object WRITER = new Object();
    private final File root, pointer;
    private final Builder builder;
    private final Connections connections;
    private volatile Snapshot active;
    private volatile long generation;
    private volatile boolean closed;
    private Runnable abort;

    TransitPackStore(File filesDir) {
        this(filesDir, GtfsCatalog::build, url -> (HttpURLConnection) url.openConnection());
    }

    TransitPackStore(File filesDir, Builder builder, Connections connections) {
        root = new File(filesDir, "offline-transit");
        pointer = new File(root, "current.json");
        this.builder = builder;
        this.connections = connections;
    }

    /** Validate files and reclaim interrupted installs on the package worker.
     * A previous Activity may still be finishing its last write. */
    void restore() {
        synchronized (WRITER) {
            if (closed) return;
            active = recover();
            if (active != null || !pointer.exists()) sweep(active);
            else {
                // Leave the last edition in place if its manifest is damaged.
                remove(new File(root, "feed.tmp"));
                remove(new File(root, "current.tmp"));
            }
        }
    }

    private static final class Snapshot {
        final File folder;
        final String record;
        final Map<String, Long> sizes = new HashMap<>();

        Snapshot(File root, JSONObject meta, JSONObject files) throws IOException, JSONException {
            String version = meta.getString("version");
            if (!VERSION.matcher(version).matches() || meta.getInt("routes") < 1
                    || files.length() != meta.getInt("routes") + 1 || !files.has("index.json")
                    || meta.getInt("directions") < 1 || meta.getInt("stops") < 1 || meta.getLong("savedAt") <= 0) {
                throw invalid();
            }
            folder = new File(root, version);
            if (!Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS)) throw invalid();
            long bytes = 0;
            for (Iterator<String> names = files.keys(); names.hasNext();) {
                String name = names.next();
                boolean index = "index.json".equals(name);
                if (!index && !ROUTE.matcher(name).matches()) throw invalid();
                long size = files.getLong(name);
                if (size <= 0 || size > (index ? 4 : 2) * MIB || !matches(new File(folder, name), size)) throw invalid();
                sizes.put(name, size);
                bytes += size;
            }
            if (bytes > LIMIT || bytes != meta.getLong("bytes")) throw invalid();
            record = meta.toString();
        }
    }

    private static boolean matches(File file, long length) {
        return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() == length;
    }

    private static IOException invalid() { return new IOException("Неполный каталог транспорта"); }

    private Snapshot recover() {
        if (!pointer.isFile() || pointer.length() > 2 * MIB) return null;
        try {
            JSONObject data = new JSONObject(new String(Files.readAllBytes(pointer.toPath()), StandardCharsets.UTF_8));
            return new Snapshot(root, data.getJSONObject("record"), data.getJSONObject("files"));
        } catch (IOException | JSONException ignored) { return null; }
    }

    JSONObject record() {
        Snapshot snapshot = active;
        if (snapshot == null) return null;
        try { return new JSONObject(snapshot.record); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    InputStream open(String path) {
        Snapshot snapshot = active;
        if (closed || snapshot == null || path == null || path.length() > 64
                || !path.startsWith(snapshot.folder.getName() + "/")) return null;
        String name = path.substring(snapshot.folder.getName().length() + 1);
        Long size = snapshot.sizes.get(name);
        if (size == null || Files.isSymbolicLink(snapshot.folder.toPath())) return null;
        File file = new File(snapshot.folder, name);
        // An already-open descriptor remains readable after unlink on Android.
        try { return matches(file, size) ? new FileInputStream(file) : null; }
        catch (IOException unavailable) { return null; }
    }

    synchronized void cancel() {
        generation++;
        final Runnable action = abort;
        abort = null;
        // Android's disconnect and document provider close may themselves wait on a read.
        if (action != null) {
            Thread thread = new Thread(() -> {
                try { action.run(); } catch (RuntimeException ignored) { /* Already closed. */ }
            }, "sloi-transit-cancel");
            thread.setDaemon(true);
            thread.start();
        }
    }

    void close() { closed = true; cancel(); }

    private boolean cancelled(long token) {
        return closed || generation != token || Thread.currentThread().isInterrupted();
    }

    private void check(long token) throws InterruptedIOException {
        if (cancelled(token)) throw new InterruptedIOException("Подготовка транспорта отменена");
    }

    private synchronized void onCancel(long token, Runnable action) throws IOException {
        check(token);
        abort = action;
    }

    private synchronized void clearAbort() { abort = null; }

    private static final class Throttle {
        final Progress listener;
        long last;
        String previous;
        Throttle(Progress listener) { this.listener = listener; }
        void send(String phase, long done, long total, boolean force) {
            if (listener == null) return;
            long now = System.nanoTime();
            if (!force && phase.equals(previous) && now - last < 200_000_000L) return;
            previous = phase;
            last = now;
            listener.update(phase, done, total);
        }
    }

    void download(Progress listener) throws IOException { install(null, -1, listener); }

    void importPackage(InputStream input, long declaredBytes, Progress listener) throws IOException {
        if (input == null) throw new IOException("Не удалось открыть архив транспорта");
        install(input, declaredBytes, listener);
    }

    private void install(InputStream input, long declared, Progress listener) throws IOException {
        long token = generation;
        synchronized (WRITER) {
            File archive = new File(root, "feed.tmp");
            File folder = new File(root, "t-" + UUID.randomUUID().toString().replace("-", ""));
            File next = new File(root, "current.tmp");
            Throttle progress = new Throttle(listener);
            boolean published = false;
            try {
                try (InputStream source = input) {
                    check(token);
                    if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Не удалось создать папку транспорта");
                    // Reclaim leftovers after a process death before allocating another archive.
                    restore();
                    check(token);
                    if (source == null) fetch(archive, progress, token);
                    else {
                        onCancel(token, () -> { try { source.close(); } catch (IOException ignored) {} });
                        copy(source, archive, declared, "import", progress, token);
                    }
                } finally { clearAbort(); }
                check(token);
                if (!folder.mkdir()) throw new IOException("Не удалось создать каталог маршрутов");
                progress.send("build", 0, 100, true);
                GtfsCatalog.Stats stats = builder.build(archive, folder, () -> cancelled(token),
                        value -> progress.send("build", Math.min(99, Math.max(0, value)), 100, false));
                check(token);
                Snapshot snapshot = prepare(folder, stats, next, token);
                progress.send("build", 100, 100, true);
                // A cancellation must observe either the previous snapshot or
                // the committed one, never a new manifest with an old record.
                synchronized (this) {
                    check(token);
                    Files.move(next.toPath(), pointer.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    active = snapshot;
                    published = true;
                }
                sweep(snapshot);
            } catch (IOException error) {
                check(token);
                throw error;
            } finally {
                archive.delete();
                next.delete();
                if (!published) remove(folder);
            }
        }
    }

    private void fetch(File archive, Throttle progress, long token) throws IOException {
        HttpURLConnection connection = connections.open(new URL(FEED));
        try {
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(15_000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept-Encoding", "identity");
            onCancel(token, connection::disconnect);
            progress.send("download", 0, 0, true);
            check(token);
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) throw new IOException("Архив транспорта недоступен: HTTP " + code);
            long declared = connection.getContentLengthLong();
            if (declared > LIMIT) throw tooLarge();
            try (InputStream input = connection.getInputStream()) {
                copy(input, archive, declared, "download", progress, token);
            }
        } catch (SocketTimeoutException timeout) {
            throw new IOException("Сервер транспорта не ответил вовремя", timeout);
        } finally {
            clearAbort();
            connection.disconnect();
        }
    }

    private static IOException tooLarge() { return new IOException("Архив транспорта больше 96 МиБ"); }

    private void copy(InputStream input, File archive, long declared, String phase, Throttle progress, long token) throws IOException {
        if (declared > LIMIT) throw tooLarge();
        byte[] buffer = new byte[64 * 1024];
        long done = 0;
        progress.send(phase, 0, Math.max(0, declared), false);
        try (FileOutputStream out = new FileOutputStream(archive)) {
            while (true) {
                check(token);
                int n = input.read(buffer);
                if (n < 0) break;
                done += n;
                if (done > LIMIT) throw tooLarge();
                if (declared > 0 && done > declared) throw new IOException("Размер архива не совпадает");
                out.write(buffer, 0, n);
                progress.send(phase, done, Math.max(0, declared), false);
            }
        }
        check(token);
        if (done == 0 || (declared > 0 && done != declared)) throw new IOException("Архив транспорта получен не полностью");
        progress.send(phase, done, done, true);
    }

    private Snapshot prepare(File folder, GtfsCatalog.Stats stats, File next, long token) throws IOException {
        File[] output = folder.listFiles();
        if (output == null || output.length != stats.routes + 1) throw invalid();
        try {
            long bytes = 0;
            JSONObject files = new JSONObject();
            for (File file : output) {
                check(token);
                long size = file.length();
                bytes += size;
                files.put(file.getName(), size);
            }
            JSONObject record = new JSONObject().put("version", folder.getName()).put("routes", stats.routes)
                    .put("directions", stats.directions).put("stops", stats.stops)
                    .put("bytes", bytes).put("savedAt", System.currentTimeMillis());
            Snapshot snapshot = new Snapshot(root, record, files);
            byte[] manifest = new JSONObject().put("record", record).put("files", files)
                    .toString().getBytes(StandardCharsets.UTF_8);
            if (manifest.length > 2 * MIB) throw invalid();
            try (FileOutputStream out = new FileOutputStream(next)) {
                out.write(manifest);
                out.getFD().sync();
            }
            return snapshot;
        } catch (JSONException error) { throw new IOException("Не удалось сохранить каталог транспорта", error); }
    }

    void delete() throws IOException {
        synchronized (WRITER) {
            check(generation);
            Files.deleteIfExists(pointer.toPath());
            active = null;
            sweep(null);
        }
    }

    private void sweep(Snapshot keep) {
        File[] entries = root.listFiles();
        if (entries == null) return;
        for (File entry : entries) {
            String name = entry.getName();
            if (keep != null && keep.folder.equals(entry)) continue;
            if (VERSION.matcher(name).matches() || name.equals("feed.tmp") || name.equals("current.tmp")) remove(entry);
        }
    }

    private static void remove(File file) {
        if (Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            File[] files = file.listFiles();
            if (files != null) for (File child : files) child.delete();
        }
        file.delete();
    }
}
