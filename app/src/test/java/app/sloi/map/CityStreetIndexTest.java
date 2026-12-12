package app.sloi.map;

import static org.junit.Assert.*;
import static app.sloi.map.CityStreetIndex.Layer.*;

import org.junit.Test;
import org.locationtech.jts.io.ByteOrderValues;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.io.WKTReader;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

public final class CityStreetIndexTest {
    @Test public void supplementalRiverIsASmallWgs84PolygonWithOpenWaterAndDryBanks() throws Exception {
        byte[] bytes = CityStreetIndex.readWater(() -> new FileInputStream("src/main/assets/vendor/neva.gpb"));
        assertNotNull(bytes);
        CityStreetIndex.Shape shape = CityStreetIndex.inspect(bytes, POLYGON);
        assertNotNull(shape);
        assertEquals(8, shape.offset);
        assertTrue(shape.east <= CityPackStore.PETERSBURG_BOUNDS.east && shape.south >= CityPackStore.PETERSBURG_BOUNDS.south);
        var river = new org.locationtech.jts.io.WKBReader().read(Arrays.copyOfRange(bytes, shape.offset, bytes.length));
        assertTrue(river.isValid());
        for (String point : new String[]{"30.31686 59.94566", "30.32760 59.94862", "30.34953 59.95200"}) {
            assertTrue(river.covers(new WKTReader().read("POINT (" + point + ")")));
        }
        for (String point : new String[]{"30.306 59.944", "30.317 59.95"}) {
            assertFalse(river.covers(new WKTReader().read("POINT (" + point + ")")));
        }
        assertNull(CityStreetIndex.readWater(() -> { throw new IOException(); }));
        assertNull(CityStreetIndex.readWater(() -> new ByteArrayInputStream(new byte[512 * 1024 + 1])));
        assertNull(CityStreetIndex.inspect(null, POLYGON));
    }

    private static byte[] gpkg(String text, boolean envelope) throws Exception {
        int offset = envelope ? 40 : 8;
        byte[] wkb = new WKBWriter(2, envelope ? ByteOrderValues.LITTLE_ENDIAN : ByteOrderValues.BIG_ENDIAN)
                .write(new WKTReader().read(text));
        ByteBuffer data = ByteBuffer.allocate(offset + wkb.length).order(ByteOrder.LITTLE_ENDIAN);
        data.put((byte) 'G').put((byte) 'P').put((byte) 0).put((byte) (envelope ? 3 : 1)).putInt(4326);
        // Deliberately leave the envelope full of zeroes to catch unsafe reliance on the metadata.
        data.position(offset);
        data.put(wkb);
        return data.array();
    }

    @Test public void indexesAllCellsTouchedByAStreetEvenWhenTheHeaderLies() throws Exception {
        for (boolean envelope : new boolean[]{true, false}) {
            byte[] blob = gpkg("LINESTRING (30.3 59.91, 30.44 59.97, 30.35 59.90)", envelope);
            CityStreetIndex.Shape street = CityStreetIndex.inspect(blob, LINE);
            assertNotNull(street);
            assertEquals(envelope ? 40 : 8, street.offset);
            assertEquals(30.3, street.west, 0);
            assertEquals(30.44, street.east, 0);
            assertEquals(59.90, street.south, 0);
            assertEquals(59.97, street.north, 0);
            assertTrue(street.left < street.right && street.top < street.bottom);
            assertTrue(street.left <= 9572 && street.right >= 9572);
            assertTrue(street.top <= 4763 && street.bottom >= 4763);
            assertNull(CityStreetIndex.inspect(blob, POLYGON));
        }
    }

    @Test public void placesUsePointCoordinatesWithOrWithoutEnvelope() throws Exception {
        for (boolean envelope : new boolean[]{true, false}) {
            byte[] point = gpkg("POINT (30.316 59.939)", envelope);
            CityStreetIndex.Shape city = CityStreetIndex.inspect(point, PLACE);
            assertNotNull(city);
            assertEquals(30.316, city.west, 0);
            assertEquals(city.west, city.east, 0);
            assertEquals(59.939, city.north, 0);
            assertEquals(city.north, city.south, 0);
            assertNull(CityStreetIndex.inspect(point, LINE));
            assertNull(CityStreetIndex.inspect(point, POLYGON));
            assertNull(CityStreetIndex.inspect(Arrays.copyOf(point, point.length - 1), PLACE));
        }
        assertNull(CityStreetIndex.inspect(gpkg("POINT (30 89)", false), PLACE));
        assertNull(CityStreetIndex.inspect(gpkg("LINESTRING (30 60,31 60)", false), PLACE));
    }

    @Test public void netAreaSubtractsHolesAndAddsSeparateParts() throws Exception {
        String first = "((30 60,30.01 60,30.01 60.01,30 60.01,30 60),"
                + "(30.001 60.001,30.009 60.001,30.009 60.009,30.001 60.009,30.001 60.001))";
        String second = "((30.02 60,30.021 60,30.021 60.001,30.02 60.001,30.02 60))";
        CityStreetIndex.Shape park = CityStreetIndex.inspect(gpkg("POLYGON " + first, false), POLYGON);
        CityStreetIndex.Shape multi = CityStreetIndex.inspect(gpkg("MULTIPOLYGON (" + first + "," + second + ")", true), POLYGON);
        assertEquals(223_000, park.squareMeters(), 500);
        assertEquals(6_195, multi.squareMeters() - park.squareMeters(), 10);
        assertEquals(30.021, multi.east, 0);
        assertEquals(8, CityStreetIndex.areaZoom("park", park.squareMeters()));
        assertEquals(10, CityStreetIndex.areaZoom("wood", park.squareMeters()));
        assertEquals(8, CityStreetIndex.areaZoom("water", 25));
        assertEquals(12, CityStreetIndex.areaZoom("grass", 100_000));
        assertEquals(14, CityStreetIndex.areaZoom("grass", 2_000));
        assertTrue(CityStreetIndex.areaZoom("grass", 100) > 14);
    }

    @Test public void rejectsCorruptCountsInvalidCoordinatesAndWrongCrs() throws Exception {
        byte[] line = gpkg("LINESTRING (30.3 59.91, 30.44 59.97)", true);
        for (int i = 0; i < line.length; i++) assertNull(CityStreetIndex.inspect(Arrays.copyOf(line, i), LINE));
        ByteBuffer data = ByteBuffer.wrap(line).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(4, 3857);
        assertNull(CityStreetIndex.inspect(line, LINE));
        data.putInt(4, 4326);
        data.putInt(45, Integer.MAX_VALUE);
        assertNull(CityStreetIndex.inspect(line, LINE));
        data.putInt(45, 2);
        data.putDouble(49, Double.NaN);
        assertNull(CityStreetIndex.inspect(line, LINE));
        assertNull(CityStreetIndex.inspect(gpkg("LINESTRING (-170 -70, 170 70)", true), LINE));
        assertNull(CityStreetIndex.inspect(gpkg("GEOMETRYCOLLECTION (POINT (30 60))", true), POLYGON));
        byte[] ring = gpkg("POLYGON ((30 60,30.1 60,30 60.1,30 60))", true);
        ByteBuffer.wrap(ring).order(ByteOrder.LITTLE_ENDIAN).putDouble(ring.length - 8, 60.01);
        assertNull(CityStreetIndex.inspect(ring, POLYGON));
    }

    @Test public void detailedTileHitsBufferedGeometryWithOnlyOneGridSeek() throws Exception {
        CityStreetIndex.Bounds tile = CityStreetIndex.bounds(14, 8192, 8192);
        assertEquals(8192, tile.left);
        assertEquals(tile.left, tile.right);
        assertEquals(8192, tile.top);
        assertEquals(tile.top, tile.bottom);
        // Both streets are west of longitude 0. Only the first lies in the tile's 10px margin.
        CityStreetIndex.Shape near = CityStreetIndex.inspect(gpkg("LINESTRING (-0.0002 0,-0.0002 -0.01)", true), LINE);
        CityStreetIndex.Shape far = CityStreetIndex.inspect(gpkg("LINESTRING (-0.0006 0,-0.0006 -0.01)", true), LINE);
        assertEquals(tile.left, near.right);
        assertTrue(far.right < tile.left);
    }

    @Test public void xyzTilesOverlapAlongBothAxesAndStayWithinGrid() throws Exception {
        CityStreetIndex.Bounds a = CityStreetIndex.bounds(14, 9572, 4763);
        CityStreetIndex.Bounds right = CityStreetIndex.bounds(14, 9573, 4763);
        CityStreetIndex.Bounds below = CityStreetIndex.bounds(14, 9572, 4764);
        assertTrue(a.west < 30.334 && a.east > 30.334 && a.south < 59.937 && a.north > 59.937);
        assertEquals(360.0 / 16384 * 20 / 512, a.east - right.west, 1e-12);
        assertTrue(a.south < below.north && a.north > below.north);
        assertEquals(0, CityStreetIndex.bounds(8, 0, 0).left);
        assertEquals(0, CityStreetIndex.bounds(8, 0, 0).top);
        assertEquals(16383, CityStreetIndex.bounds(8, 255, 255).right);
        assertEquals(16383, CityStreetIndex.bounds(8, 255, 255).bottom);
        assertThrows(IOException.class, () -> CityStreetIndex.bounds(7, 0, 0));
        assertThrows(IOException.class, () -> CityStreetIndex.bounds(15, 0, 0));
        assertThrows(IOException.class, () -> CityStreetIndex.bounds(8, -1, 0));
        assertThrows(IOException.class, () -> CityStreetIndex.bounds(8, 0, 256));
    }
}
