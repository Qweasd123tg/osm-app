package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Converts the existing on-device graph result into the native route contract. */
final class NativeOfflineRoads {
    record Leg(JSONArray coordinates, double distance, double seconds, double startGap, double endGap, boolean drawbridge) {
        JSONObject feature(String mode) throws JSONException {
            JSONObject feature=NativeOfflineRoads.feature(mode,"","",mode.equals("bike")?"#27814f":"#335eac",
                seconds,coordinates);
            feature.getJSONObject("properties").put("distance",distance)
                .put("startGap",startGap).put("endGap",endGap).put("drawbridge",drawbridge);
            return feature;
        }
    }

    static Leg walk(OfflineRouteStore routes, LabRouter.Point from, LabRouter.Point to) throws IOException {
        return leg(routes, "walk", from.lon(), from.lat(), to.lon(), to.lat());
    }

    static Leg leg(OfflineRouteStore routes, String mode, double lonA, double latA, double lonB, double latB) throws IOException {
        try {
            if (!"walk".equals(mode) && !"bike".equals(mode)) throw new IOException("Этот способ требует другого каталога");
            String payload = new JSONObject().put("mode", "bike".equals(mode) ? "bicycle" : "walk")
                .put("from", new JSONArray().put(lonA).put(latA))
                .put("to", new JSONArray().put(lonB).put(latB)).toString();
            JSONObject result = new JSONObject(routes.plan(payload));
            double distance = result.getDouble("distance"), startGap = result.getDouble("startGap"),
                endGap = result.getDouble("endGap");
            JSONArray points = result.getJSONArray("coordinates");
            if (!(distance > 0 && distance <= 120_000 && startGap >= 0 && startGap <= 110.5
                    && endGap >= 0 && endGap <= 110.5) || points.length() < 2 || points.length() > 20_000)
                throw new IOException("Некорректная геометрия пути из пакета города");
            for (int i = 0; i < points.length(); i++) point(points.getJSONArray(i));
            return new Leg(points, distance, Math.round(distance / ("walk".equals(mode) ? 1.32 : 4d)),
                startGap, endGap, result.optBoolean("drawbridge"));
        } catch (JSONException invalid) { throw new IOException("Не удалось прочитать путь из пакета города", invalid); }
    }

    static List<LabRouter.Route> plan(OfflineRouteStore routes, String mode, double lonA, double latA, double lonB, double latB) throws IOException {
        Leg leg = leg(routes, mode, lonA, latA, lonB, latB);
        try {
            String label = "walk".equals(mode) ? "Пешком" : "Велосипед";
            String description = label + " " + duration(leg.seconds)
                + "\nОфлайн · приблизительное время · © OpenStreetMap";
            return Collections.singletonList(LabRouter.route(title(leg.seconds, leg.distance), description,
                new JSONArray().put(leg.feature(mode))));
        } catch (JSONException invalid) { throw new IOException("Не удалось подготовить путь", invalid); }
    }

    static LabRouter.Point point(JSONArray p) throws JSONException, IOException {
        if (p.length() != 2) throw new IOException("Некорректная точка");
        LabRouter.Point result = new LabRouter.Point(p.getDouble(0), p.getDouble(1));
        if (!LabRouter.coordinate(result)) throw new IOException("Точка вне карты");
        return result;
    }

    static JSONObject feature(String mode, String number, String id, String color, double seconds, JSONArray points)
            throws JSONException {
        return new JSONObject().put("type", "Feature")
            .put("geometry", new JSONObject().put("type", "LineString").put("coordinates", points))
            .put("properties", new JSONObject().put("mode", mode).put("number", number)
                .put("routeId", id).put("color", color).put("duration", seconds));
    }

    static double distance(LabRouter.Point a, LabRouter.Point b) {
        double longitude = (a.lon() - b.lon()) * Math.cos(Math.toRadians((a.lat() + b.lat()) * .5));
        return 111195 * Math.hypot(longitude, a.lat() - b.lat());
    }

    static String title(double seconds, double metres) {
        return duration(seconds) + " · " + (metres < 1000 ? Math.round(metres) + " м"
            : String.format(Locale.forLanguageTag("ru-RU"), "%.1f км", metres / 1000));
    }

    static String duration(double seconds) { return Math.max(1, Math.round(seconds / 60)) + " мин"; }
}
