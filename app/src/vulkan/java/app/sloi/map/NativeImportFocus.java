package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Finds the closest point of a data extension in the map's Mercator plane. */
final class NativeImportFocus {
    record Location(double longitude, double latitude) {}

    private static final double RAD = Math.PI / 180;
    private final double centerX;
    private final double centerY;
    private final double latitude;
    private double distance = Double.POSITIVE_INFINITY;
    private Location nearest;

    private NativeImportFocus(double longitude, double latitude) {
        this.centerX = wrap(longitude);
        this.latitude = Math.max(-85.051129, Math.min(85.051129, latitude));
        this.centerY = project(this.latitude);
    }

    static Location nearestVisiblePoint(JSONObject record, double longitude, double latitude) throws JSONException {
        JSONObject extension = record.optJSONObject("extension");
        JSONObject filter = extension != null && extension.optBoolean("filterEnabled")
            ? extension.getJSONObject("filter") : null;
        NativeImportFocus search = new NativeImportFocus(longitude, latitude);
        JSONArray features = record.getJSONObject("data").getJSONArray("features");
        for (int i = 0; i < features.length(); i++) {
            JSONObject feature = features.getJSONObject(i);
            if (!matches(feature.optJSONObject("properties"), filter)) continue;
            search.visit(feature.getJSONObject("geometry"));
            if (search.distance == 0) break;
        }
        return search.nearest;
    }

    static double zoom(int minimumZoom, double maximumZoom) {
        return Math.min(maximumZoom, Math.max(14, minimumZoom + .2));
    }

    private static boolean matches(JSONObject properties, JSONObject filter) throws JSONException {
        if (filter == null) return true;
        if (properties == null) return false;
        Object expected = filter.get("value");
        Object actual = properties.opt(filter.getString("property"));
        // Match MapLibre's strict equality. JSON numbers of different
        // representations (for example, 1 and 1.0) still compare numerically.
        if (expected instanceof Number a && actual instanceof Number b)
            return a.doubleValue() == b.doubleValue();
        return expected.equals(actual);
    }

    private static double wrap(double degrees) {
        return degrees - 360 * Math.floor((degrees + 180) / 360);
    }

    private static double project(double latitude) {
        return Math.log(Math.tan(Math.PI / 4 + latitude * RAD / 2)) / RAD;
    }

    private void consider(double x, double y, double geographicLatitude) {
        double dx = wrap(x - centerX);
        double dy = y - centerY;
        double d = dx * dx + dy * dy;
        if (d < distance) {
            distance = d;
            nearest = new Location(wrap(x), geographicLatitude);
        }
    }

    private void consider(JSONArray point) throws JSONException {
        double lat = point.getDouble(1);
        consider(point.getDouble(0), project(lat), lat);
    }

    private void visit(JSONObject geometry) throws JSONException {
        String type = geometry.getString("type");
        JSONArray coordinates = geometry.getJSONArray("coordinates");
        switch (type) {
            case "Point" -> consider(coordinates);
            case "MultiPoint" -> {
                for (int i = 0; i < coordinates.length(); i++) consider(coordinates.getJSONArray(i));
            }
            case "LineString" -> visitLine(coordinates, false);
            case "MultiLineString" -> {
                for (int i = 0; i < coordinates.length(); i++) visitLine(coordinates.getJSONArray(i), false);
            }
            case "Polygon" -> visitPolygon(coordinates);
            case "MultiPolygon" -> {
                for (int i = 0; i < coordinates.length(); i++) visitPolygon(coordinates.getJSONArray(i));
            }
            default -> throw new JSONException("Неизвестная геометрия");
        }
    }

    private boolean visitLine(JSONArray points, boolean ring) throws JSONException {
        boolean inside = false;
        JSONArray first = points.getJSONArray(0);
        double x = first.getDouble(0);
        double y = project(first.getDouble(1));
        consider(x, y, first.getDouble(1));
        for (int i = 1; i < points.length(); i++) {
            JSONArray next = points.getJSONArray(i);
            double nextX = next.getDouble(0);
            double nextLatitude = next.getDouble(1);
            double nextY = project(nextLatitude);
            double dx = nextX - x;
            double dy = nextY - y;
            double lengthSquared = dx * dx + dy * dy;
            consider(nextX, nextY, nextLatitude);
            if (lengthSquared > 0) {
                // A neighbouring world copy can be nearer to the camera
                // even when geometry coordinates stay within [-180, 180].
                for (int offset = -360; offset <= 360; offset += 360) {
                    double t = ((centerX + offset - x) * dx + (centerY - y) * dy) / lengthSquared;
                    if (t > 0 && t < 1) {
                        double projectedY = y + t * dy;
                        consider(x + t * dx, projectedY, Math.atan(Math.sinh(projectedY * RAD)) / RAD);
                    }
                }
            }
            if (ring && (y > centerY) != (nextY > centerY)
                    && centerX < x + dx * (centerY - y) / dy) {
                inside = !inside;
            }
            x = nextX;
            y = nextY;
        }
        return inside;
    }

    private void visitPolygon(JSONArray rings) throws JSONException {
        boolean inside = visitLine(rings.getJSONArray(0), true);
        for (int i = 1; i < rings.length(); i++) {
            if (visitLine(rings.getJSONArray(i), true)) inside = false;
        }
        if (inside) consider(centerX, centerY, latitude);
    }
}
