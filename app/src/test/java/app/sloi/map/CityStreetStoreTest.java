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
        CityStreetStore store = new CityStreetStore(temp.newFolder(), CityStreetStoreTest::build, (file, z, x, y) -> {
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

    @Test public void changingRevisionInvalidatesStreamsAndDeletionRetiresTheIndex() throws Exception {
        File directory = temp.newFolder();
        CityStreetStore store = new CityStreetStore(directory, CityStreetStoreTest::build, (f, z, x, y) -> new byte[]{2});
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
}
