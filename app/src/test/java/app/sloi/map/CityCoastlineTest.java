package app.sloi.map;

import static org.junit.Assert.*;

import org.junit.Test;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.io.WKTReader;

import java.io.InterruptedIOException;
import java.nio.ByteBuffer;

public final class CityCoastlineTest {
    private static final CityPackStore.Bbox BOUNDS = CityPackStore.PETERSBURG_BOUNDS;
    private static final String SOUTH = "30.03 59.87, 30.22 59.87, 30.22 59.93";
    private static final String NORTH = "30.22 59.93, 30.22 59.98, 30.03 59.98";

    private static byte[] line(String coordinates) throws Exception {
        byte[] wkb = new WKBWriter().write(new WKTReader().read("LINESTRING (" + coordinates + ")"));
        return ByteBuffer.allocate(8 + wkb.length).putInt(0x47500000).putInt(4326).put(wkb).array();
    }

    private static CityCoastline coast(String... ways) throws Exception {
        CityCoastline coast = new CityCoastline();
        for (String way : ways) assertTrue(coast.add(line(way)));
        return coast;
    }

    @Test public void clipsWaysToWesternEdgeAndLeavesIslandDry() throws Exception {
        byte[] blob = coast(NORTH, "30.15 59.91, 30.16 59.91, 30.16 59.92, 30.15 59.91", SOUTH)
                .polygonize(BOUNDS);
        assertNotNull(CityStreetIndex.inspect(blob, CityStreetIndex.Layer.POLYGON));
        Polygon gulf = (Polygon) CityPackStore.readGeoPackageGeometry(blob, new WKBReader());
        assertTrue(gulf.isValid());
        assertEquals(BOUNDS.west, gulf.getEnvelopeInternal().getMinX(), 0);
        assertEquals(1, gulf.getNumInteriorRing());
        assertEquals((30.22 - BOUNDS.west) * 0.11 - 0.00005, gulf.getArea(), 1e-12);
        assertTrue(gulf.contains(new WKTReader().read("POINT (30.12305 59.92857)")));
        assertFalse(gulf.covers(new WKTReader().read("POINT (30.158 59.913)")));
    }

    @Test public void rejectsGapsCrossingsAndSpuriousFaces() throws Exception {
        assertNull(coast().polygonize(BOUNDS));
        assertNull(coast(SOUTH).polygonize(BOUNDS));
        assertNull(coast(SOUTH, NORTH, "30.1 59.89, 30.11 59.89").polygonize(BOUNDS));
        assertNull(coast(SOUTH, NORTH, "30.1 59.89, 30.3 59.93").polygonize(BOUNDS));
        assertNull(coast("30.03 59.8, 30.22 59.8, 30.22 60.05, 30.03 60.05").polygonize(BOUNDS));
        assertNull(coast("30.03 59.81, 30.22 59.81, 30.22 59.92, 30.03 59.92").polygonize(BOUNDS));
    }

    @Test public void validatesWkbBeforeReadingAndLimitsTotalInput() throws Exception {
        CityCoastline coast = new CityCoastline();
        assertFalse(coast.add(null));
        assertFalse(coast.add(new byte[129 * 1024]));
        byte[] malformed = line(SOUTH);
        ByteBuffer.wrap(malformed).putInt(13, Integer.MAX_VALUE);
        assertFalse(coast.add(malformed));
        byte[] large = line(("30.2 59.9, ").repeat(1024) + "30.21 59.9");
        for (int i = 0; i < 7; i++) assertTrue(coast.add(large));
        assertFalse(coast.add(large));
        CityCoastline many = new CityCoastline();
        byte[] small = line(SOUTH);
        for (int i = 0; i < 512; i++) assertTrue(many.add(small));
        assertFalse(many.add(small));
    }

    @Test public void cancellationIsNotTreatedAsMissingCoastline() throws Exception {
        Thread.currentThread().interrupt();
        try {
            CityCoastline.gulf(null, BOUNDS);
            fail("Expected cancellation before opening the cursor");
        } catch (InterruptedIOException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
