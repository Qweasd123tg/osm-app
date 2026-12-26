package app.sloi.map;

import org.junit.Test;
import org.locationtech.jts.io.ByteOrderValues;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public final class CityTileEncoderTest {
    private static final GeometryFactory GF = new GeometryFactory();
    private static final int X = 9572, Y = 4763;

    @Test public void encodesRoadClassesAndLabelsForBothThemesAndOverzoom() {
        CityTileEncoder encoder = new CityTileEncoder(14, X, Y);
        LineString road = line(25, 30, 4010, 4050);
        encoder.addRoad(1L << 34, "residential", "  Литейная улица  ", road);
        encoder.addRoad(2, "primary_link", " ", road);
        encoder.addRoad(3, "cycleway", "Аллея", road);
        encoder.addRoad(4, "motorway", "ЗСД", road);
        encoder.addRoad(5, "construction", "Стройка", road);
        encoder.addWaterway(6, "canal", "Канал Грибоедова", road);
        byte[] bytes = encoder.finish();
        assertArrayEquals(bytes, encoder.finish());
        Map<String, List<Feature>> tile = decode(bytes);
        List<Feature> roads = tile.get("transportation"), names = tile.get("transportation_name");
        assertEquals(4, roads.size());
        assertEquals(3, names.size());
        assertEquals(1L << 34, roads.get(0).id);
        assertEquals("minor", roads.get(0).tags.get("class"));
        assertEquals("primary", roads.get(1).tags.get("class"));
        assertEquals("path", names.get(1).tags.get("class"));
        assertEquals("Литейная улица", names.get(0).tags.get("name"));
        assertEquals("ЗСД", names.get(2).tags.get("local_name"));
        assertEquals(roads.get(0).paths, names.get(0).paths);
        Feature canal = tile.get("waterway").get(0);
        assertEquals(2, canal.type);
        assertEquals("Канал Грибоедова", canal.tags.get("name"));
    }

    @Test public void overviewIncludesTertiaryAndMatchesRegularLineClippingWithoutLabels() {
        int x = X >> 4, y = Y >> 4;
        CityTileEncoder regular = new CityTileEncoder(10, x, y);
        CityTileEncoder preview = new CityTileEncoder(10, x, y);
        LineString crossing = line(-40000, 200, 0, 400, 35000, 3000, 0, 2600);
        byte[] little = new WKBWriter(2, ByteOrderValues.LITTLE_ENDIAN).write(crossing);
        byte[] big = new WKBWriter(2, ByteOrderValues.BIG_ENDIAN).write(crossing);
        int id = 0;
        for (String kind : new String[]{"motorway", "trunk", "primary", "secondary", "tertiary",
                "residential", "primary_link", "service", "footway", "river", "wood"}) {
            regular.addRoad(++id, kind, "Улица", crossing);
            preview.addOverviewRoad(id, kind, id % 2 == 0 ? little : big);
        }
        List<Feature> detail = decode(regular.finish()).get("transportation");
        Map<String, List<Feature>> tile = decode(preview.finish());
        assertEquals(1, tile.size());
        List<Feature> roads = tile.get("transportation");
        assertEquals(4, detail.size());
        assertEquals(5, roads.size());
        assertEquals("tertiary", roads.get(4).tags.get("class"));
        for (Feature road : roads) {
            assertEquals(2, road.type);
            assertEquals(1, road.tags.size());
            assertEquals(detail.get(0).paths, road.paths);
        }
    }

    @Test public void malformedOverviewRoadsDoNotLeakIntoFollowingFeatures() {
        CityTileEncoder preview = new CityTileEncoder(10, X >> 4, Y >> 4);
        WKBWriter writer = new WKBWriter(2, ByteOrderValues.BIG_ENDIAN);
        byte[] line = writer.write(line(200, 200, 600, 300, 1200, 400));
        byte[] nan = line.clone();
        ByteBuffer.wrap(nan).putDouble(nan.length - 8, Double.NaN);
        byte[] badCount = line.clone();
        ByteBuffer.wrap(badCount).putInt(5, Integer.MAX_VALUE);
        for (byte[] malformed : new byte[][]{null, new byte[8], new byte[12], nan, badCount,
                Arrays.copyOf(line, line.length - 1), writer.write(GF.createPolygon(rect(10, 10, 1000, 1000)))}) {
            preview.addOverviewRoad(1, "primary", malformed);
        }
        assertEquals(0, preview.finish().length);
        preview.addOverviewRoad(2, "primary", line);
        CityTileEncoder clean = new CityTileEncoder(10, X >> 4, Y >> 4);
        clean.addOverviewRoad(2, "primary", line);
        assertArrayEquals(clean.finish(), preview.finish());
    }

    @Test public void detailedIndexedLinesMatchTheGeometryReaderAtEveryZoom() {
        LineString[] lines = {
            line(-100, 500, 100, 500, 100, 500, 4500, 500, 4500, 1000, 3000, 1000),
            line(200, 200, 2200, 3300, 100, 100, 5000, 600),
            line(1000, -800, 1000, 4300),
            line(250, 250, 250, 250)
        };
        String[] kinds = {"primary", "motorway", "tertiary_link", "residential", "cycleway",
                "river", "canal", "stream", "ditch", "construction"};
        WKBWriter little = new WKBWriter(2, ByteOrderValues.LITTLE_ENDIAN);
        WKBWriter big = new WKBWriter(2, ByteOrderValues.BIG_ENDIAN);
        for (int z = 8; z <= 14; z++) {
            CityTileEncoder expected = new CityTileEncoder(z, X >> (14 - z), Y >> (14 - z));
            CityTileEncoder indexed = new CityTileEncoder(z, X >> (14 - z), Y >> (14 - z));
            long id = 0;
            for (String kind : kinds) {
                for (LineString geometry : lines) {
                    String name = id % 3 == 0 ? null : id % 3 == 1 ? "  Улица  " : "";
                    byte[] bytes = (id++ % 2 == 0 ? little : big).write(geometry);
                    if (CityTileEncoder.roadMinZoom(kind) <= z) expected.addRoad(id, kind, name, geometry);
                    else expected.addWaterway(id, kind, name, geometry);
                    assertTrue(indexed.addIndexedLine(id, kind, name, bytes));
                }
            }
            assertArrayEquals("zoom " + z, expected.finish(), indexed.finish());
        }
    }

    @Test public void invalidIndexedLineUsesTheExistingReaderAndDoesNotEmitPartialCommands() {
        CityTileEncoder indexed = new CityTileEncoder(14, X, Y);
        CityTileEncoder expected = new CityTileEncoder(14, X, Y);
        WKBWriter writer = new WKBWriter(2, ByteOrderValues.BIG_ENDIAN);
        LineString geometry = line(200, 200, 600, 300, 1200, 400);
        byte[] valid = writer.write(geometry);
        byte[] nan = valid.clone();
        ByteBuffer.wrap(nan).putDouble(nan.length - 8, Double.NaN);
        for (byte[] malformed : new byte[][]{null, new byte[8], nan,
                Arrays.copyOf(valid, valid.length - 1), writer.write(GF.createPolygon(rect(10, 10, 1000, 1000)))}) {
            assertFalse(indexed.addIndexedLine(1, "primary", "Улица", malformed));
        }
        assertEquals(0, indexed.finish().length);
        assertTrue(indexed.addIndexedLine(2, "primary", "Улица", valid));
        expected.addRoad(2, "primary", "Улица", geometry);
        assertArrayEquals(expected.finish(), indexed.finish());
    }

    @Test public void placesUseNamedPointsAndNumericCityAttributes() {
        CityTileEncoder encoder = new CityTileEncoder(14, X, Y);
        Point point = line(800, 900, 1000, 1200).getStartPoint();
        encoder.addPlace(1, "city", "Санкт-Петербург", point);
        encoder.addPlace(2, "town", "Пушкин", point);
        encoder.addPlace(3, "village", "Александровская", point);
        encoder.addPlace(4, "suburb", "Купчино", point);
        encoder.addPlace(5, "neighbourhood", "Семёновский", point);
        encoder.addPlace(6, "city", "   ", point);
        encoder.addPlace(7, "country", "Россия", point);
        encoder.addPlace(8, "city", "Неверная геометрия", line(0, 0, 100, 100));
        List<Feature> places = decode(encoder.finish()).get("place");
        assertEquals(5, places.size());
        Feature city = places.get(0);
        assertEquals(1, city.type);
        assertEquals(Arrays.asList(800, 900), city.paths.get(0));
        assertEquals("Санкт-Петербург", city.tags.get("name"));
        assertEquals("city", city.tags.get("class"));
        assertEquals(0L, city.tags.get("capital"));
        assertEquals(1L, city.tags.get("rank"));
        assertEquals("town", places.get(1).tags.get("class"));
        assertEquals("village", places.get(2).tags.get("class"));
        assertEquals("suburb", places.get(3).tags.get("class"));
        assertEquals("neighbourhood", places.get(4).tags.get("class"));
        assertFalse(places.get(4).tags.containsKey("capital"));
    }

    @Test public void oneTileOwnsAPointAtTheSeam() {
        CityTileEncoder west = new CityTileEncoder(14, X, Y);
        CityTileEncoder east = new CityTileEncoder(14, X + 1, Y);
        Point seam = line(4096, 3200, 4100, 3200).getStartPoint();
        west.addPlace(1, "town", "Пушкин", seam);
        east.addPlace(1, "town", "Пушкин", seam);
        assertEquals(0, west.finish().length);
        assertEquals(Arrays.asList(0, 3200), decode(east.finish()).get("place").get(0).paths.get(0));
    }

    @Test public void clipsBothEndsAndSplitsExcursionsWithoutConnectingThem() {
        CityTileEncoder encoder = new CityTileEncoder(14, X, Y);
        encoder.addRoad(1, "primary", null, GF.createMultiLineString(new LineString[]{
            line(-100, 500, 100, 500, 100, 500, 4500, 500, 4500, 1000, 3000, 1000),
            line(1000, -800, 1000, 4300)
        }));
        Feature road = decode(encoder.finish()).get("transportation").get(0);
        assertEquals(3, road.paths.size());
        assertEquals(Arrays.asList(-64, 500, 100, 500, 4160, 500), road.paths.get(0));
        assertEquals(Arrays.asList(4160, 1000, 3000, 1000), road.paths.get(1));
        assertEquals(Arrays.asList(1000, -64, 1000, 4160), road.paths.get(2));
    }

    @Test public void clipsPolygonsAsAWholeAndPreservesHoleOrderAndWinding() {
        CityTileEncoder encoder = new CityTileEncoder(14, X, Y);
        Polygon lake = GF.createPolygon(rect(-500, -500, 5000, 3000),
            new LinearRing[]{rect(10, 10, 110, 110), rect(4000, 600, 4600, 1000)});
        Polygon pond = GF.createPolygon(rect(20, 3400, 220, 3500));
        encoder.addArea(1, "water", null, GF.createMultiPolygon(new Polygon[]{lake, pond}));
        encoder.addArea(2, "park", null, pond);
        encoder.addArea(3, "grass", null, pond);
        encoder.addArea(4, "wood", null, pond);
        Map<String, List<Feature>> tile = decode(encoder.finish());
        Feature water = tile.get("water").get(0);
        assertEquals(3, water.type);
        assertEquals(3, water.paths.size());
        assertEquals(4144L * 3024 - 120 * 400, area(water.paths.get(0)));
        assertEquals(-10000, area(water.paths.get(1)));
        assertEquals(20000, area(water.paths.get(2)));
        assertEquals("park", tile.get("landuse").get(0).tags.get("class"));
        assertEquals("grass", tile.get("landuse").get(1).tags.get("subclass"));
        assertEquals("wood", tile.get("landcover").get(0).tags.get("class"));
        assertTrue(lake.getEnvelopeInternal().getMaxX() < 31); // input was not reprojected in place
    }

    @Test public void skipsDegenerateAndOverBudgetFeaturesAndKeepsNextValidFeature() {
        CityTileEncoder encoder = new CityTileEncoder(14, X, Y);
        encoder.addRoad(1, "service", "Пусто", line(0, 0, 0, 0));
        encoder.addRoad(2, "service", null, line(-1000, -100, 5000, -100));
        encoder.addArea(3, "water", null, GF.createPolygon(rect(5, 6, 5, 8)));
        Coordinate[] huge = new Coordinate[32769];
        for (int i = 0; i < huge.length; i++) huge[i] = new Coordinate(30.32, 59.93);
        encoder.addRoad(4, "primary", "Длинная", GF.createLineString(huge));
        assertEquals(0, encoder.finish().length);
        encoder.addRoad(5, "track", null, line(100, 200, 300, 400));
        assertEquals(5, decode(encoder.finish()).get("transportation").get(0).id);
    }

    @Test public void clippingCanSplitOneConcavePolygonIntoTwoExteriors() {
        CityTileEncoder encoder = new CityTileEncoder(14, X, Y);
        Polygon u = GF.createPolygon(line(0, -500, 700, -500, 700, 500, 600, 500,
            600, -100, 100, -100, 100, 500, 0, 500, 0, -500).getCoordinates());
        encoder.addArea(1, "park", null, u);
        Feature park = decode(encoder.finish()).get("landuse").get(0);
        assertEquals(2, park.paths.size());
        for (List<Integer> shell : park.paths) assertEquals(52400, area(shell));
    }

    @Test public void dropsWholeFeaturesAtTheVertexBudget() {
        CityTileEncoder encoder = new CityTileEncoder(14, X, Y);
        CityTileEncoder indexed = new CityTileEncoder(14, X, Y);
        int[] xy = new int[6000];
        for (int i = 0; i < xy.length; i += 2) {
            xy[i] = i / 2;
            xy[i + 1] = i % 4;
        }
        LineString dense = line(xy);
        byte[] wkb = new WKBWriter(2).write(dense);
        for (int i = 1; i <= 65; i++) {
            encoder.addRoad(i, "primary", null, dense);
            assertTrue(indexed.addIndexedLine(i, "primary", null, wkb));
        }
        byte[] bytes = encoder.finish();
        assertArrayEquals(bytes, indexed.finish());
        assertTrue(bytes.length < 4 * 1024 * 1024);
        List<Feature> roads = decode(bytes).get("transportation");
        assertEquals(60, roads.size());
        assertEquals(6000, roads.get(59).paths.get(0).size());
    }

    @Test public void sharesZoomCutoffsWithTheIndex() {
        assertEquals(8, CityTileEncoder.placeMinZoom("city"));
        assertEquals(9, CityTileEncoder.placeMinZoom("village"));
        assertEquals(10, CityTileEncoder.placeMinZoom("neighbourhood"));
        assertEquals(Integer.MAX_VALUE, CityTileEncoder.placeMinZoom(null));
        assertEquals(8, CityTileEncoder.roadMinZoom("trunk"));
        assertEquals(10, CityTileEncoder.roadMinZoom("secondary"));
        assertEquals(11, CityTileEncoder.roadMinZoom("tertiary"));
        assertEquals(12, CityTileEncoder.roadMinZoom("living_street"));
        assertEquals(14, CityTileEncoder.roadMinZoom("steps"));
        assertEquals(Integer.MAX_VALUE, CityTileEncoder.roadMinZoom(null));
        assertEquals(8, CityTileEncoder.waterwayMinZoom("river"));
        assertEquals(12, CityTileEncoder.waterwayMinZoom("stream"));
        assertEquals(Integer.MAX_VALUE, CityTileEncoder.waterwayMinZoom("dam"));
        CityTileEncoder overview = new CityTileEncoder(8, X >> 6, Y >> 6);
        overview.addRoad(1, "service", "Двор", line(200, 200, 4000, 4000));
        overview.addRoad(2, "primary", "Проспект", line(200, 200, 4000, 4000));
        Map<String, List<Feature>> tile = decode(overview.finish());
        assertEquals(1, tile.size());
        assertEquals(2, tile.get("transportation").get(0).id);
    }

    private static long area(List<Integer> path) {
        long sum = 0;
        for (int i = 0, prev = path.size() - 2; i < path.size(); prev = i, i += 2) {
            sum += (long) path.get(prev) * path.get(i + 1) - (long) path.get(i) * path.get(prev + 1);
        }
        return sum / 2;
    }

    private static LineString line(int... xy) {
        Coordinate[] coordinates = new Coordinate[xy.length / 2];
        for (int i = 0; i < xy.length; i += 2) {
            double lon = (X + xy[i] / 4096.0) / 16384 * 360 - 180;
            double lat = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * (Y + xy[i + 1] / 4096.0) / 16384))));
            coordinates[i / 2] = new Coordinate(lon, lat);
        }
        return GF.createLineString(coordinates);
    }

    private static LinearRing rect(int x, int y, int right, int bottom) {
        return GF.createLinearRing(line(x, y, right, y, right, bottom, x, bottom, x, y).getCoordinates());
    }

    // Independent reader for the subset of the MVT wire schema used by the app.
    private static Map<String, List<Feature>> decode(byte[] bytes) {
        ByteBuffer tile = ByteBuffer.wrap(bytes);
        Map<String, List<Feature>> layers = new HashMap<>();
        while (tile.hasRemaining()) {
            assertEquals(26, number(tile));
            ByteBuffer layer = block(tile);
            List<String> keys = new ArrayList<>();
            List<Object> values = new ArrayList<>();
            List<ByteBuffer> features = new ArrayList<>();
            String name = null;
            int version = 0, extent = 0;
            while (layer.hasRemaining()) {
                switch ((int) number(layer)) {
                    case 10 -> name = string(layer);
                    case 18 -> features.add(block(layer));
                    case 26 -> keys.add(string(layer));
                    case 34 -> {
                        ByteBuffer value = block(layer);
                        switch ((int) number(value)) {
                            case 10 -> values.add(string(value));
                            case 40 -> values.add(number(value));
                            default -> fail("Unexpected value field");
                        }
                    }
                    case 40 -> extent = (int) number(layer);
                    case 120 -> version = (int) number(layer);
                    default -> fail("Unexpected layer field");
                }
            }
            assertNotNull(name);
            assertEquals(2, version);
            assertEquals(4096, extent);
            List<Feature> decoded = new ArrayList<>();
            for (ByteBuffer f : features) decoded.add(new Feature(f, keys, values));
            assertNull(layers.put(name, decoded));
        }
        return layers;
    }

    private static final class Feature {
        long id;
        int type;
        final Map<String, Object> tags = new HashMap<>();
        final List<List<Integer>> paths = new ArrayList<>();

        Feature(ByteBuffer in, List<String> keys, List<Object> values) {
            ByteBuffer geometry = null;
            while (in.hasRemaining()) {
                switch ((int) number(in)) {
                    case 8 -> id = number(in);
                    case 18 -> {
                        ByteBuffer pairs = block(in);
                        while (pairs.hasRemaining()) tags.put(keys.get((int) number(pairs)), values.get((int) number(pairs)));
                    }
                    case 24 -> type = (int) number(in);
                    case 34 -> geometry = block(in);
                    default -> fail("Unexpected feature field");
                }
            }
            assertNotNull(geometry);
            int x = 0, y = 0;
            while (geometry.hasRemaining()) {
                assertEquals(9, number(geometry));
                List<Integer> path = new ArrayList<>();
                path.add(x += delta(geometry));
                path.add(y += delta(geometry));
                if (type == 1) {
                    paths.add(path);
                    assertFalse(geometry.hasRemaining());
                    break;
                }
                int cmd = (int) number(geometry);
                assertEquals(2, cmd & 7);
                assertTrue((cmd >> 3) >= (type == 3 ? 2 : 1));
                for (int i = 0; i < (cmd >> 3); i++) {
                    path.add(x += delta(geometry));
                    path.add(y += delta(geometry));
                }
                if (type == 3) assertEquals(15, number(geometry));
                paths.add(path);
            }
        }
    }

    private static long number(ByteBuffer b) {
        long n = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int next = b.get() & 255;
            n |= (long) (next & 127) << shift;
            if (next < 128) return n;
        }
        throw new AssertionError("Invalid varint");
    }

    private static int delta(ByteBuffer b) {
        int v = (int) number(b);
        return (v >>> 1) ^ -(v & 1);
    }

    private static String string(ByteBuffer b) {
        return StandardCharsets.UTF_8.decode(block(b)).toString();
    }

    private static ByteBuffer block(ByteBuffer b) {
        int length = (int) number(b);
        ByteBuffer part = b.slice();
        part.limit(length);
        b.position(b.position() + length);
        return part;
    }
}
