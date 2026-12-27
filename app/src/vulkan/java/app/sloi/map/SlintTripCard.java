package app.sloi.map;

import android.content.Context;
import android.graphics.Typeface;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.View;
import android.widget.FrameLayout;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Independent cached scene for each visible or adjacent alternative. Rail movement
 * is handled by the parent; the route's Slint contents remain unchanged during a swipe. */
final class SlintTripCard extends FrameLayout {
    private final Supplier<View> fallback;
    private SlintScene scene;
    private JSONObject model;
    private final boolean simple, dark, hasStages, canStart;
    private final String summary, page, arrival;
    private final JSONArray rides;
    private double lastSummaryHeight = -1;

    static View create(Context context,LabRouter.Route route,int position,int total,boolean active,
                       boolean dark,Runnable start,Supplier<View> fallback) {
        if(!SlintRender.available(context))return fallback.get();
        return new SlintTripCard(context,route,position,total,active,dark,start,fallback);
    }

    private SlintTripCard(Context context,LabRouter.Route route,int position,int total,boolean active,
                         boolean dark,Runnable start,Supplier<View> fallback) {
        super(context);
        this.fallback=fallback;
        this.dark=dark;
        simple=LabTimeline.simple(route.timeline());
        summary=LabJourneyDetails.cardSummary(route);
        arrival=LabJourneyDetails.arrival(route);
        canStart=start!=null;
        rides=encodeRides(route,3);
        page=total>1&&!simple?(position+1)+" / "+total:"";
        hasStages=route.timeline().stream().anyMatch(segment->
            Double.isFinite(segment.seconds())&&segment.seconds()>0);
        scene=SlintScene.create(context,SlintScene.TRIP,command->{
            if(command==1&&start!=null)start.run();
        },this::useFallback);
        if(scene==null){useFallback();return;}
        LabTimeline timeline=new LabTimeline(context,route.timeline(),dark);
        String[] title=route.title().split(" · ",2);
        scene.setContentDescription("Вариант "+(position+1)+" из "+total+" · "+route.title()
            +" · "+timeline.getContentDescription()+(summary.isEmpty()?"":" · "+summary));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        addView(scene,new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT));
        try{
            model=new JSONObject()
                .put("duration",estimated(route)?"≈ "+title[0]:title[0])
                .put("distance",title.length>1?title[1]:"")
                .put("arrival",arrival)
                .put("summary",summary)
                .put("page",page)
                .put("rides",rides)
                .put("active",active)
                .put("simple",simple)
                .put("start",start!=null)
                .put("timeline",encode(timeline));
        }catch(JSONException failure){
            useFallback();
        }
    }

    static boolean estimated(LabRouter.Route route) {
        return route.description().contains("Офлайн")||route.description().contains("По сохранённой схеме");
    }

    record TransitRide(String mode,String number,String color,long boardingTime) {
        String type(){
            return switch(mode){
                case "tram" -> "Трамвай";
                case "trolley","trolleybus" -> "Троллейбус";
                case "metro","subway" -> "Метро";
                case "train","rail" -> "Поезд";
                case "ferry" -> "Паром";
                default -> "Автобус";
            };
        }
    }

    static List<TransitRide> transitRides(LabRouter.Route route) {
        List<TransitRide> rides=new ArrayList<>();
        for(LabJourneyDetails.Leg leg:route.legs()){
            if(leg.transit())rides.add(new TransitRide(leg.mode(),leg.number(),leg.color(),leg.boardingTime()));
        }
        // Older route records retain the timeline even if detailed legs are missing.
        if(rides.isEmpty()){
            for(LabTimeline.Segment part:route.timeline()){
                if(LabJourneyDetails.isTransitMode(part.mode()))
                    rides.add(new TransitRide(part.mode(),part.number(),part.color(),-1));
            }
        }
        return rides;
    }

    static JSONArray encodeRides(LabRouter.Route route,int limit) {
        JSONArray output=new JSONArray();
        List<TransitRide> rides=transitRides(route);
        try{
            for(int i=0;i<Math.min(limit,rides.size());i++){
                TransitRide ride=rides.get(i);
                output.put(new JSONObject().put("mark",LabTimeline.mark(ride.mode))
                    .put("number",ride.number.isEmpty()?ride.type():ride.number)
                    .put("boarding",LabJourneyDetails.clock(ride.boardingTime))
                    .put("color",LabTimeline.color(ride.color)));
            }
            if(rides.size()>limit)output.put(new JSONObject().put("mark","").put("number","+"+(rides.size()-limit)));
        }catch(JSONException invalid){return new JSONArray();}
        return output;
    }

    static String encodeTimeline(Context context,List<LabTimeline.Segment> segments,boolean dark){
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
        removeAllViews();
        scene=null;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        addView(fallback.get(),new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
        requestLayout();
    }

    // Use the same spacing and chain wrapping rules as trip.slint. Allow the
    // system font metrics extra room for the Slint text renderer and line breaks.
    private double summaryHeight(int width,float density,float fontScale){
        if(summary.isEmpty())return 0;
        TextPaint paint=new TextPaint(TextPaint.ANTI_ALIAS_FLAG);
        paint.setTypeface(Typeface.create("sans-serif",Typeface.NORMAL));
        paint.setTextSize(13*density*fontScale*1.05f);
        int content=Math.max(1,width-Math.round(36*density));
        int pixels=StaticLayout.Builder.obtain(summary,0,summary.length(),paint,content)
            .setIncludePad(false).build().getHeight();
        return Math.ceil(pixels/density)+3;
    }

    static double chainHeight(double width,double fontScale,int count){
        if(count==0)return 0;
        int columns=Math.max(1,Math.min(4,(int)Math.floor((width+4)/(64*Math.max(1,fontScale)+4))));
        int rows=(count+columns-1)/columns;
        return rows*Math.max(28,22*fontScale+8)+(rows-1)*4;
    }

    @Override protected void onMeasure(int widthSpec,int heightSpec){
        if(scene==null){super.onMeasure(widthSpec,heightSpec);return;}
        int width=MeasureSpec.getSize(widthSpec);
        float density=getResources().getDisplayMetrics().density;
        float fontScale=getResources().getConfiguration().fontScale;
        double summaryHeight=summaryHeight(width,density,fontScale);
        if(summaryHeight!=lastSummaryHeight){
            lastSummaryHeight=summaryHeight;
            try{
                model.put("summaryHeight",summaryHeight);
                scene.update(model.toString(),dark);
            }catch(JSONException invalid){
                useFallback();
                super.onMeasure(widthSpec,heightSpec);
                return;
            }
        }
        double widthDp=width/density;
        double heightDp=16+Math.max(44,44*fontScale);
        if(!arrival.isEmpty()&&widthDp<280*Math.max(1,fontScale))heightDp+=17*Math.max(1,fontScale);
        if(canStart&&widthDp<248*fontScale)heightDp+=Math.max(40,38*fontScale)+6;
        if(hasStages)heightDp+=6+(simple?6:Math.max(28,20*fontScale+8));
        if(!summary.isEmpty())heightDp+=6+summaryHeight;
        if(rides.length()>0||!page.isEmpty()){
            double pageWidth=page.isEmpty()?0:48*Math.max(1,fontScale);
            double chain=chainHeight(Math.max(1,width/density-32-pageWidth),fontScale,rides.length());
            heightDp+=6+Math.max(chain,page.isEmpty()?0:24*Math.max(1,fontScale));
        }
        int height=resolveSize((int)Math.ceil(heightDp*density),heightSpec);
        scene.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height,MeasureSpec.EXACTLY));
        setMeasuredDimension(width,height);
    }
}
