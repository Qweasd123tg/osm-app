package app.sloi.map;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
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
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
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
    private LinearLayout tabs;
    private LinearLayout sticky;
    private boolean metroTab;
    private List<Line> metroLines;
    private boolean metroLoading;
    private Runnable watches;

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

    void setWatches(Runnable action) { watches = action; }

    boolean visible() { return panel!=null; }
    boolean back() {
        if (!visible()) return false;
        close();
        return true;
    }

    void open() { open(true); }

    private void open(boolean useSlint) {
        if (visible()) { close(); return; }
        if (activity.isFinishing() || !(activity.findViewById(android.R.id.content) instanceof FrameLayout root)) return;
        panel=column();
        panel.setPadding(dp(14),dp(6),dp(14),dp(6));
        panel.setBackground(round(surface(),24));
        panel.setElevation(dp(6));
        panel.setClickable(true);
        if(useSlint)scene=SlintScene.create(activity,SlintScene.TRANSPORT,this::activate,()->{
            if(panel==null||scene==null)return;
            close(false);
            open(false);
        });
        if(scene!=null){
            panel.setPadding(0,0,0,0);
            panel.addView(scene,MATCH,MATCH);
            View.OnTouchListener grip=SlintMotion.drag(panel,this::close);
            scene.setOnTouchListener(new View.OnTouchListener(){
                boolean captured;
                public boolean onTouch(View v,MotionEvent event){
                    if(event.getActionMasked()==MotionEvent.ACTION_DOWN)captured=event.getY()<dp(21);
                    return captured && grip.onTouch(v,event);
                }
            });
        }else androidBody();
        attach(root);
    }

    private void androidBody(){
        FrameLayout handle=new FrameLayout(activity);
        View grip=new View(activity);
        grip.setBackground(round(dark()?0xff465262:0xffd8dee8,4));
        handle.addView(grip,new FrameLayout.LayoutParams(dp(36),dp(4),Gravity.CENTER));
        panel.addView(handle,MATCH,dp(14));
        handle.setOnTouchListener(SlintMotion.drag(panel,this::close));

        LinearLayout header=new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        tabs=new LinearLayout(activity);
        tabs.setPadding(dp(3),dp(3),dp(3),dp(3));
        tabs.setBackground(round(neutral(),17));
        header.addView(tabs,new LinearLayout.LayoutParams(0,dp(44),1));
        Button dismiss=button("","CLOSE",Color.TRANSPARENT,muted(),this::close);
        dismiss.setContentDescription("Закрыть транспорт");
        LinearLayout.LayoutParams closeParams=new LinearLayout.LayoutParams(dp(44),dp(44));
        closeParams.leftMargin=dp(6);
        header.addView(dismiss,closeParams);
        panel.addView(header,MATCH,dp(46));

        sticky=column();
        panel.addView(sticky,MATCH,WRAP);
        ScrollView scroll=new ScrollView(activity);
        scroll.setFillViewport(false);
        content=column();
        scroll.addView(content,MATCH,WRAP);
        panel.addView(scroll,new LinearLayout.LayoutParams(MATCH,0,1));
    }
    private void attach(FrameLayout root){
        int cardWidth=Math.min(dp(520),activity.getResources().getDisplayMetrics().widthPixels-dp(20));
        FrameLayout.LayoutParams bounds=new FrameLayout.LayoutParams(cardWidth,dp(218),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        int nav=dp(24);
        if(root.getRootWindowInsets()!=null)nav=Math.max(nav,root.getRootWindowInsets().getSystemWindowInsetBottom());
        bounds.setMargins(dp(10),0,dp(10),nav);
        activity.controls().transportPanel(true);
        root.addView(panel,bounds);
        panel.setAlpha(.25f);
        panel.setTranslationY(dp(18));
        panel.animate().translationY(0).alpha(1).setDuration(230).setInterpolator(SlintMotion.ENTER).start();
        render();
    }

    void close() { close(!activity.isFinishing()&&!activity.isDestroyed()); }
    private void close(boolean animated) {
        LinearLayout existing=panel;
        if(existing==null)return;
        panel=content=tabs=sticky=null;
        if(scene!=null)scene.setEnabled(false);
        scene=null;
        commands.clear();
        if(existing.getParent() instanceof ViewGroup parent){
            existing.animate().cancel();
            if(animated){
                existing.setOnTouchListener((v,e)->true);
                existing.animate().translationY(existing.getHeight()+dp(32)).alpha(0)
                    .setDuration(165).setInterpolator(SlintMotion.EXIT)
                    .withEndAction(()->parent.removeView(existing)).start();
            } else parent.removeView(existing);
        }
        activity.controls().transportPanel(false);
    }

    private void selectTab(boolean next) {
        metroTab=next;
        render();
    }

    private void render() {
        if(!visible())return;
        if(scene!=null){
            layout();
            renderScene();
            return;
        }
        tabs.removeAllViews();
        Button routes = button("Наборы","CITYBUS",metroTab?Color.TRANSPARENT:surface(),
            metroTab?muted():accent(),()->selectTab(false));
        Button subway = button("Метро","METROTAB",metroTab?surface():Color.TRANSPARENT,
            metroTab?accent():muted(),()->selectTab(true));
        routes.setTextSize(14);
        subway.setTextSize(14);
        routes.setSelected(!metroTab);
        subway.setSelected(metroTab);
        tabs.addView(routes,new LinearLayout.LayoutParams(0,MATCH,1));
        tabs.addView(subway,new LinearLayout.LayoutParams(0,MATCH,1));
        content.removeAllViews();
        sticky.removeAllViews();
        sticky.setVisibility(metroTab?View.VISIBLE:View.GONE);
        if(metroTab)renderMetro();
        else renderRoutes();
        layout();
    }

    private void layout(){
        int height=218;
        if(metroTab) {
            if(!metro.panelSelected().isEmpty())height=356;
        } else {
            int count=presets.panelState().presets().size();
            boolean recent=!places.recentTransport().isEmpty();
            if(count>1||(count==1&&recent))height=372;
            else if(count==1||recent||mobility.liveEnabled())height=288;
        }
        int cap=Math.round(activity.getResources().getDisplayMetrics().heightPixels*.50f);
        ViewGroup.LayoutParams layout=panel.getLayoutParams();
        int next=Math.min(dp(height),cap);
        if(layout.height!=next){layout.height=next;panel.setLayoutParams(layout);}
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
            case 4 -> {if(metroTab)metro.panelHide();else mobility.toggleLive(false);render();}
            case 5 -> {close();places.transportSearch();}
            case 6 -> {presets.panelChoose(null);render();}
            case 7 -> {close();if(presets.panelState().presets().isEmpty())presets.newPreset();else presets.menu();}
            case 8 -> {close();mobility.openFilterOptions();}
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
                int tint=switch(mark){case "TRAM"->0xffd34d21;case "TROLLEY"->0xffaf7e00;default->accent();};
                recent.put(object("label",row.optString("number"),"mark",mark,"tint",tint,
                    "command",command(()->{close();places.openRecentTransport(row);})));
            }
            for(NativePresets.Preset preset:presets.panelState().presets())
                items.put(object("label",preset.name(),"detail",preset.preview(),"selected",presets.panelSelected(preset),
                    "command",command(()->{presets.panelChoose(preset.id());render();})));
        }else if(metroLines!=null&&!metroLines.isEmpty()){
            String selected=metro.panelSelected();
            lines.put(object("selected",selected.isEmpty(),"command",command(()->choose("",true))));
            for(Line line:metroLines){
                boolean current=line.id().equals(selected);
                int tint=Color.parseColor(line.color());
                int cmd=command(()->choose(current?"":line.id(),!current));
                JSONObject entry=object("number",line.id(),"label",line.name(),"selected",current,
                        "tint",tint,"command",cmd);
                lines.put(entry);
                if(selected.isEmpty())items.put(entry);
                if(current){
                    route=line.name();
                    for(Station station:line.stations()){
                        items.put(object("label",station.name()+(station.closed()?" (закрыта)":""),
                            "tint",tint,"command",command(()->{
                                metro.enable(true);
                                map.animateCamera(CameraUpdateFactory.newLatLngZoom(
                                    new LatLng(station.point().lat(),station.point().lon()),16.8),350);
                            })));
                    }
                }
            }
        }
        scene.update(object("metro",metroTab,"live",metroTab?metro.enabled():mobility.liveEnabled(),
            "all",mobility.liveEnabled()&&mobility.numbers().isEmpty(),"watching",watches!=null,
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
        TextView search=label("Номер маршрута или остановка",14,muted());
        SlintRender.icon(search,"SEARCH",muted(),dp(19));
        search.setCompoundDrawablePadding(dp(10));
        search.setPadding(dp(12),0,dp(12),0);
        GradientDrawable field=round(dark()?0xff292f3a:0xfff4f6fb,14);
        field.setStroke(dp(1),dark()?0xff465262:0xffdce3ee);
        search.setBackground(field);
        search.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        search.setOnClickListener(v->{close();places.transportSearch();});
        search.setFocusable(true);
        LinearLayout.LayoutParams queryParams=new LinearLayout.LayoutParams(MATCH,dp(46));
        queryParams.topMargin=dp(6);
        content.addView(search,queryParams);
        LinearLayout actions=new LinearLayout(activity);
        Button all=button("Все маршруты","ROUTE",mobility.liveEnabled()&&mobility.numbers().isEmpty()?0xff2856bb:neutral(),mobility.liveEnabled()&&mobility.numbers().isEmpty()?Color.WHITE:ink(),()->{
            presets.panelChoose(null);
            render();
        });
        all.setSelected(mobility.liveEnabled()&&mobility.numbers().isEmpty());
        NativePresets.State state=presets.panelState();
        boolean empty=state.presets().isEmpty();
        Button create=button(empty?"Создать набор":"Изменить наборы","PLUS",accentSoft(),accent(),()->{
            close();
            if(empty)presets.newPreset();else presets.menu();
        });
        actions.addView(all,new LinearLayout.LayoutParams(0,dp(44),1));
        LinearLayout.LayoutParams createParams=new LinearLayout.LayoutParams(0,dp(44),1);
        createParams.leftMargin=dp(6);
        actions.addView(create,createParams);
        addGapRow(actions);
        for(NativePresets.Preset preset:state.presets()){
            boolean selected=presets.panelSelected(preset);
            Button saved=button(preset.name()+"\n"+preset.preview(),null,selected?accentSoft():neutral(),selected?accent():ink(),()->{
                presets.panelChoose(preset.id());
                render();
            });
            saved.setSingleLine(false);
            saved.setMaxLines(3);
            saved.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            addGapRow(saved);
        }
        List<JSONObject> recent=places.recentTransport();
        if(!recent.isEmpty()){
            HorizontalScrollView rail=new HorizontalScrollView(activity);
            rail.setHorizontalScrollBarEnabled(false);
            LinearLayout row=new LinearLayout(activity);
            TextView recentLabel=label("Недавние",12,muted());
            row.addView(recentLabel,WRAP,dp(36));
            for(JSONObject entry:recent){
                String symbol=switch(entry.optString("transportType")){
                    case "tram" -> "TRAM";
                    case "trolley" -> "TROLLEY";
                    default -> "CITYBUS";
                };
                String number=entry.optString("number");
                Button chip=button(number,symbol,neutral(),accent(),()->{
                    close();
                    places.openRecentTransport(entry);
                });
                chip.setSingleLine(true);
                chip.setContentDescription(entry.optString("title"));
                LinearLayout.LayoutParams chipParams=new LinearLayout.LayoutParams(WRAP,dp(36));
                chipParams.leftMargin=dp(5);row.addView(chip,chipParams);
            }
            rail.addView(row);addGapRow(rail);
        }
        if(mobility.liveEnabled()){
            LinearLayout more=new LinearLayout(activity);
            Button filters=button("Виды транспорта",null,Color.TRANSPARENT,muted(),()->{
                close();mobility.openFilterOptions();
            });
            more.addView(filters,new LinearLayout.LayoutParams(0,dp(40),1));
            if(watches!=null){
                Button watch=button("Слежение",null,Color.TRANSPARENT,muted(),()->{
                    close();watches.run();
                });
                more.addView(watch,new LinearLayout.LayoutParams(0,dp(40),1));
            }
            content.addView(more);
            content.addView(button("Скрыть транспорт",null,Color.TRANSPARENT,muted(),()->{
                mobility.toggleLive(false);render();
            }),MATCH,dp(44));
        }
        content.addView(new View(activity),MATCH,dp(12));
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
        String selected=metro.panelSelected();
        LinearLayout choices=new LinearLayout(activity);
        choices.setGravity(Gravity.CENTER_VERTICAL);
        TextView all=label("Все",13,ink());
        all.setGravity(Gravity.CENTER);
        all.setBackground(round(neutral(),14));
        all.setOnClickListener(v->choose("",true));
        all.setFocusable(true);
        choices.addView(all,new LinearLayout.LayoutParams(dp(44),dp(43)));
        for(Line line:metroLines){
            int color=Color.parseColor(line.color());
            FrameLayout cell=new FrameLayout(activity);
            TextView number=label(line.id(),14,Color.WHITE);
            number.setGravity(Gravity.CENTER);
            number.setBackground(round(color,10));
            number.setContentDescription("Линия "+line.id()+": "+line.name());
            number.setSelected(line.id().equals(selected));
            number.setOnClickListener(v->choose(line.id().equals(selected)?"":line.id(),!line.id().equals(selected)));
            number.setFocusable(true);
            cell.addView(number,new FrameLayout.LayoutParams(dp(28),dp(28),Gravity.CENTER));
            cell.setOnClickListener(v->number.performClick());
            LinearLayout.LayoutParams item=new LinearLayout.LayoutParams(0,dp(44),1);
            choices.addView(cell,item);
        }
        LinearLayout.LayoutParams choicesParams=new LinearLayout.LayoutParams(MATCH,dp(44));
        choicesParams.topMargin=dp(6);
        sticky.addView(choices,choicesParams);
        for(Line line:metroLines){
            if(selected.isEmpty()){
                LinearLayout row=new LinearLayout(activity);
                row.setGravity(Gravity.CENTER_VERTICAL);
                TextView badge=label(line.id(),14,Color.WHITE);
                badge.setGravity(Gravity.CENTER);badge.setBackground(round(Color.parseColor(line.color()),12));
                row.addView(badge,dp(28),dp(28));
                row.setPadding(dp(7),0,dp(7),0);
                TextView title=label(line.name(),14,ink());
                title.setPadding(dp(12),0,0,0);
                row.addView(title,new LinearLayout.LayoutParams(0,dp(44),1));
                TextView next=label("›",18,muted());
                next.setGravity(Gravity.CENTER);
                row.addView(next,dp(20),dp(44));
                row.setOnClickListener(v->choose(line.id(),true));
                row.setFocusable(true);content.addView(row);
            }else if(line.id().equals(selected)){
                content.addView(label(line.name(),14,muted()));
                for(Station station:line.stations()){
                    Button item=button(station.name()+(station.closed()?" (закрыта)":""),null,Color.TRANSPARENT,ink(),()->{
                        metro.enable(true);
                        map.animateCamera(CameraUpdateFactory.newLatLngZoom(
                            new LatLng(station.point().lat(),station.point().lon()),16.8),350);
                    });
                    item.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
                    content.addView(item,MATCH,dp(43));
                }
            }
        }
        if(metro.enabled())content.addView(button("Скрыть метро",null,Color.TRANSPARENT,muted(),()->{
            metro.panelHide();render();
        }),MATCH,dp(40));
    }

    private void choose(String id,boolean fit) {
        // Fit against the destination layout. The previous 218 dp panel is
        // still on screen when a selected line expands to its station list.
        int height=Math.min(dp(id.isEmpty()?218:356),
            Math.round(activity.getResources().getDisplayMetrics().heightPixels*.5f));
        int nav=((FrameLayout.LayoutParams)panel.getLayoutParams()).bottomMargin;
        int extra=Math.max(0,nav-dp(24));
        metro.panelChoose(id,height+dp(54)+extra,fit);
        render();
    }

    private void addGapRow(View view) {
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(MATCH,WRAP);
        layout.topMargin=dp(7);
        content.addView(view,layout);
    }

    private Button button(String title,String icon,int fill,int color,Runnable action){
        Button button=SlintRender.button(activity);
        button.setText(title);button.setTextSize(13);button.setTextColor(color);
        button.setAllCaps(false);button.setBackground(round(fill,14));
        button.setMinWidth(0);button.setMinimumWidth(0);
        button.setMinHeight(dp(44));button.setMinimumHeight(dp(44));
        button.setPadding(dp(8),dp(7),dp(8),dp(7));
        button.setGravity(Gravity.CENTER);button.setCompoundDrawablePadding(dp(5));
        button.setElevation(0);button.setStateListAnimator(null);
        if(icon!=null)SlintRender.icon(button,icon,color,dp(17));
        button.setOnClickListener(v->action.run());
        return button;
    }
    private TextView label(String title,int size,int color){
        TextView text=SlintRender.text(activity);
        text.setText(title);text.setTextSize(size);text.setTextColor(color);text.setGravity(Gravity.CENTER_VERTICAL);
        return text;
    }
    private LinearLayout column(){LinearLayout layout=new LinearLayout(activity);layout.setOrientation(LinearLayout.VERTICAL);return layout;}
    private boolean dark(){return activity.night();}
    private int surface(){return dark()?0xff20252e:Color.WHITE;}
    private int neutral(){return dark()?0xff303944:0xffedf1f7;}
    private int accentSoft(){return dark()?0xff304568:0xffe0e9ff;}
    private int accent(){return dark()?0xffb6ceff:0xff2457bb;}
    private int ink(){return dark()?0xffe5e9f0:0xff202934;}
    private int muted(){return dark()?0xffb6c2d7:0xff687589;}
    private int dp(float value){return Math.round(value*activity.getResources().getDisplayMetrics().density);}
    private GradientDrawable round(int color,int radius){GradientDrawable bg=new GradientDrawable();bg.setColor(color);bg.setCornerRadius(dp(radius));return bg;}
}
