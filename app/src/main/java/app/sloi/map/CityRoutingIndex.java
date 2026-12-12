package app.sloi.map;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Offline walking and cycling graph from the OGR/BBBike WGS84 extract. */
final class CityRoutingIndex {
    interface Progress { void update(long current, long total) throws IOException; }

    private static final int PAGE = 2000;
    private static final int MAX_LINES = 2_000_000, MAX_BARRIERS = 200_000;
    private static final int E7 = 10_000_000;
    private static final int WALK = 1, CYCLE = 2;
    private static final String BARRIERS = "points WHERE barrier IS NOT NULL";
    private static final String RESTRICTIONS = "points WHERE (barrier IS NOT NULL OR (highway IS NOT NULL"
            + " AND (instr(other_tags,'\"access') OR instr(other_tags,'\"foot') OR instr(other_tags,'\"bicycle')"
            + " OR instr(other_tags,'\"vehicle'))))";
    private static final String LINES = "lines WHERE highway IS NOT NULL";

    private static final String TIME = "0?([1-6]):([0-5][0-9])";
    private static final String WINDOW = TIME + "-" + TIME;
    private static final Pattern DRAW_SCHEDULE = Pattern.compile(
            "no @ \\(Apr-Nov " + WINDOW + "(?:, ?" + WINDOW + ")?\\)");

    private CityRoutingIndex() {}

    static int build(OfflinePlaceStore.Source source, File temporary, Progress progress) throws IOException {
        check(source);
        if (temporary.length() != 0) throw new IOException("Файл графа уже занят");
        // Never allow the default corruption handler to delete the source package.
        try (SQLiteDatabase input = SQLiteDatabase.openDatabase(source.file.getPath(), null,
                SQLiteDatabase.OPEN_READONLY, db -> {})) {
            if (!wgs84(input, "lines")) throw new IOException("Для маршрутов нужен слой lines в WGS84");
            String pointLayer = pointLayer(input);
            int points = pointLayer == null ? 0 : count(input, pointLayer, MAX_BARRIERS);
            check(source);
            int lines = count(input, LINES, MAX_LINES);
            int total = points + lines;
            if (progress != null) progress.update(0, total);
            Barriers barriers = new Barriers(points);
            if (points > 0) scan(input, source, progress, total, 0, points, pointLayer, barriers, null);
            barriers.sort();
            check(source);
            try (StreetGraph.Builder builder = new StreetGraph.Builder(temporary)) {
                scan(input, source, progress, total, points, lines, LINES, barriers, builder);
                check(source);
                int result = builder.finish();
                check(source);
                if (progress != null) progress.update(total, total);
                return result;
            }
        } catch (RuntimeException e) {
            throw new IOException("Не удалось построить граф маршрутов", e);
        }
    }

    private static void check(OfflinePlaceStore.Source source) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Построение графа отменено");
        if (!source.unchanged()) throw new IOException("Пакет города изменён");
    }

    private static boolean wgs84(SQLiteDatabase db, String table) {
        try (Cursor c = db.rawQuery("SELECT srs_id FROM gpkg_geometry_columns WHERE table_name=? AND column_name='geom'",
                new String[]{table})) {
            return c.moveToFirst() && c.getInt(0) == 4326;
        }
    }

    private static String pointLayer(SQLiteDatabase db) throws IOException {
        boolean barrier = false, highway = false;
        try (Cursor c = db.rawQuery("PRAGMA table_info(points)", null)) {
            while (c.moveToNext()) {
                barrier |= "barrier".equalsIgnoreCase(c.getString(1));
                highway |= "highway".equalsIgnoreCase(c.getString(1));
            }
        }
        if (!barrier) return null;
        if (!wgs84(db, "points")) throw new IOException("Для барьеров нужен слой points в WGS84");
        return highway ? RESTRICTIONS : BARRIERS;
    }

    private static int count(SQLiteDatabase db, String layer, int max) throws IOException {
        try (SQLiteStatement stmt = db.compileStatement("SELECT count(*) FROM " + layer)) {
            long n = stmt.simpleQueryForLong();
            if (n > max) throw new IOException("Слишком много объектов для графа маршрутов");
            return (int) n;
        }
    }

    private static void scan(SQLiteDatabase db, OfflinePlaceStore.Source source, Progress progress,
                             int total, int start, int expected, String layer, Barriers barriers, StreetGraph.Builder builder)
            throws IOException {
        boolean points = builder == null;
        // Never truncate a restriction. Bound each CursorWindow row before requesting tags or geometry.
        String sql = "SELECT rowid,substr(" + (points ? "barrier" : "highway") + ",1,64),"
                + "CASE WHEN length(CAST(other_tags AS BLOB))<=16384 THEN other_tags WHEN other_tags IS NULL THEN '' END,"
                + "CASE WHEN length(geom)<=524288 THEN geom END FROM " + layer
                + " AND rowid>? ORDER BY rowid LIMIT " + PAGE;
        long last = Long.MIN_VALUE;
        int scanned = 0, rows;
        do {
            check(source);
            rows = 0;
            try (Cursor c = db.rawQuery(sql, new String[]{Long.toString(last)})) {
                while (c.moveToNext()) {
                    last = c.getLong(0);
                    rows++;
                    if (++scanned > expected) throw new IOException("Пакет города изменён");
                    if (c.isNull(2) || c.isNull(3)) throw new IOException("Некорректные данные для графа");
                    String kind = c.isNull(1) ? "" : c.getString(1);
                    Map<String, String> tags = CityPackStore.parseHstore(c.getString(2));
                    if (points) {
                        int mask = blocked(kind, tags);
                        if (mask != 0) barriers.add(c.getBlob(3), mask);
                    } else {
                        Costs costs = costs(kind, tags);
                        if (costs != null) addLine(c.getBlob(3), costs, source.bounds, barriers, builder);
                    }
                }
            }
            if (progress != null && rows > 0 && start + scanned < total) progress.update(start + scanned, total);
        } while (rows == PAGE);
        if (scanned != expected) throw new IOException("Пакет города изменён");
    }

    // Sorted primitive keys keep the point layer bounded at 16 bytes per barrier.
    static final class Barriers {
        private final long[] walking, cycling;
        private int walkers, riders;

        Barriers(int count) {
            walking = new long[count];
            cycling = new long[count];
        }

        private static long key(int lon, int lat) { return ((long) lon << 32) | (lat & 0xffffffffL); }

        void add(byte[] blob, int mask) throws IOException {
            CityStreetIndex.Shape point = CityStreetIndex.inspect(blob, CityStreetIndex.Layer.PLACE);
            if (point == null) throw new IOException("Некорректная точка барьера");
            long k = key(e7(point.west), e7(point.south));
            if ((mask & WALK) != 0) walking[walkers++] = k;
            if ((mask & CYCLE) != 0) cycling[riders++] = k;
        }

        void sort() {
            Arrays.sort(walking, 0, walkers);
            Arrays.sort(cycling, 0, riders);
        }

        int mask(int lon, int lat) {
            long k = key(lon, lat);
            return (Arrays.binarySearch(walking, 0, walkers, k) >= 0 ? WALK : 0)
                    | (Arrays.binarySearch(cycling, 0, riders, k) >= 0 ? CYCLE : 0);
        }
    }

    private static int e7(double coordinate) { return (int) Math.round(coordinate * E7); }

    static void addLine(byte[] blob, Costs costs, CityPackStore.Bbox bounds, Barriers barriers,
                        StreetGraph.Builder builder) throws IOException {
        // Validate the complete 2D line before emitting its first edge. No JTS objects per vertex.
        CityStreetIndex.Shape line = CityStreetIndex.inspect(blob, CityStreetIndex.Layer.LINE);
        if (line == null) return;
        ByteBuffer data = ByteBuffer.wrap(blob).order(blob[line.offset] == 1
                ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        data.position(line.offset + 9);
        int ax = 0, ay = 0, previous = WALK | CYCLE;
        while (data.hasRemaining()) {
            double lon = data.getDouble(), lat = data.getDouble();
            int bx = e7(lon), by = e7(lat);
            int current = lon < bounds.west || lon > bounds.east || lat < bounds.south || lat > bounds.north
                    ? WALK | CYCLE : barriers.mask(bx, by);
            // Only consecutive original vertices. Never bridge across a barrier, an omitted
            // vertex or the edge of the extract, or create a junction at a planar crossing.
            int blocked = previous | current;
            if (blocked != (WALK | CYCLE) && (ax != bx || ay != by)) {
                builder.addSegment(ax, ay, bx, by,
                        (blocked & WALK) == 0 ? costs.walkForward : 0,
                        (blocked & WALK) == 0 ? costs.walkBackward : 0,
                        (blocked & CYCLE) == 0 ? costs.cycleForward : 0,
                        (blocked & CYCLE) == 0 ? costs.cycleBackward : 0, costs.drawbridge);
            }
            ax = bx;
            ay = by;
            previous = current;
        }
    }

    private static boolean publicAccess(String value) {
        return "yes".equals(value) || "designated".equals(value) || "permissive".equals(value)
                || "official".equals(value);
    }

    // General conditional access is checked separately for ways and points.
    private static boolean allowed(Map<String, String> tags, boolean bike, boolean forward) {
        String mode = bike ? "bicycle" : "foot";
        if (tags.containsKey(bike ? "bicycle:conditional" : "foot:conditional")
                || (bike && tags.containsKey("vehicle:conditional"))) return false;
        String value = tags.get(bike ? (forward ? "bicycle:forward" : "bicycle:backward")
                : (forward ? "foot:forward" : "foot:backward"));
        if (value == null) value = tags.get(mode);
        if (bike && value == null) value = tags.get(forward ? "vehicle:forward" : "vehicle:backward");
        if (bike && value == null) value = tags.get("vehicle");
        if (value == null) value = tags.get(forward ? "access:forward" : "access:backward");
        if (value == null) value = tags.get("access");
        return value == null || publicAccess(value);
    }

    static int blocked(String barrier, Map<String, String> tags) {
        if (active(tags, "locked") || tags.containsKey("access:conditional") || restrictedHours(tags)) return WALK | CYCLE;
        // A point has no reliable upstream direction in this export.
        boolean walk = allowed(tags, false, true) && allowed(tags, false, false);
        boolean cycle = allowed(tags, true, true) && allowed(tags, true, false);
        switch (barrier) {
            case "wall", "fence", "ditch", "moat", "guard_rail", "retaining_wall", "debris", "jersey_barrier", "yes" -> {
                walk &= publicAccess(tags.get("foot"));
                cycle &= publicAccess(tags.get("bicycle"));
            }
            case "turnstile", "full-height_turnstile", "stile", "kissing_gate", "cycle_barrier" ->
                    cycle &= publicAccess(tags.get("bicycle"));
        }
        return (walk ? 0 : WALK) | (cycle ? 0 : CYCLE);
    }

    record Costs(int walkForward, int walkBackward, int cycleForward, int cycleBackward, boolean drawbridge) {}

    // The router can conservatively close the entire 01:00–06:00 window. Accept only
    // one or two ordered intervals fully inside it, as tagged on the Neva crossings.
    private static boolean drawSchedule(String bridge, String conditional) {
        if (!"yes".equals(bridge) && !"movable".equals(bridge)) return false;
        Matcher match = DRAW_SCHEDULE.matcher(conditional);
        if (!match.matches()) return false;
        int previous = 59;
        for (int group = 1; group <= match.groupCount() && match.start(group) >= 0; group += 2) {
            int minutes = Integer.parseInt(match.group(group)) * 60 + Integer.parseInt(match.group(group + 1));
            if (minutes <= previous || minutes > 360) return false;
            previous = minutes;
        }
        return true;
    }

    private static boolean active(Map<String, String> tags, String key) {
        return tags.containsKey(key) && !"no".equals(tags.get(key));
    }

    // A static graph cannot guarantee an arrival inside a gate's opening
    // hours. Keep always-open entrances and route around timed passages.
    private static boolean restrictedHours(Map<String, String> tags) {
        String schedule = tags.get("opening_hours");
        return schedule != null && !"24/7".equals(schedule.trim());
    }

    static Costs costs(String highway, Map<String, String> tags) {
        if (restrictedHours(tags) || active(tags, "construction") || active(tags, "proposed") || active(tags, "area")
                || active(tags, "motorroad") || active(tags, "impassable") || active(tags, "locked")
                || active(tags, "ford") || active(tags, "ice_road") || active(tags, "seasonal")
                || active(tags, "indoor") || active(tags, "conveying") || active(tags, "attraction")
                || "impassable".equals(tags.get("smoothness")) || "construction".equals(tags.get("bridge"))
                || "proposed".equals(tags.get("bridge"))) return null;
        String conditional = tags.get("access:conditional");
        if (conditional != null && !drawSchedule(tags.get("bridge"), conditional)) return null;
        // Deep station passages in the Petersburg extract run underneath unrelated
        // streets. Keep ordinary public underpasses (including layers -1 and -2).
        String layer = tags.get("layer");
        if (("footway".equals(highway) || "steps".equals(highway)) && "yes".equals(tags.get("tunnel"))
                && layer != null && layer.startsWith("-") && !"-1".equals(layer) && !"-2".equals(layer)) return null;
        int walk, cycle;
        switch (highway) {
            case "footway", "pedestrian" -> {
                walk = 100;
                cycle = publicAccess(tags.get("bicycle")) ? 110 : 0;
            }
            case "cycleway" -> {
                walk = publicAccess(tags.get("foot")) ? 105 : 0;
                cycle = 100;
            }
            case "steps" -> { walk = 160; cycle = 0; }
            case "path" -> { walk = 110; cycle = 145; }
            case "track" -> { walk = 135; cycle = 155; }
            case "living_street" -> { walk = 110; cycle = 110; }
            case "residential", "unclassified" -> { walk = 135; cycle = 120; }
            case "service" -> { walk = 125; cycle = 130; }
            case "tertiary", "tertiary_link" -> { walk = 165; cycle = 155; }
            case "secondary", "secondary_link", "primary", "primary_link" -> { walk = 220; cycle = 205; }
            default -> { return null; }
        }
        if (!publicAccess(tags.get("foot")) && ("separate".equals(tags.get("sidewalk"))
                || "separate".equals(tags.get("sidewalk:both")))) walk = 0;
        if (cycle != 0 && ("designated".equals(tags.get("bicycle")) || "lane".equals(tags.get("cycleway"))
                || "lane".equals(tags.get("cycleway:both")))) cycle = 100;
        String foot = tags.get("oneway:foot");
        String bike = tags.get("oneway:bicycle");
        if (bike == null) bike = tags.get("oneway");
        if (bike == null && "roundabout".equals(tags.get("junction"))) bike = "yes";
        if (tags.containsKey("oneway:conditional") || tags.containsKey("oneway:bicycle:conditional")) cycle = 0;
        if (tags.containsKey("oneway:foot:conditional")) walk = 0;
        int wf = direction(walk, foot, tags, false, true);
        int wb = direction(walk, foot, tags, false, false);
        int cf = direction(cycle, bike, tags, true, true);
        int cb = direction(cycle, bike, tags, true, false);
        boolean movable = conditional != null || "movable".equals(tags.get("bridge"))
                || active(tags, "bridge:movable");
        return (wf | wb | cf | cb) == 0 ? null : new Costs(wf, wb, cf, cb, movable);
    }

    private static int direction(int cost, String oneway, Map<String, String> tags, boolean bike, boolean forward) {
        if (cost == 0 || !allowed(tags, bike, forward)) return 0;
        if (oneway == null) return cost;
        return switch (oneway) {
            case "no", "false", "0" -> cost;
            case "yes", "true", "1" -> forward ? cost : 0;
            case "-1" -> forward ? 0 : cost;
            default -> 0; // reversible, alternating or unknown
        };
    }
}
