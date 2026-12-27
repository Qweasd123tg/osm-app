package app.sloi.map;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/** Native controls over an interactive map. Only the cards intercept touches. */
final class LabControls extends FrameLayout {
    interface Actions {
        void toggleTilt();
        void toggleTheme();
        void toggleBenchmark();
    }

    private static final Locale RU = Locale.forLanguageTag("ru-RU");
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;

    private final LinearLayout badge;
    private final TextView backendLabel;
    private final TextView statusLabel;
    private final LinearLayout toolbar;
    private final LinearLayout tiltGroup;
    private final Button flatButton;
    private final Button tiltedButton;
    private final Button themeButton;
    private final Button benchmarkButton;
    private final LinearLayout results;
    private final TextView resultsTitle;
    private final Button closeButton;
    private final TextView flatLabel;
    private final TextView tiltLabel;
    private final TextView fpsLabel;
    private final TextView p95Label;
    private final TextView flatFpsValue;
    private final TextView flatP95Value;
    private final TextView tiltFpsValue;
    private final TextView tiltP95Value;

    private boolean dark;
    private boolean tilted;
    private boolean ready;
    private boolean running;

    LabControls(Context context, String backend, Actions actions) {
        super(context);
        setClickable(false);
        setFocusable(false);

        badge = column();
        badge.setPadding(dp(12), dp(8), dp(12), dp(8));
        badge.setElevation(dp(3));
        badge.setClickable(true);
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        backendLabel = label(14, true);
        backendLabel.setText(backend);
        backendLabel.setMaxLines(1);
        backendLabel.setEllipsize(TextUtils.TruncateAt.END);
        badge.addView(backendLabel, new LinearLayout.LayoutParams(WRAP, WRAP));

        statusLabel = label(12, false);
        statusLabel.setMaxLines(2);
        statusLabel.setEllipsize(TextUtils.TruncateAt.END);
        statusLabel.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        statusParams.topMargin = dp(3);
        badge.addView(statusLabel, statusParams);
        FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(
            WRAP, WRAP, Gravity.TOP | Gravity.START);
        badgeParams.setMargins(dp(12), dp(10), dp(12), 0);
        addView(badge, badgeParams);

        LinearLayout bottom = column();
        bottom.setClipChildren(false);
        bottom.setClipToPadding(false);
        FrameLayout.LayoutParams bottomParams = new FrameLayout.LayoutParams(
            MATCH, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        // Keep the SDK attribution accessible below the controls.
        bottomParams.setMargins(dp(12), 0, dp(12), dp(46));
        addView(bottom, bottomParams);

        results = column();
        results.setPadding(dp(16), dp(6), dp(16), dp(12));
        results.setElevation(dp(4));
        results.setClickable(true);
        results.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        results.setVisibility(View.GONE);
        results.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout resultHeader = row();
        resultsTitle = label(16, true);
        resultsTitle.setText("Результат замера");
        resultHeader.addView(resultsTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));
        closeButton = button("×");
        closeButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23);
        closeButton.setContentDescription("Закрыть результаты");
        closeButton.setOnClickListener(v -> results.setVisibility(View.GONE));
        resultHeader.addView(closeButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
        results.addView(resultHeader);

        fpsLabel = label(12, false);
        fpsLabel.setText("FPS");
        fpsLabel.setGravity(Gravity.END);
        p95Label = label(12, false);
        p95Label.setText("P95, мс");
        p95Label.setGravity(Gravity.END);
        // A bare View under WRAP_CONTENT would consume the full available height.
        addMetricRow(label(12, false), fpsLabel, p95Label, 0);

        flatLabel = label(14, true);
        flatLabel.setText("2D");
        tiltLabel = label(14, true);
        tiltLabel.setText("3D");
        flatFpsValue = metricValue();
        flatP95Value = metricValue();
        tiltFpsValue = metricValue();
        tiltP95Value = metricValue();
        addMetricRow(flatLabel, flatFpsValue, flatP95Value, 10);
        addMetricRow(tiltLabel, tiltFpsValue, tiltP95Value, 10);

        LinearLayout.LayoutParams resultParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        resultParams.bottomMargin = dp(8);
        bottom.addView(results, resultParams);

        toolbar = row();
        toolbar.setPadding(dp(5), dp(5), dp(5), dp(5));
        toolbar.setElevation(dp(4));
        toolbar.setClickable(true);
        toolbar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        tiltGroup = row();
        flatButton = button("2D");
        flatButton.setContentDescription("Двумерный вид карты");
        tiltedButton = button("3D");
        tiltedButton.setContentDescription("Трёхмерный вид карты");
        flatButton.setOnClickListener(v -> {
            if (tilted && ready && !running) actions.toggleTilt();
        });
        tiltedButton.setOnClickListener(v -> {
            if (!tilted && ready && !running) actions.toggleTilt();
        });
        tiltGroup.addView(flatButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
        tiltGroup.addView(tiltedButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
        toolbar.addView(tiltGroup, new LinearLayout.LayoutParams(WRAP, WRAP));

        themeButton = button("День");
        themeButton.setOnClickListener(v -> actions.toggleTheme());
        LinearLayout.LayoutParams themeParams = new LinearLayout.LayoutParams(dp(58), dp(48));
        themeParams.leftMargin = dp(5);
        toolbar.addView(themeButton, themeParams);

        benchmarkButton = button("Замерить FPS");
        benchmarkButton.setSingleLine(false);
        benchmarkButton.setMaxLines(2);
        benchmarkButton.setPadding(dp(5), dp(4), dp(5), dp(4));
        benchmarkButton.setOnClickListener(v -> actions.toggleBenchmark());
        LinearLayout.LayoutParams benchParams = new LinearLayout.LayoutParams(0, WRAP, 1f);
        benchParams.leftMargin = dp(5);
        toolbar.addView(benchmarkButton, benchParams);
        bottom.addView(toolbar);

        setStatus("Загрузка карты…");
        updateAppearance();
    }

    void setTheme(boolean dark) {
        if (this.dark == dark) return;
        this.dark = dark;
        updateAppearance();
    }

    void setTilted(boolean tilted) {
        if (this.tilted == tilted) return;
        this.tilted = tilted;
        updateAppearance();
    }

    void setReady(boolean ready) {
        if (this.ready == ready) return;
        this.ready = ready;
        updateAppearance();
    }

    void setStatus(String text) {
        String status = text == null ? "" : text.trim();
        if (!TextUtils.equals(statusLabel.getText(), status)) statusLabel.setText(status);
        statusLabel.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);
    }

    void setRunning(boolean running) {
        if (this.running == running) return;
        this.running = running;
        if (running) results.setVisibility(View.GONE);
        updateAppearance();
    }

    void showResults(double flatFps, double flatP95Ms, double tiltFps, double tiltP95Ms) {
        flatFpsValue.setText(format(flatFps));
        flatP95Value.setText(format(flatP95Ms));
        tiltFpsValue.setText(format(tiltFps));
        tiltP95Value.setText(format(tiltP95Ms));
        results.setVisibility(View.VISIBLE);
    }

    private String format(double value) {
        return Double.isFinite(value) && value >= 0
            ? String.format(RU, "%.1f", value) : "—";
    }

    private void addMetricRow(View mode, TextView fps, TextView p95, int top) {
        LinearLayout metricRow = row();
        metricRow.addView(mode, new LinearLayout.LayoutParams(0, WRAP, 1f));
        metricRow.addView(fps, new LinearLayout.LayoutParams(0, WRAP, 1f));
        metricRow.addView(p95, new LinearLayout.LayoutParams(0, WRAP, 1f));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.topMargin = dp(top);
        results.addView(metricRow, params);
    }

    private TextView metricValue() {
        TextView value = label(18, true);
        value.setGravity(Gravity.END);
        value.setFontFeatureSettings("tnum");
        return value;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(getContext());
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(getContext());
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private TextView label(int size, boolean medium) {
        TextView text = new TextView(getContext());
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        text.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        text.setIncludeFontPadding(false);
        return text;
    }

    private Button button(String title) {
        Button button = new Button(getContext());
        button.setText(title);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setAllCaps(false);
        button.setLetterSpacing(0f);
        button.setSingleLine();
        button.setIncludeFontPadding(false);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(dp(48));
        button.setMinHeight(dp(48));
        button.setPadding(dp(4), 0, dp(4), 0);
        button.setStateListAnimator(null);
        button.setBackgroundTintList(null);
        return button;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private void styleButton(Button button, int background, int foreground) {
        int ripple = dark ? 0x26ffffff : 0x19000000;
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),
            shape(background, 24), shape(Color.WHITE, 24)));
        button.setTextColor(foreground);
    }

    private void updateAppearance() {
        int surface = dark ? 0xff20252d : Color.WHITE;
        int text = dark ? 0xffedf1f7 : 0xff202933;
        int muted = dark ? 0xffb7c2d4 : 0xff526174;
        int neutral = dark ? 0xff303841 : 0xffedf1f8;
        int selected = dark ? 0xff394b70 : 0xffdce7ff;
        int accent = dark ? 0xffadc6ff : 0xff305cc1;
        int accentInk = dark ? 0xff143365 : Color.WHITE;
        int selectedInk = dark ? 0xffdbe6ff : 0xff274eab;
        int disabledInk = dark ? 0xff8e98a5 : 0xff758090;

        badge.setBackground(shape(surface, 20));
        backendLabel.setTextColor(text);
        statusLabel.setTextColor(muted);

        toolbar.setBackground(shape(surface, 30));
        tiltGroup.setBackground(shape(neutral, 24));
        flatButton.setEnabled(ready && !running);
        tiltedButton.setEnabled(ready && !running);
        flatButton.setSelected(!tilted);
        tiltedButton.setSelected(tilted);
        styleButton(flatButton, !tilted ? selected : Color.TRANSPARENT,
            ready && !running ? (!tilted ? selectedInk : muted) : disabledInk);
        styleButton(tiltedButton, tilted ? selected : Color.TRANSPARENT,
            ready && !running ? (tilted ? selectedInk : muted) : disabledInk);

        themeButton.setText(dark ? "Ночь" : "День");
        themeButton.setContentDescription(dark ? "Включить дневную тему" : "Включить ночную тему");
        themeButton.setEnabled(ready && !running);
        styleButton(themeButton, neutral, ready && !running ? text : disabledInk);

        benchmarkButton.setText(running ? "Отменить" : "Замерить FPS");
        benchmarkButton.setEnabled(ready || running);
        styleButton(benchmarkButton, ready || running ? accent : neutral,
            ready || running ? accentInk : disabledInk);

        results.setBackground(shape(surface, 24));
        resultsTitle.setTextColor(text);
        styleButton(closeButton, Color.TRANSPARENT, muted);
        flatLabel.setTextColor(text);
        tiltLabel.setTextColor(text);
        fpsLabel.setTextColor(muted);
        p95Label.setTextColor(muted);
        flatFpsValue.setTextColor(text);
        flatP95Value.setTextColor(text);
        tiltFpsValue.setTextColor(text);
        tiltP95Value.setTextColor(text);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
