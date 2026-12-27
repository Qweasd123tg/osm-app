package app.sloi.map;

import android.content.Context;
import android.view.View;
import android.widget.FrameLayout;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONArray;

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
        boolean simple=LabTimeline.simple(route.timeline());
        String summary=LabJourneyDetails.summary(route);
        JSONArray rides=encodeRides(route,3);
        cardHeight=Math.round(((simple?72:89)+(summary.isEmpty()?0:34)+(rides.length()>0?29:0))
            *density*Math.max(1f,getResources().getConfiguration().fontScale));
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
                .put("duration",route.description().contains("Офлайн")||route.description().contains("По сохранённой схеме")?"≈ "+title[0]:title[0])
                .put("distance",title.length>1?title[1]:"")
                .put("arrival",LabJourneyDetails.arrival(route))
                .put("summary",summary)
                .put("page",total>1&&!simple?(position+1)+" / "+total:"")
                .put("rides",rides)
                .put("active",active)
                .put("simple",simple)
                .put("start",start!=null)
                .put("timeline",encode(timeline));
            scene.update(model.toString(),dark);
        }catch(JSONException failure){
            useFallback();
        }
    }

    static JSONArray encodeRides(LabRouter.Route route,int limit) {
        JSONArray rides=new JSONArray();
        int count=0;
        try{
            for(LabJourneyDetails.Leg leg:route.legs()){
                if(!leg.transit())continue;
                count++;
                if(count>limit)continue;
                rides.put(new JSONObject().put("mark",LabTimeline.mark(leg.mode())).put("number",leg.number().isEmpty()?leg.title():leg.number())
                    .put("color",LabTimeline.color(leg.color())));
            }
            if(count>limit)rides.put(new JSONObject().put("mark","").put("number","+"+(count-limit)).put("color",0xff737e92));
        }catch(JSONException invalid){return new JSONArray();}
        return rides;
    }

    static String encodeTimeline(Context context,java.util.List<LabTimeline.Segment> segments,boolean dark){
        return encode(new LabTimeline(context,segments,dark));
    }

    private static String encode(LabTimeline timeline) {
        StringBuilder body=new StringBuilder();
        for(LabTimeline.Part part:timeline.parts()){
            String icon=LabTimeline.mark(part.segment().mode());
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
