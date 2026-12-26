package app.sloi.map;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.os.CancellationSignal;

import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.io.WKBReader;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.ProtocolException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.CRC32;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;

/**
 * Small, deliberately UI-free store for BBBike GeoPackage city extracts.  All data is retained
 * locally; the only network operations are an explicit metadata refresh and a requested download.
 */
final class CityPackStore {
    static final String ID = "saint-petersburg";
    private static final String NAME = "Санкт-Петербург";
    private static final String ZIP_NAME = "SanktPetersburg.osm.geopackage.zip";
    private static final String ZIP_URL = "https://download.bbbike.org/osm/bbbike/SanktPetersburg/" + ZIP_NAME;
    private static final String CHECKSUM_URL = "https://download.bbbike.org/osm/bbbike/SanktPetersburg/CHECKSUM.txt";
    private static final long KNOWN_DOWNLOAD_BYTES = 97_586_660L;
    // Measured GeoPackage + address index + street tiles index + walking/cycling graph.
    private static final long KNOWN_INSTALLED_BYTES = 439_130_016L;
    private static final long MAX_DOWNLOAD_BYTES = 180L * 1024L * 1024L;
    private static final long MAX_UNCOMPRESSED_BYTES = 512L * 1024L * 1024L;
    private static final int MAX_QUERY_ROWS = 5_000;
    private static final long MAX_QUERY_GEOMETRY_BYTES = 20L * 1024L * 1024L;
    private static final int MAX_VIEWPORT_QUERY_ROWS = 1_500;
    private static final long MAX_VIEWPORT_GEOMETRY_BYTES = 4L * 1024L * 1024L;
    private static final int MAX_VIEWPORT_COORDINATES = 250_000;
    private static final String SOURCE = "BBBike OpenStreetMap extract";
    private static final String LICENSE = "Open Database License (ODbL)";

    private final File packsDir;
    private final File stagingDir;
    private final Set<HttpsURLConnection> activeConnections = Collections.synchronizedSet(new HashSet<HttpsURLConnection>());
    private final ThreadPoolExecutor disconnectExecutor = new ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(4), runnable -> {
            Thread thread = new Thread(runnable, "sloi-city-disconnect"); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.DiscardPolicy());
    /** Guards only installed-pack visibility; downloads and index construction must not block it. */
    private final Object ioLock = new Object();
    private final Set<ViewportReader> viewportReaders = new HashSet<>();
    private boolean closed;
    private long installGeneration;
    private volatile boolean downloadInProgress;

    CityPackStore(File root) {
        if (root == null) throw new IllegalArgumentException("root is required");
        this.packsDir = requireDirectory(new File(root, "city-packs"));
        this.stagingDir = requireDirectory(new File(packsDir, "staging"));
        disconnectExecutor.allowCoreThreadTimeOut(true);
        try { recoverImportedPair(packsDir); }
        catch (IOException error) { throw new IllegalStateException("Cannot recover imported city pack", error); }
        cleanupPartFiles(stagingDir, resumableArchive());
    }

    interface ProgressListener { void onProgress(String phase, long current, long total); }

    /** One gate per installation; byte reads and cancellation remain synchronous. */
    static final class ThrottledProgress implements ProgressListener {
        private static final long INTERVAL_NANOS = 150_000_000L;
        private final ProgressListener listener;
        private final java.util.function.LongSupplier clock;
        private String phase;
        private long lastAt, lastCurrent, lastTotal;

        ThrottledProgress(ProgressListener listener, java.util.function.LongSupplier clock) {
            this.listener = listener;
            this.clock = clock;
        }

        @Override public void onProgress(String nextPhase, long current, long total) {
            if (listener == null) return;
            boolean changedPhase = !nextPhase.equals(phase);
            if (!changedPhase && current == lastCurrent && total == lastTotal) return;
            long now = clock.getAsLong();
            boolean firstBytes = lastCurrent == 0 && current > 0;
            if (!changedPhase && !firstBytes && current != 0 && !(total > 0 && current == total)
                && now - lastAt < INTERVAL_NANOS) return;
            phase = nextPhase;
            lastAt = now;
            lastCurrent = current;
            lastTotal = total;
            listener.onProgress(nextPhase, current, total);
        }
    }

    /** Returns a stable one-pack catalog. refreshRemote performs a lightweight live BBBike HEAD. */
    String listPacksJson(boolean refreshRemote) {
        RemoteInfo info = refreshRemote ? headRemote() : new RemoteInfo(KNOWN_DOWNLOAD_BYTES, null, false);
        File installed = installedFile(ID);
        File metadata = metadataFile(ID);
        PackMeta local = readMeta(metadata);
        String status = installed.isFile() && local != null ? "installed" : "not_installed";
        CityArchiveDownloader.Resume resume = CityArchiveDownloader.getResume(archivePart(), MAX_DOWNLOAD_BYTES);
        long downloadBytes = resume != null ? resume.total : info.length > 0 ? info.length : KNOWN_DOWNLOAD_BYTES;
        long installedBytes = installed.isFile() ? installed.length() : 0L;
        String updatedAt = local != null && local.date != null ? local.date : info.lastModified;
        String revision = "installed".equals(status) ? revision(installed, local) : null;
        return "{\"packs\":[{\"id\":\"" + ID + "\",\"name\":\"" + NAME + "\",\"bounds\":{\"south\":59.796,\"west\":30.042,\"north\":60.071,\"east\":30.63},"
            + "\"status\":\"" + status + "\",\"downloadBytes\":" + downloadBytes + ",\"installedBytes\":" + installedBytes
            + ",\"resumeBytes\":" + (resume == null ? 0 : resume.offset)
            + ",\"expectedInstalledBytes\":" + KNOWN_INSTALLED_BYTES + ",\"date\":" + jsonString(updatedAt) + ",\"updatedAt\":" + jsonString(updatedAt)
            + ",\"revision\":" + jsonString(revision)
            + ",\"validation\":" + jsonString(local == null ? null : local.validation)
            + ",\"imported\":" + (local != null && local.validation.startsWith("Imported"))
            + ",\"source\":" + jsonString(local != null && local.validation.startsWith("Imported") ? "Локальный файл OpenStreetMap" : SOURCE)
            + ",\"license\":\"" + LICENSE + "\",\"url\":\"" + ZIP_URL
            + "\",\"remoteChecked\":" + info.checked + "}]}";
    }

    /** Imports a user-selected local ZIP/GPKG without contacting CHECKSUM.txt or any server. */
    void importPackage(String id, InputStream input, String displayName, long declaredBytes,
            ProgressListener listener) throws IOException {
        requireId(id);
        if (input == null) throw new IOException("Не удалось открыть выбранный файл");
        final long generation;
        synchronized (ioLock) { generation = installGeneration; }
        ProgressListener progress = new ThrottledProgress(listener, System::nanoTime);
        File incoming = new File(stagingDir, ID + ".import.part");
        File prepared = new File(stagingDir, ID + ".import.gpkg.tmp");
        File preparedMeta = new File(stagingDir, ID + ".import.meta.ready");
        downloadInProgress = true;
        try {
            deleteQuietly(incoming); deleteQuietly(prepared); deleteQuietly(preparedMeta);
            boolean zipped;
            try (BufferedInputStream source = new BufferedInputStream(input)) {
                source.mark(16);
                byte[] header = new byte[16];
                int at = 0;
                while (at < header.length) {
                    int count = source.read(header, at, header.length - at);
                    if (count < 0) break;
                    at += count;
                }
                source.reset();
                zipped = isZipHeader(header, at);
                if (!zipped && !isSqliteHeader(header, at)) throw new IOException("Выберите ZIP или GeoPackage (.gpkg) с данными города");
                copyImportedInput(source, incoming, declaredBytes, zipped ? MAX_DOWNLOAD_BYTES : MAX_UNCOMPRESSED_BYTES, progress);
            }
            checkInstallCurrent(generation);
            if (zipped) extractGeoPackage(incoming, prepared, progress);
            else if (!incoming.renameTo(prepared)) throw new IOException("Не удалось подготовить импортированный файл");
            progress(progress, "import-check", 0, 1);
            validateImportedGeoPackage(prepared);
            progress(progress, "import-check", 1, 1);
            checkInstallCurrent(generation);
            progress(progress, "index", 0, 1);
            buildIndex(prepared);
            progress(progress, "index", 1, 1);
            checkInstallCurrent(generation);
            String safeName = displayName == null ? "" : displayName.replaceAll("[\\p{Cntrl}]", " ").trim();
            if (safeName.length() > 100) safeName = safeName.substring(0, 100);
            String validation = "Imported " + (zipped ? "ZIP CRC + " : "") + "GeoPackage EPSG/schema/bounds + SQLite quick_check"
                + (safeName.isEmpty() ? "" : " [" + safeName + "]");
            writeMeta(preparedMeta, new PackMeta(prepared.length(), java.time.Instant.now().toString(), validation));
            synchronized (ioLock) {
                checkInstallCurrent(generation);
                closeViewportReaders();
                installImportedPair(prepared, preparedMeta, packsDir);
                discardArchive();
                deleteQuietly(readyFile(id)); deleteSqliteSidecars(readyFile(id));
            }
            progress(progress, "ready", 1, 1);
        } finally {
            downloadInProgress = false;
            deleteQuietly(incoming); deleteQuietly(prepared); deleteQuietly(preparedMeta);
            deleteSqliteSidecars(prepared);
        }
    }

    private void checkInstallCurrent(long generation) throws IOException {
        checkCancelled();
        synchronized (ioLock) {
            if (generation != installGeneration) throw new IOException("Установка отменена");
        }
    }

    static boolean isZipHeader(byte[] bytes, int length) {
        return length >= 4 && bytes[0] == 'P' && bytes[1] == 'K'
            && ((bytes[2] == 3 && bytes[3] == 4) || (bytes[2] == 5 && bytes[3] == 6));
    }

    static boolean isSqliteHeader(byte[] bytes, int length) {
        byte[] magic = "SQLite format 3\u0000".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (length < magic.length) return false;
        for (int i = 0; i < magic.length; i++) if (bytes[i] != magic[i]) return false;
        return true;
    }

    static long copyImportedInput(InputStream input, File target, long declaredBytes,
            long maximum, ProgressListener listener) throws IOException {
        if (declaredBytes > maximum) throw new IOException("Файл городского пакета слишком большой");
        progress(listener, "import-copy", 0, declaredBytes > 0 ? declaredBytes : 0);
        long done = 0;
        try (FileOutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[32768];
            for (int count; (count = input.read(buffer)) != -1;) {
                checkCancelled();
                if (count == 0) continue;
                done += count;
                if (done > maximum) throw new IOException("Файл городского пакета слишком большой");
                output.write(buffer, 0, count);
                progress(listener, "import-copy", done, declaredBytes > 0 ? declaredBytes : 0);
            }
            if (done == 0 || (declaredBytes >= 0 && done != declaredBytes)) throw new IOException("Выбранный файл скопирован не полностью");
            output.getFD().sync();
        }
        progress(listener, "import-copy", done, done);
        return done;
    }

    /** Downloads, validates and atomically installs a pack. Invoke from a worker thread. */
    void download(String id, ProgressListener listener) throws IOException {
        requireId(id); final long generation; synchronized (ioLock) { generation = installGeneration; }
        listener = new ThrottledProgress(listener, System::nanoTime);
        downloadInProgress = true;
        File zipPart = archivePart();
        File gpkgTmp = new File(stagingDir, ID + ".gpkg.tmp");
        File ready = readyFile(ID);
        File preparedMeta = new File(stagingDir, ID + ".download-meta.tmp");
        try {
            cleanupPartFiles(stagingDir, resumableArchive());
            progress(listener, "metadata", 0, 1);
            if (ready.isFile()) {
                try { validateGeoPackage(ready); }
                catch (IOException invalidReady) {
                    deleteQuietly(ready);
                    deleteSqliteSidecars(ready);
                }
            }
            String updatedAt = null;
            if (!ready.isFile()) {
                String expectedMd5 = fetchChecksum(generation, connections(CHECKSUM_URL, "text/plain", generation));
                checkInstallCurrent(generation);
                progress(listener, "metadata", 1, 1);
                updatedAt = downloadArchive(zipPart, expectedMd5, generation, listener);
                try {
                    if (!expectedMd5.equalsIgnoreCase(md5(zipPart)))
                        throw new IOException("Архив BBBike изменился во время загрузки. Повторите загрузку.");
                    extractGeoPackage(zipPart, gpkgTmp, listener);
                    validateGeoPackage(gpkgTmp);
                    synchronized (ioLock) {
                        checkInstallCurrent(generation);
                        atomicReplace(gpkgTmp, ready);
                        discardArchive();
                    }
                } catch (IOException | RuntimeException error) {
                    synchronized (ioLock) {
                        if (generation == installGeneration && !Thread.currentThread().isInterrupted()) discardArchive();
                    }
                    throw error;
                }
            }
            progress(listener, "index", 0, 1);
            buildIndex(ready);
            progress(listener, "index", 1, 1);
            checkInstallCurrent(generation);
            if (updatedAt == null) updatedAt = java.time.Instant.ofEpochMilli(ready.lastModified()).toString();
            writeMeta(preparedMeta, new PackMeta(ready.length(), updatedAt, "MD5 + ZIP CRC + GeoPackage EPSG/schema"));
            synchronized (ioLock) {
                checkInstallCurrent(generation);
                closeViewportReaders();
                installImportedPair(ready, preparedMeta, packsDir);
                discardArchive();
            }
            progress(listener, "ready", 1, 1);
        } finally {
            if (CityArchiveDownloader.getResume(zipPart, MAX_DOWNLOAD_BYTES) == null) deleteQuietly(zipPart);
            deleteQuietly(gpkgTmp);
            deleteSqliteSidecars(gpkgTmp);
            deleteQuietly(preparedMeta);
            downloadInProgress = false;
        }
    }

    /** Cancels visibility immediately; Android disconnect may block and must not hold JS/task locks. */
    void cancelActiveRequests() {
        synchronized (ioLock) { installGeneration++; }
        HttpsURLConnection[] snapshot;
        synchronized (activeConnections) {
            snapshot = activeConnections.toArray(new HttpsURLConnection[0]);
            activeConnections.clear();
        }
        for (HttpsURLConnection connection : snapshot) disconnectExecutor.execute(() -> {
            try { connection.disconnect(); } catch (RuntimeException ignored) { /* Socket already timed out/closed. */ }
        });
    }

    void close() {
        synchronized (ioLock) {
            closed = true;
            closeViewportReaders();
        }
        cancelActiveRequests();
        disconnectExecutor.shutdown();
    }

    void cancelDownload(String id) {
        requireId(id);
        cancelActiveRequests();
        synchronized (ioLock) {
            discardArchive();
            deleteQuietly(readyFile(id));
            deleteSqliteSidecars(readyFile(id));
        }
    }

    void delete(String id) {
        cancelDownload(id);
        synchronized (ioLock) {
            closeViewportReaders();
            deleteQuietly(installedFile(id)); deleteQuietly(metadataFile(id));
            if (!downloadInProgress) cleanupPartFiles(stagingDir, null);
        }
    }

    /** null means no installed city pack fully covers the requested box. Database handles never escape. */
    PackSelection loadBuildings(double south, double west, double north, double east) throws IOException {
        synchronized (ioLock) {
        Bbox request = new Bbox(south, west, north, east);
        File file = installedFile(ID); PackMeta meta = readMeta(metadataFile(ID));
        if (!file.isFile() || meta == null || !PETERSBURG_BOUNDS.covers(request)) return null;
        SQLiteDatabase db = null; Cursor cursor = null;
        List<PackedFeature> result = new ArrayList<PackedFeature>();
        try {
            db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY);
            Schema schema = schema(db);
            String nameExpression = schema.nameColumn == null ? "NULL" : "m." + qi(schema.nameColumn);
            String tagsExpression = schema.tagsColumn == null ? "NULL" : "m." + qi(schema.tagsColumn);
            String buildingExpression = schema.buildingColumn == null ? "NULL" : "m." + qi(schema.buildingColumn);
            String q = "SELECT m." + qi(schema.idColumn) + ",m." + qi(schema.geometryColumn) + "," + nameExpression + "," + tagsExpression + "," + buildingExpression
                + " FROM sloi_city_rtree r JOIN sloi_city_features f ON f.index_id=r.id JOIN " + qi(schema.table) + " m ON m." + qi(schema.idColumn) + "=f.feature_id"
                + " WHERE r.maxx>=? AND r.minx<=? AND r.maxy>=? AND r.miny<=? LIMIT " + (MAX_QUERY_ROWS + 1);
            cursor = db.rawQuery(q, new String[] {String.valueOf(west), String.valueOf(east), String.valueOf(south), String.valueOf(north)});
            WKBReader reader = new WKBReader(); long bytes = 0; int rows = 0;
            while (cursor.moveToNext()) {
                if (++rows > MAX_QUERY_ROWS) throw new IOException("Приблизьте карту для расчёта теней: в видимой области слишком много зданий");
                byte[] gpkg = cursor.isNull(1) ? null : cursor.getBlob(1);
                if (gpkg == null) continue;
                if (gpkg.length > MAX_QUERY_GEOMETRY_BYTES || bytes + gpkg.length > MAX_QUERY_GEOMETRY_BYTES) throw new IOException("Приблизьте карту для расчёта теней: слишком много данных о зданиях");
                Geometry geometry = readGeoPackageGeometry(gpkg, reader);
                if (geometry == null || geometry.isEmpty()) continue;
                bytes += gpkg.length;
                String name = cursor.isNull(2) ? null : cursor.getString(2);
                Map<String, String> tags = parseHstore(cursor.isNull(3) ? null : cursor.getString(3));
                if (!cursor.isNull(4) && cursor.getString(4).length() > 0) tags.put("building", cursor.getString(4));
                if (name == null || name.length() == 0) name = tags.get("name");
                result.add(new PackedFeature(cursor.getLong(0), geometry, tags, name, SOURCE));
            }
            String revision = revision(file, meta);
            return new PackSelection(ID, NAME, PETERSBURG_BOUNDS, revision, result);
        } catch (Exception e) {
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Cannot read installed city pack", e);
        } finally { if (cursor != null) cursor.close(); if (db != null) db.close(); }
        }
    }

    /**
     * Cancellation belongs to one viewport batch. Native cancellation must
     * be callable even while the worker holds ioLock inside SQLite.
     */
    static final class ViewportCancellation {
        private volatile boolean cancelled;
        private CancellationSignal sqlSignal;

        void check() throws IOException {
            checkCancelled();
            if (cancelled) throw new IOException("Cancelled");
        }

        synchronized CancellationSignal sqlSignal() throws IOException {
            check();
            if (sqlSignal == null) sqlSignal = new CancellationSignal();
            return sqlSignal;
        }

        void cancel() {
            final CancellationSignal signal;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                signal = sqlSignal;
            }
            // SQLite's cancellation listener interrupts the native query.
            // Neither the installed-pack lock nor a bridge lock is held.
            if (signal != null) signal.cancel();
        }
    }

    /** One lazy read-only SQLite connection per viewport request. */
    ViewportReader openViewportReader() {
        return openViewportReader(new ViewportCancellation());
    }

    ViewportReader openViewportReader(ViewportCancellation cancellation) {
        synchronized (ioLock) {
            ViewportReader reader = new ViewportReader(cancellation);
            if (closed) reader.closed = true;
            else viewportReaders.add(reader);
            return reader;
        }
    }

    // Installed files can be renamed or deleted while a batch is between
    // tiles. Release the corresponding SQLite pools before changing the pair.
    // A running query retains the same ioLock used by the old tile reader.
    private void closeViewportReaders() {
        for (ViewportReader reader : new ArrayList<>(viewportReaders)) reader.close();
    }

    /** Owns a lazily opened database and its SQL for one viewport batch. */
    final class ViewportReader implements AutoCloseable {
        private final ViewportCancellation cancellation;
        private SQLiteDatabase db;
        private String query, batchRevision;
        private boolean revisionSelected;
        private volatile boolean closed;

        private ViewportReader(ViewportCancellation cancellation) {
            this.cancellation = cancellation;
        }

        String currentRevision() throws IOException {
            synchronized (ioLock) {
                checkActive();
                String revision = installedViewportRevision();
                checkActive();
                if (revisionSelected && !java.util.Objects.equals(batchRevision, revision)) {
                    close();
                    throw new IOException("City pack changed during viewport request");
                }
                batchRevision = revision;
                revisionSelected = true;
                return revision;
            }
        }

        void checkActive() throws IOException {
            cancellation.check();
            if (closed) throw new IOException("City pack changed or viewport reader was closed");
        }

        private void openDatabase() throws IOException {
            checkActive();
            if (db != null) return;
            SQLiteDatabase connection = SQLiteDatabase.openDatabase(installedFile(ID).getPath(), null, SQLiteDatabase.OPEN_READONLY);
            try {
                Schema schema = schema(connection, cancellation.sqlSignal());
                String nameExpression = schema.nameColumn == null ? "NULL" : "m." + qi(schema.nameColumn);
                String tagsExpression = schema.tagsColumn == null ? "NULL" : "m." + qi(schema.tagsColumn);
                String buildingExpression = schema.buildingColumn == null ? "NULL" : "m." + qi(schema.buildingColumn);
                query = "SELECT m." + qi(schema.idColumn) + ",m." + qi(schema.geometryColumn) + ","
                    + nameExpression + "," + tagsExpression + "," + buildingExpression
                    + " FROM sloi_city_rtree r JOIN sloi_city_features f ON f.index_id=r.id JOIN "
                    + qi(schema.table) + " m ON m." + qi(schema.idColumn) + "=f.feature_id"
                    + " WHERE r.maxx>=? AND r.minx<=? AND r.maxy>=? AND r.miny<=?"
                    + " ORDER BY m." + qi(schema.idColumn) + " ASC LIMIT " + (MAX_VIEWPORT_QUERY_ROWS + 1);
                db = connection;
            } finally {
                if (db == null) connection.close();
            }
        }

        /**
         * A tile may partly lie outside the city envelope and yield no rows.
         * A missing pack yields null so the bridge distinguishes an empty tile.
         */
        ViewportSelection load(double south, double west, double north, double east) throws IOException {
            Bbox request = new Bbox(south, west, north, east);
            synchronized (ioLock) {
                String revision = currentRevision();
                if (revision == null) return null;
                if (!PETERSBURG_BOUNDS.intersects(request)) {
                    return new ViewportSelection(ID, revision, Collections.<PackedFeature>emptyList());
                }

                List<PackedFeature> result = new ArrayList<PackedFeature>();
                try {
                    openDatabase();
                    try (Cursor cursor = db.rawQuery(query, new String[] {
                        String.valueOf(west), String.valueOf(east), String.valueOf(south), String.valueOf(north)
                    }, cancellation.sqlSignal())) {
                        WKBReader reader = new WKBReader();
                        long bytes = 0;
                        int rows = 0;
                        int coordinates = 0;
                        for (;;) {
                            checkActive();
                            if (!cursor.moveToNext()) break;
                            checkActive();
                            if (++rows > MAX_VIEWPORT_QUERY_ROWS) throw new ViewportTooDenseException("Tile contains more than 1500 buildings");
                            byte[] gpkg = cursor.isNull(1) ? null : cursor.getBlob(1);
                            if (gpkg == null) continue;
                            if (gpkg.length > MAX_VIEWPORT_GEOMETRY_BYTES || bytes + gpkg.length > MAX_VIEWPORT_GEOMETRY_BYTES) {
                                throw new ViewportTooDenseException("Tile geometry exceeds the 4 MiB safety limit");
                            }
                            bytes += gpkg.length;
                            checkActive();
                            Geometry geometry = readGeoPackageGeometry(gpkg, reader);
                            checkActive();
                            if (geometry == null || geometry.isEmpty()) continue;
                            int nextCoordinates = coordinates + geometry.getNumPoints();
                            if (nextCoordinates > MAX_VIEWPORT_COORDINATES) {
                                throw new ViewportTooDenseException("Tile coordinate budget is exceeded");
                            }
                            coordinates = nextCoordinates;
                            String name = cursor.isNull(2) ? null : cursor.getString(2);
                            Map<String, String> tags = parseHstore(cursor.isNull(3) ? null : cursor.getString(3));
                            if (!cursor.isNull(4) && cursor.getString(4).length() > 0) tags.put("building", cursor.getString(4));
                            if (name == null || name.length() == 0) name = tags.get("name");
                            result.add(new PackedFeature(cursor.getLong(0), geometry, tags, name, SOURCE));
                        }
                        checkActive();
                        return new ViewportSelection(ID, revision, result);
                    }
                } catch (ViewportTooDenseException e) {
                    // Other tiles in this batch can still be valid.
                    throw e;
                } catch (Exception e) {
                    closeDatabase();
                    if (e instanceof IOException) throw (IOException) e;
                    throw new IOException("Cannot read installed city pack", e);
                }
            }
        }

        private void closeDatabase() {
            if (db != null) {
                SQLiteDatabase connection = db;
                db = null;
                query = null;
                connection.close();
            }
        }

        @Override public void close() {
            synchronized (ioLock) {
                closed = true;
                viewportReaders.remove(this);
                closeDatabase();
            }
        }
    }

    /** Cheap installed-pack identity used to validate a tile-cache entry before opening SQLite. */
    String installedViewportRevision() {
        synchronized (ioLock) {
            File file = installedFile(ID);
            PackMeta meta = readMeta(metadataFile(ID));
            return file.isFile() && meta != null ? revision(file, meta) : null;
        }
    }

    /** Immutable, read-only inputs for an independent address-search sidecar. */
    List<OfflinePlaceStore.Source> installedSearchSources() {
        synchronized (ioLock) {
            File file = installedFile(ID);
            PackMeta meta = readMeta(metadataFile(ID));
            if (!file.isFile() || meta == null) return Collections.emptyList();
            return Collections.singletonList(new OfflinePlaceStore.Source(
                ID, NAME, file, revision(file, meta), PETERSBURG_BOUNDS));
        }
    }

    static final class PackedFeature {
        final long featureId; final Geometry geometry; final Map<String, String> tags; final String name; final String source;
        PackedFeature(long featureId, Geometry geometry, Map<String, String> tags, String name, String source) {
            this.featureId = featureId; this.geometry = geometry; this.tags = Collections.unmodifiableMap(new LinkedHashMap<String, String>(tags)); this.name = name; this.source = source;
        }
    }
    static final class PackSelection {
        final String id; final String name; final Bbox bounds; final String revision; final List<PackedFeature> features;
        PackSelection(String id, String name, Bbox bounds, String revision, List<PackedFeature> features) { this.id=id; this.name=name; this.bounds=bounds; this.revision=revision; this.features=Collections.unmodifiableList(features); }
    }
    static final class ViewportSelection {
        final String id; final String revision; final List<PackedFeature> features;
        ViewportSelection(String id, String revision, List<PackedFeature> features) {
            this.id = id; this.revision = revision;
            this.features = Collections.unmodifiableList(new ArrayList<PackedFeature>(features));
        }
    }
    static final class ViewportTooDenseException extends IOException {
        ViewportTooDenseException(String message) { super(message); }
    }
    static final class Bbox {
        final double south, west, north, east;
        Bbox(double south, double west, double north, double east) {
            if (!Double.isFinite(south) || !Double.isFinite(west) || !Double.isFinite(north) || !Double.isFinite(east) || south > north || west > east) throw new IllegalArgumentException("Invalid bounding box");
            this.south=south; this.west=west; this.north=north; this.east=east;
        }
        boolean covers(Bbox other) { return south <= other.south && west <= other.west && north >= other.north && east >= other.east; }
        boolean intersects(Bbox other) { return south <= other.north && north >= other.south && west <= other.east && east >= other.west; }
    }

    static final Bbox PETERSBURG_BOUNDS = new Bbox(59.796, 30.042, 60.071, 30.630);

    /** Parses the GeoPackage binary header and returns its optional XY envelope. */
    static Envelope geoPackageEnvelope(byte[] value) {
        if (value == null || value.length < 8 || value[0] != 'G' || value[1] != 'P') return null;
        int flags = value[3] & 0xff, type = (flags >> 1) & 7;
        if (type == 0) return null;
        int doubles = type == 1 ? 4 : (type == 2 || type == 3 ? 6 : type == 4 ? 8 : -1);
        if (doubles < 0 || value.length < 8 + doubles * 8) return null;
        ByteBuffer data = ByteBuffer.wrap(value).order((flags & 1) == 1 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        double minX=data.getDouble(8), maxX=data.getDouble(16), minY=data.getDouble(24), maxY=data.getDouble(32);
        if (!Double.isFinite(minX)||!Double.isFinite(maxX)||!Double.isFinite(minY)||!Double.isFinite(maxY)||minX>maxX||minY>maxY) return null;
        return new Envelope(minX,maxX,minY,maxY);
    }

    static int geoPackageWkbOffset(byte[] value) throws IOException {
        if (value == null || value.length < 8 || value[0] != 'G' || value[1] != 'P' || value[2] != 0) throw new IOException("Invalid GeoPackage geometry header");
        int type = ((value[3] & 0xff) >> 1) & 7;
        int doubles = type == 0 ? 0 : type == 1 ? 4 : (type == 2 || type == 3 ? 6 : type == 4 ? 8 : -1);
        int offset = 8 + doubles * 8;
        if (doubles < 0 || offset >= value.length) throw new IOException("Invalid GeoPackage geometry envelope");
        return offset;
    }

    static Geometry readGeoPackageGeometry(byte[] value, WKBReader reader) throws Exception {
        int offset = geoPackageWkbOffset(value); byte[] wkb = new byte[value.length-offset]; System.arraycopy(value,offset,wkb,0,wkb.length); return reader.read(wkb);
    }

    /** Handles PostgreSQL hstore quoting and backslash escapes without interpreting arbitrary SQL. */
    static Map<String, String> parseHstore(String text) {
        Map<String,String> out = new LinkedHashMap<String,String>(); if (text == null) return out;
        int[] i={0}; while (true) { skipWsComma(text,i); if (i[0]>=text.length()) break; String key=readHstoreToken(text,i); skipWs(text,i); if (i[0]+1>=text.length()||text.charAt(i[0])!='='||text.charAt(i[0]+1)!='>') break; i[0]+=2; skipWs(text,i); String value=readHstoreToken(text,i); if (key != null && value != null) out.put(key,value); skipWsComma(text,i); }
        return out;
    }

    private String downloadArchive(File target, String checksum, long generation, ProgressListener listener) throws IOException {
        try {
            // The live body declares its size. The catalogue estimate and a
            // separate HEAD can both lag the extract on this rotating URL.
            return CityArchiveDownloader.download(target, 0, MAX_DOWNLOAD_BYTES,
                connections(ZIP_URL, "application/zip", generation), new CityArchiveDownloader.Progress() {
                    @Override public void update(long current, long total) { progress(listener, "download", current, total); }
                    @Override public void retry(int attempt, int total) { progress(listener, "retry", attempt, total); }
                }, checksum, action -> {
                    synchronized (ioLock) {
                        checkInstallCurrent(generation);
                        action.run();
                    }
                });
        } catch (IOException error) {
            checkInstallCurrent(generation);
            throw new IOException("Загрузка с BBBike прервалась. Повторите попытку или установите пакет из файла.", error);
        }
    }

    static void extractGeoPackage(File zip, File target, ProgressListener listener) throws IOException {
        try (ZipFile archive = new ZipFile(zip)) {
            ZipEntry selected=null; java.util.Enumeration<? extends ZipEntry> entries=archive.entries(); int count=0;
            while(entries.hasMoreElements()) { ZipEntry e=entries.nextElement(); String n=e.getName(); if(++count>512||n.startsWith("/")||n.contains("..")||n.indexOf('\\')>=0||n.indexOf('\0')>=0||n.matches("^[A-Za-z]:.*")) throw new IOException("Unsafe ZIP entry"); if(!e.isDirectory()&&n.toLowerCase(Locale.US).endsWith(".gpkg")) { if(selected!=null) throw new IOException("Archive contains more than one GeoPackage"); selected=e; } }
            if(selected==null || selected.getSize()<1 || selected.getSize()>MAX_UNCOMPRESSED_BYTES) throw new IOException("Archive has no safe GeoPackage entry");
            progress(listener,"extract",0,selected.getSize());
            CRC32 crc = new CRC32();
            try(InputStream input=new BufferedInputStream(archive.getInputStream(selected)); FileOutputStream output=new FileOutputStream(target)) { byte[] b=new byte[32*1024]; long done=0; int n; while((n=input.read(b))!=-1) { checkCancelled(); done+=n; if(done>MAX_UNCOMPRESSED_BYTES) throw new IOException("GeoPackage exceeds the safety limit"); crc.update(b,0,n); output.write(b,0,n); progress(listener,"extract",done,selected.getSize()); } if(done!=selected.getSize()) throw new IOException("GeoPackage extraction truncated"); if(selected.getCrc()<0||crc.getValue()!=selected.getCrc()) throw new IOException("GeoPackage ZIP CRC mismatch"); output.getFD().sync(); }
        }
    }

    private void validateImportedGeoPackage(File file) throws IOException {
        validateGeoPackage(file);
        SQLiteDatabase db = null; Cursor cursor = null;
        try {
            db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY);
            cursor = db.rawQuery("PRAGMA quick_check", null);
            if (!cursor.moveToFirst() || !"ok".equalsIgnoreCase(cursor.getString(0))) throw new IOException("Файл GeoPackage повреждён");
            cursor.close(); cursor = null;
            for (String table : new String[]{"points", "lines", "multipolygons"}) {
                if (!hasTable(db, table)) throw new IOException("В пакете нет OSM-слоя " + table);
                Set<String> columns = new HashSet<>();
                cursor = db.rawQuery("PRAGMA table_info(" + qi(table) + ")", null);
                while (cursor.moveToNext()) columns.add(cursor.getString(1).toLowerCase(Locale.US));
                cursor.close(); cursor = null;
                for (String column : new String[]{"geom", "osm_id", "name", "other_tags"})
                    if (!columns.contains(column)) throw new IOException("В OSM-слое " + table + " нет поля " + column);
                cursor = db.rawQuery("SELECT srs_id FROM gpkg_geometry_columns WHERE table_name=? AND column_name='geom'", new String[]{table});
                if (!cursor.moveToFirst() || cursor.getInt(0) != 4326) throw new IOException("Городской пакет должен использовать EPSG:4326");
                cursor.close(); cursor = null;
            }
            cursor = db.rawQuery("SELECT min_x,min_y,max_x,max_y FROM gpkg_contents WHERE table_name='multipolygons'", null);
            if (!cursor.moveToFirst() || cursor.isNull(0) || cursor.isNull(1) || cursor.isNull(2) || cursor.isNull(3)
                || !importBoundsCoverCity(cursor.getDouble(0), cursor.getDouble(1), cursor.getDouble(2), cursor.getDouble(3)))
                throw new IOException("Выбранный пакет не покрывает Санкт-Петербург");
        } catch (RuntimeException error) { throw new IOException("Не удалось проверить импортированный GeoPackage", error); }
        finally { if (cursor != null) cursor.close(); if (db != null) db.close(); }
    }

    static boolean importBoundsCoverCity(double west, double south, double east, double north) {
        return Double.isFinite(west) && Double.isFinite(south) && Double.isFinite(east) && Double.isFinite(north)
            && west >= -180 && east <= 180 && south >= -90 && north <= 90
            && west <= PETERSBURG_BOUNDS.west && east >= PETERSBURG_BOUNDS.east
            && south <= PETERSBURG_BOUNDS.south && north >= PETERSBURG_BOUNDS.north;
    }

    /** A short filesystem transaction publishes data and provenance together. */
    static void installImportedPair(File prepared, File preparedMeta, File directory) throws IOException {
        if (!prepared.isFile() || !preparedMeta.isFile()) throw new IOException("Импортированный пакет не подготовлен");
        File installed = new File(directory, ID + ".gpkg"), metadata = new File(directory, ID + ".meta");
        File oldData = new File(directory, ID + ".gpkg.import-old"), oldMeta = new File(directory, ID + ".meta.import-old");
        File journal = new File(directory, ID + ".import-commit");
        recoverImportedPair(directory);
        boolean hadData = installed.exists(), hadMeta = metadata.exists();
        File marker = new File(directory, ID + ".import-commit.tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(marker)) {
                output.write(((hadData ? "1" : "0") + "\n" + (hadMeta ? "1" : "0")).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                output.getFD().sync();
            }
            if (!marker.renameTo(journal)) throw new IOException("Не удалось подготовить установку пакета");
        } finally { deleteQuietly(marker); }
        try {
            if (hadData && !installed.renameTo(oldData)) throw new IOException("Не удалось сохранить предыдущий пакет");
            if (hadMeta && !metadata.renameTo(oldMeta)) throw new IOException("Не удалось сохранить описание предыдущего пакета");
            if (!prepared.renameTo(installed)) throw new IOException("Не удалось установить пакет города");
            if (!preparedMeta.renameTo(metadata)) throw new IOException("Не удалось установить описание пакета");
            // Once this marker is removed both complete files are authoritative.
            if (!journal.delete()) throw new IOException("Не удалось завершить установку пакета");
            deleteQuietly(oldData); deleteQuietly(oldMeta); deleteSqliteSidecars(oldData);
        } catch (IOException error) { recoverImportedPair(directory); throw error; }
    }

    static void recoverImportedPair(File directory) throws IOException {
        File installed = new File(directory, ID + ".gpkg"), metadata = new File(directory, ID + ".meta");
        File oldData = new File(directory, ID + ".gpkg.import-old"), oldMeta = new File(directory, ID + ".meta.import-old");
        File journal = new File(directory, ID + ".import-commit");
        if (journal.isFile()) {
            String state = readSmall(new FileInputStream(journal), 16);
            if (!state.matches("[01]\\n[01]")) throw new IOException("Повреждена запись установки городского пакета");
            if (oldData.exists()) { deleteQuietly(installed); deleteSqliteSidecars(installed); if (!oldData.renameTo(installed)) throw new IOException("Не удалось восстановить пакет"); }
            else if (state.charAt(0) == '0') { deleteQuietly(installed); deleteSqliteSidecars(installed); }
            if (oldMeta.exists()) { deleteQuietly(metadata); if (!oldMeta.renameTo(metadata)) throw new IOException("Не удалось восстановить описание пакета"); }
            else if (state.charAt(2) == '0') deleteQuietly(metadata);
            if (!journal.delete()) throw new IOException("Не удалось восстановить запись установки");
        }
        deleteQuietly(oldData); deleteQuietly(oldMeta); deleteSqliteSidecars(oldData);
        deleteQuietly(new File(directory, ID + ".import-commit.tmp"));
    }

    private void validateGeoPackage(File file) throws IOException {
        SQLiteDatabase db=null; Cursor cursor=null;
        try {
            db=SQLiteDatabase.openDatabase(file.getPath(),null,SQLiteDatabase.OPEN_READONLY);
            if(!hasTable(db,"gpkg_contents")||!hasTable(db,"gpkg_spatial_ref_sys")||!hasTable(db,"gpkg_geometry_columns")||!hasTable(db,"multipolygons")) throw new IOException("Downloaded file is not a BBBike GeoPackage with multipolygons");
            Schema s=schema(db);
            cursor=db.rawQuery("SELECT srs_id FROM gpkg_geometry_columns WHERE table_name=? AND column_name=?",new String[]{s.table,s.geometryColumn});
            if(!cursor.moveToFirst()||cursor.getInt(0)!=4326) throw new IOException("City pack multipolygons must use EPSG:4326");
        } finally { if(cursor!=null)cursor.close(); if(db!=null) db.close(); }
    }

    private void buildIndex(File file) throws IOException {
        SQLiteDatabase db=null; Cursor c=null; SQLiteStatement features=null, rtree=null;
        try {
            db=SQLiteDatabase.openDatabase(file.getPath(),null,SQLiteDatabase.OPEN_READWRITE); Schema s=schema(db);
            checkpointAndDisableWal(db);
            db.beginTransaction();
            try {
                db.execSQL("DROP TABLE IF EXISTS sloi_city_features"); db.execSQL("DROP TABLE IF EXISTS sloi_city_rtree");
                db.execSQL("CREATE TABLE sloi_city_features (index_id INTEGER PRIMARY KEY, feature_id INTEGER NOT NULL)");
                try { db.execSQL("CREATE VIRTUAL TABLE sloi_city_rtree USING rtree(id,minx,maxx,miny,maxy)"); }
                catch (RuntimeException rtreeUnavailable) {
                    if (!isMissingRtree(rtreeUnavailable)) throw rtreeUnavailable;
                    db.execSQL("CREATE TABLE sloi_city_rtree (id INTEGER PRIMARY KEY,minx REAL NOT NULL,maxx REAL NOT NULL,miny REAL NOT NULL,maxy REAL NOT NULL)");
                    db.execSQL("CREATE INDEX sloi_city_bbox_bounds ON sloi_city_rtree(minx,maxx,miny,maxy)");
                }
                features=db.compileStatement("INSERT INTO sloi_city_features(index_id,feature_id) VALUES(?,?)");
                rtree=db.compileStatement("INSERT INTO sloi_city_rtree(id,minx,maxx,miny,maxy) VALUES(?,?,?,?,?)");
                String building = s.buildingColumn == null ? "NULL" : qi(s.buildingColumn);
                String tags = s.tagsColumn == null ? "NULL" : qi(s.tagsColumn);
                String where = s.buildingColumn == null
                    ? tags + " LIKE '%\"building\"=>%' OR " + tags + " LIKE '%\"building:part\"=>%'"
                    : "(" + building + " IS NOT NULL AND " + building + "<>'' ) OR " + tags + " LIKE '%\"building:part\"=>%'";
                c=db.rawQuery("SELECT " + qi(s.idColumn) + "," + qi(s.geometryColumn) + " FROM " + qi(s.table) + " WHERE " + where,null);
                long index=1; while(c.moveToNext()) {
                    checkCancelled();
                    byte[] g=c.isNull(1)?null:c.getBlob(1); Envelope e=geoPackageEnvelope(g); if(e==null) continue;
                    features.clearBindings(); features.bindLong(1,index); features.bindLong(2,c.getLong(0)); features.executeInsert();
                    rtree.clearBindings(); rtree.bindLong(1,index); rtree.bindDouble(2,e.getMinX()); rtree.bindDouble(3,e.getMaxX()); rtree.bindDouble(4,e.getMinY()); rtree.bindDouble(5,e.getMaxY()); rtree.executeInsert(); index++;
                }
                db.setTransactionSuccessful();
            } finally {
                if(c!=null){c.close();c=null;} if(features!=null){features.close();features=null;} if(rtree!=null){rtree.close();rtree=null;} db.endTransaction();
            }
            checkpointAndDisableWal(db);
        } catch(Exception e) { if(e instanceof IOException) throw (IOException)e; throw new IOException("Could not build local building index: " + sqliteCause(e),e); }
        finally { if(c!=null)c.close(); if(features!=null)features.close(); if(rtree!=null)rtree.close(); if(db!=null){try{checkpointAndDisableWal(db);}catch(Exception ignored){} db.close();} }
    }

    private RemoteInfo headRemote() { HttpsURLConnection c=null; try { c=open(ZIP_URL,"application/zip"); c.setRequestMethod("HEAD"); int status=c.getResponseCode(); if(status>=200&&status<300) { long l=c.getContentLengthLong(); return new RemoteInfo(l>0&&l<=MAX_DOWNLOAD_BYTES?l:KNOWN_DOWNLOAD_BYTES,c.getHeaderField("Last-Modified"),true); } } catch(Exception ignored) {} finally { if(c!=null)close(c); } return new RemoteInfo(KNOWN_DOWNLOAD_BYTES,null,false); }
    private CityArchiveDownloader.Connections connections(String address, String accept, long generation) {
        return new CityArchiveDownloader.Connections() {
            @Override public HttpURLConnection open() throws IOException {
                checkInstallCurrent(generation);
                HttpsURLConnection connection = CityPackStore.this.open(address, accept);
                try {
                    // Cancellation may have raced registration in activeConnections.
                    checkInstallCurrent(generation);
                    return connection;
                } catch (IOException cancelled) {
                    close(connection);
                    throw cancelled;
                }
            }
            @Override public void close(HttpURLConnection connection) {
                CityPackStore.this.close((HttpsURLConnection) connection);
            }
        };
    }

    String fetchChecksum(long generation, CityArchiveDownloader.Connections connections) throws IOException {
        for (int attempt = 0; ; attempt++) {
            checkInstallCurrent(generation);
            HttpURLConnection connection = null;
            int status = 0;
            String checksum = null;
            try {
                connection = connections.open();
                connection.setConnectTimeout(10_000);
                connection.setReadTimeout(10_000);
                checkInstallCurrent(generation);
                status = connection.getResponseCode();
                checkInstallCurrent(generation);
                if (status != HttpURLConnection.HTTP_OK) {
                    throw new IOException("Не удалось получить контрольную сумму BBBike (HTTP " + status + ").");
                }
                checksum = readChecksum(connection.getInputStream(), generation);
            } catch (IOException error) {
                checkInstallCurrent(generation);
                if (status != 0 && status != HttpURLConnection.HTTP_OK) {
                    boolean temporary = status == 500 || status == 502 || status == 503 || status == 504;
                    if (!temporary || attempt > 0) throw error;
                } else if (error instanceof SSLException) {
                    throw new IOException("Не удалось установить защищённое соединение с BBBike (TLS).", error);
                } else if (error instanceof ProtocolException) {
                    throw new IOException("BBBike вернул некорректный список контрольных сумм.", error);
                } else if (attempt > 0) {
                    if (error instanceof SocketTimeoutException)
                        throw new IOException("Истекло время ожидания контрольной суммы от BBBike.", error);
                    if (error instanceof UnknownHostException)
                        throw new IOException("Не удалось определить адрес сервера BBBike (DNS).", error);
                    throw new IOException("Ошибка сети при получении контрольной суммы от BBBike.", error);
                }
            } finally {
                if (connection != null) connections.close(connection);
            }
            checkInstallCurrent(generation);
            if (checksum != null) return checksum;
            try { Thread.sleep(350); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Установка отменена", interrupted);
            }
        }
    }

    private String readChecksum(InputStream stream, long generation) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try (InputStream input = stream) {
            byte[] buffer = new byte[4096];
            while (true) {
                checkInstallCurrent(generation);
                int count = input.read(buffer);
                if (count == -1) break;
                if (body.size() + count > 128 * 1024) throw new ProtocolException("CHECKSUM.txt too large");
                body.write(buffer, 0, count);
            }
        }
        checkInstallCurrent(generation);
        String checksum = null;
        for (String line : new String(body.toByteArray(), StandardCharsets.UTF_8).split("\\r?\\n")) {
            if (!line.contains(ZIP_NAME)) continue;
            String[] fields = line.trim().split("\\s+", 2);
            if (fields.length != 2 || (!ZIP_NAME.equals(fields[1]) && !("*" + ZIP_NAME).equals(fields[1]))) continue;
            if (checksum != null || !fields[0].matches("[a-fA-F0-9]{32}"))
                throw new ProtocolException("Invalid or duplicate archive checksum");
            checksum = fields[0];
        }
        if (checksum == null) throw new ProtocolException("Missing archive checksum");
        return checksum;
    }

    private HttpsURLConnection open(String address, String accept) throws IOException {
        checkCancelled();
        HttpsURLConnection connection = (HttpsURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(30_000);
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent", "SloiMap/" + BuildConfig.VERSION_NAME);
        connection.setRequestProperty("Accept", accept);
        connection.setRequestProperty("Connection", "close");
        activeConnections.add(connection);
        return connection;
    }
    private void close(HttpsURLConnection c){if(activeConnections.remove(c))c.disconnect();}
    private static void checkCancelled() throws IOException { if(Thread.currentThread().isInterrupted())throw new IOException("Cancelled"); }
    private static String md5(File file)throws IOException { try(InputStream in=new FileInputStream(file)){MessageDigest d=MessageDigest.getInstance("MD5");byte[]b=new byte[32768];for(int n;(n=in.read(b))>=0;){checkCancelled();d.update(b,0,n);}StringBuilder out=new StringBuilder();for(byte v:d.digest())out.append(String.format(Locale.US,"%02x",v&255));return out.toString();}catch(Exception e){throw new IOException("Cannot hash archive",e);} }
    private static String readSmall(InputStream in,int max)throws IOException {try(InputStream input=in){byte[]b=new byte[4096];StringBuilder out=new StringBuilder();for(int n;(n=input.read(b))>=0;){if(out.length()+n>max)throw new IOException("Response too large");out.append(new String(b,0,n,java.nio.charset.StandardCharsets.UTF_8));}return out.toString();}}
    private static void checkpointAndDisableWal(SQLiteDatabase db) {
        Cursor checkpoint = null, journal = null;
        try { checkpoint=db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null); checkpoint.moveToFirst(); }
        finally { if(checkpoint!=null)checkpoint.close(); }
        try { journal=db.rawQuery("PRAGMA journal_mode=DELETE", null); if(!journal.moveToFirst() || !"delete".equalsIgnoreCase(journal.getString(0))) throw new IllegalStateException("SQLite refused journal_mode=DELETE"); }
        finally { if(journal!=null)journal.close(); }
    }
    private static boolean isMissingRtree(Throwable error) { String message=sqliteCause(error).toLowerCase(Locale.US); return message.contains("no such module") && message.contains("rtree"); }
    private static String sqliteCause(Throwable error) { String message=error.getMessage(); return error.getClass().getSimpleName() + (message == null || message.length()==0 ? "" : ": " + message); }
    private static void progress(ProgressListener l,String phase,long current,long total){if(l!=null)l.onProgress(phase,current,total);}
    private static String revision(File file, PackMeta meta) { return (meta.date == null ? "unknown" : meta.date) + "-" + file.length() + "-" + file.lastModified(); }
    private static File requireDirectory(File d){if(!d.isDirectory()&&!d.mkdirs())throw new IllegalStateException("Cannot create "+d);return d;}
    private File installedFile(String id){return new File(packsDir,id+".gpkg");} private File metadataFile(String id){return new File(packsDir,id+".meta");} private File readyFile(String id){return new File(stagingDir,id+".gpkg.ready");}
    private File archivePart() { return new File(stagingDir, ID + ".zip.part"); }
    private File resumableArchive() {
        File archive = archivePart();
        return CityArchiveDownloader.getResume(archive, MAX_DOWNLOAD_BYTES) == null ? null : archive;
    }
    private void discardArchive() {
        File archive = archivePart();
        deleteQuietly(CityArchiveDownloader.resumeMarker(archive));
        deleteQuietly(archive);
    }
    private static void deleteQuietly(File f){if(f!=null&&f.exists())f.delete();}
    static boolean isStagingJunkName(String name){return name.endsWith(".part")||name.endsWith(".resume")||name.endsWith(".tmp")||name.endsWith(".part-wal")||name.endsWith(".part-shm")||name.endsWith(".part-journal")||name.endsWith(".tmp-wal")||name.endsWith(".tmp-shm")||name.endsWith(".tmp-journal");}
    private static void cleanupPartFiles(File directory, File keepArchive) {
        File[] files = directory.listFiles();
        if (files == null) return;
        File keepMarker = keepArchive == null ? null : CityArchiveDownloader.resumeMarker(keepArchive);
        for (File file : files) {
            if (file.equals(keepArchive) || file.equals(keepMarker)) continue;
            if (isStagingJunkName(file.getName())) deleteQuietly(file);
        }
    }
    private static void deleteSqliteSidecars(File f){deleteQuietly(new File(f.getPath()+"-wal"));deleteQuietly(new File(f.getPath()+"-shm"));deleteQuietly(new File(f.getPath()+"-journal"));}
    private static void atomicReplace(File from,File to)throws IOException{deleteSqliteSidecars(from);deleteSqliteSidecars(to);File old=new File(to.getParentFile(),to.getName()+".old");deleteQuietly(old);deleteSqliteSidecars(old);if(to.exists()&&!to.renameTo(old))throw new IOException("Cannot replace old city pack");if(!from.renameTo(to)){if(old.exists())old.renameTo(to);throw new IOException("Cannot atomically install city pack");}deleteQuietly(old);deleteSqliteSidecars(old);}
    static void requireId(String id){if(!ID.equals(id))throw new IllegalArgumentException("Unknown city pack: "+id);}
    private static boolean hasTable(SQLiteDatabase db,String name){Cursor c=db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",new String[]{name});try{return c.moveToFirst();}finally{c.close();}}
    private static String qi(String s){if(s==null)throw new IllegalArgumentException("Missing column");return "\""+s.replace("\"","\"\"")+"\"";}
    private static final class Schema { String table="multipolygons",idColumn,geometryColumn,nameColumn,tagsColumn,buildingColumn; }
    private static Schema schema(SQLiteDatabase db) throws IOException {
        return schema(db, null);
    }

    private static Schema schema(SQLiteDatabase db, CancellationSignal signal) throws IOException {
        Schema schema = new Schema();
        try (Cursor cursor = db.rawQuery("PRAGMA table_info(multipolygons)", null, signal)) {
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                String key = name.toLowerCase(Locale.US);
                if (schema.idColumn == null && (key.equals("ogc_fid") || key.equals("id") || key.equals("fid"))) schema.idColumn = name;
                if (schema.geometryColumn == null && (key.equals("geom") || key.equals("geometry"))) schema.geometryColumn = name;
                if (schema.nameColumn == null && key.equals("name")) schema.nameColumn = name;
                if (schema.tagsColumn == null && key.equals("other_tags")) schema.tagsColumn = name;
                if (schema.buildingColumn == null && key.equals("building")) schema.buildingColumn = name;
            }
        }
        if (schema.idColumn == null) schema.idColumn = "rowid";
        if (schema.geometryColumn == null) throw new IOException("multipolygons geometry column not found");
        return schema;
    }
    private static String jsonString(String s){return s==null?"null":"\""+s.replace("\\","\\\\").replace("\"","\\\"")+"\"";}
    static void writeMeta(File f,PackMeta m)throws IOException {File t=new File(f.getParentFile(),f.getName()+".tmp");try(FileOutputStream o=new FileOutputStream(t)){o.write((m.installedBytes+"\n"+(m.date==null?"":m.date)+"\n"+m.validation).getBytes(java.nio.charset.StandardCharsets.UTF_8));}atomicReplace(t,f);}
    static PackMeta readMeta(File f){if(!f.isFile())return null;try{String content=readSmall(new FileInputStream(f),4096);String[]p=content.split("\n",-1);if(p.length!=3&&content.indexOf('\n')<0&&content.indexOf('\r')<0)p=content.split("\\\\n",-1);if(p.length!=3)return null;return new PackMeta(Long.parseLong(p[0].trim()),p[1].length()>0?p[1]:null,p[2]);}catch(Exception e){return null;}}
    private static void skipWs(String s,int[]i){while(i[0]<s.length()&&Character.isWhitespace(s.charAt(i[0])))i[0]++;} private static void skipWsComma(String s,int[]i){skipWs(s,i);if(i[0]<s.length()&&s.charAt(i[0])==',')i[0]++;skipWs(s,i);}
    private static String readHstoreToken(String s,int[]i){if(i[0]>=s.length())return null;if(s.charAt(i[0])!='\"'){int st=i[0];while(i[0]<s.length()&&s.charAt(i[0])!=','&&!Character.isWhitespace(s.charAt(i[0]))&&!(i[0]+1<s.length()&&s.charAt(i[0])=='='&&s.charAt(i[0]+1)=='>'))i[0]++;return s.substring(st,i[0]);}i[0]++;StringBuilder o=new StringBuilder();while(i[0]<s.length()){char c=s.charAt(i[0]++);if(c=='\"')return o.toString();if(c=='\\'&&i[0]<s.length())o.append(s.charAt(i[0]++));else o.append(c);}return null;}
    private static final class RemoteInfo {final long length;final String lastModified;final boolean checked;RemoteInfo(long l,String d,boolean c){length=l;lastModified=d;checked=c;}}
    static final class PackMeta {final long installedBytes;final String date,validation;PackMeta(long b,String d,String v){installedBytes=b;date=d;validation=v;}}
}
