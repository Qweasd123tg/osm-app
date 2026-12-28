package app.sloi.map;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.Log;

import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.layers.Layer;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonOptions;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.FeatureCollection;
import org.maplibre.geojson.Point;

import java.util.HashMap;
import java.util.Locale;

import static org.maplibre.android.style.expressions.Expression.get;
import static org.maplibre.android.style.expressions.Expression.toColor;
import static org.maplibre.android.style.layers.PropertyFactory.*;

/** The wind probe shares MapLibre's camera and rendered frame with the map itself. */
final class NativeWindPin {
    private static final String SOURCE = "native-wind-pin";
    static final String BOTTOM_LAYER = SOURCE + "-shadow";
    private static final String BODY = SOURCE + "-body";
    private static final String RING = SOURCE + "-ring";
    private static final String GLYPH = SOURCE + "-glyph";
    private static final String[] LAYERS = {BOTTOM_LAYER, BODY, RING, GLYPH};
    private static final int SPRITE_SCALE = 3;

    private Style style;
    private GeoJsonSource source;
    private Layer[] layers;
    private Pose shown;
    private boolean visible, failed;

    /** World bearing, clockwise from geographic north. A nonfinite bearing gets a dot. */
    boolean show(Style value, double lon, double lat, double bearing, int band, boolean dark) {
        if (style != value) {
            detach();
            style = value;
        }
        if (value == null || !value.isFullyLoaded() || failed) return false;
        Pose next = Pose.at(lon, lat, bearing, band, dark);
        if (next == null) {
            hide();
            return false;
        }
        if (visible && next.equals(shown)) return true;
        try {
            if (source == null) install(next);
            else {
                // One source update moves the entire marker without resampling
                // the camera or uploading its artwork. Theme and heading are
                // properties of that same point, so they change together.
                if (!next.equals(shown)) source.setGeoJson(next.feature());
                if (!visible) setVisible(true);
            }
            shown = next;
            visible = true;
            return true;
        } catch (RuntimeException | LinkageError problem) {
            disable(problem);
            return false;
        }
    }

    void hide() {
        if (!visible) return;
        visible = false;
        if (style != null && style.isFullyLoaded()) {
            try {
                setVisible(false);
            } catch (RuntimeException | LinkageError problem) {
                disable(problem);
            }
        }
    }

    /** A replaced style owns its old native objects. Drop Java references here. */
    void detach() {
        style = null;
        source = null;
        layers = null;
        shown = null;
        visible = failed = false;
    }

    private void install(Pose first) {
        // Be able to reattach to the same live style after a detach as well
        // as install into a freshly loaded one.
        GeoJsonSource existing = style.getSourceAs(SOURCE);
        if (existing != null) {
            Layer[] installed = new Layer[LAYERS.length];
            boolean complete = true;
            for (int i = 0; i < LAYERS.length; i++) {
                installed[i] = style.getLayer(LAYERS[i]);
                complete &= installed[i] != null;
            }
            if (complete) {
                source = existing;
                layers = installed;
                source.setGeoJson(first.feature());
                setVisible(true);
                return;
            }
            removeLayers();
        }

        HashMap<String, Bitmap> images = new HashMap<>();
        for (boolean dark : new boolean[]{false, true}) {
            for (int band = 0; band < 3; band++) {
                int ink = color(band, dark);
                images.put(imageId(band, dark, false), sprite(ink, false));
                images.put(imageId(band, dark, true), sprite(ink, true));
            }
        }
        style.addImages(images);
        source = new GeoJsonSource(SOURCE, first.feature(), new GeoJsonOptions()
            .withMaxZoom(22).withTolerance(0f).withSynchronousUpdate(true));
        style.addSource(source);

        CircleLayer shadow = circle(BOTTOM_LAYER, 19f).withProperties(
            circleColor(0x24162139), circleTranslate(new Float[]{0f, 1f}),
            circleTranslateAnchor("viewport"));
        CircleLayer body = circle(BODY, 17.5f).withProperties(
            circleColor(toColor(get("surface"))));
        // MapLibre strokes expand outwards from the circle radius. This
        // reproduces the previous centered 2.2dp stroke of radius 14.5dp.
        CircleLayer ring = circle(RING, 13.4f).withProperties(
            circleColor(Color.TRANSPARENT), circleStrokeWidth(2.2f),
            circleStrokeColor(toColor(get("ink"))));
        SymbolLayer glyph = new SymbolLayer(GLYPH, SOURCE).withProperties(
            iconImage(get("image")), iconRotate(get("bearing")),
            iconSize(1f), iconAnchor("center"), iconPadding(0f),
            iconPitchAlignment("viewport"), iconRotationAlignment("map"),
            iconKeepUpright(false), iconAllowOverlap(true), iconIgnorePlacement(true));
        layers = new Layer[]{shadow, body, ring, glyph};
        for (Layer layer : layers) style.addLayer(layer);
    }

    private static CircleLayer circle(String id, float radius) {
        return new CircleLayer(id, SOURCE).withProperties(circleRadius(radius),
            circlePitchAlignment("viewport"), circlePitchScale("viewport"));
    }

    private void setVisible(boolean show) {
        for (Layer layer : layers) layer.setProperties(visibility(show ? "visible" : "none"));
    }

    private void disable(Throwable problem) {
        failed = true;
        visible = false;
        if (style != null && style.isFullyLoaded()) {
            // An interrupted installation or source update must not leave a
            // stale map marker alongside the Android fallback marker.
            try {
                removeLayers();
            } catch (RuntimeException | LinkageError cleanup) {
                problem.addSuppressed(cleanup);
            }
        }
        source = null;
        layers = null;
        shown = null;
        Log.w("SloiWind", "Map wind probe unavailable", problem);
    }

    private void removeLayers() {
        GeoJsonSource existing = style.getSourceAs(SOURCE);
        // Clear the point first. Still attempt to remove its layers if a
        // failed source update was what caused the fallback.
        try {
            if (existing != null) existing.setGeoJson(FeatureCollection.fromFeatures(new Feature[0]));
        } finally {
            for (int i = LAYERS.length - 1; i >= 0; i--)
                if (style.getLayer(LAYERS[i]) != null) style.removeLayer(LAYERS[i]);
            if (existing != null) style.removeSource(existing);
        }
    }

    private static int color(int band, boolean dark) {
        return 0xff000000 | NativeWindMesh.color(band == 0 ? 0 : band == 1 ? 1 : 1.35, dark);
    }

    private static String rgb(int ink) {
        return String.format(Locale.ROOT, "#%06x", ink & 0xffffff);
    }

    private static String imageId(int band, boolean dark, boolean arrow) {
        return GLYPH + "-" + band + (dark ? "-dark" : "-light") + (arrow ? "-arrow" : "-dot");
    }

    private static Bitmap sprite(int ink, boolean arrow) {
        // Logical size is independent of the device density and map zoom.
        // A high-density sprite keeps its rounded ends crisp on the map.
        Bitmap bitmap = Bitmap.createBitmap(20 * SPRITE_SCALE, 20 * SPRITE_SCALE, Bitmap.Config.ARGB_8888);
        bitmap.setDensity(160 * SPRITE_SCALE);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(SPRITE_SCALE, SPRITE_SCALE);
        canvas.translate(10, 10);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(ink);
        if (arrow) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.2f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            // The unrotated sprite points towards geographic north.
            Path path = new Path();
            path.moveTo(0, 7);
            path.lineTo(0, -7);
            path.moveTo(-6, -1);
            path.lineTo(0, -7);
            path.lineTo(6, -1);
            canvas.drawPath(path, paint);
        } else canvas.drawCircle(0, 0, 3, paint);
        return bitmap;
    }

    record Pose(double lon, double lat, float bearing, int band, boolean dark) {
        static Pose at(double lon, double lat, double bearing, int band, boolean dark) {
            if (!Double.isFinite(lon) || !Double.isFinite(lat) || Math.abs(lat) > 90) return null;
            double wrappedLon = NativeWindViewport.wrap(lon % 360.0);
            float heading = Float.NaN;
            if (Double.isFinite(bearing)) {
                // Adding the screen-relative bearing back to the camera
                // heading can introduce minute floating point differences.
                // Round to 0.01° so those do not trigger a map source update.
                double angle = (bearing % 360 + 360) % 360;
                heading = (float) (Math.round(angle * 100) % 36000 / 100.0);
            }
            return new Pose(wrappedLon == 0 ? 0 : wrappedLon, lat == 0 ? 0 : lat,
                heading, Math.max(0, Math.min(2, band)), dark);
        }

        Feature feature() {
            boolean arrow = Float.isFinite(bearing);
            Feature point = Feature.fromGeometry(Point.fromLngLat(lon, lat), null, "wind-probe");
            point.addNumberProperty("bearing", arrow ? bearing : 0);
            point.addStringProperty("image", imageId(band, dark, arrow));
            point.addStringProperty("surface", dark ? "#1a202c" : "#ffffff");
            point.addStringProperty("ink", rgb(color(band, dark)));
            return point;
        }
    }
}
