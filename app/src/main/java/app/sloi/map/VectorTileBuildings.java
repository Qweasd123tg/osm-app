package app.sloi.map;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateFilter;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Polygon;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static app.sloi.map.OnDeviceSceneEngine.GF;
import static app.sloi.map.OnDeviceSceneEngine.checkInterrupted;

/** Reads the OpenMapTiles building layer from a saved Mapbox Vector Tile v2. */
final class VectorTileBuildings {
    private static final int MAX_TILE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_TOTAL_BYTES = 16 * 1024 * 1024;
    private static final int MAX_TILE_FEATURES = 18_000;
    private static final int MAX_TILE_TAG_VALUES = 4096;
    // OpenMapTiles merges buildings with identical style into MultiPolygons.
    // A dense city tile can legitimately contain over 900 rings in one feature.
    private static final int MAX_FEATURE_VERTICES = 32_768;
    private static final int MAX_RING_VERTICES = 8192;
    private static final int MAX_FEATURE_RINGS = MAX_FEATURE_VERTICES / 3;
    private static final int MAX_DECODED_VERTICES = 160_000;
    private static final int MAX_SCENE_VERTICES = 45_000;
    private static final int MAX_TILE_EXTENT = 65_536;
    private static final int MAX_COORDINATE = 1 << 20;
    private static final double MAX_HEIGHT_M = 850;
    private static final String DENSITY_ERROR = "Приблизьте карту для расчёта теней: слишком плотная застройка";
    private static final String INVALID_TILE = "Повреждён тайл зданий сохранённой карты";

    private VectorTileBuildings() {}

    static final class Building {
        final Geometry geometry;
        final double height, minHeight;

        Building(Geometry geometry, double height, double minHeight) {
            this.geometry = geometry;
            this.height = height;
            this.minHeight = minHeight;
        }
    }

    static List<Building> read(OfflineBasemapStore.BuildingTiles pack, OnDeviceSceneEngine.Bbox query,
            int maxBuildings) throws IOException {
        Envelope view = new Envelope(query.west, query.east, query.south, query.north);
        Budget budget = new Budget(maxBuildings);
        List<Building> buildings = new ArrayList<>();
        for (OfflineBasemapStore.Tile tile : pack.tiles) {
            checkInterrupted();
            byte[] data = readTile(new File(pack.directory, tile.path()), budget.bytesLeft);
            budget.bytesLeft -= data.length;
            decode(data, tile, view, budget, buildings);
        }
        return buildings;
    }

    static List<Building> decode(byte[] data, OfflineBasemapStore.Tile tile, OnDeviceSceneEngine.Bbox query,
            int maxBuildings) throws IOException {
        if (data.length > MAX_TILE_BYTES) throw new IOException(DENSITY_ERROR);
        List<Building> buildings = new ArrayList<>();
        decode(data, tile, new Envelope(query.west, query.east, query.south, query.north),
            new Budget(maxBuildings), buildings);
        return buildings;
    }

    private static byte[] readTile(File file, int remaining) throws IOException {
        if (!file.isFile()) throw new IOException("В сохранённой карте не хватает тайлов. Скачайте область ещё раз");
        int limit = Math.min(MAX_TILE_BYTES, remaining);
        long length = file.length();
        if (length > limit) throw new IOException(DENSITY_ERROR);
        // Keep the byte limit even if the path changes between stat and open.
        try (FileInputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream((int) length)) {
            byte[] bytes = new byte[8192];
            for (int count; (count = input.read(bytes)) >= 0;) {
                checkInterrupted();
                if (count > limit - output.size()) throw new IOException(DENSITY_ERROR);
                output.write(bytes, 0, count);
            }
            if (output.size() != length) throw new IOException(INVALID_TILE);
            return output.toByteArray();
        }
    }

    private static void decode(byte[] data, OfflineBasemapStore.Tile tile, Envelope query, Budget budget,
            List<Building> buildings) throws IOException {
        Message tileMessage = new Message(data, 0, data.length);
        while (tileMessage.hasNext()) {
            checkInterrupted();
            if (tileMessage.field() != 3) {
                tileMessage.skip();
                continue;
            }
            Message layer = tileMessage.bytes();
            if (!isBuildingLayer(layer.copy())) continue;
            // OpenMapTiles has at most one layer with the given name.
            decodeLayer(layer, tile, query, budget, buildings);
            return;
        }
    }

    private static boolean isBuildingLayer(Message layer) throws IOException {
        while (layer.hasNext()) {
            if (layer.field() == 1) return layer.bytes().equalsAscii("building");
            layer.skip();
        }
        // Ignore unrecognised or empty layers. They have no building data.
        return false;
    }

    private enum Attribute {
        HEIGHT, MIN_HEIGHT, HIDE_3D, OTHER;
        static Attribute key(Message key) {
            if (key.equalsAscii("render_height")) return HEIGHT;
            if (key.equalsAscii("render_min_height")) return MIN_HEIGHT;
            if (key.equalsAscii("hide_3d")) return HIDE_3D;
            return OTHER;
        }
    }

    private static void decodeLayer(Message layer, OfflineBasemapStore.Tile tile, Envelope query, Budget budget,
            List<Building> buildings) throws IOException {
        int version = 1, extent = 4096;
        List<Message> features = new ArrayList<>();
        List<Attribute> keys = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        while (layer.hasNext()) {
            switch (layer.field()) {
                case 2:
                    if (features.size() >= MAX_TILE_FEATURES) throw new IOException(DENSITY_ERROR);
                    features.add(layer.bytes());
                    break;
                case 3:
                    if (keys.size() >= MAX_TILE_TAG_VALUES) throw new IOException(DENSITY_ERROR);
                    keys.add(Attribute.key(layer.bytes()));
                    break;
                case 4:
                    if (values.size() >= MAX_TILE_TAG_VALUES) throw new IOException(DENSITY_ERROR);
                    values.add(value(layer.bytes()));
                    break;
                case 5: extent = (int) layer.uint32(); break;
                case 15: version = (int) layer.uint32(); break;
                default: layer.skip();
            }
        }
        if (version != 2 || extent <= 0 || extent > MAX_TILE_EXTENT) throw new IOException(INVALID_TILE);
        Envelope tileEnvelope = new Envelope(0, extent, 0, extent);
        Geometry tileClip = GF.toGeometry(tileEnvelope);
        TileProjection projection = new TileProjection(tile, extent);
        Envelope target = new Envelope(projection.x(query.getMinX()), projection.x(query.getMaxX()),
            projection.y(query.getMinY()), projection.y(query.getMaxY()));
        if (!tileEnvelope.intersects(target)) return;
        target = target.intersection(tileEnvelope);
        for (Message feature : features) {
            checkInterrupted();
            Building building = decodeFeature(feature, keys, values, projection, tileClip, target, budget);
            if (building == null) continue;
            if (buildings.size() >= budget.maxBuildings) throw new IOException(DENSITY_ERROR);
            buildings.add(building);
        }
    }

    private static Object value(Message value) throws IOException {
        Object result = null;
        boolean found = false;
        while (value.hasNext()) {
            int field = value.field();
            if (field >= 1 && field <= 7) {
                if (found) throw new IOException(INVALID_TILE);
                found = true;
            }
            switch (field) {
                case 1: value.bytes(); break;
                case 2: result = Float.intBitsToFloat((int) value.fixed(5, 4)); break;
                case 3: result = Double.longBitsToDouble(value.fixed(1, 8)); break;
                case 4: result = value.integer(); break;
                case 5:
                    long unsigned = value.integer();
                    result = unsigned >= 0 ? unsigned : Double.NaN;
                    break;
                case 6: result = zigzag(value.integer()); break;
                case 7: result = value.integer() != 0; break;
                default: value.skip();
            }
        }
        return result;
    }

    private static Building decodeFeature(Message feature, List<Attribute> keys, List<Object> values,
            TileProjection projection, Geometry tileClip, Envelope target, Budget budget)
            throws IOException {
        int type = 0;
        Packed tags = new Packed(160);
        Packed commands = new Packed(MAX_FEATURE_VERTICES * 2 + MAX_FEATURE_RINGS * 3);
        while (feature.hasNext()) {
            switch (feature.field()) {
                case 2: tags.add(feature.repeatedUint32()); break;
                case 3: type = (int) feature.uint32(); break;
                case 4: commands.add(feature.repeatedUint32()); break;
                default: feature.skip();
            }
        }
        if (type != 3) return null;
        double height = 0, minHeight = 0;
        boolean hidden = false;
        while (tags.hasNext()) {
            long key = tags.next(), value = tags.next();
            if (key >= keys.size() || value >= values.size()) throw new IOException(INVALID_TILE);
            Object property = values.get((int) value);
            switch (keys.get((int) key)) {
                case HEIGHT: height = height(property); break;
                case MIN_HEIGHT: minHeight = height(property); break;
                case HIDE_3D:
                    hidden = Boolean.TRUE.equals(property) || property instanceof Number && ((Number) property).intValue() == 1;
                    break;
                default: break;
            }
        }

        Geometry geometry = polygon(commands, target, budget);
        if (geometry == null || geometry.isEmpty()) return null;
        geometry = OnDeviceSceneEngine.validPolygon(geometry);
        if (!tileClip.getEnvelopeInternal().contains(geometry.getEnvelopeInternal())) {
            // Buffered copies from neighbour tiles must contribute only inside their own tile.
            geometry = OnDeviceSceneEngine.safeIntersection(geometry, tileClip);
        }
        if (geometry.isEmpty()) return null;

        budget.retained(geometry.getNumPoints());
        geometry.apply((CoordinateFilter) point -> {
            point.x = projection.longitude(point.x);
            point.y = projection.latitude(point.y);
        });
        geometry.geometryChanged();
        // Building outlines with independently drawn parts still occupy ground, but cast no shadow.
        return new Building(geometry, hidden ? 0 : height, hidden ? 0 : Math.min(minHeight, height));
    }

    private static double height(Object value) {
        if (!(value instanceof Number)) return 0;
        double meters = ((Number) value).doubleValue();
        return Double.isFinite(meters) ? Math.max(0, Math.min(meters, MAX_HEIGHT_M)) : 0;
    }

    private static Geometry polygon(Packed geometry, Envelope target, Budget budget) throws IOException {
        List<Polygon> polygons = new ArrayList<>();
        List<LinearRing> holes = new ArrayList<>();
        LinearRing shell = null;
        int vertices = 0, rings = 0;
        long x = 0, y = 0;
        while (geometry.hasNext()) {
            checkInterrupted();
            if (++rings > MAX_FEATURE_RINGS) throw new IOException(DENSITY_ERROR);
            if (geometry.next() != 9) throw new IOException(INVALID_TILE); // MoveTo(1)
            x = checkedCoordinate(x + zigzag(geometry.next()));
            y = checkedCoordinate(y + zigzag(geometry.next()));
            long lineTo = geometry.next();
            int count = (int) (lineTo >>> 3);
            if ((lineTo & 7) != 2 || count < 2) throw new IOException(INVALID_TILE);
            if (count + 1 > MAX_RING_VERTICES || count + 1 > MAX_FEATURE_VERTICES - vertices) {
                throw new IOException(DENSITY_ERROR);
            }
            vertices += count + 1;
            budget.decoded(count + 1);
            Coordinate[] ring = new Coordinate[count + 2];
            ring[0] = new Coordinate(x, y);
            long area = 0;
            for (int i = 1; i <= count; i++) {
                if ((i & 63) == 0) checkInterrupted();
                long nextX = checkedCoordinate(x + zigzag(geometry.next()));
                long nextY = checkedCoordinate(y + zigzag(geometry.next()));
                area += x * nextY - nextX * y;
                x = nextX;
                y = nextY;
                ring[i] = new Coordinate(x, y);
            }
            if (geometry.next() != 15) throw new IOException(INVALID_TILE); // ClosePath(1)
            ring[count + 1] = ring[0].copy();
            area += x * (long) ring[0].y - (long) ring[0].x * y;
            if (area == 0) continue;
            LinearRing boundary = GF.createLinearRing(ring);
            // MVT uses screen coordinates, where a clockwise exterior has positive area.
            if (area > 0) {
                appendPolygon(polygons, shell, holes);
                shell = target.intersects(boundary.getEnvelopeInternal()) ? boundary : null;
                holes.clear();
            } else if (shell != null) {
                holes.add(boundary);
            }
        }
        appendPolygon(polygons, shell, holes);
        if (polygons.isEmpty()) return null;
        return polygons.size() == 1 ? polygons.get(0) : GF.createMultiPolygon(polygons.toArray(new Polygon[0]));
    }

    private static void appendPolygon(List<Polygon> polygons, LinearRing shell, List<LinearRing> holes) {
        if (shell != null) polygons.add(GF.createPolygon(shell, holes.toArray(new LinearRing[0])));
    }

    private static long checkedCoordinate(long value) throws IOException {
        if (Math.abs(value) > MAX_COORDINATE) throw new IOException(INVALID_TILE);
        return value;
    }

    private static long zigzag(long value) { return (value >>> 1) ^ -(value & 1); }

    private static final class TileProjection {
        final OfflineBasemapStore.Tile tile;
        final double extent, cells;

        TileProjection(OfflineBasemapStore.Tile tile, int extent) {
            this.tile = tile;
            this.extent = extent;
            this.cells = 1 << tile.z;
        }

        double longitude(double x) { return (tile.x + x / extent) / cells * 360 - 180; }
        double latitude(double y) {
            double row = (tile.y + y / extent) / cells;
            return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * row))));
        }
        double x(double longitude) { return ((longitude + 180) / 360 * cells - tile.x) * extent; }
        double y(double latitude) {
            double rad = Math.toRadians(latitude);
            double row = (1 - Math.log(Math.tan(rad) + 1 / Math.cos(rad)) / Math.PI) / 2;
            return (row * cells - tile.y) * extent;
        }
    }

    private static final class Budget {
        final int maxBuildings;
        int bytesLeft = MAX_TOTAL_BYTES;
        int decodedVertices, retainedVertices;

        Budget(int maxBuildings) { this.maxBuildings = maxBuildings; }

        void decoded(int count) throws IOException {
            decodedVertices += count;
            if (decodedVertices > MAX_DECODED_VERTICES) throw new IOException(DENSITY_ERROR);
        }

        void retained(int count) throws IOException {
            retainedVertices += count;
            if (retainedVertices > MAX_SCENE_VERTICES) throw new IOException(DENSITY_ERROR);
        }
    }

    private static final class Packed {
        final List<Message> segments = new ArrayList<>();
        final int limit;
        int index, read;

        Packed(int limit) { this.limit = limit; }

        void add(Message contents) throws IOException {
            if (!contents.hasNext()) return;
            if (segments.size() >= limit) throw new IOException(DENSITY_ERROR);
            segments.add(contents);
        }

        boolean hasNext() {
            while (index < segments.size() && !segments.get(index).hasNext()) index++;
            return index < segments.size();
        }

        long next() throws IOException {
            if (!hasNext()) throw new IOException(INVALID_TILE);
            if (++read > limit) throw new IOException(DENSITY_ERROR);
            long value = segments.get(index).varint();
            if (value < 0 || value > 0xffffffffL) throw new IOException(INVALID_TILE);
            return value;
        }
    }

    /** A bounded protobuf message view. Child views share the tile's byte array. */
    private static final class Message {
        final byte[] data;
        final int end;
        int position;
        int wire;

        Message(byte[] data, int position, int end) {
            this.data = data;
            this.position = position;
            this.end = end;
        }

        Message copy() { return new Message(data, position, end); }
        boolean hasNext() { return position < end; }

        int field() throws IOException {
            long value = varint();
            long field = value >>> 3;
            if (field < 1 || field > 0x1fff_ffff) throw new IOException(INVALID_TILE);
            wire = (int) (value & 7);
            return (int) field;
        }

        long varint() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                require(1);
                int next = data[position++] & 255;
                if (shift == 63 && next > 1) throw new IOException(INVALID_TILE);
                result |= (long) (next & 127) << shift;
                if ((next & 128) == 0) return result;
            }
            throw new IOException(INVALID_TILE);
        }

        long uint32() throws IOException {
            long value = integer();
            if (value < 0 || value > 0xffffffffL) throw new IOException(INVALID_TILE);
            return value;
        }

        long integer() throws IOException {
            if (wire != 0) throw new IOException(INVALID_TILE);
            return varint();
        }

        long fixed(int expectedWire, int count) throws IOException {
            if (wire != expectedWire) throw new IOException(INVALID_TILE);
            require(count);
            long value = 0;
            for (int i = 0; i < count; i++) value |= (long) (data[position++] & 255) << (i * 8);
            return value;
        }

        Message bytes() throws IOException {
            if (wire != 2) throw new IOException(INVALID_TILE);
            long length = varint();
            if (length < 0 || length > end - position) throw new IOException(INVALID_TILE);
            int start = position;
            position += (int) length;
            return new Message(data, start, position);
        }

        Message repeatedUint32() throws IOException {
            if (wire == 2) return bytes();
            int start = position;
            uint32();
            return new Message(data, start, position);
        }

        boolean equalsAscii(String value) {
            if (end - position != value.length()) return false;
            for (int i = 0; i < value.length(); i++) if (data[position + i] != value.charAt(i)) return false;
            return true;
        }

        void skip() throws IOException {
            switch (wire) {
                case 0: varint(); break;
                case 1: require(8); position += 8; break;
                case 2: bytes(); break;
                case 5: require(4); position += 4; break;
                default: throw new IOException(INVALID_TILE);
            }
        }

        private void require(int length) throws IOException {
            if (end - position < length) throw new IOException(INVALID_TILE);
        }
    }
}
