package app.sloi.map;

import android.graphics.Bitmap;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngQuad;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.RasterLayer;
import org.maplibre.android.style.sources.ImageSource;

import static org.maplibre.android.style.layers.PropertyFactory.*;

/** One geographic extent per source. Never move an old image to the next
 * district while its replacement pixels are still being uploaded. */
final class NativeWindRaster {
    private static final String BUILDINGS = "basemap-volumes";
    private final String prefix;
    private final boolean paths;
    private Style owner;
    private ImageSource source;
    private RasterLayer layer;
    private NativeWindPlane plane;
    private boolean upper, visible, alternate;

    NativeWindRaster(String prefix, boolean paths) {
        this.prefix = prefix;
        this.paths = paths;
    }

    boolean visible() { return visible; }
    boolean upper() { return upper; }

    void detach() {
        owner = null;
        plane = null;
        source = null;
        layer = null;
        visible = false;
    }

    void visible(boolean value) {
        if (value == visible || layer == null) return;
        if (!owner.isFullyLoaded()) { detach(); return; }
        layer.setProperties(visibility(value ? "visible" : "none"));
        visible = value;
    }

    private String id(boolean next) { return prefix + (next ? "-b" : "-a"); }

    private void remove(String id) {
        if (owner.getLayer(id) != null) owner.removeLayer(id);
        if (owner.getSource(id) != null) owner.removeSource(id);
    }

    void clear() {
        if (owner != null && owner.isFullyLoaded() && layer != null) remove(id(alternate));
        detach();
    }

    boolean put(Style style, NativeWindPlane area, Bitmap pixels, boolean above) {
        if (style == null || !style.isFullyLoaded()) return false;
        if (owner != style) {
            detach();
            owner = style;
        }
        if (area.equals(plane) && upper == above) {
            source.setImage(pixels);
            visible(true);
            return true;
        }
        String id = id(!alternate);
        LatLngQuad extent = new LatLngQuad(new LatLng(area.north(),area.west()),
            new LatLng(area.north(),area.east()), new LatLng(area.south(),area.east()),
            new LatLng(area.south(),area.west()));
        remove(id);
        ImageSource fresh = new ImageSource(id, extent, pixels);
        RasterLayer next = new RasterLayer(id,id).withProperties(rasterFadeDuration(0f));
        style.addSource(fresh);
        try {
            // Ground paths pass behind buildings. A slice above the rooftops
            // is masked by its own walls. Keep the probe above both.
            if (!above && style.getLayer(BUILDINGS) != null) style.addLayerBelow(next, BUILDINGS);
            else if (above && !paths && style.getLayer(BUILDINGS) != null) style.addLayerAbove(next, BUILDINGS);
            else if (style.getLayer(NativeWindPin.BOTTOM_LAYER) != null)
                style.addLayerBelow(next, NativeWindPin.BOTTOM_LAYER);
            else style.addLayer(next);
        } catch (RuntimeException invalid) {
            remove(id);
            throw invalid;
        }
        if (layer != null) remove(id(alternate));
        alternate = !alternate;
        plane = area;
        source = fresh;
        layer = next;
        upper = above;
        visible = true;
        return true;
    }
}
