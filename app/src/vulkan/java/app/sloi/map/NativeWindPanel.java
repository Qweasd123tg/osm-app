package app.sloi.map;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;

/** Two small map surfaces. Keep the space between them transparent to map gestures. */
final class NativeWindPanel {
    record Hour(String label, String speed, boolean selected) {
        Hour {
            label = copy(label);
            speed = copy(speed);
        }
    }

    record Model(String chip, String title, String detail, String reference,
                 String source, double bearing, int band, List<Hour> hours, double openSpeed) {
        Model(String chip, String title, String detail, String reference,
              String source, double bearing, int band, List<Hour> hours) {
            this(chip, title, detail, reference, source, bearing, band, hours, Double.NaN);
        }

        Model {
            chip = copy(chip);
            title = copy(title);
            detail = copy(detail);
            reference = copy(reference);
            source = copy(source);
            if (!Double.isFinite(bearing) || bearing < 0) bearing = Double.NaN;
            else bearing = Math.round((bearing % 360) * 2) / 2.0 % 360;
            band = Math.max(0, Math.min(2, band));
            hours = hours == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(hours.subList(0, Math.min(25, hours.size()))));
            if (!Double.isFinite(openSpeed) || openSpeed < .1 || !Double.isFinite(2 * openSpeed))
                openSpeed = Double.NaN;
        }

        Model withScale(double openSpeed) {
            return new Model(chip, title, detail, reference, source, bearing, band, hours, openSpeed);
        }

        boolean hasScale() { return Double.isFinite(openSpeed); }

        String scaleMiddle() { return hasScale() ? speedLabel(openSpeed) : ""; }

        String scaleHigh() { return hasScale() ? "≥ " + speedLabel(2 * openSpeed) : ""; }

        String scaleDescription() {
            return hasScale() ? "Шкала скорости у земли. От 0 м/с до " + speedLabel(2 * openSpeed)
                + " и выше. На открытом месте " + scaleMiddle() : "";
        }
    }

    private static String speedLabel(double speed) {
        return String.format(Locale.forLanguageTag("ru"), "%.1f м/с", speed);
    }

    private static final String SCALE_LOW = "0 м/с";

    private record ScaleCopy(double speed, String middle, String high, String description) {
        private static final ScaleCopy EMPTY = new ScaleCopy(Double.NaN, "", "", "");
        static ScaleCopy of(Model model) {
            return model.hasScale() ? new ScaleCopy(model.openSpeed, model.scaleMiddle(),
                model.scaleHigh(), model.scaleDescription()) : EMPTY;
        }
    }

    private static String copy(String value) {
        return value == null ? "" : value;
    }

    private static final int EXPAND = 1, COLLAPSE = 2, SETTINGS = 3, ABOUT = 4, HOUR = 100;
    private final NativeMapActivity activity;
    private final FrameLayout host;
    private final IntConsumer action;
    private final View.OnLayoutChangeListener onLayout = (v, l, t, r, b, ol, ot, or, ob) -> {
        if (r - l != or - ol || b - t != ob - ot) render();
    };
    private View chip, inspector;
    private boolean reserved;
    void reserveChipSpace(boolean value) {
        reserved = value;
        if (chip != null) chip.setVisibility(expanded || reserved ? View.GONE : View.VISIBLE);
    }
    private Model model;
    private ScaleCopy scaleCopy = ScaleCopy.EMPTY;
    private boolean expanded, dark, failed, closed;
    private int covered, coveredWidth;
    private Geometry cachedGeometry;
    private LayoutKey lastLayout;

    NativeWindPanel(NativeMapActivity activity, FrameLayout host, IntConsumer action) {
        this.activity = activity;
        this.host = host;
        this.action = action;
        host.addOnLayoutChangeListener(onLayout);
    }

    void update(Model value, boolean dark, boolean expanded) {
        if (closed) return;
        if (value == null) { hide(); return; }
        model = value;
        if (Double.compare(scaleCopy.speed, model.openSpeed) != 0) scaleCopy = ScaleCopy.of(model);
        this.dark = dark;
        this.expanded = expanded;
        render();
    }

    void hide() {
        model = null;
        scaleCopy = ScaleCopy.EMPTY;
        expanded = false;
        cachedGeometry = null;
        lastLayout = null;
        removeChip();
        removeInspector();
    }

    void close() {
        if (closed) return;
        hide();
        closed = true;
        host.removeOnLayoutChangeListener(onLayout);
    }

    int coveredHeight() {
        return inspector == null ? 0 : covered;
    }

    int coveredWidth() {
        return inspector == null ? 0 : coveredWidth;
    }

    private void removeInspector() {
        if (inspector != null) host.removeView(inspector);
        inspector = null;
        covered = 0;
        coveredWidth = 0;
    }

    private void removeChip() {
        if (chip != null) host.removeView(chip);
        chip = null;
    }

    private void nativeFallback() {
        if (closed || model == null) return;
        failed = true;
        removeChip();
        removeInspector();
        render();
    }

    private int dp(float value) {
        return Math.round(value * density());
    }

    private float density() {
        return activity.getResources().getDisplayMetrics().density;
    }

    private int lineHeight(String value, float sp, boolean medium, int width) {
        if (value.isEmpty()) return 0;
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        paint.setTextSize(sp * activity.getResources().getDisplayMetrics().scaledDensity);
        return StaticLayout.Builder.obtain(value, 0, value.length(), paint, Math.max(1, width))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build().getHeight();
    }

    private record Geometry(int chipWidth, int chipHeight, int width, int height, int border,
                            int bottom, boolean side, float header, float reference, boolean compact) { }

    private record LayoutKey(int width, int height, int bottom, float density, float scaledDensity,
                             String chip, String title, String detail, String reference,
                             String source, boolean expanded, boolean forecast, boolean scale) { }

    private Geometry geometry() {
        int width = host.getWidth();
        int height = host.getHeight();
        int bottom = activity.controls().getPaddingBottom();
        var metrics = activity.getResources().getDisplayMetrics();
        LayoutKey key = new LayoutKey(width, height, bottom, metrics.density, metrics.scaledDensity,
            model.chip, model.title, model.detail, model.reference, model.source, expanded,
            !model.hours.isEmpty(), model.hasScale());
        if (key.equals(lastLayout) && cachedGeometry != null) return cachedGeometry;
        Geometry value = measureGeometry();
        lastLayout = key;
        cachedGeometry = value;
        return value;
    }

    private Geometry measureGeometry() {
        int available = host.getWidth() - host.getPaddingLeft() - host.getPaddingRight();
        int availableHeight = host.getHeight() - host.getPaddingTop() - host.getPaddingBottom();
        if (available <= 0) available = activity.getResources().getDisplayMetrics().widthPixels;
        int border = Math.min(dp(12), Math.max(0, available / 10));
        int bottom = Math.max(dp(12), activity.controls().getPaddingBottom());
        boolean side = available > dp(560) && availableHeight > 0 && availableHeight < dp(500);
        int width = Math.max(dp(160), Math.min(dp(side ? 380 : 440), available - border * 2));

        TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        text.setTextSize(14 * activity.getResources().getDisplayMetrics().scaledDensity);
        int chipWidth = Math.max(dp(92), Math.min(dp(210),
            dp(49) + (int)Math.ceil(text.measureText(model.chip))));
        // Leave the attribution and the Layers button their own touch targets.
        float reserve = 138 + Math.max(0, activity.getResources().getConfiguration().fontScale - 1f) * 40;
        int chipBudget = available - dp(expanded ? 60 : 48 + reserve);
        chipWidth = Math.max(dp(60), Math.min(chipBudget, chipWidth));
        int chipHeight = Math.max(dp(48),
            lineHeight(model.chip, 14, true, chipWidth - dp(47)) + dp(12));
        chipHeight = Math.min(dp(72), chipHeight);

        int pad = width < dp(336) ? dp(12) : dp(16);
        int mainWidth = width - pad * 2 - dp(108);
        int head = Math.max(dp(76), dp(20) + lineHeight(model.title, 17, true, mainWidth)
            + lineHeight(model.detail, 14, true, mainWidth));
        int referenceWidth = width - pad * 2 - dp(22);
        int reference = model.reference.isEmpty() && model.source.isEmpty() ? 0 :
            Math.max(dp(36), dp(17) + lineHeight(model.reference, 13, false, referenceWidth)
                + lineHeight(model.source, 12, false, referenceWidth));
        int legendHeight = model.hasScale() ? 40 : 28;
        int desired = head + reference + dp(8 + legendHeight + 64 + (model.hours.isEmpty() ? 0 : 62));
        // Short windows and large accessibility fonts receive a scrollable
        // Android body, so no action is clipped even in landscape.
        int limit = availableHeight <= 0 ? desired
            : Math.max(dp(88), availableHeight - bottom - (side ? dp(8) : dp(84)));
        boolean compact = desired > limit;
        return new Geometry(chipWidth, chipHeight, width, Math.min(desired, limit), border,
            bottom, side, head / density(), reference / density(), compact);
    }

    private void render() {
        if (closed || model == null) return;
        Geometry g = geometry();
        boolean slint = !failed && SlintRender.available(activity);
        if (chip != null && (chip instanceof SlintScene) != slint) removeChip();
        if (chip == null) {
            if (slint) chip = SlintScene.create(activity, SlintScene.WIND, action, this::nativeFallback);
            if (chip == null) chip = new AndroidChip();
            host.addView(chip);
        }

        var chipParams = new FrameLayout.LayoutParams(g.chipWidth, g.chipHeight, Gravity.TOP | Gravity.START);
        chipParams.leftMargin = dp(48);
        chipParams.topMargin = dp(16);
        chip.setVisibility(expanded || reserved ? View.GONE : View.VISIBLE);
        position(chip, chipParams, dp(24), expanded);
        if (chip instanceof SlintScene scene) scene.update(json(true, g), dark);
        else ((AndroidChip)chip).present();

        if (!expanded) {
            removeInspector();
            return;
        }
        boolean slintBody = slint && !g.compact;
        if (inspector != null && (inspector instanceof SlintScene) != slintBody) removeInspector();
        if (inspector == null) {
            if (slintBody) inspector = SlintScene.create(activity, SlintScene.WIND, action, this::nativeFallback);
            if (inspector == null) inspector = new AndroidInspector();
            host.addView(inspector);
        }
        var bodyParams = new FrameLayout.LayoutParams(g.width, g.height,
            Gravity.BOTTOM | (g.side ? Gravity.END : Gravity.CENTER_HORIZONTAL));
        bodyParams.bottomMargin = g.bottom;
        if (g.side) bodyParams.rightMargin = g.border;
        position(inspector, bodyParams, dp(28), false);
        covered = g.side ? 0 : g.height + g.bottom;
        coveredWidth = g.side ? g.width + g.border : 0;
        if (inspector instanceof SlintScene scene) scene.update(json(false, g), dark);
        else ((AndroidInspector)inspector).present();
    }

    private void position(View view, FrameLayout.LayoutParams params, int radius, boolean selected) {
        if (!(view.getLayoutParams() instanceof FrameLayout.LayoutParams previous)
            || previous.width != params.width || previous.height != params.height
            || previous.gravity != params.gravity || previous.leftMargin != params.leftMargin
            || previous.rightMargin != params.rightMargin || previous.topMargin != params.topMargin
            || previous.bottomMargin != params.bottomMargin) view.setLayoutParams(params);
        MaterialPalette palette = MaterialPalette.of(dark);
        int color = selected ? palette.selected : palette.surface;
        if (!(view.getBackground() instanceof GradientDrawable shape) || shape.getColor() == null
            || shape.getColor().getDefaultColor() != color) {
            view.setBackground(shape(color, radius));
        }
        view.setElevation(dp(4));
        view.setClipToOutline(true);
    }

    private String json(boolean chipMode, Geometry g) {
        try {
            JSONArray hours = new JSONArray();
            if (!chipMode) for (Hour hour : model.hours) hours.put(new JSONObject()
                .put("label", hour.label).put("speed", hour.speed).put("selected", hour.selected));
            JSONObject data = new JSONObject().put("chipMode", chipMode).put("expanded", expanded)
                .put("chip", model.chip).put("band", model.band)
                .put("bearing", Double.isFinite(model.bearing) ? model.bearing : JSONObject.NULL);
            if (!chipMode) data.put("title", model.title).put("detail", model.detail)
                .put("reference", model.reference).put("source", model.source)
                .put("hours", hours).put("header", g.header).put("referenceHeight", g.reference)
                .put("speedScale", model.hasScale())
                .put("scaleLow", SCALE_LOW).put("scaleMiddle", scaleCopy.middle)
                .put("scaleHigh", scaleCopy.high);
            return data.toString();
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private int windColor(int band) {
        if (dark) return band == 0 ? 0xff62d8d7 : band == 2 ? 0xffffb76b : 0xffa8c8ff;
        return band == 0 ? 0xff087f83 : band == 2 ? 0xffa65a10 : 0xff305fbc;
    }

    private GradientDrawable shape(int color, float radius) {
        GradientDrawable out = new GradientDrawable();
        out.setCornerRadius(radius);
        out.setColor(color);
        return out;
    }

    private RippleDrawable buttonFill(int color, int ink, float radius) {
        return new RippleDrawable(ColorStateList.valueOf((ink & 0xffffff) | 0x22000000),
            shape(color, radius), shape(Color.WHITE, radius));
    }

    private TextView text(float size, boolean medium) {
        TextView label = new TextView(activity);
        label.setTextSize(size);
        label.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        label.setIncludeFontPadding(false);
        return label;
    }

    private Button actionButton(String label, int command) {
        Button button = new Button(activity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setIncludeFontPadding(false);
        button.setPadding(dp(6), dp(6), dp(6), dp(6));
        button.setMinHeight(dp(48));
        button.setMinimumWidth(0);
        button.setMinWidth(0);
        button.setStateListAnimator(null);
        button.setOnClickListener(v -> action.accept(command));
        return button;
    }

    private final class BearingView extends View {
        private double bearing = Double.NaN;
        private int ink;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arrow = new Path();

        BearingView() {
            super(activity);
            arrow.moveTo(0, -43);
            arrow.lineTo(25, -9);
            arrow.lineTo(8, -9);
            arrow.lineTo(8, 37);
            arrow.lineTo(-8, 37);
            arrow.lineTo(-8, -9);
            arrow.lineTo(-25, -9);
            arrow.close();
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void set(double next, int color) {
            if (Double.doubleToLongBits(bearing) != Double.doubleToLongBits(next) || ink != color) {
                bearing = next;
                ink = color;
                invalidate();
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            float size = Math.min(getWidth(), getHeight());
            if (!Double.isFinite(bearing)) {
                ClassicMapIcons.draw(canvas, "WIND", ink, (getWidth()-size)/2, (getHeight()-size)/2, size);
                return;
            }
            int save = canvas.save();
            canvas.translate(getWidth()/2f, getHeight()/2f);
            canvas.scale(size/100f, size/100f);
            canvas.rotate((float)bearing);
            paint.setColor(ink);
            canvas.drawPath(arrow, paint);
            canvas.restoreToCount(save);
        }
    }

    private final class AndroidChip extends LinearLayout {
        final BearingView bearing = new BearingView();
        final TextView label = text(14, true);
        private Boolean themedDark;

        AndroidChip() {
            super(activity);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(10), dp(4), dp(10), dp(4));
            addView(bearing, new LinearLayout.LayoutParams(dp(21), dp(21)));
            var labelParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            labelParams.leftMargin = dp(6);
            label.setMaxLines(2);
            label.setEllipsize(TextUtils.TruncateAt.END);
            addView(label, labelParams);
            setClickable(true);
            setFocusable(true);
            setOnClickListener(v -> action.accept(expanded ? COLLAPSE : EXPAND));
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void present() {
            MaterialPalette palette = MaterialPalette.of(dark);
            bearing.set(model.bearing, windColor(model.band));
            label.setTextColor(expanded ? palette.onSelected : palette.ink);
            if (themedDark == null || themedDark != dark) {
                setForeground(new RippleDrawable(ColorStateList.valueOf((palette.ink & 0xffffff) | 0x22000000),
                    null, shape(Color.WHITE, dp(24))));
                themedDark = dark;
            }
            if (!model.chip.contentEquals(label.getText())) label.setText(model.chip);
            setContentDescription("Ветер. " + model.chip + (expanded ? ". Закрыть" : ". Открыть"));
        }
    }

    // A real continuous gradient, including exact nonuniform color stops.
    // LinearGradient works on the app's minimum Android API.
    private final class SpeedRamp extends View {
        private final float[] stops = {0f, .25f, .50f, .62f, .90f, 1f};
        private final int[] light = {0xff00676e, 0xff00989c, 0xff175ed5, 0xffdb5a0c, 0xffc43c25, 0xffc43c25};
        private final int[] night = {0xff319b9d, 0xff57e1da, 0xff95c0ff, 0xffffc071, 0xffff916f, 0xffff916f};
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean nightTheme;

        SpeedRamp() {
            super(activity);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setNight(boolean value) {
            if (nightTheme == value) return;
            nightTheme = value;
            updateGradient();
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            updateGradient();
        }

        private void updateGradient() {
            if (getWidth() > 0) paint.setShader(new LinearGradient(0f, 0f, getWidth(), 0f,
                nightTheme ? night : light, stops, Shader.TileMode.CLAMP));
        }

        @Override protected void onDraw(Canvas canvas) {
            float radius = getHeight() / 2f;
            canvas.drawRoundRect(0f, 0f, getWidth(), getHeight(), radius, radius, paint);
        }
    }

    private final class AndroidInspector extends ScrollView {
        private final LinearLayout column, legend, scaleLegend, referenceBox, hoursRow;
        private final FrameLayout compass;
        private final BearingView bearing = new BearingView();
        private final TextView title = text(17, true), detail = text(14, true),
            reference = text(13, false), source = text(12, false);
        private final TextView[] legendLabels = new TextView[3];
        private final View[] legendColors = new View[3];
        private final TextView[] scaleLabels = new TextView[3];
        private final SpeedRamp ramp = new SpeedRamp();
        private final Button close, about, settings;
        private final HorizontalScrollView hours;
        private final List<Button> hourButtons = new ArrayList<>();
        private List<Hour> previousHours = Collections.emptyList();
        private Boolean themedDark;

        AndroidInspector() {
            super(activity);
            setVerticalScrollBarEnabled(false);
            setFillViewport(false);
            setClickable(true);
            column = new LinearLayout(activity);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setPadding(dp(14), dp(10), dp(14), dp(10));
            addView(column, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout header = new LinearLayout(activity);
            header.setGravity(Gravity.CENTER_VERTICAL);
            compass = new FrameLayout(activity);
            compass.addView(bearing, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
            header.addView(compass, new LinearLayout.LayoutParams(dp(48), dp(48)));
            LinearLayout heading = new LinearLayout(activity);
            heading.setOrientation(LinearLayout.VERTICAL);
            heading.setGravity(Gravity.CENTER_VERTICAL);
            heading.addView(title);
            detail.setPadding(0, dp(4), 0, 0);
            heading.addView(detail);
            var headingParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            headingParams.setMargins(dp(12), dp(4), dp(8), dp(4));
            header.addView(heading, headingParams);
            close = actionButton("×", COLLAPSE);
            close.setTextSize(20);
            close.setContentDescription("Закрыть ветер");
            header.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
            column.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

            referenceBox = new LinearLayout(activity);
            referenceBox.setOrientation(LinearLayout.VERTICAL);
            referenceBox.setPadding(dp(12), dp(8), dp(12), dp(8));
            referenceBox.addView(reference);
            source.setPadding(0, dp(2), 0, 0);
            referenceBox.addView(source);
            var refParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            refParams.topMargin = dp(8);
            column.addView(referenceBox, refParams);

            legend = new LinearLayout(activity);
            legend.setGravity(Gravity.CENTER_VERTICAL);
            String[] labels = {"Тише", "Открыто", "Сильнее"};
            for (int i = 0; i < labels.length; i++) {
                LinearLayout item = new LinearLayout(activity);
                item.setGravity(Gravity.CENTER_VERTICAL);
                View marker = legendColors[i] = new View(activity);
                item.addView(marker, new LinearLayout.LayoutParams(dp(12), dp(5)));
                TextView label = legendLabels[i] = text(12, false);
                label.setText(labels[i]);
                var p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
                p.leftMargin = dp(4);
                item.addView(label, p);
                legend.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            }
            var legendParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            legendParams.setMargins(0, dp(10), 0, dp(8));
            column.addView(legend, legendParams);

            scaleLegend = new LinearLayout(activity);
            scaleLegend.setOrientation(LinearLayout.VERTICAL);
            scaleLegend.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            scaleLegend.addView(ramp, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));
            LinearLayout labelsRow = new LinearLayout(activity);
            int[] alignment = {Gravity.LEFT, Gravity.CENTER_HORIZONTAL, Gravity.RIGHT};
            for (int i = 0; i < scaleLabels.length; i++) {
                TextView label = scaleLabels[i] = text(12, false);
                label.setGravity(alignment[i] | Gravity.TOP);
                label.setMaxLines(2);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
                labelsRow.addView(label, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            }
            var scaleLabelsParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            scaleLabelsParams.topMargin = dp(4);
            scaleLegend.addView(labelsRow, scaleLabelsParams);
            var scaleParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            scaleParams.setMargins(0, dp(10), 0, dp(8));
            column.addView(scaleLegend, scaleParams);
            scaleLegend.setVisibility(GONE);

            hours = new HorizontalScrollView(activity);
            hours.setHorizontalScrollBarEnabled(false);
            hoursRow = new LinearLayout(activity);
            hours.addView(hoursRow);
            column.addView(hours, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout footer = new LinearLayout(activity);
            about = actionButton("О модели", ABOUT);
            settings = actionButton("Настройки", SETTINGS);
            var aboutParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            aboutParams.rightMargin = dp(6);
            footer.addView(about, aboutParams);
            footer.addView(settings, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            var footerParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            footerParams.topMargin = dp(10);
            column.addView(footer, footerParams);
        }

        private void set(TextView label, String value) {
            if (!value.contentEquals(label.getText())) label.setText(value);
        }

        void present() {
            MaterialPalette palette = MaterialPalette.of(dark);
            set(title, model.title);
            set(detail, model.detail);
            set(reference, model.reference);
            set(source, model.source);
            reference.setVisibility(model.reference.isEmpty() ? GONE : VISIBLE);
            source.setVisibility(model.source.isEmpty() ? GONE : VISIBLE);
            referenceBox.setVisibility(model.reference.isEmpty() && model.source.isEmpty() ? GONE : VISIBLE);
            detail.setTextColor(windColor(model.band));
            bearing.set(model.bearing, windColor(model.band));
            boolean scale = model.hasScale();
            legend.setVisibility(scale ? GONE : VISIBLE);
            scaleLegend.setVisibility(scale ? VISIBLE : GONE);
            if (scale) {
                set(scaleLabels[0], SCALE_LOW);
                set(scaleLabels[1], scaleCopy.middle);
                set(scaleLabels[2], scaleCopy.high);
                if (!scaleCopy.description.contentEquals(scaleLegend.getContentDescription() == null
                    ? "" : scaleLegend.getContentDescription()))
                    scaleLegend.setContentDescription(scaleCopy.description);
            }
            if (themedDark == null || themedDark != dark) {
                ramp.setNight(dark);
                for (TextView label : scaleLabels) label.setTextColor(palette.muted);
                title.setTextColor(palette.ink);
                reference.setTextColor(palette.ink);
                source.setTextColor(palette.muted);
                compass.setBackground(shape(palette.container, dp(24)));
                referenceBox.setBackground(shape(palette.low, dp(16)));
                close.setTextColor(palette.muted);
                close.setBackground(buttonFill(palette.container, palette.muted, dp(24)));
                settings.setTextColor(palette.onPrimary);
                settings.setBackground(buttonFill(palette.primary, palette.onPrimary, dp(24)));
                about.setTextColor(palette.accent);
                about.setBackground(buttonFill(palette.container, palette.accent, dp(24)));
                for (int i = 0; i < legendLabels.length; i++) {
                    legendColors[i].setBackground(shape(windColor(i), dp(3)));
                    legendLabels[i].setTextColor(palette.muted);
                }
            }

            if (hourButtons.size() != model.hours.size()) {
                int previousScroll = hours.getScrollX();
                hoursRow.removeAllViews();
                hourButtons.clear();
                for (int i = 0; i < model.hours.size(); i++) {
                    Button button = actionButton("", HOUR + i);
                    button.setMinHeight(dp(56));
                    button.setMaxLines(2);
                    var p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                    p.rightMargin = dp(6);
                    button.setMinimumWidth(dp(74));
                    hoursRow.addView(button, p);
                    hourButtons.add(button);
                }
                hours.post(() -> hours.scrollTo(previousScroll, 0));
            }
            hours.setVisibility(hourButtons.isEmpty() ? GONE : VISIBLE);
            if (!previousHours.equals(model.hours) || themedDark == null || themedDark != dark) {
                for (int i = 0; i < model.hours.size(); i++) {
                    Hour hour = model.hours.get(i);
                    Button button = hourButtons.get(i);
                    int ink = hour.selected ? palette.onSelected : palette.ink;
                    set(button, hour.label + "\n" + hour.speed);
                    button.setTextColor(ink);
                    button.setBackground(buttonFill(hour.selected ? palette.selected : palette.container, ink,
                        dp(hour.selected ? 24 : 12)));
                    button.setSelected(hour.selected);
                    button.setContentDescription(hour.label + ". " + hour.speed);
                }
                previousHours = model.hours;
            }
            themedDark = dark;
        }
    }
}
