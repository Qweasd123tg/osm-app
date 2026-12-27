package app.sloi.map;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

/** Small, density-independent controls; no font-dependent symbols. */
final class LabIcon extends Drawable {
    enum Kind { SEARCH, LOCATION, BOOKMARK, LAYERS, ROUTE, BUS, WALK, BIKE,
        SWAP, FIT, REFRESH, PIN, FILTERS, SORT, START, CLOSE, EXPAND }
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
            case WALK -> {
                paint.setStyle(Paint.Style.FILL);
                c.drawCircle(13, 4, 2.4f, paint);
                paint.setStyle(Paint.Style.STROKE);
                c.drawLine(12,8,9,14,paint);
                c.drawLine(12,8,7,11,paint);
                c.drawLine(12,8,16,12,paint);
                c.drawLine(16,12,20,12,paint);
                c.drawLine(9,14,6,21,paint);
                c.drawLine(9,14,15,18,paint);
                c.drawLine(15,18,16,22,paint);
            }
            case BIKE -> {
                c.drawCircle(6, 17, 4, paint);
                c.drawCircle(19, 17, 4, paint);
                path.moveTo(6,17);path.lineTo(10,10);path.lineTo(15,17);path.lineTo(6,17);
                path.moveTo(15,17);path.lineTo(16,7);path.lineTo(19,17);
                path.moveTo(8,10);path.lineTo(12,10);path.moveTo(16,7);path.lineTo(20,7);
                c.drawPath(path,paint);
            }
            case SWAP -> {
                path.moveTo(8,4);path.lineTo(8,20);path.moveTo(3,9);path.lineTo(8,4);path.lineTo(13,9);
                path.moveTo(16,4);path.lineTo(16,20);path.moveTo(11,15);path.lineTo(16,20);path.lineTo(21,15);
                c.drawPath(path,paint);
            }
            case FIT -> {
                path.moveTo(3,9);path.lineTo(3,3);path.lineTo(9,3);
                path.moveTo(15,3);path.lineTo(21,3);path.lineTo(21,9);
                path.moveTo(21,15);path.lineTo(21,21);path.lineTo(15,21);
                path.moveTo(9,21);path.lineTo(3,21);path.lineTo(3,15);
                c.drawPath(path,paint); c.drawCircle(12,12,3,paint);
            }
            case REFRESH -> {
                c.drawArc(4,4,20,20,42,285,false,paint);
                path.moveTo(20,3);path.lineTo(20,10);path.lineTo(13,10);c.drawPath(path,paint);
            }
            case PIN -> {
                path.moveTo(12,22);path.cubicTo(9,17,4,12,4,9);
                path.cubicTo(4,-.5f,20,-.5f,20,9);path.cubicTo(20,12,15,17,12,22);
                path.close();
                c.drawPath(path,paint);c.drawCircle(12,9,2.5f,paint);
            }
            case FILTERS -> {
                for (int i=0;i<2;i++) {
                    int x=i==0?8:16, y=7+i*10;
                    c.drawCircle(x,y,2.5f,paint);
                    c.drawLine(3,y,x-2.5f,y,paint);c.drawLine(x+2.5f,y,21,y,paint);
                }
            }
            case SORT -> {
                path.moveTo(4,5);path.lineTo(13,5);path.moveTo(4,11);path.lineTo(11,11);
                path.moveTo(4,17);path.lineTo(9,17);path.moveTo(19,4);path.lineTo(19,20);
                path.moveTo(15,16);path.lineTo(19,20);path.lineTo(23,16);c.drawPath(path,paint);
            }
            case START -> {
                paint.setStyle(Paint.Style.FILL);
                path.moveTo(3,10);path.lineTo(22,2);path.lineTo(14,22);path.lineTo(10,14);path.close();
                c.drawPath(path,paint);
            }
            case CLOSE -> {
                c.drawLine(5,5,19,19,paint);c.drawLine(19,5,5,19,paint);
            }
            case EXPAND -> {
                path.moveTo(5,9);path.lineTo(12,16);path.lineTo(19,9);c.drawPath(path,paint);
            }
        }
        c.restore();
    }
    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
