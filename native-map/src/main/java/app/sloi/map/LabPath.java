package app.sloi.map;


import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonSource;

import java.util.Collections;
import java.util.List;

import static org.maplibre.android.style.expressions.Expression.*;
import static org.maplibre.android.style.layers.PropertyFactory.*;

/** Route geometry is replaced only on selection. GPS updates never touch these sources. */
final class LabPath {
    static final String RIDE = "trip-ride", WALK = "trip-walk";
    private static final String EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}";
    private static final String SHAPE = "trip-lines", POINTS = "trip-points", STATIONS = "trip-stations";
    private final float density;
    private GeoJsonSource shape, points, stations;
    private String pathData = EMPTY, pointData = EMPTY, stationData = EMPTY;
    private LatLngBounds bounds;

    LabPath(float density) { this.density = density; }

    void attach(Style style, boolean dark) {
        shape = new GeoJsonSource(SHAPE, pathData);
        points = new GeoJsonSource(POINTS, pointData);
        stations = new GeoJsonSource(STATIONS, stationData);
        style.addSource(shape);
        style.addSource(points);
        style.addSource(stations);
        String edge = dark ? "#101924" : "#ffffff";
        style.addLayer(new LineLayer("trip-background", SHAPE).withProperties(
            lineColor(edge), lineWidth(9f), lineOpacity(.88f), lineCap("round"), lineJoin("round")));
        style.addLayer(new LineLayer(RIDE, SHAPE).withFilter(neq(get("mode"), "walk")).withProperties(
            lineColor(toColor(get("color"))), lineWidth(6f), lineJoin("round"), lineCap("round")));
        style.addLayer(new LineLayer(WALK, SHAPE).withFilter(eq(get("mode"), "walk")).withProperties(
            lineColor(dark ? "#94beff" : "#324f83"), lineWidth(4f), lineDasharray(new Float[]{.45f, 1.9f}),
            lineJoin("round"), lineCap("round")));
        CircleLayer stops = new CircleLayer("trip-stops", STATIONS).withProperties(
            circleRadius(4.1f), circleColor(edge), circleStrokeWidth(2.2f),
            circleStrokeColor(dark ? "#a6c9ff" : "#274583"));
        stops.setMinZoom(10f);
        style.addLayer(stops);
        SymbolLayer labels = new SymbolLayer("trip-names", STATIONS).withProperties(
            textField(get("name")), textFont(new String[]{"Noto Sans Regular"}), textSize(12f),
            textColor(dark ? "#d4e3ff" : "#193967"), textHaloColor(edge), textHaloWidth(1.6f),
            textAnchor("top"), textOffset(new Float[]{0f, .75f}), textMaxWidth(11f));
        labels.setMinZoom(14f);
        style.addLayer(labels);
        style.addLayer(new CircleLayer("trip-ends", POINTS).withProperties(
            circleRadius(12f), circleStrokeWidth(2f), circleStrokeColor(edge), circleColor(toColor(get("color")))));
        style.addLayer(new SymbolLayer("trip-letters", POINTS).withProperties(
            textField(get("name")), textFont(new String[]{"Noto Sans Bold"}), textSize(14f),
            textColor("#ffffff"), textAllowOverlap(true), textIgnorePlacement(true)));
    }

    void detach() { shape = points = stations = null; }

    void show(String lines, List<LabTransit.Stop> stops, LatLng from, LatLng to) {
        show(lines, stops, from, to, null);
    }

    void show(String lines, List<LabTransit.Stop> stops, LatLng from, LatLng to, LabRouter.Bounds extent) {
        try {
            String next = lines == null ? EMPTY : lines;
            if (!pathData.equals(next)) {
                pathData = next;
                if (shape != null) shape.setGeoJson(next);
            }
            JSONArray list = new JSONArray();
            LatLngBounds.Builder builder = new LatLngBounds.Builder();
            for (LabTransit.Stop stop : stops) {
                list.put(point(stop.lon(), stop.lat(), stop.name(), "#305cc1"));
                builder.include(new LatLng(stop.lat(), stop.lon()));
            }
            stationData = collection(list);
            if (stations != null) stations.setGeoJson(stationData);
            list = new JSONArray();
            if (from != null) list.put(point(from.getLongitude(), from.getLatitude(), "А", "#245cc1"));
            if (to != null) list.put(point(to.getLongitude(), to.getLatitude(), "Б", "#b03952"));
            pointData = collection(list);
            if (points != null) points.setGeoJson(pointData);
            int count = stops.size();
            if (extent != null) {
                builder.include(new LatLng(extent.south(), extent.west()));
                builder.include(new LatLng(extent.north(), extent.east()));
                count += 2;
            } else if (lines != null && stops.size() < 2 && from == null && !lines.equals(EMPTY)) {
                JSONArray features = new JSONObject(lines).getJSONArray("features");
                for (int i = 0; i < features.length(); ++i) {
                    JSONArray coords = features.getJSONObject(i).getJSONObject("geometry").getJSONArray("coordinates");
                    for (int j = 0; j < coords.length(); ++j) {
                        JSONArray xy = coords.getJSONArray(j);
                        builder.include(new LatLng(xy.getDouble(1), xy.getDouble(0)));
                        count++;
                    }
                }
            }
            if (from != null) { builder.include(from); count++; }
            if (to != null) { builder.include(to); count++; }
            bounds = count > 1 ? builder.build() : null;
        } catch (JSONException invalid) { throw new IllegalArgumentException(invalid); }
    }

    void clear() { show(null, Collections.emptyList(), null, null); }

    void fit(MapLibreMap map, int height, int occluded) {
        if (bounds == null || height == 0) return;
        int side = Math.round(36 * density);
        map.easeCamera(CameraUpdateFactory.newLatLngBounds(bounds, 0, 0, side,
            Math.min(Math.round(92 * density), height / 5), side,
            Math.min(occluded + side, height * 2 / 3)), 480);
    }

    private static JSONObject point(double lon, double lat, String name, String color) throws JSONException {
        return new JSONObject().put("type", "Feature").put("geometry", new JSONObject().put("type", "Point")
            .put("coordinates", new JSONArray().put(lon).put(lat))).put("properties",
                new JSONObject().put("name", name).put("color", color));
    }

    private static String collection(JSONArray list) throws JSONException {
        return new JSONObject().put("type", "FeatureCollection").put("features", list).toString();
    }
}
