package app.sloi.map;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;
import org.maplibre.android.geometry.LatLng;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Per-itinerary boarding information and lazily opened stop lists. Android's
 * scroll container supplies accessibility and keyboard navigation while shared
 * Slint widgets render the original typography and transport symbols. */
final class LabJourneyPanel extends LinearLayout {
    private final LabRouter.Route route;
    private final boolean dark;
    private final boolean scheduled;
    private final LabWidgets widgets;
    private final int ink,muted,card,control,selected,onSelected;
    private final Consumer<LatLng> focus;
    private final LinearLayout entries;
    private final Disclosure detailButton;
    private final Set<Integer> open=new HashSet<>();
    private final Map<Integer,TextView> intervals=new HashMap<>();
    private final Map<Integer,Double> loaded=new HashMap<>();
    private final Map<Integer,LabJourneyHeadway.RequestTask> requests=new HashMap<>();
    private final List<StopRow> stopRows=new ArrayList<>();
    private record StopRow(int leg,int index,LinearLayout row,StopMarker marker,Button button){}
    private int focusedLeg=-1,focusedIndex=-1;
    private boolean expanded;
    private Runnable onExpand=()->{};
    void onExpand(Runnable action){onExpand=action;}

    LabJourneyPanel(Context context,LabRouter.Route route,boolean dark,Consumer<LatLng> focus,LabJourneyPanel prior){
        super(context);
        this.route=route;this.dark=dark;this.focus=focus;
        scheduled=route.description().contains("По расписанию");
        widgets=LabWidgets.from(context);
        MaterialPalette colors=MaterialPalette.of(dark);
        ink=colors.ink;muted=colors.muted;
        card=colors.surface;control=colors.high;selected=colors.selected;onSelected=colors.onSelected;
        setOrientation(VERTICAL);
        if(prior!=null&&route.equals(prior.route)){
            expanded=prior.expanded;open.addAll(prior.open);loaded.putAll(prior.loaded);
            focusedLeg=prior.focusedLeg;focusedIndex=prior.focusedIndex;
        }
        entries=new LinearLayout(context);entries.setOrientation(VERTICAL);
        detailButton=new Disclosure("",muted,control);
        detailButton.setOnClickListener(v->setExpanded(!expanded));
        LinearLayout.LayoutParams header=new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT,
            dp(Math.max(48,38*getResources().getConfiguration().fontScale)));
        header.bottomMargin=dp(6);
        addView(detailButton,header);
        addView(entries,new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
        redraw(false);
    }
    boolean isFor(LabRouter.Route candidate,boolean night){return route.equals(candidate)&&dark==night;}
    boolean hasBoarding(){return route.legs().stream().anyMatch(LabJourneyDetails.Leg::transit);}
    boolean isExpanded(){return expanded;}
    void setExpanded(boolean value){
        if(expanded==value)return;
        expanded=value;
        redraw(true);
        if(expanded)onExpand.run();
    }
    // A guidance panel can provide its own disclosure and show the same itinerary.
    void showSummaryControl(boolean show){detailButton.setVisibility(show?VISIBLE:GONE);}
    private void redraw(boolean animate){
        detailButton.setTitle(expanded?"Свернуть этапы":"Этапы маршрута");
        detailButton.setOpen(expanded);
        entries.animate().cancel();
        entries.setAlpha(1);
        entries.setTranslationY(0);
        entries.removeAllViews();
        intervals.clear();stopRows.clear();
        List<LabJourneyDetails.Leg> legs=route.legs();
        List<Integer> shown=new ArrayList<>();
        for(int i=0;i<legs.size();i++)
            if(expanded||(scheduled&&legs.get(i).transit()))shown.add(i);
        double approach=0;
        int rideIndex=0;
        for(int i=0;i<legs.size();i++){
            LabJourneyDetails.Leg leg=legs.get(i);
            int position=shown.indexOf(i);
            if(position>=0){
                LinearLayout.LayoutParams bounds=new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT);
                bounds.bottomMargin=dp(2);
                entries.addView(row(i,leg,approach,rideIndex,position==0,position==shown.size()-1),bounds);
            }
            if(leg.transit()){rideIndex++;approach=0;}
            else if(Double.isFinite(leg.seconds())&&leg.seconds()>0)approach+=leg.seconds();
        }
        if(isAttachedToWindow())loadIntervals();
        if(animate&&ValueAnimator.areAnimatorsEnabled()){
            entries.setAlpha(.65f);
            entries.animate().alpha(1).setDuration(200).setInterpolator(MaterialMotion.EFFECTS).start();
        }
    }
    private View row(int index,LabJourneyDetails.Leg leg,double approach,int rideIndex,boolean first,boolean last){
        LinearLayout shell=new LinearLayout(getContext());
        shell.setGravity(Gravity.TOP);shell.setOrientation(HORIZONTAL);
        shell.setPadding(dp(12),dp(12),dp(12),dp(12));
        GradientDrawable background=surface(card,4);
        float top=dp(first?16:4),bottom=dp(last?16:4);
        background.setCornerRadii(new float[]{top,top,top,top,bottom,bottom,bottom,bottom});shell.setBackground(background);
        TextView symbol=text("",14,true,ink);
        int color=tint(leg);
        int tint=ColorUtils.blendARGB(color,dark?Color.WHITE:0xff0f182a,dark?.28f:.22f);
        symbol.setBackground(surface(ColorUtils.blendARGB(card,color,.13f),22));
        symbol.setPadding(dp(8),0,0,0);
        symbol.setGravity(Gravity.CENTER_VERTICAL);
        widgets.icon(symbol,LabTimeline.mark(leg.mode()),tint,dp(24));
        symbol.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams badge=new LinearLayout.LayoutParams(dp(40),dp(40));badge.rightMargin=dp(12);
        shell.addView(symbol,badge);

        LinearLayout copy=new LinearLayout(getContext());copy.setOrientation(VERTICAL);
        shell.addView(copy,new LinearLayout.LayoutParams(0,LayoutParams.WRAP_CONTENT,1f));
        LinearLayout header=new LinearLayout(getContext());header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(text(leg.title(),15,true,ink),new LinearLayout.LayoutParams(0,LayoutParams.WRAP_CONTENT,1));
        TextView duration=text(LabJourneyDetails.duration(leg.seconds()),13,true,muted);
        duration.setSingleLine();duration.setPadding(dp(8),0,0,0);header.addView(duration);
        copy.addView(header,new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
        if(!leg.stops().isEmpty()){
            String path=leg.stops().get(0).displayName();
            if(expanded&&leg.stops().size()>1)path+=" → "+leg.stops().get(leg.stops().size()-1).displayName();
            line(copy,path,13,false,muted);
        }
        if(expanded&&Double.isFinite(leg.metres())&&leg.metres()>0)
            line(copy,LabJourneyDetails.distance(leg.metres()),12,false,muted);
        if(leg.transit()){
            if(approach>0&&leg.boardingTime()>=0&&Double.isFinite(leg.waitSeconds())&&leg.waitSeconds()>=0){
                long atStop=leg.boardingTime()-Math.round(leg.waitSeconds()*1000);
                if(atStop>=0){
                    String at=LabJourneyDetails.clock(atStop);
                    String text=expanded?"На остановке в "+at:
                        (rideIndex==0?"Пешком ":"Переход ")+LabJourneyDetails.duration(approach)+" · на остановке в "+at;
                    line(copy,text,12,false,muted);
                }
            }
            line(copy,LabJourneyDetails.boarding(leg),13,false,ink);
            if(leg.canLoadHeadway()&&rideIndex<6){
                TextView interval=line(copy,loaded.containsKey(index)?LabJourneyDetails.interval(loaded.get(index)):
                    "Интервал уточняется…",13,false,muted);
                intervals.put(index,interval);
            }else if(Double.isFinite(leg.headwaySeconds())&&leg.headwaySeconds()>0){
                line(copy,LabJourneyDetails.interval(leg.headwaySeconds()),13,false,muted);
            }else if(scheduled&&!"metro".equals(leg.mode())&&!"subway".equals(leg.mode())){
                line(copy,LabJourneyDetails.interval(leg.headwaySeconds()),13,false,muted);
            }
            if(leg.stops().size()>1){
                boolean isOpen=open.contains(index);
                String stopName=leg.mode().equals("metro")||leg.mode().equals("subway")?"Станции":"Остановки";
                Disclosure toggle=new Disclosure(stopName+" · "+leg.stops().size(),
                    onSelected,Color.TRANSPARENT);
                toggle.setOpen(isOpen);
                copy.addView(toggle,new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT,dp(48)));
                LinearLayout rows=new LinearLayout(getContext());rows.setOrientation(VERTICAL);
                copy.addView(rows);
                if(isOpen)populateStops(rows,index,leg);
                toggle.setOnClickListener(v->{
                    if(open.remove(index)){
                        rows.removeAllViews();
                        stopRows.removeIf(stop->stop.leg==index);
                        if(focusedLeg==index)focusedLeg=focusedIndex=-1;
                    }else{
                        open.add(index);populateStops(rows,index,leg);
                        onExpand.run();
                        if(ValueAnimator.areAnimatorsEnabled()){
                            rows.animate().cancel();
                            rows.setAlpha(.4f);
                            rows.animate().alpha(1).setDuration(200).setInterpolator(MaterialMotion.EFFECTS).start();
                        }
                    }
                    toggle.setOpen(open.contains(index));
                });
            }
        }
        return shell;
    }
    private void populateStops(LinearLayout rows,int legIndex,LabJourneyDetails.Leg leg){
        int color=tint(leg);
        for(int i=0;i<leg.stops().size();i++){
            int position=i;
            boolean first=i==0,last=i==leg.stops().size()-1;
            LabJourneyDetails.Stop stop=leg.stops().get(i);
            LinearLayout row=new LinearLayout(getContext());row.setGravity(Gravity.CENTER_VERTICAL);
            StopMarker marker=new StopMarker(color,first,last);
            row.addView(marker,new LinearLayout.LayoutParams(dp(18),LayoutParams.MATCH_PARENT));

            Button item=button(stop.displayName(),ink,Color.TRANSPARENT);
            item.setTypeface(Typeface.DEFAULT);item.setSingleLine(false);item.setTextSize(14);
            item.setMinHeight(dp(48));item.setMinimumHeight(dp(48));
            item.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            boolean chosen=focusedLeg==legIndex&&focusedIndex==i;
            item.setSelected(chosen);
            marker.setSelected(chosen);
            if(chosen){row.setBackground(surface(selected,12));item.setTextColor(onSelected);}
            item.setOnClickListener(v->{
                focusedLeg=legIndex;focusedIndex=position;
                for(StopRow candidate:stopRows){
                    boolean selected=candidate.leg==focusedLeg&&candidate.index==focusedIndex;
                    candidate.button.setSelected(selected);
                    candidate.marker.setSelected(selected);
                    candidate.row.setBackground(surface(selected?this.selected:Color.TRANSPARENT,12));
                    candidate.button.setTextColor(selected?onSelected:ink);
                }
                focus.accept(new LatLng(stop.lat(),stop.lon()));
            });
            row.addView(item,new LinearLayout.LayoutParams(0,LayoutParams.WRAP_CONTENT,1));
            stopRows.add(new StopRow(legIndex,i,row,marker,item));
            rows.addView(row,new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
        }
    }

    /** The first and last line caps use the actual measured row midpoint.
     * A wrapped stop name can be taller than the normal 48dp row. */
    private final class StopMarker extends View {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int color;
        private final boolean first,last;
        StopMarker(int color,boolean first,boolean last){
            super(LabJourneyPanel.this.getContext());
            this.color=color;this.first=first;this.last=last;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        @Override public void setSelected(boolean selected){
            if(selected==isSelected())return;
            super.setSelected(selected);
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas){
            float x=getWidth()/2f,y=getHeight()/2f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(ColorUtils.blendARGB(card,color,.55f));
            if(!first||!last)canvas.drawRect(x-dp(1),first?y:0,x+dp(1),last?y:getHeight(),paint);
            paint.setColor(first||last?color:isSelected()?selected:card);
            canvas.drawCircle(x,y,dp(5),paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(color);paint.setStrokeWidth(dp(2));
            canvas.drawCircle(x,y,dp(5)-dp(1),paint);
            paint.setStyle(Paint.Style.FILL);
        }
    }

    private final class Disclosure extends LinearLayout {
        private final TextView caption,arrow;
        private final int color;
        Disclosure(String title,int color,int fill){
            super(LabJourneyPanel.this.getContext());this.color=color;
            setOrientation(HORIZONTAL);setGravity(Gravity.CENTER_VERTICAL);setPadding(dp(12),0,dp(12),0);
            setBackground(new RippleDrawable(ColorStateList.valueOf(dark?0x26ffffff:0x19000000),surface(fill,16),null));
            setFocusable(true);setClickable(true);setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            caption=text(title,14,true,color);caption.setSingleLine(true);
            caption.setEllipsize(android.text.TextUtils.TruncateAt.END);caption.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(caption,new LinearLayout.LayoutParams(0,LayoutParams.WRAP_CONTENT,1));
            arrow=text("",14,true,color);arrow.setGravity(Gravity.CENTER);
            arrow.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(arrow,new LinearLayout.LayoutParams(dp(20),dp(20)));
            setTitle(title);setOpen(false);
        }
        void setTitle(String title){caption.setText(title);setContentDescription(title);}
        void setOpen(boolean open){
            setSelected(open);
            widgets.icon(arrow,"DOWN",color,dp(20));
            arrow.animate().cancel();
            if(isAttachedToWindow()&&ValueAnimator.areAnimatorsEnabled()){
                arrow.animate().rotation(open?180:0).setDuration(300).setInterpolator(MaterialMotion.FAST_SPATIAL).start();
            }else arrow.setRotation(open?180:0);
        }
    }
    private void loadIntervals(){
        for(int index:intervals.keySet()){
            if(loaded.containsKey(index)||requests.containsKey(index))continue;
            LabJourneyDetails.Leg leg=route.legs().get(index);
            if(Double.isFinite(leg.headwaySeconds())&&leg.headwaySeconds()>0){
                loaded.put(index,leg.headwaySeconds());intervals.get(index).setText(LabJourneyDetails.interval(leg.headwaySeconds()));
                continue;
            }
            requests.put(index,LabJourneyHeadway.load(leg,value->{
                requests.remove(index);loaded.put(index,value);
                TextView current=intervals.get(index);
                if(current!=null)current.setText(LabJourneyDetails.interval(value));
            }));
        }
    }
    @Override protected void onAttachedToWindow(){super.onAttachedToWindow();loadIntervals();}
    @Override protected void onDetachedFromWindow(){
        requests.values().forEach(LabJourneyHeadway.RequestTask::cancel);
        requests.clear();super.onDetachedFromWindow();
    }
    private int tint(LabJourneyDetails.Leg leg){
        if("walk".equals(leg.mode())||"transfer".equals(leg.mode()))return 0xff198452;
        if("bike".equals(leg.mode())||"bicycle".equals(leg.mode()))return 0xff117970;
        try{return Color.parseColor(leg.color());}catch(IllegalArgumentException invalid){return 0xff737e92;}
    }
    private TextView text(String value,int size,boolean medium,int color){
        TextView text=widgets.text(getContext());
        text.setText(value);text.setTextSize(size);text.setTextColor(color);text.setIncludeFontPadding(false);
        text.setTypeface(Typeface.create(medium?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        return text;
    }
    private TextView line(LinearLayout parent,String value,int size,boolean medium,int color){
        TextView text=text(value,size,medium,color);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT);
        lp.topMargin=dp(4);parent.addView(text,lp);
        return text;
    }
    private Button button(String value,int color,int fill){
        Button button=widgets.button(getContext());
        button.setText(value);button.setTextSize(13);button.setTextColor(color);button.setAllCaps(false);
        button.setPadding(dp(8),dp(4),dp(8),dp(4));
        button.setCompoundDrawablePadding(dp(6));button.setElevation(0);button.setStateListAnimator(null);
        button.setMinHeight(0);button.setMinimumHeight(0);button.setMinWidth(0);button.setMinimumWidth(0);
        button.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(dark?0x26ffffff:0x19000000),surface(fill,12),null));
        return button;
    }
    private GradientDrawable surface(int color,int radius){
        GradientDrawable surface=new GradientDrawable();surface.setColor(color);surface.setCornerRadius(dp(radius));return surface;
    }
    private int dp(float size){return Math.round(size*getResources().getDisplayMetrics().density);}
}
