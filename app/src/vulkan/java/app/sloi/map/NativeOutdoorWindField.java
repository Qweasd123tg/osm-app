package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.maplibre.geojson.Feature;
import org.maplibre.geojson.Geometry;
import org.maplibre.geojson.MultiPolygon;
import org.maplibre.geojson.Point;
import org.maplibre.geojson.Polygon;

/** Generates a geographic arrow overlay from the native wind solver's pedestrian slice. */
final class NativeOutdoorWindField {
    private static final double METRES = 111320;
    record View(double west, double south, double east, double north, double spacing,
                double centerLon, double centerLat, boolean economy) {}
    record Reading(double speed, double from, double gust) {}
    record Sample(double lon, double lat, double factor) {}
    record Result(String geoJson, List<Sample> samples, NativeOutdoorWindSolver.Field model, int particles) {
        boolean local() { return model != null && model.blocks() > 0; }
    }
    private NativeOutdoorWindSolver.Grid previousGrid;
    private NativeOutdoorWindSolver.Field previous;
    private List<NativeOutdoorWindSolver.Footprint> previousBuildings = Collections.emptyList();
    private double previousDirection;

    private static double number(Feature feature, String key, double fallback) {
        if (!feature.hasProperty(key)) return fallback;
        try {
            double value = feature.getNumberProperty(key).doubleValue();
            return Double.isFinite(value) ? value : fallback;
        } catch (RuntimeException invalid) { return fallback; }
    }

    static List<NativeOutdoorWindSolver.Footprint> buildings(List<Feature> features) {
        List<NativeOutdoorWindSolver.Footprint> result = new ArrayList<>();
        for (Feature f : features) {
            double height = number(f, "render_height", number(f, "height", 10));
            double base = number(f, "render_min_height", number(f, "min_height", 0));
            if (height <= base) continue;
            if (f.hasProperty("hide_3d")) {
                try { if (f.getBooleanProperty("hide_3d")) continue; } catch (RuntimeException ignored) { }
            }
            Geometry geometry = f.geometry();
            List<List<List<Point>>> polygons;
            if (geometry instanceof Polygon p) polygons = Collections.singletonList(p.coordinates());
            else if (geometry instanceof MultiPolygon p) polygons = p.coordinates();
            else continue;
            for (List<List<Point>> rings : polygons) {
                if (rings.isEmpty() || rings.get(0).size() < 4) continue;
                result.add(new NativeOutdoorWindSolver.Footprint(rings, Math.min(height, 1000), Math.max(0, base)));
                if (result.size() >= 6000) return result;
            }
        }
        return result;
    }

    Result build(View bounds, Reading wind, List<NativeOutdoorWindSolver.Footprint> buildings)
            throws JSONException, InterruptedException {
        double mid = (bounds.south + bounds.north) * .5;
        double cos = Math.max(.01, Math.cos(Math.toRadians(mid)));
        double step = Math.max(5, bounds.spacing);
        double width = (bounds.east - bounds.west) * METRES * cos;
        double height = (bounds.north - bounds.south) * METRES;
        if (!Double.isFinite(width) || !Double.isFinite(height) || width <= 0 || height <= 0 || width > 2_000_000)
            return new Result(empty(), Collections.emptyList(), null, 0);
        NativeOutdoorWindSolver.Field model = null;
        if (!buildings.isEmpty() && wind.speed > 0) {
            double cap = 1450;
            double longitude = width < cap ? (bounds.west + bounds.east) * .5 : bounds.centerLon;
            double latitude = height < cap ? mid : bounds.centerLat;
            NativeOutdoorWindSolver.Grid grid = NativeOutdoorWindSolver.grid(longitude, latitude,
                Math.min(cap, width + 175), Math.min(cap, height + 175), bounds.economy ? 116 : 180);
            if (grid.equals(previousGrid) && buildings.equals(previousBuildings) && previousDirection == wind.from)
                model = previous;
            if (model == null) {
                NativeOutdoorWindSolver.Scene scene = NativeOutdoorWindSolver.raster(grid, buildings);
                model = NativeOutdoorWindSolver.solve(scene, wind.from, bounds.economy ? 18 : 28);
                previous = model; previousGrid = grid; previousDirection = wind.from; previousBuildings = buildings;
            }
        } else {
            previous = null; previousGrid = null; previousBuildings = Collections.emptyList();
        }
        step = Math.max(step, Math.max(width, height) / 22);
        double ambientX = -Math.sin(Math.toRadians(wind.from)), ambientY = -Math.cos(Math.toRadians(wind.from));
        JSONArray features = new JSONArray();
        List<Sample> samples = new ArrayList<>();
        List<JSONObject> tracks = new ArrayList<>();
        for (double y = step * .5; y < height; y += step) {
            for (double x = step * .5; x < width; x += step) {
                double lon = bounds.west + x / (METRES * cos), lat = bounds.south + y / METRES;
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                NativeOutdoorWindSolver.Sample sample = model == null ? null : model.sample(lon, lat);
                if ((sample != null && sample.blocked()) || wind.speed == 0) continue;
                double factor = sample == null ? 1 : sample.ratio();
                double dx = sample == null || factor < .0001 ? ambientX : sample.east() / factor;
                double dy = sample == null || factor < .0001 ? ambientY : -sample.south() / factor;
                samples.add(new Sample(lon, lat, factor));
                double size = step * Math.min(.82, .31 + wind.speed * .045) * Math.max(.2, Math.min(1.25, .7 + factor * .3));
                double head = size * .3;
                double tx = x + dx * size * .5, ty = y + dy * size * .5;
                double bx = x - dx * size * .5, by = y - dy * size * .5;
                JSONArray shaft = new JSONArray().put(point(bounds, bx, by, cos)).put(point(bounds, tx, ty, cos));
                JSONArray tip = new JSONArray()
                    .put(point(bounds, tx - dx * head - dy * head * .6, ty - dy * head + dx * head * .6, cos))
                    .put(point(bounds, tx, ty, cos))
                    .put(point(bounds, tx - dx * head + dy * head * .6, ty - dy * head - dx * head * .6, cos));
                String color = factor < .8 ? "#1eaaae" : factor > 1.2 ? "#e48a29" : "#3979dc";
                features.put(new JSONObject().put("type", "Feature").put("geometry", new JSONObject()
                    .put("type", "MultiLineString").put("coordinates", new JSONArray().put(shaft).put(tip)))
                    .put("properties", new JSONObject().put("color", color).put("motion", false)));
                if (wind.speed >= .25 && factor > .05)
                    tracks.add(new JSONObject().put("type", "Feature").put("geometry", new JSONObject()
                        .put("type", "LineString").put("coordinates", shaft))
                        .put("properties", new JSONObject().put("color", color).put("motion", true)));
            }
        }
        int count = Math.min(NativeOutdoorWindMotion.MAX_TRACKS, tracks.size());
        for (int i = 0; i < count; i++) features.put(tracks.get((int) ((long) i * tracks.size() / count)));
        return new Result(new JSONObject().put("type", "FeatureCollection").put("features", features).toString(), samples, model, count);
    }

    private static String empty() { return "{\"type\":\"FeatureCollection\",\"features\":[]}"; }
    private static JSONArray point(View bounds, double x, double y, double cos) throws JSONException {
        double lon = bounds.west + x / (METRES * cos);
        lon -= 360 * Math.floor((lon + 180) / 360);
        return new JSONArray().put(lon).put(bounds.south + y / METRES);
    }
}
