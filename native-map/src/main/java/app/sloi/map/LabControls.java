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
import java.util.List;
import android.widget.ScrollView;

/** Native controls over an interactive map. Only the cards intercept touches. */
final class LabControls extends FrameLayout {
    interface Actions {
        void toggleTilt();
        void toggleTheme();
        void toggleBenchmark();
        void toggleTrip();
        void toggleLivePanel();
        void dismissPanel();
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
    private final Button tripButton;
    private final Button liveButton;
    private final LinearLayout panel;
    private final LinearLayout panelBody;
    private final TextView panelTitle;
    private final Button dismiss;
    private boolean live = true;
    private boolean trip;
    private boolean hasPanel;
    private boolean showingResults;
    private int ink, secondary, card, highlight, highlightText;

    record Choice(String text, boolean active, Runnable action) {}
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

        liveButton = button("Транспорт");
        liveButton.setPadding(dp(16), 0, dp(16), 0);
        liveButton.setMaxWidth(dp(185));
        liveButton.setEllipsize(TextUtils.TruncateAt.END);
        liveButton.setElevation(dp(3));
        liveButton.setOnClickListener(v -> { hideResults(); actions.toggleLivePanel(); });
        FrameLayout.LayoutParams liveParams = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP | Gravity.END);
        liveParams.setMargins(0, dp(10), dp(12), 0);
        addView(liveButton, liveParams);
        statusLabel.setMaxWidth(dp(157));

        LinearLayout bottom = column();
        bottom.setClipChildren(false);
        bottom.setClipToPadding(false);
        FrameLayout.LayoutParams bottomParams = new FrameLayout.LayoutParams(
            MATCH, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        // Keep the SDK attribution accessible below the controls.
        bottomParams.setMargins(dp(12), 0, dp(12), dp(46));
        addView(bottom, bottomParams);

        panel = column();
        panel.setPadding(dp(14), dp(4), dp(14), dp(12));
        panel.setElevation(dp(4));
        panel.setClickable(true);
        panel.setVisibility(GONE);
        LinearLayout header = row();
        panelTitle = label(16, true);
        panelTitle.setMaxLines(2);
        panelTitle.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(panelTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));
        dismiss = button("×");
        dismiss.setContentDescription("Закрыть карточку");
        dismiss.setTextSize(23);
        dismiss.setOnClickListener(v -> actions.dismissPanel());
        header.addView(dismiss, new LinearLayout.LayoutParams(dp(48), dp(48)));
        panel.addView(header);
        panelBody = column();
        ScrollView scroll = new ScrollView(context) {
            @Override protected void onMeasure(int w, int h) {
                int limit = Math.max(dp(78), LabControls.this.getHeight() * 38 / 100);
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(Math.min(MeasureSpec.getSize(h), limit), MeasureSpec.AT_MOST));
            }
        };
        scroll.addView(panelBody);
        panel.addView(scroll, new LinearLayout.LayoutParams(MATCH, WRAP));
        LinearLayout.LayoutParams panelLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
        panelLayout.bottomMargin = dp(8);
        bottom.addView(panel, panelLayout);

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
        closeButton.setOnClickListener(v -> hideResults());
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

        tripButton = button("Маршрут");
        tripButton.setOnClickListener(v -> { hideResults(); actions.toggleTrip(); });
        LinearLayout.LayoutParams tripParams = new LinearLayout.LayoutParams(0, dp(48), 1.35f);
        tripParams.leftMargin = dp(5);
        toolbar.addView(tripButton, tripParams);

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

    void offerClassic(Runnable classic) {
        backendLabel.setText("Vulkan  ·  Классика  ›");
        badge.setContentDescription("Открыть классическую карту");
        badge.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        badge.setOnClickListener(v -> { if (!running) classic.run(); });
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
        if (running) hideResults();
        updatePanel();
        updateAppearance();
    }

    void transport(String label, boolean enabled) {
        liveButton.setText(label);
        if (live != enabled) {
            live = enabled;
            updateAppearance();
        }
    }

    void showPanel(boolean routing, String title, String description, List<Choice> modes, List<Choice> choices) {
        showPanel(routing, title, description, modes, choices, java.util.Collections.emptyList());
    }

    int coveredHeight() {
        return getHeight() - ((View) panel.getParent()).getTop();
    }

    void showPanel(boolean routing, String title, String description, List<Choice> modes, List<Choice> choices,
            List<LabTimeline.Segment> timeline) {
        hasPanel = true;
        trip = routing;
        panelTitle.setText(title);
        panelBody.removeAllViews();
        ((ScrollView) panelBody.getParent()).scrollTo(0, 0);
        addChoices(modes);
        if (!timeline.isEmpty()) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, dp(36));
            params.topMargin = dp(9);
            panelBody.addView(new LabTimeline(getContext(), timeline, dark), params);
        }
        if (!description.isEmpty()) {
            TextView body = label(14, false);
            body.setLineSpacing(dp(2), 1);
            body.setText(description);
            body.setTextColor(ink);
            body.setPadding(dp(2), dp(7), dp(2), dp(9));
            panelBody.addView(body);
        }
        addChoices(choices);
        updatePanel();
        updateAppearance();
    }

    private void addChoices(List<Choice> choices) {
        if (choices.isEmpty()) return;
        LinearLayout group = row();
        for (Choice choice : choices) {
            Button control = button(choice.text());
            control.setSingleLine(false);
            control.setMaxLines(2);
            control.setSelected(choice.active());
            control.setOnClickListener(v -> choice.action().run());
            styleButton(control, choice.active() ? highlight : card, choice.active() ? highlightText : secondary);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, WRAP,
                choice.text().length() > 8 ? 1.34f : 1f);
            params.setMarginStart(group.getChildCount() == 0 ? 0 : dp(4));
            group.addView(control, params);
        }
        panelBody.addView(group, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    private void updatePanel() {
        panel.setVisibility(hasPanel && !running && !showingResults ? VISIBLE : GONE);
    }

    void closePanel() {
        trip = hasPanel = false;
        panelBody.removeAllViews();
        updatePanel();
        updateAppearance();
    }

    boolean hideResults() {
        boolean wasVisible = showingResults;
        showingResults = false;
        results.setVisibility(GONE);
        updatePanel();
        return wasVisible;
    }

    void showResults(double flatFps, double flatP95Ms, double tiltFps, double tiltP95Ms) {
        flatFpsValue.setText(format(flatFps));
        flatP95Value.setText(format(flatP95Ms));
        tiltFpsValue.setText(format(tiltFps));
        tiltP95Value.setText(format(tiltP95Ms));
        showingResults = true;
        updatePanel();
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

        ink = text;
        secondary = muted;
        card = neutral;
        highlight = accent;
        highlightText = accentInk;
        panel.setBackground(shape(surface, 24));
        panelTitle.setTextColor(text);
        styleButton(dismiss, Color.TRANSPARENT, muted);
        liveButton.setVisibility(running ? GONE : VISIBLE);
        liveButton.setEnabled(ready && !running);
        styleButton(liveButton, live ? selected : surface, live ? selectedInk : muted);
        tripButton.setVisibility(running ? GONE : VISIBLE);
        tripButton.setEnabled(ready && !running);
        styleButton(tripButton, trip ? selected : accent, trip ? selectedInk : accentInk);
        benchmarkButton.setText(running ? "Отменить" : "FPS");
        benchmarkButton.setEnabled(ready || running);
        styleButton(benchmarkButton, running ? accent : neutral, running ? accentInk : muted);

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
