package app.sloi.map;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public final class TransitPackStoreTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    private static ByteArrayInputStream source(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    private static final TransitPackStore.Builder BUILDER = (archive, folder, cancelled, progress) -> {
        assertEquals(0, folder.list().length);
        byte[] payload = Files.readAllBytes(archive.toPath());
        Files.write(new File(folder, "index.json").toPath(), payload);
        for (int i = 0; i <= 100; i++) progress.accept(i);
        Files.write(new File(folder, "123.json").toPath(), payload);
        return new GtfsCatalog.Stats(1, 2, 3);
    };

    private TransitPackStore store(TransitPackStore.Builder builder) {
        TransitPackStore store = new TransitPackStore(files.getRoot(), builder, url -> { throw new AssertionError("Unexpected network"); });
        store.restore();
        return store;
    }

    @Test public void firstStartupReclaimsAbandonedFilesWithoutAnotherDownload() throws Exception {
        File root = files.newFolder("offline-transit");
        File folder = new File(root, "t-0123456789abcdef0123456789abcdef");
        assertTrue(folder.mkdir());
        assertTrue(new File(folder, "index.json").createNewFile());
        assertTrue(new File(root, "current.tmp").createNewFile());
        assertTrue(new File(root, "feed.tmp").createNewFile());
        File unrelated = new File(root, "keep.txt");
        assertTrue(unrelated.createNewFile());
        TransitPackStore store = new TransitPackStore(files.getRoot());
        assertTrue("Construction on the Activity thread must not scan or delete files", folder.exists());
        store.restore();
        assertNull(store.record());
        assertArrayEquals(new String[]{"keep.txt"}, root.list());
    }

    private static String read(InputStream stream) throws IOException {
        assertNotNull(stream);
        try (InputStream in = stream) { return new String(in.readAllBytes(), StandardCharsets.UTF_8); }
    }

    @Test public void replacementChangesVersionKeepsOpenReadersAndPublishesOnlyKnownFiles() throws Exception {
        TransitPackStore store = store(BUILDER);
        assertNull(store.record());
        List<String> events = new ArrayList<>();
        store.importPackage(source("old"), -1, (phase, done, total) -> events.add(phase + ":" + done + "/" + total));
        assertTrue(events.contains("import:3/3"));
        assertTrue(events.contains("build:0/100"));
        assertEquals("build:100/100", events.get(events.size() - 1));
        assertTrue(events.size() < 10);
        JSONObject record = store.record();
        String first = record.getString("version");
        assertTrue(first.matches("[a-z0-9-]+"));
        assertEquals(1, record.getInt("routes"));
        assertEquals(2, record.getInt("directions"));
        assertEquals(3, record.getInt("stops"));
        assertEquals(6, record.getLong("bytes"));
        assertTrue(record.getLong("savedAt") > 0);
        record.put("routes", 33);
        assertEquals(1, store.record().getInt("routes"));

        File root = new File(files.getRoot(), "offline-transit");
        File previous = new File(root, first);
        assertTrue(new File(previous, "777.json").createNewFile());
        for (String name : Arrays.asList("", "/index.json", "../current.json", "777.json", "index.json/..",
                "index.json?query", "123.json/", "%2e%2e/123.json", "INDEX.JSON", "current.json")) {
            assertNull(name, store.open(first + "/" + name));
        }
        assertNull(store.open(null));
        assertNull(store.open("index.json"));
        assertEquals("old", read(store.open(first + "/index.json")));
        InputStream retained = store.open(first + "/123.json");
        store.importPackage(source("new"), 3, null);
        assertFalse(previous.exists());
        assertEquals("old", read(retained));
        assertNull(store.open(first + "/123.json"));
        String current = store.record().getString("version");
        assertNotEquals(first, current);
        store.close();
        assertNull(store.open(current + "/123.json"));
        assertThrows(InterruptedIOException.class, () -> store.importPackage(source("bad"), 3, null));
        TransitPackStore restarted = store(BUILDER);
        assertEquals("new", read(restarted.open(current + "/123.json")));
        restarted.delete();
        assertNull(restarted.record());
        assertNull(restarted.open(current + "/index.json"));
        assertNull(store(BUILDER).record());
        assertEquals(0, root.list().length);
    }

    @Test public void failedOrCancelledInstallCannotReplaceCommittedCatalogue() throws Exception {
        TransitPackStore store = store(BUILDER);
        store.importPackage(source("v1"), 2, null);
        String version = store.record().getString("version");
        for (long declared : new long[]{1, 5, 96L * 1024 * 1024 + 1}) {
            assertThrows(IOException.class, () -> store.importPackage(source("v2"), declared, null));
        }
        assertThrows(IOException.class, () -> store.importPackage(source(""), -1, null));
        for (String stop : Arrays.asList("import", "build")) {
            assertThrows(InterruptedIOException.class, () -> store.importPackage(source("v2"), 2,
                    (phase, done, total) -> { if (phase.equals(stop) && done == total) store.cancel(); }));
        }
        TransitPackStore broken = store((archive, folder, cancelled, progress) -> {
            BUILDER.build(archive, folder, cancelled, progress);
            throw new IOException("Builder failed");
        });
        assertThrows(IOException.class, () -> broken.importPackage(source("v2"), 2, null));
        TransitPackStore invalid = store((archive, folder, cancelled, progress) -> {
            GtfsCatalog.Stats stats = BUILDER.build(archive, folder, cancelled, progress);
            Files.move(new File(folder, "123.json").toPath(), new File(folder, "private.json").toPath());
            return stats;
        });
        assertThrows(IOException.class, () -> invalid.importPackage(source("v2"), 2, null));
        File root = new File(files.getRoot(), "offline-transit");
        assertEquals(2, root.list().length);
        // Simulate process death before replacing current.json.
        File abandoned = new File(root, "t-0123456789abcdef0123456789abcdef");
        assertTrue(abandoned.mkdir());
        assertTrue(new File(abandoned, "index.json").createNewFile());
        assertTrue(new File(root, "current.tmp").createNewFile());
        assertTrue(new File(root, "feed.tmp").createNewFile());
        TransitPackStore restored = store(BUILDER);
        assertFalse(abandoned.exists());
        assertFalse(new File(root, "current.tmp").exists());
        assertFalse(new File(root, "feed.tmp").exists());
        assertEquals("v1", read(restored.open(version + "/index.json")));
        restored.importPackage(source("v3"), 2, null);
        assertFalse(abandoned.exists());
        String next = restored.record().getString("version");
        Files.write(new File(root, next + "/123.json").toPath(), new byte[0]);
        assertNull(restored.open(next + "/123.json"));
        TransitPackStore damaged = store(BUILDER);
        assertNull(damaged.record());
        assertThrows(IOException.class, () -> damaged.importPackage(source(""), -1, null));
        assertTrue(new File(root, next + "/index.json").exists());
        damaged.importPackage(source("v4"), 2, null);
        assertFalse(new File(root, next).exists());
        String repaired = damaged.record().getString("version");
        assertEquals("v4", read(store(BUILDER).open(repaired + "/123.json")));
    }

    @Test public void cancelUnblocksAnImportedDocumentWithoutClosingOnTheCallingThread() throws Exception {
        TransitPackStore store = store(BUILDER);
        CountDownLatch reading = new CountDownLatch(1), released = new CountDownLatch(1);
        Thread caller = Thread.currentThread();
        InputStream document = new InputStream() {
            @Override public int read() throws IOException {
                reading.countDown();
                try { if (!released.await(4, TimeUnit.SECONDS)) throw new IOException("Blocked"); }
                catch (InterruptedException error) { throw new IOException(error); }
                throw new IOException("Closed");
            }
            @Override public void close() {
                assertNotSame(caller, Thread.currentThread());
                released.countDown();
            }
        };
        FutureTask<InterruptedIOException> worker = new FutureTask<>(() ->
                assertThrows(InterruptedIOException.class, () -> store.importPackage(document, -1, null)));
        new Thread(worker).start();
        assertTrue(reading.await(2, TimeUnit.SECONDS));
        store.cancel();
        assertNotNull(worker.get(2, TimeUnit.SECONDS));
        assertNull(store.record());
        store.importPackage(source("retry"), 5, null);
        assertNotNull(store.record());
    }

    @Test public void downloadRequiresSuccessfulFixedHttpsSourceAndBoundedBody() throws Exception {
        class Feed extends HttpURLConnection {
            int status = 200;
            long size = 3;
            boolean disconnected;
            Feed(URL url) { super(url); }
            @Override public void disconnect() { disconnected = true; }
            @Override public boolean usingProxy() { return false; }
            @Override public void connect() {}
            @Override public int getResponseCode() throws IOException {
                assertEquals("https://transport.orgp.spb.ru/Portal/transport/internalapi/gtfs/feed.zip", getURL().toString());
                assertFalse(getInstanceFollowRedirects());
                assertEquals(15_000, getReadTimeout());
                if (status == -1) throw new SocketTimeoutException();
                return status;
            }
            @Override public long getContentLengthLong() { return size; }
            @Override public InputStream getInputStream() { return source("zip"); }
        }
        Feed feed = new Feed(new URL("https://transport.orgp.spb.ru/Portal/transport/internalapi/gtfs/feed.zip"));
        TransitPackStore store = new TransitPackStore(files.getRoot(), BUILDER, url -> {
            assertEquals(feed.getURL().toString(), url.toString());
            return feed;
        });
        List<String> events = new ArrayList<>();
        store.download((phase, done, total) -> events.add(phase));
        assertTrue(events.contains("download"));
        assertTrue(feed.disconnected);
        String version = store.record().getString("version");
        for (int status : new int[]{302, 404, -1}) {
            feed.status = status;
            IOException failure = assertThrows(IOException.class, () -> store.download(null));
            assertFalse(failure instanceof InterruptedIOException);
        }
        feed.status = 200;
        feed.size = Long.MAX_VALUE;
        assertThrows(IOException.class, () -> store.download(null));
        assertEquals(version, store.record().getString("version"));
    }
}
