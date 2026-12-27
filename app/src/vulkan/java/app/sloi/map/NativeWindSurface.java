package app.sloi.map;

import android.graphics.Bitmap;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngQuad;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.RasterLayer;
import org.maplibre.android.style.sources.ImageSource;

import static org.maplibre.android.style.layers.PropertyFactory.*;

/** Georeferenced continuous speed tint below map buildings and symbols. No frame-by-frame uploads. */
final class NativeWindSurface {
    private static final String ID = "native-wind-speed";
    private ImageSource source;
    private RasterLayer layer;
    private NativeOutdoorWindField.Result shown;
    private boolean visible, night;

    void detach() {
        source = null;
        layer = null;
        shown = null;
        visible = false;
    }

    void hide() {
        if (visible && layer != null) layer.setProperties(visibility("none"));
        visible = false;
        shown = null;
    }

    void show(Style style, NativeOutdoorWindField.Result field, boolean dark) {
        if (field == null || field.ratios() == null || style == null) { hide(); return; }
        if (visible && shown == field && night == dark) return;
        night = dark;
        var g = field.model().grid();
        int w = g.width(), h = g.height();
        double north = g.lat() + h * g.dy() / 2, south = g.lat() - h * g.dy() / 2;
        double west = g.lon() - w * g.dx() / 2, east = g.lon() + w * g.dx() / 2;
        LatLngQuad bounds = new LatLngQuad(new LatLng(north, west), new LatLng(north, east),
            new LatLng(south, east), new LatLng(south, west));
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) {
            int value = field.ratios()[i] & 255;
            if (value == 0) continue;
            double speed = (value - 1) / 127.;
            int x = i % w, y = i / w;
            int edge = Math.min(Math.min(x, w - 1 - x), Math.min(y, h - 1 - y));
            double strength = speed < 1 ? .21 + .16 * speed : .37 + .16 * Math.min(1, (speed - 1) / .6);
            int alpha = (int) Math.round(255 * strength * Math.min(1, edge * .13));
            pixels[i] = alpha << 24 | NativeWindMesh.color(speed, dark);
        }
        Bitmap bitmap = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
        if (source == null) {
            source = new ImageSource(ID, bounds, bitmap);
            layer = new RasterLayer(ID, ID).withProperties(rasterFadeDuration(0f));
            style.addSource(source);
            // Above roads, below extrusions and text. A street is part of the speed field.
            if (style.getLayer("basemap-volumes") != null) style.addLayerBelow(layer, "basemap-volumes");
            else style.addLayer(layer);
        } else {
            source.setCoordinates(bounds);
            source.setImage(bitmap);
            if (!visible) layer.setProperties(visibility("visible"));
        }
        visible = true;
        shown = field;
    }
}
