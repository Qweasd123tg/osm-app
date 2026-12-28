package app.sloi.map;

import android.graphics.Bitmap;
import android.util.Log;
import org.maplibre.android.maps.Style;

/** Georeferenced speed tint. Street wind goes below buildings and elevated
 * slices are masked by the solids at their own height, including over roofs. */
final class NativeWindSurface {
    private final NativeWindRaster raster = new NativeWindRaster("native-wind-speed", false);
    private byte[] shown;
    private boolean night, failed;

    void detach() { raster.detach(); shown = null; failed = false; }
    void hide() {
        shown = null;
        try { raster.clear(); }
        catch (RuntimeException | LinkageError invalidStyle) {
            raster.detach();
            Log.w("SloiWind", "Could not remove speed tint", invalidStyle);
        }
    }
    boolean visible() { return raster.visible(); }
    boolean upper() { return raster.upper(); }

    void show(Style style, NativeOutdoorWindField.Result field, boolean dark) {
        if (failed) return;
        try {
            update(style, field, dark);
        } catch (RuntimeException | LinkageError invalidStyle) {
            failed = true;
            hide();
            Log.w("SloiWind", "Speed tint unavailable for this style", invalidStyle);
        }
    }

    private void update(Style style, NativeOutdoorWindField.Result field, boolean dark) {
        if (field == null || field.ratios() == null || style == null) { hide(); return; }
        if (visible() && shown == field.ratios() && night == dark) return;
        night = dark;
        var g = field.model().grid();
        int w = g.width(), h = g.height();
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
        if (raster.put(style, NativeWindPlane.tint(g), bitmap, field.level() > 0))
            shown = field.ratios();
    }
}
