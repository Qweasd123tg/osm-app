package app.sloi.map;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateSequence;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.geom.TopologyException;
import org.locationtech.jts.operation.overlayng.OverlayNG;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** A single raw MVT v2 tile. Input geometries are read-only WGS84 (longitude, latitude). */
final class CityTileEncoder {
    private static final int EXTENT = 4096;
    // MapLibre vector tiles span 512 logical pixels.
    private static final int LINE_BUFFER = 8 * EXTENT / 512;
    private static final int AREA_BUFFER = 3 * EXTENT / 512;
    private static final int MAX_FEATURE_POINTS = 32768;
    private static final int MAX_TILE_BYTES = 4 * 1024 * 1024;
    private static final GeometryFactory FACTORY = new GeometryFactory();
    private static final PrecisionModel GRID = new PrecisionModel(1);
    private static final Geometry CLIP = FACTORY.toGeometry(
        new Envelope(-AREA_BUFFER, EXTENT + AREA_BUFFER, -AREA_BUFFER, EXTENT + AREA_BUFFER));

    private final int zoom;
    private final double world, originX, originY;
    private final Map<String, Layer> layers = new LinkedHashMap<>();
    private final Proto commands = new Proto();
    private final Proto feature = new Proto();
    private int[] path = new int[128];
    private int size, cursorX, cursorY, points;
    private int linesLeft = 16000, areasLeft = 5000, placesLeft = 2000, pointsLeft = 180000;
    private int bytesLeft = MAX_TILE_BYTES - 1024; // reserve layer headers and message lengths

    CityTileEncoder(int z, int x, int y) {
        if (z < 8 || z > 14 || x < 0 || y < 0 || x >= (1 << z) || y >= (1 << z)) {
            throw new IllegalArgumentException("Invalid city tile");
        }
        zoom = z;
        world = (double) (1 << z) * EXTENT;
        originX = (double) x * EXTENT;
        originY = (double) y * EXTENT;
    }

    static int roadMinZoom(String highway) {
        if (highway == null) return Integer.MAX_VALUE;
        return switch (highway) {
            case "motorway", "trunk", "primary" -> 8;
            case "secondary" -> 10;
            case "tertiary" -> 11;
            case "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link",
                 "residential", "unclassified", "living_street", "road" -> 12;
            case "service", "track", "footway", "path", "pedestrian", "cycleway", "steps", "bridleway" -> 14;
            default -> Integer.MAX_VALUE;
        };
    }

    static int waterwayMinZoom(String waterway) {
        if (waterway == null) return Integer.MAX_VALUE;
        return switch (waterway) {
            case "river" -> 8;
            case "canal" -> 10;
            case "stream" -> 12;
            case "ditch", "drain" -> 14;
            default -> Integer.MAX_VALUE;
        };
    }

    static int placeMinZoom(String kind) {
        if (kind == null) return Integer.MAX_VALUE;
        return switch (kind) {
            case "city", "town" -> 8;
            case "village" -> 9;
            case "suburb", "neighbourhood" -> 10;
            default -> Integer.MAX_VALUE;
        };
    }

    void addPlace(long id, String kind, String name, Geometry g) {
        if (placesLeft <= 0 || zoom < placeMinZoom(kind) || !(g instanceof Point point) || !begin(g)) return;
        String text = label(name);
        if (text == null) return;
        double px = x(point.getX()), py = y(point.getY());
        if (!Double.isFinite(px) || !Double.isFinite(py)) return;
        // Give a label on a seam to just one tile after integer quantization.
        int a = (int) Math.round(px), b = (int) Math.round(py);
        if (a < 0 || a >= EXTENT || b < 0 || b >= EXTENT) return;
        points = 1;
        commands.varint(9);
        commands.delta(a);
        commands.delta(b);
        if (emit("place", id, 1, kind, text, null, null)) placesLeft--;
    }

    // The index stores only flat 2D LineStrings for roads. Project their WKB
    // directly into the same clipping and MVT buffers as the detailed source.
    void addOverviewRoad(long id, String kind, byte[] wkb) {
        if (linesLeft <= 0 || pointsLeft < 2 || bytesLeft <= 0 || roadMinZoom(kind) > 11
                || !encodeIndexedLine(wkb)) return;
        if (points <= MAX_FEATURE_POINTS && emit("transportation", id, 2, kind, null, null, null)) linesLeft--;
    }

    // The installed index validates the WKB of every road and waterway before
    // storing it. Use its simple representation directly in detailed tiles
    // too. Unexpected geometry or malformed bytes go through the general
    // geometry reader, retaining the existing handling for those records.
    boolean addIndexedLine(long id, String kind, String name, byte[] wkb) {
        if (!encodeIndexedLine(wkb)) return false;
        if (linesLeft <= 0 || pointsLeft < 2 || bytesLeft <= 0
                || points == 0 || points > MAX_FEATURE_POINTS) return true;
        if (zoom >= roadMinZoom(kind)) emitRoad(id, kind, name);
        else if (zoom >= waterwayMinZoom(kind)) emitWaterway(id, kind, name);
        return true;
    }

    private boolean encodeIndexedLine(byte[] wkb) {
        if (wkb == null || wkb.length < 9) return false;
        ByteBuffer data = ByteBuffer.wrap(wkb);
        if (CityStreetIndex.type(data) != 2) return false;
        int count = data.getInt();
        if (count < 2 || count > MAX_FEATURE_POINTS || data.remaining() != count * 16) return false;
        resetPath();
        // Respect the same limits as the geometry-based path. Validate the
        // input even if this tile has exhausted its line or point allowance.
        boolean project = linesLeft > 0 && pointsLeft >= 2 && bytesLeft > 0;
        double ax = 0, ay = 0;
        for (int i = 0; i < count; i++) {
            double lon = data.getDouble(), lat = data.getDouble();
            if (!(Math.abs(lon) <= 180 && Math.abs(lat) <= 85.051129)) return false;
            if (!project) continue;
            double bx = x(lon), by = y(lat);
            if (i > 0) segment(ax, ay, bx, by);
            ax = bx;
            ay = by;
        }
        flushLine();
        return true;
    }

    void addRoad(long id, String highway, String name, Geometry g) {
        if (zoom < roadMinZoom(highway) || !encodeLines(g)) return;
        emitRoad(id, highway, name);
    }

    private void emitRoad(long id, String highway, String name) {
        String road = switch (highway) {
            case "residential", "unclassified", "living_street", "road" -> "minor";
            case "footway", "path", "pedestrian", "cycleway", "steps", "bridleway" -> "path";
            default -> highway.endsWith("_link") ? highway.substring(0, highway.length() - 5) : highway;
        };
        if (!emit("transportation", id, 2, road, null, null, null)) return;
        linesLeft--;
        // Keep z14 labels in the source even when the style enables them only on overzoom.
        String label = zoom >= 12 ? label(name) : null;
        if (label != null) {
            emit("transportation_name", id, 2, road, label,
                "motorway".equals(road) ? "local_name" : null, label);
        }
    }

    void addWaterway(long id, String waterway, String name, Geometry g) {
        if (zoom < waterwayMinZoom(waterway) || !encodeLines(g)) return;
        emitWaterway(id, waterway, name);
    }

    private void emitWaterway(long id, String waterway, String name) {
        if (emit("waterway", id, 2, waterway, label(name), null, null)) linesLeft--;
    }

    void addArea(long id, String kind, String name, Geometry g) {
        if (kind == null || areasLeft <= 0 || !begin(g)) return;
        String layer;
        switch (kind) {
            case "water": layer = "water"; break;
            case "wood": layer = "landcover"; break;
            case "park": case "grass": layer = "landuse"; break;
            default: return;
        }
        try {
            for (int i = 0; i < g.getNumGeometries(); i++) {
                if (g.getGeometryN(i) instanceof Polygon p && !p.isEmpty()) polygon(p);
                if (points > MAX_FEATURE_POINTS) return;
            }
        } catch (TopologyException | IllegalArgumentException invalid) {
            // A broken OSM ring must not invalidate the rest of the tile.
            return;
        }
        boolean grass = "grass".equals(kind);
        if (emit(layer, id, 3, grass ? "park" : kind, label(name),
                grass ? "subclass" : null, kind)) areasLeft--;
    }

    private static String label(String name) {
        if (name == null || name.length() > 256) return null;
        String trimmed = name.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void resetPath() {
        size = cursorX = cursorY = points = 0;
        commands.reset();
    }

    private boolean begin(Geometry g) {
        resetPath();
        return pointsLeft >= 2 && bytesLeft > 0 && g != null && !g.isEmpty()
            && g.getNumPoints() <= MAX_FEATURE_POINTS;
    }

    private double x(double lon) {
        if (lon < -180 || lon > 180) return Double.NaN;
        return (0.5 + lon / 360) * world - originX;
    }

    private double y(double lat) {
        if (lat < -90 || lat > 90) return Double.NaN;
        double s = Math.sin(Math.toRadians(Math.max(-85.05112878, Math.min(85.05112878, lat))));
        return (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * world - originY;
    }

    private boolean encodeLines(Geometry g) {
        if (linesLeft <= 0 || !begin(g)) return false;
        for (int part = 0; part < g.getNumGeometries(); part++) {
            if (!(g.getGeometryN(part) instanceof LineString line) || line.isEmpty()) continue;
            CoordinateSequence seq = line.getCoordinateSequence();
            double ax = x(seq.getX(0)), ay = y(seq.getY(0));
            if (!Double.isFinite(ax) || !Double.isFinite(ay)) return false;
            for (int i = 1; i < seq.size(); i++) {
                double bx = x(seq.getX(i)), by = y(seq.getY(i));
                if (!Double.isFinite(bx) || !Double.isFinite(by)) return false;
                segment(ax, ay, bx, by);
                ax = bx;
                ay = by;
            }
            flushLine();
            if (points > MAX_FEATURE_POINTS) return false;
        }
        return points != 0;
    }

    // Clip the parameter interval on each axis. Flush on exit so a re-entry cannot
    // create a false connector across a corner. No per-segment geometry allocations.
    private void segment(double ax, double ay, double bx, double by) {
        final int lo = -LINE_BUFFER, hi = EXTENT + LINE_BUFFER;
        if ((ax < lo && bx < lo) || (ax > hi && bx > hi)
                || (ay < lo && by < lo) || (ay > hi && by > hi)) return;
        double dx = bx - ax, dy = by - ay;
        double enter = 0, exit = 1;
        if (ax < lo) enter = (lo - ax) / dx;
        if (ax > hi) enter = (hi - ax) / dx;
        if (ay < lo) enter = Math.max(enter, (lo - ay) / dy);
        if (ay > hi) enter = Math.max(enter, (hi - ay) / dy);
        if (bx < lo) exit = (lo - ax) / dx;
        if (bx > hi) exit = (hi - ax) / dx;
        if (by < lo) exit = Math.min(exit, (lo - ay) / dy);
        if (by > hi) exit = Math.min(exit, (hi - ay) / dy);
        if (enter > exit) return;
        if (size == 0) append(ax + enter * dx, ay + enter * dy);
        append(ax + exit * dx, ay + exit * dy);
        if (exit < 1) flushLine();
    }

    private void flushLine() {
        if (size >= 4) writePath(false, false);
        size = 0;
    }

    private void polygon(Polygon p) {
        Envelope e = p.getEnvelopeInternal();
        double left = x(e.getMinX()), right = x(e.getMaxX());
        double top = y(e.getMaxY()), bottom = y(e.getMinY());
        if (left > EXTENT + AREA_BUFFER || right < -AREA_BUFFER
                || top > EXTENT + AREA_BUFFER || bottom < -AREA_BUFFER
                || Math.round(left) == Math.round(right) || Math.round(top) == Math.round(bottom)) return;
        boolean inside = left >= -AREA_BUFFER && top >= -AREA_BUFFER
            && right <= EXTENT + AREA_BUFFER && bottom <= EXTENT + AREA_BUFFER;
        LinearRing shell = project(p.getExteriorRing(), inside);
        LinearRing[] holes = new LinearRing[p.getNumInteriorRing()];
        for (int i = 0; i < holes.length; i++) holes[i] = project(p.getInteriorRingN(i), inside);
        Polygon tile = FACTORY.createPolygon(shell, holes);
        // Intersect the whole polygon on the integer MVT grid. Clipping rings
        // separately would leave orphan holes or join disconnected components.
        Geometry clipped = inside && tile.isValid() ? tile : OverlayNG.overlay(tile, CLIP, OverlayNG.INTERSECTION, GRID);
        for (int i = 0; i < clipped.getNumGeometries(); i++) {
            if (!(clipped.getGeometryN(i) instanceof Polygon piece)) continue;
            if (!ring(piece.getExteriorRing(), false)) continue;
            for (int j = 0; j < piece.getNumInteriorRing(); j++) ring(piece.getInteriorRingN(j), true);
        }
    }

    private LinearRing project(LinearRing ring, boolean snap) {
        CoordinateSequence seq = ring.getCoordinateSequence();
        Coordinate[] out = new Coordinate[seq.size()];
        for (int i = 0; i < out.length; i++) {
            double px = x(seq.getX(i)), py = y(seq.getY(i));
            if (!Double.isFinite(px) || !Double.isFinite(py)) throw new IllegalArgumentException();
            out[i] = snap ? new Coordinate(Math.round(px), Math.round(py)) : new Coordinate(px, py);
        }
        return FACTORY.createLinearRing(out);
    }

    private boolean ring(LinearRing ring, boolean hole) {
        CoordinateSequence seq = ring.getCoordinateSequence();
        size = 0;
        for (int i = 0; i < seq.size() - 1; i++) append(seq.getX(i), seq.getY(i));
        if (size >= 4 && path[size - 2] == path[0] && path[size - 1] == path[1]) size -= 2;
        if (size < 6) return false;
        long area = 0;
        for (int i = 0, prev = size - 2; i < size; prev = i, i += 2) {
            area += (long) path[prev] * path[i + 1] - (long) path[i] * path[prev + 1];
        }
        if (area == 0) return false;
        // In screen coordinates a clockwise exterior has positive signed area.
        writePath(true, (area < 0) != hole);
        return true;
    }

    private void append(double px, double py) {
        int a = (int) Math.round(px), b = (int) Math.round(py);
        if (size > 0 && path[size - 2] == a && path[size - 1] == b) return;
        if (size == path.length) path = Arrays.copyOf(path, size * 2);
        path[size++] = a;
        path[size++] = b;
    }

    private void writePath(boolean close, boolean reverse) {
        int count = size / 2;
        points += count;
        if (points > MAX_FEATURE_POINTS) return;
        commands.varint(9); // MoveTo(1)
        for (int i = 0; i < count; i++) {
            if (i == 1) commands.varint(((count - 1) << 3) | 2); // LineTo
            int j = reverse ? size - 2 - 2 * i : 2 * i;
            int px = path[j], py = path[j + 1];
            commands.delta(px - cursorX);
            commands.delta(py - cursorY);
            cursorX = px;
            cursorY = py;
        }
        if (close) commands.varint(15); // ClosePath(1) does not move the cursor
    }

    private boolean emit(String layerName, long id, int type, String kind, String name,
            String extraKey, String extraValue) {
        if (points == 0 || points > pointsLeft || id <= 0) return false;
        // Reserve a conservative upper bound before touching the layer dictionaries.
        if (bytesLeft < commands.size() + 192 + (name == null ? 0 : name.length() * 3)) return false;
        Layer layer = layers.computeIfAbsent(layerName, Layer::new);
        int before = layer.data.size();
        layer.tags.reset();
        layer.tag("class", kind);
        if (name != null) layer.tag("name", name);
        if (extraKey != null) layer.tag(extraKey, extraValue);
        if ("city".equals(kind)) {
            layer.tag("capital", 0);
            layer.tag("rank", 1);
        }
        feature.reset();
        feature.number(1, id);
        feature.message(2, layer.tags);
        feature.number(3, type);
        feature.message(4, commands);
        layer.data.message(2, feature);
        bytesLeft -= layer.data.size() - before;
        pointsLeft -= points;
        return true;
    }

    byte[] finish() {
        Proto tile = new Proto();
        for (Layer layer : layers.values()) tile.message(3, layer.data);
        return tile.toByteArray();
    }

    private static final class Layer {
        final Proto data = new Proto(), tags = new Proto();
        final Map<String, Integer> keys = new HashMap<>();
        final Map<Object, Integer> values = new HashMap<>();

        Layer(String name) {
            data.number(15, 2);
            data.string(1, name);
            data.number(5, EXTENT);
        }

        void tag(String key, Object value) {
            Integer k = keys.get(key);
            if (k == null) {
                k = keys.size();
                keys.put(key, k);
                data.string(3, key);
            }
            Integer v = values.get(value);
            if (v == null) {
                v = values.size();
                values.put(value, v);
                Proto encoded = new Proto();
                if (value instanceof Integer n) encoded.number(5, n); // uint_value
                else encoded.string(1, (String) value);
                data.message(4, encoded);
            }
            tags.varint(k);
            tags.varint(v);
        }
    }

    /** Only the protobuf wire types used by this tile schema. */
    private static final class Proto extends ByteArrayOutputStream {
        void varint(long value) {
            while ((value & ~127L) != 0) {
                write((int) value & 127 | 128);
                value >>>= 7;
            }
            write((int) value);
        }

        void delta(int value) {
            varint((value << 1) ^ (value >> 31));
        }

        void number(int field, long value) {
            varint(field << 3);
            varint(value);
        }

        void message(int field, Proto bytes) {
            varint((field << 3) | 2);
            varint(bytes.count);
            write(bytes.buf, 0, bytes.count);
        }

        void string(int field, String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            varint((field << 3) | 2);
            varint(bytes.length);
            write(bytes, 0, bytes.length);
        }
    }
}
