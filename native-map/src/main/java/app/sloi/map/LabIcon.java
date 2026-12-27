package app.sloi.map;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

/** Small, density-independent controls; no font-dependent symbols. */
final class LabIcon extends Drawable {
    enum Kind { SEARCH, LOCATION, BOOKMARK, LAYERS, ROUTE, BUS }
    private final Kind kind;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    LabIcon(Kind kind, int size, int color) {
        this.kind = kind;
        setBounds(0, 0, size, size);
        paint.setColor(color);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(2.1f);
        paint.setStyle(Paint.Style.STROKE);
    }

    @Override public void draw(Canvas c) {
        c.save();
        c.translate(getBounds().left, getBounds().top);
        c.scale(getBounds().width() / 24f, getBounds().height() / 24f);
        path.rewind();
        switch (kind) {
            case SEARCH -> {
                c.drawCircle(10.5f, 10.5f, 6.7f, paint);
                c.drawLine(15.5f, 15.5f, 21, 21, paint);
            }
            case LOCATION -> {
                c.drawCircle(12, 12, 7.4f, paint);
                c.drawLine(12, 1.5f, 12, 4, paint);
                c.drawLine(12, 20, 12, 22.5f, paint);
                c.drawLine(1.5f, 12, 4, 12, paint);
                c.drawLine(20, 12, 22.5f, 12, paint);
                paint.setStyle(Paint.Style.FILL);
                c.drawCircle(12, 12, 3.5f, paint);
                paint.setStyle(Paint.Style.STROKE);
            }
            case BOOKMARK -> {
                paint.setStyle(Paint.Style.FILL);
                path.moveTo(5, 21);
                path.lineTo(5, 5);
                path.quadTo(5, 2.5f, 7.5f, 2.5f);
                path.lineTo(16.5f, 2.5f);
                path.quadTo(19, 2.5f, 19, 5);
                path.lineTo(19, 21);
                path.lineTo(12, 17);
                path.close();
                c.drawPath(path, paint);
            }
            case LAYERS -> {
                paint.setStyle(Paint.Style.FILL);
                path.moveTo(2, 8);
                path.lineTo(12, 1.8f);
                path.lineTo(22, 8);
                path.lineTo(12, 14.2f);
                path.close();
                c.drawPath(path, paint);
                paint.setStyle(Paint.Style.STROKE);
                path.rewind();
                path.moveTo(3, 14);
                path.lineTo(12, 20);
                path.lineTo(21, 14);
                c.drawPath(path, paint);
            }
            case BUS -> {
                paint.setStyle(Paint.Style.FILL);
                path.setFillType(Path.FillType.EVEN_ODD);
                path.addRoundRect(4, 2.5f, 20, 20, 4, 4, Path.Direction.CW);
                path.addRoundRect(6, 6, 18, 12.5f, 1.1f, 1.1f, Path.Direction.CW);
                path.addCircle(8, 16, 1.3f, Path.Direction.CW);
                path.addCircle(16, 16, 1.3f, Path.Direction.CW);
                c.drawPath(path, paint);
                c.drawRoundRect(6, 18, 9, 22, 1, 1, paint);
                c.drawRoundRect(15, 18, 18, 22, 1, 1, paint);
            }
            case ROUTE -> {
                c.drawCircle(5, 18, 2, paint);
                c.drawCircle(19, 6, 2, paint);
                path.moveTo(5, 16); path.lineTo(5, 9);
                path.cubicTo(5, 4, 12, 4, 12, 9);
                path.lineTo(12, 15);
                path.cubicTo(12, 20, 19, 20, 19, 15);
                path.lineTo(19, 8); c.drawPath(path, paint);
            }
        }
        c.restore();
    }
    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
