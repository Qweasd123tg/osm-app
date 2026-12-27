package app.sloi.map;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

/** Small, density-independent controls; no font-dependent symbols. */
final class LabIcon extends Drawable {
    enum Kind { SEARCH, LOCATION, BOOKMARK, LAYERS, ROUTE, BUS, WALK, BIKE,
        SWAP, FIT, REFRESH, PIN, FILTERS, SORT, START, CLOSE, EXPAND }
    private final String name;
    private final int color;
    private int alpha = 255;
    private ColorFilter filter;

    LabIcon(Kind kind, int size, int color) { this(kind.name(), size, color); }

    LabIcon(String name, int size, int color) {
        this.name = name;
        this.color = color;
        setBounds(0, 0, size, size);
    }

    @Override public void draw(Canvas c) {
        ClassicMapIcons.draw(c, name, color, getBounds().left, getBounds().top,
            Math.min(getBounds().width(), getBounds().height()), alpha, filter);
    }
    @Override public void setAlpha(int alpha) { this.alpha = alpha; invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { this.filter = filter; invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
