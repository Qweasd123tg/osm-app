package app.sloi.map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import javax.net.ssl.SSLHandshakeException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.io.WKBWriter;

/** Pure helper coverage: Android SQLite and HTTPS are intentionally not needed by these tests. */
public final class CityPackStoreTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private static final String ZIP_NAME = "SanktPetersburg.osm.geopackage.zip";
    private static final String MD5 = "3410cd82822424350035ecf99a96e282";

    private static class ChecksumServer implements CityArchiveDownloader.Connections {
        int opened, closed;
        int status = 200;
        IOException failure;
        String body = MD5 + "  " + ZIP_NAME + "\n";
        Runnable onRead = () -> {};

        @Override public HttpURLConnection open() throws IOException {
            opened++;
            return new HttpURLConnection(new URL("https://example.test/CHECKSUM.txt")) {
                @Override public int getResponseCode() throws IOException {
                    if (failure != null) throw failure;
                    return status;
                }
                @Override public InputStream getInputStream() {
                    assertEquals(200, status);
                    onRead.run();
                    return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
                }
                @Override public void disconnect() {}
                @Override public boolean usingProxy() { return false; }
                @Override public void connect() {}
            };
        }
        @Override public void close(HttpURLConnection connection) { closed++; }
    }

    @Test public void checksumRequiresOneExactArchiveNameAndValidMd5() throws Exception {
        CityPackStore store = new CityPackStore(temporary.newFolder());
        try {
            ChecksumServer server = new ChecksumServer();
            String entry = MD5 + "  " + ZIP_NAME;
            server.body = entry + ".bak\r\n" + MD5 + " *" + ZIP_NAME + "\r\n";
            assertEquals(MD5, store.fetchChecksum(0, server));
            for (String bad : new String[] {entry + ".bak", MD5 + "  Other" + ZIP_NAME, entry + " extra",
                    "invalid  " + ZIP_NAME, entry + "\n" + entry, "x".repeat(128 * 1024) + "\n" + entry, ""}) {
                server.body = bad;
                int before = server.opened;
                IOException error = assertThrows(IOException.class, () -> store.fetchChecksum(0, server));
                assertTrue(error.getMessage().contains("некорректный список"));
                assertEquals(before + 1, server.opened);
                assertEquals(server.opened, server.closed);
            }
        } finally { store.close(); }
    }

    @Test public void checksumRetriesTransientHttpOnceAndReportsPermanentStatusImmediately() throws Exception {
        CityPackStore store = new CityPackStore(temporary.newFolder());
        try {
            ChecksumServer recovering = new ChecksumServer() {
                @Override public void close(HttpURLConnection connection) { super.close(connection); status = 200; }
            };
            recovering.status = 503;
            assertEquals(MD5, store.fetchChecksum(0, recovering));
            assertEquals(2, recovering.closed);
            for (int status : new int[] {404, 429, 501, 502, 206}) {
                ChecksumServer server = new ChecksumServer();
                server.status = status;
                IOException error = assertThrows(IOException.class, () -> store.fetchChecksum(0, server));
                assertTrue(error.getMessage().contains("HTTP " + status));
                assertEquals(status == 502 ? 2 : 1, server.opened);
                assertEquals(server.opened, server.closed);
            }
        } finally { store.close(); }
    }

    @Test public void checksumDistinguishesTimeoutDnsTlsAndNetworkFailures() throws Exception {
        CityPackStore store = new CityPackStore(temporary.newFolder());
        try {
            IOException[] errors = {new SocketTimeoutException(), new UnknownHostException(),
                new SSLHandshakeException("certificate"), new IOException("reset")};
            String[] labels = {"время ожидания", "DNS", "TLS", "Ошибка сети"};
            for (int i = 0; i < errors.length; i++) {
                ChecksumServer server = new ChecksumServer();
                server.failure = errors[i];
                IOException error = assertThrows(IOException.class, () -> store.fetchChecksum(0, server));
                assertTrue(error.getMessage().contains(labels[i]));
                assertEquals(errors[i], error.getCause());
                assertEquals(errors[i] instanceof SSLHandshakeException ? 1 : 2, server.opened);
                assertEquals(server.opened, server.closed);
            }
        } finally { store.close(); }
    }

    @Test public void cancellationBeforeReadOrRetryStopsChecksumRequest() throws Exception {
        CityPackStore store = new CityPackStore(temporary.newFolder());
        try {
            ChecksumServer first = new ChecksumServer();
            first.onRead = store::cancelActiveRequests;
            assertThrows(IOException.class, () -> store.fetchChecksum(0, first));
            assertThrows(IOException.class, () -> store.fetchChecksum(0, first));
            assertEquals(1, first.opened);
            assertEquals(1, first.closed);
            ChecksumServer second = new ChecksumServer() {
                @Override public void close(HttpURLConnection connection) {
                    super.close(connection);
                    store.cancelActiveRequests();
                }
            };
            second.status = 503;
            assertThrows(IOException.class, () -> store.fetchChecksum(1, second));
            assertEquals(1, second.opened);
            assertEquals(1, second.closed);
        } finally { store.close(); }
    }

    @Test public void interruptedChecksumReadPreservesInterruptAndNeverRetries() throws Exception {
        CityPackStore store = new CityPackStore(temporary.newFolder());
        try {
            ChecksumServer server = new ChecksumServer();
            server.onRead = Thread.currentThread()::interrupt;
            assertThrows(IOException.class, () -> store.fetchChecksum(0, server));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, server.opened);
            assertEquals(1, server.closed);
        } finally {
            Thread.interrupted();
            store.close();
        }
    }

    @Test public void progressThrottlesByteBurstsButKeepsInitialPhasesAndCompletion() {
        AtomicLong nanos = new AtomicLong(1_000_000_000L);
        List<String> events = new ArrayList<>();
        CityPackStore.ThrottledProgress progress = new CityPackStore.ThrottledProgress(
            (phase, current, total) -> events.add(phase + ":" + current + "/" + total), nanos::get);
        progress.onProgress("metadata", 0, 1);
        progress.onProgress("metadata", 1, 1);
        progress.onProgress("download", 0, 10000);
        // Fast 32-KiB-like bursts must not enqueue one WebView update per read.
        for (int current = 1; current < 1000; current++) progress.onProgress("download", current, 10000);
        assertEquals(4, events.size());
        nanos.addAndGet(149_000_000L);
        progress.onProgress("download", 1000, 10000);
        assertEquals(4, events.size());
        nanos.addAndGet(1_000_000L);
        progress.onProgress("download", 2000, 10000);
        assertEquals("download:2000/10000", events.get(4));
        progress.onProgress("download", 10000, 10000);
        progress.onProgress("download", 10000, 10000); // No duplicate completion.
        progress.onProgress("extract", 0, 30000);
        progress.onProgress("extract", 1, 30000);
        progress.onProgress("extract", 30000, 30000);
        progress.onProgress("index", 0, 1);
        progress.onProgress("index", 1, 1);
        progress.onProgress("ready", 1, 1);
        assertEquals(java.util.Arrays.asList(
            "metadata:0/1", "metadata:1/1", "download:0/10000", "download:1/10000", "download:2000/10000",
            "download:10000/10000", "extract:0/30000", "extract:1/30000", "extract:30000/30000",
            "index:0/1", "index:1/1", "ready:1/1"), events);
    }

    @Test public void progressCompletesUnknownLengthTransfersAndDoesNotShareOperationState() {
        AtomicLong nanos = new AtomicLong();
        List<String> events = new ArrayList<>();
        CityPackStore.ProgressListener listener = (phase, current, total) -> events.add(current + "/" + total);
        CityPackStore.ThrottledProgress first = new CityPackStore.ThrottledProgress(listener, nanos::get);
        CityPackStore.ThrottledProgress second = new CityPackStore.ThrottledProgress(listener, nanos::get);
        first.onProgress("download", 0, -1);
        first.onProgress("download", 100, -1);
        second.onProgress("download", 0, -1);
        first.onProgress("download", 100, 100);
        assertEquals(java.util.Arrays.asList("0/-1", "100/-1", "0/-1", "100/100"), events);
    }

    @Test public void geoPackageXyEnvelopeAndWkbOffsetRespectLittleEndianHeader() throws Exception {
        byte[] wkb = new WKBWriter().write(OnDeviceSceneEngine.GF.createPoint(new org.locationtech.jts.geom.Coordinate(30.36, 59.93)));
        byte[] blob = new byte[40 + wkb.length];
        blob[0] = 'G'; blob[1] = 'P'; blob[2] = 0; blob[3] = 3; // little endian, XY envelope
        ByteBuffer b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(4, 4326); b.putDouble(8, 30.0); b.putDouble(16, 31.0); b.putDouble(24, 59.0); b.putDouble(32, 60.0);
        System.arraycopy(wkb, 0, blob, 40, wkb.length);
        Envelope envelope = CityPackStore.geoPackageEnvelope(blob);
        assertEquals(30.0, envelope.getMinX(), 0); assertEquals(31.0, envelope.getMaxX(), 0);
        assertEquals(59.0, envelope.getMinY(), 0); assertEquals(60.0, envelope.getMaxY(), 0);
        assertEquals(40, CityPackStore.geoPackageWkbOffset(blob));
        Geometry geometry = CityPackStore.readGeoPackageGeometry(blob, new org.locationtech.jts.io.WKBReader());
        assertEquals("Point", geometry.getGeometryType());
        assertEquals(30.36, geometry.getCoordinate().x, 1e-9);
    }

    @Test public void envelopeIsAbsentForStandardHeaderAndMalformedHeadersAreRejected() {
        byte[] noEnvelope = new byte[12]; noEnvelope[0] = 'G'; noEnvelope[1] = 'P'; noEnvelope[2] = 0; noEnvelope[3] = 1;
        assertNull(CityPackStore.geoPackageEnvelope(noEnvelope));
        assertNull(CityPackStore.geoPackageEnvelope(new byte[] {'N', 'O'}));
        assertNull(CityPackStore.geoPackageEnvelope(new byte[] {'G', 'P', 0, 9, 0, 0, 0, 0}));
    }

    @Test public void hstoreParsesBuildingHeightsAndEscapedValues() {
        Map<String, String> tags = CityPackStore.parseHstore(
            "\"building\"=>\"apartments\", \"height\"=>\"12.5\", \"building:levels\"=>\"4\", \"min_height\"=>\"1" + '\\' + "\"2\", \"building:part\"=>\"yes\"");
        assertEquals("apartments", tags.get("building"));
        assertEquals("12.5", tags.get("height"));
        assertEquals("4", tags.get("building:levels"));
        assertEquals("1\"2", tags.get("min_height"));
        assertEquals("yes", tags.get("building:part"));
    }

    @Test public void boundsHelpersRejectInvalidAndRequireFullCoverage() {
        CityPackStore.Bbox city = CityPackStore.PETERSBURG_BOUNDS;
        assertTrue(city.covers(new CityPackStore.Bbox(59.90, 30.20, 60.00, 30.50)));
        assertFalse(city.covers(new CityPackStore.Bbox(59.70, 30.20, 60.00, 30.50)));
        try { new CityPackStore.Bbox(2, 1, 1, 2); org.junit.Assert.fail("invalid bbox"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("Invalid")); }
    }

    @Test public void viewportBoundsMayPartlyOverlapTheInstalledPack() {
        CityPackStore.Bbox city = CityPackStore.PETERSBURG_BOUNDS;
        assertTrue(city.intersects(new CityPackStore.Bbox(59.70, 30.20, 59.90, 30.50)));
        assertFalse(city.intersects(new CityPackStore.Bbox(59.70, 29.50, 59.79, 30.00)));
    }

    @Test public void packRevisionIsPartOfSelectionAndChangesWithAnUpdatedPack() {
        CityPackStore.PackSelection oldPack = new CityPackStore.PackSelection(
            "saint-petersburg", "Санкт-Петербург", CityPackStore.PETERSBURG_BOUNDS, "old-date-100-1", Collections.emptyList());
        CityPackStore.PackSelection updatedPack = new CityPackStore.PackSelection(
            "saint-petersburg", "Санкт-Петербург", CityPackStore.PETERSBURG_BOUNDS, "new-date-200-2", Collections.emptyList());
        assertFalse(oldPack.revision.equals(updatedPack.revision));
        assertEquals("new-date-200-2", updatedPack.revision);
    }

    @Test public void stagingCleanupKeepsReadyGeoPackageButRemovesInterruptedJournalFiles() {
        assertFalse(CityPackStore.isStagingJunkName("saint-petersburg.gpkg.ready"));
        assertTrue(CityPackStore.isStagingJunkName("saint-petersburg.zip.part"));
        assertTrue(CityPackStore.isStagingJunkName("saint-petersburg.gpkg.tmp-wal"));
        assertTrue(CityPackStore.isStagingJunkName("saint-petersburg.gpkg.tmp-shm"));
    }

    @Test public void reopeningStoreKeepsConfirmedArchiveButExplicitCancelOrDeleteDiscardsIt() throws Exception {
        String id = "saint-petersburg";
        for (boolean delete : new boolean[]{false, true}) {
            File root = temporary.newFolder();
            File data = new File(root, "city-packs");
            File staging = new File(data, "staging");
            assertTrue(staging.mkdirs());
            File installed = new File(data, id + ".gpkg");
            Files.write(installed.toPath(), new byte[]{1, 2, 3});
            CityPackStore.writeMeta(new File(data, id + ".meta"), new CityPackStore.PackMeta(3, "date", "validated"));
            File zip = new File(staging, id + ".zip.part");
            CityArchiveDownloaderTest.interruptedZip(zip, new byte[2 * CityArchiveDownloader.CHUNK_BYTES], false);
            File orphan = new File(staging, id + ".zip.part.resume.tmp");
            Files.write(orphan.toPath(), new byte[]{1});
            File ready = new File(staging, id + ".gpkg.ready");
            Files.write(ready.toPath(), new byte[]{1});

            CityPackStore initial = new CityPackStore(root);
            assertTrue(initial.listPacksJson(false).contains("\"resumeBytes\":1048576"));
            assertFalse(orphan.exists());
            initial.close();

            CityPackStore reopened = new CityPackStore(root);
            try {
                assertTrue(reopened.listPacksJson(false).contains("\"resumeBytes\":1048576"));
                if (delete) reopened.delete(id);
                else reopened.cancelDownload(id);
                assertFalse(zip.exists());
                assertFalse(CityArchiveDownloader.resumeMarker(zip).exists());
                assertFalse(ready.exists());
                assertTrue(reopened.listPacksJson(false).contains("\"resumeBytes\":0"));
                assertEquals(!delete, installed.exists());
            } finally { reopened.close(); }
        }
    }

    @Test public void metadataWriterUsesRealNewlinesAndReaderAcceptsTheNewFormat() throws Exception {
        File directory = Files.createTempDirectory("sloi-meta-").toFile();
        File metadata = new File(directory, "saint-petersburg.meta");
        try {
            CityPackStore.writeMeta(metadata, new CityPackStore.PackMeta(
                261398528L, "1785360802740", "MD5 + ZIP CRC + GeoPackage EPSG/schema"));

            String stored = new String(Files.readAllBytes(metadata.toPath()), StandardCharsets.UTF_8);
            assertEquals("261398528\n1785360802740\nMD5 + ZIP CRC + GeoPackage EPSG/schema", stored);
            assertFalse(stored.contains("\\n"));

            CityPackStore.PackMeta parsed = CityPackStore.readMeta(metadata);
            assertEquals(261398528L, parsed.installedBytes);
            assertEquals("1785360802740", parsed.date);
            assertEquals("MD5 + ZIP CRC + GeoPackage EPSG/schema", parsed.validation);
        } finally {
            metadata.delete();
            directory.delete();
        }
    }

    @Test public void viewportReaderKeepsRevisionUntilTheInstalledPackageChanges() throws Exception {
        File root = temporary.newFolder();
        CityPackStore store = new CityPackStore(root);
        File directory = new File(root, "city-packs");
        File installed = new File(directory, CityPackStore.ID + ".gpkg");
        File metadata = new File(directory, CityPackStore.ID + ".meta");
        try {
            Files.write(installed.toPath(), new byte[] {1, 2, 3});
            CityPackStore.writeMeta(metadata, new CityPackStore.PackMeta(3, "first", "fixture"));
            try (CityPackStore.ViewportReader reader = store.openViewportReader()) {
                String revision = store.installedViewportRevision();
                // Outside the pack, a valid tile uses no SQLite connection.
                for (int i = 0; i < 3; i++) {
                    CityPackStore.ViewportSelection empty = reader.load(0, i, 1, i + 1);
                    assertEquals(revision, empty.revision);
                    assertTrue(empty.features.isEmpty());
                }
                // Cancelling a staged download does not change installed data.
                store.cancelDownload(CityPackStore.ID);
                assertEquals(revision, reader.currentRevision());

                File replacement = new File(root, "new.gpkg");
                File replacementMeta = new File(root, "new.meta");
                Files.write(replacement.toPath(), new byte[] {4, 5, 6, 7});
                CityPackStore.writeMeta(replacementMeta, new CityPackStore.PackMeta(4, "second", "fixture"));
                CityPackStore.installImportedPair(replacement, replacementMeta, directory);
                assertThrows(IOException.class, reader::currentRevision);
                assertThrows(IOException.class, reader::checkActive);
            }
            try (CityPackStore.ViewportReader reader = store.openViewportReader()) {
                assertEquals(store.installedViewportRevision(), reader.currentRevision());
                store.delete(CityPackStore.ID);
                assertThrows(IOException.class, reader::checkActive);
                assertThrows(IOException.class, reader::currentRevision);
            }
            try (CityPackStore.ViewportReader reader = store.openViewportReader()) {
                assertNull(reader.load(0, 0, 1, 1));
                store.close();
                assertThrows(IOException.class, reader::checkActive);
            }
        } finally { store.close(); }
    }

    @Test public void interruptedViewportReaderClosesOnLeavingTheBatch() throws Exception {
        CityPackStore store = new CityPackStore(temporary.newFolder());
        CityPackStore.ViewportReader reader = store.openViewportReader();
        try {
            try (CityPackStore.ViewportReader ignored = reader) {
                Thread.currentThread().interrupt();
                assertThrows(IOException.class, reader::currentRevision);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertThrows(IOException.class, reader::checkActive);
            try (CityPackStore.ViewportReader fresh = store.openViewportReader()) {
                assertNull(fresh.currentRevision());
            }
        } finally { store.close(); }
    }

    @Test public void cancelledViewportBatchCannotReadAgainAndLatestBatchStillWorks() throws Exception {
        File root = temporary.newFolder();
        CityPackStore store = new CityPackStore(root);
        File directory = new File(root, "city-packs");
        Files.write(new File(directory, CityPackStore.ID + ".gpkg").toPath(), new byte[] {1, 2, 3});
        CityPackStore.writeMeta(new File(directory, CityPackStore.ID + ".meta"),
            new CityPackStore.PackMeta(3, "fixture", "fixture"));
        CityPackStore.ViewportCancellation old = new CityPackStore.ViewportCancellation();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        try {
            String revision = store.installedViewportRevision();
            Future<?> obsolete = worker.submit(() -> {
                try (CityPackStore.ViewportReader reader = store.openViewportReader(old)) {
                    // These out-of-coverage cells exercise batch ownership without
                    // needing Android's native SQLite in the host JVM.
                    assertEquals(revision, reader.load(0, 0, 1, 1).revision);
                    reading.countDown();
                    assertTrue(resume.await(2, TimeUnit.SECONDS));
                    assertFalse(Thread.currentThread().isInterrupted());
                    assertThrows(IOException.class, () -> reader.load(0, 1, 1, 2));
                    assertThrows(IOException.class, reader::checkActive);
                    return null;
                }
            });
            assertTrue(reading.await(2, TimeUnit.SECONDS));
            old.cancel();
            old.cancel();
            // Cancel before SQLite opens, so a racing worker cannot start
            // the superseded SQL query after the map moved again.
            assertThrows(IOException.class, old::sqlSignal);
            CityPackStore.ViewportCancellation next = new CityPackStore.ViewportCancellation();
            Future<String> latest = worker.submit(() -> {
                try (CityPackStore.ViewportReader reader = store.openViewportReader(next)) {
                    CityPackStore.ViewportSelection tile = reader.load(0, 2, 1, 3);
                    assertTrue(tile.features.isEmpty());
                    return tile.revision;
                }
            });
            resume.countDown();
            obsolete.get(2, TimeUnit.SECONDS);
            assertEquals(revision, latest.get(2, TimeUnit.SECONDS));
            old.cancel();
            next.check();
        } finally {
            resume.countDown();
            worker.shutdownNow();
            store.close();
        }
    }

    @Test public void metadataReaderAcceptsOnlyTheExactLegacyLiteralBackslashNFormat() throws Exception {
        File directory = Files.createTempDirectory("sloi-legacy-meta-").toFile();
        File metadata = new File(directory, "saint-petersburg.meta");
        try {
            Files.write(metadata.toPath(),
                "261398528\\n1785360802740\\nMD5 + ZIP CRC + GeoPackage EPSG/schema".getBytes(StandardCharsets.UTF_8));

            CityPackStore.PackMeta parsed = CityPackStore.readMeta(metadata);
            assertEquals(261398528L, parsed.installedBytes);
            assertEquals("1785360802740", parsed.date);
            assertEquals("MD5 + ZIP CRC + GeoPackage EPSG/schema", parsed.validation);

            Files.write(metadata.toPath(), "261398528\\n1785360802740".getBytes(StandardCharsets.UTF_8));
            assertNull(CityPackStore.readMeta(metadata));
        } finally {
            metadata.delete();
            directory.delete();
        }
    }

    @Test public void packCatalogExposesInstalledRevisionAndNullWhenAbsent() throws Exception {
        File root = Files.createTempDirectory("sloi-catalog-").toFile();
        try {
            CityPackStore store = new CityPackStore(root);
            assertTrue(store.listPacksJson(false).contains("\"revision\":null"));
            File packs = new File(root, "city-packs");
            File pack = new File(packs, "saint-petersburg.gpkg");
            Files.write(pack.toPath(), new byte[] {1, 2, 3});
            pack.setLastModified(1_234L);
            CityPackStore.writeMeta(new File(packs, "saint-petersburg.meta"),
                new CityPackStore.PackMeta(3, "pack-date", "test"));
            assertTrue(store.listPacksJson(false).contains(
                "\"revision\":\"pack-date-3-" + pack.lastModified() + "\""));
        } finally {
            File packs = new File(root, "city-packs");
            new File(packs, "saint-petersburg.gpkg").delete();
            new File(packs, "saint-petersburg.meta").delete();
            new File(packs, "staging").delete();
            packs.delete(); root.delete();
        }
    }
}
