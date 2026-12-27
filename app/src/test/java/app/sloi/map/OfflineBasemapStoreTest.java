package app.sloi.map;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class OfflineBasemapStoreTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final byte[] PBF = {0x1a, 0};
    private static final String TEMPLATE = "https://tiles.openfreemap.org/planet/revision_one/{z}/{x}/{y}.pbf";
    private static final OfflineBasemapStore.Bounds SMALL = new OfflineBasemapStore.Bounds(30.30001, 59.90001, 30.30002, 59.90002);

    private static final class Server implements OfflineBasemapStore.ConnectionFactory {
        final List<URL> requests = new ArrayList<>();
        final List<HttpURLConnection> connections = new ArrayList<>();
        String template = TEMPLATE;
        int failAt = -1, failCount = 1, status = 200, closed;
        boolean emptyTiles, unknownLength, gzip;
        byte[] tileBytes = PBF;
        Runnable onRead, onDisconnect;
        @Override public HttpURLConnection open(URL url) throws IOException {
            int number = requests.size(); requests.add(url);
            byte[] body = url.getPath().equals("/planet")
                ? ("{\"tilejson\":\"3.0.0\",\"minzoom\":0,\"maxzoom\":14,\"tiles\":[\"" + template
                    + "\"],\"vector_layers\":[{\"id\":\"water\",\"fields\":{}}],\"attribution\":\"OpenStreetMap\"}").getBytes(StandardCharsets.UTF_8)
                : tileBytes;
            if (gzip) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                try (java.util.zip.GZIPOutputStream zip = new java.util.zip.GZIPOutputStream(out)) { zip.write(body); }
                body = out.toByteArray();
            }
            final byte[] response = body;
            HttpURLConnection connection = new HttpURLConnection(url) {
                @Override public int getResponseCode() {
                    if (number >= failAt && number < failAt + failCount) return 503;
                    return emptyTiles && url.getPath().startsWith("/planet/") ? 204 : status;
                }
                @Override public String getContentType() { return url.getPath().equals("/planet") ? "application/json" : "application/x-protobuf"; }
                @Override public long getContentLengthLong() { return unknownLength ? -1 : response.length; }
                @Override public String getContentEncoding() { return gzip ? "gzip" : null; }
                @Override public InputStream getInputStream() {
                    return new ByteArrayInputStream(response) {
                        @Override public synchronized int read(byte[] buffer, int offset, int length) {
                            int result = super.read(buffer, offset, Math.min(length, 128));
                            if (result > 0 && onRead != null) { Runnable action = onRead; onRead = null; action.run(); }
                            return result;
                        }
                    };
                }
                @Override public void disconnect() {
                    closed++;
                    if (onDisconnect != null) onDisconnect.run();
                }
                @Override public boolean usingProxy() { return false; }
                @Override public void connect() {}
            };
            connections.add(connection);
            return connection;
        }
    }

    private OfflineBasemapStore store(File directory, Server server) { return new OfflineBasemapStore(directory, server, OfflineBasemapStore.MAX_BYTES); }
    private OfflineBasemapStore.Request request(String id) { return new OfflineBasemapStore.Request(id, "Петербург", SMALL); }
    private static List<File> packages(File root) {
        List<File> result = new ArrayList<>();
        for (File child : root.listFiles()) if (child.isDirectory() && child.getName().startsWith("p-")) result.add(child);
        return result;
    }
    private static void expectIOException(String part, Throwing action) throws Exception {
        try { action.run(); fail("Expected failure: " + part); }
        catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains(part)); }
    }
    private interface Throwing { void run() throws Exception; }

    @Test public void installsCompletePinnedPyramidAndRestoresItAfterRestart() throws Exception {
        File root = temporary.newFolder(); Server server = new Server(); OfflineBasemapStore store = store(root, server);
        List<String> phases = new ArrayList<>(); List<Long> progress = new ArrayList<>();
        JSONObject record = store.download(request("one"), (phase, current, total) -> { phases.add(phase); progress.add(current); });
        assertEquals("installed", record.getString("status"));
        assertEquals(15, record.getInt("tileCount"));
        assertEquals(TEMPLATE, record.getString("revision"));
        assertEquals(16, server.requests.size()); // Metadata and one tile per zoom.
        assertFalse(record.has("fontCoverage"));
        assertFalse(new File(root, record.getString("id") + "/fonts").exists());
        assertEquals(server.requests.size(), server.closed);
        File directory = new File(root, record.getString("id"));
        JSONObject local = new JSONObject(new String(Files.readAllBytes(new File(directory, "tilejson.json").toPath()), StandardCharsets.UTF_8));
        assertEquals(14, local.getInt("maxzoom"));
        assertEquals(record.getString("tileJsonUrl").replace("tilejson.json", "tiles/{z}/{x}/{y}.pbf"), local.getJSONArray("tiles").getString(0));
        assertEquals("water", local.getJSONArray("vector_layers").getJSONObject(0).getString("id"));
        for (OfflineBasemapStore.Tile tile : OfflineBasemapStore.tiles(SMALL)) assertArrayEquals(PBF, Files.readAllBytes(new File(directory, tile.path()).toPath()));
        long stored = 0;
        try (java.util.stream.Stream<java.nio.file.Path> files = Files.walk(directory.toPath())) {
            stored = files.filter(Files::isRegularFile).mapToLong(path -> { try { return Files.size(path); } catch (IOException error) { throw new RuntimeException(error); } }).sum();
        }
        assertEquals(stored, record.getLong("bytes"));
        assertEquals("metadata", phases.get(0)); assertEquals("ready", phases.get(phases.size() - 1));
        for (int i = 1; i < progress.size(); i++) assertTrue(progress.get(i) >= progress.get(i - 1));
        for (HttpURLConnection connection : server.connections) {
            assertTrue(connection.getRequestProperty("User-Agent").startsWith("Sloi/"));
            assertFalse(connection.getInstanceFollowRedirects());
            assertEquals(10000, connection.getConnectTimeout()); assertEquals(15000, connection.getReadTimeout());
        }
        assertEquals(record.toString(), store(root, new Server()).record().toString());
        JSONObject copy = store.record(); copy.put("name", "mutated"); assertEquals("Петербург", store.record().getString("name"));
    }

    @Test public void failedReplacementKeepsCompleteExistingPackage() throws Exception {
        File root = temporary.newFolder(); Server server = new Server(); OfflineBasemapStore store = store(root, server);
        JSONObject ready = store.download(request("one"), null);
        server.failAt = server.requests.size() + 5;
        server.failCount = 2;
        expectIOException("HTTP 503", () -> store.download(request("two"), null));
        assertEquals(ready.toString(), store.record().toString());
        assertEquals(ready.toString(), store(root, new Server()).record().toString());
        assertEquals(1, packages(root).size());
        for (File file : root.listFiles()) assertFalse(file.getName().startsWith("staging-"));
    }

    @Test public void retriesOneShortServiceOutageWithoutRepeatingTheWholeMap() throws Exception {
        Server server = new Server();
        server.failAt = 5;
        OfflineBasemapStore store = store(temporary.newFolder(), server);
        try {
            assertEquals("installed", store.download(request("retry"), null).getString("status"));
            assertEquals(17, server.requests.size());
            assertEquals(server.requests.get(server.failAt), server.requests.get(server.failAt + 1));
        } finally { store.close(); }
    }

    @Test public void cancellationDoesNotBlockTheBridgeOnAnAndroidSocket() throws Exception {
        Server server = new Server();
        OfflineBasemapStore store = store(temporary.newFolder(), server);
        CountDownLatch reading = new CountDownLatch(1), disconnecting = new CountDownLatch(1), release = new CountDownLatch(1);
        server.onRead = () -> { reading.countDown(); await(release); };
        server.onDisconnect = () -> { disconnecting.countDown(); await(release); };
        ExecutorService worker = Executors.newSingleThreadExecutor(), bridge = Executors.newSingleThreadExecutor();
        try {
            Future<?> transfer = worker.submit(() -> {
                expectIOException("отменена", () -> store.download(request("cancel"), null));
                return null;
            });
            assertTrue(reading.await(2, TimeUnit.SECONDS));
            bridge.submit(store::cancel).get(500, TimeUnit.MILLISECONDS);
            assertTrue(disconnecting.await(2, TimeUnit.SECONDS));
            assertFalse(transfer.isDone());
            release.countDown();
            transfer.get(2, TimeUnit.SECONDS);
            assertNull(store.record());
        } finally {
            release.countDown();
            store.close();
            worker.shutdownNow();
            bridge.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(3, TimeUnit.SECONDS)); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
    }

    @Test public void cancelledReplacementKeepsOldPackageAndCanBeRetried() throws Exception {
        File root = temporary.newFolder(); Server server = new Server(); OfflineBasemapStore store = store(root, server);
        JSONObject ready = store.download(request("one"), null);
        server.onRead = store::cancel;
        expectIOException("отменена", () -> store.download(request("two"), null));
        assertEquals(ready.toString(), store.record().toString()); assertEquals(1, packages(root).size());
        JSONObject replacement = store.download(request("three"), null);
        assertNotEquals(ready.getString("id"), replacement.getString("id"));
        assertTrue(new File(root, ready.getString("id") + "/tilejson.json").isFile());
        assertEquals(2, packages(root).size());
        // A WebView may finish requests against the previous immutable URL.
        store.download(request("four"), null); assertEquals(2, packages(root).size());
        store(root, new Server()); assertEquals(1, packages(root).size());
    }

    @Test public void broadAreaIsRejectedBeforeAnyNetworkRequest() throws Exception {
        Server server = new Server(); OfflineBasemapStore store = store(temporary.newFolder(), server);
        expectIOException("3000", () -> store.download(new OfflineBasemapStore.Request("large", "Мир", new OfflineBasemapStore.Bounds(-180, -80, 180, 80)), null));
        assertTrue(server.requests.isEmpty()); assertNull(store.record());
    }

    @Test public void bytesAreBoundedEvenWithoutContentLengthAndOldMapSurvives() throws Exception {
        File root = temporary.newFolder(); Server server = new Server(); OfflineBasemapStore store = store(root, server);
        JSONObject ready = store.download(request("one"), null);
        long limit = 1200;
        OfflineBasemapStore bounded = new OfflineBasemapStore(root, server, limit);
        server.unknownLength = true; server.tileBytes = new byte[8192]; // Unknown length cannot bypass the budget.
        expectIOException("50 МБ", () -> bounded.download(request("two"), null));
        assertEquals(ready.toString(), bounded.record().toString()); assertEquals(1, packages(root).size());
        assertEquals(50_000_000L, OfflineBasemapStore.MAX_BYTES);
    }

    @Test public void validEmpty204TilesAreInstalledAndRestored() throws Exception {
        File root = temporary.newFolder(); Server server = new Server(); server.emptyTiles = true;
        OfflineBasemapStore store = store(root, server); JSONObject record = store.download(request("empty"), null);
        for (OfflineBasemapStore.Tile tile : OfflineBasemapStore.tiles(SMALL)) assertEquals(0, new File(root, record.getString("id") + "/" + tile.path()).length());
        assertNotNull(store(root, new Server()).record());
    }

    @Test public void unsupportedTemplateAndRedirectAreRejectedWithoutFollowing() throws Exception {
        Server server = new Server(); server.template = "https://evil.test/{z}/{x}/{y}.pbf";
        OfflineBasemapStore store = store(temporary.newFolder(), server);
        expectIOException("недопустимый", () -> store.download(request("one"), null)); assertEquals(1, server.requests.size());
        server = new Server(); server.status = 302; final Server redirect = server;
        final OfflineBasemapStore other = store(temporary.newFolder(), server);
        expectIOException("HTTP 302", () -> other.download(request("two"), null)); assertEquals(1, redirect.requests.size());
    }

    @Test public void badProtobufDoesNotPublishPartialPackage() throws Exception {
        Server server = new Server(); server.tileBytes = "<html>blocked</html>".getBytes(StandardCharsets.UTF_8);
        File root = temporary.newFolder(); OfflineBasemapStore store = store(root, server);
        expectIOException("повреждённые", () -> store.download(request("bad"), null)); assertNull(store.record()); assertTrue(packages(root).isEmpty());
        assertFalse(OfflineBasemapStore.validProtobuf(new byte[]{0x1a, 0x05, 1}));
        assertFalse(OfflineBasemapStore.validProtobuf(new byte[]{8, (byte)0x80}));
        assertTrue(OfflineBasemapStore.validProtobuf(new byte[0]));
    }

    @Test public void compressedResourcesUseDecodedByteBudgetAndAreSavedDecoded() throws Exception {
        File root = temporary.newFolder(); Server server = new Server(); server.gzip = true;
        OfflineBasemapStore store = store(root, server); JSONObject record = store.download(request("gzip"), null);
        assertArrayEquals(PBF, Files.readAllBytes(new File(root, record.getString("id") + "/tiles/0/0/0.pbf").toPath()));
    }

    @Test public void deleteRemovesBothCurrentAndPrevious() throws Exception {
        File root = temporary.newFolder(); OfflineBasemapStore store = store(root, new Server());
        store.download(request("one"), null); store.download(request("two"), null); assertEquals(2, packages(root).size());
        store.delete(); assertNull(store.record()); assertTrue(packages(root).isEmpty());
        assertNull(store(root, new Server()).record());
    }

    @Test public void startupRejectsMissingTilesAndDiscardsAbandonedStaging() throws Exception {
        File root = temporary.newFolder(); OfflineBasemapStore store = store(root, new Server());
        JSONObject record = store.download(request("one"), null);
        assertTrue(new File(root, "staging-abandoned").mkdirs());
        assertTrue(new File(root, record.getString("id") + "/tiles/0/0/0.pbf").delete());
        assertNull(store(root, new Server()).record());
        assertTrue(packages(root).isEmpty()); assertFalse(new File(root, "staging-abandoned").exists());
    }

    @Test public void deferredStartupWaitsForVerifiedMapsAndCleansStagingOnWorker() throws Exception {
        File root = temporary.newFolder();
        OfflineBasemapStore original = store(root, new Server());
        String id = original.download(request("saved"), null).getString("id");
        original.close();
        File abandoned = new File(root, "staging-abandoned");
        assertTrue(abandoned.mkdir());
        List<Runnable> queued = new ArrayList<>();
        OfflineBasemapStore restored = new OfflineBasemapStore(root, new Server(), OfflineBasemapStore.MAX_BYTES, queued::add);
        ExecutorService readers = Executors.newFixedThreadPool(2);
        try {
            assertEquals(1, queued.size());
            assertTrue("Construction must leave disk maintenance to the worker", abandoned.isDirectory());
            Future<JSONObject> record = readers.submit(restored::record);
            Future<OfflineBasemapStore.BuildingTiles> buildings = readers.submit(() -> restored.buildingTiles(SMALL, SMALL));
            assertThrows(java.util.concurrent.TimeoutException.class, () -> record.get(100, TimeUnit.MILLISECONDS));
            assertThrows(java.util.concurrent.TimeoutException.class, () -> buildings.get(100, TimeUnit.MILLISECONDS));
            queued.remove(0).run();
            assertEquals(id, record.get(2, TimeUnit.SECONDS).getString("id"));
            assertEquals(id, buildings.get(2, TimeUnit.SECONDS).id);
            assertFalse(abandoned.exists());
            restored.deleteArea(id);
            assertNull(restored.record());
        } finally {
            restored.close();
            readers.shutdownNow();
        }
    }

    @Test public void closedPendingRestorationCannotDeleteAnotherStoresFiles() throws Exception {
        File root = temporary.newFolder();
        List<Runnable> queued = new ArrayList<>();
        OfflineBasemapStore pending = new OfflineBasemapStore(root, new Server(), OfflineBasemapStore.MAX_BYTES, queued::add);
        ExecutorService bridge = Executors.newSingleThreadExecutor();
        try {
            Future<JSONObject> record = bridge.submit(pending::record);
            assertThrows(java.util.concurrent.TimeoutException.class, () -> record.get(100, TimeUnit.MILLISECONDS));
            pending.close();
            assertThrows(java.util.concurrent.ExecutionException.class, () -> record.get(2, TimeUnit.SECONDS));
            OfflineBasemapStore replacement = store(root, new Server());
            try {
                String id = replacement.download(request("replacement"), null).getString("id");
                queued.remove(0).run();
                assertAreas(replacement, id);
                assertTrue(new File(root, id + "/tilejson.json").isFile());
                assertAreas(store(root, new Server()), id);
            } finally { replacement.close(); }
        } finally {
            pending.close();
            bridge.shutdownNow();
        }
    }

    @Test public void restorationDuringCancelledDownloadKeepsLiveStagingAndPublishedMap() throws Exception {
        File root = temporary.newFolder();
        Server server = new Server();
        OfflineBasemapStore previous = store(root, server);
        String id = previous.download(request("saved"), null).getString("id");
        CountDownLatch reading = new CountDownLatch(1), release = new CountDownLatch(1);
        server.onRead = () -> { reading.countDown(); await(release); };
        ExecutorService transfer = Executors.newSingleThreadExecutor(), recovery = Executors.newSingleThreadExecutor();
        try {
            Future<?> downloading = transfer.submit(() -> {
                expectIOException("отменена", () -> previous.download(request("old-transfer"), null));
                return null;
            });
            assertTrue(reading.await(2, TimeUnit.SECONDS));
            previous.close();
            OfflineBasemapStore replacement = new OfflineBasemapStore(root, new Server(), OfflineBasemapStore.MAX_BYTES, recovery);
            try {
                assertEquals(id, replacement.record().getString("id"));
                File[] staging = root.listFiles(file -> file.getName().startsWith("staging-"));
                assertNotNull(staging);
                assertEquals("The previous worker still owns the unfinished transfer", 1, staging.length);
                release.countDown();
                downloading.get(2, TimeUnit.SECONDS);
                assertFalse(staging[0].exists());
                assertAreas(replacement, id);
                assertTrue(new File(root, id + "/tilejson.json").isFile());
            } finally { replacement.close(); }
        } finally {
            release.countDown();
            previous.close();
            transfer.shutdownNow();
            recovery.shutdownNow();
        }
    }

    @Test public void requestValidationRejectsInvalidShapeCoordinatesAndIdentifiers() throws Exception {
        OfflineBasemapStore.Request parsed = OfflineBasemapStore.Request.parse("{\"requestId\":\"one\",\"bounds\":[[30.3,59.9],[30.4,60.0]]}");
        assertEquals("Область карты", parsed.name); assertEquals(30.3, parsed.bounds.west, 0);
        for (String json : new String[]{"{}", "{\"requestId\":\"\",\"bounds\":[[0,0],[1,1]]}",
            "{\"requestId\":\"a\",\"bounds\":[[\"0\",0],[1,1]]}",
            "{\"requestId\":\"a\",\"bounds\":[[1,0],[0,1]]}",
            "{\"requestId\":\"a\",\"bounds\":[[0,0],[1,90]]}",
            "{\"requestId\":\"a\",\"bounds\":[[-181,0],[1,1]]}",
            "{\"requestId\":\"a\",\"bounds\":[[0,0],[1,1],[2,2]]}"}) expectIOException("Некоррект", () -> OfflineBasemapStore.Request.parse(json));
        expectIOException("Некоррект", () -> new OfflineBasemapStore.Bounds(Double.NaN, 0, 1, 1).validate());
    }

    private static final OfflineBasemapStore.Bounds MOSCOW =
        new OfflineBasemapStore.Bounds(37.61001, 55.75001, 37.61002, 55.75002);

    private static OfflineBasemapStore.Request area(String name, OfflineBasemapStore.Bounds bounds, String replaceId)
            throws Exception {
        JSONObject data = new JSONObject().put("requestId", "test").put("name", name)
            .put("bounds", bounds.json()).put("keepExisting", true);
        if (replaceId != null) data.put("replaceId", replaceId);
        return OfflineBasemapStore.Request.parse(data.toString());
    }

    private static void assertAreas(OfflineBasemapStore store, String... ids) throws Exception {
        JSONObject record = store.record();
        assertEquals(ids[0], record.getString("id"));
        JSONArray areas = record.getJSONArray("areas");
        assertEquals(ids.length, areas.length());
        for (int i = 0; i < ids.length; i++) {
            JSONObject area = areas.getJSONObject(i);
            assertEquals(ids[i], area.getString("id"));
            assertEquals(OfflineBasemapStore.ORIGIN + "/basemap/" + ids[i] + "/tilejson.json", area.getString("tileJsonUrl"));
            assertFalse(area.has("areas"));
        }
    }

    @Test public void legacyPointerMigratesWithoutChangingOldUrlAndReplacementIsTargeted() throws Exception {
        File root = temporary.newFolder();
        Server server = new Server();
        OfflineBasemapStore original = store(root, server);
        String first = original.download(request("old"), null).getString("id");
        original.close();
        // Legacy manifests may still describe glyphs that are now in the APK.
        File manifest = new File(root, first + "/manifest.json");
        JSONObject legacy = new JSONObject(new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8));
        legacy.put("fontCoverage", "latin-cyrillic");
        Files.write(manifest.toPath(), legacy.toString().getBytes(StandardCharsets.UTF_8));
        File index = new File(root, "active.json");
        Files.write(index.toPath(), new JSONObject().put("id", first).toString().getBytes(StandardCharsets.UTF_8));
        OfflineBasemapStore migrated = store(root, server);
        assertAreas(migrated, first);
        String second = migrated.download(area("Москва", MOSCOW, null), null).getString("id");
        assertAreas(migrated, second, first);
        assertEquals(2 + OfflineBasemapStore.tiles(SMALL).size() + OfflineBasemapStore.tiles(MOSCOW).size(),
            server.requests.size());
        for (URL url : server.requests) assertFalse(url.getPath().startsWith("/fonts/"));
        migrated.record().getJSONArray("areas").getJSONObject(1).put("name", "mutated");
        assertEquals("Петербург", migrated.record().getJSONArray("areas").getJSONObject(1).getString("name"));
        migrated.close();

        OfflineBasemapStore restored = store(root, server);
        assertAreas(restored, second, first);
        String updated = restored.download(area("Петербург, центр", SMALL, first), null).getString("id");
        assertAreas(restored, updated, second);
        assertTrue(new File(root, first + "/tilejson.json").isFile());
        int requests = server.requests.size();
        expectIOException("не найдена", () -> restored.download(area("Устаревшая", SMALL, first), null));
        assertEquals(requests, server.requests.size());
        String latest = restored.download(request("legacy"), null).getString("id");
        assertAreas(restored, latest, second);
        restored.close();
        assertAreas(store(root, server), latest, second);
        assertEquals(2, packages(root).size());
    }

    @Test public void failedTransferAndFailedIndexWritesPreserveEveryArea() throws Exception {
        File root = temporary.newFolder();
        Server server = new Server();
        OfflineBasemapStore store = store(root, server);
        String first = store.download(request("one"), null).getString("id");
        String second = store.download(area("Москва", MOSCOW, null), null).getString("id");
        server.status = 429;
        expectIOException("занят", () -> store.download(area("Обновление", SMALL, first), null));
        server.status = 200;
        assertAreas(store, second, first);
        File temp = new File(root, "active.tmp");
        assertTrue(temp.mkdir());
        assertThrows(IOException.class, () -> store.download(area("Обновление", SMALL, first), null));
        assertThrows(IOException.class, () -> store.deleteArea(second));
        assertAreas(store, second, first);
        assertTrue(temp.delete());
        assertEquals(2, packages(root).size());
        store.close();
        assertAreas(store(root, server), second, first);
    }

    @Test public void deleteDuringDownloadCancelsPublicationAndRemovesOnlyChosenArea() throws Exception {
        File root = temporary.newFolder();
        Server server = new Server();
        OfflineBasemapStore store = store(root, server);
        String first = store.download(request("one"), null).getString("id");
        String second = store.download(area("Москва", MOSCOW, null), null).getString("id");
        expectIOException("не найдена", () -> store.deleteArea("../active.json"));
        expectIOException("отменена", () -> store.download(area("Новое", SMALL, null), (phase, current, total) -> {
            if ("install".equals(phase)) {
                assertThrows(IOException.class, () -> store.download(request("concurrent"), null));
                try { store.deleteArea(second); }
                catch (IOException error) { throw new AssertionError(error); }
            }
        }));
        assertAreas(store, first);
        assertEquals(1, packages(root).size());
        assertFalse(new File(root, second).exists());
        store.close();
        expectIOException("отменена", () -> store.deleteArea(first));
        expectIOException("отменена", () -> store.download(request("stale"), null));
        OfflineBasemapStore restarted = store(root, server);
        assertAreas(restarted, first);
        restarted.deleteArea(first);
        assertNull(restarted.record());
        assertNull(store(root, server).record());
        assertTrue(packages(root).isEmpty());
    }

    @Test public void looksUpBuildingsByCoverageAndSkipsIncompletePackagesOnRestart() throws Exception {
        File root = temporary.newFolder();
        Server server = new Server();
        OfflineBasemapStore store = store(root, server);
        OfflineBasemapStore.Bounds wide = new OfflineBasemapStore.Bounds(30.27, 59.89, 30.33, 59.91);
        String first = store.download(area("Центр", wide, null), null).getString("id");
        String second = store.download(area("Москва", MOSCOW, null), null).getString("id");
        String third = store.download(area("Квартал", SMALL, null), null).getString("id");
        assertEquals(second, store.buildingTiles(MOSCOW, MOSCOW).id);
        assertEquals(third, store.buildingTiles(SMALL, SMALL).id);
        assertEquals(first, store.buildingTiles(SMALL, wide).id);
        OfflineBasemapStore.BuildingTiles selected = store.buildingTiles(SMALL, SMALL);
        assertTrue(new File(selected.directory, selected.tiles.get(0).path()).delete());
        assertEquals(first, store.buildingTiles(SMALL, SMALL).id);
        store.close();
        OfflineBasemapStore restored = store(root, server);
        assertAreas(restored, second, first);
        assertFalse(new File(root, third).exists());
        restored.deleteArea(first);
        assertAreas(restored, second);
        assertFalse(new File(root, first).exists());
        restored.download(area("Новый район", SMALL, null), null);
        restored.delete();
        assertTrue(packages(root).isEmpty());
    }

    @Test public void areaLimitRejectsAddBeforeNetworkButAllowsUpdateWithoutEviction() throws Exception {
        File root = temporary.newFolder();
        Server server = new Server();
        OfflineBasemapStore store = store(root, server);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < OfflineBasemapStore.MAX_AREAS; i++) {
            ids.add(0, store.download(area("Место " + i, SMALL, null), null).getString("id"));
        }
        int requests = server.requests.size();
        expectIOException("Уже сохранено", () -> store.download(area("Лишняя", MOSCOW, null), null));
        assertEquals(requests, server.requests.size());
        assertAreas(store, ids.toArray(new String[0]));
        String old = ids.remove(ids.size() - 1);
        ids.add(0, store.download(area("Новое", MOSCOW, old), null).getString("id"));
        store.close();
        assertAreas(store(root, server), ids.toArray(new String[0]));
    }

    @Test public void unreadableIndexDoesNotTriggerOrphanCleanupOrOverwrite() throws Exception {
        File root = temporary.newFolder();
        Server server = new Server();
        OfflineBasemapStore store = store(root, server);
        String first = store.download(request("one"), null).getString("id");
        String second = store.download(area("Москва", MOSCOW, null), null).getString("id");
        store.close();
        File index = new File(root, "active.json");
        byte[] saved = Files.readAllBytes(index.toPath());
        int requests = server.requests.size();
        for (String damaged : new String[]{"{", "{\"ids\":[]}"}) {
            Files.write(index.toPath(), damaged.getBytes(StandardCharsets.UTF_8));
            OfflineBasemapStore restarted = store(root, server);
            assertNull(restarted.record());
            expectIOException("список", () -> restarted.download(request("legacy"), null));
            assertEquals(requests, server.requests.size());
            assertEquals(2, packages(root).size());
            restarted.close();
        }
        Files.write(index.toPath(), saved);
        assertAreas(store(root, server), second, first);
    }

    @Test public void malformedOptionsCannotSilentlyReplaceTheLatestMap() throws Exception {
        JSONObject data = new JSONObject().put("requestId", "a").put("bounds", SMALL.json());
        data.put("keepExisting", "yes");
        expectIOException("Некоррект", () -> OfflineBasemapStore.Request.parse(data.toString()));
        data.put("keepExisting", true);
        for (Object invalid : new Object[]{"../active.json", "", 3, JSONObject.NULL}) {
            data.put("replaceId", invalid);
            expectIOException("Некоррект", () -> OfflineBasemapStore.Request.parse(data.toString()));
        }
    }
}
