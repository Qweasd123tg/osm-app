package app.sloi.map;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static app.sloi.map.NativeOutdoorWindField.Reading;
import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeOutdoorWindSolver.Sample;
import static app.sloi.map.NativeWindPanel.Level;

/** Values and directions from the same pressure projection as the street map.
 * The chart compares absolute speeds. Colours compare against unobstructed
 * flow at each individual height, not against the wind at ground level. */
final class NativeWindProfile {
    private static final String[] HEIGHTS = new String[NativeOutdoorWindSolver.LEVEL_COUNT];
    static {
        for (int i = 0; i < HEIGHTS.length; i++) {
            HEIGHTS[i] = BigDecimal.valueOf(NativeOutdoorWindSolver.height(i))
                .stripTrailingZeros().toPlainString().replace('.', ',') + " м";
        }
    }

    static String height(int level) { return HEIGHTS[level]; }

    private static final List<Level> EMPTY_COLUMN = emptyColumn();
    private static List<Level> emptyColumn() {
        List<Level> rows = new ArrayList<>(HEIGHTS.length);
        for (int i = HEIGHTS.length-1; i >= 0; i--)
            rows.add(new Level(HEIGHTS[i], "Нет данных", Double.NaN, 1, -1));
        return Collections.unmodifiableList(rows);
    }
    static List<Level> unavailable() { return EMPTY_COLUMN; }

    // Retain at most one set of eight rows. Map rotation doesn't change the
    // compass directions in this chart or require any more point queries.
    private NativeOutdoorWindSolver.Field field;
    private double longitude, latitude, speed;
    private List<Level> levels = Collections.emptyList();

    void clear() {
        field = null;
        levels = Collections.emptyList();
    }

    List<Level> at(Result data, Reading conditions, double lon, double lat) {
        if (data == null || conditions == null || conditions.calm()
                || data.from() != conditions.from() || !data.covers(lon, lat)) {
            clear();
            return levels;
        }
        if (field != data.volume() || longitude != lon || latitude != lat || speed != conditions.speed()) {
            field = data.volume();
            longitude = lon;
            latitude = lat;
            speed = conditions.speed();
            levels = rows(data.column(lon, lat), conditions);
        }
        return levels;
    }

    static List<Level> rows(Sample[] column, Reading conditions) {
        if (column == null || column.length != HEIGHTS.length || conditions == null || conditions.calm())
            return Collections.emptyList();
        // Use one scale for ordinary point-to-point comparisons. Leave a
        // little headroom above the highest reference wind. An exceptionally
        // fast local jet extends the scale instead of being clipped.
        double max = 1.12 * NativeOutdoorWindSolver.ambientRatio(column.length-1);
        for (Sample value : column) {
            if (value != null && !value.blocked() && Double.isFinite(value.ratio()))
                max = Math.max(max, value.ratio());
        }
        List<Level> result = new ArrayList<>(column.length);
        for (int i = column.length-1; i >= 0; i--) {
            Sample value = column[i];
            if (value == null || value.blocked() || !Double.isFinite(value.ratio()) || value.ratio() < 0) {
                result.add(new Level(HEIGHTS[i], value != null && value.blocked() ? "Здание" : "Нет данных",
                    Double.NaN, 1, -1));
                continue;
            }
            double r = value.ratio();
            double local = conditions.atPedestrianHeight(r);
            double open = NativeOutdoorWindSolver.ambientRatio(i);
            double relative = r / open;
            double bearing = local >= .10 && relative > NativeOutdoorWindField.STILL
                ? NativeOutdoorWindField.towards(value) : Double.NaN;
            result.add(new Level(HEIGHTS[i], NativeWindProbe.number(local) + " м/с", bearing,
                NativeOutdoorWindField.band(relative), r / max, open / max,
                NativeWindProbe.number(conditions.atPedestrianHeight(open)) + " м/с"));
        }
        return Collections.unmodifiableList(result);
    }
}
