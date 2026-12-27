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
    private Button search, bookmarks, locate;
    private TextView count;
    private LabScale scale;
    private LabPlatform.Dock dock;
    private LinearLayout quick;
    private View extras;
    private boolean collapsed;
    private LinearLayout header;
    private LinearLayout bottom;
    private LabPlatform platform;
    private LabControls.Actions actions;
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
        this.actions = actions;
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

        bottom = column();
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
        header = row();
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

    void integrate(LabPlatform features) {
        platform = features;
        backendLabel.setText("Слои");
        backendLabel.setCompoundDrawablePadding(dp(7));
        badge.removeView(backendLabel);
        LinearLayout heading = row();
        heading.addView(backendLabel);
        count = label(11, true);
        count.setText("0");
        count.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams counter = new LinearLayout.LayoutParams(dp(20), dp(20));
        counter.leftMargin = dp(7);
        heading.addView(count, counter);
        badge.addView(heading, 0);
        FrameLayout.LayoutParams badgePos = (FrameLayout.LayoutParams) badge.getLayoutParams();
        badgePos.gravity = Gravity.TOP | Gravity.END;
        badgePos.topMargin = badgePos.rightMargin = dp(16);
        badge.setMinimumHeight(dp(44));
        badge.setGravity(Gravity.CENTER_VERTICAL);
        badge.setPadding(dp(12), dp(7), dp(12), dp(7));
        badge.setContentDescription("Слои карты");
        badge.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        badge.setOnClickListener(v -> { if (running) actions.toggleBenchmark(); else { hideResults(); features.layers(); } });
        ((LayoutParams) bottom.getLayoutParams()).bottomMargin = dp(6);
        removeView(liveButton);
        toolbar.removeAllViews();
        toolbar.setPadding(dp(5), dp(5), dp(5), dp(5));
        search = button("Поиск");
        search.setTextSize(15);
        search.setCompoundDrawablePadding(dp(12));
        search.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        search.setPadding(dp(12), 0, dp(3), 0);
        search.setOnClickListener(v -> { hideResults(); features.search(); });
        toolbar.addView(search, new LinearLayout.LayoutParams(0, dp(48), 1));
        tripButton.setCompoundDrawablePadding(dp(6));
        tripButton.setPadding(dp(14),0,dp(14),0);
        toolbar.addView(tripButton, new LinearLayout.LayoutParams(WRAP, dp(46)));
        liveButton.setPadding(dp(12),0,0,0);
        liveButton.setText("");
        liveButton.setElevation(0);
        liveButton.setContentDescription("Транспорт и метро");
        LinearLayout.LayoutParams liveLayout = new LinearLayout.LayoutParams(dp(46), dp(46));
        liveLayout.setMarginStart(dp(5));
        toolbar.addView(liveButton, liveLayout);
        toolbar.addView(benchmarkButton, new LinearLayout.LayoutParams(MATCH, dp(48)));

        bookmarks = iconButton("Закладки", features::bookmarks);
        bookmarks.setPadding(dp(8),0,0,0);
        bookmarks.setElevation(dp(3));
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(dp(38), dp(38), Gravity.TOP | Gravity.END);
        bp.setMargins(0,dp(71),dp(17),0);
        addView(bookmarks,bp);

        FrameLayout tools = new FrameLayout(getContext());
        tools.setClipChildren(false);
        extras = tools;
        scale = new LabScale(getContext());
        tools.addView(scale, new LayoutParams(dp(114), dp(28), Gravity.BOTTOM | Gravity.START));
        locate = iconButton("Моё место", features::locate);
        locate.setPadding(dp(12),0,0,0);
        locate.setElevation(dp(4));
        tools.addView(locate, new LayoutParams(dp(48), dp(48), Gravity.BOTTOM | Gravity.END));
        LinearLayout.LayoutParams extraParams = new LinearLayout.LayoutParams(MATCH, dp(54));
        extraParams.setMargins(dp(5),0,dp(5),dp(12));
        bottom.addView(tools, 0, extraParams);
        android.widget.HorizontalScrollView shortcuts = new android.widget.HorizontalScrollView(getContext());
        shortcuts.setHorizontalScrollBarEnabled(false);
        quick = row();
        shortcuts.addView(quick);
        bottom.addView(shortcuts, 1, new LinearLayout.LayoutParams(MATCH, WRAP));

        View handle = new View(getContext());
        handle.setBackground(shape(0xffaeb4bf, 3));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(dp(34), dp(4));
        hp.gravity = Gravity.CENTER_HORIZONTAL;
        hp.topMargin = dp(5);
        panel.addView(handle,0,hp);
        header.setOnClickListener(v -> collapse(!collapsed));
        header.setOnTouchListener(new OnTouchListener() {
            private float start;
            @Override public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN -> start = event.getRawY();
                    case android.view.MotionEvent.ACTION_MOVE -> panel.setTranslationY(
                        Math.max(0, Math.min(dp(72), (event.getRawY() - start) * .55f)));
                    case android.view.MotionEvent.ACTION_UP -> {
                        float delta = event.getRawY() - start;
                        if (Math.abs(delta) < dp(8)) v.performClick();
                        else if (delta < -dp(12)) collapse(false);
                        else if (delta > dp(22)) collapse(true);
                        panel.animate().translationY(0).setDuration(145).start();
                    }
                    case android.view.MotionEvent.ACTION_CANCEL -> panel.setTranslationY(0);
                }
                return true;
            }
        });
        quickButtons();
        configureDock();
    }

    boolean useDock() { return dock != null; }
    void configureDock() {
        removeDock();
        dock = platform.dock(index -> {
            hideResults();
            switch (index) {
                case 1 -> platform.search();
                case 2 -> actions.toggleTrip();
                case 3 -> actions.toggleLivePanel();
            }
        }, this::removeDock);
        if (dock != null) {
            bottom.addView(dock.view(), new LinearLayout.LayoutParams(MATCH,dp(58)));
            toolbar.setVisibility(GONE);
        }
        updateAppearance();
    }
    private void removeDock() {
        if (dock == null) return;
        bottom.removeView(dock.view());
        dock = null;
        toolbar.setVisibility(VISIBLE);
    }

    private void collapse(boolean next) {
        collapsed = next;
        ((View) panelBody.getParent()).setVisibility(next ? GONE : VISIBLE);
        header.setContentDescription(next ? "Развернуть карточку" : "Свернуть карточку");
    }

    void updateScale(double meters) { if (scale != null) scale.distance(meters); }

    void updateCount(int layers) {
        if (count == null) return;
        String label = Integer.toString(layers);
        if (!label.contentEquals(count.getText())) count.setText(label);
    }

    void quickButtons() {
        if (quick == null) return;
        quick.removeAllViews();
        for (Choice c : platform.quick()) {
            Button shortcut = button(c.text());
            shortcut.setMaxWidth(dp(184));
            shortcut.setEllipsize(TextUtils.TruncateAt.END);
            shortcut.setCompoundDrawablePadding(dp(8));
            shortcut.setPadding(dp(13),0,dp(16),0);
            shortcut.setElevation(dp(3));
            icon(shortcut, LabIcon.Kind.BOOKMARK, dark ? 0xffadc6ff : 0xff2457bb,18);
            styleButton(shortcut,dark ? 0xff20252d : Color.WHITE, dark ? 0xffedf1f7 : 0xff202933);
            shortcut.setOnClickListener(v -> c.action().run());
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(WRAP, dp(44));
            p.setMargins(dp(2),dp(4),dp(6),dp(6));
            quick.addView(shortcut,p);
        }
        updatePanel();
    }

    private Button iconButton(String label, Runnable callback) {
        Button b = button("");
        b.setContentDescription(label);
        b.setPadding(dp(11), 0, 0, 0);
        b.setOnClickListener(v -> { hideResults(); callback.run(); });
        return b;
    }

    private void icon(TextView v, LabIcon.Kind type, int color, int size) {
        v.setCompoundDrawables(new LabIcon(type, dp(size), color), null, null, null);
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
        if (platform == null) liveButton.setText(label);
        else liveButton.setContentDescription("Транспорт и метро · " + label);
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
        if (!hasPanel || routing != trip) collapse(false);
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
        int count = choices.size();
        int split = count > 4 ? (count + 1) / 2 : count;
        int n = 0;
        for (Choice choice : choices) {
            if (n++ == split) {
                panelBody.addView(group, new LinearLayout.LayoutParams(MATCH, WRAP));
                group = row();
                group.setPadding(0, dp(5), 0, 0);
            }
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
        boolean show = hasPanel && !running && !showingResults;
        if (show && panel.getVisibility() != VISIBLE) {
            panel.setTranslationY(dp(16));
            panel.setAlpha(0f);
            panel.animate().translationY(0).alpha(1f).setDuration(190)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        }
        panel.setVisibility(show ? VISIBLE : GONE);
        if (extras != null) {
            boolean home = !show && !running && !showingResults;
            extras.setVisibility(home ? VISIBLE : GONE);
            ((View) quick.getParent()).setVisibility(home && quick.getChildCount() > 0 ? VISIBLE : GONE);
        }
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
        int accent = dark ? 0xffadc6ff : 0xff2c58bd;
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
        if (platform != null) {
            int active = ready ? (dark ? accent : selectedInk) : disabledInk;
            badge.setBackground(shape(surface, 15));
            backendLabel.setText(running ? "Отменить замер" : "Слои");
            count.setVisibility(running ? GONE : VISIBLE);
            count.setBackground(shape(selected, 10));
            count.setTextColor(selectedInk);
            icon(backendLabel, LabIcon.Kind.LAYERS, active, 20);
            styleButton(search, Color.TRANSPARENT, text);
            styleButton(bookmarks, surface, active);
            styleButton(locate, surface, active);
            styleButton(liveButton, live ? selected : neutral, active);
            scale.setBackground(shape(dark ? 0xe420252d : 0xeaffffff, 9));
            scale.color(text);
            icon(search, LabIcon.Kind.SEARCH, active, 22);
            icon(bookmarks, LabIcon.Kind.BOOKMARK, active, 22);
            icon(locate, LabIcon.Kind.LOCATION, active, 24);
            icon(liveButton, LabIcon.Kind.BUS, active, 22);
            if (getResources().getConfiguration().screenWidthDp >= 345)
                icon(tripButton, LabIcon.Kind.ROUTE, trip ? selectedInk : accentInk, 19);
            for (View v : new View[]{locate, bookmarks, search}) {
                v.setVisibility(running ? GONE : VISIBLE);
                v.setEnabled(ready && !running);
            }
            benchmarkButton.setVisibility(GONE);
            search.setVisibility(VISIBLE);
            liveButton.setVisibility(VISIBLE);
            tripButton.setVisibility(VISIBLE);
            if (dock!=null) {
                dock.view().setBackground(shape(surface,30));
                dock.update(dark,live,trip,ready && !running);
            }
        }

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
