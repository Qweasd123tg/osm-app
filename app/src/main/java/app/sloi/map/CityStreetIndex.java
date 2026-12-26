package app.sloi.map;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;

import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKBReader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Immutable local XYZ source. Only the builder needs the original BBBike GeoPackage. */
final class CityStreetIndex {
    interface Progress { void update(long scanned, long total) throws IOException; }
    interface WaterAsset { InputStream open() throws IOException; }

    static final int OVERVIEW_ZOOM = 10;
    private static final int GRID = 1 << 14;
    private static final double TILE_PAD = 10.0 / 512;
    private static final int MAX_BLOB = 512 * 1024;
    private static final int MAX_ROWS = 4_000_000;
    private static final long MAX_BYTES = 120L * 1024 * 1024;
    private static final int E7 = 10_000_000;
    private static final int ID_SHIFT = 22; // low bits fit MAX_ROWS, high bits order by minZoom
    private static final String LINES = "highway IS NOT NULL OR waterway IS NOT NULL";
    private static final String AREA = "CASE WHEN \"natural\"='water' OR landuse IN ('reservoir','basin')"
            + " OR instr(other_tags,'\"waterway\"=>\"riverbank\"')>0 THEN 'water'"
            + " WHEN leisure IN ('park','garden','nature_reserve') THEN 'park'"
            + " WHEN \"natural\"='wood' OR landuse='forest' THEN 'wood'"
            + " WHEN \"natural\"='grassland' OR landuse IN ('grass','meadow') THEN 'grass' END";
    private static final String AREAS = "building IS NULL AND (" + AREA + ") IS NOT NULL";

    enum Layer {
        LINE("lines", "substr(highway,1,40),substr(waterway,1,40)", LINES),
        POLYGON("multipolygons", AREA + ",NULL", AREAS),
        PLACE("points", "place,NULL", "place IN ('city','town','village','suburb','neighbourhood')"
                + " AND name IS NOT NULL AND length(trim(name))>0");

        final String table, columns, where;

        Layer(String table, String columns, String where) {
            this.table = table;
            this.columns = columns;
            this.where = where;
        }
    }

    private CityStreetIndex() {}

    private static SQLiteDatabase readOnly(File file) {
        // Android's default corruption handler can delete the user's file even on read.
        return SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY, db -> {});
    }

    static long build(OfflinePlaceStore.Source source, File temporary, Progress progress) throws IOException {
        return build(source, temporary, progress, null);
    }

    static long build(OfflinePlaceStore.Source source, File temporary, Progress progress, WaterAsset water) throws IOException {
        if (!source.unchanged() || temporary.length() != 0) throw new IOException("Недоступен пакет улиц или временный файл");
        try (SQLiteDatabase input = readOnly(source.file)) {
            Layer[] layers = hasPlaces(input) ? Layer.values() : new Layer[]{Layer.LINE, Layer.POLYGON};
            long total = 0;
            for (Layer layer : layers) total += count(input, layer);
            if (total > MAX_ROWS) throw new IOException("Слишком много объектов на карте города");
            if (progress != null) progress.update(0, total);
            try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(temporary, null)) {
                db.disableWriteAheadLogging();
                try (Cursor mode = db.rawQuery("PRAGMA journal_mode=DELETE", null)) { mode.moveToFirst(); }
                db.execSQL("CREATE TABLE features(id INTEGER PRIMARY KEY,kind TEXT,name TEXT,"
                        + "west INTEGER,east INTEGER,south INTEGER,north INTEGER,geom BLOB)");
                db.execSQL("CREATE TABLE cells(cell INTEGER,id INTEGER,PRIMARY KEY(cell,id)) WITHOUT ROWID");
                long scanned = 0, indexed = 0;
                db.beginTransaction();
                try (SQLiteStatement feature = db.compileStatement("INSERT INTO features VALUES(?,?,?,?,?,?,?,?)");
                     SQLiteStatement link = db.compileStatement("INSERT INTO cells VALUES(?,?)")) {
                    for (Layer layer : layers) {
                        // Keyset pagination prevents Android CursorWindow refills from replaying the whole city.
                        String query = "SELECT rowid,substr(name,1,160)," + layer.columns
                                + ",CASE WHEN length(geom)<=" + MAX_BLOB + " THEN geom END FROM "
                                + layer.table + " WHERE rowid>? AND (" + layer.where + ") ORDER BY rowid LIMIT 2000";
                        long last = Long.MIN_VALUE;
                        int rows;
                        do {
                            rows = 0;
                            try (Cursor cursor = input.rawQuery(query, new String[]{Long.toString(last)})) {
                                while (cursor.moveToNext()) {
                                    last = cursor.getLong(0);
                                    rows++;
                                    if (++scanned > MAX_ROWS) throw new IOException("Слишком много объектов на карте города");
                                    if (insert(cursor, layer, scanned, feature, link)) indexed++;
                                }
                            }
                            if (temporary.length() > MAX_BYTES) throw new IOException("Индекс улиц слишком большой");
                            if (rows != 0 && progress != null) progress.update(scanned, total);
                        } while (rows == 2000);
                    }
                    if (!source.unchanged() || scanned != total) throw new IOException("Пакет города изменён");
                    if (CityPackStore.ID.equals(source.id)) {
                        if (water != null && !hasWater(db, new Coordinate(30.31686, 59.94566),
                                new Coordinate(30.32760, 59.94862), new Coordinate(30.34953, 59.95200))) {
                            indexed += insertWater(feature, link, 0, "Нева", readWater(water));
                        }
                        if (!hasWater(db, new Coordinate(30.12305, 59.92857))) {
                            indexed += insertWater(feature, link, MAX_ROWS + 1L, "Финский залив",
                                    CityCoastline.gulf(input, source.bounds));
                        }
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
                if (temporary.length() > MAX_BYTES) throw new IOException("Индекс улиц слишком большой");
                return indexed;
            }
        } catch (RuntimeException error) {
            throw new IOException("Не удалось создать индекс улиц", error);
        }
    }

    // Some OGR exports omit the optional place tag or the entire point layer.
    private static boolean hasPlaces(SQLiteDatabase input) {
        if (!wgs84(input, "points")) return false;
        boolean place = false, name = false, geom = false;
        try (Cursor c = input.rawQuery("PRAGMA table_info(points)", null)) {
            while (c.moveToNext()) {
                String column = c.getString(1);
                place |= "place".equalsIgnoreCase(column);
                name |= "name".equalsIgnoreCase(column);
                geom |= "geom".equalsIgnoreCase(column);
            }
        }
        return place && name && geom;
    }

    private static boolean wgs84(SQLiteDatabase input, String table) {
        try (Cursor c = input.rawQuery("SELECT srs_id FROM gpkg_geometry_columns WHERE table_name=? AND column_name='geom'",
                new String[]{table})) {
            return c.moveToFirst() && c.getInt(0) == 4326;
        }
    }

    private static long count(SQLiteDatabase input, Layer layer) throws IOException {
        if (layer != Layer.PLACE && !wgs84(input, layer.table))
            throw new IOException("Слой " + layer.table + " должен использовать WGS84");
        try (SQLiteStatement count = input.compileStatement("SELECT count(*) FROM " + layer.table + " WHERE " + layer.where)) {
            return count.simpleQueryForLong();
        }
    }

    // The BBBike cut can lose relation 2599821, which extends past its eastern edge.
    // Prefer the current package even if the river has been split or renamed.
    private static boolean hasWater(SQLiteDatabase db, Coordinate... sample) {
        WKBReader reader = new WKBReader();
        GeometryFactory factory = new GeometryFactory();
        for (Coordinate coordinate : sample) {
            int x = Bounds.cell((coordinate.x + 180) / 360);
            int y = Bounds.cell(Bounds.mercator(coordinate.y));
            try (Cursor rows = db.rawQuery("SELECT geom FROM features WHERE kind='water' AND id IN "
                    + "(SELECT id FROM cells WHERE cell=?)", new String[]{Integer.toString(y * GRID + x)})) {
                while (rows.moveToNext()) {
                    try {
                        if (reader.read(rows.getBlob(0)).covers(factory.createPoint(coordinate))) return true;
                    } catch (ParseException | IllegalArgumentException ignored) { /* skip an unusable ring */ }
                }
            }
        }
        return false;
    }

    // Source ordinals are 1..MAX_ROWS. Reserve both neighbouring values for
    // water features missing from the original polygon layer.
    private static int insertWater(SQLiteStatement feature, SQLiteStatement link, long ordinal, String name, byte[] blob) {
        Shape shape = inspect(blob, Layer.POLYGON);
        if (shape == null) return 0;
        store(feature, link, ordinal, 8, "water", name, blob, shape);
        return 1;
    }

    static byte[] readWater(WaterAsset asset) {
        try (InputStream in = asset.open(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (out.size() + n > MAX_BLOB) return null;
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } catch (IOException unavailable) { return null; }
    }

    private static boolean insert(Cursor row, Layer layer, long ordinal, SQLiteStatement feature, SQLiteStatement link) {
        if (row.isNull(4)) return false;
        String kind = row.isNull(2) ? "" : row.getString(2);
        int zoom = 8;
        if (layer == Layer.LINE) {
            zoom = CityTileEncoder.roadMinZoom(kind);
            if (zoom > 14 && !row.isNull(3)) {
                kind = row.getString(3);
                zoom = CityTileEncoder.waterwayMinZoom(kind);
            }
            if (zoom > 14) return false;
        }
        byte[] blob = row.getBlob(4);
        Shape shape = inspect(blob, layer);
        if (shape == null) return false;
        if (layer == Layer.POLYGON) zoom = areaZoom(kind, shape.squareMeters());
        if (layer == Layer.PLACE) zoom = CityTileEncoder.placeMinZoom(kind);
        if (zoom > 14) return false;
        store(feature, link, ordinal, zoom, kind, row.isNull(1) ? "" : row.getString(1), blob, shape);
        return true;
    }

    private static void store(SQLiteStatement feature, SQLiteStatement link, long ordinal, int zoom,
                              String kind, String name, byte[] blob, Shape shape) {
        long id = ((long) zoom << ID_SHIFT) | ordinal;
        feature.bindLong(1, id);
        feature.bindString(2, kind);
        feature.bindString(3, name);
        feature.bindLong(4, (long) Math.floor(shape.west * E7));
        feature.bindLong(5, (long) Math.ceil(shape.east * E7));
        feature.bindLong(6, (long) Math.floor(shape.south * E7));
        feature.bindLong(7, (long) Math.ceil(shape.north * E7));
        feature.bindBlob(8, Arrays.copyOfRange(blob, shape.offset, blob.length));
        feature.execute();
        link.bindLong(2, id);
        for (int y = shape.top; y <= shape.bottom; y++) {
            for (int x = shape.left; x <= shape.right; x++) {
                link.bindLong(1, y * GRID + x);
                link.execute();
            }
        }
    }

    static int areaZoom(String kind, double meters) {
        if ("water".equals(kind)) return 8;
        if ("grass".equals(kind)) return meters >= 50_000 ? 12 : meters >= 2_000 ? 14 : 15;
        if (meters >= 100_000) return "park".equals(kind) ? 8 : 10;
        return meters >= 10_000 ? 11 : meters >= 1_000 ? 12 : 14;
    }

    static class Bounds {
        double west = 180, east = -180, south = 90, north = -90;
        int left, right, top, bottom;

        void grid(double pad) {
            left = cell((west + 180) / 360 - pad);
            right = cell((east + 180) / 360 + pad);
            top = cell(mercator(north) - pad);
            bottom = cell(mercator(south) + pad);
        }

        private static int cell(double fraction) {
            return Math.max(0, Math.min(GRID - 1, (int) Math.floor(fraction * GRID)));
        }

        private static double mercator(double latitude) {
            return 0.5 - Math.log(Math.tan(Math.PI / 4 + Math.toRadians(latitude) / 2)) / (2 * Math.PI);
        }
    }

    // Accept only flat 2D OGR points, lines and (multi)polygons. Validate counts before
    // JTS can allocate from them, and compute real bounds even if the GP envelope is stale.
    static final class Shape extends Bounds {
        int offset;
        double areaDegrees;

        double squareMeters() {
            return areaDegrees * 111320 * 111320 * Math.cos(Math.toRadians((north + south) / 2));
        }

        private boolean polygon(ByteBuffer data) {
            int rings = data.getInt();
            if (rings < 1 || rings > data.remaining() / 68) return false;
            for (int i = 0; i < rings; i++) if (!points(data, i == 0 ? 1 : -1)) return false;
            return true;
        }

        private boolean points(ByteBuffer data, int sign) {
            int n = data.getInt();
            if (n < (sign == 0 ? 2 : 4) || n > data.remaining() / 16) return false;
            double x0 = 0, y0 = 0, dx = 0, dy = 0, twiceArea = 0;
            for (int i = 0; i < n; i++) {
                double x = data.getDouble(), y = data.getDouble();
                if (!(Math.abs(x) <= 180 && Math.abs(y) <= 85.051129)) return false;
                west = Math.min(west, x); east = Math.max(east, x);
                south = Math.min(south, y); north = Math.max(north, y);
                if (sign != 0) {
                    if (i == 0) { x0 = x; y0 = y; }
                    twiceArea += dx * (y - y0) - dy * (x - x0);
                    dx = x - x0; dy = y - y0;
                }
            }
            areaDegrees += sign * Math.abs(twiceArea) / 2;
            return dx == 0 && dy == 0;
        }
    }

    static int type(ByteBuffer data) {
        int order = data.get();
        if (order != 0 && order != 1) return -1;
        return data.order(order == 1 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN).getInt();
    }

    static Shape inspect(byte[] blob, Layer layer) {
        if (blob == null) return null;
        try {
            Shape shape = new Shape();
            shape.offset = CityPackStore.geoPackageWkbOffset(blob);
            ByteBuffer data = ByteBuffer.wrap(blob);
            if (blob.length > MAX_BLOB || (blob[3] & 0xf0) != 0
                    || data.order((blob[3] & 1) == 1 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN).getInt(4) != 4326) return null;
            data.position(shape.offset);
            int type = type(data);
            if (layer == Layer.PLACE) {
                if (type != 1) return null;
                shape.west = shape.east = data.getDouble();
                shape.south = shape.north = data.getDouble();
                if (!(Math.abs(shape.west) <= 180 && Math.abs(shape.south) <= 85.051129)) return null;
            } else if (layer == Layer.LINE) {
                if (type != 2 || !shape.points(data, 0)) return null;
            } else if (type == 3) {
                if (!shape.polygon(data)) return null;
            } else if (type == 6) {
                int count = data.getInt();
                if (count < 1 || count > data.remaining() / 77) return null;
                for (int i = 0; i < count; i++) if (type(data) != 3 || !shape.polygon(data)) return null;
            } else return null;
            if (data.hasRemaining() || (layer == Layer.POLYGON && shape.areaDegrees <= 0)) return null;
            // Include adjacent z14 tiles within the line buffer once, at build time.
            // This lets the most detailed views seek a single cell rather than nine.
            shape.grid(TILE_PAD / GRID);
            if ((shape.right - shape.left + 1) * (shape.bottom - shape.top + 1) > 4096) return null;
            return shape;
        } catch (IOException | BufferUnderflowException invalid) {
            return null;
        }
    }

    static Bounds bounds(int z, int x, int y) throws IOException {
        if (z < 8 || z > 14 || x < 0 || y < 0 || x >= (1 << z) || y >= (1 << z))
            throw new IOException("Некорректные координаты тайла");
        Bounds b = new Bounds();
        double size = 1 << z, pad = TILE_PAD;
        b.west = (x - pad) / size * 360 - 180;
        b.east = (x + 1 + pad) / size * 360 - 180;
        b.north = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * (y - pad) / size))));
        b.south = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * (y + 1 + pad) / size))));
        if (z == 14) {
            b.left = b.right = x;
            b.top = b.bottom = y;
        } else b.grid(0);
        return b;
    }

    private static String query(Bounds b, int z, boolean overview) {
        // Use the existing minZoom-ordered index, including tertiary at z11.
        // Filter before materializing blobs so polygons never reach the preview.
        int detail = overview ? CityTileEncoder.roadMinZoom("tertiary") : z;
        String columns = overview ? "id,kind,NULL,geom" : "id,kind,name,geom";
        String roads = overview ? " AND kind IN ('motorway','trunk','primary','secondary','tertiary')" : "";
        int idLimit = (detail + 1) << ID_SHIFT;
        String visible = roads + " AND west<=" + (long) Math.ceil(b.east * E7) + " AND east>=" + (long) Math.floor(b.west * E7)
                + " AND south<=" + (long) Math.ceil(b.north * E7) + " AND north>=" + (long) Math.floor(b.south * E7)
                + " AND length(geom)<=" + MAX_BLOB;
        // At street detail the padded index already holds every link for
        // this one cell, each exactly once. Stream its primary-key range
        // directly in minZoom order instead of collecting IDs in an IN list.
        if (b.left == b.right && b.top == b.bottom) {
            return "SELECT features." + columns + " FROM cells CROSS JOIN features"
                    + " WHERE cells.cell=" + (b.top * GRID + b.left) + " AND cells.id<" + idLimit
                    + " AND features.id=cells.id" + visible + " ORDER BY cells.id LIMIT 20000";
        }
        // Each cell is a bounded (cell,id) seek. IN eliminates duplicates and probes
        // features by primary key, in minZoom order without sorting geometry blobs.
        return "WITH RECURSIVE xs(x) AS (VALUES(" + b.left + ") UNION ALL SELECT x+1 FROM xs WHERE x<" + b.right
                + "),ys(y) AS (VALUES(" + b.top + ") UNION ALL SELECT y+1 FROM ys WHERE y<" + b.bottom
                + ") SELECT " + columns + " FROM features WHERE id IN (SELECT cells.id FROM xs CROSS JOIN ys"
                + " CROSS JOIN cells WHERE cells.cell=y*" + GRID + "+x AND cells.id<" + idLimit
                + ")" + visible + " ORDER BY id LIMIT 20000";
    }

    static byte[] tile(File index, int z, int x, int y, boolean overview) throws IOException {
        if (overview && z != OVERVIEW_ZOOM) throw new IOException("Некорректный масштаб обзора");
        Bounds bounds = bounds(z, x, y);
        CityTileEncoder encoder = new CityTileEncoder(z, x, y);
        WKBReader reader = overview ? null : new WKBReader();
        int remaining = 6 * 1024 * 1024;
        try (SQLiteDatabase db = readOnly(index);
             Cursor rows = db.rawQuery(query(bounds, z, overview), null)) {
            while (rows.moveToNext()) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Запрос тайла отменён");
                byte[] wkb = rows.getBlob(3);
                if ((remaining -= wkb.length) < 0) break;
                long id = rows.getLong(0);
                String kind = rows.getString(1);
                if (overview) {
                    encoder.addOverviewRoad(id, kind, wkb);
                    continue;
                }
                String name = rows.getString(2);
                if (encoder.addIndexedLine(id, kind, name, wkb)) continue;
                Geometry geometry = reader.read(wkb);
                if (geometry.getDimension() == 0) encoder.addPlace(id, kind, name, geometry);
                else if (geometry.getDimension() == 2) encoder.addArea(id, kind, name, geometry);
                else if (CityTileEncoder.roadMinZoom(kind) <= z) encoder.addRoad(id, kind, name, geometry);
                else encoder.addWaterway(id, kind, name, geometry);
            }
            return encoder.finish();
        } catch (ParseException | RuntimeException error) {
            throw new IOException("Не удалось прочитать локальный тайл", error);
        }
    }
}
