package app.sloi.map;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;

import androidx.core.graphics.PathParser;
import java.util.HashMap;
import java.util.Map;

/** Render the same filled vectors used by the original map, also on Android fallback views. */
final class ClassicMapIcons {
    private static final Map<String,Icon> icons = new HashMap<>();

    static final class Part {
        final Path path;
        final int fill;
        final boolean backing;

        Part(String svg, boolean evenOdd, int fill, boolean backing) {
            path = PathParser.createPathFromPathData(svg);
            if (evenOdd) path.setFillType(Path.FillType.EVEN_ODD);
            this.fill = fill;
            this.backing = backing;
        }
    }
    record Icon(float x, float y, float width, float height, Part... parts) {}

    private static synchronized Icon lookup(String key) {
        return icons.computeIfAbsent(key, ClassicIconData::get);
    }

    static boolean draw(Canvas canvas, String name, int color, float left, float top, float size) {
        return draw(canvas, name, color, left, top, size, 255, null);
    }

    static boolean draw(Canvas canvas, String name, int color, float left, float top, float size,
                        int alpha, ColorFilter filter) {
        Icon icon = name == null ? null : lookup(name);
        if (icon == null || size <= 0) return false;
        int ink = color;
        if (name.equals("MAP_BUS_STOP")) {
            ink = color == 0xff64828c ? 0xff202122 :
                (Color.luminance(color) > Math.sqrt(1.05 * .05877) - .05 ? 0xff111820 : Color.WHITE);
        }
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColorFilter(filter);
        float scale = size / Math.max(icon.width, icon.height);
        int previous = canvas.save();
        canvas.translate(left + (size - icon.width * scale) / 2, top + (size - icon.height * scale) / 2);
        canvas.scale(scale, scale);
        if (name.startsWith("MAP_METRO_")) canvas.clipRect(0, 0, icon.width, icon.height);
        canvas.translate(-icon.x, -icon.y);
        for (Part part : icon.parts) {
            int fill = part.fill != 0 ? part.fill : part.backing ? color : ink;
            paint.setColor(fill);
            paint.setAlpha(Color.alpha(fill) * alpha / 255);
            canvas.drawPath(part.path, paint);
            if (part.fill == 0xff326995) {
                canvas.clipPath(part.path);
                paint.setColor(0xff8bceff);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.25f);
                paint.setStrokeJoin(Paint.Join.ROUND);
                canvas.drawPath(part.path, paint);
            }
        }
        canvas.restoreToCount(previous);
        return true;
    }
}
