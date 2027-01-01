package app.sloi.map;

import com.google.gson.JsonElement;
import org.json.JSONObject;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.LineString;
import org.maplibre.geojson.MultiLineString;
import org.maplibre.geojson.Point;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Street-relative measurements and the presentation shared by the wind chip and inspector. */
final class NativeWindProbe {
    private static final double METRES_PER_DEGREE = 111320;
    private static final double ROAD_LIMIT = 30;
    private static final String[] DIRECTIONS = {"С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ"};
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", new Locale("ru"));
    private static final String CREDIT = "Open-Meteo · CC BY 4.0";

    record Road(String name, double lon, double lat, double east, double south) {}

    private NativeWindProbe() {}

    /**
     * Find the closest named street centreline, including a segment crossing the antimeridian.
     * The snapped longitude stays in the query's world copy. South is positive in solver coordinates.
     */
    static Road nearest(double lon, double lat, List<Feature> features) {
        if (!Double.isFinite(lon) || !(Math.abs(lat) <= 85.1) || features == null) return null;
        double mx = METRES_PER_DEGREE * Math.cos(Math.toRadians(lat));
        double bestSquared = ROAD_LIMIT * ROAD_LIMIT;
        Road best = null;

        for (Feature feature : features) {
            if (feature == null) continue;
            String type = stringProperty(feature, "class");
            if (type.equals("rail") || type.equals("transit")) continue;
            String name = stringProperty(feature, "name:ru");
            if (name.isEmpty()) name = stringProperty(feature, "name");
            if (name.isEmpty()) name = stringProperty(feature, "name_ru");
            if (name.isEmpty()) continue;
            if (name.codePointCount(0, name.length()) > 110)
                name = name.substring(0, name.offsetByCodePoints(0, 110));

            List<List<Point>> paths;
            if (feature.geometry() instanceof LineString line) {
                paths = Collections.singletonList(line.coordinates());
            } else if (feature.geometry() instanceof MultiLineString lines) {
                paths = lines.coordinates();
            } else continue;

            for (List<Point> path : paths) {
                for (int i = 1; i < path.size(); i++) {
                    Point a = path.get(i - 1), b = path.get(i);
                    if (!validPoint(a) || !validPoint(b)) continue;
                    double longitudeSpan = wrap(b.longitude() - a.longitude());
                    double start = wrap(a.longitude() + longitudeSpan * .5 - lon) - longitudeSpan * .5;
                    double x = start * mx;
                    double y = (lat - a.latitude()) * METRES_PER_DEGREE;
                    double dx = longitudeSpan * mx;
                    double dy = (a.latitude() - b.latitude()) * METRES_PER_DEGREE;
                    double square = dx * dx + dy * dy;
                    if (!(square >= 1)) continue;
                    double fraction = Math.max(0, Math.min(1, -(x * dx + y * dy) / square));
                    double nearestX = x + dx * fraction, nearestY = y + dy * fraction;
                    double distance = nearestX * nearestX + nearestY * nearestY;
                    if (distance >= bestSquared) continue;
                    double length = Math.sqrt(square);
                    bestSquared = distance;
                    best = new Road(name, lon + nearestX / mx, lat - nearestY / METRES_PER_DEGREE,
                        dx / length, dy / length);
                }
            }
        }
        return best;
    }

    private static boolean validPoint(Point point) {
        return point != null && Double.isFinite(point.longitude()) && Math.abs(point.latitude()) <= 90;
    }

    private static String stringProperty(Feature feature, String name) {
        JsonElement value = feature.properties() == null ? null : feature.getProperty(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
            ? value.getAsString().trim() : "";
    }

    private static double wrap(double degrees) {
        return degrees - 360 * Math.floor((degrees + 180) / 360);
    }

    static NativeWindPanel.Model model(NativeOutdoorWindField.Reading reading,
            NativeOutdoorWindSolver.Sample sample, Road road, boolean manual,
            NativeWindForecast.Snapshot forecast, boolean detail, boolean solving,
            double screenBearing, boolean inspect) {
        return model(reading, sample, road, manual, forecast, detail, solving, screenBearing, inspect, false);
    }

    static NativeWindPanel.Model model(NativeOutdoorWindField.Reading reading,
            NativeOutdoorWindSolver.Sample sample, Road road, boolean manual,
            NativeWindForecast.Snapshot forecast, boolean detail, boolean solving,
            double screenBearing, boolean inspect, boolean unresolved) {
        return model(reading, sample, road, manual, forecast, detail, solving, screenBearing, inspect, unresolved, 0);
    }

    static NativeWindPanel.Model model(NativeOutdoorWindField.Reading reading,
            NativeOutdoorWindSolver.Sample sample, Road road, boolean manual,
            NativeWindForecast.Snapshot forecast, boolean detail, boolean solving,
            double screenBearing, boolean inspect, boolean unresolved, int level) {
        String source = manual ? "Задано вручную" : CREDIT;
        if (!manual && forecast != null && forecast.cached()) source = "Из кэша · " + source;

        if (reading == null) {
            boolean waiting = !manual && forecast != null && forecast.pending();
            String status = waiting ? "Получаем прогноз…" : "Прогноз недоступен";
            return new NativeWindPanel.Model(waiting ? "Ветер…" : "Нет прогноза", "Ветер",
                status, "", source, Double.NaN, 1, Collections.emptyList());
        }

        String chip = amount(reading.speed()) + " · 10 м";
        if (manual) chip = "Вручную · " + chip;
        else if (forecast != null && forecast.cached()) chip += " · кэш";

        String title = detail ? "Ветер в точке" : "Ветер в районе";
        if (detail && road != null) title = road.name();

        String explanation;
        int band = 1;
        // The collapsed chip describes the regional 10m reading.
        double bearing = reading.speed() < .25 ? Double.NaN : reading.towards();
        if (detail && sample != null && sample.blocked()) {
            title = "Здание";
            explanation = "Выберите место на улице";
            if (inspect) bearing = Double.NaN;
        } else if (reading.calm()) {
            explanation = "Штиль";
            band = 0;
        } else if (!detail) {
            explanation = reading.speed() < .25 ? "Очень слабый ветер" : "Приблизьте карту до улицы";
        } else if (solving && sample == null) {
            explanation = "Считаем поток у домов…";
        } else if (unresolved && sample == null) {
            explanation = "Не хватает детализации\nВыберите точку подальше от стен";
            if (inspect) bearing = Double.NaN;
        } else if (sample == null || !Double.isFinite(sample.ratio()) || sample.ratio() < 0) {
            explanation = (reading.speed() < .25 ? "Очень слабый фоновый ветер" : "Только фоновый ветер")
                + "\nНет локальных данных";
        } else {
            double ratio = sample.ratio();
            double speed = reading.atLevel(level, ratio);
            band = NativeOutdoorWindField.band(ratio);
            String local = speed < .10 ? "Почти штиль" : exposure(ratio);
            if (road != null && level == 0 && reading.hasDirection(ratio)) local += alignment(road, sample);
            String height = level == 0 ? "1,75 м" : NativeWindProfile.height(level);
            explanation = (speed < .05 ? "≈ 0" : "≈ " + number(speed)) + " м/с на " + height + "\n" + local;
            if (inspect) {
                bearing = reading.hasDirection(level, ratio)
                    ? NativeOutdoorWindField.towards(sample) : Double.NaN;
            }
        }

        if (Double.isFinite(bearing) && Double.isFinite(screenBearing))
            bearing = NativeOutdoorWindField.normalize(bearing - screenBearing);
        String reference = (manual ? "Задано на 10 м · " : "Прогноз на 10 м · ") + amount(reading.speed());
        if (reading.speed() >= .25) reference += " · " + cardinal(reading.from()) + " → " + cardinal(reading.towards());
        if (Double.isFinite(reading.gust()) && reading.gust() >= 0)
            reference += "\nПорывы до " + amount(reading.gust());

        return new NativeWindPanel.Model(chip, title, explanation, reference, source,
            bearing, band, manual || !inspect ? Collections.emptyList() : hours(forecast));
    }

    private static String exposure(double ratio) {
        if (ratio < .33) return "Намного тише";
        if (ratio < .66) return "Тише";
        if (ratio < 1.14) return "Как на открытом месте";
        if (ratio < 1.4) return "Сильнее";
        return "Намного сильнее";
    }

    private static String alignment(Road road, NativeOutdoorWindSolver.Sample sample) {
        // Either orientation along the road is parallel to the wind.
        double cosine = Math.abs(road.east() * sample.east() + road.south() * sample.south()) / sample.ratio();
        if (!Double.isFinite(cosine)) return "";
        return cosine > .84 ? " · вдоль" : cosine < .5 ? " · поперёк" : " · наискосок";
    }

    private static String cardinal(double bearing) {
        return DIRECTIONS[(int)Math.round(NativeOutdoorWindField.normalize(bearing) / 45) % 8];
    }

    private static String amount(double speed) {
        return number(speed) + " м/с";
    }

    static String number(double value) {
        if (!Double.isFinite(value) || value < 0) return "—";
        long tenths = Math.round(value * 10);
        if (tenths % 10 == 0) return Long.toString(tenths / 10);
        return (tenths / 10) + "," + (tenths % 10);
    }

    private static List<NativeWindPanel.Hour> hours(NativeWindForecast.Snapshot forecast) {
        if (forecast == null || forecast.rows() == null || forecast.rows().size() < 2) return Collections.emptyList();
        ZoneId zone = zone(forecast);
        ArrayList<NativeWindPanel.Hour> hours = new ArrayList<>();
        for (int i = 0; i < Math.min(25, forecast.rows().size()); i++) {
            JSONObject row = forecast.rows().get(i);
            if (row == null) break;
            String time = i == 0 ? "Сейчас" : CLOCK.withZone(zone).format(Instant.ofEpochSecond(row.optLong("time")));
            hours.add(new NativeWindPanel.Hour(time, amount(row.optDouble("speed", Double.NaN)),
                i == forecast.selected()));
        }
        return Collections.unmodifiableList(hours);
    }

    private static ZoneId zone(NativeWindForecast.Snapshot forecast) {
        try {
            return ZoneId.of(forecast.zone());
        } catch (DateTimeException | NullPointerException invalid) {
            int offset = Math.max(-18 * 3600, Math.min(18 * 3600, forecast.offset()));
            return ZoneOffset.ofTotalSeconds(offset);
        }
    }
}
