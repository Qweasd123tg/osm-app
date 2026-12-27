package app.sloi.map;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;

import java.util.Locale;

/** Same 100 dp span as the classic map and its layer distance controls. */
class LabScale extends View {
    private static final Locale NUMBER_FORMAT = Locale.ROOT;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float d;
    private int meters;
    private String label = "";

    LabScale(Context context) {
        super(context);
        d = getResources().getDisplayMetrics().density;
        paint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        paint.setTextSize(11 * d);
        paint.setStrokeWidth(2f * d);
    }
    void distance(double next) {
        int m = Math.max(1, (int)Math.round(next));
        if (meters == m) return;
        meters = m;
        String value = m < 1000 ? m + " м" : m < 10_000 ?
            String.format(NUMBER_FORMAT, "%.1f км", m / 1000.0) : Math.round(m / 1000.0) + " км";
        if (value.equals(label)) return;
        label = value;
        setContentDescription("Масштаб " + label);
        invalidate();
    }
    String label() { return label; }
    int ink() { return paint.getColor(); }

    void color(int value) {
        if (paint.getColor() == value) return;
        paint.setColor(value);
        invalidate();
    }
    @Override protected void onDraw(Canvas c) {
        c.drawText(label, d * 7, d * 15, paint);
        c.drawLine(8*d, 23*d, 106*d, 23*d, paint);
        c.drawLine(8*d, 19*d, 8*d, 24*d, paint);
        c.drawLine(106*d, 19*d, 106*d, 24*d, paint);
    }
}
