package app.sloi.map;

import static org.junit.Assert.*;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class CityStreetStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private OfflinePlaceStore.Source source(String revision) throws IOException {
        File file = temp.newFile();
        Files.write(file.toPath(), new byte[]{1, 2, 3});
        return new OfflinePlaceStore.Source("sample", "Город", file, revision, CityPackStore.PETERSBURG_BOUNDS);
    }

    private static long build(OfflinePlaceStore.Source source, File file, CityStreetIndex.Progress progress) throws IOException {
        byte[] block = new byte[4096];
        byte[] prefix = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(prefix, 0, block, 0, prefix.length);
        Files.write(file.toPath(), block);
        progress.update(10, 10);
        return 10;
    }

    private static String path(CityStreetStore store) throws Exception {
        return store.record().getString("tileJsonUrl").split("/city-map/")[1].replace("tilejson.json", "");
    }

    @Test public void publishedMetadataIsLocalAndOnlyMatchingXyzTilesAreRendered() throws Exception {
        AtomicInteger draws = new AtomicInteger();
        CityStreetStore store = new CityStreetStore(temp.newFolder(), CityStreetStoreTest::build, (file, z, x, y, overview) -> {
            draws.incrementAndGet();
            assertTrue(file.isFile());
            assertEquals(14, z); assertEquals(9572, x); assertEquals(4763, y);
            return new byte[]{7, 8, 9};
        });
        OfflinePlaceStore.Source source = source("one");
        store.retain(Collections.singletonList(source));
        assertNull(store.record());
        store.ensure(source, null);
        String prefix = path(store);
        assertTrue(prefix.matches("v1-[a-f0-9]{32}/"));
        try (InputStream in = store.open(prefix + "tilejson.json")) {
            JSONObject json = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals(8, json.getInt("minzoom")); assertEquals(14, json.getInt("maxzoom"));
            assertEquals("https://appassets.androidplatform.net/city-map/" + prefix + "tiles/{z}/{x}/{y}.pbf",
                json.getJSONArray("tiles").getString(0));
            assertEquals(30.042, json.getJSONArray("bounds").getDouble(0), .000001);
        }
        for (String bad : new String[]{"tiles/7/1/0.pbf", "tiles/15/1/0.pbf", "tiles/8/0/256.pbf",
                "tiles/9/512/3.pbf", "tiles/-1/0/0.pbf", "tiles/11/012/4.pbf", "../../sample.sqlite", "tilejson.json/"}) {
            assertNull(bad, store.open(prefix + bad));
        }
        assertNull(store.open("wrong/" + prefix + "tilejson.json"));
        assertEquals(-1, store.open(prefix + "tiles/14/1/0.pbf").read());
        String tile = prefix + "tiles/14/9572/4763.pbf";
        InputStream cancelled = store.open(tile);
        cancelled.close();
        assertThrows(IOException.class, cancelled::read);
        assertEquals(0, draws.get());
        for (int i = 0; i < 3; i++) try (InputStream in = store.open(tile)) {
            assertArrayEquals(new byte[]{7, 8, 9}, in.readAllBytes());
        }
        assertEquals(1, draws.get());
        store.close();
        assertNull(store.open(tile));
    }

    @Test public void overviewUsesDistinctCacheKeysAndRetiresWithItsSnapshot() throws Exception {
        AtomicInteger draws = new AtomicInteger();
        CityStreetStore store = ready((file, z, x, y, overview) -> {
            assertEquals(10, z); assertEquals(598, x); assertEquals(297, y);
            draws.incrementAndGet();
            return new byte[]{(byte) (overview ? 1 : 2)};
        });
        try {
            String prefix = path(store), road = prefix + "overview/10/598/297.pbf";
            String full = prefix + "tiles/10/598/297.pbf";
            for (String bad : new String[]{"9/299/148", "11/1196/594", "10/1024/297", "10/598/1024",
                    "10/0598/297", "10/598/-1", "10/598/../297", "010/598/297"}) {
                assertNull(bad, store.open(prefix + "overview/" + bad + ".pbf"));
            }
            assertEquals(-1, store.open(prefix + "overview/10/0/0.pbf").read());
            for (int i = 0; i < 2; i++) {
                assertArrayEquals(new byte[]{1}, new Read(store.open(road)).result());
                assertArrayEquals(new byte[]{2}, new Read(store.open(full)).result());
            }
            assertEquals(2, draws.get());
            InputStream retired = store.open(road);
            OfflinePlaceStore.Source next = source("next");
            store.retain(Collections.singletonList(next)); store.ensure(next, null);
            assertNull(store.open(road));
            assertThrows(IOException.class, retired::read);
            assertArrayEquals(new byte[]{1}, new Read(store.open(path(store) + "overview/10/598/297.pbf")).result());
            assertEquals(3, draws.get());
        } finally { store.close(); }
    }

    @Test public void changingRevisionInvalidatesStreamsAndDeletionRetiresTheIndex() throws Exception {
        File directory = temp.newFolder();
        CityStreetStore store = new CityStreetStore(directory, CityStreetStoreTest::build, (f, z, x, y, overview) -> new byte[]{2});
        OfflinePlaceStore.Source first = source("A");
        store.retain(Collections.singletonList(first)); store.ensure(first, null);
        String old = path(store);
        InputStream pending = store.open(old + "tiles/14/9572/4763.pbf");
        OfflinePlaceStore.Source second = source("B");
        store.retain(Collections.singletonList(second));
        assertThrows(IOException.class, pending::read);
        assertNull(store.record());
        assertNull(store.open(old + "tilejson.json"));
        store.ensure(second, null);
        assertNotEquals(old, path(store));
        assertEquals(1, directory.listFiles().length);
        store.retain(Collections.emptyList());
        assertEquals(0, directory.listFiles().length);
        assertNull(store.record());
    }

    @Test public void matchingIndexSurvivesRestartButTruncatedFilesAreNotServed() throws Exception {
        File directory = temp.newFolder();
        AtomicInteger builds = new AtomicInteger();
        CityStreetStore.Builder builder = (source, file, progress) -> {
            builds.incrementAndGet(); return build(source, file, progress);
        };
        OfflinePlaceStore.Source source = source("stable");
        CityStreetStore store = new CityStreetStore(directory, builder, null);
        store.retain(Collections.singletonList(source)); store.ensure(source, null);
        String installed = path(store); store.close();
        store = new CityStreetStore(directory, builder, null);
        store.retain(Collections.singletonList(source));
        assertEquals(installed, path(store));
        store.ensure(source, null);
        assertEquals(1, builds.get());
        store.close();
        Files.write(directory.listFiles()[0].toPath(), new byte[32]);
        store = new CityStreetStore(directory, builder, null);
        store.retain(Collections.singletonList(source));
        assertNull(store.record());
        store.ensure(source, null);
        assertEquals(2, builds.get()); assertEquals(installed, path(store));
    }

    @Test public void cancellationAndMidBuildReplacementDoNotPublishPartialMaps() throws Exception {
        File directory = temp.newFolder();
        CityStreetStore store = new CityStreetStore(directory, CityStreetStoreTest::build, null);
        OfflinePlaceStore.Source source = source("staging");
        store.retain(Collections.singletonList(source));
        assertThrows(IOException.class, () -> store.ensure(source, (a, b) -> store.cancel()));
        assertNull(store.record());
        assertEquals(0, directory.listFiles().length);
        assertThrows(IOException.class, () -> store.ensure(source, (a, b) -> Files.write(source.file.toPath(), new byte[8])));
        assertNull(store.record());
        assertEquals(0, directory.listFiles().length);
    }

    private CityStreetStore ready(CityStreetStore.Renderer renderer) throws Exception {
        CityStreetStore store = new CityStreetStore(temp.newFolder(), CityStreetStoreTest::build, renderer);
        OfflinePlaceStore.Source first = source("first");
        store.retain(Collections.singletonList(first));
        store.ensure(first, null);
        return store;
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IOException("Timed out waiting for test renderer");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    private static final class Read extends FutureTask<byte[]> {
        final InputStream stream;
        final Thread thread;

        Read(CityStreetStore store, int x) throws Exception {
            this(store.open(path(store) + "tiles/14/" + x + "/4763.pbf"));
        }

        private Read(InputStream input) {
            super(() -> { try (input) { return input.readAllBytes(); } });
            stream = input;
            thread = new Thread(this, "street-test-reader");
            thread.setDaemon(true);
            thread.start();
        }

        // The renderer gates use timed waits. An untimed wait is the store's
        // semaphore or a duplicate waiting for the producer, never a test gate.
        void awaitBlocked() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (thread.getState() != Thread.State.WAITING) {
                if (isDone() || System.nanoTime() >= deadline) fail("Reader did not join the queue");
                Thread.yield();
            }
        }

        byte[] result() throws Exception { return get(5, TimeUnit.SECONDS); }

        void failed() {
            ExecutionException error = assertThrows(ExecutionException.class, this::result);
            assertTrue(error.getCause() instanceof IOException);
        }
    }

    @Test public void warmHitsBypassTwoBusyWorkersAndCancelledQueuedReadsAreSkipped() throws Exception {
        CountDownLatch busy = new CountDownLatch(2), release = new CountDownLatch(1);
        AtomicInteger draws = new AtomicInteger();
        CityStreetStore store = ready((file, z, x, y, overview) -> {
            draws.incrementAndGet();
            if (x != 9572) { busy.countDown(); await(release); }
            return new byte[]{(byte) x};
        });
        try {
            byte[] warm = new Read(store, 9572).result();
            Read a = new Read(store, 9573), b = new Read(store, 9574);
            await(busy);
            Read extra = new Read(store.open(path(store) + "overview/10/598/297.pbf"));
            extra.awaitBlocked();
            extra.stream.close();
            Read abandoned = new Read(store, 9575);
            abandoned.awaitBlocked();
            abandoned.stream.close();
            assertArrayEquals(warm, new Read(store, 9572).result());
            assertEquals(3, draws.get());
            release.countDown();
            a.result(); b.result(); abandoned.failed(); extra.failed();
            assertEquals(3, draws.get());
        } finally { release.countDown(); store.close(); }
    }

    @Test public void duplicateReadersShareWorkButCanCloseIndependently() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger draws = new AtomicInteger();
        CityStreetStore store = ready((file, z, x, y, overview) -> {
            if (x == 9572) { draws.incrementAndGet(); started.countDown(); await(release); }
            return new byte[]{7, 8, 9};
        });
        try {
            Read owner = new Read(store, 9572);
            await(started);
            Read cancelled = new Read(store, 9572), survivor = new Read(store, 9572);
            cancelled.awaitBlocked(); survivor.awaitBlocked();
            cancelled.stream.close();
            cancelled.failed();
            owner.stream.close();
            // Waiting duplicates must not occupy the other rendering slot.
            assertArrayEquals(new byte[]{7, 8, 9}, new Read(store, 9573).result());
            release.countDown();
            owner.failed();
            assertArrayEquals(new byte[]{7, 8, 9}, survivor.result());
            assertArrayEquals(new byte[]{7, 8, 9}, new Read(store, 9572).result());
            assertEquals(1, draws.get());
        } finally { release.countDown(); store.close(); }
    }

    @Test public void newSnapshotDoesNotJoinAnOldRenderOrLoseItsOwnWaiters() throws Exception {
        CountDownLatch oldStarted = new CountDownLatch(1), oldRelease = new CountDownLatch(1);
        CountDownLatch newStarted = new CountDownLatch(1), newRelease = new CountDownLatch(1);
        AtomicInteger draws = new AtomicInteger();
        CityStreetStore store = ready((file, z, x, y, overview) -> {
            int n = draws.incrementAndGet();
            if (n == 1) { oldStarted.countDown(); await(oldRelease); }
            else { newStarted.countDown(); await(newRelease); }
            return new byte[]{(byte) n};
        });
        try {
            Read old = new Read(store, 9572);
            await(oldStarted);
            Read retired = new Read(store, 9572);
            retired.awaitBlocked();
            OfflinePlaceStore.Source second = source("second");
            store.retain(Collections.singletonList(second));
            retired.failed();
            store.ensure(second, null);
            Read current = new Read(store, 9572);
            await(newStarted);
            oldRelease.countDown();
            old.failed();
            Read follower = new Read(store, 9572);
            follower.awaitBlocked();
            newRelease.countDown();
            assertArrayEquals(new byte[]{2}, current.result());
            assertArrayEquals(new byte[]{2}, follower.result());
            assertArrayEquals(new byte[]{2}, new Read(store, 9572).result());
            assertEquals(2, draws.get());
        } finally { oldRelease.countDown(); newRelease.countDown(); store.close(); }
    }

    @Test public void sharedFailureIsNotCachedAndCanBeRetried() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger draws = new AtomicInteger();
        CityStreetStore store = ready((file, z, x, y, overview) -> {
            if (draws.incrementAndGet() == 1) {
                started.countDown(); await(release);
                throw new IOException("Tile unavailable");
            }
            return new byte[]{42};
        });
        try {
            Read a = new Read(store, 9572);
            await(started);
            Read b = new Read(store, 9572);
            b.awaitBlocked();
            release.countDown();
            a.failed(); b.failed();
            assertArrayEquals(new byte[]{42}, new Read(store, 9572).result());
            assertEquals(2, draws.get());
        } finally { release.countDown(); store.close(); }
    }
}
