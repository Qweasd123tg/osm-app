package app.sloi.map;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.MultiPolygon;
import org.maplibre.geojson.Point;
import org.maplibre.geojson.Polygon;

import static org.junit.Assert.*;

public class NativeWindBuildingsTest {
    private static final NativeOutdoorWindSolver.Grid GRID = NativeOutdoorWindSolver.grid(
        30, 59.94, 300, 300, 100);

    private static Point point(NativeOutdoorWindSolver.Grid grid, double x, double y) {
        double lon = grid.lon() + (x - grid.width() / 2.0) * grid.dx();
        lon -= 360 * Math.floor((lon + 180) / 360);
        return Point.fromLngLat(lon, grid.lat() - (y - grid.height() / 2.0) * grid.dy());
    }

    private static List<Point> rectangle(NativeOutdoorWindSolver.Grid grid,
            double x, double y, double width, double height) {
        return List.of(point(grid,x,y),point(grid,x+width,y),point(grid,x+width,y+height),
            point(grid,x,y+height),point(grid,x,y));
    }

    private static NativeOutdoorWindSolver.Grid movedGrid(NativeOutdoorWindSolver.Grid grid, double cells) {
        double lon = grid.lon() + grid.dx() * cells;
        lon -= 360 * Math.floor((lon + 180) / 360);
        return new NativeOutdoorWindSolver.Grid(lon, grid.lat(), grid.cell(), grid.dx(), grid.dy(),
            grid.width(), grid.height());
    }

    private static Feature polygon(List<Point> exterior) {
        return Feature.fromGeometry(Polygon.fromLngLats(List.of(exterior)));
    }

    private static CityPackStore.PackedFeature city(long id, List<Point> exterior, Map<String,String> tags) {
        Coordinate[] coordinates = exterior.stream().map(p -> new Coordinate(p.longitude(), p.latitude()))
            .toArray(Coordinate[]::new);
        return new CityPackStore.PackedFeature(id, new GeometryFactory().createPolygon(coordinates), tags,
            "", "test");
    }

    @Test public void hiddenOutlineDoesNotFillCourtyardOrElevatedPart() throws Exception {
        List<Point> shell = rectangle(GRID, 25, 30, 40, 40);
        List<Point> hole = rectangle(GRID, 40, 45, 10, 10);
        Feature visible = Feature.fromGeometry(Polygon.fromLngLats(List.of(shell, hole)));
        visible.addNumberProperty("render_height", 22);
        Feature raised = polygon(rectangle(GRID, 72, 30, 10, 10));
        raised.addNumberProperty("render_height", 15);
        raised.addNumberProperty("render_min_height", 4);
        Feature hidden = polygon(shell);
        hidden.addNumberProperty("hide_3d", 1);

        var footprints = NativeWindBuildings.collect(GRID, List.of(hidden, raised, visible), null);
        assertEquals(2, footprints.size());
        var ground = NativeOutdoorWindSolver.raster(GRID, footprints);
        byte[] mask = ground.solid();
        assertEquals(0, mask[50 * GRID.width() + 45]);
        assertTrue((mask[37 * GRID.width() + 30] & 1) != 0);
        assertEquals(0, mask[35 * GRID.width() + 77] & 1);
        assertTrue(mask[35 * GRID.width() + 77] != 0);
    }

    @Test public void duplicateFragmentsAreCanonicalizedAndOrderingIsStable() throws Exception {
        List<Point> exterior = rectangle(GRID, 37, 41, 16, 9);
        Feature first = polygon(exterior);
        Feature extra = polygon(rectangle(GRID, 61, 21, 6, 8));
        List<Point> reversed = new ArrayList<>(exterior);
        java.util.Collections.reverse(reversed);
        Feature duplicate = polygon(reversed);
        Feature multipart = Feature.fromGeometry(MultiPolygon.fromLngLats(List.of(
            List.of(exterior), List.of(rectangle(GRID, 5, 12, 6, 8)))));
        var a = NativeWindBuildings.collect(GRID, List.of(first, extra, duplicate, multipart), null);
        var b = NativeWindBuildings.collect(GRID, List.of(multipart, duplicate, extra, first), null);
        assertEquals(3, a.size());
        assertEquals(a, b);
        // Different vertical parts with the same footprint remain separate volumes.
        Feature upper = polygon(exterior);
        upper.addNumberProperty("render_height", 22);
        upper.addNumberProperty("render_min_height", 10);
        assertEquals(2, NativeWindBuildings.collect(GRID, List.of(first, upper), null).size());
    }

    @Test public void canonicalSelectionsDistinguishLossFromAdditionalTilesAndDuplicates() throws Exception {
        Feature a = polygon(rectangle(GRID, 34, 20, 9, 12));
        Feature b = polygon(rectangle(GRID, 62, 45, 8, 10));
        Feature c = polygon(rectangle(GRID, 15, 60, 9, 10));
        Feature d = polygon(rectangle(GRID, 45, 70, 9, 9));
        var empty = NativeWindBuildings.collectSelection(GRID, List.of(), null, false);
        var partial = NativeWindBuildings.collectSelection(GRID, List.of(a), null, false);
        var full = NativeWindBuildings.collectSelection(GRID, List.of(a, b), null, false);
        var restored = NativeWindBuildings.collectSelection(GRID, List.of(b, a, b), null, false);
        var replaced = NativeWindBuildings.collectSelection(GRID, List.of(a, c), null, false);
        var expanded = NativeWindBuildings.collectSelection(GRID, List.of(a, c, d), null, false);
        Feature taller = polygon(rectangle(GRID, 34, 20, 9, 12));
        taller.addNumberProperty("render_height", 24);
        var heightChanged = NativeWindBuildings.collectSelection(GRID, List.of(taller, b), null, false);
        assertEquals(NativeWindBuildings.Origin.NONE, empty.origin());
        assertEquals(NativeWindBuildings.Origin.VECTOR, full.origin());
        assertFalse(partial.losesBuildingsFrom(empty));
        assertFalse(full.losesBuildingsFrom(partial));
        assertEquals(full, restored);
        assertTrue(restored.sameGeometry(full));
        assertFalse(restored.losesBuildingsFrom(full));
        assertTrue(empty.losesBuildingsFrom(full));
        assertTrue(partial.losesBuildingsFrom(full));
        assertTrue(replaced.losesBuildingsFrom(full));
        assertTrue(expanded.losesBuildingsFrom(full));
        assertTrue(heightChanged.losesBuildingsFrom(full));
    }

    @Test public void shiftedGridChecksOccupancyInsideTheSharedWindow() throws Exception {
        var moved = movedGrid(GRID, 35);
        Feature leaving = polygon(rectangle(GRID, 5, 10, 10, 10));
        Feature keep = polygon(rectangle(GRID, 50, 20, 20, 15));
        // The left and right polygons are cut differently by the old and new
        // padded boundaries. Only their occupied parts inside the common
        // rectangle may cause a confirmation delay.
        Feature left = polygon(rectangle(GRID, 25, 50, 20, 15));
        Point corner = point(GRID, 92, 52);
        Feature right = polygon(List.of(corner, point(GRID, 117, 60), point(GRID, 97, 72), corner));
        var old = NativeWindBuildings.collectSelection(GRID, List.of(leaving, keep, left, right), null, false);
        var complete = NativeWindBuildings.collectSelection(moved, List.of(keep, left, right), null, false);
        assertTrue(complete.losesBuildingsFrom(old)); // Raw sets differ because the windows differ.
        assertFalse(NativeWindBuildings.losesBuildingsInOverlap(complete, moved, old, GRID));
        var keepAndRight = NativeWindBuildings.collectSelection(moved, List.of(keep, right), null, false);
        assertTrue(NativeWindBuildings.losesBuildingsInOverlap(keepAndRight, moved, old, GRID));
        var keepAndLeft = NativeWindBuildings.collectSelection(moved, List.of(keep, left), null, false);
        assertTrue(NativeWindBuildings.losesBuildingsInOverlap(keepAndLeft, moved, old, GRID));
        var far = movedGrid(GRID, 150);
        var other = NativeWindBuildings.collectSelection(far, List.of(polygon(rectangle(far, 40, 35, 8, 8))),
            null, false);
        assertFalse(NativeWindBuildings.losesBuildingsInOverlap(other, far, old, GRID));
    }

    @Test public void shiftedGridRecognizesSplitTileFragmentsAcrossTheDateLine() throws Exception {
        var grid = NativeOutdoorWindSolver.grid(179.9998, 0, 300, 300, 100);
        var moved = movedGrid(grid, 20);
        assertTrue(moved.lon() < -179);
        Feature entire = polygon(rectangle(grid, 45, 50, 72, 10));
        var old = NativeWindBuildings.collectSelection(grid, List.of(entire), null, false);
        Feature first = polygon(rectangle(grid, 45, 50, 20, 10));
        Feature second = polygon(rectangle(grid, 65, 50, 52, 10));
        var both = NativeWindBuildings.collectSelection(moved, List.of(first, second), null, false);
        assertFalse(NativeWindBuildings.losesBuildingsInOverlap(both, moved, old, grid));
        var incomplete = NativeWindBuildings.collectSelection(moved, List.of(first), null, false);
        assertTrue(NativeWindBuildings.losesBuildingsInOverlap(incomplete, moved, old, grid));
        second.addNumberProperty("render_min_height", 5);
        var raised = NativeWindBuildings.collectSelection(moved, List.of(first, second), null, false);
        assertTrue(NativeWindBuildings.losesBuildingsInOverlap(raised, moved, old, grid));
    }

    @Test public void outOfViewFeaturesDoNotConsumeTheLocalBudget() throws Exception {
        Feature away = polygon(rectangle(GRID, 200, 200, 3, 4));
        List<Feature> features = new ArrayList<>();
        for (int i = 0; i < 6_001; i++) features.add(away);
        features.add(polygon(rectangle(GRID, 40, 40, 20, 20)));
        // A polygon crossing the domain edge is clipped, including any appended tile buffer.
        features.add(polygon(rectangle(GRID, -20, 80, 40, 15)));

        var footprints = NativeWindBuildings.collect(GRID, features, null);
        assertEquals(2, footprints.size());
        for (var footprint : footprints) for (var ring : footprint.rings()) for (Point p : ring) {
            assertTrue(GRID.x(p.longitude()) >= -2.01);
            assertTrue(GRID.x(p.longitude()) <= GRID.width() + 2.01);
            assertTrue(GRID.y(p.latitude()) >= -2.01);
            assertTrue(GRID.y(p.latitude()) <= GRID.height() + 2.01);
        }
    }

    @Test public void denseInputChoosesTheSameLocalBuildingsRegardlessOfTileOrder() throws Exception {
        List<Feature> features = new ArrayList<>();
        for (int i = 0; i < 6_100; i++) {
            double x = i % 90 + 5;
            double y = i / 90 + 10;
            features.add(polygon(rectangle(GRID, x, y, .7, .7)));
        }
        var first = NativeWindBuildings.collect(GRID, features, null);
        assertEquals(6_000, first.size());
        java.util.Collections.reverse(features);
        assertEquals(first, NativeWindBuildings.collect(GRID, features, null));
    }

    @Test public void geometryAcrossDateLineStaysInItsLocalDomain() throws Exception {
        var grid = NativeOutdoorWindSolver.grid(179.9999, 59.94, 300, 300, 100);
        List<Point> shell = rectangle(grid, 30, 30, 40, 40);
        assertTrue(shell.get(0).longitude() > 179);
        assertTrue(shell.get(1).longitude() < -179);
        var footprints = NativeWindBuildings.collect(grid, List.of(polygon(shell)), null);
        assertEquals(1, footprints.size());
        var scene = NativeOutdoorWindSolver.raster(grid, footprints);
        assertEquals(40 * 40, scene.blocks());
    }

    @Test public void cityPartsReplaceEnvelopeOnlyWherePartBelongsToIt() throws Exception {
        CityPackStore.PackedFeature building = city(1, rectangle(GRID,20,20,40,40),
            Map.of("building","yes","height","12"));
        CityPackStore.PackedFeature passage = city(2, rectangle(GRID,40,20,5,40),
            Map.of("building:part","yes","height","12","min_height","5"));
        CityPackStore.PackedFeature neighbour = city(3, rectangle(GRID,57,30,20,15),
            Map.of("building:part","yes","height","12","min_height","5"));
        var footprints = NativeWindBuildings.fromCity(GRID, Arrays.asList(building, passage, neighbour));
        var scene = NativeOutdoorWindSolver.raster(GRID, footprints);
        byte[] mask = scene.solid();
        assertTrue((mask[35 * GRID.width() + 30] & 1) != 0);
        assertEquals(0, mask[35 * GRID.width() + 42] & 1);
        assertTrue(mask[35 * GRID.width() + 42] != 0);
        assertTrue((mask[35 * GRID.width() + 58] & 1) != 0);
        assertEquals(0, mask[35 * GRID.width() + 65] & 1);
    }

    @Test public void cancellationDoesNotProducePartialField() throws Exception {
        Thread.currentThread().interrupt();
        try {
            NativeWindBuildings.collect(GRID, List.of(), null);
            fail("Expected cancellation");
        } catch (InterruptedException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
    private static final OfflineBasemapStore.Tile TEST_TILE = new OfflineBasemapStore.Tile(14, 8186, 5448);
    private static final int TILE_EXTENT = 4096;
    private static final String PACKAGE_ID = "p-00000000000000000000000000000002";
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void completeLocalMapWinsEvenWhenOnlyOneVectorBuildingIsLoaded() throws Exception {
        var grid = tileGrid(false);
        byte[] tile = tile(feature(new long[]{0,0},1980,1980,2030,2050),
            feature(new long[]{0,0},2080,2100,2130,2140),
            feature(new long[]{0,0,1,1},1850,1850,1890,1890));
        OfflineBasemapStore store = installedMap(tile);
        try {
            Feature visible = polygon(rectangle(grid,40,40,10,10));
            visible.addNumberProperty("render_height", 11);
            var selected = NativeWindBuildings.basemapSelection(grid, List.of(visible), store);
            assertEquals(NativeWindBuildings.Origin.LOCAL, selected.origin());
            assertTrue(selected.completeLocal());
            var local = selected.buildings();
            assertEquals(2, local.size());
            assertTrue(local.stream().allMatch(building -> building.top() == 26));
            // Tile update callbacks may repeatedly request the same model. While
            // its geometry is active, the already-decoded immutable list is reused.
            assertSame(local, NativeWindBuildings.fromBasemap(grid, List.of(), store));
            store.deleteArea(PACKAGE_ID);
            var replacement = NativeWindBuildings.basemapSelection(grid, List.of(visible), store);
            assertEquals(NativeWindBuildings.Origin.VECTOR, replacement.origin());
            assertFalse(replacement.completeLocal());
            var afterDelete = replacement.buildings();
            assertEquals(1, afterDelete.size());
            assertEquals(11, afterDelete.get(0).top(), 0);
            assertTrue(replacement.losesBuildingsFrom(selected));
        } finally {
            store.close();
        }
    }

    @Test public void emptyOrInvalidFullLocalGeometryDoesNotReplaceVisibleBuildings() throws Exception {
        var grid = tileGrid(false);
        Feature visible = polygon(rectangle(grid,42,42,9,9));
        visible.addNumberProperty("render_height", 11);
        byte[][] unusable = {
            tile(feature(new long[]{0,0,1,1},1980,1980,2030,2050),
                feature(new long[]{},2080,2100,2130,2140)),
            new byte[]{26, 20, 1},
            new byte[0]
        };
        for (byte[] bytes : unusable) {
            OfflineBasemapStore store = installedMap(bytes);
            try {
                var result = NativeWindBuildings.fromBasemap(grid, List.of(visible), store);
                assertEquals(1, result.size());
                assertEquals(11, result.get(0).top(), 0);
            } finally {
                store.close();
            }
        }
    }

    @Test public void partialLocalMapOnlySuppliesGeometryWhenVisibleBuildingsAreUnavailable() throws Exception {
        var grid = tileGrid(true);
        OfflineBasemapStore store = installedMap(tile(feature(new long[]{0,0},3900,2000,3950,2050)));
        try {
            OfflineBasemapStore.Bounds display = new OfflineBasemapStore.Bounds(
                grid.lon()-grid.width()*.5*grid.dx(),grid.lat()-grid.height()*.5*grid.dy(),
                grid.lon()+grid.width()*.5*grid.dx(),grid.lat()+grid.height()*.5*grid.dy());
            OfflineBasemapStore.Bounds query = new OfflineBasemapStore.Bounds(
                display.west-2*grid.dx(),display.south-2*grid.dy(),display.east+2*grid.dx(),display.north+2*grid.dy());
            assertTrue(store.buildingTiles(display, query).limitedCoverage);
            Feature visible = polygon(rectangle(grid,40,40,10,10));
            visible.addNumberProperty("render_height", 11);
            var selection = NativeWindBuildings.basemapSelection(grid, List.of(visible), store);
            assertEquals(NativeWindBuildings.Origin.VECTOR, selection.origin());
            var result = selection.buildings();
            assertEquals(1, result.size());
            assertEquals(11, result.get(0).top(), 0);
            var offline = NativeWindBuildings.basemapSelection(grid, List.of(), store);
            assertEquals(NativeWindBuildings.Origin.PARTIAL_LOCAL, offline.origin());
            assertFalse(offline.completeLocal());
            var fallback = offline.buildings();
            assertEquals(1, fallback.size());
            assertEquals(26, fallback.get(0).top(), 0);
        } finally {
            store.close();
        }
    }

    private static NativeOutdoorWindSolver.Grid tileGrid(boolean nearEastEdge) {
        double latitude = tileLat(TILE_EXTENT/2);
        double longitude = tileLon(nearEastEdge ? TILE_EXTENT : TILE_EXTENT/2);
        var grid = NativeOutdoorWindSolver.grid(longitude,latitude,300,300,100);
        if (nearEastEdge) longitude -= (grid.width()*.5+1)*grid.dx();
        return NativeOutdoorWindSolver.grid(longitude,latitude,300,300,100);
    }

    private OfflineBasemapStore installedMap(byte[] desiredTile) throws Exception {
        File root = temp.newFolder();
        File directory = new File(root, PACKAGE_ID);
        OfflineBasemapStore.Bounds selected = new OfflineBasemapStore.Bounds(
            tileLon(1),tileLat(TILE_EXTENT-1),tileLon(TILE_EXTENT-1),tileLat(1));
        List<OfflineBasemapStore.Tile> tiles = OfflineBasemapStore.tiles(selected);
        JSONObject manifest = new JSONObject().put("id",PACKAGE_ID).put("status","installed")
            .put("bounds",selected.json()).put("bytes",desiredTile.length).put("tileCount",tiles.size());
        write(new File(root,"active.json"),new JSONObject().put("id",PACKAGE_ID).toString()
            .getBytes(StandardCharsets.UTF_8));
        write(new File(directory,"manifest.json"),manifest.toString().getBytes(StandardCharsets.UTF_8));
        write(new File(directory,"tilejson.json"),new byte[0]);
        for (OfflineBasemapStore.Tile tile : tiles) {
            write(new File(directory,tile.path()),tile.path().equals(TEST_TILE.path()) ? desiredTile : new byte[0]);
        }
        return new OfflineBasemapStore(root,url -> { throw new AssertionError("Unexpected network request"); },
            OfflineBasemapStore.MAX_BYTES);
    }

    private static void write(File file, byte[] data) throws IOException {
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(),data);
    }

    private static double tileLon(double x) {
        return (TEST_TILE.x+x/TILE_EXTENT)/(1<<TEST_TILE.z)*360-180;
    }

    private static double tileLat(double y) {
        double row = (TEST_TILE.y+y/TILE_EXTENT)/(1<<TEST_TILE.z);
        return Math.toDegrees(Math.atan(Math.sinh(Math.PI*(1-2*row))));
    }

    private static byte[] tile(byte[]... features) {
        ByteArrayOutputStream layer = new ByteArrayOutputStream();
        for (byte[] feature : features) layer.writeBytes(bytes(2,feature));
        layer.writeBytes(message(integer(15,2),integer(5,TILE_EXTENT),
            bytes(1,"building".getBytes(StandardCharsets.UTF_8)),
            bytes(3,"render_height".getBytes(StandardCharsets.UTF_8)),
            bytes(3,"hide_3d".getBytes(StandardCharsets.UTF_8)),
            bytes(4,integer(4,26)),bytes(4,integer(7,1))));
        return bytes(3,layer.toByteArray());
    }

    private static byte[] feature(long[] tags, int left, int top, int right, int bottom) {
        byte[] commands = packed(9,zigzag(left),zigzag(top),26,zigzag(right-left),0,
            0,zigzag(bottom-top),zigzag(left-right),0,15);
        return message(bytes(2,packed(tags)),integer(3,3),bytes(4,commands));
    }

    private static byte[] integer(long field, long value) { return packed(field<<3,value); }
    private static byte[] bytes(long field, byte[] data) { return message(packed(field<<3|2,data.length),data); }
    private static long zigzag(long value) { return (value<<1)^(value>>63); }
    private static byte[] message(byte[]... fields) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (byte[] field : fields) output.writeBytes(field);
        return output.toByteArray();
    }
    private static byte[] packed(long... values) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (long value : values) {
            while ((value&~127L)!=0) {
                output.write(((int)value&127)|128);
                value>>>=7;
            }
            output.write((int)value);
        }
        return output.toByteArray();
    }
}
