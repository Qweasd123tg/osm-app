package app.sloi.map;

import org.json.JSONObject;
import org.json.JSONException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Polygon;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.*;

public final class VectorTileBuildingsTest {
    private static final int ZOOM = 14;
    private static final int EXTENT = 4096;
    private static final OfflineBasemapStore.Tile LONDON = new OfflineBasemapStore.Tile(ZOOM, 8186, 5448);
    private static final String PACKAGE_ID = "p-00000000000000000000000000000001";

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void readsPartsCourtyardsAndHeightFromV2Geometry() throws Exception {
        byte[] western = feature(new long[]{0, 0, 1, 1}, rectangle(500, 500, 1100, 1100),
            new int[][]{{600, 600}, {600, 900}, {900, 900}, {900, 600}}, rectangle(1300, 2000, 1700, 2400));
        byte[] buildingOutline = feature(new long[]{0, 0, 2, 2}, rectangle(2000, 1500, 2800, 2300));
        List<VectorTileBuildings.Building> buildings = decode(tile(western, buildingOutline), LONDON);
        assertEquals(2, buildings.size());
        VectorTileBuildings.Building building = buildings.get(0);
        assertEquals(85.5, building.height, 0);
        assertEquals(7, building.minHeight, 0);
        assertTrue(building.geometry.isValid());
        assertEquals(2, building.geometry.getNumGeometries());
        Polygon polygon = (Polygon) building.geometry.getGeometryN(0);
        assertEquals(1, polygon.getNumInteriorRing());
        assertEquals(lon(LONDON, 500), polygon.getEnvelopeInternal().getMinX(), 1e-10);
        assertEquals(lat(LONDON, 1100), polygon.getEnvelopeInternal().getMinY(), 1e-10);
        assertEquals(0, buildings.get(1).height, 0);
        assertEquals(0, buildings.get(1).minHeight, 0);
        assertFalse(buildings.get(1).geometry.isEmpty());
    }

    @Test public void clipsBufferCopiesAtASeamBeforeReprojecting() throws Exception {
        OfflineBasemapStore.Tile east = new OfflineBasemapStore.Tile(ZOOM, LONDON.x + 1, LONDON.y);
        List<VectorTileBuildings.Building> first = decode(tile(feature(new long[]{0, 0},
            rectangle(3970, 1800, 4210, 2200))), LONDON);
        List<VectorTileBuildings.Building> second = decode(tile(feature(new long[]{0, 0},
            rectangle(3970 - EXTENT, 1800, 4210 - EXTENT, 2200))), east);
        Geometry left = first.get(0).geometry;
        Geometry right = second.get(0).geometry;
        assertEquals(lon(east, 0), left.getEnvelopeInternal().getMaxX(), 0);
        assertEquals(lon(east, 0), right.getEnvelopeInternal().getMinX(), 0);
        assertEquals(0, left.intersection(right).getArea(), 0);
        assertEquals("Polygon", left.union(right).getGeometryType());
        assertEquals(left.getArea() + right.getArea(), left.union(right).getArea(), 1e-13);
    }

    @Test public void acceptsManySmallPolygonsGroupedByStyleInOneTileFeature() throws Exception {
        final int rows = 33, columns = 30;
        int[][][] rings = new int[rows * columns][][];
        for (int y = 0; y < rows; y++) for (int x = 0; x < columns; x++) {
            rings[y * columns + x] = rectangle(10 + x * 90, 10 + y * 90, 40 + x * 90, 40 + y * 90);
        }
        byte[] mvt = tile(feature(new long[]{0, 0}, rings));
        List<VectorTileBuildings.Building> full = decode(mvt, LONDON);
        assertEquals(rows * columns, full.get(0).geometry.getNumGeometries());
        OnDeviceSceneEngine.Bbox corner = new OnDeviceSceneEngine.Bbox(
            lat(LONDON, 59), lon(LONDON, 0), lat(LONDON, 0), lon(LONDON, 59));
        List<VectorTileBuildings.Building> small = VectorTileBuildings.decode(mvt, LONDON, corner, 5000);
        assertEquals("Only the local ring is needed by the shadow engine",
            "Polygon", small.get(0).geometry.getGeometryType());
    }

    @Test public void rejectsCorruptTilesAndBoundsDenseFeatures() throws Exception {
        assertBadTile(new byte[]{26, 20, 10, 8}, "Повреждён тайл");
        assertBadTile(tile(message(integer(3, 3), bytes(2, packed(0)))), "Повреждён тайл");
        byte[] incompleteGeometry = bytes(4, packed(9, 0, 0, 26, 0, 0, 15));
        assertBadTile(tile(message(integer(3, 3), incompleteGeometry)), "Повреждён тайл");
        byte[] oversizedGeometry = bytes(4, packed(9, 0, 0, (90_000L << 3) | 2));
        assertBadTile(tile(message(integer(3, 3), oversizedGeometry)), "Приблизьте карту");
        try {
            VectorTileBuildings.decode(tile(feature(new long[]{0, 0}, rectangle(30, 30, 300, 500))),
                LONDON, tileBounds(LONDON), 0);
            fail("A dense result must fail as a whole");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().startsWith("Приблизьте карту"));
        }
    }

    @Test public void checksCancellationBeforeDecoding() throws Exception {
        Thread.currentThread().interrupt();
        try {
            decode(tile(), LONDON);
            fail("Cancelled decoding must not continue");
        } catch (OnDeviceSceneEngine.CancelledException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void usesFullTilesAndLimitsOnlyTheShadowMargin() throws Exception {
        OfflineBasemapStore.Bounds picked = bounds(1700, 1700, 2300, 2300);
        File root = installedMap(picked, new byte[0]);
        try (PackResources p = resources(root)) {
            // This view straddles the selection, but is fully inside the same downloaded tile.
            OfflineBasemapStore.Bounds larger = bounds(900, 900, 2800, 2800);
            OfflineBasemapStore.BuildingTiles covered = p.store.buildingTiles(larger, bounds(550, 550, 3150, 3150));
            assertNotNull(covered);
            assertFalse(covered.limitedCoverage);
            assertEquals(PACKAGE_ID, covered.id);
            assertEquals(1, covered.tiles.size());
            assertEquals(LONDON.path(), covered.tiles.get(0).path());
            OfflineBasemapStore.Bounds nearEdge = bounds(0, 1000, 500, 2000);
            OfflineBasemapStore.BuildingTiles limited = p.store.buildingTiles(nearEdge, bounds(-200, 800, 700, 2300));
            assertNotNull(limited);
            assertTrue(limited.limitedCoverage);
            assertEquals(1, limited.tiles.size());
            assertNull(p.store.buildingTiles(bounds(-1, 1000, 500, 2000), bounds(-200, 800, 700, 2300)));
        }
    }

    @Test public void calculatesVisibleShadowsFromAnInstalledMapOutsidePetersburg() throws Exception {
        File root = installedMap(bounds(1700, 1700, 2300, 2300),
            tile(feature(new long[]{0, 0, 1, 1}, rectangle(50, 2010, 80, 2040))));
        try (PackResources pack = resources(root)) {
            OfflineBasemapStore.Bounds bounds = bounds(20, 1850, 440, 2250);
            OnDeviceSceneEngine.SceneRequest request = request(bounds, 780, true);
            OnDeviceSceneEngine.SceneBuildResult result = pack.engine.buildScene(request, null);
            JSONObject bundle = pack.bundle(result);
            assertEquals("basemap:" + PACKAGE_ID, bundle.getString("source"));
            assertTrue(bundle.getBoolean("limitedCoverage"));
            assertEquals(1, result.buildingCount);
            assertTrue(bundle.getBoolean("cacheHit"));
            assertEquals(0, bundle.getJSONObject("buildings").getJSONArray("features").length());
            JSONObject frame = initialFrame(bundle);
            assertTrue(frame.getBoolean("computed"));
            assertTrue("A tower must cast a visible shadow", frame.getInt("polygon_count") > 0);
            assertFalse(frame.isNull("geometry"));

            pack.engine.acceptScene(result.sceneId);
            OnDeviceSceneEngine.FrameBuildResult later = pack.engine.buildFrame(result.sceneId, 25, null);
            JSONObject lazyFrame = read(new File(pack.generated, later.file));
            assertTrue(lazyFrame.getBoolean("computed"));
            assertFalse(lazyFrame.isNull("geometry"));
        }
    }

    @Test public void currentTimeAtNightSkipsTileReadsAndCannotPreviewDaylight() throws Exception {
        File root = installedMap(bounds(1700, 1700, 2300, 2300), new byte[0]);
        try (PackResources pack = resources(root)) {
            Files.delete(new File(new File(root, PACKAGE_ID), LONDON.path()).toPath());
            OfflineBasemapStore.Bounds bounds = bounds(1900, 1900, 2200, 2200);
            OnDeviceSceneEngine.SceneBuildResult result = pack.engine.buildScene(request(bounds, 90, true), null);
            JSONObject bundle = pack.bundle(result);
            assertEquals("night", bundle.getString("source"));
            assertEquals(0, result.buildingCount);
            assertTrue(initialFrame(bundle).getBoolean("computed"));
            assertTrue(initialFrame(bundle).isNull("geometry"));
            pack.engine.acceptScene(result.sceneId);
            try {
                pack.engine.buildFrame(result.sceneId, 24, null);
                fail("A daylight preview needs footprints");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("дневного кадра"));
            }
            // Explicit previews still try to read the data at night.
            try {
                pack.engine.buildScene(request(bounds, 90, false), null);
                fail("An incomplete package cannot claim to have calculated the scene");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("не хватает тайлов"));
            }
        }
    }

    private static JSONObject initialFrame(JSONObject bundle) throws JSONException {
        JSONObject shadows = bundle.getJSONObject("layers").getJSONObject("shadows");
        return shadows.getJSONArray("frames").getJSONObject(shadows.getInt("initialFrameIndex"));
    }

    private static OnDeviceSceneEngine.SceneRequest request(OfflineBasemapStore.Bounds bounds, int minutes, boolean live)
            throws JSONException {
        return OnDeviceSceneEngine.SceneRequest.fromJson(new JSONObject().put("requestId", "test")
            .put("localDate", "2026-06-21").put("timezoneOffsetMinutes", 60)
            .put("selectedMinutes", minutes).put("currentTimeOnly", live).put("displayBounds", bounds.json())
            .toString());
    }

    private File installedMap(OfflineBasemapStore.Bounds picked, byte[] desiredTile) throws Exception {
        File root = temp.newFolder();
        File directory = new File(root, PACKAGE_ID);
        JSONObject manifest = new JSONObject().put("id", PACKAGE_ID).put("status", "installed")
            .put("bounds", picked.json()).put("bytes", desiredTile.length);
        List<OfflineBasemapStore.Tile> tiles = OfflineBasemapStore.tiles(picked);
        manifest.put("tileCount", tiles.size());
        write(new File(root, "active.json"), new JSONObject().put("id", PACKAGE_ID).toString().getBytes());
        write(new File(directory, "manifest.json"), manifest.toString().getBytes());
        write(new File(directory, "tilejson.json"), new byte[0]);
        for (OfflineBasemapStore.Tile tile : tiles) {
            write(new File(directory, tile.path()), tile.path().equals(LONDON.path()) ? desiredTile : new byte[0]);
        }
        return root;
    }

    private PackResources resources(File root) throws Exception {
        return new PackResources(root, temp.newFolder(), temp.newFolder(), temp.newFolder());
    }

    private static final class PackResources implements AutoCloseable {
        final OfflineBasemapStore store;
        final OnDeviceSceneEngine engine;
        final File generated;

        PackResources(File root, File cache, File generated, File viewport) {
            this.generated = generated;
            store = new OfflineBasemapStore(root, url -> { throw new AssertionError("Unexpected map request " + url); },
                OfflineBasemapStore.MAX_BYTES);
            engine = new OnDeviceSceneEngine(cache, generated, viewport, null, store,
                address -> { throw new AssertionError("Unexpected scene request " + address); });
        }
        JSONObject bundle(OnDeviceSceneEngine.SceneBuildResult result) throws IOException, JSONException {
            return read(new File(generated, result.file));
        }
        @Override public void close() { engine.close(); store.close(); }
    }

    private static void write(File file, byte[] data) throws IOException {
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), data);
    }

    private static JSONObject read(File file) throws IOException, JSONException {
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void assertBadTile(byte[] bytes, String message) throws Exception {
        try {
            decode(bytes, LONDON);
            fail("Invalid tile was accepted");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(message));
        }
    }

    private static List<VectorTileBuildings.Building> decode(byte[] bytes, OfflineBasemapStore.Tile tile) throws IOException {
        return VectorTileBuildings.decode(bytes, tile, tileBounds(tile), 5000);
    }

    private static OnDeviceSceneEngine.Bbox tileBounds(OfflineBasemapStore.Tile tile) {
        return new OnDeviceSceneEngine.Bbox(lat(tile, EXTENT), lon(tile, 0), lat(tile, 0), lon(tile, EXTENT));
    }

    private static OfflineBasemapStore.Bounds bounds(int left, int top, int right, int bottom) {
        return new OfflineBasemapStore.Bounds(lon(LONDON, left), lat(LONDON, bottom), lon(LONDON, right), lat(LONDON, top));
    }

    private static double lon(OfflineBasemapStore.Tile tile, int x) {
        return (tile.x + (double) x / EXTENT) / (1 << tile.z) * 360 - 180;
    }
    private static double lat(OfflineBasemapStore.Tile tile, int y) {
        double row = (tile.y + (double) y / EXTENT) / (1 << tile.z);
        return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * row))));
    }

    private static byte[] tile(byte[]... features) {
        ByteArrayOutputStream layer = new ByteArrayOutputStream();
        for (byte[] feature : features) writeBytes(layer, bytes(2, feature));
        // The header and tag dictionary may follow features in a protobuf.
        return message(bytes(3, message(bytes(1, "irrelevant".getBytes()))), bytes(3, message(
            layer.toByteArray(),
            integer(15, 2), integer(5, EXTENT), bytes(1, "building".getBytes()),
            bytes(3, "render_height".getBytes()), bytes(3, "render_min_height".getBytes()),
            bytes(3, "hide_3d".getBytes()),
            bytes(4, fixed64(3, Double.doubleToLongBits(85.5))), bytes(4, integer(6, zigzag(7))),
            bytes(4, integer(7, 1)))));
    }

    private static byte[] feature(long[] tags, int[][]... rings) {
        ByteArrayOutputStream commands = new ByteArrayOutputStream();
        int x = 0, y = 0;
        for (int[][] ring : rings) {
            int index = 0;
            for (int[] point : ring) {
                if (index == 0) writeVarint(commands, 9);
                if (index == 1) writeVarint(commands, ((ring.length - 1) << 3) | 2);
                writeVarint(commands, zigzag(point[0] - x));
                writeVarint(commands, zigzag(point[1] - y));
                x = point[0];
                y = point[1];
                index++;
            }
            writeVarint(commands, 15);
        }
        return message(bytes(2, packed(tags)), integer(3, 3), bytes(4, commands.toByteArray()));
    }

    private static int[][] rectangle(int left, int top, int right, int bottom) {
        return new int[][]{{left, top}, {right, top}, {right, bottom}, {left, bottom}};
    }

    private static byte[] bytes(long field, byte[] value) {
        return message(packed(field << 3 | 2, value.length), value);
    }

    private static byte[] integer(long field, long value) { return packed(field << 3, value); }

    private static byte[] fixed64(long field, long value) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        writeVarint(output, field << 3 | 1);
        for (int i = 0; i < 8; i++) output.write((int) (value >>> (i * 8)) & 255);
        return output.toByteArray();
    }

    private static byte[] packed(long... values) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (long value : values) writeVarint(output, value);
        return output.toByteArray();
    }

    private static byte[] message(byte[]... fields) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (byte[] field : fields) writeBytes(output, field);
        return output.toByteArray();
    }

    private static void writeBytes(ByteArrayOutputStream output, byte[] data) { output.write(data, 0, data.length); }

    private static void writeVarint(ByteArrayOutputStream output, long value) {
        while ((value & ~127L) != 0) {
            output.write(((int) value & 127) | 128);
            value >>>= 7;
        }
        output.write((int) value);
    }

    private static long zigzag(long value) { return (value << 1) ^ (value >> 63); }
}
