package app.sloi.map;

import android.content.Context;
import android.view.View;
import android.widget.FrameLayout;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.function.Supplier;

/** Independent cached scene for each visible or adjacent alternative. Rail movement
 * is handled by the parent; the route's Slint contents remain unchanged during a swipe. */
final class SlintTripCard extends FrameLayout {
    private final Supplier<View> fallback;
    private SlintScene scene;
    private final int cardHeight;

    static View create(Context context,LabRouter.Route route,int position,int total,boolean active,
                       boolean dark,Runnable start,Supplier<View> fallback) {
        if(!SlintRender.available(context))return fallback.get();
        return new SlintTripCard(context,route,position,total,active,dark,start,fallback);
    }

    private SlintTripCard(Context context,LabRouter.Route route,int position,int total,boolean active,
                         boolean dark,Runnable start,Supplier<View> fallback) {
        super(context);
        this.fallback=fallback;
        float density=getResources().getDisplayMetrics().density;
        cardHeight=Math.round(89*density* Math.max(1f,getResources().getConfiguration().fontScale));
        scene=SlintScene.create(context,SlintScene.TRIP,command->{
            if(command==1&&start!=null)start.run();
        },this::useFallback);
        if(scene==null){useFallback();return;}
        LabTimeline timeline=new LabTimeline(context,route.timeline(),dark);
        String[] title=route.title().split(" · ",2);
        scene.setContentDescription("Вариант "+(position+1)+" из "+total+" · "+route.title()+" · "+timeline.getContentDescription());
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        addView(scene,new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT));
        try{
            JSONObject model=new JSONObject()
                .put("duration",title[0])
                .put("distance",title.length>1?title[1]:"")
                .put("active",active)
                .put("start",start!=null)
                .put("timeline",encode(timeline));
            scene.update(model.toString(),dark);
        }catch(JSONException failure){
            useFallback();
        }
    }

    static String encodeTimeline(Context context,java.util.List<LabTimeline.Segment> segments,boolean dark){
        return encode(new LabTimeline(context,segments,dark));
    }

    private static String encode(LabTimeline timeline) {
        StringBuilder body=new StringBuilder();
        for(LabTimeline.Part part:timeline.parts()){
            String icon=switch(part.segment().mode()){
                case "wait" -> "CLOCK";
                case "walk" -> "WALK";
                case "bike" -> "BIKE";
                case "metro" -> "METRO";
                case "tram" -> "TRAM";
                case "trolley" -> "TROLLEY";
                default -> "BUS";
            };
            body.append(part.segment().seconds()).append('\t').append(part.fill()).append('\t')
                .append(part.ink()).append('\t').append(icon).append('\t')
                .append(clean(part.full())).append('\t').append(clean(part.shortLabel())).append('\n');
        }
        return body.toString();
    }

    private static String clean(String value){ return value.replace('\t',' ').replace('\n',' '); }

    private void useFallback(){
        if(scene!=null)removeView(scene);
        scene=null;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        addView(fallback.get(),new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
        requestLayout();
    }

    @Override protected void onMeasure(int widthSpec,int heightSpec){
        if(scene==null){super.onMeasure(widthSpec,heightSpec);return;}
        int width=MeasureSpec.getSize(widthSpec);
        int height=resolveSize(cardHeight,heightSpec);
        scene.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height,MeasureSpec.EXACTLY));
        setMeasuredDimension(width,height);
    }
}
