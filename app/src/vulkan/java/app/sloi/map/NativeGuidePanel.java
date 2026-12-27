package app.sloi.map;

import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Space;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;

import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;

import static app.sloi.map.NativePlacesStore.object;

/** Bottom navigation controls. Keep progress updates independent of the stop list and its scroll. */
final class NativeGuidePanel {
    private final NativeMapActivity activity;
    private final MapLibreMap map;
    private final FrameLayout container;
    private final IntConsumer action;
    private final Runnable failed;
    private final LinearLayout sheet;
    private final ScrollView details;
    private SlintScene scene;
    private NativeHeader nativeHeader;
    private View header;
    private boolean expanded,following,dark;
    private LabRouter.Route route;
    private LabJourneyPanel legs;
    private String message="";
    private NativeGuidanceProgress.Snapshot progress;
    private Presentation presentation;
    private Runnable viewportChanged=()->{};
    private int previousHeight;

    NativeGuidePanel(NativeMapActivity activity,MapLibreMap map,FrameLayout container,
                     IntConsumer action,Runnable failed) {
        this.activity=activity;
        this.map=map;
        this.container=container;
        this.action=action;
        this.failed=failed;
        sheet=new LinearLayout(activity) {
            @Override protected void onMeasure(int width,int height) {
                int available=Math.min(MeasureSpec.getSize(width),dp(640));
                measureScene(available-getPaddingLeft()-getPaddingRight());
                super.onMeasure(MeasureSpec.makeMeasureSpec(available,MeasureSpec.EXACTLY),height);
            }
        };
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(12),dp(8),dp(12),dp(8));
        sheet.setElevation(dp(6));
        sheet.setClickable(true);
        scene=SlintScene.create(activity,SlintScene.GUIDE,this::choose,this::useAndroidHeader);
        if(scene!=null)header=scene;
        else header=nativeHeader=new NativeHeader();
        sheet.addView(header,ViewGroup.LayoutParams.MATCH_PARENT,
            scene==null?ViewGroup.LayoutParams.WRAP_CONTENT:dp(144));
        details=new ScrollView(activity){
            @Override protected void onMeasure(int w,int h){
                int guideHeight=header.getMeasuredHeight()+sheet.getPaddingTop()+sheet.getPaddingBottom();
                int budget=Math.max(dp(64),container.getHeight()*70/100-guideHeight);
                super.onMeasure(w,MeasureSpec.makeMeasureSpec(Math.min(budget,MeasureSpec.getSize(h)),MeasureSpec.AT_MOST));
            }
        };
        details.setVisibility(View.GONE);
        details.setVerticalScrollBarEnabled(false);
        sheet.addView(details,ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        sheet.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(v.getParent()!=null){
                int height=b-t;
                activity.controls().guidanceHeight(height);
                if(Math.abs(previousHeight-height)>=dp(8)){
                    previousHeight=height;
                    sheet.removeCallbacks(viewportChanged);
                    sheet.post(viewportChanged);
                }
            }
        });
    }

    boolean available(){return scene!=null;}
    void onViewportChanged(Runnable listener){viewportChanged=listener;}
    int coveredHeight(){return sheet.getParent()==null?0:sheet.getHeight()+activity.controls().getPaddingBottom();}
    private int dp(float value){return Math.round(value*activity.getResources().getDisplayMetrics().density);}

    void update(LabRouter.Route value,boolean night,boolean gps,String status,NativeGuidanceProgress.Snapshot snapshot) {
        boolean newRoute=!Objects.equals(route,value);
        boolean restyle=newRoute || dark!=night;
        route=value;
        following=gps;
        dark=night;
        message=status;
        progress=snapshot;
        if(restyle) {
            GradientDrawable surface=new GradientDrawable();
            surface.setColor(MaterialPalette.of(dark).container);
            float radius=dp(28);
            surface.setCornerRadii(new float[]{radius,radius,radius,radius,0,0,0,0});
            sheet.setBackground(surface);
            if(newRoute){
                details.removeAllViews();
                expanded=false;
                legs=null;
                details.scrollTo(0,0);
            }else if(expanded){
                int previousScroll=details.getScrollY();
                showDetails(false);
                details.post(()->{if(expanded)details.scrollTo(0,previousScroll);});
            }
            details.setVisibility(expanded?View.VISIBLE:View.GONE);
        }
        render();
        int inset=activity.controls().getPaddingBottom();
        if(sheet.getParent()==null) {
            FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
            p.bottomMargin=inset;
            container.addView(sheet,p);
            if(ValueAnimator.areAnimatorsEnabled()){
                sheet.setTranslationY(dp(14));sheet.setAlpha(.5f);
                sheet.animate().translationY(0).alpha(1f).setDuration(210).setInterpolator(SlintMotion.SPATIAL).start();
            }
        }else{
            FrameLayout.LayoutParams p=(FrameLayout.LayoutParams)sheet.getLayoutParams();
            if(p.bottomMargin!=inset){p.bottomMargin=inset;sheet.setLayoutParams(p);}
        }
    }

    /**
     * Slint is scaled in density-independent units. Reserve enough room for
     * measured multiline strings before laying out the bitmap, so a long
     * station name does not compete with the bottom progress bar.
     */
    private void measureScene(int width) {
        if(scene==null || presentation==null || width<=0)return;
        float scale=activity.getResources().getConfiguration().fontScale;
        MaterialPalette colors=MaterialPalette.of(dark);
        GuideColors tint=guideColors(presentation,colors);
        int metricsWidth=Math.max(dp(24),width-dp(204));
        int metrics=Math.max(dp(48),dp(10)+textHeight(presentation.remaining,metricsWidth,16,true,scale,3)
            +textHeight(presentation.total,metricsWidth,12,false,scale,2));
        int copyWidth=Math.max(dp(60),width-dp(route.legs().isEmpty()?88:118));
        int textHeight=textHeight(presentation.title,copyWidth,16,true,scale,4)
            +textHeight(presentation.detail,copyWidth,14,false,scale,3)
            +textHeight(presentation.boarding,copyWidth,12,false,scale,3);
        if(!presentation.detail.isEmpty())textHeight+=dp(4);
        if(!presentation.boarding.isEmpty())textHeight+=dp(4);
        int height=metrics+dp(20)+Math.max(dp(68),textHeight+dp(24));
        ViewGroup.LayoutParams bounds=scene.getLayoutParams();
        // The custom parent is measuring the header right now, so modifying
        // the pixel height is sufficient and does not trigger another pass.
        bounds.height=height;
        scene.update(object("following",following,"expandable",!route.legs().isEmpty(),"expanded",expanded,
            "remaining",presentation.remaining,"total",presentation.total,"title",presentation.title,
            "detail",presentation.detail,"boarding",presentation.boarding,"mark",presentation.mark,
            "fraction",presentation.fraction,"metricsHeight",metrics/activity.getResources().getDisplayMetrics().density,
            "badgeFill",tint.badgeFill,"badgeInk",tint.badgeInk,"progressInk",tint.progressInk).toString(),dark);
    }

    private int textHeight(String value,int available,int size,boolean medium,float scale,int maxLines) {
        if(value.isEmpty())return 0;
        TextPaint paint=new TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(dp(size*scale));
        paint.setTypeface(Typeface.create(medium?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        StaticLayout layout=StaticLayout.Builder.obtain(value,0,value.length(),paint,available)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setMaxLines(maxLines)
            .setIncludePad(false).build();
        return Math.max(layout.getHeight(),Math.round(layout.getLineCount()*dp(size*scale)*1.2f));
    }

    private void render() {
        if(route==null)return;
        Presentation next=present(route,message,progress);
        boolean changed=!next.equals(presentation);
        presentation=next;
        if(scene!=null){
            int width=sheet.getWidth()-sheet.getPaddingLeft()-sheet.getPaddingRight();
            int before=scene.getLayoutParams().height;
            measureScene(width);
            if(changed || before!=scene.getLayoutParams().height)scene.requestLayout();
        }else nativeHeader.update(next);
    }

    /** Presentation uses the route's own ordered features and stops. An older
     * cached route may have no stop list or timing information, which leaves the
     * current mode and distance as the available guidance. */
    record Presentation(String remaining,String total,String title,String detail,String boarding,String mark,
                        int routeColor,double fraction) {}
    private record GuideColors(int badgeFill,int badgeInk,int progressInk) {}

    static Presentation present(LabRouter.Route route,String status,NativeGuidanceProgress.Snapshot snapshot) {
        String[] lines=status.split("\\n",2);
        boolean fixed=snapshot!=null && snapshot.state()==NativeGuidanceProgress.State.ON_ROUTE
            && lines.length==2 && lines[1].startsWith("Осталось ");
        List<LabJourneyDetails.Leg> stages=route.legs();
        int index=legIndex(stages,snapshot);
        LabJourneyDetails.Leg leg=index>=0?stages.get(index):null;
        String mark=leg==null?fixed?LabTimeline.mark(snapshot.mode()):"LOCATION":LabTimeline.mark(leg.mode());
        if(mark.isEmpty())mark=fixed?"ROUTE":"LOCATION";
        int color=leg==null?0:legColor(leg);
        String title=lines[0], detail="", boarding="";
        String remaining,total;
        if(fixed){
            // The estimate is built from planned stage durations and waits.
            // Do not show a time when some of the remaining stages are untimed.
            remaining=timed(route,index,snapshot)?LabJourneyDetails.estimate(snapshot.seconds()):"Время уточняется";
            total=LabJourneyDetails.distance(snapshot.remaining());
            if(leg!=null){
                title=leg.title();
                if(leg.transit()){
                    if(snapshot.atStart()){
                        title=withStop(title,leg.stops(),true," · ");
                        detail=plannedBoarding(leg);
                        boarding=Double.isFinite(leg.headwaySeconds()) && leg.headwaySeconds()>0
                            ?LabJourneyDetails.interval(leg.headwaySeconds()):"";
                    }else{
                        title=withStop(title,leg.stops(),false," → ");
                        int next=snapshot.nextStopIndex();
                        if(next>=1 && next<leg.stops().size()-1){
                            String station=leg.stops().get(next).displayName();
                            String metres=LabJourneyDetails.distance(snapshot.nextStopRemaining());
                            detail="Далее · "+station+(metres.isEmpty()?"":" · ≈ "+metres);
                        }else{
                            String metres=LabJourneyDetails.distance(snapshot.legRemaining());
                            detail=metres.isEmpty()?"До конечной остановки этапа":"До выхода ≈ "+metres;
                        }
                    }
                }else{
                    LabJourneyDetails.Leg next=nextTransit(stages,index);
                    if(next!=null){
                        title=withStop(title,next.stops(),true," → ");
                        detail=next.title();
                        boarding=plannedBoarding(next);
                    }else{
                        String metres=LabJourneyDetails.distance(snapshot.legRemaining());
                        if(!metres.isEmpty())detail="До конца этапа ≈ "+metres;
                    }
                    if(leg.drawbridge())boarding="Уточните время разводки моста";
                }
            }
        }else{
            // A retained projection is useful for the progress bar after GPS
            // becomes unavailable. It does not establish a live arrival time.
            String[] plan=route.title().split(" · ",2);
            remaining=plan[0];
            total="По плану"+(plan.length==2?" · "+plan[1]:"");
            if(leg!=null)detail=snapshot==null?"Первый этап · "+leg.title():"Последний известный этап · "+leg.title();
        }
        double fraction=snapshot==null?0:Math.max(0,Math.min(snapshot.progress(),1));
        return new Presentation(remaining,total,title,detail,boarding,mark,color,fraction);
    }

    private static int legIndex(List<LabJourneyDetails.Leg> stages,NativeGuidanceProgress.Snapshot snapshot) {
        if(stages.isEmpty())return -1;
        if(snapshot==null)return 0;
        if(snapshot.legIndex()>=0 && snapshot.legIndex()<stages.size())return snapshot.legIndex();
        int match=-1;
        for(int i=0;i<stages.size();i++){
            var stage=stages.get(i);
            if(!stage.mode().equals(snapshot.mode())||!stage.number().equals(snapshot.number()))continue;
            if(match>=0)return -1;
            match=i;
        }
        return match;
    }

    private static LabJourneyDetails.Leg nextTransit(List<LabJourneyDetails.Leg> stages,int current) {
        for(int i=current+1;i<stages.size();i++){
            LabJourneyDetails.Leg leg=stages.get(i);
            if(leg.transit())return leg;
        }
        return null;
    }

    private static String withStop(String title,List<LabJourneyDetails.Stop> stops,boolean first,String separator) {
        if(stops.isEmpty())return title;
        return title+separator+stops.get(first?0:stops.size()-1).displayName();
    }

    private static String plannedBoarding(LabJourneyDetails.Leg leg) {
        if(leg.boardingTime()>=0)return "Посадка по плану в "+LabJourneyDetails.clock(leg.boardingTime());
        if(Double.isFinite(leg.waitSeconds())&&leg.waitSeconds()>=0)
            return leg.waitSeconds()==0?"По плану без ожидания":"По плану ждать "+LabJourneyDetails.estimate(leg.waitSeconds());
        return "Время посадки неизвестно";
    }

    private static boolean timed(LabRouter.Route route,int index,NativeGuidanceProgress.Snapshot snapshot) {
        if(!Double.isFinite(snapshot.seconds())||snapshot.seconds()<=0)return false;
        if(route.timeline().stream().anyMatch(segment->segment.mode().equals("other")&&segment.seconds()>1))return false;
        List<LabJourneyDetails.Leg> stages=route.legs();
        if(stages.isEmpty())return true;
        if(index<0)return false;
        for(int i=index;i<stages.size();i++){
            var leg=stages.get(i);
            if(!Double.isFinite(leg.seconds()) || leg.seconds()<=0)return false;
            boolean includesWaiting=i>index || snapshot.atStart();
            if(includesWaiting && leg.transit() && !(Double.isFinite(leg.waitSeconds())&&leg.waitSeconds()>=0))return false;
        }
        return true;
    }

    private static int legColor(LabJourneyDetails.Leg leg) {
        return switch(leg.mode()){
            case "walk","transfer" -> 0xff198452;
            case "bike","bicycle" -> 0xff117970;
            default -> LabTimeline.color(leg.color());
        };
    }

    private GuideColors guideColors(Presentation display,MaterialPalette palette){
        if(display.routeColor==0)return new GuideColors(palette.soft,palette.accent,palette.primary);
        int fill=ColorUtils.blendARGB(palette.surface,display.routeColor,.16f);
        int ink=withContrast(display.routeColor,palette.ink,fill,4.5);
        int progressInk=withContrast(display.routeColor,palette.ink,palette.high,3);
        return new GuideColors(fill,ink,progressInk);
    }

    private static int withContrast(int color,int foreground,int surface,double ratio) {
        int result=color;
        for(int i=1;i<=5 && ColorUtils.calculateContrast(result,surface)<ratio;i++)
            result=ColorUtils.blendARGB(color,foreground,i/5f);
        return result;
    }

    private void choose(int command) {
        if(command!=5){action.accept(command);return;}
        if(route==null||route.legs().isEmpty())return;
        if(!collapse()){
            expanded=true;
            showDetails(true);
            render();
        }
    }
    private void showDetails(boolean animate){
        if(legs==null||!legs.isFor(route,dark)){
            LabJourneyPanel prior=legs;
            details.removeAllViews();
            legs=new LabJourneyPanel(activity,route,dark,this::focus,prior);
            legs.showSummaryControl(false);
            legs.setExpanded(true);
            details.addView(legs);
        }
        details.setVisibility(View.VISIBLE);
        if(animate && ValueAnimator.areAnimatorsEnabled()) {
            details.setAlpha(.5f);
            details.setTranslationY(dp(8));
            details.animate().alpha(1f).translationY(0).setDuration(180).setInterpolator(SlintMotion.SPATIAL).start();
        }
    }
    private void focus(LatLng point){
        action.accept(6);
        NativeMapActivity.focusStop(map,activity.mapView(),point,sheet.getHeight()+activity.controls().getPaddingBottom());
    }

    boolean collapse(){
        if(!expanded)return false;
        expanded=false;
        details.animate().cancel();
        details.setVisibility(View.GONE);
        render();
        return true;
    }

    /** TalkBack, enlarged text and a rendering failure all use the native
     * header over the same itinerary and actions. Keep the stop list mounted. */
    void useAndroidHeader(){
        if(scene==null||route==null)return;
        sheet.removeView(scene);
        scene=null;
        header=nativeHeader=new NativeHeader();
        sheet.addView(header,0,new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT));
        nativeHeader.update(presentation);
        if(failed!=null)failed.run();
    }

    void close(){
        sheet.animate().cancel();
        details.animate().cancel();
        if(sheet.getParent()==container)container.removeView(sheet);
        activity.controls().guidanceHeight(0);
        details.removeAllViews();
        sheet.removeCallbacks(viewportChanged);
        route=null;legs=null;progress=null;presentation=null;expanded=false;previousHeight=0;
    }

    // Native controls expose independent buttons and state to Android
    // accessibility services while matching the same roles and icon vectors.
    private final class NativeHeader extends LinearLayout {
        private final ImageButton back,fit,locate,finish;
        private final LinearLayout cue;
        private final ImageView badge,arrow;
        private final TextView remaining,total,title,detail,boarding;
        private final ProgressBar bar;
        private boolean styled,night,wasFollowing,wasExpanded,wasExpandable;
        private int previousColor;

        NativeHeader(){
            super(activity);
            setOrientation(VERTICAL);
            LinearLayout tools=new LinearLayout(activity);
            tools.setGravity(Gravity.CENTER_VERTICAL);
            back=tool(tools,1,"К вариантам маршрута");
            tools.addView(new Space(activity),new LinearLayout.LayoutParams(0,dp(48),1f));
            fit=tool(tools,2,"Показать весь маршрут");
            locate=tool(tools,3,"Следовать за мной");
            finish=tool(tools,4,"Завершить навигацию");
            addView(tools,ViewGroup.LayoutParams.MATCH_PARENT,dp(48));

            // On a large font or short window the status body scrolls while
            // the map actions stay visible. The itinerary has its own scroll.
            ScrollView body=new ScrollView(activity){
                @Override protected void onMeasure(int w,int h){
                    int max=Math.max(dp(72),container.getHeight()*60/100-dp(76));
                    super.onMeasure(w,MeasureSpec.makeMeasureSpec(Math.min(max,MeasureSpec.getSize(h)),MeasureSpec.AT_MOST));
                }
            };
            body.setFillViewport(false);
            body.setVerticalScrollBarEnabled(false);
            body.setNestedScrollingEnabled(true);
            LinearLayout content=new LinearLayout(activity);
            content.setOrientation(VERTICAL);
            body.addView(content,new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout metrics=new LinearLayout(activity);
            metrics.setOrientation(VERTICAL);
            metrics.setPadding(dp(12),dp(4),dp(12),dp(8));
            remaining=label(16,true);
            total=label(12,false);
            metrics.addView(remaining);
            metrics.addView(total);
            content.addView(metrics,ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);

            cue=new LinearLayout(activity);
            cue.setGravity(Gravity.CENTER_VERTICAL);
            cue.setMinimumHeight(dp(68));
            cue.setPadding(dp(12),dp(12),dp(12),dp(12));
            cue.setOnClickListener(v->choose(5));
            cue.setAccessibilityDelegate(new View.AccessibilityDelegate(){
                @Override public void onInitializeAccessibilityNodeInfo(View host,
                        android.view.accessibility.AccessibilityNodeInfo info){
                    super.onInitializeAccessibilityNodeInfo(host,info);
                    if(host.isClickable())info.setClassName(android.widget.Button.class.getName());
                }
            });

            badge=new ImageView(activity);
            badge.setScaleType(ImageView.ScaleType.CENTER);
            badge.setPadding(dp(12),dp(12),dp(12),dp(12));
            badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            cue.addView(badge,new LinearLayout.LayoutParams(dp(48),dp(48)));
            LinearLayout copy=new LinearLayout(activity);
            copy.setOrientation(VERTICAL);
            title=label(16,true);
            detail=label(14,false);
            boarding=label(12,false);
            copy.addView(title);
            copy.addView(detail,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT));
            copy.addView(boarding,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams textLayout=new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f);
            textLayout.leftMargin=dp(12);
            textLayout.rightMargin=dp(8);
            cue.addView(copy,textLayout);
            arrow=new ImageView(activity);
            arrow.setScaleType(ImageView.ScaleType.CENTER);
            arrow.setPadding(0,dp(12),0,dp(12));
            arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            cue.addView(arrow,new LinearLayout.LayoutParams(dp(24),dp(48)));
            content.addView(cue,new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT));

            bar=new ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal);
            bar.setMax(1000);
            bar.setContentDescription("Пройденная часть пути");
            LinearLayout.LayoutParams line=new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,dp(4));
            line.setMargins(dp(4),dp(8),dp(4),dp(4));
            content.addView(bar,line);
            addView(body,ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        private TextView label(int size,boolean medium){
            TextView text=new TextView(activity);
            text.setTextSize(size);
            text.setTypeface(Typeface.create(medium?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
            return text;
        }

        private ImageButton tool(LinearLayout row,int command,String label){
            ImageButton button=new ImageButton(activity);
            button.setScaleType(ImageView.ScaleType.CENTER);
            button.setContentDescription(label);
            button.setMinimumWidth(dp(48));
            button.setMinimumHeight(dp(48));
            button.setPadding(dp(12),dp(12),dp(12),dp(12));
            button.setOnClickListener(v->choose(command));
            row.addView(button,new LinearLayout.LayoutParams(dp(48),dp(48)));
            return button;
        }

        private GradientDrawable shape(int fill,int radius) {
            GradientDrawable background=new GradientDrawable();
            background.setColor(fill);
            background.setCornerRadius(dp(radius));
            return background;
        }

        private void actionSurface(View view,int fill,int ink,int radius){
            view.setBackground(new RippleDrawable(ColorStateList.valueOf((ink&0x00ffffff)|0x1a000000),
                shape(fill,radius),shape(Color.WHITE,radius)));
        }

        private void paintTool(ImageButton button,String mark,int ink,int fill){
            button.setImageDrawable(new LabIcon(mark,dp(24),ink));
            actionSurface(button,fill,ink,24);
        }

        private void text(TextView view,String copy) {
            if(!copy.contentEquals(view.getText()))view.setText(copy);
            view.setVisibility(copy.isEmpty()?View.GONE:View.VISIBLE);
        }

        void update(Presentation display){
            MaterialPalette colors=MaterialPalette.of(dark);
            boolean expandable=!route.legs().isEmpty();
            boolean restyle=!styled||night!=dark;
            GuideColors tint=guideColors(display,colors);
            if(restyle){
                remaining.setTextColor(colors.ink);
                total.setTextColor(colors.muted);
                title.setTextColor(colors.ink);
                detail.setTextColor(colors.muted);
                boarding.setTextColor(colors.muted);
                paintTool(back,"BACK",colors.muted,Color.TRANSPARENT);
                paintTool(fit,"FIT",colors.muted,Color.TRANSPARENT);
                paintTool(finish,"CLOSE",colors.error,Color.TRANSPARENT);
            }
            if(restyle||wasFollowing!=following){
                int locateInk=following?colors.onSelected:colors.muted;
                paintTool(locate,"LOCATION",locateInk,following?colors.selected:Color.TRANSPARENT);
                locate.setSelected(following);
                locate.setContentDescription(following?"Остановить слежение камеры":"Следовать за мной");
                if(android.os.Build.VERSION.SDK_INT>=30)
                    locate.setStateDescription(following?"Включено":"Выключено");
            }
            if(restyle||wasExpandable!=expandable){
                cue.setClickable(expandable);
                cue.setFocusable(expandable);
                actionSurface(cue,colors.surface,colors.ink,24);
                title.setImportantForAccessibility(expandable?IMPORTANT_FOR_ACCESSIBILITY_NO:IMPORTANT_FOR_ACCESSIBILITY_YES);
                detail.setImportantForAccessibility(expandable?IMPORTANT_FOR_ACCESSIBILITY_NO:IMPORTANT_FOR_ACCESSIBILITY_YES);
                boarding.setImportantForAccessibility(expandable?IMPORTANT_FOR_ACCESSIBILITY_NO:IMPORTANT_FOR_ACCESSIBILITY_YES);
                arrow.setVisibility(expandable?View.VISIBLE:View.GONE);
            }
            if(restyle||wasExpanded!=expanded||wasExpandable!=expandable)
                arrow.setImageDrawable(new LabIcon(expanded?"EXPAND":"DOWN",dp(24),colors.muted));
            if(restyle||previousColor!=display.routeColor||!Objects.equals(badge.getTag(),display.mark)){
                badge.setImageDrawable(new LabIcon(display.mark,dp(24),tint.badgeInk));
                badge.setTag(display.mark);
                badge.setBackground(shape(tint.badgeFill,24));
                LayerDrawable track=new LayerDrawable(new android.graphics.drawable.Drawable[]{
                    shape(colors.high,2),
                    new ClipDrawable(shape(tint.progressInk,2),Gravity.LEFT,ClipDrawable.HORIZONTAL)
                });
                track.setId(0,android.R.id.background);
                track.setId(1,android.R.id.progress);
                bar.setProgressDrawable(track);
            }
            text(remaining,display.remaining);
            text(total,display.total);
            text(title,display.title);
            text(detail,display.detail);
            text(boarding,display.boarding);
            if(expandable){
                cue.setContentDescription(display.title
                    +(display.detail.isEmpty()?"":". "+display.detail)
                    +(display.boarding.isEmpty()?"":". "+display.boarding)
                    +(expanded?". Свернуть этапы маршрута":". Развернуть этапы маршрута"));
            }else cue.setContentDescription(null);
            bar.setProgress((int)Math.round(display.fraction*1000));
            styled=true;night=dark;wasFollowing=following;wasExpandable=expandable;wasExpanded=expanded;
            previousColor=display.routeColor;
        }
    }
}
