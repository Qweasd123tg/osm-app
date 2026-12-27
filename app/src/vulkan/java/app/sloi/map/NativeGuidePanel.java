package app.sloi.map;

import android.animation.ValueAnimator;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;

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
    private final SlintScene scene;
    private boolean expanded,following,dark;
    private LabRouter.Route route;
    private LabJourneyPanel legs;
    private String message="";
    private NativeGuidanceProgress.Snapshot progress;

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
                super.onMeasure(MeasureSpec.makeMeasureSpec(available,MeasureSpec.EXACTLY),height);
            }
        };
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(12),dp(12),dp(12),dp(6));
        sheet.setElevation(dp(6));
        sheet.setClickable(true);
        scene=SlintScene.create(activity,SlintScene.GUIDE,this::choose,this::fallback);
        if(scene!=null)sheet.addView(scene,ViewGroup.LayoutParams.MATCH_PARENT,dp(144));
        details=new ScrollView(activity){
            @Override protected void onMeasure(int w,int h){
                int budget=Math.max(dp(64),container.getHeight()*70/100-dp(18)-scene.getMeasuredHeight());
                super.onMeasure(w,MeasureSpec.makeMeasureSpec(Math.min(budget,MeasureSpec.getSize(h)),MeasureSpec.AT_MOST));
            }
        };
        details.setVisibility(View.GONE);
        details.setVerticalScrollBarEnabled(false);
        sheet.addView(details,ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        sheet.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(v.getParent()!=null)activity.controls().guidanceHeight(b-t);
        });
    }

    boolean available(){return scene!=null;}
    private int dp(int value){return Math.round(value*activity.getResources().getDisplayMetrics().density);}

    void update(LabRouter.Route value,boolean night,boolean gps,String status,NativeGuidanceProgress.Snapshot snapshot) {
        boolean newRoute=route!=value;
        boolean restyle=newRoute || dark!=night;
        route=value;
        following=gps;
        dark=night;
        message=status;
        progress=snapshot;
        if(restyle) {
            GradientDrawable surface=new GradientDrawable();
            surface.setColor(dark?0xff181b22:0xfff1f3fa);
            float radius=dp(28);
            surface.setCornerRadii(new float[]{radius,radius,radius,radius,0,0,0,0});
            sheet.setBackground(surface);
            details.removeAllViews();
            if(newRoute){expanded=false;legs=null;}
            else if(expanded)showDetails();
            details.setVisibility(expanded?View.VISIBLE:View.GONE);
        }
        float font=activity.getResources().getConfiguration().fontScale;
        int h=dp(Math.round(68+76*Math.max(1,font)));
        if(scene.getLayoutParams().height!=h){
            ViewGroup.LayoutParams p=scene.getLayoutParams();p.height=h;scene.setLayoutParams(p);
        }
        int inset=activity.controls().getPaddingBottom();
        if(sheet.getParent()==null) {
            FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
            p.bottomMargin=inset;
            activity.controls().guidanceHeight(h+dp(18));
            container.addView(sheet,p);
            if(ValueAnimator.areAnimatorsEnabled()){
                sheet.setTranslationY(dp(14));sheet.setAlpha(.5f);
                sheet.animate().translationY(0).alpha(1f).setDuration(210).setInterpolator(SlintMotion.SPATIAL).start();
            }
        }
        render();
    }

    private void render() {
        if(route==null)return;
        String[] lines=message.split("\\n",2);
        boolean fixed=progress!=null&&progress.state()==NativeGuidanceProgress.State.ON_ROUTE && lines.length==2;
        String main=fixed?lines[1].replaceFirst("^Осталось ",""):route.title();
        String extra=LabJourneyDetails.arrival(route);
        String total=fixed?"Всего · "+route.title():extra.isEmpty()?"Маршрут":"Прибытие · "+extra;
        String mark=fixed?LabTimeline.mark(progress.mode()):"LOCATION";
        String detail=route.legs().isEmpty()?"":expanded?"Свернуть этапы":"Этапы маршрута";
        scene.update(object("following",following,"expandable",!route.legs().isEmpty(),"expanded",expanded,
            "remaining",main,"total",total,"title",lines[0],"detail",detail,
            "mark",mark.isEmpty()?"ROUTE":mark,"fraction",progress==null?0:progress.progress()).toString(),dark);
    }

    private void choose(int command) {
        if(command!=5){action.accept(command);return;}
        if(route==null||route.legs().isEmpty())return;
        if(!collapse()){
            expanded=true;
            showDetails();
            render();
        }
    }
    private void showDetails(){
        if(legs==null||!legs.isFor(route,dark)){
            details.removeAllViews();
            legs=new LabJourneyPanel(activity,route,dark,this::focus,null);
            legs.showSummaryControl(false);
            legs.setExpanded(true);
            details.addView(legs);
        }
        details.setVisibility(View.VISIBLE);
        if(ValueAnimator.areAnimatorsEnabled()) {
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

    private void fallback(){
        close();
        failed.run();
    }
    void close(){
        sheet.animate().cancel();
        details.animate().cancel();
        if(sheet.getParent()==container)container.removeView(sheet);
        activity.controls().guidanceHeight(0);
        details.removeAllViews();
        route=null;legs=null;progress=null;expanded=false;
    }
}
