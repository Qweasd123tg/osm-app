package app.sloi.map;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;
import org.json.JSONArray;
import static app.sloi.map.NativePlacesStore.object;
import org.maplibre.android.maps.MapLibreMap;

import java.util.ArrayList;
import java.util.List;

import static app.sloi.map.NativeMetroLayerData.Line;
import static app.sloi.map.NativeMetroLayerData.Station;

/** The transport tabs live over the map and leave map gestures outside their frame available. */
final class NativeTransportPanel {
    private final NativeMapActivity activity;
    private final MapLibreMap map;
    private final NativePlaces places;
    private final NativeMetroLayer metro;
    private final NativePresets presets;
    private final LabMobility mobility;
    private final Runnable layersChanged;
    private final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private LinearLayout panel;
    private SlintScene scene;
    private final List<Runnable> commands = new ArrayList<>();
    private LinearLayout content;
    private LinearLayout tabs,header;
    private ScrollView scroll;
    private LinearLayout sticky;
    private boolean metroTab;
    private String selectedStation="";
    private List<Line> metroLines;
    private boolean metroLoading;
    private Runnable watches,filterAction;

    NativeTransportPanel(NativeMapActivity activity, MapLibreMap map, NativePlaces places,
                         NativeMetroLayer metro, NativePresets presets, LabMobility mobility, Runnable layersChanged) {
        this.activity=activity;
        this.map=map;
        this.places=places;
        this.metro=metro;
        this.presets=presets;
        this.mobility=mobility;
        this.layersChanged=layersChanged;
    }

    void setFilterAction(Runnable action) { filterAction=action; }
    void setWatches(Runnable action) { watches = action; }

    boolean visible() { return panel!=null; }
    void inspectingWind(boolean inspecting) {
        if (panel != null) panel.setVisibility(inspecting ? View.INVISIBLE : View.VISIBLE);
    }
    void layersChanged() {
        if(!visible())return;
        if(!metro.enabled() || metro.panelSelected().isEmpty())selectedStation="";
        panel.setBackground(round(surface(),28));
        render();
    }
    boolean back() {
        if (!visible()) return false;
        close();
        return true;
    }

    void open() {
        if(!visible()) metroTab=false;
        open(true);
    }

    private void reopen() {
        if (!visible()) open();
    }

    private void open(boolean useSlint) {
        if (visible()) { close(); return; }
        if (activity.isFinishing() || !(activity.findViewById(android.R.id.content) instanceof FrameLayout root)) return;
        panel=column();
        panel.setPadding(panelPadding(),dp(8),panelPadding(),dp(12));
        panel.setBackground(round(surface(),28));
        panel.setElevation(dp(6));
        panel.setClickable(true);
        panel.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if(useSlint)scene=SlintScene.create(activity,SlintScene.TRANSPORT,this::activate,()->{
            if(panel==null||scene==null)return;
            close(false,false);
            open(false);
        });
        if(scene!=null){
            panel.setPadding(0,0,0,0);
            panel.addView(scene,MATCH,MATCH);
            View.OnTouchListener grip=SlintMotion.drag(panel,this::close);
            scene.setOnTouchListener(new View.OnTouchListener(){
                boolean captured;
                public boolean onTouch(View v,MotionEvent event){
                    if(event.getActionMasked()==MotionEvent.ACTION_DOWN)captured=event.getY()<dp(22);
                    return captured && grip.onTouch(v,event);
                }
            });
        }else androidBody();
        attach(root);
    }

    private void androidBody(){
        FrameLayout handle=new FrameLayout(activity);
        View grip=new View(activity);
        grip.setBackground(round(muted(),2));
        grip.setAlpha(.4f);
        handle.addView(grip,new FrameLayout.LayoutParams(dp(32),dp(4),Gravity.CENTER));
        panel.addView(handle,MATCH,dp(14));
        handle.setOnTouchListener(SlintMotion.drag(panel,this::close));

        header=new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        tabs=new LinearLayout(activity);
        panel.addView(header,MATCH,WRAP);

        sticky=column();
        panel.addView(sticky,MATCH,WRAP);
        scroll=new ScrollView(activity);
        scroll.setFillViewport(false);
        content=column();
        scroll.addView(content,MATCH,WRAP);
        panel.addView(scroll,new LinearLayout.LayoutParams(MATCH,0,1));
    }

    private int panelWidth(){
        return Math.min(dp(520),activity.getResources().getDisplayMetrics().widthPixels-dp(20));
    }

    private int panelPadding(){
        return dp(panelWidth()<dp(340)?10:14);
    }

    private int bodyWidth(){
        return panelWidth()-2*panelPadding();
    }

    private int naturalTextWidth(String title,int size){
        // Use the same Android type metrics as the actual accessible buttons.
        TextView probe=label(title,size,ink());
        probe.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        return (int)Math.ceil(probe.getPaint().measureText(title));
    }

    private boolean separateHide(boolean live){
        if(!live)return false;
        int tabsWidth=2*(Math.max(naturalTextWidth("Наборы",14),naturalTextWidth("Метро",14))+dp(16));
        int hideWidth=Math.max(dp(70),naturalTextWidth("Скрыть",14)+dp(16));
        return tabsWidth+hideWidth+dp(56)>bodyWidth();
    }

    private void renderHeader(){
        header.removeAllViews();
        tabs.removeAllViews();
        MaterialPalette colors=palette();
        boolean live=metroTab?metro.enabled():mobility.liveEnabled();
        boolean compact=separateHide(live);
        int hideWidth=Math.max(dp(70),naturalTextWidth("Скрыть",14)+dp(16));
        int tabWidth=(bodyWidth()-dp(48)-(live&&!compact?hideWidth+dp(4):0))/2;
        // Reserve padding on both sides, the full 20dp glyph and the
        // Android compound-drawable gap, equally for both tabs.
        boolean iconsFit=tabWidth>=Math.max(naturalTextWidth("Наборы",14),naturalTextWidth("Метро",14))+dp(52);
        for(int i=0;i<2;i++){
            final boolean metro=i==1;
            boolean selected=metro==metroTab;
            String title=metro?"Метро":"Наборы";
            String mark=iconsFit?(metro?"METROTAB":"CITYBUS"):null;
            FrameLayout slot=new FrameLayout(activity);
            Button tab=button(title,mark,Color.TRANSPARENT,selected?colors.primary:colors.muted,()->selectTab(metro));
            tab.setSelected(selected);
            tab.setTextSize(14);
            tab.setLetterSpacing(0);
            tab.setSingleLine();
            tab.setPadding(dp(5),0,dp(5),0);
            slot.addView(tab,MATCH,MATCH);
            if(selected){
                View indicator=new View(activity);
                indicator.setBackground(round(colors.primary,3));
                indicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                slot.addView(indicator,new FrameLayout.LayoutParams(
                    Math.max(1,Math.min(dp(74),tabWidth-dp(12))),dp(3),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL));
            }
            tabs.addView(slot,new LinearLayout.LayoutParams(0,dp(48),1));
        }
        header.addView(tabs,new LinearLayout.LayoutParams(0,dp(48),1));

        if(live&&!compact){
            Button hide=button("Скрыть",null,Color.TRANSPARENT,colors.primary,()->activate(4));
            hide.setTextSize(14);
            LinearLayout.LayoutParams bounds=new LinearLayout.LayoutParams(hideWidth,dp(48));
            bounds.leftMargin=dp(4);
            header.addView(hide,bounds);
        }
        Button close=button("","CLOSE",Color.TRANSPARENT,colors.muted,this::close);
        SlintRender.icon(close,"CLOSE",colors.muted,dp(24));
        close.setContentDescription("Закрыть транспорт");
        header.addView(close,new LinearLayout.LayoutParams(dp(48),dp(48)));
    }

    private void addCompactHide(){
        if(!separateHide(metroTab?metro.enabled():mobility.liveEnabled()))return;
        Button hide=button("Скрыть",null,Color.TRANSPARENT,palette().primary,()->activate(4));
        LinearLayout.LayoutParams bounds=new LinearLayout.LayoutParams(WRAP,WRAP);
        bounds.gravity=Gravity.END;
        content.addView(hide,bounds);
    }

    private void attach(FrameLayout root){
        int cardWidth=panelWidth();
        FrameLayout.LayoutParams bounds=new FrameLayout.LayoutParams(cardWidth,dp(218),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        int nav=dp(24);
        if(root.getRootWindowInsets()!=null)nav=Math.max(nav,root.getRootWindowInsets().getSystemWindowInsetBottom());
        bounds.setMargins(dp(10),0,dp(10),nav);
        activity.controls().transportPanel(true);
        root.addView(panel,bounds);
        if(android.animation.ValueAnimator.areAnimatorsEnabled()){
            panel.setAlpha(.25f);
            panel.setTranslationY(dp(24));
            panel.animate().translationY(0).alpha(1).setDuration(240).setInterpolator(SlintMotion.ENTER).start();
        }
        render();
    }

    void close() { close(!activity.isFinishing()&&!activity.isDestroyed()); }
    private void close(boolean animated) {close(animated,true);}
    private void close(boolean animated,boolean resetMetro) {
        LinearLayout existing=panel;
        if(existing==null)return;
        if(metroTab&&resetMetro){
            metro.panelResetSelection();
            selectedStation="";
            layersChanged.run();
        }
        panel=content=tabs=sticky=header=null;
        scroll=null;
        if(scene!=null)scene.setEnabled(false);
        scene=null;
        commands.clear();
        if(existing.getParent() instanceof ViewGroup parent){
            existing.animate().cancel();
            if(animated && android.animation.ValueAnimator.areAnimatorsEnabled()){
                existing.setOnTouchListener((v,e)->true);
                existing.animate().translationY(existing.getHeight()+dp(32)).alpha(0)
                    .setDuration(165).setInterpolator(SlintMotion.EXIT)
                    .withEndAction(()->parent.removeView(existing)).start();
            } else parent.removeView(existing);
        }
        activity.controls().transportPanel(false);
    }

    private void selectTab(boolean next) {
        if(metroTab==next)return;
        if(metroTab){
            metro.panelResetSelection();
            selectedStation="";
        }
        metroTab=next;
        render();
        if(scroll!=null)scroll.scrollTo(0,0);
    }

    private void render() {
        if(!visible())return;
        if(scene!=null){
            layout();
            renderScene();
            return;
        }
        renderHeader();
        content.removeAllViews();
        sticky.removeAllViews();
        sticky.setVisibility(metroTab?View.VISIBLE:View.GONE);
        addCompactHide();
        if(metroTab)renderMetro();
        else renderRoutes();
        layout();
    }

    // Same geometry as transport.slint: 82dp header, 86dp for line
    // selection and title, 52dp per station and 12dp bottom inset.
    static int stationHeightDp(int count) {
        return 180+Math.min(234,52*Math.min(5,Math.max(1,count)));
    }

    // Measure the requested line for both camera fitting and layout. During
    // selection metro.panelSelected() still points to the previous line.
    private int panelHeight(String selectedLine,boolean live) {
        int desired;
        if(metroTab) {
            if(metroLines==null||metroLines.isEmpty())desired=164;
            else if(selectedLine.isEmpty())desired=148+52*metroLines.size();
            else {
                desired=414;
                for(Line line:metroLines)if(line.id().equals(selectedLine)){
                    desired=stationHeightDp(line.stations().size());
                    break;
                }
            }
        }else{
            int count=presets.panelState().presets().size();
            boolean recent=!places.recentTransport().isEmpty();
            desired=214+(recent?56:0)+(mobility.liveEnabled()?48:0)+Math.min(240,count*84);
        }
        if(scene==null){
            float scale=Math.max(1f,activity.getResources().getConfiguration().fontScale);
            // Preserve room for wrapped actions in the Android fallback. Its
            // content remains scrollable, including the compact header action.
            desired+=Math.round((scale-1f)*(metroTab?80:110));
            if(separateHide(live))desired+=48;
        }
        int available=activity.getResources().getDisplayMetrics().heightPixels;
        int cap=Math.max(Math.round(available*.55f),Math.min(dp(232),available-dp(96)));
        return Math.max(1,Math.min(dp(desired),cap));
    }

    private void layout(){
        ViewGroup.LayoutParams layout=panel.getLayoutParams();
        int next=panelHeight(metro.panelSelected(),metroTab?metro.enabled():mobility.liveEnabled());
        if(layout.height!=next){
            int before=panel.getHeight();
            layout.height=next;
            panel.setLayoutParams(layout);
            if(before>0 && android.animation.ValueAnimator.areAnimatorsEnabled()){
                float shift=panel.getTranslationY()+next-before;
                panel.animate().cancel();
                panel.setTranslationY(shift);
                panel.animate().translationY(0).alpha(1).setDuration(240).setInterpolator(MaterialMotion.EFFECTS).start();
            }
        }
        activity.controls().transportPanel(next);
        layersChanged.run();
    }

    private int command(Runnable action) {
        commands.add(action);
        return 100+commands.size()-1;
    }
    private void activate(int id){
        if(!visible())return;
        if(id>=100){
            if(id-100<commands.size())commands.get(id-100).run();
            return;
        }
        switch(id){
            case 1,2 -> { if(metroTab!=(id==2))selectTab(id==2); }
            case 3 -> close();
            case 4 -> {if(metroTab){metro.panelHide();selectedStation="";}else mobility.toggleLive(false);render();}
            case 5 -> {close();places.transportSearch(this::reopen);}
            case 6 -> {presets.panelChoose(null);render();}
            case 7 -> {close();if(presets.panelState().presets().isEmpty())presets.newPreset(this::reopen);else presets.menu(this::reopen);}
            case 8 -> {if(filterAction!=null)filterAction.run();}
            case 9 -> {close();if(watches!=null)watches.run();}
            case 10 -> {metroLines=null;render();}
        }
    }
    private void renderScene(){
        commands.clear();
        JSONArray lines=new JSONArray(),items=new JSONArray(),recent=new JSONArray();
        String route="";
        if(!metroTab){
            for(JSONObject row:places.recentTransport()){
                String mark=switch(row.optString("transportType")){
                    case "tram"->"TRAM";case "trolley"->"TROLLEY";default->"CITYBUS";
                };
                int tint=switch(mark){case "TRAM"->0xffeb5a2b;case "TROLLEY"->0xffc48900;default->0xff1a73f0;};
                recent.put(object("label",row.optString("number"),"mark",mark,"tint",visibleTint(tint,neutral()),
                    "command",command(()->{close();places.openRecentTransport(row,this::reopen);})));
            }
            NativePresets.State state=presets.panelState();
            for(NativePresets.Preset preset:state.presets()){
                JSONArray chips=new JSONArray();
                boolean selected=presets.panelSelected(preset);
                int chipFill=selected?surface():neutral();
                for(NativePresets.Route routeEntry:preset.routes())
                    chips.put(object("label",routeEntry.number(),"mark",routeMark(routeEntry.type()),
                        "tint",visibleTint(Color.parseColor(routeEntry.color()),chipFill)));
                items.put(object("label",preset.name(),"chips",chips,"selected",selected,
                    "command",command(()->{presets.panelChoose(preset.id());render();})));
            }
        }else if(metroLines!=null&&!metroLines.isEmpty()){
            String selected=metro.panelSelected();
            lines.put(object("selected",selected.isEmpty(),"command",command(()->choose("",true))));
            for(Line line:metroLines){
                boolean current=line.id().equals(selected);
                int tint=Color.parseColor(line.color());
                int cmd=command(()->choose(current?"":line.id(),!current));
                JSONObject entry=object("number",line.id(),"label",line.name(),"selected",current,
                        "tint",tint,"numberInk",numberInk(tint),"command",cmd);
                lines.put(entry);
                if(selected.isEmpty())items.put(entry);
                if(current){
                    route=line.name();
                    for(Station station:line.stations()){
                        boolean focused=station.id().equals(selectedStation);
                        items.put(object("label",station.name()+(station.closed()?" (закрыта)":""),
                            "tint",visibleTint(tint,focused?accentSoft():surface()),"selected",focused,
                            "command",command(()->selectStation(station))));
                    }
                }
            }
        }
        float availableWidth=panel.getLayoutParams().width/activity.getResources().getDisplayMetrics().density;
        scene.update(object("width",availableWidth,"metro",metroTab,"live",metroTab?metro.enabled():mobility.liveEnabled(),
            "all",allSelected(),"watching",watches!=null,
            "route",route,"lines",lines,"recent",recent,"items",items,"loading",metroLines==null).toString(),dark());
        if(metroTab&&metroLines==null&&!metroLoading){
            metroLoading=true;
            metro.panelLines(data->{
                metroLoading=false;
                metroLines=new ArrayList<>(data);
                if(visible()&&metroTab)render();
            });
        }
    }

    private void renderRoutes() {
        MaterialPalette colors=palette();
        Button search=button("Номер маршрута или остановка","SEARCH",colors.container,colors.muted,()->{
            close();places.transportSearch(this::reopen);
        });
        search.setTextSize(16);
        SlintRender.icon(search,"SEARCH",colors.muted,dp(24));
        search.setPadding(dp(16),dp(9),dp(16),dp(9));
        search.setMinHeight(dp(56));search.setMinimumHeight(dp(56));
        search.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams queryParams=new LinearLayout.LayoutParams(MATCH,WRAP);
        queryParams.topMargin=dp(6);
        content.addView(search,queryParams);

        LinearLayout actions=new LinearLayout(activity);
        boolean showIcon=bodyWidth()>=dp(350)*activity.getResources().getConfiguration().fontScale;
        boolean allActive=allSelected();
        Button all=button("Все маршруты",showIcon?"ROUTE":null,
            allActive?colors.primary:colors.container,allActive?colors.onPrimary:colors.ink,()->{
                presets.panelChoose(null);render();
            });
        all.setSelected(allActive);
        NativePresets.State state=presets.panelState();
        boolean empty=state.presets().isEmpty();
        Button create=button(empty?"Создать набор":"Изменить наборы",
            showIcon?(empty?"PLUS":"EDIT"):null,colors.selected,colors.onSelected,()->{
                close();
                if(empty)presets.newPreset(this::reopen);else presets.menu(this::reopen);
            });
        actions.addView(all,new LinearLayout.LayoutParams(0,MATCH,1));
        LinearLayout.LayoutParams createParams=new LinearLayout.LayoutParams(0,MATCH,1);
        createParams.leftMargin=dp(8);
        actions.addView(create,createParams);
        addGapRow(actions);
        for(NativePresets.Preset preset:state.presets()){
            boolean selected=presets.panelSelected(preset);
            LinearLayout saved=actionRow(selected?colors.selected:Color.TRANSPARENT,
                selected?colors.onSelected:colors.ink);
            saved.setOrientation(LinearLayout.VERTICAL);
            saved.setPadding(dp(12),dp(12),dp(12),dp(12));
            LinearLayout title=new LinearLayout(activity);
            title.setGravity(Gravity.CENTER_VERTICAL);
            TextView name=label(preset.name(),14,selected?colors.onSelected:colors.ink);
            name.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            title.addView(name,new LinearLayout.LayoutParams(0,WRAP,1));
            if(selected){
                TextView check=label("",14,colors.onSelected);
                SlintRender.icon(check,"CHECK",colors.onSelected,dp(20));
                LinearLayout.LayoutParams gap=new LinearLayout.LayoutParams(dp(20),dp(20));
                gap.leftMargin=dp(8);
                title.addView(check,gap);
            }
            saved.addView(title,MATCH,WRAP);
            LinearLayout.LayoutParams routesBounds=new LinearLayout.LayoutParams(MATCH,WRAP);
            routesBounds.topMargin=dp(6);
            saved.addView(presets.preview(preset,selected),routesBounds);
            saved.setOnClickListener(v->{presets.panelChoose(preset.id());render();});
            saved.setSelected(selected);
            saved.setContentDescription(preset.name()+". "+preset.preview());
            hideAccessibleChildren(saved);
            addGapRow(saved);
        }

        List<JSONObject> recent=places.recentTransport();
        if(!recent.isEmpty()){
            HorizontalScrollView rail=new HorizontalScrollView(activity);
            rail.setHorizontalScrollBarEnabled(false);
            LinearLayout row=new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView recentLabel=label("Недавние",12,muted());
            row.addView(recentLabel,WRAP,dp(48));
            for(JSONObject entry:recent){
                String symbol=routeMark(entry.optString("transportType"));
                String number=entry.optString("number");
                Button chip=button(number,symbol,colors.container,colors.ink,()->{
                    close();
                    places.openRecentTransport(entry,this::reopen);
                });
                int tint=switch(symbol){case "TRAM"->0xffeb5a2b;case "TROLLEY"->0xffc48900;default->0xff1a73f0;};
                SlintRender.icon(chip,symbol,visibleTint(tint,colors.container),dp(18));
                chip.setSingleLine(true);
                chip.setContentDescription(entry.optString("title",number));
                chip.setBackground(ripple(colors.container,14,colors.ink));
                LinearLayout.LayoutParams chipParams=new LinearLayout.LayoutParams(WRAP,WRAP);
                chipParams.leftMargin=dp(6);row.addView(chip,chipParams);
            }
            rail.addView(row);addGapRow(rail);
        }
        if(mobility.liveEnabled()){
            LinearLayout more=new LinearLayout(activity);
            Button filters=button("Виды транспорта",null,Color.TRANSPARENT,colors.accent,()->{
                if(filterAction!=null)filterAction.run();
            });
            more.addView(filters,new LinearLayout.LayoutParams(0,MATCH,1));
            if(watches!=null){
                Button watch=button("Слежение",null,Color.TRANSPARENT,colors.accent,()->{
                    close();watches.run();
                });
                more.addView(watch,new LinearLayout.LayoutParams(0,MATCH,1));
            }
            addGapRow(more);
        }
        content.addView(new View(activity),MATCH,dp(8));
    }

    private void renderMetro(){
        if(metroLines==null){
            content.addView(label("Загрузка станций…",14,muted()));
            if(!metroLoading){
                metroLoading=true;
                metro.panelLines(lines->{
                    metroLoading=false;
                    metroLines=new ArrayList<>(lines);
                    if(visible()&&metroTab)render();
                });
            }
            return;
        }
        if(metroLines.isEmpty()){
            addGapRow(button("Повторить загрузку метро",null,neutral(),ink(),()->{metroLines=null;render();}));
            return;
        }
        MaterialPalette colors=palette();
        String selected=metro.panelSelected();
        HorizontalScrollView rail=new HorizontalScrollView(activity);
        rail.setHorizontalScrollBarEnabled(false);
        LinearLayout choices=new LinearLayout(activity);
        int cellWidth=Math.max(dp(48),bodyWidth()/(1+metroLines.size()));
        Button all=button("Все",null,selected.isEmpty()?colors.selected:Color.TRANSPARENT,
            selected.isEmpty()?colors.onSelected:colors.ink,()->choose("",true));
        all.setSelected(selected.isEmpty());
        all.setPadding(dp(4),dp(4),dp(4),dp(4));
        choices.addView(all,new LinearLayout.LayoutParams(cellWidth,dp(48)));
        for(Line line:metroLines){
            int color=Color.parseColor(line.color());
            boolean current=line.id().equals(selected);
            FrameLayout cell=new FrameLayout(activity){
                @Override public CharSequence getAccessibilityClassName(){return Button.class.getName();}
            };
            cell.setBackground(ripple(current?colors.selected:Color.TRANSPARENT,24,
                current?colors.onSelected:colors.ink));
            TextView number=lineBadge(line,color,current);
            int badgeSize=badgeSize();
            cell.addView(number,new FrameLayout.LayoutParams(badgeSize,badgeSize,Gravity.CENTER));
            cell.setContentDescription("Линия "+line.id()+". "+line.name());
            cell.setSelected(current);
            cell.setOnClickListener(v->choose(current?"":line.id(),!current));
            cell.setFocusable(true);
            number.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            choices.addView(cell,new LinearLayout.LayoutParams(cellWidth,dp(48)));
        }
        rail.addView(choices);
        LinearLayout.LayoutParams choicesParams=new LinearLayout.LayoutParams(MATCH,dp(48));
        choicesParams.topMargin=dp(6);
        sticky.addView(rail,choicesParams);
        if(!selected.isEmpty()){
            int index=0;
            for(int i=0;i<metroLines.size();i++){
                if(metroLines.get(i).id().equals(selected)){index=i+1;break;}
            }
            int offset=Math.max(0,index*cellWidth-(bodyWidth()-cellWidth)/2);
            rail.post(()->rail.scrollTo(offset,0));
        }
        for(Line line:metroLines){
            if(selected.isEmpty()){
                int tint=Color.parseColor(line.color());
                LinearLayout row=actionRow(Color.TRANSPARENT,colors.ink);
                row.setPadding(dp(7),dp(6),dp(7),dp(6));
                row.addView(lineBadge(line,tint,false),badgeSize(),badgeSize());
                TextView title=label(line.name().replace("-","-\u200b"),15,colors.ink);
                title.setPadding(dp(12),0,dp(8),0);
                row.addView(title,new LinearLayout.LayoutParams(0,WRAP,1));
                TextView next=label("",14,colors.muted);
                SlintRender.icon(next,"CHEVRON",colors.muted,dp(20));
                next.setGravity(Gravity.CENTER);
                row.addView(next,dp(24),dp(24));
                row.setContentDescription("Линия "+line.id()+". "+line.name());
                row.setOnClickListener(v->choose(line.id(),true));
                hideAccessibleChildren(row);
                content.addView(row,MATCH,WRAP);
            }else if(line.id().equals(selected)){
                TextView lineTitle=label(line.name(),14,colors.ink);
                lineTitle.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
                lineTitle.setPadding(dp(4),dp(8),dp(4),dp(4));
                content.addView(lineTitle,MATCH,WRAP);
                int rawTint=Color.parseColor(line.color());
                for(int i=0;i<line.stations().size();i++){
                    Station station=line.stations().get(i);
                    boolean current=station.id().equals(selectedStation);
                    int fill=current?colors.selected:Color.TRANSPARENT;
                    int foreground=current?colors.onSelected:colors.ink;
                    LinearLayout row=actionRow(fill,foreground);
                    StationMark mark=new StationMark(
                        visibleTint(rawTint,current?colors.selected:colors.surface),
                        current?colors.selected:colors.surface,current,
                        i>0,i+1<line.stations().size());
                    row.addView(mark,dp(34),MATCH);
                    String name=station.name()+(station.closed()?" (закрыта)":"");
                    TextView title=label(name,15,foreground);
                    title.setPadding(dp(6),dp(10),dp(8),dp(10));
                    row.addView(title,new LinearLayout.LayoutParams(0,WRAP,1));
                    row.setSelected(current);
                    row.setContentDescription(name);
                    row.setOnClickListener(v->selectStation(station));
                    hideAccessibleChildren(row);
                    content.addView(row,MATCH,WRAP);
                }
            }
        }
    }

    private TextView lineBadge(Line line,int tint,boolean selected){
        TextView badge=label(line.id(),15,numberInk(tint));
        badge.setGravity(Gravity.CENTER);
        badge.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        badge.setIncludeFontPadding(false);
        badge.setBackground(round(tint,selected?24:8));
        return badge;
    }

    private int badgeSize(){
        float scale=activity.getResources().getConfiguration().fontScale;
        return dp(Math.max(32f,Math.min(44f,28f*Math.max(1f,scale))));
    }

    private final class StationMark extends View {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int tint,fill;
        private final boolean selected,above,below;
        StationMark(int tint,int fill,boolean selected,boolean above,boolean below){
            super(activity);
            this.tint=tint;this.fill=fill;this.selected=selected;this.above=above;this.below=below;
        }
        @Override protected void onDraw(Canvas canvas){
            float x=getWidth()/2f,y=getHeight()/2f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(tint);
            paint.setStrokeWidth(dp(2));
            if(above)canvas.drawLine(x,0,x,y,paint);
            if(below)canvas.drawLine(x,y,x,getHeight(),paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(selected?tint:fill);
            canvas.drawCircle(x,y,dp(4),paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(tint);
            canvas.drawCircle(x,y,dp(4),paint);
        }
    }

    private static String routeMark(String type){
        return switch(type){case "tram"->"TRAM";case "trolley"->"TROLLEY";default->"CITYBUS";};
    }

    private boolean allSelected(){
        boolean[] modes=mobility.types();
        return mobility.liveEnabled() && modes[0] && modes[1] && modes[2]
            && presets.panelState().activeId()==null && mobility.numbers().isEmpty();
    }

    private void selectStation(Station station){
        selectedStation=station.id();
        metro.enable(true);
        metro.panelFocusStation(station, panel.getHeight()+dp(54));
        render();
    }

    private void choose(String id,boolean fit) {
        selectedStation="";
        int height=panelHeight(id,true);
        int nav=((FrameLayout.LayoutParams)panel.getLayoutParams()).bottomMargin;
        // Leave space for the station caption and scale above the card.
        metro.panelChoose(id,height+nav+dp(78),fit);
        render();
        if(scroll!=null)scroll.scrollTo(0,0);
    }

    private void addGapRow(View view) {
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(MATCH,WRAP);
        layout.topMargin=dp(7);
        content.addView(view,layout);
    }

    private Button button(String title,String icon,int fill,int color,Runnable action){
        Button button=SlintRender.button(activity);
        button.setText(title);button.setTextSize(14);button.setTextColor(color);
        button.setAllCaps(false);button.setBackground(ripple(fill,24,color));
        button.setMinWidth(dp(48));button.setMinimumWidth(dp(48));
        button.setMinHeight(dp(48));button.setMinimumHeight(dp(48));
        button.setPadding(dp(8),dp(8),dp(8),dp(8));
        button.setGravity(Gravity.CENTER);button.setCompoundDrawablePadding(dp(6));
        button.setElevation(0);button.setStateListAnimator(null);
        if(icon!=null)SlintRender.icon(button,icon,color,dp(20));
        button.setOnClickListener(v->action.run());
        return button;
    }

    private LinearLayout actionRow(int fill,int color){
        LinearLayout row=new LinearLayout(activity){
            @Override public CharSequence getAccessibilityClassName(){return Button.class.getName();}
        };
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setFocusable(true);
        row.setMinimumHeight(dp(52));
        row.setBackground(ripple(fill,14,color));
        return row;
    }

    private void hideAccessibleChildren(ViewGroup row){
        for(int i=0;i<row.getChildCount();i++){
            row.getChildAt(i).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
    }

    private TextView label(String title,int size,int color){
        TextView text=SlintRender.text(activity);
        text.setText(title);text.setTextSize(size);text.setTextColor(color);text.setGravity(Gravity.CENTER_VERTICAL);
        return text;
    }
    private LinearLayout column(){LinearLayout layout=new LinearLayout(activity);layout.setOrientation(LinearLayout.VERTICAL);return layout;}
    private boolean dark(){return activity.night();}
    private MaterialPalette palette(){return MaterialPalette.of(dark());}
    private int surface(){return palette().surface;}
    private int neutral(){return palette().container;}
    private int accentSoft(){return palette().selected;}
    private int ink(){return palette().ink;}
    private int muted(){return palette().muted;}
    private int visibleTint(int color,int fill){return NativePresets.contrastTint(color,fill,ink());}
    static int numberInk(int tint){
        // Keep the actual line color on its badge and use the foreground
        // with greater luminance contrast (WCAG, at least 4.5:1).
        return Color.luminance(tint)>.179?Color.BLACK:Color.WHITE;
    }
    private int dp(float value){return Math.round(value*activity.getResources().getDisplayMetrics().density);}
    private GradientDrawable round(int color,int radius){GradientDrawable bg=new GradientDrawable();bg.setColor(color);bg.setCornerRadius(dp(radius));return bg;}
    private RippleDrawable ripple(int color,int radius,int ink){
        return new RippleDrawable(ColorStateList.valueOf((ink&0x00ffffff)|0x1a000000),
            round(color,radius),round(Color.WHITE,radius));
    }
}
