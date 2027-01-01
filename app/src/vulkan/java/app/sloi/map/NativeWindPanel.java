package app.sloi.map;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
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

    /** One model slice, with a common speed scale for every row. */
    record Level(String height, String speed, double bearing, int band, double fraction,
                 double referenceFraction, String referenceSpeed) {
        Level(String height, String speed, double bearing, int band, double fraction) {
            this(height, speed, bearing, band, fraction, -1, "");
        }

        Level {
            height = copy(height);
            speed = copy(speed);
            fraction = normalizedFraction(fraction);
            referenceFraction = normalizedFraction(referenceFraction);
            referenceSpeed = copy(referenceSpeed);
            bearing = fraction < 0 ? Double.NaN : normalizedBearing(bearing);
            band = Math.max(0, Math.min(2, band));
            if (speed.isEmpty() && fraction < 0) speed = "Нет данных";
        }

        boolean hasReferenceMarker() { return fraction >= 0 && referenceFraction >= 0; }

        String description() {
            String message = "На высоте " + height + ". " + speed;
            if (Double.isFinite(bearing)) message += ". По ветру на "
                + Math.round(bearing) % 360 + "° от севера";
            if (!referenceSpeed.isEmpty()) message += ". На открытом месте " + referenceSpeed;
            return message;
        }
    }

    record Model(String chip, String title, String detail, String reference,
                 String source, double bearing, int band, List<Hour> hours, double openSpeed,
                 List<Level> levels, boolean profileShowing, boolean returnToPoint,
                 int activeLevel, boolean pendingLevel, boolean folded) {
        Model(String chip, String title, String detail, String reference,
              String source, double bearing, int band, List<Hour> hours) {
            this(chip, title, detail, reference, source, bearing, band, hours, Double.NaN);
        }

        Model(String chip, String title, String detail, String reference,
              String source, double bearing, int band, List<Hour> hours, double openSpeed) {
            this(chip, title, detail, reference, source, bearing, band, hours, openSpeed,
                Collections.emptyList(), false, false, 0, false, false);
        }

        Model {
            chip = copy(chip);
            title = copy(title);
            detail = copy(detail);
            reference = copy(reference);
            source = copy(source);
            bearing = normalizedBearing(bearing);
            band = Math.max(0, Math.min(2, band));
            hours = hours == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(hours.subList(0, Math.min(25, hours.size()))));
            if (!Double.isFinite(openSpeed) || openSpeed < .1 || !Double.isFinite(2 * openSpeed))
                openSpeed = Double.NaN;
            ArrayList<Level> slices = new ArrayList<>(8);
            if (levels != null) for (Level level : levels) {
                if (level != null) slices.add(level);
                if (slices.size() == 8) break;
            }
            levels = Collections.unmodifiableList(slices);
            profileShowing &= !levels.isEmpty() && !returnToPoint;
            folded &= profileShowing;
            activeLevel = Math.max(0, Math.min(7, activeLevel));
        }

        Model withProfile(List<Level> levels, boolean showing) {
            return withProfile(levels, showing, 0, false);
        }

        Model withProfile(List<Level> levels, boolean showing, int activeLevel, boolean pendingLevel) {
            return new Model(chip, title, detail, reference, source, bearing, band, hours, openSpeed,
                levels, showing, returnToPoint, activeLevel, pendingLevel, folded);
        }

        Model withReturn() {
            return new Model(chip, title, detail, reference, source, bearing, band, hours, openSpeed,
                levels, false, true, activeLevel, pendingLevel, folded);
        }

        Model withFolded(boolean value) {
            return new Model(chip, title, detail, reference, source, bearing, band, hours, openSpeed,
                levels, profileShowing, returnToPoint, activeLevel, pendingLevel, value);
        }

        boolean hasProfile() { return !levels.isEmpty() && !returnToPoint; }

        int activeRow() { return levels.size() - 1 - activeLevel; }

        int levelCommand(int row) {
            return profileShowing && row >= 0 && row < levels.size()
                ? LEVEL_ACTION + levels.size() - 1 - row : 0;
        }

        String profileTitle() {
            int row = activeRow();
            if (row < 0 || row >= levels.size()) return PROFILE_TITLE;
            String height = levels.get(row).height();
            return pendingLevel ? "Считаем ветер на " + height + "…" : "Ветер на " + height;
        }

        String foldedDetail() {
            int row = activeRow();
            if (row < 0 || row >= levels.size()) return "Нет данных";
            Level slice = levels.get(row);
            if (!slice.hasReferenceMarker() || !(slice.referenceFraction() > 0)) return slice.speed();
            long percent = Math.round(100*slice.fraction()/slice.referenceFraction());
            return slice.speed() + " · " + percent + " % от фона";
        }

        int neighborCommand(int delta) {
            return folded ? levelCommand(activeRow() - delta) : 0;
        }

        String neighborLabel(int delta) {
            String label = delta < 0 ? "Ниже" : "Выше";
            return neighborCommand(delta) == 0 ? label
                : label + " · " + levels.get(activeRow() - delta).height();
        }

        String profileNote() {
            for (Level level : levels) if (level.hasReferenceMarker()) return PROFILE_REFERENCE_NOTE;
            return PROFILE_NOTE;
        }

        String leftLabel() { return profileShowing ? "Назад" : returnToPoint ? "К точке" : hasProfile() ? "По высоте" : "О модели"; }
        int leftCommand() { return returnToPoint ? RETURN : hasProfile() ? PROFILE : ABOUT; }
        String rightLabel() { return profileShowing ? "О модели" : "Настройки"; }
        int rightCommand() { return profileShowing ? ABOUT : SETTINGS; }

        Model withScale(double openSpeed) {
            return new Model(chip, title, detail, reference, source, bearing, band, hours, openSpeed,
                levels, profileShowing, returnToPoint, activeLevel, pendingLevel, folded);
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

    private static double normalizedFraction(double fraction) {
        return Double.isFinite(fraction) && fraction >= 0 ? Math.min(1., fraction) : -1;
    }

    private static double normalizedBearing(double bearing) {
        return !Double.isFinite(bearing) || bearing < 0 ? Double.NaN
            : Math.round((bearing % 360) * 2) / 2.0 % 360;
    }

    private static final String PROFILE_TITLE = "Профиль ветра";
    private static final String PROFILE_PROMPT = "Нажмите на высоту, чтобы увидеть поток";
    private static final int LEVEL_ACTION = 200;
    private static final String PROFILE_NOTE = "Стрелки по ветру · север вверху";
    private static final String PROFILE_REFERENCE_NOTE = "Риска — ветер на открытом месте · север ↑";

    private static String copy(String value) {
        return value == null ? "" : value;
    }

    private static final int EXPAND = 1, COLLAPSE = 2, SETTINGS = 3, ABOUT = 4, PROFILE = 5,
        RETURN = 6, FOLD = 7, HOUR = 100;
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

    View inspectorView() { return inspector; }

    int headerHeight() { return cachedGeometry == null ? 0 : dp(cachedGeometry.header()); }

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
                            int bottom, boolean side, float header, float reference, float rowHeight,
                            float promptHeight, float noteHeight, float footerHeight, boolean compact) { }

    private record LayoutKey(int width, int height, int bottom, float density, float scaledDensity,
                             String chip, String title, String detail, String reference,
                             String source, boolean expanded, boolean forecast, boolean scale, boolean profile,
                             int levels, String profileTitle, String note, boolean folded,
                             String foldedDetail, String lower, String higher) { }

    private Geometry geometry() {
        int width = host.getWidth();
        int height = host.getHeight();
        int bottom = activity.controls().getPaddingBottom();
        var metrics = activity.getResources().getDisplayMetrics();
        LayoutKey key = new LayoutKey(width, height, bottom, metrics.density, metrics.scaledDensity,
            model.chip, model.title, model.detail, model.reference, model.source, expanded,
            !model.hours.isEmpty(), model.hasScale(), model.profileShowing(), model.levels().size(),
            model.profileTitle(), model.profileNote(), model.folded(), model.foldedDetail(),
            model.neighborLabel(-1), model.neighborLabel(1));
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

        if (!expanded) return new Geometry(chipWidth, chipHeight, width, 0, border,
            bottom, side, 0, 0, 0, 0, 0, 0, false);

        int pad = width < dp(336) ? dp(12) : dp(16);
        boolean profile = model.profileShowing();
        boolean folded = model.folded();
        int mainWidth = width - pad * 2 - dp(profile ? 104 : 108);
        int head = profile
            ? Math.max(dp(76), dp(20) + lineHeight(model.profileTitle(), 17, true, mainWidth)
                + lineHeight(folded ? model.foldedDetail() : model.title, 14, folded, mainWidth))
            : Math.max(dp(76), dp(20) + lineHeight(model.title, 17, true, mainWidth)
                + lineHeight(model.detail, 14, true, mainWidth));
        int referenceWidth = width - pad * 2 - dp(22);
        int reference = folded || model.reference.isEmpty() && model.source.isEmpty() ? 0 :
            Math.max(dp(36), dp(17) + lineHeight(model.reference, 13, false, referenceWidth)
                + lineHeight(model.source, 12, false, referenceWidth));
        int legendHeight = model.hasScale() ? 40 : 28;
        float font = activity.getResources().getConfiguration().fontScale;
        float rowHeight = Math.max(36, 30 * font);
        int promptHeight = Math.max(dp(20), dp(4) + lineHeight(PROFILE_PROMPT, 13, true, width - 2 * pad));
        int noteHeight = Math.max(dp(24), dp(8) + lineHeight(model.profileNote(), 12, false, width - 2 * pad));
        int buttonWidth = (width - 2 * pad - dp(6)) / 2 - dp(12);
        int footerHeight = folded ? Math.max(dp(48), dp(12) + Math.max(
            lineHeight(model.neighborLabel(-1), 14, true, buttonWidth),
            lineHeight(model.neighborLabel(1), 14, true, buttonWidth))) : dp(48);
        // Keep a useful part of the map accessible even in the profile. Scroll
        // just the chart in Slint when its header and actions fit.
        int desired = folded ? head + footerHeight + dp(10) : head + reference + (profile
            ? promptHeight + noteHeight + dp(8 + 64 + rowHeight * model.levels().size())
            : dp(8 + legendHeight + 64 + (model.hours.isEmpty() ? 0 : 62)));
        int mapSpace = profile ? Math.max(dp(100), availableHeight / 4) : dp(84);
        int limit = availableHeight <= 0 ? desired
            : Math.max(dp(88), availableHeight - bottom - (side ? dp(8) : mapSpace));
        boolean compact = folded ? desired > limit || width < dp(265)
            : profile ? limit < head + reference + promptHeight + noteHeight + dp(8 + 64 + 2 * rowHeight)
            || width < dp(265) : desired > limit;
        return new Geometry(chipWidth, chipHeight, width, Math.min(desired, limit), border,
            bottom, side, head / density(), reference / density(), rowHeight, promptHeight / density(),
            noteHeight / density(), footerHeight / density(), compact);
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
        if (!expanded) {
            position(chip, chipParams, dp(24), false);
            if (chip instanceof SlintScene scene) scene.update(json(true, g), dark);
            else ((AndroidChip)chip).present();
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
        else ((AndroidInspector)inspector).present(g);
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
            if (!chipMode) {
                JSONArray levels = new JSONArray();
                if (model.profileShowing()) for (Level level : model.levels()) {
                    levels.put(new JSONObject().put("height", level.height).put("speed", level.speed)
                        .put("bearing", Double.isFinite(level.bearing) ? level.bearing : JSONObject.NULL)
                        .put("band", level.band).put("fraction", level.fraction)
                        .put("referenceFraction", level.referenceFraction));
                }
                data.put("title", model.title).put("detail", model.detail)
                    .put("reference", model.reference).put("source", model.source)
                    .put("hours", hours).put("header", g.header).put("referenceHeight", g.reference)
                    .put("speedScale", model.hasScale())
                    .put("scaleLow", SCALE_LOW).put("scaleMiddle", scaleCopy.middle)
                    .put("scaleHigh", scaleCopy.high)
                    .put("profileAvailable", model.hasProfile()).put("profileShowing", model.profileShowing())
                    .put("profileTitle", model.profileTitle()).put("profileNote", model.profileNote())
                    .put("activeLevel", model.activeLevel()).put("pendingLevel", model.pendingLevel())
                    .put("folded", model.folded()).put("foldedDetail", model.foldedDetail())
                    .put("lowerLabel", model.neighborLabel(-1)).put("higherLabel", model.neighborLabel(1))
                    .put("lowerCommand", model.neighborCommand(-1)).put("higherCommand", model.neighborCommand(1))
                    .put("footerHeight", g.footerHeight)
                    .put("profilePrompt", PROFILE_PROMPT).put("profilePromptHeight", g.promptHeight)
                    .put("profileNoteHeight", g.noteHeight)
                    .put("returnToPoint", model.returnToPoint())
                    .put("profileRowHeight", g.rowHeight).put("levels", levels);
            }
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

    private final class ProfileBar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float fraction, reference = -1;
        private int ink, track;

        ProfileBar() {
            super(activity);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void set(Level level, MaterialPalette palette) {
            float value = (float)level.fraction;
            float baseline = (float)level.referenceFraction;
            int tone = windColor(level.band);
            if (fraction == value && reference == baseline && ink == tone && track == palette.container)
                return;
            fraction = value;
            reference = baseline;
            ink = tone;
            track = palette.container;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (fraction < 0 || getWidth() <= 0) return;
            float radius = Math.min(dp(6), getHeight() / 2f);
            float top = getHeight() / 2f - radius;
            float bottom = getHeight() / 2f + radius;
            paint.setColor(track);
            canvas.drawRoundRect(0, top, getWidth(), bottom, radius, radius, paint);
            float width = getWidth() * fraction;
            if (width > 0) {
                paint.setColor(ink);
                float fillRadius = Math.min(radius, width / 2);
                canvas.drawRoundRect(0, top, width, bottom, fillRadius, fillRadius, paint);
            }
            if (reference >= 0 && getWidth() >= dp(4)) {
                // A white surround with a dark core stays legible over the
                // coloured fill as well as either light or dark empty track.
                float half = 1.5f * density();
                float x = Math.max(half, Math.min(getWidth() - half, getWidth() * reference));
                paint.setColor(Color.WHITE);
                canvas.drawRoundRect(x-half, top-dp(2), x+half, bottom+dp(2), half, half, paint);
                float core = .65f * density();
                paint.setColor(0xff1e2430);
                canvas.drawRoundRect(x-core, top-dp(1), x+core, bottom+dp(1), core, core, paint);
            }
        }
    }

    private final class ProfileRow extends LinearLayout {
        final TextView altitude = text(13, false), velocity = text(13, true);
        final BearingView direction = new BearingView();
        final ProfileBar bar = new ProfileBar();
        private final int touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        private float touchX, touchY;
        private boolean dragged;
        private int rowIndex;
        private Boolean themedDark;

        ProfileRow() {
            super(activity);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(dp(48));
            altitude.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            velocity.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            velocity.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            addView(altitude, new LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.WRAP_CONTENT));
            var barParams = new LinearLayout.LayoutParams(0, dp(18), 1);
            barParams.leftMargin = dp(6);
            addView(bar, barParams);
            var speedParams = new LinearLayout.LayoutParams(dp(82), ViewGroup.LayoutParams.WRAP_CONTENT);
            speedParams.leftMargin = dp(8);
            addView(velocity, speedParams);
            var directionParams = new LinearLayout.LayoutParams(dp(18), dp(18));
            directionParams.leftMargin = dp(6);
            addView(direction, directionParams);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            setClickable(true);
            setFocusable(true);
            setOnClickListener(v -> {
                int command = model.levelCommand(rowIndex);
                if (command != 0) action.accept(command);
            });
        }

        void present(Level level, int row, MaterialPalette palette, int contentWidth) {
            rowIndex = row;
            boolean selected = row == model.activeRow();
            int room = Math.max(1, contentWidth - dp(12));
            float font = activity.getResources().getConfiguration().fontScale;
            int heightWidth = Math.min((int)(room * .30f), dp(58 * font));
            int speedWidth = Math.min((int)(room * .40f), dp(82 * font));
            setWidth(altitude, heightWidth);
            setWidth(velocity, speedWidth);
            if (!level.height.contentEquals(altitude.getText())) altitude.setText(level.height);
            if (!level.speed.contentEquals(velocity.getText())) velocity.setText(level.speed);
            if (themedDark == null || themedDark != dark || selected != isSelected()) {
                setBackground(buttonFill(selected ? palette.selected : palette.surface,
                    selected ? palette.onSelected : palette.ink, dp(12)));
                setPadding(dp(6), 0, dp(6), 0);
                setSelected(selected);
                themedDark = dark;
            }
            altitude.setTextColor(selected ? palette.onSelected : palette.muted);
            velocity.setTextColor(selected ? palette.onSelected : level.fraction < 0 ? palette.muted : palette.ink);
            bar.set(level, palette);
            direction.set(level.bearing, windColor(level.band));
            direction.setVisibility(Double.isFinite(level.bearing) ? VISIBLE : INVISIBLE);
            String description = level.description() + (selected
                ? model.pendingLevel() ? ". Выбранная высота. Загрузка карты" : ". Выбранная высота карты"
                : ". Показать эту высоту на карте");
            if (!description.contentEquals(getContentDescription() == null ? "" : getContentDescription()))
                setContentDescription(description);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int kind = event.getActionMasked();
            if (kind == MotionEvent.ACTION_DOWN) {
                dragged = false;
                touchX = event.getX();
                touchY = event.getY();
            } else if (kind == MotionEvent.ACTION_MOVE && !dragged
                && Math.hypot(event.getX() - touchX, event.getY() - touchY) > touchSlop) {
                dragged = true;
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.onTouchEvent(cancel);
                cancel.recycle();
            }
            return dragged || super.onTouchEvent(event);
        }

        private void setWidth(View child, int width) {
            var params = (LinearLayout.LayoutParams)child.getLayoutParams();
            if (params.width != width) {
                params.width = width;
                child.setLayoutParams(params);
            }
        }
    }

    private final class AndroidInspector extends ScrollView {
        private final LinearLayout column, legend, scaleLegend, referenceBox, hoursRow, profile;
        private final LinearLayout heading;
        private final TextView profilePrompt = text(13, true);
        private final TextView profileNote = text(12, false);
        private final List<ProfileRow> profileRows = new ArrayList<>();
        private boolean showingProfile;
        private int previousActiveRow = -1;
        private final FrameLayout compass;
        private final BearingView bearing = new BearingView();
        private final TextView title = text(17, true), detail = text(14, true),
            reference = text(13, false), source = text(12, false);
        private final TextView[] legendLabels = new TextView[3];
        private final View[] legendColors = new View[3];
        private final TextView[] scaleLabels = new TextView[3];
        private final SpeedRamp ramp = new SpeedRamp();
        private final Button close, about, settings;
        private final ImageButton fold;
        private final HorizontalScrollView hours;
        private final List<Button> hourButtons = new ArrayList<>();
        private List<Hour> previousHours = Collections.emptyList();
        private Boolean themedDark;
        private boolean themedFolded;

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
            heading = new LinearLayout(activity);
            heading.setOrientation(LinearLayout.VERTICAL);
            heading.setGravity(Gravity.CENTER_VERTICAL);
            heading.addView(title);
            detail.setPadding(0, dp(4), 0, 0);
            heading.addView(detail);
            var headingParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            headingParams.setMargins(dp(12), dp(4), dp(8), dp(4));
            header.addView(heading, headingParams);
            fold = new ImageButton(activity);
            fold.setScaleType(android.widget.ImageView.ScaleType.CENTER);
            fold.setPadding(dp(12), dp(12), dp(12), dp(12));
            fold.setStateListAnimator(null);
            fold.setOnClickListener(v -> {
                if (model.profileShowing()) action.accept(FOLD);
            });
            fold.setVisibility(GONE);
            header.addView(fold, new LinearLayout.LayoutParams(dp(48), dp(48)));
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

            profile = new LinearLayout(activity);
            profile.setOrientation(LinearLayout.VERTICAL);
            profilePrompt.setText(PROFILE_PROMPT);
            profile.addView(profilePrompt);
            profileNote.setText(PROFILE_NOTE);
            profileNote.setPadding(0, dp(6), 0, dp(4));
            profile.addView(profileNote);
            column.addView(profile);
            profile.setVisibility(GONE);

            LinearLayout footer = new LinearLayout(activity);
            about = actionButton("О модели", ABOUT);
            about.setOnClickListener(v -> {
                int command = model.folded() ? model.neighborCommand(-1) : model.leftCommand();
                if (command != 0) action.accept(command);
            });
            settings = actionButton("Настройки", SETTINGS);
            settings.setOnClickListener(v -> {
                int command = model.folded() ? model.neighborCommand(1) : model.rightCommand();
                if (command != 0) action.accept(command);
            });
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

        void present(Geometry geometry) {
            MaterialPalette palette = MaterialPalette.of(dark);
            boolean profileSession = model.profileShowing();
            boolean folded = model.folded();
            boolean profileMode = profileSession && !folded;
            boolean reveal = profileMode && (!showingProfile || previousActiveRow != model.activeRow());
            if (profileMode != showingProfile) {
                showingProfile = profileMode;
                scrollTo(0, 0);
            }
            set(title, profileSession ? model.profileTitle() : model.title);
            set(detail, folded ? model.foldedDetail() : profileMode ? model.title : model.detail);
            compass.setVisibility(profileSession ? GONE : VISIBLE);
            fold.setVisibility(profileSession ? VISIBLE : GONE);
            fold.setContentDescription(folded ? "Развернуть профиль ветра" : "Свернуть профиль ветра");
            var headingParams = (LinearLayout.LayoutParams)heading.getLayoutParams();
            int headingMargin = profileSession ? 0 : dp(12);
            if (headingParams.leftMargin != headingMargin) {
                headingParams.leftMargin = headingMargin;
                heading.setLayoutParams(headingParams);
            }
            set(about, folded ? model.neighborLabel(-1) : model.leftLabel());
            set(settings, folded ? model.neighborLabel(1) : model.rightLabel());
            about.setEnabled(!folded || model.neighborCommand(-1) != 0);
            settings.setEnabled(!folded || model.neighborCommand(1) != 0);
            about.setAlpha(about.isEnabled() ? 1f : .5f);
            settings.setAlpha(settings.isEnabled() ? 1f : .5f);
            set(reference, model.reference);
            set(source, model.source);
            reference.setVisibility(model.reference.isEmpty() ? GONE : VISIBLE);
            source.setVisibility(model.source.isEmpty() ? GONE : VISIBLE);
            referenceBox.setVisibility(folded || model.reference.isEmpty() && model.source.isEmpty() ? GONE : VISIBLE);
            detail.setTextColor(folded ? palette.ink : profileMode ? palette.muted : windColor(model.band));
            bearing.set(model.bearing, windColor(model.band));
            boolean scale = model.hasScale();
            legend.setVisibility(scale || profileSession ? GONE : VISIBLE);
            scaleLegend.setVisibility(scale && !profileSession ? VISIBLE : GONE);
            profile.setVisibility(profileMode ? VISIBLE : GONE);
            if (profileMode) {
                profilePrompt.setTextColor(palette.ink);
                set(profileNote, model.profileNote());
                profileNote.setTextColor(palette.muted);
                while (profileRows.size() < model.levels().size()) {
                    ProfileRow row = new ProfileRow();
                    profileRows.add(row);
                    profile.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
                while (profileRows.size() > model.levels().size()) {
                    profile.removeView(profileRows.remove(profileRows.size() - 1));
                }
                for (int i = 0; i < profileRows.size(); i++) {
                    profileRows.get(i).present(model.levels().get(i), i, palette, geometry.width - dp(28));
                }
                previousActiveRow = model.activeRow();
                if (reveal && previousActiveRow >= 0 && previousActiveRow < profileRows.size()) {
                    ProfileRow row = profileRows.get(previousActiveRow);
                    row.post(() -> {
                        if (showingProfile && previousActiveRow == row.rowIndex && row.isAttachedToWindow())
                            row.requestRectangleOnScreen(new Rect(0, 0, row.getWidth(), row.getHeight()), true);
                    });
                }
            } else {
                previousActiveRow = -1;
            }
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
                for (int i = 0; i < legendLabels.length; i++) {
                    legendColors[i].setBackground(shape(windColor(i), dp(3)));
                    legendLabels[i].setTextColor(palette.muted);
                }
            }
            if (themedDark == null || themedDark != dark || themedFolded != folded) {
                fold.setImageDrawable(new LabIcon(folded ? "EXPAND" : "DOWN", dp(24), palette.muted));
                fold.setBackground(buttonFill(palette.surface, palette.muted, dp(24)));
                settings.setTextColor(folded ? palette.accent : palette.onPrimary);
                settings.setBackground(buttonFill(folded ? palette.container : palette.primary,
                    folded ? palette.accent : palette.onPrimary, dp(24)));
                about.setTextColor(palette.accent);
                about.setBackground(buttonFill(palette.container, palette.accent, dp(24)));
                themedFolded = folded;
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
            hours.setVisibility(profileSession || hourButtons.isEmpty() ? GONE : VISIBLE);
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
