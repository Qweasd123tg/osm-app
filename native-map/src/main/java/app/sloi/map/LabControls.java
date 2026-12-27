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
    private final CardPanel panel;
    private final LinearLayout panelBody;
    private final TextView panelTitle;
    private final TextView panelBadge;
    private final TextView panelChevron;
    private final Button dismiss;
    private boolean live = true;
    private boolean trip;
    private boolean hasPanel;
    private boolean showingResults;
    private Button search, locate, recenter, placeSearch, skateAdd;
    private Compass compass;
    private LinearLayout mapActions;
    private boolean locationBusy, watching, placeSelected, canRecenter, skateAvailable, outdoorEditing, externalPicking;
    private int placeHeight;
    private Runnable resetBearing = () -> {}, recenterPlace = () -> {};
    private android.animation.ValueAnimator locationPulse;
    private float locationPulseScale=1f;
    private TextView count;
    private LabScale scale;
    private LabPlatform.Dock dock;
    private String placeName="";
    private LinearLayout quick;
    private View extras;
    private boolean collapsed;
    private boolean lineCard;
    private boolean mayCollapse = true;
    private Runnable holdCamera = () -> {};
    private Runnable onJourneyCollapsed = () -> {};
    private Runnable onJourneyExpanded = () -> {};
    private View panelGrip;
    private int resizeGeneration;
    private ScrollView stopScroll;
    private LabWidgets.LinePanel lineBody;
    private boolean lineFallback;
    private int lineGeneration;
    private final java.util.Map<Integer,Integer> directionScroll = new java.util.HashMap<>();
    private final java.util.List<View> stopRows = new ArrayList<>();
    private String lineKey = "", lineTitle = "";
    private LabTransit.Stop focusedStop;
    private static final android.view.animation.Interpolator SPATIAL = MaterialMotion.SPATIAL;
    private static final android.view.animation.Interpolator RESIZE = MaterialMotion.SLOW_EFFECTS;

    private LinearLayout header;
    private LinearLayout headerActions;
    private LinearLayout bottom;
    private LabPlatform platform;
    private LabControls.Actions actions;
    private int ink, secondary, card, highlight, highlightText;

    record Choice(String text, boolean active, Runnable action) {}
    record QuickChoice(String text, String icon, String markerText, String markerColor, Runnable action) {}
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
    private LabJourneyPanel journeyDetails;
    private Consumer<org.maplibre.android.geometry.LatLng> journeyStopAction=point->{};
    void setJourneyStopAction(Consumer<org.maplibre.android.geometry.LatLng> action){
        journeyStopAction=action;
    }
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
        panelBadge=label(14,true);
        panelBadge.setGravity(Gravity.CENTER);
        panelBadge.setVisibility(GONE);
        panelBadge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams badgeSize=new LinearLayout.LayoutParams(dp(48),dp(48));
        badgeSize.rightMargin=dp(10);
        header.addView(panelBadge,badgeSize);
        panelTitle = label(16, true);
        panelTitle.setMaxLines(2);
        panelTitle.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(panelTitle, new LinearLayout.LayoutParams(0, WRAP, 1f));
        panelChevron=label(13,true);
        panelChevron.setGravity(Gravity.CENTER);
        panelChevron.setVisibility(GONE);
        panelChevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        panelChevron.setPadding(dp(12),0,dp(12),0);
        panelChevron.setOnClickListener(v->toggleCard());
        header.addView(panelChevron,new LinearLayout.LayoutParams(dp(48),dp(48)));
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
                int total=LabControls.this.getHeight();
                if(total<=0)total=getResources().getDisplayMetrics().heightPixels;
                int height=trip&&platform!=null?Math.min(dp(journeyDetails==null?476:552),total*65/100):
                    lineCard?total*47/100:total*38/100;
                int limit=Math.max(dp(78),height-header.getMeasuredHeight()-dp(26));
                if(lineBody!=null) {
                    limit=Math.max(dp(128),limit);
                    lineBody.heightLimit(limit);
                }
                if(leaveInput!=null) limit=Math.max(dp(96), Math.min(dp(340),total*91/100)-dp(60));
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(Math.min(MeasureSpec.getSize(h), limit), MeasureSpec.AT_MOST));
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFillViewport(false);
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
        picker.addView(cancel,new LinearLayout.LayoutParams(WRAP,dp(48)));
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
        if(quick!=null)quickButtons();
        if (presentedJourney != null) {
            JourneyView current=presentedJourney;
            showJourney(current.title(),current.description(),modeChoices,actionChoices);
        } else if (presentedCard!=null) {
            String title=lineCard?lineTitle:panelTitle.getText().toString();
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
        badge.setMinimumHeight(dp(48));
        badge.setGravity(Gravity.CENTER_VERTICAL);
        badge.setPadding(dp(16), dp(8), dp(16), dp(8));
        badge.setContentDescription("Слои карты");
        badge.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        badge.setOnClickListener(v -> { if (running) actions.toggleBenchmark(); else { hideResults(); mapHaptic(badge); features.cancelMapLocate(); features.layers(); } });
        dismiss.setText("");
        dismiss.setPadding(dp(11),0,dp(11),0);
        dismiss.setLayoutParams(new LinearLayout.LayoutParams(dp(48),dp(48)));
        ((LayoutParams) bottom.getLayoutParams()).bottomMargin = 0;
        removeView(liveButton);
        toolbar.removeAllViews();
        toolbar.setPadding(dp(8), dp(8), dp(8), dp(8));
        search = button("Поиск");
        search.setTextSize(16);
        search.setContentDescription("Поиск");
        tripButton.setContentDescription("Маршрут");
        search.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(search.length()==0 && (r-l)!=(or-ol))centerSearchIcon(r-l);
        });
        search.setCompoundDrawablePadding(dp(11));
        search.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        search.setPadding(dp(10), 0, dp(3), 0);
        search.setOnClickListener(v -> { hideResults(); mapHaptic(search); features.cancelMapLocate(); features.search(); });
        toolbar.addView(search, new LinearLayout.LayoutParams(0, dp(48), 1));
        mapPress(search);mapPress(tripButton);mapPress(liveButton);mapPress(badge);
        tripButton.setOnClickListener(v -> { hideResults(); mapHaptic(tripButton); features.beforeTrip(); actions.toggleTrip(); });
        tripButton.setTextSize(14);
        liveButton.setOnClickListener(v -> { hideResults(); mapHaptic(liveButton); features.cancelMapLocate(); actions.toggleLivePanel(); });
        tripButton.setCompoundDrawablePadding(dp(7));
        tripButton.setPadding(dp(14),0,dp(14),0);
        LinearLayout.LayoutParams routeLayout = new LinearLayout.LayoutParams(WRAP,dp(48));
        routeLayout.leftMargin=dp(4);
        toolbar.addView(tripButton, routeLayout);
        liveButton.setPadding(dp(12),0,dp(12),0);
        liveButton.setText("");
        liveButton.setElevation(0);
        liveButton.setContentDescription("Транспорт и метро");
        LinearLayout.LayoutParams liveLayout = new LinearLayout.LayoutParams(dp(48), dp(48));
        liveLayout.setMarginStart(dp(4));
        toolbar.addView(liveButton, liveLayout);
        toolbar.addView(benchmarkButton, new LinearLayout.LayoutParams(MATCH, dp(48)));

        FrameLayout tools = new FrameLayout(getContext());
        tools.setClipChildren(false);
        extras = tools;
        scale = widgets.scale(getContext());
        tools.setClipToPadding(false);
        tools.addView(scale, new LayoutParams(dp(114), dp(29), Gravity.BOTTOM | Gravity.START));
        mapActions = column();
        mapActions.setGravity(Gravity.END);
        mapActions.setClipChildren(false);
        mapActions.setClipToPadding(false);
        compass = new Compass(getContext());
        compass.setContentDescription("Север вверху");
        compass.setElevation(dp(4));
        compass.setVisibility(GONE);
        compass.setSoundEffectsEnabled(false);
        compass.setOnClickListener(v -> { mapHaptic(compass); features.cancelMapLocate(); resetBearing.run(); });
        mapActions.addView(compass,new LinearLayout.LayoutParams(dp(48),dp(48)));
        locate = iconButton("Моё местоположение", features::locate);
        locate.setTextSize(14);
        locate.setElevation(dp(4));
        mapActions.addView(locate,new LinearLayout.LayoutParams(dp(48),dp(48)));
        recenter = iconButton("Вернуть к выбранному месту", () -> { features.cancelMapLocate(); recenterPlace.run(); });
        recenter.setElevation(dp(4));
        recenter.setVisibility(GONE);
        mapActions.addView(recenter,new LinearLayout.LayoutParams(dp(48),dp(48)));
        skateAdd = iconButton("Отметить покрытие для скейта",features::addSkateMark);
        skateAdd.setElevation(dp(4));
        skateAdd.setVisibility(GONE);
        mapActions.addView(skateAdd,new LinearLayout.LayoutParams(dp(48),dp(48)));
        tools.addView(mapActions,new LayoutParams(WRAP,WRAP,Gravity.BOTTOM|Gravity.END));
        LinearLayout.LayoutParams extraParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        extraParams.setMargins(dp(8),0,dp(4),dp(14));
        bottom.addView(tools, 0, extraParams);
        placeSearch=iconButton("Поиск", () -> { features.cancelMapLocate(); features.search(); });
        placeSearch.setElevation(dp(4));
        placeSearch.setVisibility(GONE);
        LayoutParams placeSearchPos=new LayoutParams(dp(48),dp(48),Gravity.TOP|Gravity.START);
        placeSearchPos.setMargins(dp(58),dp(16),0,0);
        addView(placeSearch,placeSearchPos);
        android.widget.HorizontalScrollView shortcuts = new android.widget.HorizontalScrollView(getContext());
        shortcuts.setHorizontalScrollBarEnabled(false);
        shortcuts.setClipChildren(false);
        shortcuts.setClipToPadding(false);
        quick = row();
        quick.setClipChildren(false);
        quick.setClipToPadding(false);
        shortcuts.addView(quick);
        bottom.addView(shortcuts, 1, new LinearLayout.LayoutParams(MATCH, WRAP));

        View handle = new View(getContext());
        handle.setBackground(shape(MaterialPalette.of(dark).muted, 2));
        handle.setAlpha(.4f);
        FrameLayout grip = new FrameLayout(getContext());
        FrameLayout.LayoutParams gp = new FrameLayout.LayoutParams(dp(32),dp(4), Gravity.CENTER);
        grip.addView(handle,gp);
        grip.setContentDescription("Свернуть или развернуть карточку");
        panelGrip=grip;
        grip.setOnClickListener(v -> toggleCard());

        panel.addView(grip,0,new LinearLayout.LayoutParams(MATCH,dp(24)));
        panelTitle.setOnClickListener(v -> toggleCard());
        panelBadge.setOnClickListener(v -> toggleCard());
        quickButtons();
        configureDock();
    }

    boolean useDock() { return dock != null; }
    void configureDock() {
        if (platform == null) return;
        removeDock();
        lineFallback=false;
        if(lineCard && presentedCard!=null && !transportDirections.isEmpty()){
            if(lineBody!=null) directionScroll.put(directionIndex,lineBody.scrollPosition());
            else if(stopScroll!=null) directionScroll.put(directionIndex,stopScroll.getScrollY());
            lineGeneration++;
            lineBody=null;
            presentedCard=null;
            showPanel(false,lineTitle,"",modeChoices,actionChoices);
        }
        dock = platform.dock(index -> {
            hideResults();
            switch (index) {
                case 1 -> { platform.cancelMapLocate(); platform.search(); }
                case 2 -> { platform.beforeTrip(); actions.toggleTrip(); }
                case 3 -> { platform.cancelMapLocate(); actions.toggleLivePanel(); }
            }
        }, this::removeDock);
        if (dock != null) {
            bottom.addView(dock.view(), new LinearLayout.LayoutParams(MATCH,dp(64)));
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

    void cameraHold(Runnable hold) { holdCamera=hold; }
    void onJourneyCollapsed(Runnable action) { onJourneyCollapsed=action; }
    void onJourneyExpanded(Runnable action) { onJourneyExpanded=action; }
    void collapseAllowed(boolean allowed) { mayCollapse=allowed; }
    boolean isCollapsed() { return collapsed; }

    void lineCard(String key) {
        String next=key==null?"":key;
        if(!lineKey.equals(next)){
            lineKey=next;
            lineTitle="";
            lineBody=null;
            directionScroll.clear();
            presentedCard=null;
            focusedStop=null;
            stopScroll=null;
            stopRows.clear();
            collapsed=false;
            panel.cancelMotion();
        }
        lineCard=platform!=null&&!next.isEmpty();
    }

    private void toggleCard() {
        if(collapsed) collapse(false);
        else if (!collapsePanel() && mayCollapse) actions.dismissPanel();
    }

    private float visiblePanelTop() {
        return bottom.getTop()+panel.getTop()+panel.getTranslationY();
    }

    private void collapse(boolean next) {
        if (next == collapsed) return;
        boolean animate=hasPanel&&panel.isShown()&&panel.getHeight()>0;
        float oldTop=visiblePanelTop();
        holdCamera.run();
        panel.cancelMotion();
        collapsed = next;
        if(next) finishInput();
        // Retain the live view hierarchy while collapsed, including the
        // direction's scroll offset. The route chip uses the same state.
        updatePanel();
        updateAppearance();
        if(animate) animateResize(oldTop);
        if(next&&trip)onJourneyCollapsed.run();
    }

    private void animateResize(float oldTop) {
        if(!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        int generation=++resizeGeneration;
        android.view.ViewTreeObserver observer=panel.getViewTreeObserver();
        observer.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener(){
            @Override public boolean onPreDraw(){
                if(panel.getViewTreeObserver().isAlive())panel.getViewTreeObserver().removeOnPreDrawListener(this);
                if(generation==resizeGeneration&&panel.isShown()) panel.resizeFrom(oldTop-visiblePanelTop());
                return true;
            }
        });
        panel.requestLayout();
    }

    boolean collapsePanel() {
        if (!hasPanel || collapsed || showingResults || !mayCollapse
                || (platform!=null&&trip&&journeyPages.isEmpty())) return false;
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

    void revealStop(LabTransit.Stop stop) {
        int index=transportStops.indexOf(stop);
        if(index<0)return;
        focusedStop=stop;
        if(lineBody!=null){ lineBody.reveal(index); return; }
        if(stopScroll==null || index>=stopRows.size())return;
        ScrollView scroll=stopScroll;
        View row=stopRows.get(index);
        for(View item:stopRows) {
            View label=((LinearLayout)item).getChildAt(1);
            label.setSelected(item==row);
            if(item.getBackground() instanceof GradientDrawable fill)
                fill.setColor(item==row?MaterialPalette.of(dark).selected:MaterialPalette.of(dark).surface);
        }
        scroll.post(()->{
            if(scroll!=stopScroll || focusedStop!=stop)return;
            int y=Math.max(0,row.getTop()-(scroll.getHeight()-row.getHeight())/2);
            if(android.animation.ValueAnimator.areAnimatorsEnabled()) scroll.smoothScrollTo(0,y);
            else scroll.scrollTo(0,y);
        });
    }

    private LabWidgets.LinePanel newLineBody() {
        String key=lineKey;
        int generation=++lineGeneration;
        return widgets.linePanel(getContext(),(index,offset)->{
            if(lineGeneration!=generation||!lineKey.equals(key)||directionAction==null||index==directionIndex)return;
            directionScroll.put(directionIndex,offset);
            directionAction.accept(index);
        },index->{
            if(lineGeneration!=generation||!lineKey.equals(key)||index<0||index>=transportStops.size())return;
            focusedStop=transportStops.get(index);
            if(stopAction!=null)stopAction.accept(focusedStop);
        },()->{
            if(lineGeneration!=generation||!lineKey.equals(key)||lineBody==null||!hasPanel)return;
            lineFallback=true;
            lineBody=null;
            presentedCard=null;
            showPanel(false,lineTitle,"",modeChoices,actionChoices);
        });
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
        MaterialPalette colors=MaterialPalette.of(dark);
        int text=colors.ink;
        int symbol=colors.accent;
        for (QuickChoice choice : platform.quick()) {
            LinearLayout shortcut=row();
            shortcut.setPadding(dp(14),0,dp(14),0);
            shortcut.setClickable(true);
            shortcut.setFocusable(true);
            shortcut.setElevation(dp(3));
            mapButtonBackground(shortcut,colors.surface,24);
            mapPress(shortcut);
            String color=choice.markerColor();
            String marker=choice.markerText();
            boolean badge=color!=null&&!color.isBlank() || marker!=null&&!marker.isBlank();
            int fill=symbol;
            if(color!=null&&!color.isBlank()) {
                try { fill=Color.parseColor(color); } catch(IllegalArgumentException ignored) {}
            }
            int markerInk=Color.luminance(fill)>.2f?0xff16181c:Color.WHITE;
            int markerHeight=dp(badge?28:20);
            int markerWidth=markerHeight;
            TextView glyph=label(badge?14:13,true);
            glyph.setGravity(Gravity.CENTER);
            glyph.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            if(badge)glyph.setBackground(shape(fill,14));
            if(marker!=null&&!marker.isBlank()) {
                // Android's text rendering supplies the full emoji font.
                android.icu.text.BreakIterator graphemes=android.icu.text.BreakIterator.getCharacterInstance();
                graphemes.setText(marker);
                int length=0;
                for(int end=graphemes.first();(end=graphemes.next())!=android.icu.text.BreakIterator.DONE;)length++;
                glyph=new TextView(getContext());
                glyph.setText(marker);
                glyph.setGravity(Gravity.CENTER);
                glyph.setTextColor(markerInk);
                glyph.setTypeface(Typeface.create("sans-serif",Typeface.BOLD));
                glyph.setTextSize(TypedValue.COMPLEX_UNIT_DIP,length>2?12:length==2?10:14);
                glyph.setSingleLine(true);
                glyph.setIncludeFontPadding(false);
                glyph.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
                glyph.setBackground(shape(fill,14));
                float advance=glyph.getPaint().measureText(marker);
                if(length>2)markerWidth=Math.max(markerHeight,Math.min(dp(62),(int)Math.ceil(advance)+dp(12)));
                if(advance>markerWidth-dp(4))glyph.setTextScaleX((markerWidth-dp(4))/advance);
            }else {
                int size=badge?18:20;
                int inset=dp(badge?5:0);
                glyph.setPadding(inset,0,inset,0);
                mapIcon(glyph,choice.icon(),LabIcon.Kind.BOOKMARK,badge?markerInk:symbol,size);
            }
            shortcut.addView(glyph,new LinearLayout.LayoutParams(markerWidth,markerHeight));
            TextView caption=label(14,true);
            caption.setText(choice.text());
            caption.setTextColor(text);
            caption.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            caption.setMaxWidth(dp(Math.min(180,Math.round(getResources().getConfiguration().screenWidthDp*.48f))));
            caption.setSingleLine();
            caption.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams captionSize=new LinearLayout.LayoutParams(WRAP,WRAP);
            captionSize.leftMargin=dp(8);
            shortcut.addView(caption,captionSize);
            shortcut.setContentDescription("Построить маршрут · "+choice.text());
            shortcut.setOnClickListener(v -> { mapHaptic(shortcut); platform.beforeTrip(); choice.action().run(); });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(WRAP, dp(48));
            p.setMargins(0,dp(5),dp(7),dp(5));
            quick.addView(shortcut,p);
        }
        updatePanel();
    }

    private void mapIcon(TextView target,String kind,LabIcon.Kind fallback,int color,int size) {
        try { widgets.icon(target,kind,color,dp(size)); }
        catch(IllegalArgumentException|NullPointerException unavailable) { icon(target,fallback,color,size); }
    }

    private void mapButtonBackground(View target,int color,int radius) {
        int ripple=dark?0x26ffffff:0x19000000;
        target.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),shape(color,radius),shape(Color.WHITE,radius)));
    }

    private void mapHaptic(View target) {
        target.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
    }

    private void mapPress(View target) {
        target.setSoundEffectsEnabled(false);
        target.setOnTouchListener((v,event)->{
            switch(event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> v.animate().scaleX(.96f).scaleY(.96f).setDuration(120).setInterpolator(MaterialMotion.FAST_EFFECTS).start();
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(MaterialMotion.FAST_SPATIAL).start();
            }
            return false;
        });
    }

    void mapCameraActions(Runnable reset,Runnable recenter) {
        resetBearing=reset;
        recenterPlace=recenter;
    }

    void cameraBearing(double bearing) {
        if(compass==null)return;
        compass.bearing((float)bearing);
        if(compass.setNorth(Math.abs(Math.IEEEremainder(bearing,360))<.05)) {
            layoutMapActions();
            styleMapControls();
        }
    }

    void placeName(String label) {
        String next=label==null?"":label.trim();
        if(placeName.equals(next))return;
        placeName=next;
        if(dock!=null)dock.update(dark,watching,placeName,ready && !running);
        if(search!=null)search.setContentDescription(next.isEmpty()?"Поиск":"Поиск · "+next);
    }

    void selectedPlace(boolean present, boolean far) {
        if(placeSelected==present&&canRecenter==far)return;
        placeSelected=present;
        canRecenter=far;
        if(recenter==null)return;
        if(far&&recenter.getVisibility()!=VISIBLE) {
            recenter.setAlpha(.6f);
            recenter.setTranslationY(dp(6));
            recenter.animate().alpha(1f).translationY(0).setDuration(200).setInterpolator(RESIZE).start();
        }
        recenter.setVisibility(far?VISIBLE:GONE);
        layoutMapActions();
        styleMapControls();
    }

    void pointPicking(boolean picking) {
        if(externalPicking==picking)return;
        externalPicking=picking;
        updatePanel();
    }

    void applyMapInsets() { if(extras!=null)updatePanel(); }

    void placeCardHeight(int height) {
        height=Math.max(0,height);
        if(placeHeight==height)return;
        placeHeight=height;
        updatePanel();
    }

    void skateAction(boolean available,boolean editing) {
        if(skateAvailable==available&&outdoorEditing==editing)return;
        skateAvailable=available;
        outdoorEditing=editing;
        updatePanel();
    }

    void locationBusy(boolean busy) {
        if(locationBusy==busy)return;
        locationBusy=busy;
        if(locate==null)return;
        styleMapControls();
        if(locationPulse!=null) {
            locationPulse.cancel();
            locationPulse=null;
        }
        locationPulseScale=1f;
        locate.invalidate();
        if(busy&&android.animation.ValueAnimator.areAnimatorsEnabled()) {
            locationPulse=android.animation.ValueAnimator.ofFloat(1f,.77f);
            locationPulse.setDuration(1000);
            locationPulse.setRepeatMode(android.animation.ValueAnimator.REVERSE);
            locationPulse.setRepeatCount(android.animation.ValueAnimator.INFINITE);
            locationPulse.addUpdateListener(animator-> {
                locationPulseScale=(float)animator.getAnimatedValue();
                locate.invalidate();
            });
            locationPulse.start();
        }
    }

    void watching(boolean active) {
        if(watching==active)return;
        watching=active;
        if(dock!=null)dock.update(dark,watching,placeName,ready&&!running);
        if(platform!=null)updateWatchDot();
    }

    private void layoutMapActions() {
        if(mapActions==null)return;
        int height=getResources().getConfiguration().screenHeightDp;
        boolean landscape=getResources().getConfiguration().screenWidthDp<800 &&
            (height<=520||(height<=700&&(transportPanel||lineCard)));
        mapActions.setOrientation(landscape?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL);
        mapActions.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        boolean first=true;
        for(int i=0;i<mapActions.getChildCount();i++) {
            View child=mapActions.getChildAt(i);
            if(child.getVisibility()==GONE)continue;
            LinearLayout.LayoutParams params=(LinearLayout.LayoutParams)child.getLayoutParams();
            int top=first||landscape?0:dp(8),left=first||!landscape?0:dp(8);
            if(params.topMargin!=top||params.leftMargin!=left){
                params.topMargin=top;params.leftMargin=left;child.setLayoutParams(params);
            }
            first=false;
        }
    }

    private final class Compass extends View {
        private final android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path arrow=new android.graphics.Path();
        private float bearing;
        private boolean north=true;
        Compass(Context context){super(context);setClickable(true);setFocusable(true);}
        void bearing(float value){if(value!=bearing){bearing=value;invalidate();}}
        boolean setNorth(boolean value) {
            if(north==value)return false;
            north=value;
            animate().cancel();
            if(value) {
                setClickable(false);setFocusable(false);
                animate().alpha(0f).scaleX(.9f).scaleY(.9f).setDuration(180).setInterpolator(SPATIAL)
                    .withEndAction(()->{if(north){setVisibility(GONE);layoutMapActions();}}).start();
            }else {
                setVisibility(VISIBLE);
                setClickable(true);setFocusable(true);
                animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(SPATIAL).start();
            }
            return true;
        }
        @Override protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            float size=dp(26),ratio=size/24;
            canvas.save();
            canvas.translate(getWidth()/2f,getHeight()/2f);
            canvas.rotate(-bearing);
            canvas.scale(ratio,ratio);
            canvas.translate(-12f,-12f);
            arrow.reset();arrow.moveTo(12,2);arrow.lineTo(7,12);arrow.lineTo(17,12);arrow.close();
            paint.setColor(0xffd34f52);canvas.drawPath(arrow,paint);
            arrow.reset();arrow.moveTo(12,22);arrow.lineTo(17,12);arrow.lineTo(7,12);arrow.close();
            paint.setColor(dark?0xffa6adb9:0xff606a7b);canvas.drawPath(arrow,paint);
            canvas.restore();
        }
    }

    private Button iconButton(String label, Runnable callback) {
        Button b = button("");
        b.setContentDescription(label);
        b.setPadding(dp(11), 0, 0, 0);
        b.setOnClickListener(v -> { hideResults(); mapHaptic(b); callback.run(); });
        mapPress(b);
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
        return getHeight() - bottom.getTop();
    }

    // A popup can share the space beside the floating map buttons. Reserve
    // only the solid cards, shortcuts and bottom bar, even while dragging.
    int popupCoveredHeight() {
        if (extras == null || extras.getVisibility() != VISIBLE) return coveredHeight();
        for (int i=1; i<bottom.getChildCount(); ++i) {
            View row=bottom.getChildAt(i);
            if(row.getVisibility()==VISIBLE && row.getHeight()>0)
                return getHeight()-bottom.getTop()-row.getTop();
        }
        return Math.max(0,getHeight()-bottom.getBottom());
    }

    int popupToolbarBottom() {
        return badge.getVisibility()==VISIBLE ? badge.getBottom() : 0;
    }

    void showPanel(boolean routing, String title, String description, List<Choice> modes, List<Choice> choices,
            List<LabTimeline.Segment> timeline) {
        if (!hasPanel || routing != trip) {
            collapsed=false;
            panel.cancelMotion();
        }
        if (platform != null && routing && fields != null) {
            showJourney(title, description, modes, choices);
            return;
        }
        if (presentedJourney != null) {
            presentedJourney = null;
            journeyDetails=null;
            headerActions.removeAllViews();
            rail = null;
        }
        panelTitle.setVisibility(VISIBLE);
        headerActions.setLayoutParams(new LinearLayout.LayoutParams(WRAP,WRAP));
        panelTitle.setTextSize(lineCard?22:16);
        boolean newTitle = !TextUtils.equals(title,lineCard?lineTitle:panelTitle.getText());
        if(lineCard)lineTitle=title;
        else if(newTitle)panelTitle.setText(title);
        hasPanel = true;
        trip = routing;
        CardLayout layout = new CardLayout(routing, choiceLabels(modes), choiceLabels(choices),
            !timeline.isEmpty(), !description.isEmpty(),routing?Collections.emptyList():transportStops,
            routing?Collections.emptyList():transportDirections,directionIndex);
        modeChoices = modes;
        actionChoices = choices;
        if (!layout.equals(presentedCard)) {
            boolean changedDirection=presentedCard!=null&&lineCard&&!newTitle
                && presentedCard.direction()!=directionIndex;
            if(stopScroll!=null && presentedCard!=null&&!newTitle)
                directionScroll.put(presentedCard.direction(),stopScroll.getScrollY());
            if(changedDirection) focusedStop=null;
            panel.cancelRail();
            stopScroll=null;
            stopRows.clear();
            presentedCard = layout;
            boolean interactiveLine=lineCard && !routing && modes.isEmpty() && choices.isEmpty()
                && !layout.description() && !layout.timeline() && !transportDirections.isEmpty()
                && !transportStops.isEmpty() && !lineFallback;
            if(!interactiveLine)lineBody=null;
            else if(lineBody==null)lineBody=newLineBody();
            if(lineBody==null || lineBody.view().getParent()!=panelBody)panelBody.removeAllViews();
            headerActions.removeAllViews();
            modeButtons.clear();
            actionButtons.clear();
            timelineView = null;
            cardDescription = null;

            addChoices(modes, modeButtons, true);
            if(lineBody!=null){
                int color=title.startsWith("Трамвай")?0xffeb5a2b:title.startsWith("Троллейбус")?0xffb77900:0xff1a73f0;
                if(lineBody.view().getParent()!=panelBody)
                    panelBody.addView(lineBody.view(),new LinearLayout.LayoutParams(MATCH,WRAP));
                lineBody.display(transportDirections,directionIndex,transportStops,
                    focusedStop==null?-1:transportStops.indexOf(focusedStop),color,dark,
                    directionScroll.getOrDefault(directionIndex,0));
            } else if(!routing&&!transportDirections.isEmpty()) {
                LinearLayout tabs=row();
                MaterialPalette lineColors=MaterialPalette.of(dark);
                int inactive=lineColors.high;
                int chosenFill=lineColors.selected;
                int chosenInk=lineColors.onSelected;
                for(int i=0;i<transportDirections.size();i++) {
                    LabTransit.Direction direction=transportDirections.get(i);
                    String caption=direction.id()==1?"Туда":"Обратно";
                    String terminal=LabTransit.displayName(direction.terminal())
                        .replaceFirst("(?iu) *[(](?:посадки|высадки)[^)]*[)]$","").trim();
                    LinearLayout tab=column();
                    tab.setPadding(dp(14),dp(8),dp(12),dp(8));
                    tab.setGravity(Gravity.CENTER_VERTICAL);
                    boolean active=i==directionIndex;
                    int text=active?chosenInk:ink;
                    GradientDrawable background=shape(active?chosenFill:inactive,active?32:8);
                    int left=dp(i==0||active?32:8), right=dp(i==transportDirections.size()-1||active?32:8);
                    background.setCornerRadii(new float[]{left,left,right,right,right,right,left,left});
                    tab.setBackground(new RippleDrawable(ColorStateList.valueOf(dark?0x26ffffff:0x17000000),background,null));
                    LinearLayout top=row();
                    TextView name=label(13,true); name.setText(caption);name.setTextColor(text);
                    top.addView(name,new LinearLayout.LayoutParams(0,WRAP,1));
                    if(active){
                        TextView check=label(13,true);
                        widgets.icon(check,"CHECK",text,dp(16));check.setGravity(Gravity.END);
                        top.addView(check,new LinearLayout.LayoutParams(dp(20),WRAP));
                    }
                    tab.addView(top);
                    TextView destination=label(12,false);
                    destination.setText(terminal);
                    destination.setTextColor(active?chosenInk:secondary);
                    destination.setMaxLines(2);
                    destination.setEllipsize(TextUtils.TruncateAt.END);
                    tab.addView(destination);
                    tab.setContentDescription(caption+" · "+direction.terminal());
                    tab.setSelected(active);
                    tab.setFocusable(true);
                    int chosen=i;
                    tab.setOnClickListener(v->{if(directionAction!=null)directionAction.accept(chosen);});
                    LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,WRAP,1);
                    if(i>0)lp.leftMargin=dp(2);
                    tab.setMinimumHeight(dp(64));
                    tabs.addView(tab,lp);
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
            if (lineBody==null && !routing && !transportStops.isEmpty()) {
                int color=title.startsWith("Трамвай")?0xffeb5a2b:title.startsWith("Троллейбус")?0xffc48900:0xff1a73f0;
                stopScroll=new ScrollView(getContext()) {
                    @Override protected void onMeasure(int w,int h){
                        int limit=Math.min(dp(248),LabControls.this.getHeight()*27/100);
                        super.onMeasure(w,MeasureSpec.makeMeasureSpec(Math.max(dp(52),Math.min(limit,MeasureSpec.getMode(h)==MeasureSpec.UNSPECIFIED?limit:MeasureSpec.getSize(h))),MeasureSpec.AT_MOST));
                    }
                };
                stopScroll.setVerticalScrollBarEnabled(false);
                stopScroll.setNestedScrollingEnabled(true);
                LinearLayout list=column();
                int listColor=MaterialPalette.of(dark).surface;
                for (int i=0;i<transportStops.size();i++) {
                    LabTransit.Stop stop=transportStops.get(i);
                    LinearLayout row=row();
                    row.setPadding(dp(10),0,dp(10),0);
                    boolean first=i==0,last=i==transportStops.size()-1;
                    GradientDrawable background=shape(listColor,4);
                    int top=dp(first?16:4), bottom=dp(last?16:4);
                    background.setCornerRadii(new float[]{top,top,top,top,bottom,bottom,bottom,bottom});
                    row.setBackground(background);
                    FrameLayout marker=new FrameLayout(getContext());
                    View stroke=new View(getContext());
                    stroke.setBackgroundColor(android.graphics.Color.argb(165,Color.red(color),Color.green(color),Color.blue(color)));
                    FrameLayout.LayoutParams line=new FrameLayout.LayoutParams(dp(2),MATCH,Gravity.CENTER_HORIZONTAL);
                    line.topMargin=first?dp(26):0;
                    line.bottomMargin=last?dp(26):0;
                    if(!first||!last) marker.addView(stroke,line);
                    View circle=new View(getContext());
                    GradientDrawable dot=shape(first||last?color:listColor,8);
                    dot.setStroke(dp(2),color);
                    circle.setBackground(dot);
                    marker.addView(circle,new FrameLayout.LayoutParams(dp(12),dp(12),Gravity.CENTER));
                    row.addView(marker,new LinearLayout.LayoutParams(dp(24),MATCH));
                    Button stopButton=button(stop.displayName());
                    stopButton.setTypeface(Typeface.DEFAULT);
                    stopButton.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                    stopButton.setSingleLine(false); stopButton.setMaxLines(3);
                    stopButton.setMinimumHeight(dp(52));stopButton.setMinHeight(dp(52));
                    stopButton.setPadding(dp(8),dp(8),0,dp(8));
                    stopButton.setTextSize(16);
                    stopButton.setTextColor(ink);
                    stopButton.setBackgroundColor(Color.TRANSPARENT);
                    stopButton.setContentDescription(stop.name());
                    stopButton.setSelected(stop.equals(focusedStop));
                    if(stop.equals(focusedStop))background.setColor(dark?0xff334a70:0xffd7e3ff);
                    stopButton.setOnClickListener(v -> {
                        focusedStop=stop;
                        for(View item:stopRows){
                            Button label=(Button)((LinearLayout)item).getChildAt(1);
                            label.setSelected(label==stopButton);
                            if(item.getBackground() instanceof GradientDrawable fill)
                                fill.setColor(label==stopButton?(dark?0xff334a70:0xffd7e3ff):listColor);
                        }
                        if (stopAction != null) stopAction.accept(stop);
                    });
                    row.addView(stopButton,new LinearLayout.LayoutParams(0,WRAP,1f));
                    stopRows.add(row);
                    list.addView(row,new LinearLayout.LayoutParams(MATCH,WRAP));
                    if(!last) {
                        LinearLayout.LayoutParams spacing=new LinearLayout.LayoutParams(MATCH,dp(2));
                        View gap=new View(getContext());list.addView(gap,spacing);
                    }
                }
                stopScroll.addView(list);
                LinearLayout.LayoutParams listParams=new LinearLayout.LayoutParams(MATCH,WRAP);
                listParams.topMargin=dp(7);
                panelBody.addView(stopScroll,listParams);
                ScrollView current=stopScroll;
                int offset=directionScroll.getOrDefault(directionIndex,0);
                current.post(()->{if(stopScroll==current) current.scrollTo(0,offset);});
                if(changedDirection&&android.animation.ValueAnimator.areAnimatorsEnabled()){
                    current.setAlpha(.45f);
                    current.setTranslationX(dp(directionIndex==0?-12:12));
                    current.animate().alpha(1).translationX(0).setDuration(180)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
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
        panel.cancelRail();
        ScrollView journeyScroll=(ScrollView)panelBody.getParent();
        boolean sameRoute=presentedJourney!=null&&presentedJourney.page()>=0&&
            presentedJourney.page()<presentedJourney.routes().size()&&journeyIndex>=0&&journeyIndex<journeyPages.size()&&
            presentedJourney.routes().get(presentedJourney.page()).equals(journeyPages.get(journeyIndex));
        int previousScroll=sameRoute?journeyScroll.getScrollY():0;
        presentedJourney=next;
        modeButtons.clear();
        actionButtons.clear();
        timelineView=null;
        presentedTimeline=Collections.emptyList();
        cardDescription=null;
        headerActions.removeAllViews();
        panelBody.removeAllViews();
        rail=null;

        MaterialPalette colors=MaterialPalette.of(dark);
        Choice all=choice(choices,"Все варианты");
        panelTitle.setText("Маршрут");
        panelTitle.setTextSize(20);
        panelTitle.setVisibility(all==null?VISIBLE:GONE);
        headerActions.setLayoutParams(all==null?new LinearLayout.LayoutParams(WRAP,WRAP):
            new LinearLayout.LayoutParams(0,WRAP,1f));
        if (all!=null) {
            LinearLayout allButton=row();allButton.setGravity(Gravity.CENTER_VERTICAL);
            int fill=colors.soft,text=colors.accent;
            allButton.setBackground(new RippleDrawable(ColorStateList.valueOf(dark?0x26ffffff:0x19000000),shape(fill,24),null));
            allButton.setPadding(dp(8),0,dp(8),0);allButton.setClickable(true);allButton.setFocusable(true);
            boolean wide=getResources().getConfiguration().screenWidthDp>=390&&getResources().getConfiguration().fontScale<=1.25f;
            if(wide){
                TextView listIcon=label(14,true);widgets.icon(listIcon,"LIST",text,dp(20));
                LinearLayout.LayoutParams iconBounds=new LinearLayout.LayoutParams(dp(20),dp(20));iconBounds.rightMargin=dp(6);
                allButton.addView(listIcon,iconBounds);
            }
            TextView label=label(13,true);
            boolean compactTitle=getResources().getConfiguration().screenWidthDp<350||
                getResources().getConfiguration().fontScale>1.25f;
            label.setText(compactTitle?"Варианты":"Все варианты");label.setTextColor(text);
            label.setSingleLine();label.setEllipsize(TextUtils.TruncateAt.END);
            allButton.addView(label,new LinearLayout.LayoutParams(0,WRAP,1));
            TextView count=label(12,true);count.setText(Integer.toString(journeyPages.size()));
            count.setTextColor(highlightText);count.setBackground(shape(highlight,16));count.setGravity(Gravity.CENTER);
            count.setPadding(dp(6),dp(3),dp(6),dp(3));
            // Slint and TextView have different digit advances. Reserve enough ink space
            // even for two- and three-digit lists.
            count.setSingleLine();
            count.setMinWidth(dp(16)+Math.round(count.getPaint().measureText(count.getText().toString())*1.18f));
            LinearLayout.LayoutParams countBounds=new LinearLayout.LayoutParams(WRAP,WRAP);countBounds.leftMargin=dp(4);
            allButton.addView(count,countBounds);
            allButton.setContentDescription("Все варианты · "+journeyPages.size());
            allButton.setOnClickListener(v->runAction("Все варианты"));
            headerActions.addView(allButton,new LinearLayout.LayoutParams(0,dp(48),1f));
        }
        Choice saved=choice(choices,"Сохранить");
        if (saved!=null) {
            Button bookmark=tool(saved.active()?"Изменить закладку маршрута":"Сохранить маршрут",
                LabIcon.Kind.BOOKMARK,()->runAction("Сохранить"));
            widgets.icon(bookmark,saved.active()?"BOOKMARK":"BOOKMARK_ADD",saved.active()?highlight:secondary,dp(24));
            bookmark.setPadding(dp(10),0,dp(10),0);
            headerActions.addView(bookmark,new LinearLayout.LayoutParams(dp(48),dp(48)));
        }
        if (choice(choices,"Обзор")!=null) headerActions.addView(tool("Обзор маршрута",LabIcon.Kind.FIT,()->runAction("Обзор")),
            new LinearLayout.LayoutParams(dp(48),dp(48)));

        LinearLayout endpoints=row();
        endpoints.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout inputs=column();
        int fieldHeight=dp(Math.round(Math.max(48,40*getResources().getConfiguration().fontScale)));
        inputs.addView(endpoint(true),new LinearLayout.LayoutParams(MATCH,fieldHeight));
        LinearLayout.LayoutParams second=new LinearLayout.LayoutParams(MATCH,fieldHeight);
        second.topMargin=dp(2);
        inputs.addView(endpoint(false),second);
        endpoints.addView(inputs,new LinearLayout.LayoutParams(0,WRAP,1));
        Button swap=tool("Поменять точки",LabIcon.Kind.SWAP,
            ()->{if(fields!=null&&fields.swap()!=null)fields.swap().run();});
        boolean canSwap=fields.swap()!=null;
        swap.setEnabled(canSwap);
        icon(swap,LabIcon.Kind.SWAP,canSwap?highlight:dark?0xff737d8e:0xff9ca3b0,20);
        styleButton(swap,colors.high,canSwap?colors.primary:colors.muted);
        LinearLayout.LayoutParams swapParams=new LinearLayout.LayoutParams(dp(48),dp(48));swapParams.leftMargin=dp(8);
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
        boolean hasSort=choice(choices,"Порядок")!=null;
        float fontScale=getResources().getConfiguration().fontScale;
        boolean separateFilters=filters!=null&&(getResources().getConfiguration().screenWidthDp<350||fontScale>1.2f);
        int stackedHeight=dp(Math.round(Math.max(53,35+17*fontScale)));
        int modeIndex=0;
        for(Choice mode:ordered) {
            final String modeKey=mode.text();
            LabIcon.Kind symbol=switch(modeKey){
                case "Пешком"->LabIcon.Kind.WALK;case "Вело"->LabIcon.Kind.BIKE;default->LabIcon.Kind.BUS;
            };
            Runnable chooseMode=()->{Choice current=choice(modeChoices,modeKey);if(current!=null)current.action().run();};
            if(filters!=null) {
                View cell=stackedControl(modeKey,symbol,mode.active(),modeIndex==0,modeIndex==ordered.size()-1,chooseMode);
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,stackedHeight,modeKey.equals("Транспорт")?1.3f:1f);
                if(modeIndex++>0)lp.leftMargin=dp(2);
                modeRow.addView(cell,lp);
                continue;
            }
            String label=mode.text().equals("Вело") && filters==null && getResources().getConfiguration().screenWidthDp>=340
                ? "Велосипед" : mode.text();
            Button button=button(label);
            button.setMinHeight(dp(48));button.setMinimumHeight(dp(48));
            button.setTextSize(12);
            button.setPadding(dp(4),0,dp(4),0);
            button.setCompoundDrawablePadding(dp(5));
            icon(button,symbol,mode.active()?highlightText:secondary,21);
            button.setSelected(mode.active());
            segmentedMode(button,mode.active(),modeIndex,ordered.size());
            button.setOnClickListener(v->chooseMode.run());
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(Math.round(Math.max(48,38*fontScale))),1f);
            if(modeIndex++>0)lp.leftMargin=dp(2);
            modeRow.addView(button,lp);
        }
        LinearLayout filterRow=separateFilters?row():modeRow;
        if(filters!=null) {
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,stackedHeight,1.13f);
            p.leftMargin=separateFilters?0:dp(6);
            filterRow.addView(stackedControl("Фильтры",LabIcon.Kind.FILTERS,filters.active(),true,!hasSort,
                ()->runAction("Фильтры")),p);
            if(hasSort) {
                LinearLayout.LayoutParams sortParams=new LinearLayout.LayoutParams(0,stackedHeight,1.13f);
                sortParams.leftMargin=dp(2);
                filterRow.addView(stackedControl("Порядок",LabIcon.Kind.SORT,false,false,true,
                    ()->runAction("Порядок")),sortParams);
            }
        }
        LinearLayout.LayoutParams modeParams=new LinearLayout.LayoutParams(MATCH,WRAP);
        if(journeyPages.isEmpty())modeParams.topMargin=dp(8);
        panelBody.addView(modeRow,modeParams);
        if(separateFilters){
            LinearLayout.LayoutParams filterParams=new LinearLayout.LayoutParams(MATCH,WRAP);
            filterParams.topMargin=dp(4);
            panelBody.addView(filterRow,filterParams);
        }

        if(journeyPages.isEmpty()||journeyIndex<0||journeyIndex>=journeyPages.size()||journeyPages.get(journeyIndex).legs().isEmpty()){
            journeyDetails=null;
        }else{
            LabRouter.Route selectedRoute=journeyPages.get(journeyIndex);
            if(journeyDetails==null||!journeyDetails.isFor(selectedRoute,dark))
                journeyDetails=new LabJourneyPanel(getContext(),selectedRoute,dark,point->journeyStopAction.accept(point),journeyDetails);
            LinearLayout.LayoutParams extra=new LinearLayout.LayoutParams(MATCH,WRAP);extra.topMargin=dp(8);
            journeyDetails.onExpand(onJourneyExpanded);
            panelBody.addView(journeyDetails,extra);
        }
        TextView status=label(12,false);
        status.setTextColor(secondary);
        status.setPadding(dp(3),dp(8),dp(3),dp(2));
        String info=description;
        if(info.startsWith("Нажмите на карте точку отправления")||info.startsWith("Выберите на карте точку назначения")
            ||info.startsWith("Выберите начало на карте")) info="";
        if(!journeyPages.isEmpty()){
            int last=description.lastIndexOf('\n');
            if(last>=0)info=description.substring(last+1);
            LabRouter.Route route=journeyPages.get(journeyIndex);
            if(info.contains("По расписанию")){
                boolean surface=route.legs().stream().anyMatch(leg->leg.transit()&&
                    !"metro".equals(leg.mode())&&!"subway".equals(leg.mode()));
                boolean completeWait=route.legs().stream().filter(LabJourneyDetails.Leg::transit)
                    .allMatch(leg->Double.isFinite(leg.waitSeconds())&&leg.waitSeconds()>=0)
                    &&route.timeline().stream().noneMatch(part->part.mode().equals("other"));
                info=(completeWait?"По расписанию, МСК.":"Расписание, МСК. Нет полных данных об ожидании.")
                    +" Возможны задержки."+(surface?" Часть машин не передаёт координаты.":"");
            }
            for(LabJourneyDetails.Leg leg:route.legs()){
                if(leg.startGap()>=10)info+=" · До начала пути "+LabJourneyDetails.distance(leg.startGap());
                if(leg.endGap()>=10)info+=" · От конца пути до цели "+LabJourneyDetails.distance(leg.endGap());
                if(leg.drawbridge()&&!info.contains("разводной мост"))info+=" · На пути разводной мост. Уточните время разводки.";
            }
        }
        status.setText(info);
        if(fields.refresh()!=null && !journeyPages.isEmpty()){
            LinearLayout statusRow=row();statusRow.setGravity(Gravity.CENTER_VERTICAL);
            statusRow.addView(status,new LinearLayout.LayoutParams(0,WRAP,1));
            statusRow.addView(tool("Обновить маршрут",LabIcon.Kind.REFRESH,
                ()->{if(fields!=null&&fields.refresh()!=null)fields.refresh().run();}),dp(48),dp(48));
            panelBody.addView(statusRow,MATCH,WRAP);
        } else if(!info.isEmpty())panelBody.addView(status);
        if(choice(choices,"Повторить")!=null) {
            Button retry=button("Повторить");
            styleButton(retry,card,secondary);
            retry.setOnClickListener(v->runAction("Повторить"));
            panelBody.addView(retry,new LinearLayout.LayoutParams(MATCH,dp(48)));
        }
        if(sameRoute)journeyScroll.post(()->{if(presentedJourney==next)journeyScroll.scrollTo(0,previousScroll);});
        else journeyScroll.scrollTo(0,0);
        updatePanel();
        updateAppearance();
    }

    private View stackedControl(String name,LabIcon.Kind kind,boolean active,boolean first,boolean last,Runnable action) {
        MaterialPalette colors=MaterialPalette.of(dark);
        int foreground=active?colors.onPrimary:colors.muted;
        LinearLayout cell=column();
        cell.setGravity(Gravity.CENTER);
        GradientDrawable fill=shape(active?colors.primary:colors.high,26);
        if(!active){
            int left=dp(first?26:8),right=dp(last?26:8);
            fill.setCornerRadii(new float[]{left,left,right,right,right,right,left,left});
        }
        cell.setBackground(new RippleDrawable(ColorStateList.valueOf(dark?0x26ffffff:0x19000000),fill,null));
        TextView graphic=widgets.text(getContext());
        graphic.setGravity(Gravity.CENTER);graphic.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        icon(graphic,kind,foreground,21);
        cell.addView(graphic,new LinearLayout.LayoutParams(dp(21),dp(21)));
        TextView caption=label(11,true);
        caption.setText(name);caption.setTextColor(foreground);caption.setGravity(Gravity.CENTER);
        caption.setSingleLine();caption.setEllipsize(TextUtils.TruncateAt.END);
        caption.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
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
        MaterialPalette colors=MaterialPalette.of(dark);
        GradientDrawable surface=shape(colors.surface,16);
        int radius=dp(16), join=dp(2);
        surface.setCornerRadii(origin?new float[]{radius,radius,radius,radius,join,join,join,join}:
            new float[]{join,join,join,join,radius,radius,radius,radius});
        row.setBackground(surface);
        row.setPadding(dp(6),0,dp(2),0);
        TextView letter=label(12,true);
        letter.setGravity(Gravity.CENTER);
        letter.setText(origin?"А":"Б");
        letter.setTextColor(origin?colors.muted:colors.onPrimary);
        letter.setBackground(shape(origin?colors.high:colors.primary,20));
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
            ()->{if(fields!=null&&fields.myPlace()!=null)fields.myPlace().run();}),new LinearLayout.LayoutParams(dp(48),dp(48)));
        row.addView(tool(origin?"Выбрать начало на карте":"Выбрать конец на карте",LabIcon.Kind.PIN,
            ()->{if(fields!=null)(origin?fields.pickFrom():fields.pickTo()).run();}),new LinearLayout.LayoutParams(dp(48),dp(48)));
        return row;
    }

    private void segmentedMode(Button button,boolean active,int position,int total) {
        int background=active?highlight:MaterialPalette.of(dark).high;
        GradientDrawable fill=shape(background,active?28:8);
        if(!active) {
            int inner=dp(8),outer=dp(28);
            int left=position==0?outer:inner,right=position==total-1?outer:inner;
            fill.setCornerRadii(new float[]{left,left,right,right,right,right,left,left});
        }
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(dark?0x26ffffff:0x19000000),fill,null));
        button.setTextColor(active?highlightText:secondary);
    }

    private View journeyCard(int position,boolean active) {
        LabRouter.Route route=journeyPages.get(position);
        Runnable start=active&&choice(actionChoices,"В путь")!=null?()->runAction("В путь"):null;
        return widgets.tripCard(getContext(), route, position, journeyPages.size(), active,
            dark, start, ()->androidJourneyCard(route,active));
    }
    private LinearLayout androidJourneyCard(LabRouter.Route route,boolean active) {
        LinearLayout content=column();
        content.setPadding(dp(16),dp(8),dp(16),dp(9));
        MaterialPalette colors=MaterialPalette.of(dark);
        int fill=active?colors.selected:colors.surface;
        content.setBackground(shape(fill,16));
        LinearLayout top=row();
        String[] title=route.title().split(" · ",2);
        LinearLayout copy=column();
        TextView minutes=label(21,true);
        minutes.setText((route.description().contains("Офлайн")||route.description().contains("По сохранённой схеме")?"≈ ":"")+title[0]);minutes.setTextColor(ink);
        copy.addView(minutes);
        if(title.length>1) {
            TextView detail=label(12,false);String arrival=LabJourneyDetails.arrival(route);
            detail.setText(title[1]+(arrival.isEmpty()?"":" · К "+arrival));detail.setTextColor(secondary);copy.addView(detail);
        }
        top.addView(copy,new LinearLayout.LayoutParams(0,WRAP,1));
        if(active && choice(actionChoices,"В путь")!=null) {
            content.setOnClickListener(v->runAction("В путь"));
            content.setContentDescription("Начать навигацию · "+route.title());
            Button start=button("В путь");
            start.setMinHeight(0);start.setMinimumHeight(0);
            start.setPadding(dp(10),0,dp(12),0);
            icon(start,LabIcon.Kind.START,highlightText,16);
            styleButton(start,highlight,highlightText);
            start.setOnClickListener(v -> runAction("В путь"));
            top.addView(start,new LinearLayout.LayoutParams(WRAP,dp(48)));
        }
        content.addView(top);
        if(!route.timeline().isEmpty()){
            LinearLayout.LayoutParams timelineParams=new LinearLayout.LayoutParams(MATCH,dp(LabTimeline.simple(route.timeline())?6:28));
            timelineParams.topMargin=dp(6);
            content.addView(widgets.timeline(getContext(),route.timeline(),dark),timelineParams);
        }
        String summary=LabJourneyDetails.cardSummary(route);
        if(!summary.isEmpty()){
            TextView meta=label(13,false);meta.setText(summary);meta.setTextColor(secondary);
            LinearLayout.LayoutParams summaryParams=new LinearLayout.LayoutParams(MATCH,WRAP);
            summaryParams.topMargin=dp(6);
            content.addView(meta,summaryParams);
        }
        List<LabJourneyDetails.Leg> rides=route.legs().stream().filter(LabJourneyDetails.Leg::transit)
            .collect(java.util.stream.Collectors.toList());
        if(!rides.isEmpty()){
            LinearLayout badges=row();
            for(int i=0;i<Math.min(3,rides.size());i++){
                LabJourneyDetails.Leg ride=rides.get(i);
                TextView badge=label(12,true);badge.setText(ride.number());badge.setTextColor(ink);
                badge.setSingleLine(true);badge.setGravity(Gravity.CENTER);badge.setPadding(dp(4),0,dp(4),0);
                badge.setBackground(shape(colors.container,8));
                widgets.icon(badge,LabTimeline.mark(ride.mode()),LabTimeline.color(ride.color()),dp(16));
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(24),1);lp.rightMargin=dp(3);badges.addView(badge,lp);
            }
            if(rides.size()>3){
                TextView more=label(12,true);more.setText("+"+(rides.size()-3));more.setTextColor(secondary);
                badges.addView(more,new LinearLayout.LayoutParams(WRAP,WRAP));
            }
            LinearLayout.LayoutParams bounds=new LinearLayout.LayoutParams(MATCH,dp(29));bounds.topMargin=dp(4);
            content.addView(badges,bounds);
        }
        return content;
    }

    /** Three adjacent cards are sufficient to render the full-width swipe. */
    private final class RouteRail extends FrameLayout {
        private float travel;
        RouteRail(Context c){
            super(c);setClipChildren(true);setClipToPadding(true);
            setFocusable(true);setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            setContentDescription("Вариант "+(journeyIndex+1)+" из "+journeyPages.size());
        }
        @Override public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info){
            super.onInitializeAccessibilityNodeInfo(info);
            info.setScrollable(journeyPages.size()>1&&pager!=null);
            if(pager!=null&&journeyIndex<journeyPages.size()-1)
                info.addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            if(pager!=null&&journeyIndex>0)
                info.addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
        }
        @Override public boolean performAccessibilityAction(int action,android.os.Bundle args){
            if(pager!=null&&action==android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD&&journeyIndex<journeyPages.size()-1){
                pager.accept(1);return true;
            }
            if(pager!=null&&action==android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD&&journeyIndex>0){
                pager.accept(-1);return true;
            }
            return super.performAccessibilityAction(action,args);
        }
        @Override public boolean onKeyDown(int key,android.view.KeyEvent event){
            if(key==android.view.KeyEvent.KEYCODE_DPAD_LEFT
                    && performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,null))return true;
            if(key==android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                    && performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,null))return true;
            return super.onKeyDown(key,event);
        }
        void slot(int offset,View child) {
            child.setTag(offset);
            if(offset!=0)child.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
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
                v.layout(x,0,x+width,Math.min(b-t,v.getMeasuredHeight()));
                v.setTranslationX(travel);
            }
        }
        void shift(float x){travel=x;for(int i=0;i<getChildCount();i++)getChildAt(i).setTranslationX(x);}
    }

    private final class CardPanel extends LinearLayout {
        private static final int NONE=0,HORIZONTAL=1,VERTICAL=2;
        private final int slop;
        private int direction, pointer=-1;
        private long startTime;
        private float x,y,initialOffset,initialRail;
        private boolean heading,onRail,railInterrupted;
        private android.animation.ValueAnimator settle, resize;
        CardPanel(Context context){super(context);slop=ViewConfiguration.get(context).getScaledTouchSlop();}

        private boolean contains(View v, MotionEvent event) {
            if(v==null||v.getVisibility()!=VISIBLE)return false;
            int[] location=new int[2];
            v.getLocationOnScreen(location);
            return event.getRawX()>=location[0]&&event.getRawX()<location[0]+v.getWidth()
                &&event.getRawY()>=location[1]&&event.getRawY()<location[1]+v.getHeight();
        }

        private void start(MotionEvent e) {
            onRail=contains(rail,e)&&pager!=null&&!collapsed;
            railInterrupted=onRail&&settle!=null&&settle.isRunning();
            heading=!contains(headerActions,e)&&!contains(dismiss,e)
                &&(contains(panelGrip,e)||contains(panelTitle,e)||contains(panelBadge,e)||contains(panelChevron,e))
                &&!collapsed&&mayCollapse;
            if(settle!=null) {
                if(!onRail && settle.isRunning()){
                    // A tap outside the rail leaves its ongoing snap in charge.
                } else settle.cancel();
            }
            initialRail=rail==null?0:rail.travel;
            pointer=e.getPointerId(0);
            direction=NONE;
            startTime=e.getEventTime();
            x=e.getRawX();y=e.getRawY();
            initialOffset=getTranslationY();
            if(heading) {
                resizeGeneration++;
                animate().cancel();
                if(resize!=null)resize.cancel();
                setClipBounds(null);
            }
        }
        private boolean detect(MotionEvent e) {
            if(pointer<0 || e.getPointerCount()!=1 || e.findPointerIndex(pointer)<0)return false;
            float dx=e.getRawX()-x,dy=e.getRawY()-y;
            if(onRail&&Math.abs(dx)>slop && Math.abs(dx)>Math.abs(dy)) {
                direction=HORIZONTAL;
            } else if(heading&&dy>=Math.max(dp(6),slop*.75f)&&dy>=Math.abs(dx)){
                direction=VERTICAL;
                holdCamera.run();
            }
            return direction!=NONE;
        }

        private void settleRail(int delta) {
            RouteRail current=rail;
            if(current==null)return;
            int requested=journeyIndex+delta;
            boolean advance=delta!=0 && requested>=0 && requested<journeyPages.size();
            float target=advance?-delta*(current.getWidth()+dp(8)):0;
            if(settle!=null)settle.cancel();
            if(!android.animation.ValueAnimator.areAnimatorsEnabled()){
                current.shift(0);
                if(advance&&pager!=null)pager.accept(delta);
                return;
            }
            settle=android.animation.ValueAnimator.ofFloat(current.travel,target);
            settle.setDuration(delta==0?180:200);
            settle.setInterpolator(SPATIAL);
            settle.addUpdateListener(v->{if(rail==current)current.shift((Float)v.getAnimatedValue());});
            settle.addListener(new android.animation.AnimatorListenerAdapter(){
                private boolean cancelled;
                @Override public void onAnimationCancel(android.animation.Animator a){cancelled=true;}
                @Override public void onAnimationEnd(android.animation.Animator a){
                    if(rail!=current||cancelled)return;
                    if(advance&&pager!=null&&!collapsed&&isShown()) pager.accept(delta);
                    else current.shift(0);
                }
            });
            settle.start();
        }
        private void cancelRail(){
            if(settle!=null)settle.cancel();
            settle=null;
            if(rail!=null)rail.shift(0);
            railInterrupted=false;
            if(direction==HORIZONTAL){direction=NONE;pointer=-1;}
        }
        private void cancelMotion(){
            resizeGeneration++;
            animate().cancel();
            if(resize!=null)resize.cancel();
            resize=null;
            cancelRail();
            setTranslationY(0);
            setAlpha(1);
            setClipBounds(null);
            pointer=-1;direction=NONE;
        }
        private void resizeFrom(float shift) {
            if(resize!=null)resize.cancel();
            setTranslationY(shift);
            resize=android.animation.ValueAnimator.ofFloat(shift,0);
            resize.setDuration(200);
            resize.setInterpolator(RESIZE);
            resize.addUpdateListener(a->{
                float offset=(Float)a.getAnimatedValue();
                setTranslationY(offset);
                int clip=Math.max(0,getHeight()-Math.round(Math.max(0,offset)));
                setClipBounds(offset>0?new android.graphics.Rect(0,0,getWidth(),clip):null);
            });
            resize.addListener(new android.animation.AnimatorListenerAdapter(){
                @Override public void onAnimationEnd(android.animation.Animator a){setClipBounds(null);}
            });
            resize.start();
        }
        private void rebound() {
            animate().cancel();
            animate().translationY(0).setDuration(180).setInterpolator(SPATIAL).start();
        }
        private void move(float dx,float dy){
            if(direction==HORIZONTAL&&rail!=null) {
                float limit=rail.getWidth()+dp(8);
                float travel=Math.max(-limit,Math.min(limit,initialRail+dx));
                if((travel>0&&journeyIndex<=0)||(travel<0&&journeyIndex>=journeyPages.size()-1))travel*=.18f;
                rail.shift(travel);
            }else if(direction==VERTICAL){
                setTranslationY(Math.min(getHeight(),Math.max(0,initialOffset+dy)));
            }
        }
        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            switch(e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN->{
                    start(e);
                    // A tap on a moving card interrupts the snap. The adjacent
                    // card may be under the finger, so do not dispatch that tap
                    // to the old active card's "В путь" action.
                    if(railInterrupted)return true;
                }
                case MotionEvent.ACTION_MOVE->{if(direction!=NONE||detect(e))return true;}
                case MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL->{
                    cancelRail();
                    if(heading&&getTranslationY()!=0)rebound();
                    pointer=-1;direction=NONE;
                }
                case MotionEvent.ACTION_UP->{
                    // Coalesced motions may arrive only in the release sample.
                    if(detect(e)){
                        // ViewGroup cancels the child when an UP is intercepted
                        // and may skip dispatching that same event to itself.
                        releaseGesture(e);
                        return true;
                    }
                    if(onRail&&rail!=null&&rail.travel!=0)settleRail(0);
                    if(heading&&getTranslationY()!=0)rebound();
                    pointer=-1;direction=NONE;
                }
            }
            return super.onInterceptTouchEvent(e);
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            switch(e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> { if(pointer<0)start(e);return true; }
                case MotionEvent.ACTION_MOVE -> {
                    if(direction==NONE&&!detect(e))return true;
                    move(e.getRawX()-x,e.getRawY()-y);return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL -> {
                    cancelRail();pointer=-1;direction=NONE;
                    rebound();return true;
                }
                case MotionEvent.ACTION_UP -> { releaseGesture(e); return true; }
            }
            return true;
        }
        private void releaseGesture(MotionEvent e){
            if(pointer<0){direction=NONE;return;}
            if(direction==NONE)detect(e);
            float dx=e.getRawX()-x,dy=e.getRawY()-y;
            int gesture=direction;
            boolean interrupted=railInterrupted;
            railInterrupted=false;
            pointer=-1;
            long elapsed=Math.max(1,e.getEventTime()-startTime);
            move(dx,dy);
            direction=NONE;
            if(gesture==HORIZONTAL&&rail!=null) {
                settleRail(LabCardMotion.page(rail.travel/density(),rail.getWidth()/density(),elapsed));
            } else if(gesture==VERTICAL) {
                if(LabCardMotion.dismiss(dy/density(),getHeight()/density(),elapsed)){
                    if(!collapsePanel())actions.dismissPanel();
                } else rebound();
            } else {
                if(onRail&&rail!=null&&rail.travel!=0){
                    int nearest=interrupted&&Math.abs(rail.travel)>rail.getWidth()/2f
                        ?(rail.travel>0?-1:1):0;
                    settleRail(nearest);
                }
                if(heading&&getTranslationY()!=0)rebound();
            }
        }
        @Override protected void onDetachedFromWindow(){
            cancelMotion();
            super.onDetachedFromWindow();
        }
    }

    private float density(){return getResources().getDisplayMetrics().density;}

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

    private int guidanceHeight;
    void guidanceHeight(int height) {
        if(guidanceHeight!=height) {
            guidanceHeight=height;
            updatePanel();
        }
    }

    private void updatePanel() {
        boolean guiding=guidanceHeight>0;
        boolean picking=cancelPick!=null||externalPicking;
        boolean show = !guiding && hasPanel && !running && !showingResults && !picking && !transportPanel&&placeHeight==0&&!outdoorEditing;
        if (show && panel.getVisibility() != VISIBLE) {
            panel.cancelMotion();
            panel.setTranslationY(dp(8));
            panel.setAlpha(0f);
            panel.animate().translationY(0).alpha(1f).setDuration(trip?200:180)
                .setInterpolator(SPATIAL).start();
        }else if(!show&&panel.getVisibility()==VISIBLE) panel.cancelMotion();
        panel.setVisibility(show ? VISIBLE : GONE);
        ((View)panelBody.getParent()).setVisibility(collapsed?GONE:VISIBLE);
        if(panelGrip!=null)panelGrip.setVisibility(collapsed?GONE:VISIBLE);
        if(extras!=null){
            boolean compact=show&&collapsed;
            boolean abovePlace=placeHeight>0&&!picking&&!running;
            boolean home = !guiding && (!show||compact) && !running && !showingResults && !picking && !transportPanel&&!abovePlace&&!outdoorEditing;
            boolean aboveTransport=transportPanel&&transportHeight>0&&!picking&&!running&&!abovePlace;
            boolean aboveLine=show&&lineCard&&!collapsed;
            extras.setVisibility((guiding||home||aboveTransport||abovePlace||aboveLine||picking)&&!outdoorEditing?VISIBLE:GONE);
            mapActions.setVisibility(guiding||picking&&!externalPicking?GONE:VISIBLE);
            badge.setVisibility(guiding||externalPicking||outdoorEditing?GONE:VISIBLE);
            placeSearch.setVisibility(abovePlace&&!outdoorEditing?VISIBLE:GONE);
            if (platform != null) platform.topToolReserved(
                abovePlace || guiding || picking || outdoorEditing || running || showingResults);
            boolean showQuick=home&&!compact&&quick.getChildCount()>0;
            ((View) quick.getParent()).setVisibility(showQuick?VISIBLE:GONE);
            skateAdd.setVisibility(skateAvailable&&home&&!compact&&!placeSelected?VISIBLE:GONE);
            layoutMapActions();
            LinearLayout.LayoutParams extra=(LinearLayout.LayoutParams)extras.getLayoutParams();
            int gap=dp(picking?72:abovePlace||aboveTransport?10:aboveLine?12:showQuick?6:14);
            FrameLayout.LayoutParams scaleLayout=(FrameLayout.LayoutParams)scale.getLayoutParams();
            int scaleGap=abovePlace?dp(4):0;
            if(scaleLayout.bottomMargin!=scaleGap){scaleLayout.bottomMargin=scaleGap;scale.setLayoutParams(scaleLayout);}
            if(extra.bottomMargin!=gap){extra.bottomMargin=gap;extras.setLayoutParams(extra);}
            boolean wide=show&&trip&&!collapsed;
            FrameLayout.LayoutParams params=(FrameLayout.LayoutParams)bottom.getLayoutParams();
            int margin=wide?0:dp(12);
            int safe= Math.max(0,dp(12)-getPaddingBottom());
            int bottomMargin=guiding?guidanceHeight:abovePlace?placeHeight+safe:aboveTransport?transportHeight+safe:wide?0:safe;
            if(params.leftMargin!=margin || params.bottomMargin!=bottomMargin) {
                params.setMargins(margin,0,margin,bottomMargin);
                bottom.setLayoutParams(params);
            }
            LinearLayout.LayoutParams panelParams=(LinearLayout.LayoutParams)panel.getLayoutParams();
            int panelBottom=wide?0:dp(8);
            int compactWidth=dp(152);
            String shownLine=lineTitle;
            if(compact&&trip&&!journeyPages.isEmpty()){
                android.text.TextPaint caption=new android.text.TextPaint(panelTitle.getPaint());
                caption.setTextSize(dp(14)*getResources().getConfiguration().fontScale);
                compactWidth=dp(92)+Math.round(caption.measureText(journeyPages.get(journeyIndex).title()));
            } else if(compact&&lineCard) {
                android.text.TextPaint caption=new android.text.TextPaint(panelTitle.getPaint());
                caption.setTextSize(dp(16)*getResources().getConfiguration().fontScale);
                // The mode is already pictured on the chip. Keep the route
                // number when a full name would be reduced to “Трам…”.
                int room=getWidth()-dp(84+170);
                if(caption.measureText(lineTitle)>room)shownLine=LabTransit.numberCaption(lineTitle);
                compactWidth=dp(170)+(int)Math.ceil(caption.measureText(shownLine));
            }
            int panelWidth=compact?Math.min(compactWidth,Math.max(dp(152),getWidth()-dp(84))):MATCH;
            int side=show&&lineCard&&!compact?-dp(12):0;
            if(panelParams.bottomMargin!=panelBottom||panelParams.width!=panelWidth||panelParams.leftMargin!=side){
                panelParams.bottomMargin=panelBottom;
                panelParams.width=panelWidth;panelParams.leftMargin=panelParams.rightMargin=side;
                panelParams.gravity=Gravity.START;
                panel.setLayoutParams(panelParams);
            }
            if (lineCard && !compact) header.setPadding(0,dp(12),0,dp(12));
            else header.setPadding(0,0,0,0);
            if(compact&&lineCard)panel.setPadding(dp(12),dp(4),dp(6),dp(4));
            else if(compact)panel.setPadding(dp(8),0,0,0);
            else if(wide||lineCard)panel.setPadding(dp(16),0,dp(16),dp(10));
            else panel.setPadding(dp(14),dp(4),dp(14),dp(12));

            // The collapsed route is the classic resumable route chip, with
            // actions restricted to opening it or clearing the route.
            if(trip&&presentedJourney!=null){
                headerActions.setVisibility(compact?GONE:VISIBLE);
                panelTitle.setVisibility(compact||choice(actionChoices,"Все варианты")==null?VISIBLE:GONE);
                panelTitle.setTextSize(compact?14:20);
                panelTitle.setMaxLines(compact?1:2);
                String caption=compact&&!journeyPages.isEmpty()?journeyPages.get(journeyIndex).title():"Маршрут";
                if(!TextUtils.equals(panelTitle.getText(),caption))panelTitle.setText(caption);
            }else {
                headerActions.setVisibility(VISIBLE);
                if(lineCard&&!TextUtils.equals(shownLine,panelTitle.getText()))panelTitle.setText(shownLine);
                panelTitle.setTextSize(lineCard&&!collapsed?22:16);
                panelTitle.setMaxLines(compact?1:2);
            }
            panelTitle.setContentDescription(compact?"Развернуть маршрут · "+(lineCard?lineTitle:panelTitle.getText()):null);
            panelTitle.setClickable(compact||lineCard);
            boolean showDock=!guiding&&!wide&&!picking&&!transportPanel&&!abovePlace&&!outdoorEditing;
            toolbar.setVisibility(showDock&&dock==null?VISIBLE:GONE);
            if(dock!=null)dock.view().setVisibility(showDock?VISIBLE:GONE);
        }
    }

    void closePanel() {
        finishInput();
        trip = hasPanel = collapsed = false;
        lineCard(null);
        panel.cancelMotion();
        if (panelBody.getChildCount()!=0 || presentedCard != null || presentedJourney != null) {
            panelBody.removeAllViews();
            presentedCard = null;
            presentedJourney=null;
            journeyDetails=null;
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
        MaterialPalette colors = MaterialPalette.of(dark);
        int surface = colors.surface, text = colors.ink, muted = colors.muted;
        int neutral = colors.container, selected = colors.soft, accent = colors.primary;
        int accentInk = colors.onPrimary, selectedInk = colors.accent;
        if(panelGrip instanceof FrameLayout grip)grip.getChildAt(0).setBackground(shape(muted,2));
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
            GradientDrawable sheet=shape(colors.container,28);
            int radius=dp(28);
            sheet.setCornerRadii(new float[]{radius,radius,radius,radius,0,0,0,0});
            panel.setBackground(sheet);
        } else if(lineCard&&!collapsed){
            GradientDrawable sheet=shape(colors.container,28);
            int top=dp(28),lower=dp(16);
            sheet.setCornerRadii(new float[]{top,top,top,top,lower,lower,lower,lower});
            panel.setBackground(sheet);
        } else panel.setBackground(shape(lineCard?colors.container:surface,collapsed?28:24));
        boolean showBadge=lineCard||collapsed&&trip;
        panelBadge.setVisibility(showBadge?VISIBLE:GONE);
        panelChevron.setVisibility(lineCard?VISIBLE:GONE);
        if(lineCard){
            panelChevron.setContentDescription(collapsed?"Развернуть список остановок":"Свернуть список остановок");
            try {widgets.icon(panelChevron,collapsed?"EXPAND":"DOWN",muted,dp(24));}
            catch(IllegalArgumentException ignored){icon(panelChevron,LabIcon.Kind.EXPAND,muted,22);}
        }
        if(showBadge){
            String symbol="ROUTE";
            int routeColor=accent;
            if(!lineCard && trip && !journeyPages.isEmpty()){
                List<LabTimeline.Segment> legs=journeyPages.get(journeyIndex).timeline();
                for(LabTimeline.Segment leg:legs){
                    String mark=LabTimeline.mark(leg.mode());
                    if(mark.equals("CLOCK")||mark.isEmpty())continue;
                    if(mark.equals("WALK")||mark.equals("BIKE")){
                        if(symbol.equals("ROUTE"))symbol=mark;
                    } else {symbol=mark;break;}
                }
            }
            if(lineCard) {
                String title=lineCard?lineTitle:panelTitle.getText().toString();
                if(title.startsWith("Трамвай")){symbol="TRAM_ROUTE";routeColor=0xffeb5a2b;}
                else if(title.startsWith("Троллейбус")){symbol="TROLLEY_ROUTE";routeColor=0xffc48900;}
                else {symbol="BUS";routeColor=0xff1a73f0;}
            }
            int badgeInk = lineCard ? androidx.core.graphics.ColorUtils.blendARGB(routeColor,
                dark ? Color.WHITE : text, dark ? .25f : .22f) : routeColor;
            widgets.icon(panelBadge,symbol,badgeInk,dp(lineCard?24:22));
            LinearLayout.LayoutParams size=(LinearLayout.LayoutParams)panelBadge.getLayoutParams();
            int width=dp(collapsed?(lineCard?40:28):48);
            int margin=dp(lineCard?(collapsed?8:12):4);
            if(size.width!=width||size.rightMargin!=margin){size.width=size.height=width;size.rightMargin=margin;panelBadge.setLayoutParams(size);}
            panelBadge.setPadding(dp(lineCard?(collapsed?8:12):3),0,0,0);
            panelBadge.setBackground(lineCard?shape(androidx.core.graphics.ColorUtils.blendARGB(surface,routeColor,.15f),24):null);
        }
        panelTitle.setTextColor(text);
        dismiss.setContentDescription(trip&&!collapsed&&!journeyPages.isEmpty()?"Свернуть маршрут":"Закрыть карточку");
        styleButton(dismiss,lineCard?colors.high:platform!=null&&trip&&!collapsed?neutral:Color.TRANSPARENT, muted);
        ViewGroup.LayoutParams closeSize=dismiss.getLayoutParams();
        int closeWidth=dp(48);
        if(closeSize.width!=closeWidth){closeSize.width=closeSize.height=closeWidth;dismiss.setLayoutParams(closeSize);}
        if(platform!=null)icon(dismiss,LabIcon.Kind.CLOSE,muted,24);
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
            mapButtonBackground(badge,surface,24);
            backendLabel.setText(running ? "Отменить замер" : "Слои");
            count.setVisibility(running ? GONE : VISIBLE);
            count.setBackground(shape(selected, 10));
            count.setTextColor(selectedInk);
            icon(backendLabel, LabIcon.Kind.LAYERS, active, 22);
            toolbar.setBackground(shape(colors.container,32));
            styleMapControls();
            scale.setBackground(shape(dark ? 0xe01e2127 : 0xe0ffffff, 9));
            scale.color(text);
            for (View v : new View[]{search,placeSearch,recenter,skateAdd,compass}) {
                v.setEnabled(ready && !running);
            }
            benchmarkButton.setVisibility(GONE);
            search.setVisibility(VISIBLE);
            liveButton.setVisibility(VISIBLE);
            tripButton.setVisibility(VISIBLE);
            if (dock!=null) {
                dock.view().setBackground(shape(colors.container,32));
                dock.update(dark,watching,placeName,ready && !running);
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

    private void centerSearchIcon(int width) {
        search.setPadding(Math.max(0,(width-dp(24))/2),0,0,0);
    }

    // Preserve both labels first, then free space by tightening icon gaps.
    // At extreme font sizes the magnifier remains a full-size search button.
    private void fitAndroidDock(){
        int window=getWidth()>0?getWidth()-getPaddingLeft()-getPaddingRight():
            getResources().getDisplayMetrics().widthPixels;
        int available=window-dp(24+16+48+8);
        int searchText=(int)Math.ceil(search.getPaint().measureText("Поиск"));
        int routeText=(int)Math.ceil(tripButton.getPaint().measureText("Маршрут"));
        boolean tight=searchText+routeText+dp(48+59+4)>available;
        boolean searchLabel=searchText+routeText+dp(36+42+4)<=available;
        boolean routeLabel=routeText+dp(42+48+4)<=available;
        String searchCaption=searchLabel?"Поиск":"";
        String routeCaption=routeLabel?"Маршрут":"";
        if(!TextUtils.equals(searchCaption,search.getText()))search.setText(searchCaption);
        if(!TextUtils.equals(routeCaption,tripButton.getText()))tripButton.setText(routeCaption);
        search.setCompoundDrawablePadding(dp(tight?5:11));
        tripButton.setCompoundDrawablePadding(dp(tight?6:11));
        int side=routeLabel?dp(tight?8:14):dp(14);
        tripButton.setPadding(side,0,side,0);
        if(!searchLabel)centerSearchIcon(search.getWidth());
        else search.setPadding(dp(tight?5:10),0,dp(tight?2:3),0);
    }

    private void styleMapControls() {
        if(locate==null)return;
        MaterialPalette colors=MaterialPalette.of(dark);
        int surface=colors.surface, text=colors.ink, strong=colors.accent;
        int accent=colors.primary, onAccent=colors.onPrimary, soft=colors.soft;
        boolean narrow=overview&&getResources().getConfiguration().screenWidthDp<800
            && getResources().getConfiguration().screenHeightDp<=700
            && (!compass.north||canRecenter);
        boolean extended=overview&&!narrow;
        LinearLayout.LayoutParams p=(LinearLayout.LayoutParams)locate.getLayoutParams();
        int width=extended?WRAP:dp(48);
        if(p.width!=width){p.width=width;locate.setLayoutParams(p);}
        locate.setText(extended?(locationBusy?"Ищу…":"Моё место"):"");
        locate.setCompoundDrawablePadding(extended?dp(8):0);
        locate.setPadding(dp(12),0,dp(extended?16:12),0);
        locate.setEnabled(ready&&!running&&!locationBusy);
        locate.setContentDescription(locationBusy?"Определяю местоположение":"Моё местоположение");
        int locationInk=locationBusy?strong:overview?onAccent:strong;
        mapButtonBackground(locate,locationBusy?soft:overview?accent:surface,25);
        locate.setTextColor(locationInk);
        icon(locate,LabIcon.Kind.LOCATION,locationBusy?Color.TRANSPARENT:locationInk,24);
        if(locationBusy) {
            locate.setForeground(new android.graphics.drawable.Drawable() {
                @Override public void draw(android.graphics.Canvas canvas) {
                    float centerX=extended?dp(24):getBounds().exactCenterX();
                    float centerY=getBounds().exactCenterY();
                    float size=dp(24)*locationPulseScale;
                    int alpha=Math.round(255*(.5f+.5f*(locationPulseScale-.77f)/.23f));
                    ClassicMapIcons.draw(canvas,"LOCATION",locationInk,centerX-size/2,centerY-size/2,size,alpha,null);
                }
                @Override public void setAlpha(int alpha) {}
                @Override public void setColorFilter(android.graphics.ColorFilter filter) {}
                @Override public int getOpacity(){return android.graphics.PixelFormat.TRANSLUCENT;}
            });
        }else locate.setForeground(null);
        mapButtonBackground(recenter,surface,24);
        recenter.setPadding(dp(12),0,dp(12),0);
        mapIcon(recenter,"PIN",LabIcon.Kind.PIN,text,24);
        mapButtonBackground(compass,surface,24);
        compass.invalidate();
        mapButtonBackground(placeSearch,surface,24);
        placeSearch.setPadding(dp(12),0,dp(12),0);
        icon(placeSearch,LabIcon.Kind.SEARCH,text,24);
        mapButtonBackground(skateAdd,surface,16);
        skateAdd.setPadding(dp(11),0,dp(11),0);
        mapIcon(skateAdd,"SKATE",LabIcon.Kind.BIKE,strong,26);
        mapButtonBackground(search,Color.TRANSPARENT,19);
        search.setTextColor(text);
        icon(search,LabIcon.Kind.SEARCH,strong,24);
        mapButtonBackground(tripButton,accent,24);
        tripButton.setTextColor(onAccent);
        icon(tripButton,LabIcon.Kind.ROUTE,onAccent,20);
        if(dock==null)fitAndroidDock();
        mapButtonBackground(liveButton,colors.selected,24);
        icon(liveButton,LabIcon.Kind.BUS,colors.onSelected,24);
        updateWatchDot();
    }

    private void updateWatchDot() {
        if(!watching){liveButton.setForeground(null);return;}
        liveButton.setForeground(new android.graphics.drawable.Drawable() {
            final android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            @Override public void draw(android.graphics.Canvas canvas){
                float x=getBounds().right-dp(3)-dp(9)/2f,y=getBounds().top+dp(3)+dp(9)/2f;
                paint.setColor(dark?0xff1e2127:Color.WHITE);
                canvas.drawCircle(x,y,dp(9)/2f,paint);
                paint.setColor(dark?0xff9abbf5:0xff305fbc);
                canvas.drawCircle(x,y,dp(5)/2f,paint);
            }
            @Override public void setAlpha(int value) { paint.setAlpha(value); }
            @Override public void setColorFilter(android.graphics.ColorFilter filter) { paint.setColorFilter(filter); }
            @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
        });
    }

    @Override protected void onDetachedFromWindow() {
        if(locationPulse!=null){locationPulse.cancel();locationPulse=null;}
        super.onDetachedFromWindow();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
