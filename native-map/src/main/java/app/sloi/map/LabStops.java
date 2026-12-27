package app.sloi.map;

import android.content.res.AssetManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonSource;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.maplibre.android.style.expressions.Expression.get;
import static org.maplibre.android.style.layers.PropertyFactory.*;

/** Viewport labels driven by the same offline catalogue and Rust selector as the main app. */
final class LabStops {
    static final String ID = "stop-names";
    private static final float MIN_ZOOM = 15.5f;
    private static final String EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}";
    private static final String TAG = "SloiNativeStops";

    private final AssetManager assets;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "sloi-lab-stops");
        thread.setDaemon(true);
        return thread;
    });

    // State and MapLibre objects are confined to the UI thread.
    private Style style;
    private GeoJsonSource source;
    private SymbolLayer layer;
    private Future<?> pending;
    private long generation;
    private boolean closed;
    private boolean ready;
    private int count;
    private String requested;
    private String displayed = EMPTY;

    LabStops(AssetManager assets) {
        this.assets = assets;
    }

    void attach(Style style, boolean dark) {
        if (closed) return;
        if (this.style != style || source == null) {
            invalidate();
            this.style = style;
            ready = false;
            count = 0;
            displayed = EMPTY;
            source = new GeoJsonSource(ID, EMPTY);
            style.addSource(source);
            layer = new SymbolLayer(ID, ID).withProperties(
                textField(get("label")),
                textFont(new String[] {"Noto Sans Regular"}),
                textSize(12f),
                textMaxWidth(12f),
                textPadding(5f),
                textPitchAlignment("viewport"),
                textRotationAlignment("viewport"),
                textHaloWidth(1.5f)
            );
            layer.setMinZoom(MIN_ZOOM);
            style.addLayer(layer);
        }
        layer.setProperties(
            textColor(dark ? "#aac3d6" : "#425f76"),
            textHaloColor(dark ? "#1d232b" : "#f7f8fa")
        );
    }

    void update(MapLibreMap map) {
        if (closed || source == null || map.getStyle() != style) return;
        String path = viewport(map);
        if (path == null) {
            invalidate();
            render(EMPTY, 0);
            return;
        }
        if (path.equals(requested) && (ready || pending != null)) return;

        invalidate();
        requested = path;
        ready = false;
        long ticket = generation;
        pending = worker.submit(() -> {
            String json = null;
            int visible = 0;
            try {
                byte[] bytes = StopNameLayer.read(assets, path);
                if (bytes != null) {
                    String result = new String(bytes, StandardCharsets.UTF_8);
                    visible = new JSONObject(result).getJSONArray("features").length();
                    json = result;
                } else {
                    Log.e(TAG, "Rust stop index is unavailable");
                }
            } catch (Exception | LinkageError failure) {
                Log.e(TAG, "Could not query stop names", failure);
            }
            String result = json;
            int total = visible;
            main.post(() -> {
                if (closed || ticket != generation) return;
                pending = null;
                if (map.getStyle() != style || !path.equals(viewport(map))) {
                    requested = null;
                    return;
                }
                if (result != null) {
                    render(result, total);
                } else {
                    requested = null;
                }
            });
        });
    }

    private static String viewport(MapLibreMap map) {
        double zoom = map.getCameraPosition().zoom;
        if (zoom < MIN_ZOOM || !Double.isFinite(zoom)) return null;
        LatLngBounds bounds = map.getProjection().getVisibleRegion().latLngBounds;
        // Restrict the query to the coverage of the bundled Petersburg catalogue.
        double west = Math.max(29, bounds.getLonWest());
        double east = Math.min(32, bounds.getLonEast());
        double south = Math.max(59, bounds.getLatSouth());
        double north = Math.min(61, bounds.getLatNorth());
        if (!Double.isFinite(west) || !Double.isFinite(east)
            || !Double.isFinite(south) || !Double.isFinite(north)
            || west > east || south > north) return null;
        return zoom + "/" + west + "/" + south + "/" + east + "/" + north;
    }

    private void render(String json, int visible) {
        if (!displayed.equals(json)) {
            source.setGeoJson(json);
            displayed = json;
        }
        count = visible;
        ready = true;
    }

    private void invalidate() {
        generation++;
        requested = null;
        if (pending != null) pending.cancel(false);
        pending = null;
    }

    boolean ready() { return ready; }
    int count() { return count; }

    void close() {
        if (closed) return;
        closed = true;
        invalidate();
        ready = false;
        count = 0;
        style = null;
        source = null;
        layer = null;
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }
}
