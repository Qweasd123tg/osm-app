package app.sloi.map;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Compact, duration-weighted route overview with a single native drawing surface. */
class LabTimeline extends View {
    record Segment(String mode, String number, String color, double seconds) {}

    record Part(Segment segment, int fill, int ink, String full, String compact, String shortLabel) {}
    private static final int DEFAULT_FILL = 0xff737e92;

    private final float density;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path outline = new Path();
    private final RectF bar = new RectF();
    private final List<Part> parts;
    private final double totalSeconds;
    private final boolean dark;

    static LabTimeline create(Context context, List<Segment> segments, boolean dark) {
        return LabWidgets.from(context).timeline(context, segments, dark);
    }

    List<Part> parts() { return parts; }
    double totalSeconds() { return totalSeconds; }
    boolean dark() { return dark; }

    LabTimeline(Context context, String geoJson, boolean dark) {
        this(context, parse(geoJson), dark);
    }

    LabTimeline(Context context, List<Segment> segments, boolean dark) {
        super(context);
        this.dark = dark;
        density = getResources().getDisplayMetrics().density;
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12,
            getResources().getDisplayMetrics()));
        paint.setTextAlign(Paint.Align.CENTER);

        double total = 0;
        List<Part> rows = new ArrayList<>();
        List<String> spoken = new ArrayList<>();
        for (Segment segment : segments) {
            if (!validDuration(segment.seconds())) continue;
            int fill = fill(segment, dark);
            String minute = minutes(segment.seconds());
            String number = segment.number();
            boolean numbered = !number.isEmpty();
            String full = numbered ? number + " · " + minute + " мин" : minute + " мин";
            String compact = numbered ? number + " · " + minute + "′" : minute + "′";
            rows.add(new Part(segment, fill, ink(fill), full, compact, numbered ? number : minute + "′"));
            total += segment.seconds();
            spoken.add(name(segment.mode()) + (numbered ? " " + number : "") + ", " + minute + " мин");
        }
        totalSeconds = total;
        parts = Collections.unmodifiableList(rows);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription(spoken.isEmpty() ? "Время участков неизвестно" : String.join(". ", spoken));
    }

    /**
     * Read only route properties. Geometry can be large, so skip its JSON
     * tokens without constructing coordinate objects. Call from the planning
     * worker and pass the resulting list to the view when possible.
     */
    static List<Segment> parse(String geoJson) {
        if (geoJson == null || geoJson.isEmpty()) return Collections.emptyList();
        List<Segment> result = new ArrayList<>();
        try (JsonReader reader = new JsonReader(new StringReader(geoJson))) {
            reader.beginObject();
            while (reader.hasNext()) {
                if (!"features".equals(reader.nextName()) || reader.peek() != JsonToken.BEGIN_ARRAY) {
                    reader.skipValue();
                    continue;
                }
                reader.beginArray();
                while (reader.hasNext()) {
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                        reader.skipValue();
                        continue;
                    }
                    reader.beginObject();
                    while (reader.hasNext()) {
                        if ("properties".equals(reader.nextName()) && reader.peek() == JsonToken.BEGIN_OBJECT) {
                            readProperties(reader, result);
                        } else reader.skipValue();
                    }
                    reader.endObject();
                }
                reader.endArray();
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) return Collections.emptyList();
        } catch (IOException | IllegalStateException | NumberFormatException invalid) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(result);
    }

    private static void readProperties(JsonReader reader, List<Segment> result) throws IOException {
        String mode = "", number = "", color = "";
        double duration = 0, wait = 0;
        reader.beginObject();
        while (reader.hasNext()) {
            String field = reader.nextName();
            JsonToken type = reader.peek();
            if (field.equals("duration") || field.equals("waitBefore")) {
                if (type == JsonToken.NUMBER) {
                    double value = reader.nextDouble();
                    if (field.equals("duration")) duration = value;
                    else wait = value;
                } else reader.skipValue();
            } else if ((field.equals("mode") || field.equals("number") || field.equals("color"))
                    && (type == JsonToken.STRING || type == JsonToken.NUMBER)) {
                String value = reader.nextString();
                switch (field) {
                    case "mode" -> mode = value;
                    case "number" -> number = value;
                    case "color" -> color = value;
                }
            } else reader.skipValue();
        }
        reader.endObject();
        if (validDuration(wait)) append(result, new Segment("wait", "", "", wait));
        if (validDuration(duration)) append(result, new Segment(mode, number, color, duration));
    }

    private static void append(List<Segment> result, Segment segment) {
        // Adjacent walking stages use one uninterrupted part of the timeline.
        if (segment.mode().equals("walk") && !result.isEmpty()) {
            int last = result.size() - 1;
            Segment previous = result.get(last);
            if (previous.mode().equals("walk")) {
                result.set(last, new Segment("walk", "", segment.color(), previous.seconds() + segment.seconds()));
                return;
            }
        }
        result.add(segment);
    }

    private static boolean validDuration(double seconds) {
        return Double.isFinite(seconds) && seconds > 0;
    }

    static String minutes(double seconds) {
        return seconds < 60 ? "<1" : Long.toString(Math.round(seconds / 60));
    }

    private static String name(String mode) {
        return switch (mode) {
            case "walk" -> "Пешком";
            case "bike" -> "Велосипед";
            case "wait" -> "Ожидание";
            case "bus" -> "Автобус";
            case "tram" -> "Трамвай";
            case "trolley" -> "Троллейбус";
            case "metro" -> "Метро";
            default -> "Участок пути";
        };
    }

    private static int fill(Segment segment, boolean dark) {
        return switch (segment.mode()) {
            case "walk" -> 0xff198452;
            case "bike" -> 0xff117970;
            case "wait" -> dark ? 0xff505b77 : 0xffdce1f0;
            default -> parseColor(segment.color());
        };
    }

    private static int parseColor(String color) {
        if (color.length() == 7 && color.matches("#[0-9a-fA-F]{6}"))
            return 0xff000000 | Integer.parseInt(color.substring(1), 16);
        return DEFAULT_FILL;
    }

    private static int ink(int fill) {
        // Use relative luminance so labels remain readable even on yellow lines.
        double light = .2126 * linear((fill >> 16) & 255)
            + .7152 * linear((fill >> 8) & 255) + .0722 * linear(fill & 255);
        return light > .179 ? 0xff101827 : 0xffffffff;
    }

    private static double linear(int value) {
        double c = value / 255.0;
        return c <= .04045 ? c / 12.92 : Math.pow((c + .055) / 1.055, 2.4);
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
            ? Math.round(240 * density) : MeasureSpec.getSize(widthMeasureSpec);
        int height = Math.round((parts.isEmpty() ? 0 : 36) * density);
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec));
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        float inset = Math.min(2 * density, height / 4f);
        bar.set(0, inset, width, height - inset);
        outline.reset();
        outline.addRoundRect(bar, 8 * density, 8 * density, Path.Direction.CW);
    }

    /**
     * Absolute cumulative time gives exact section boundaries across the view.
     * A tiny interval stays tiny, and the final section reaches the right edge.
     */
    static double fraction(double time, double total) {
        return total > 0 && Double.isFinite(total) ? Math.min(1, time / total) : 0;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (parts.isEmpty() || !validDuration(totalSeconds) || bar.width() <= 0 || bar.height() <= 0) return;
        int clipped = canvas.save();
        canvas.clipPath(outline);
        double elapsed = 0;
        float left = bar.left;
        for (int index = 0; index < parts.size(); index++) {
            Part part = parts.get(index);
            elapsed += part.segment().seconds();
            float right = index == parts.size() - 1 ? bar.right
                : bar.left + (float) (bar.width() * fraction(elapsed, totalSeconds));
            paint.setColor(part.fill());
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRect(left, bar.top, right, bar.bottom, paint);
            if (part.segment().mode().equals("wait")) hatch(canvas, left, right);
            if (index > 0 && right - left > 2 * density) {
                paint.setColor(dark ? 0xff272e3a : 0xfff7f8fa);
                canvas.drawRect(left, bar.top, left + density, bar.bottom, paint);
            }
            drawPartLabel(canvas, part, left, right);
            left = right;
        }
        canvas.restoreToCount(clipped);
    }

    private void hatch(Canvas canvas, float left, float right) {
        if (right - left < 4 * density) return;
        int saved = canvas.save();
        canvas.clipRect(left, bar.top, right, bar.bottom);
        paint.setColor(dark ? 0xff434d65 : 0xffcdd4e8);
        paint.setStrokeWidth(3 * density);
        for (float x = left - bar.height(); x < right; x += 9 * density)
            canvas.drawLine(x, bar.bottom, x + bar.height(), bar.top, paint);
        canvas.restoreToCount(saved);
    }

    private void drawPartLabel(Canvas canvas, Part part, float left, float right) {
        float width = right - left - 8 * density;
        if (width <= 0) return;
        float iconWidth = 15 * density, gap = 4 * density;
        String label = "";
        boolean icon = false;
        for (String candidate : new String[] {part.full(), part.compact(), part.shortLabel()}) {
            float textWidth = paint.measureText(candidate);
            if (width >= textWidth) {
                label = candidate;
                icon = width >= textWidth + gap + iconWidth;
                break;
            }
        }
        if (label.isEmpty()) icon = width >= iconWidth;
        if (!icon && label.isEmpty()) return;

        int saved = canvas.save();
        canvas.clipRect(left, bar.top, right, bar.bottom);
        float textWidth = paint.measureText(label);
        float combined = textWidth + (icon ? iconWidth + (label.isEmpty() ? 0 : gap) : 0);
        float textLeft = (left + right - combined) / 2;
        paint.setColor(part.ink());
        if (icon) {
            drawIcon(canvas, part.segment().mode(), textLeft, bar.centerY());
            textLeft += iconWidth + gap;
        }
        paint.setStyle(Paint.Style.FILL);
        if (!label.isEmpty()) {
            float baseline = bar.centerY() - (paint.ascent() + paint.descent()) / 2;
            canvas.drawText(label, textLeft + textWidth / 2, baseline, paint);
        }
        canvas.restoreToCount(saved);
    }

    /** Small original vector pictograms in a 15dp icon box. */
    private void drawIcon(Canvas canvas, String mode, float left, float centerY) {
        int saved = canvas.save();
        canvas.translate(left, centerY - 7.5f * density);
        canvas.scale(density, density);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.5f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        switch (mode) {
            case "walk" -> {
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(8.6f, 2.3f, 1.5f, paint);
                paint.setStyle(Paint.Style.STROKE);
                canvas.drawLine(7.8f, 5, 6.6f, 9.2f, paint);
                canvas.drawLine(5, 7, 7.8f, 5, paint);
                canvas.drawLine(7.8f, 5, 10.2f, 7.3f, paint);
                canvas.drawLine(10.2f, 7.3f, 12.3f, 7.3f, paint);
                canvas.drawLine(6.6f, 9.2f, 4.4f, 13.7f, paint);
                canvas.drawLine(6.6f, 9.2f, 9.8f, 11.1f, paint);
                canvas.drawLine(9.8f, 11.1f, 10.8f, 13.7f, paint);
            }
            case "bike" -> {
                canvas.drawCircle(3.4f, 10.4f, 2.8f, paint);
                canvas.drawCircle(11.6f, 10.4f, 2.8f, paint);
                canvas.drawLine(3.4f, 10.4f, 6.1f, 5.6f, paint);
                canvas.drawLine(6.1f, 5.6f, 9, 10.4f, paint);
                canvas.drawLine(9, 10.4f, 3.4f, 10.4f, paint);
                canvas.drawLine(9, 10.4f, 10.2f, 4.2f, paint);
                canvas.drawLine(10.2f, 4.2f, 11.6f, 10.4f, paint);
                canvas.drawLine(10.2f, 4.2f, 12.2f, 4.2f, paint);
                canvas.drawLine(5.1f, 5.6f, 7, 5.6f, paint);
            }
            case "wait" -> {
                canvas.drawCircle(7.5f, 7.5f, 5.5f, paint);
                canvas.drawLine(7.5f, 7.5f, 7.5f, 4.1f, paint);
                canvas.drawLine(7.5f, 7.5f, 10.2f, 9.1f, paint);
            }
            default -> {
                canvas.drawRoundRect(3, 2.2f, 12, 12.2f, 2, 2, paint);
                canvas.drawLine(3.7f, 7.2f, 11.3f, 7.2f, paint);
                canvas.drawLine(4.6f, 12.2f, 4.6f, 13.5f, paint);
                canvas.drawLine(10.4f, 12.2f, 10.4f, 13.5f, paint);
                if (mode.equals("trolley") || mode.equals("tram")) {
                    canvas.drawLine(6.2f, 2.2f, 7.7f, .7f, paint);
                    canvas.drawLine(7.7f, .7f, 9.2f, 2.2f, paint);
                }
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(5.2f, 9.6f, .8f, paint);
                canvas.drawCircle(9.8f, 9.6f, .8f, paint);
            }
        }
        canvas.restoreToCount(saved);
    }
}
