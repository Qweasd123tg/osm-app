package app.sloi.map;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;

import java.util.Locale;

/** Same 100 dp span as the classic map and its layer distance controls. */
class LabScale extends View {
    private static final Locale RU = Locale.forLanguageTag("ru");
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float d;
    private int meters;
    private String label = "";

    LabScale(Context context) {
        super(context);
        d = getResources().getDisplayMetrics().density;
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        paint.setTextSize(11 * d);
        paint.setStrokeWidth(1.35f * d);
    }
    void distance(double next) {
        int m = Math.max(1, (int)Math.round(next));
        if (meters == m) return;
        meters = m;
        String value = m < 1000 ? m + " м" : m < 10_000 ?
            String.format(RU, "%.1f км", m / 1000.0) : Math.round(m / 1000.0) + " км";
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
        c.drawText(label, d * 7, d * 13, paint);
        c.drawLine(7*d, 22*d, 107*d, 22*d, paint);
        c.drawLine(7*d, 18*d, 7*d, 22*d, paint);
        c.drawLine(107*d, 18*d, 107*d, 22*d, paint);
    }
}
