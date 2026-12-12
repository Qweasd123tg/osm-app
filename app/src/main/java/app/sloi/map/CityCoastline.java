package app.sloi.map;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.operation.polygonize.Polygonizer;

import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;

/** The Petersburg extract contains the Gulf of Finland as coastline ways, not an area. */
final class CityCoastline {
    private static final int MAX_ROWS = 512;
    private static final int MAX_BYTES = 128 * 1024;
    private final GeometryFactory factory = new GeometryFactory();
    private final WKBReader reader = new WKBReader(factory);
    private final ArrayList<LineString> lines = new ArrayList<>();
    private int bytes;

    static byte[] gulf(SQLiteDatabase input, CityPackStore.Bbox bounds) throws InterruptedIOException {
        checkCancelled();
        CityCoastline coast = new CityCoastline();
        String sql = "SELECT CASE WHEN length(geom)<=" + MAX_BYTES + " THEN geom END FROM lines"
                + " WHERE instr(other_tags,'\"natural\"=>\"coastline\"')>0 LIMIT " + (MAX_ROWS + 1);
        try {
            try (Cursor rows = input.rawQuery(sql, null)) {
                while (rows.moveToNext()) {
                    checkCancelled();
                    if (!coast.add(rows.getBlob(0))) return null;
                }
            }
            return coast.polygonize(bounds);
        } catch (RuntimeException | ParseException invalid) {
            // Optional layer. A missing column or a topology error must not prevent street indexing.
            checkCancelled();
            return null;
        }
    }

    boolean add(byte[] blob) throws ParseException {
        if (blob == null || blob.length > MAX_BYTES - bytes || lines.size() >= MAX_ROWS) return false;
        CityStreetIndex.Shape shape = CityStreetIndex.inspect(blob, CityStreetIndex.Layer.LINE);
        if (shape == null) return false;
        bytes += blob.length;
        lines.add((LineString) reader.read(Arrays.copyOfRange(blob, shape.offset, blob.length)));
        return true;
    }

    byte[] polygonize(CityPackStore.Bbox bounds) throws InterruptedIOException {
        checkCancelled();
        Geometry coast = factory.createMultiLineString(lines.toArray(new LineString[0]));
        // Reject crossings before overlay can expand a small input into many intersections.
        if (coast.isEmpty() || !coast.isSimple()) return null;
        Geometry box = factory.toGeometry(new Envelope(bounds.west, bounds.east, bounds.south, bounds.north));
        Geometry clipped = coast.intersection(box);
        checkCancelled();
        Polygonizer builder = new Polygonizer();
        builder.add(clipped.union(box.getBoundary()));
        checkCancelled();
        if (!builder.getDangles().isEmpty() || !builder.getCutEdges().isEmpty()
                || !builder.getInvalidRingLines().isEmpty()) return null;

        // The mainland is the largest face. Select the face containing known open water,
        // then check its extent and approximate area to avoid flooding land on partial extracts.
        Point water = factory.createPoint(new Coordinate(30.12305, 59.92857));
        for (Object face : builder.getPolygons()) {
            checkCancelled();
            Polygon gulf = (Polygon) face;
            Envelope extent = gulf.getEnvelopeInternal();
            if (extent.getMinX() != bounds.west || extent.getMaxX() < 30.20 || extent.getMaxX() > 30.26
                    || extent.getMinY() <= bounds.south || extent.getMaxY() >= bounds.north
                    || gulf.getArea() < 0.016 || gulf.getArea() > 0.023
                    || !gulf.contains(water) || !gulf.isValid()) continue;
            byte[] wkb = new WKBWriter().write(gulf);
            // Standard big-endian GeoPackage header, WGS84, no optional envelope.
            return ByteBuffer.allocate(8 + wkb.length).putInt(0x47500000).putInt(4326).put(wkb).array();
        }
        return null;
    }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Cancelled");
    }
}
