package app.sloi.map;

import com.google.gson.JsonElement;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.WeakHashMap;

import org.json.JSONObject;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.index.strtree.STRtree;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.MultiPolygon;
import org.maplibre.geojson.Point;

/** Selects and normalizes the installed building geometry for a wind solve. */
final class NativeWindBuildings {
    private static final GeometryFactory GF = new GeometryFactory();
    private static final int MAX_POLYGONS = 6_000;
    private static final int MAX_VERTICES = 100_000;
    private static final int MAX_POLYGON_VERTICES = 20_000;
    private static final int MAX_PARTS_PER_BUILDING = 200;
    private static final double MAX_HEIGHT = 1000;
    private static final double MERCATOR_LIMIT = 85.05112878;

    private NativeWindBuildings() {}

    enum Origin { NONE, CITY, LOCAL, VECTOR, PARTIAL_LOCAL }

    /** A complete result from one source, including normalized and clipped footprints. */
    record Selection(Origin origin, List<NativeOutdoorWindSolver.Footprint> buildings) {
        static final Selection EMPTY = new Selection(Origin.NONE, Collections.emptyList());

        boolean sameGeometry(Selection other) {
            return other != null && buildings.equals(other.buildings);
        }

        boolean completeLocal() { return origin == Origin.CITY || origin == Origin.LOCAL; }

        /** A new tile may add geometry, but replacing a previously visible
         * building also removes its old footprint, even with equal counts. */
        boolean losesBuildingsFrom(Selection previous) {
            if (previous == null || previous.buildings.isEmpty() || sameGeometry(previous)) return false;
            if (buildings.size() < previous.buildings.size()) return true;
            return !new HashSet<>(buildings).containsAll(previous.buildings);
        }
    }

    private static Selection selection(Origin origin, List<NativeOutdoorWindSolver.Footprint> buildings) {
        return buildings.isEmpty() ? Selection.EMPTY : new Selection(origin, buildings);
    }

    private record Volume(Geometry polygon, double top, double base) {}

    /**
     * Compare only the shared interior of two grids. The canonical lists are
     * clipped to different padded extents, so a missing polygon can merely
     * have moved out of the solve window or have been split by the new boundary.
     */
    static boolean losesBuildingsInOverlap(Selection current, NativeOutdoorWindSolver.Grid next,
            Selection previous, NativeOutdoorWindSolver.Grid old) throws InterruptedException {
        checkInterrupted();
        if (previous == null || previous.buildings.isEmpty()) return false;
        if (next.equals(old)) return current.losesBuildingsFrom(previous);
        // Put both extents in the same unwrapped longitude world, including
        // moves across the date line. Ignore padding used by the footprint clipper.
        Envelope shared = core(next, next.lon()).intersection(core(old, next.lon()));
        if (shared.isNull() || !(shared.getArea() > 0)) return false;
        Geometry clip = GF.toGeometry(shared);
        Domain domain = new Domain(next);
        var exact = new HashSet<>(current.buildings);
        STRtree index = null;
        // Allow only numerical slivers from re-clipping oblique boundaries.
        // The absolute tolerance is a millionth of a cell's area.
        double areaTolerance = Math.min(next.dx() * next.dy(), old.dx() * old.dy()) * 1e-6;
        for (NativeOutdoorWindSolver.Footprint footprint : previous.buildings) {
            checkInterrupted();
            if (exact.contains(footprint)) continue;
            Geometry polygon = domain.polygon(footprint.rings());
            if (polygon == null || !shared.intersects(polygon.getEnvelopeInternal())) continue;
            try {
                Geometry remaining = shared.contains(polygon.getEnvelopeInternal()) ? polygon
                    : OnDeviceSceneEngine.safeIntersection(polygon, clip);
                double tolerance = Math.max(areaTolerance, remaining.getArea() * 1e-9);
                if (remaining.getArea() <= tolerance) continue;
                // Build the index only if a previously occupied footprint in
                // the shared window actually disappeared from the exact set.
                if (index == null) {
                    index = new STRtree();
                    for (NativeOutdoorWindSolver.Footprint item : current.buildings) {
                        checkInterrupted();
                        Geometry part = domain.polygon(item.rings());
                        if (part != null && shared.intersects(part.getEnvelopeInternal()))
                            index.insert(part.getEnvelopeInternal(), new Volume(part, item.top(), item.base()));
                    }
                    index.build();
                }
                for (Object item : index.query(remaining.getEnvelopeInternal())) {
                    checkInterrupted();
                    var volume = (Volume) item;
                    if (volume.top != footprint.top() || volume.base != footprint.base()) continue;
                    remaining = OnDeviceSceneEngine.safeDifference(remaining, volume.polygon);
                    if (remaining.getArea() <= tolerance) break;
                }
                if (remaining.getArea() > tolerance) return true;
            } catch (RuntimeException invalidGeometry) {
                // This comparison could not establish coverage. Ask the
                // source again before using a potentially incomplete replacement.
                return true;
            }
        }
        return false;
    }

    private static Envelope core(NativeOutdoorWindSolver.Grid grid, double nearLongitude) {
        double lon = nearLongitude + wrap(grid.lon() - nearLongitude);
        double x = grid.width() * .5 * grid.dx(), y = grid.height() * .5 * grid.dy();
        return new Envelope(lon - x, lon + x, grid.lat() - y, grid.lat() + y);
    }

    private record Building(Polygon polygon, double top, double base, boolean part, double distance) {}
    private record LocalGeometry(String id, NativeOutdoorWindSolver.Grid grid, boolean limited,
            WeakReference<List<NativeOutdoorWindSolver.Footprint>> buildings) {}
    // Installed maps are immutable. The wind field already retains its list of
    // obstacles, so a weak reference allows tile reloads to reuse the same list
    // without prolonging the lifetime of the field or the offline store.
    private static final Map<OfflineBasemapStore, LocalGeometry> LOCAL_CACHE = new WeakHashMap<>();
    private static final Comparator<Building> ORDER = Comparator.comparingDouble(Building::distance)
        .thenComparingDouble(Building::base)
        .thenComparingDouble(Building::top)
        .thenComparing((a, b) -> a.polygon.compareTo(b.polygon))
        .thenComparing(Building::part);

    static List<NativeOutdoorWindSolver.Footprint> collect(NativeOutdoorWindSolver.Grid grid,
            List<Feature> vector, NativeOffline offline) throws InterruptedException {
        return collectSelection(grid, vector, offline, false).buildings();
    }

    static Selection collectSelection(NativeOutdoorWindSolver.Grid grid, List<Feature> vector,
            NativeOffline offline, boolean refreshLocal) throws InterruptedException {
        checkInterrupted();
        Domain domain = new Domain(grid);
        OfflineBasemapStore basemap = offline == null ? null : offline.basemap();
        if (refreshLocal && basemap != null) {
            // The explicit refresh is processed on the same serial worker as
            // all prior requests. An old interrupted job cannot repopulate this
            // entry after the invalidation.
            synchronized (LOCAL_CACHE) { LOCAL_CACHE.remove(basemap); }
        }
        // CityPackStore returns a selection only when the entire domain is covered.
        // OSM building parts are more detailed than the same outlines in vector tiles.
        if (offline != null && domain.validForOffline()) {
            try {
                CityPackStore cities = offline.cities();
                checkInterrupted();
                CityPackStore.PackSelection pack = cities == null ? null : cities.loadBuildings(
                    domain.south(), domain.west(), domain.north(), domain.east());
                checkInterrupted();
                if (pack != null) {
                    List<NativeOutdoorWindSolver.Footprint> buildings = fromCity(domain, pack.features);
                    if (!buildings.isEmpty()) return selection(Origin.CITY, buildings);
                }
            } catch (IOException | RuntimeException invalid) {
                checkInterrupted();
                // The visible vector data remains usable if the installed pack cannot be read.
            }
        }

        return basemapSelection(domain, vector, basemap);
    }

    static List<NativeOutdoorWindSolver.Footprint> fromBasemap(NativeOutdoorWindSolver.Grid grid,
            List<Feature> vector, OfflineBasemapStore basemap) throws InterruptedException {
        return basemapSelection(grid, vector, basemap).buildings();
    }

    static Selection basemapSelection(NativeOutdoorWindSolver.Grid grid, List<Feature> vector,
            OfflineBasemapStore basemap) throws InterruptedException {
        return basemapSelection(new Domain(grid), vector, basemap);
    }

    private static Selection basemapSelection(Domain domain,
            List<Feature> vector, OfflineBasemapStore basemap) throws InterruptedException {
        checkInterrupted();
        if (basemap == null || !domain.validForOffline()) return selection(Origin.VECTOR, fromVector(domain, vector));

        OfflineBasemapStore.BuildingTiles tiles = null;
        try {
            // The store returns immediately when no area is installed. Its
            // immutable selection reports whether the padded solve area is covered.
            tiles = basemap.buildingTiles(domain.bounds(false), domain.bounds(true));
            checkInterrupted();
        } catch (IOException | RuntimeException invalid) {
            checkInterrupted();
        }
        if (tiles != null && !tiles.limitedCoverage) {
            List<NativeOutdoorWindSolver.Footprint> local = readBasemap(domain, basemap, tiles);
            if (!local.isEmpty()) return selection(Origin.LOCAL, local);
        }

        List<NativeOutdoorWindSolver.Footprint> visible = fromVector(domain, vector);
        if (!visible.isEmpty()) return selection(Origin.VECTOR, visible);
        // A partially covered installed map is useful if the renderer has no
        // buildings yet. Avoid decoding partial coverage when visible data exists.
        if (tiles != null && tiles.limitedCoverage)
            return selection(Origin.PARTIAL_LOCAL, readBasemap(domain, basemap, tiles));
        return Selection.EMPTY;
    }

    private static List<NativeOutdoorWindSolver.Footprint> readBasemap(Domain domain,
            OfflineBasemapStore basemap, OfflineBasemapStore.BuildingTiles tiles) throws InterruptedException {
        checkInterrupted();
        synchronized (LOCAL_CACHE) {
            LocalGeometry cached = LOCAL_CACHE.get(basemap);
            if (cached != null && cached.id.equals(tiles.id) && cached.grid.equals(domain.grid)
                    && cached.limited == tiles.limitedCoverage) {
                List<NativeOutdoorWindSolver.Footprint> buildings = cached.buildings.get();
                if (buildings != null) return buildings;
            }
        }

        try {
            OnDeviceSceneEngine.Bbox query = new OnDeviceSceneEngine.Bbox(
                domain.south(), domain.west(), domain.north(), domain.east());
            Budget result = new Budget(domain);
            for (VectorTileBuildings.Building footprint : VectorTileBuildings.read(tiles, query, MAX_POLYGONS)) {
                checkInterrupted();
                // The offline decoder uses height zero for both hidden outlines
                // and absent heights. Only known occupied vertical intervals
                // may replace the visible vector geometry.
                if (!Double.isFinite(footprint.height) || footprint.height <= Math.max(0, footprint.minHeight)) continue;
                // MVT can group thousands of detached buildings by style in a
                // single MultiPolygon. Apply the vertex limit per polygon.
                Geometry geometry = footprint.geometry;
                for (int i = 0; i < geometry.getNumGeometries(); i++) {
                    result.add(geometry.getGeometryN(i), footprint.height, footprint.minHeight, false);
                }
            }
            List<NativeOutdoorWindSolver.Footprint> buildings = result.finish();
            synchronized (LOCAL_CACHE) {
                LOCAL_CACHE.put(basemap, new LocalGeometry(tiles.id, domain.grid, tiles.limitedCoverage,
                    new WeakReference<>(buildings)));
            }
            return buildings;
        } catch (IOException | RuntimeException invalid) {
            checkInterrupted();
            return Collections.emptyList();
        }
    }

    private static List<NativeOutdoorWindSolver.Footprint> fromVector(Domain domain,
            List<Feature> features) throws InterruptedException {
        Budget result = new Budget(domain);
        if (features == null) return Collections.emptyList();
        for (Feature feature : features) {
            checkInterrupted();
            if (feature == null || hidden(feature)) continue;
            double top = number(feature, "render_height", number(feature, "height", 10));
            double base = number(feature, "render_min_height", number(feature, "min_height", 0));
            if (!(top > Math.max(0, base))) continue;
            if (feature.geometry() instanceof org.maplibre.geojson.Polygon polygon) {
                result.add(domain.polygon(polygon.coordinates()), top, base, false);
            } else if (feature.geometry() instanceof MultiPolygon multi) {
                for (List<List<Point>> rings : multi.coordinates()) {
                    checkInterrupted();
                    result.add(domain.polygon(rings), top, base, false);
                }
            }
        }
        return result.finish();
    }

    static List<NativeOutdoorWindSolver.Footprint> fromCity(NativeOutdoorWindSolver.Grid grid,
            List<CityPackStore.PackedFeature> features) throws InterruptedException {
        return fromCity(new Domain(grid), features);
    }

    private static List<NativeOutdoorWindSolver.Footprint> fromCity(Domain domain,
            List<CityPackStore.PackedFeature> features) throws InterruptedException {
        Budget selection = new Budget(domain);
        for (CityPackStore.PackedFeature feature : features) {
            checkInterrupted();
            if (feature == null || feature.geometry == null || feature.geometry.isEmpty()
                    || feature.geometry.getNumPoints() > MAX_POLYGON_VERTICES) continue;
            if (tagEnabled(feature.tags, "hide_3d")) continue;
            OnDeviceSceneEngine.Height height = OnDeviceSceneEngine.height(
                new JSONObject(feature.tags), feature.geometry);
            selection.add(feature.geometry, height.height, height.minHeight,
                tagEnabled(feature.tags, "building:part"));
        }
        // An OSM building outline describes the envelope of the detailed parts.
        // Otherwise its full solid footprint would fill a mapped elevated passage.
        STRtree parts = new STRtree();
        for (Building building : selection.buildings) {
            if (building.part) parts.insert(building.polygon.getEnvelopeInternal(), building.polygon);
        }
        parts.build();
        Budget result = new Budget(domain);
        for (Building building : selection.buildings) {
            checkInterrupted();
            Polygon polygon = building.polygon;
            Geometry geometry = polygon;
            if (!building.part) {
                List<?> candidates = parts.query(polygon.getEnvelopeInternal());
                List<Geometry> replacements = new ArrayList<>();
                if (candidates.size() <= MAX_PARTS_PER_BUILDING) {
                    for (Object candidate : candidates) {
                        checkInterrupted();
                        Polygon part = (Polygon) candidate;
                        // A part belonging to a nearby independent building must
                        // not open a hole in our building just because they touch.
                        try {
                            if (polygon.getEnvelopeInternal().contains(part.getEnvelopeInternal())
                                    && polygon.covers(part)) {
                                replacements.add(part);
                            } else if (polygon.getEnvelopeInternal().contains(part.getInteriorPoint().getCoordinate())
                                    && polygon.covers(part.getInteriorPoint())) {
                                Geometry overlap = OnDeviceSceneEngine.safeIntersection(polygon, part);
                                if (overlap.getArea() >= .95 * part.getArea()) replacements.add(overlap);
                            }
                        } catch (RuntimeException ignored) {
                            // Keep the conservative outline for malformed geometry.
                        }
                    }
                }
                if (!replacements.isEmpty()) {
                    try {
                        geometry = OnDeviceSceneEngine.safeDifference(polygon,
                            OnDeviceSceneEngine.safeUnion(replacements));
                    } catch (RuntimeException ignored) {
                        geometry = polygon;
                    }
                }
            }
            result.add(geometry, building.top, building.base, false);
        }
        return result.finish();
    }

    private static boolean tagEnabled(Map<String, String> tags, String key) {
        String value = tags.get(key);
        return value != null && !value.trim().isEmpty() && !"no".equalsIgnoreCase(value)
            && !"false".equalsIgnoreCase(value) && !"0".equals(value);
    }

    private static boolean hidden(Feature feature) {
        try {
            JsonElement element = feature.getProperty("hide_3d");
            if (element == null || !element.isJsonPrimitive()) return false;
            String value = element.getAsString();
            return "1".equals(value) || "true".equalsIgnoreCase(value) || "yes".equalsIgnoreCase(value);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static double number(Feature feature, String key, double fallback) {
        try {
            JsonElement element = feature.getProperty(key);
            if (element == null || !element.isJsonPrimitive() || element.getAsJsonPrimitive().isBoolean())
                return fallback;
            double value = element.getAsDouble();
            return Double.isFinite(value) ? value : fallback;
        } catch (RuntimeException invalid) {
            return fallback;
        }
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private static double wrap(double longitude) {
        return longitude - 360 * Math.floor((longitude + 180) / 360);
    }

    private static final class Domain {
        final NativeOutdoorWindSolver.Grid grid;
        final Envelope extent;
        final Geometry clip;

        Domain(NativeOutdoorWindSolver.Grid grid) {
            this.grid = grid;
            // Include a small margin for paths grazing the solved boundary.
            double x = (grid.width() * .5 + 2) * grid.dx();
            double y = (grid.height() * .5 + 2) * grid.dy();
            extent = new Envelope(grid.lon() - x, grid.lon() + x,
                grid.lat() - y, grid.lat() + y);
            clip = GF.toGeometry(extent);
        }

        double west() { return extent.getMinX(); }
        double east() { return extent.getMaxX(); }
        double south() { return extent.getMinY(); }
        double north() { return extent.getMaxY(); }

        boolean validForOffline() {
            return west() >= -180 && east() <= 180 && south() >= -MERCATOR_LIMIT
                && north() <= MERCATOR_LIMIT;
        }

        OfflineBasemapStore.Bounds bounds(boolean padded) {
            double x = padded ? 0 : grid.dx() * 2;
            double y = padded ? 0 : grid.dy() * 2;
            return new OfflineBasemapStore.Bounds(west() + x, south() + y, east() - x, north() - y);
        }

        Geometry polygon(List<List<Point>> rings) throws InterruptedException {
            if (rings == null || rings.isEmpty()) return null;
            int total = 0;
            for (List<Point> ring : rings) {
                if (ring == null || ring.size() > MAX_POLYGON_VERTICES - total) return null;
                total += ring.size();
            }
            try {
                LinearRing outer = ring(rings.get(0));
                if (outer == null || !extent.intersects(outer.getEnvelopeInternal())) return null;
                List<LinearRing> holes = new ArrayList<>();
                for (int i = 1; i < rings.size(); i++) {
                    checkInterrupted();
                    LinearRing hole = ring(rings.get(i));
                    if (hole == null) return null;
                    holes.add(hole);
                }
                return GF.createPolygon(outer, holes.toArray(new LinearRing[0]));
            } catch (IllegalArgumentException invalid) {
                return null;
            }
        }

        private LinearRing ring(List<Point> points) throws InterruptedException {
            if (points.size() < 3) return null;
            List<Coordinate> coordinates = new ArrayList<>(points.size() + 1);
            double previous = grid.lon();
            for (int i = 0; i < points.size(); i++) {
                if ((i & 255) == 0) checkInterrupted();
                Point point = points.get(i);
                if (point == null || !Double.isFinite(point.longitude()) || !Double.isFinite(point.latitude())
                        || Math.abs(point.latitude()) > 90) return null;
                double longitude = point.longitude() + 360 * Math.rint((previous - point.longitude()) / 360);
                Coordinate next = new Coordinate(longitude, point.latitude());
                if (coordinates.isEmpty() || !coordinates.get(coordinates.size() - 1).equals2D(next))
                    coordinates.add(next);
                previous = longitude;
            }
            if (coordinates.size() < 3) return null;
            Coordinate first = coordinates.get(0);
            Coordinate last = coordinates.get(coordinates.size() - 1);
            if (!first.equals2D(last)) {
                if (Math.abs(first.x - last.x) >= 180) return null;
                coordinates.add(first.copy());
            }
            if (coordinates.size() < 4) return null;
            return GF.createLinearRing(coordinates.toArray(new Coordinate[0]));
        }

        double distance(Envelope envelope) {
            // Prioritize nearby geometry when the bounded selection is full.
            double longitude = Math.max(envelope.getMinX(), Math.min(grid.lon(), envelope.getMaxX()));
            double latitude = Math.max(envelope.getMinY(), Math.min(grid.lat(), envelope.getMaxY()));
            return Math.hypot((longitude - grid.lon()) / grid.dx(), (latitude - grid.lat()) / grid.dy());
        }
    }

    private static final class Budget {
        final Domain domain;
        final NavigableSet<Building> buildings = new TreeSet<>(ORDER);
        // Retain a deterministic distance-ordered prefix. A later closer polygon
        // may shorten this prefix, but a previously discarded polygon cannot
        // become eligible again merely because input tiles arrived in another order.
        Building cutoff;
        int vertices;

        Budget(Domain domain) { this.domain = domain; }

        void add(Geometry geometry, double top, double base, boolean part) throws InterruptedException {
            checkInterrupted();
            if (geometry == null || geometry.isEmpty() || !Double.isFinite(top) || !Double.isFinite(base)
                    || geometry.getNumPoints() > MAX_POLYGON_VERTICES
                    || !domain.extent.intersects(geometry.getEnvelopeInternal())) return;
            top = Math.min(top, MAX_HEIGHT);
            base = Math.max(0, base);
            if (top <= base) return;
            try {
                // Geometry may contain holes, split tile fragments or malformed
                // rings. Repair it before clipping so the solver receives valid polygons.
                Geometry valid = OnDeviceSceneEngine.validPolygon(geometry);
                if (valid.isEmpty()) return;
                Geometry clipped = domain.extent.contains(valid.getEnvelopeInternal()) ? valid
                    : OnDeviceSceneEngine.safeIntersection(valid, domain.clip);
                for (Polygon polygon : OnDeviceSceneEngine.polygons(clipped)) {
                    checkInterrupted();
                    if (polygon.getNumPoints() > MAX_POLYGON_VERTICES || !(polygon.getArea() > 0)) continue;
                    Polygon normalized = (Polygon) polygon.norm();
                    Building building = new Building(normalized, top, base, part,
                        domain.distance(normalized.getEnvelopeInternal()));
                    if (cutoff != null && ORDER.compare(building, cutoff) >= 0) continue;
                    if (!buildings.add(building)) continue;
                    vertices += normalized.getNumPoints();
                    while (buildings.size() > MAX_POLYGONS || vertices > MAX_VERTICES) {
                        Building removed = buildings.pollLast();
                        vertices -= removed.polygon.getNumPoints();
                        cutoff = removed;
                    }
                }
            } catch (RuntimeException invalid) {
                // Skip malformed input that cannot be repaired.
            }
        }

        List<NativeOutdoorWindSolver.Footprint> finish() throws InterruptedException {
            List<NativeOutdoorWindSolver.Footprint> result = new ArrayList<>(buildings.size());
            for (Building building : buildings) {
                checkInterrupted();
                Polygon polygon = building.polygon;
                List<List<Point>> rings = new ArrayList<>(polygon.getNumInteriorRing() + 1);
                rings.add(points(polygon.getExteriorRing().getCoordinates()));
                for (int i = 0; i < polygon.getNumInteriorRing(); i++) {
                    rings.add(points(polygon.getInteriorRingN(i).getCoordinates()));
                }
                result.add(new NativeOutdoorWindSolver.Footprint(
                    Collections.unmodifiableList(rings), building.top, building.base));
            }
            return Collections.unmodifiableList(result);
        }

        private static List<Point> points(Coordinate[] coordinates) throws InterruptedException {
            List<Point> points = new ArrayList<>(coordinates.length);
            for (int i = 0; i < coordinates.length; i++) {
                if ((i & 255) == 0) checkInterrupted();
                Coordinate point = coordinates[i];
                points.add(Point.fromLngLat(wrap(point.x), point.y));
            }
            return Collections.unmodifiableList(points);
        }
    }
}
