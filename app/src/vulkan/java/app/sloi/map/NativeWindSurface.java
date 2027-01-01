package app.sloi.map;

import android.graphics.Bitmap;
import android.util.Log;
import org.maplibre.android.maps.Style;

/** Georeferenced speed tint. Street wind goes below buildings and elevated
 * slices are masked by the solids at their own height, including over roofs. */
final class NativeWindSurface {
    // 0 masks walls. All other pixels are one of 255 speeds and nine
    // possible edge opacities. Never interpolate the ramp per frame on UI.
    private static final int[] DAY = palette(false), NIGHT = palette(true);

    private static int[] palette(boolean dark) {
        int[] colors = new int[9 * 256];
        for (int value = 1; value <= 255; value++) {
            double speed = (value - 1) / 127.;
            int color = NativeWindMesh.color(speed, dark);
            double strength = speed < 1 ? .21 + .16 * speed : .37 + .16 * Math.min(1, (speed - 1) / .6);
            for (int edge = 0; edge <= 8; edge++) {
                int alpha = (int) Math.round(255 * strength * Math.min(1, edge * .13));
                colors[edge * 256 + value] = alpha << 24 | color;
            }
        }
        return colors;
    }

    static int[] pixels(byte[] ratios, int w, int h, boolean dark) {
        int[] colors = dark ? NIGHT : DAY;
        int[] pixels = new int[w * h];
        for (int y = 0, i = 0; y < h; y++) {
            int row = Math.min(8, Math.min(y, h - 1 - y));
            for (int x = 0; x < w; x++, i++) {
                int edge = Math.min(row, Math.min(x, w - 1 - x));
                pixels[i] = colors[edge * 256 + (ratios[i] & 255)];
            }
        }
        return pixels;
    }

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
        int[] pixels = pixels(field.ratios(), w, h, dark);
        Bitmap bitmap = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
        if (raster.put(style, NativeWindPlane.tint(g), bitmap, field.level() > 0))
            shown = field.ratios();
    }
}
