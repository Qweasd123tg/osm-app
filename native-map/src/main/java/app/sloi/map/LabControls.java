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
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.function.IntConsumer;
import java.util.function.Consumer;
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

    private final LabWidgets widgets;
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
    private Button search, locate;
    private TextView count;
    private LabScale scale;
    private LabPlatform.Dock dock;
    private LinearLayout quick;
    private View extras;
    private boolean collapsed;
    private LinearLayout header;
    private LinearLayout headerActions;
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
    private boolean transportPanel;
    private int transportHeight;
    private boolean overview;

    // Keep the card's view hierarchy while telemetry updates its text. In particular,
    // a position update must not interrupt a swipe, scroll, or press on a route card.
    private record CardLayout(boolean routing, List<String> modes, List<String> actions,
                              boolean timeline, boolean description, List<LabTransit.Stop> stops,
                              List<LabTransit.Direction> directions, int direction) {}
    private CardLayout presentedCard;
    private List<LabTimeline.Segment> presentedTimeline = Collections.emptyList();
    private LabTimeline timelineView;
    private TextView cardDescription;
    private List<Choice> modeChoices = Collections.emptyList();
    private List<Choice> actionChoices = Collections.emptyList();
    private final List<Button> modeButtons = new ArrayList<>();
    private final List<Button> actionButtons = new ArrayList<>();
    private IntConsumer pager;
    private record JourneyFields(String from,String to,Runnable findFrom,Runnable findTo,
                                 Runnable pickFrom,Runnable pickTo,Runnable myPlace,
                                 Runnable swap,Runnable refresh) {}
    private JourneyFields fields;
    private List<LabRouter.Route> journeyPages = Collections.emptyList();
    private int journeyIndex;
    private List<LabTransit.Stop> transportStops = Collections.emptyList();
    private Consumer<LabTransit.Stop> stopAction;
    private List<LabTransit.Direction> transportDirections=Collections.emptyList();
    private int directionIndex;
    private IntConsumer directionAction;
    private LinearLayout picker;
    private TextView pickerLabel;
    private Runnable cancelPick;
    private RouteRail rail;
    private record JourneyView(String from, String to, int page, List<LabRouter.Route> routes,
                                String title, String description, List<String> modes,
                                List<String> actions, boolean dark) {}
    private JourneyView presentedJourney;
    private final java.util.WeakHashMap<Button, ButtonStyle> buttonStyles = new java.util.WeakHashMap<>();
    private record ButtonStyle(int background,int foreground,int ripple) {}

    LabControls(Context context, String backend, Actions actions) {
        super(context);
        widgets = LabWidgets.from(context);
        this.actions = actions;
        setClickable(false);
        setFocusable(false);
        setClipChildren(false);
        setClipToPadding(false);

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

        panel = new CardPanel(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(4), dp(14), dp(12));
        panel.setElevation(dp(4));
        panel.setClickable(true);
        panel.setVisibility(GONE);
        header = row();
        panelTitle = label(16, true);
        panelTitle.setMaxLines(2);
        panelTitle.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(panelTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));
        headerActions = row();
        header.addView(headerActions, new LinearLayout.LayoutParams(WRAP, WRAP));
        dismiss = button("×");
        dismiss.setContentDescription("Закрыть карточку");
        dismiss.setTextSize(23);
        dismiss.setOnClickListener(v -> { if(!finishInput()) actions.dismissPanel(); });
        header.addView(dismiss, new LinearLayout.LayoutParams(dp(48), dp(48)));
        panel.addView(header);
        panelBody = column();
        ScrollView scroll = new ScrollView(context) {
            @Override protected void onMeasure(int w, int h) {
                int limit = Math.max(dp(78), LabControls.this.getHeight() * (trip && platform != null ? 53 : 38) / 100);
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(Math.min(MeasureSpec.getSize(h), limit), MeasureSpec.AT_MOST));
            }
        };
        scroll.addView(panelBody);
        panel.addView(scroll, new LinearLayout.LayoutParams(MATCH, WRAP));
        LinearLayout.LayoutParams panelLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
        panelLayout.bottomMargin = dp(8);
        bottom.addView(panel, panelLayout);

        picker=row();picker.setPadding(dp(14),dp(4),dp(4),dp(4));picker.setElevation(dp(4));
        picker.setVisibility(GONE);picker.setClickable(true);
        pickerLabel=label(15,true);
        picker.addView(pickerLabel,new LinearLayout.LayoutParams(0,WRAP,1f));
        Button cancel=button("Отмена");cancel.setOnClickListener(v->{if(cancelPick!=null)cancelPick.run();});
        picker.addView(cancel,new LinearLayout.LayoutParams(WRAP,dp(44)));
        bottom.addView(picker,new LinearLayout.LayoutParams(MATCH,WRAP));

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
        if (presentedJourney != null) {
            JourneyView current=presentedJourney;
            showJourney(current.title(),current.description(),modeChoices,actionChoices);
        } else if (presentedCard!=null) {
            String title=panelTitle.getText().toString();
            String description=cardDescription==null?"":cardDescription.getText().toString();
            presentedCard=null;
            showPanel(trip,title,description,modeChoices,actionChoices,presentedTimeline);
        }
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
        dismiss.setText("");
        dismiss.setPadding(dp(11),0,dp(11),0);
        dismiss.setLayoutParams(new LinearLayout.LayoutParams(dp(44),dp(44)));
        ((LayoutParams) bottom.getLayoutParams()).bottomMargin = 0;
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

        FrameLayout tools = new FrameLayout(getContext());
        tools.setClipChildren(false);
        extras = tools;
        scale = widgets.scale(getContext());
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
        FrameLayout grip = new FrameLayout(getContext());
        FrameLayout.LayoutParams gp = new FrameLayout.LayoutParams(dp(34),dp(4), Gravity.CENTER);
        grip.addView(handle,gp);
        grip.setContentDescription("Свернуть или развернуть карточку");
        grip.setOnClickListener(v -> collapse(!collapsed));
        panel.addView(grip,0,new LinearLayout.LayoutParams(MATCH,dp(18)));
        panelTitle.setOnClickListener(v -> collapse(!collapsed));
        quickButtons();
        configureDock();
    }

    boolean useDock() { return dock != null; }
    void configureDock() {
        if (platform == null) return;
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
        updatePanel();
        updateAppearance();
        invalidateChildren(this);
    }
    private void removeDock() {
        if (dock == null) return;
        bottom.removeView(dock.view());
        dock = null;
        toolbar.setVisibility(VISIBLE);
        updatePanel();
    }

    /** A renderer preference can change while the existing views are attached. */
    private static void invalidateChildren(View view) {
        view.invalidate();
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) invalidateChildren(group.getChildAt(i));
        }
    }

    private void collapse(boolean next) {
        if (next == collapsed) return;
        collapsed = next;
        ((View) panelBody.getParent()).setVisibility(next ? GONE : VISIBLE);
        header.setContentDescription(next ? "Развернуть карточку" : "Свернуть карточку");
        updatePanel();
        updateAppearance();
    }

    boolean collapsePanel() {
        if (!hasPanel || collapsed || showingResults) return false;
        collapse(true);
        return true;
    }

    boolean expandPanel() {
        if (!hasPanel || !collapsed) return false;
        collapse(false);
        return true;
    }

    void paging(IntConsumer move) { pager=move; }

    void journeyFields(String origin,String destination,Runnable findOrigin,Runnable findDestination,
            Runnable pickOrigin,Runnable pickDestination,Runnable myPlace,Runnable swap,Runnable refresh) {
        fields = new JourneyFields(origin,destination,findOrigin,findDestination,pickOrigin,pickDestination,myPlace,swap,refresh);
    }

    void journeyPages(List<LabRouter.Route> routes,int index) {
        journeyPages=routes;
        journeyIndex=index;
    }

    void transportStops(List<LabTransit.Stop> stops,Consumer<LabTransit.Stop> select) {
        transportStops=stops;
        stopAction=select;
    }

    void transportDirections(List<LabTransit.Direction> directions,int selected,IntConsumer select) {
        transportDirections=directions;
        directionIndex=selected;
        directionAction=select;
    }

    void pointPicking(String title,Runnable cancel) {
        cancelPick=cancel;
        if(title!=null)pickerLabel.setText(title);
        picker.setVisibility(cancel!=null?VISIBLE:GONE);
        updatePanel();
    }

    void transportPanel(boolean visible) {
        transportPanel=visible;
        if(!visible)transportHeight=0;
        updatePanel();
    }

    void transportPanel(int heightPx) {
        transportHeight=Math.max(0,heightPx);
        transportPanel=transportHeight>0;
        updatePanel();
    }

    void overview(boolean far) {
        if(overview==far)return;
        overview=far;
        if(locate!=null)updateAppearance();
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
            icon(shortcut, LabIcon.Kind.BOOKMARK, dark ? 0xff9abbf5 : 0xff2457bb,18);
            styleButton(shortcut,dark ? 0xff1e2127 : Color.WHITE, dark ? 0xffe7e9ed : 0xff1e2430);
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
        widgets.icon(v, type.name(), color, dp(size));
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
        if (platform != null && routing && fields != null) {
            showJourney(title, description, modes, choices);
            return;
        }
        if (presentedJourney != null) {
            presentedJourney = null;
            headerActions.removeAllViews();
            rail = null;
        }
        panelTitle.setVisibility(VISIBLE);
        headerActions.setLayoutParams(new LinearLayout.LayoutParams(WRAP,WRAP));
        panelTitle.setTextSize(16);
        boolean newTitle = !TextUtils.equals(title, panelTitle.getText());
        if (newTitle) panelTitle.setText(title);
        hasPanel = true;
        trip = routing;
        CardLayout layout = new CardLayout(routing, choiceLabels(modes), choiceLabels(choices),
            !timeline.isEmpty(), !description.isEmpty(),routing?Collections.emptyList():transportStops,
            routing?Collections.emptyList():transportDirections,directionIndex);
        modeChoices = modes;
        actionChoices = choices;
        if (!layout.equals(presentedCard)) {
            presentedCard = layout;
            panelBody.removeAllViews();
            headerActions.removeAllViews();
            modeButtons.clear();
            actionButtons.clear();
            timelineView = null;
            cardDescription = null;

            addChoices(modes, modeButtons, true);
            if(!routing&&!transportDirections.isEmpty()) {
                LinearLayout tabs=row();tabs.setBackground(shape(card,15));tabs.setPadding(dp(3),dp(3),dp(3),dp(3));
                for(int i=0;i<transportDirections.size();i++) {
                    LabTransit.Direction direction=transportDirections.get(i);
                    String caption=direction.id()==1?"Туда":"Обратно";
                    String terminal=direction.terminal().replaceFirst("(?iu)^конечная станция +","")
                        .replaceFirst("(?iu) *[(](?:посадки|высадки)[^)]*[)]$","").trim();
                    Button tab=button(caption+(terminal.isEmpty()?"":"\n"+terminal));
                    tab.setContentDescription(caption+" · "+direction.terminal());
                    tab.setSingleLine(false);tab.setMaxLines(2);tab.setTextSize(12);
                    tab.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);tab.setPadding(dp(10),dp(4),dp(7),dp(4));
                    tab.setSelected(i==directionIndex);
                    styleButton(tab,i==directionIndex?highlight:Color.TRANSPARENT,i==directionIndex?highlightText:secondary);
                    int chosen=i;
                    tab.setOnClickListener(v->{if(directionAction!=null)directionAction.accept(chosen);});
                    if(!terminal.isEmpty()) tab.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
                        int available=r-l-tab.getPaddingLeft()-tab.getPaddingRight()-dp(4);
                        if(available>0 && r-l!=or-ol)
                            tab.setText(caption+"\n"+TextUtils.ellipsize(terminal,tab.getPaint(),available,TextUtils.TruncateAt.END));
                    });
                    tabs.addView(tab,new LinearLayout.LayoutParams(0,dp(51),1));
                }
                panelBody.addView(tabs,new LinearLayout.LayoutParams(MATCH,WRAP));
            }
            if (layout.timeline()) {
                timelineView = widgets.timeline(getContext(), timeline, dark);
                panelBody.addView(timelineView, timelineLayout());
                presentedTimeline = timeline;
            }
            if (layout.description()) {
                cardDescription = label(14, false);
                cardDescription.setLineSpacing(dp(2), 1);
                cardDescription.setPadding(dp(2), dp(7), dp(2), dp(9));
                panelBody.addView(cardDescription);
            }
            addChoices(choices, actionButtons, false);
            if (!routing && !transportStops.isEmpty()) {
                int color=title.startsWith("Трамвай")?0xffed5a2d:title.startsWith("Троллейбус")?0xffc48900:0xff267ae2;
                for (int i=0;i<transportStops.size();i++) {
                    LabTransit.Stop stop=transportStops.get(i);
                    LinearLayout row=row();
                    FrameLayout marker=new FrameLayout(getContext());
                    View stroke=new View(getContext());stroke.setBackgroundColor(color);
                    FrameLayout.LayoutParams line=new FrameLayout.LayoutParams(dp(2),MATCH,Gravity.CENTER_HORIZONTAL);
                    line.topMargin=i==0?dp(22):0;
                    line.bottomMargin=i==transportStops.size()-1?dp(22):0;
                    marker.addView(stroke,line);
                    View circle=new View(getContext());
                    GradientDrawable dot=shape(i==0||i==transportStops.size()-1?color:dark?0xff1e2127:Color.WHITE,8);
                    dot.setStroke(dp(2),color);
                    circle.setBackground(dot);
                    marker.addView(circle,new FrameLayout.LayoutParams(dp(10),dp(10),Gravity.CENTER));
                    row.addView(marker,new LinearLayout.LayoutParams(dp(22),MATCH));
                    Button stopButton=button(stop.name());
                    stopButton.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                    stopButton.setSingleLine(false); stopButton.setMaxLines(2);
                    stopButton.setPadding(dp(8),dp(4),0,dp(4));
                    stopButton.setTextSize(14);
                    stopButton.setTextColor(ink);
                    stopButton.setBackgroundColor(Color.TRANSPARENT);
                    stopButton.setOnClickListener(v -> { if (stopAction != null) stopAction.accept(stop); });
                    row.addView(stopButton,new LinearLayout.LayoutParams(0,dp(48),1f));
                    panelBody.addView(row,new LinearLayout.LayoutParams(MATCH,dp(48)));
                }
            }
        } else if (timelineView != null && !presentedTimeline.equals(timeline)) {
            int position = panelBody.indexOfChild(timelineView);
            panelBody.removeViewAt(position);
            timelineView = widgets.timeline(getContext(), timeline, dark);
            panelBody.addView(timelineView, position, timelineLayout());
            presentedTimeline = timeline;
        }
        if (newTitle) ((ScrollView) panelBody.getParent()).scrollTo(0, 0);
        if (cardDescription != null && !TextUtils.equals(cardDescription.getText(), description)) {
            cardDescription.setText(description);
        }
        updatePanel();
        updateAppearance();
    }

    private Choice choice(List<Choice> choices, String label) {
        for (Choice choice : choices) if (choice.text().equals(label)) return choice;
        return null;
    }

    private void runAction(String label) {
        Choice action=choice(actionChoices,label);
        if (action!=null) action.action().run();
    }

    private Button tool(String description, LabIcon.Kind kind, Runnable callback) {
        Button result=iconButton(description,callback);
        int dimension=dp(20);
        result.setPadding(0,0,0,0);
        result.setMinWidth(0);
        result.setMinimumWidth(0);
        result.setMinHeight(0);
        result.setMinimumHeight(0);
        result.setGravity(Gravity.CENTER);
        widgets.icon(result,kind.name(),secondary,dimension);
        // The Android compound drawable is left-aligned. Center its icon
        // within the action's 44dp touch target.
        result.setPadding(dp(10),0,dp(10),0);
        result.setBackgroundColor(Color.TRANSPARENT);
        return result;
    }

    private void showJourney(String title, String description, List<Choice> modes, List<Choice> choices) {
        hasPanel=true;
        trip=true;
        modeChoices=modes;
        actionChoices=choices;
        presentedCard=null;
        JourneyView next=new JourneyView(fields.from(),fields.to(),journeyIndex,journeyPages,
            title,description,choiceStates(modes),choiceStates(choices),dark);
        if (next.equals(presentedJourney)) {
            updatePanel();
            return;
        }
        finishInput();
        boolean pageChanged = presentedJourney != null && presentedJourney.page()!=journeyIndex;
        presentedJourney=next;
        modeButtons.clear();
        actionButtons.clear();
        timelineView=null;
        presentedTimeline=Collections.emptyList();
        cardDescription=null;
        headerActions.removeAllViews();
        panelBody.removeAllViews();
        rail=null;

        Choice all=choice(choices,"Все варианты");
        panelTitle.setText("Маршрут");
        panelTitle.setTextSize(20);
        panelTitle.setVisibility(all==null?VISIBLE:GONE);
        headerActions.setLayoutParams(all==null?new LinearLayout.LayoutParams(WRAP,WRAP):
            new LinearLayout.LayoutParams(0,WRAP,1f));
        if (all!=null) {
            String allLabel=(getResources().getConfiguration().screenWidthDp<380?"Все · ":"Все варианты · ")
                +journeyPages.size();
            Button allButton=button(allLabel);
            allButton.setContentDescription("Все варианты · "+journeyPages.size());
            allButton.setMinHeight(0);
            allButton.setMinimumHeight(0);
            allButton.setPadding(dp(9),0,dp(9),0);
            allButton.setOnClickListener(v -> runAction("Все варианты"));
            styleButton(allButton,highlight,highlightText);
            headerActions.addView(allButton,new LinearLayout.LayoutParams(0,dp(40),1f));
        }
        if (choice(choices,"Сохранить")!=null) {
            headerActions.addView(tool("Сохранить маршрут",LabIcon.Kind.BOOKMARK,()->runAction("Сохранить")),
                new LinearLayout.LayoutParams(dp(40),dp(44)));
        }
        if (fields.refresh()!=null) headerActions.addView(tool("Обновить маршрут",LabIcon.Kind.REFRESH,
            ()->{if(fields!=null&&fields.refresh()!=null)fields.refresh().run();}),
            new LinearLayout.LayoutParams(dp(43),dp(44)));
        if (choice(choices,"Обзор")!=null) headerActions.addView(tool("Обзор маршрута",LabIcon.Kind.FIT,()->runAction("Обзор")),
            new LinearLayout.LayoutParams(dp(43),dp(44)));

        LinearLayout endpoints=row();
        endpoints.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout inputs=column();
        inputs.addView(endpoint(true),new LinearLayout.LayoutParams(MATCH,dp(45)));
        LinearLayout.LayoutParams second=new LinearLayout.LayoutParams(MATCH,dp(45));
        second.topMargin=dp(2);
        inputs.addView(endpoint(false),second);
        endpoints.addView(inputs,new LinearLayout.LayoutParams(0,WRAP,1));
        Button swap=tool("Поменять точки",LabIcon.Kind.SWAP,
            ()->{if(fields!=null&&fields.swap()!=null)fields.swap().run();});
        boolean canSwap=fields.swap()!=null;
        swap.setEnabled(canSwap);
        icon(swap,LabIcon.Kind.SWAP,canSwap?highlight:dark?0xff737d8e:0xff9ca3b0,20);
        styleButton(swap,dark?0xff2d323d:0xffe8eaf2,secondary);
        LinearLayout.LayoutParams swapParams=new LinearLayout.LayoutParams(dp(44),dp(44));swapParams.leftMargin=dp(8);
        endpoints.addView(swap,swapParams);
        panelBody.addView(endpoints,new LinearLayout.LayoutParams(MATCH,WRAP));

        if (!journeyPages.isEmpty() && journeyIndex>=0 && journeyIndex<journeyPages.size()) {
            rail=new RouteRail(getContext());
            for (int offset=-1;offset<=1;offset++) {
                int position=journeyIndex+offset;
                if(position>=0 && position<journeyPages.size()) rail.slot(offset,journeyCard(position,offset==0));
            }
            LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(MATCH,WRAP);
            rp.topMargin=dp(8);rp.bottomMargin=dp(8);
            panelBody.addView(rail,rp);
        }

        LinearLayout modeRow = row();
        // Same order as the previous version: walking, bicycle, public transport.
        List<Choice> ordered=new ArrayList<>();
        for (String name:new String[]{"Пешком","Вело","Транспорт"}) {
            Choice selected=choice(modes,name);if(selected!=null)ordered.add(selected);
        }
        Choice filters=choice(choices,"Фильтры");
        int modeIndex=0;
        for(Choice mode:ordered) {
            final String modeKey=mode.text();
            LabIcon.Kind symbol=switch(modeKey){
                case "Пешком"->LabIcon.Kind.WALK;case "Вело"->LabIcon.Kind.BIKE;default->LabIcon.Kind.BUS;
            };
            Runnable chooseMode=()->{Choice current=choice(modeChoices,modeKey);if(current!=null)current.action().run();};
            if(filters!=null) {
                View cell=stackedControl(modeKey,symbol,mode.active(),chooseMode);
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(53),modeKey.equals("Транспорт")?1.3f:1f);
                if(modeIndex++>0)lp.leftMargin=dp(2);
                modeRow.addView(cell,lp);
                continue;
            }
            String label=mode.text().equals("Вело") && filters==null && getResources().getConfiguration().screenWidthDp>=340
                ? "Велосипед" : mode.text();
            Button button=button(label);
            button.setMinHeight(dp(44));button.setMinimumHeight(dp(44));
            button.setTextSize(12);
            button.setPadding(dp(4),0,dp(4),0);
            button.setCompoundDrawablePadding(dp(5));
            icon(button,symbol,mode.active()?highlightText:secondary,21);
            button.setSelected(mode.active());
            segmentedMode(button,mode.active(),modeIndex,ordered.size());
            button.setOnClickListener(v->chooseMode.run());
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(44),1f);
            if(modeIndex++>0)lp.leftMargin=dp(2);
            modeRow.addView(button,lp);
        }
        if(filters!=null) {
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,dp(53),1.13f);p.leftMargin=dp(6);
            modeRow.addView(stackedControl("Фильтры",LabIcon.Kind.FILTERS,false,()->runAction("Фильтры")),p);
            if(choice(choices,"Порядок")!=null) {
                LinearLayout.LayoutParams sortParams=new LinearLayout.LayoutParams(0,dp(53),1.13f);sortParams.leftMargin=dp(2);
                modeRow.addView(stackedControl("Порядок",LabIcon.Kind.SORT,false,()->runAction("Порядок")),sortParams);
            }
        }
        LinearLayout.LayoutParams modeParams=new LinearLayout.LayoutParams(MATCH,WRAP);
        if(journeyPages.isEmpty())modeParams.topMargin=dp(8);
        panelBody.addView(modeRow,modeParams);

        TextView status=label(12,false);
        status.setTextColor(secondary);
        status.setPadding(dp(3),dp(8),dp(3),dp(2));
        String info=description;
        if(info.startsWith("Нажмите на карте точку отправления")||info.startsWith("Выберите на карте точку назначения")
            ||info.startsWith("Выберите начало на карте")) info="";
        if(!journeyPages.isEmpty()){
            int last=description.lastIndexOf('\n');
            if(last>=0)info=description.substring(last+1);
        }
        status.setText(info);
        if(!info.isEmpty())panelBody.addView(status);
        if(choice(choices,"Повторить")!=null) {
            Button retry=button("Повторить");
            styleButton(retry,card,secondary);
            retry.setOnClickListener(v->runAction("Повторить"));
            panelBody.addView(retry,new LinearLayout.LayoutParams(MATCH,dp(44)));
        }
        if(!pageChanged)((ScrollView)panelBody.getParent()).scrollTo(0,0);
        updatePanel();
        updateAppearance();
    }

    private View stackedControl(String name,LabIcon.Kind kind,boolean active,Runnable action) {
        int foreground=active?highlightText:secondary;
        LinearLayout cell=column();
        cell.setGravity(Gravity.CENTER);
        cell.setBackground(new RippleDrawable(ColorStateList.valueOf(dark?0x26ffffff:0x19000000),
            shape(active?highlight:card,active?26:13),shape(Color.WHITE,13)));
        TextView graphic=widgets.text(getContext());
        graphic.setGravity(Gravity.CENTER);graphic.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        icon(graphic,kind,foreground,21);
        cell.addView(graphic,new LinearLayout.LayoutParams(dp(21),dp(21)));
        TextView caption=label(10,true);
        caption.setText(name);caption.setTextColor(foreground);caption.setGravity(Gravity.CENTER);
        caption.setSingleLine();caption.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams labelParams=new LinearLayout.LayoutParams(MATCH,WRAP);labelParams.topMargin=dp(2);
        cell.addView(caption,labelParams);
        cell.setSelected(active);
        cell.setContentDescription(name);
        cell.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        cell.setFocusable(true);
        cell.setOnClickListener(v->action.run());
        return cell;
    }

    private TextView originField,destinationField;
    private Runnable leaveInput;

    /** Edit the existing endpoint. Back restores the original preview, including its scroll position. */
    boolean editEndpoint(boolean origin,android.widget.EditText field,View results,Runnable closed) {
        finishInput();
        TextView previous=origin?originField:destinationField;
        if (previous==null || !previous.isAttachedToWindow() || !(previous.getParent() instanceof LinearLayout row)) return false;
        int pos=row.indexOfChild(previous);
        previous.setVisibility(GONE);
        row.addView(field,pos,new LinearLayout.LayoutParams(0,MATCH,1));
        List<View> hidden=new ArrayList<>();
        for(int i=1;i<panelBody.getChildCount();i++){
            View view=panelBody.getChildAt(i);
            if (view.getVisibility()==VISIBLE) {hidden.add(view);view.setVisibility(GONE);}
        }
        panelBody.addView(results,new LinearLayout.LayoutParams(MATCH,WRAP));
        ((ScrollView)panelBody.getParent()).scrollTo(0,0);
        leaveInput=()->{
            closed.run();
            if(field.hasFocus()) {
                android.view.inputmethod.InputMethodManager manager=getContext().getSystemService(android.view.inputmethod.InputMethodManager.class);
                if(manager!=null)manager.hideSoftInputFromWindow(field.getWindowToken(),0);
                field.clearFocus();
            }
            row.removeView(field);
            previous.setVisibility(VISIBLE);
            panelBody.removeView(results);
            for(View view:hidden)view.setVisibility(VISIBLE);
        };
        field.requestFocus();
        field.postDelayed(()->{
            if (field.isAttachedToWindow()&&field.hasFocus()){
                android.view.inputmethod.InputMethodManager input=getContext().getSystemService(android.view.inputmethod.InputMethodManager.class);
                if(input!=null)input.showSoftInput(field,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }
        },100);
        return true;
    }
    boolean finishInput() {
        if (leaveInput==null) return false;
        Runnable action=leaveInput;
        leaveInput=null;
        action.run();
        return true;
    }
    private LinearLayout endpoint(boolean origin) {
        LinearLayout row=row();
        GradientDrawable surface=shape(dark?0xff232730:Color.WHITE,16);
        int radius=dp(16), join=dp(2);
        surface.setCornerRadii(origin?new float[]{radius,radius,radius,radius,join,join,join,join}:
            new float[]{join,join,join,join,radius,radius,radius,radius});
        row.setBackground(surface);
        row.setPadding(dp(6),0,dp(2),0);
        TextView letter=label(12,true);
        letter.setGravity(Gravity.CENTER);
        letter.setText(origin?"А":"Б");
        letter.setTextColor(origin?secondary:highlightText);
        letter.setBackground(shape(origin?0x228090a0:highlight,20));
        LinearLayout.LayoutParams letterParams=new LinearLayout.LayoutParams(dp(24),dp(24));letterParams.leftMargin=dp(5);
        row.addView(letter,letterParams);
        TextView text=label(14,false);
        text.setPadding(dp(9),0,0,0);
        text.setGravity(Gravity.CENTER_VERTICAL);
        text.setSingleLine();
        text.setEllipsize(TextUtils.TruncateAt.END);
        text.setTextColor(ink);
        if(origin)originField=text; else destinationField=text;
        text.setText(origin?fields.from():fields.to());
        if(!origin&&"Куда".contentEquals(text.getText()))text.setTextColor(secondary);
        text.setOnClickListener(v->{if(fields!=null)(origin?fields.findFrom():fields.findTo()).run();});
        text.setContentDescription((origin?"Откуда":"Куда") + " · " + text.getText());
        row.addView(text,new LinearLayout.LayoutParams(0,MATCH,1f));
        if(origin && fields.myPlace()!=null)row.addView(tool("Моё место",LabIcon.Kind.LOCATION,
            ()->{if(fields!=null&&fields.myPlace()!=null)fields.myPlace().run();}),new LinearLayout.LayoutParams(dp(42),dp(44)));
        row.addView(tool(origin?"Выбрать начало на карте":"Выбрать конец на карте",LabIcon.Kind.PIN,
            ()->{if(fields!=null)(origin?fields.pickFrom():fields.pickTo()).run();}),new LinearLayout.LayoutParams(dp(42),dp(44)));
        return row;
    }

    private void segmentedMode(Button button,boolean active,int position,int total) {
        int background=active?highlight:dark?0xff2d323d:0xffe3e7f0;
        GradientDrawable fill=shape(background,active?28:8);
        if(!active) {
            int inner=dp(8),outer=dp(28);
            int left=position==0?outer:inner,right=position==total-1?outer:inner;
            fill.setCornerRadii(new float[]{left,left,right,right,right,right,left,left});
        }
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(dark?0x26ffffff:0x19000000),fill,null));
        button.setTextColor(active?highlightText:secondary);
    }

    private LinearLayout journeyCard(int position,boolean active) {
        LabRouter.Route route=journeyPages.get(position);
        LinearLayout content=column();
        content.setPadding(dp(12),dp(8),dp(12),dp(9));
        int fill=dark?(active?0xff34445a:0xff303841):(active?0xffe0e9fc:0xffedf1f8);
        content.setBackground(shape(fill,16));
        LinearLayout top=row();
        String[] title=route.title().split(" · ",2);
        LinearLayout copy=column();
        TextView minutes=label(21,true);
        minutes.setText(title[0]);minutes.setTextColor(ink);
        copy.addView(minutes);
        if(title.length>1) {
            TextView detail=label(12,false);detail.setText(title[1]);detail.setTextColor(secondary);copy.addView(detail);
        }
        top.addView(copy,new LinearLayout.LayoutParams(0,WRAP,1));
        if(active && choice(actionChoices,"В путь")!=null) {
            Button start=button("В путь");
            start.setMinHeight(0);start.setMinimumHeight(0);
            start.setPadding(dp(10),0,dp(12),0);
            icon(start,LabIcon.Kind.START,highlightText,16);
            styleButton(start,highlight,highlightText);
            start.setOnClickListener(v -> runAction("В путь"));
            top.addView(start,new LinearLayout.LayoutParams(WRAP,dp(36)));
        }
        content.addView(top);
        LinearLayout.LayoutParams timelineParams=new LinearLayout.LayoutParams(MATCH,dp(28));
        timelineParams.topMargin=dp(6);
        content.addView(widgets.timeline(getContext(),route.timeline(),dark),timelineParams);
        return content;
    }

    /** Three adjacent cards are sufficient to render the full-width swipe. */
    private final class RouteRail extends FrameLayout {
        private float travel;
        RouteRail(Context c){super(c);setClipChildren(true);setClipToPadding(true);}
        void slot(int offset,View child) {
            child.setTag(offset);
            addView(child,new FrameLayout.LayoutParams(MATCH,WRAP));
        }
        @Override protected void onMeasure(int w,int h) {
            int width=MeasureSpec.getSize(w), height=0;
            for(int i=0;i<getChildCount();i++){
                View v=getChildAt(i);
                v.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED));
                height=Math.max(height,v.getMeasuredHeight());
            }
            setMeasuredDimension(width,resolveSize(height,h));
        }
        @Override protected void onLayout(boolean changed,int l,int t,int r,int b) {
            for(int i=0;i<getChildCount();i++){
                View v=getChildAt(i);
                int offset=(Integer)v.getTag(), width=r-l, x=offset*(width+dp(8));
                v.layout(x,0,x+width,b-t);
            }
        }
        void shift(float x){travel=x;for(int i=0;i<getChildCount();i++)getChildAt(i).setTranslationX(x);}
    }

    private final class CardPanel extends LinearLayout {
        private static final int NONE=0,HORIZONTAL=1,VERTICAL=2;
        private final int slop;
        private int direction, pointer=-1;
        private float x,y;
        private boolean heading;
        private android.animation.ValueAnimator settle;
        CardPanel(Context context){super(context);slop=ViewConfiguration.get(context).getScaledTouchSlop();}

        private void start(MotionEvent e) {
            if(settle!=null)settle.cancel();
            if(rail!=null)rail.shift(0);
            pointer=e.getPointerId(0);
            direction=NONE;
            x=e.getRawX();y=e.getRawY();
            heading=header!=null&&e.getY()<=header.getBottom();
            animate().cancel();
        }
        private boolean detect(MotionEvent e) {
            if(pointer<0 || e.getPointerCount()!=1 || e.findPointerIndex(pointer)<0)return false;
            float dx=e.getRawX()-x,dy=e.getRawY()-y;
            if(Math.abs(dx)>slop && Math.abs(dx)>1.25f*Math.abs(dy) && pager!=null && !collapsed)
                direction=HORIZONTAL;
            else if(heading&&Math.abs(dy)>slop&&Math.abs(dy)>1.25f*Math.abs(dx))
                direction=VERTICAL;
            return direction!=NONE;
        }
        private void settleRail(int delta) {
            RouteRail current=rail;
            if(current==null)return;
            int requested=journeyIndex+delta;
            boolean advance=delta!=0 && requested>=0 && requested<journeyPages.size();
            float target=advance?-delta*(current.getWidth()+dp(8)):0;
            if(!android.animation.ValueAnimator.areAnimatorsEnabled()) {
                current.shift(0);
                if(advance&&pager!=null)pager.accept(delta);
                return;
            }
            settle=android.animation.ValueAnimator.ofFloat(current.travel,target);
            settle.setDuration(145);
            settle.setInterpolator(new android.view.animation.DecelerateInterpolator());
            settle.addUpdateListener(v->{if(rail==current)current.shift((Float)v.getAnimatedValue());});
            settle.addListener(new android.animation.AnimatorListenerAdapter(){
                private boolean cancelled;
                @Override public void onAnimationCancel(android.animation.Animator a){cancelled=true;}
                @Override public void onAnimationEnd(android.animation.Animator a){
                    if(rail!=current)return;
                    current.shift(0);
                    if(!cancelled&&advance&&pager!=null&&!collapsed)pager.accept(delta);
                }
            });
            settle.start();
        }
        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            switch(e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN->start(e);
                case MotionEvent.ACTION_MOVE->{if(direction!=NONE||detect(e))return true;}
                case MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL,MotionEvent.ACTION_UP->pointer=-1;
            }
            return super.onInterceptTouchEvent(e);
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            switch(e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> { if(pointer<0)start(e);return true; }
                case MotionEvent.ACTION_MOVE -> {
                    if(direction==NONE&&!detect(e))return true;
                    float dx=e.getRawX()-x,dy=e.getRawY()-y;
                    if(direction==HORIZONTAL) {
                        float travel=Math.max(-getWidth(),Math.min(getWidth(),dx));
                        if((travel>0&&journeyIndex<=0)||(travel<0&&journeyIndex>=journeyPages.size()-1))travel*=.18f;
                        if(rail!=null)rail.shift(travel);
                    } else if(direction==VERTICAL)setTranslationY(Math.max(0,dy));
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL -> {
                    pointer=-1;direction=NONE;
                    if(settle!=null)settle.cancel();
                    if(rail!=null)rail.shift(0);setTranslationY(0);return true;
                }
                case MotionEvent.ACTION_UP -> {
                    if(pointer<0){direction=NONE;return true;}
                    float dx=e.getRawX()-x,dy=e.getRawY()-y;
                    int gesture=direction;
                    pointer=-1;direction=NONE;
                    setTranslationY(0);
                    if(gesture==HORIZONTAL) {
                        settleRail(pager!=null&&Math.abs(dx)>=dp(54)?dx<0?1:-1:0);
                    } else if(gesture==VERTICAL) {
                        if(dy>dp(28))collapse(true);
                        else if(dy<-dp(20))collapse(false);
                    }
                    return true;
                }
            }
            return true;
        }
        @Override protected void onDetachedFromWindow(){
            if(settle!=null)settle.cancel();
            super.onDetachedFromWindow();
        }
    }

    private static List<String> choiceLabels(List<Choice> choices) {
        List<String> labels = new ArrayList<>(choices.size());
        for (Choice choice : choices) labels.add(choice.text());
        return labels;
    }
    private static List<String> choiceStates(List<Choice> choices) {
        List<String> labels=new ArrayList<>(choices.size());
        for(Choice choice:choices)labels.add(choice.text() + (choice.active() ? ":1" : ":0"));
        return labels;
    }

    private LinearLayout.LayoutParams timelineLayout() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, dp(36));
        params.topMargin = dp(9);
        return params;
    }

    private void restyleChoices(List<Choice> choices, List<Button> buttons) {
        for (int i = 0; i < buttons.size(); i++) {
            Button button = buttons.get(i);
            boolean active = choices.get(i).active();
            button.setSelected(active);
            styleButton(button, active ? highlight : card, active ? highlightText : secondary);
        }
    }

    private void addChoices(List<Choice> choices, List<Button> controls, boolean modes) {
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
            int index = controls.size();
            controls.add(control);
            // The most recent callback must be used after a feed update, even if
            // all visible labels stayed identical.
            control.setOnClickListener(v -> {
                List<Choice> current = modes ? modeChoices : actionChoices;
                if (index < current.size()) current.get(index).action().run();
            });
            styleButton(control, choice.active() ? highlight : card, choice.active() ? highlightText : secondary);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, WRAP,
                choice.text().length() > 8 ? 1.34f : 1f);
            params.setMarginStart(group.getChildCount() == 0 ? 0 : dp(4));
            group.addView(control, params);
        }
        panelBody.addView(group, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    private void updatePanel() {
        boolean picking=cancelPick!=null;
        boolean show = hasPanel && !running && !showingResults && !picking && !transportPanel;
        if (show && panel.getVisibility() != VISIBLE) {
            panel.setTranslationY(dp(16));
            panel.setAlpha(0f);
            panel.animate().translationY(0).alpha(1f).setDuration(190)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        }
        panel.setVisibility(show ? VISIBLE : GONE);
        if (extras != null) {
            boolean home = !show && !running && !showingResults && !picking && !transportPanel;
            boolean aboveTransport=transportPanel&&transportHeight>0&&!picking&&!running;
            extras.setVisibility(home||aboveTransport ? VISIBLE : GONE);
            ((View) quick.getParent()).setVisibility(home && quick.getChildCount() > 0 ? VISIBLE : GONE);
            boolean wide=show&&trip&&!collapsed;
            FrameLayout.LayoutParams params=(FrameLayout.LayoutParams)bottom.getLayoutParams();
            int margin=wide?0:dp(12);
            int bottomMargin=aboveTransport?Math.max(0,transportHeight-dp(2)):0;
            if(params.leftMargin!=margin || params.bottomMargin!=bottomMargin) {
                params.setMargins(margin,0,margin,bottomMargin);
                bottom.setLayoutParams(params);
            }
            LinearLayout.LayoutParams panelParams=(LinearLayout.LayoutParams)panel.getLayoutParams();
            int panelBottom=wide?0:dp(8);
            if(panelParams.bottomMargin!=panelBottom){panelParams.bottomMargin=panelBottom;panel.setLayoutParams(panelParams);}
            if(wide)panel.setPadding(dp(16),0,dp(16),dp(10));
            else panel.setPadding(dp(14),dp(4),dp(14),dp(12));
            boolean showDock=!wide&&!picking&&!transportPanel;
            toolbar.setVisibility(showDock&&dock==null?VISIBLE:GONE);
            if(dock!=null)dock.view().setVisibility(showDock?VISIBLE:GONE);
        }
    }

    void closePanel() {
        finishInput();
        trip = hasPanel = false;
        if (presentedCard != null || presentedJourney != null) {
            panelBody.removeAllViews();
            presentedCard = null;
            presentedJourney=null;
            headerActions.removeAllViews();
            rail=null;
            pager=null;
            presentedTimeline = Collections.emptyList();
            timelineView = null;
            cardDescription = null;
            modeChoices = actionChoices = Collections.emptyList();
            modeButtons.clear();
            actionButtons.clear();
        }
        cancelPick=null;
        picker.setVisibility(GONE);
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
        TextView text = widgets.text(getContext());
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        text.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        text.setIncludeFontPadding(false);
        return text;
    }

    private Button button(String title) {
        Button button = widgets.button(getContext());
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
        ButtonStyle style=new ButtonStyle(background,foreground,ripple);
        if(style.equals(buttonStyles.get(button)))return;
        buttonStyles.put(button,style);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),
            shape(background, 24), shape(Color.WHITE, 24)));
        button.setTextColor(foreground);
    }

    private void updateAppearance() {
        int surface = dark ? 0xff1e2127 : Color.WHITE;
        int text = dark ? 0xffe7e9ed : 0xff1e2430;
        int muted = dark ? 0xffb7c2d4 : 0xff526174;
        int neutral = dark ? 0xff303841 : 0xffedf1f8;
        int selected = dark ? 0xff2c3b54 : 0xffe4edff;
        int accent = dark ? 0xff9abbf5 : 0xff305fbc;
        int accentInk = dark ? 0xff142d54 : Color.WHITE;
        int selectedInk = dark ? 0xffbdd2f8 : 0xff224f9e;
        int disabledInk = dark ? 0xff8e98a5 : 0xff758090;

        badge.setBackground(shape(surface, 20));
        backendLabel.setTextColor(text);
        statusLabel.setTextColor(muted);
        pickerLabel.setTextColor(text);
        picker.setBackground(shape(surface,20));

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
        if(platform!=null&&trip&&!collapsed) {
            GradientDrawable sheet=shape(dark?0xff181b22:0xfff1f3fa,28);
            int radius=dp(28);
            sheet.setCornerRadii(new float[]{radius,radius,radius,radius,0,0,0,0});
            panel.setBackground(sheet);
        } else panel.setBackground(shape(surface,24));
        panelTitle.setTextColor(text);
        styleButton(dismiss, platform!=null&&trip?neutral:Color.TRANSPARENT, muted);
        if(platform!=null)icon(dismiss,LabIcon.Kind.CLOSE,muted,22);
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
            FrameLayout.LayoutParams locateParams=(FrameLayout.LayoutParams)locate.getLayoutParams();
            int width=overview?WRAP:dp(48);
            if(locateParams.width!=width){locateParams.width=width;locate.setLayoutParams(locateParams);}
            locate.setText(overview?"Моё место":"");
            locate.setCompoundDrawablePadding(overview?dp(8):0);
            locate.setPadding(dp(12),0,overview?dp(16):0,0);
            styleButton(locate, overview?accent:surface, overview?accentInk:active);
            styleButton(liveButton, live ? selected : neutral, active);
            scale.setBackground(shape(dark ? 0xe420252d : 0xeaffffff, 9));
            scale.color(text);
            icon(search, LabIcon.Kind.SEARCH, active, 22);
            icon(locate, LabIcon.Kind.LOCATION, overview?accentInk:active, 24);
            icon(liveButton, LabIcon.Kind.BUS, active, 22);
            if (getResources().getConfiguration().screenWidthDp >= 345)
                icon(tripButton, LabIcon.Kind.ROUTE, trip ? selectedInk : accentInk, 19);
            for (View v : new View[]{locate, search}) {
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
        if(cardDescription!=null)cardDescription.setTextColor(ink);
        if(presentedCard!=null){
            restyleChoices(modeChoices,modeButtons);
            restyleChoices(actionChoices,actionButtons);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
