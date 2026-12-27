package app.sloi.map;

import android.app.Activity;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static app.sloi.map.NativePlacesStore.object;

/** A Slint card at a geographic position with its own scroll stream. */
final class SlintMapPopup {
    record Action(String label,String mark,int tint,Runnable command,boolean primary,boolean active,String description,boolean enabled){
        Action(String label,String mark,int tint,Runnable command,boolean primary,boolean active,String description){
            this(label,mark,tint,command,primary,active,description,true);
        }
        Action(String label,String mark,int tint,Runnable command){
            this(label,mark,tint,command,false,false,label);
        }
        Action(String label,String mark,int tint,Runnable command,boolean primary){
            this(label,mark,tint,command,primary,false,label);
        }
    }

    private record Model(String name,String mark,int tint,String detail,String status,
                         List<Action> actions,List<Action> entries,boolean chips,List<Action> footer){}

    private final Activity host;
    private final FrameLayout root;
    private final boolean dark;
    private final int preferredWidthDp;
    private final Supplier<LatLng> point;
    private final MapLibreMap map;
    private final Runnable closed,fallback;
    private final SlintScene scene;
    private final List<Runnable> commands=new ArrayList<>();
    private Runnable detached=()->{};
    private boolean attachedOnce,fallingBack,pressActive,blockedRelease;
    private long downTime;
    private String bodyKey="",serialized="";
    private int revision;
    private Model model;
    private int width,height;
    private float density,font;
    private final android.view.ViewTreeObserver.OnGlobalLayoutListener changed=this::refreshIfResized;

    static SlintMapPopup create(Activity host,boolean dark,Supplier<LatLng> point,MapLibreMap map,
                                Runnable closed,Runnable fallback){
        return create(host,dark,point,map,closed,fallback,300);
    }

    static SlintMapPopup create(Activity host,boolean dark,Supplier<LatLng> point,MapLibreMap map,
                                Runnable closed,Runnable fallback,int preferredWidthDp){
        if(host.isFinishing()||host.isDestroyed()||!SlintRender.available(host)
            || !(host.findViewById(android.R.id.content) instanceof FrameLayout root)
            ||root.getWidth()<=0||root.getHeight()<=0)return null;
        SlintMapPopup popup=new SlintMapPopup(host,root,dark,point,map,closed,fallback,preferredWidthDp);
        return popup.scene==null?null:popup;
    }

    private SlintMapPopup(Activity host,FrameLayout root,boolean dark,Supplier<LatLng> point,
                           MapLibreMap map,Runnable closed,Runnable fallback,int preferredWidthDp){
        this.preferredWidthDp=preferredWidthDp;
        this.host=host;
        this.root=root;
        this.dark=dark;
        this.point=point;
        this.map=map;
        this.closed=closed;
        this.fallback=fallback;
        scene=SlintScene.create(host,SlintScene.POPUP,this::choose,this::useFallback);
        if(scene!=null)scene.setOnTouchListener((view,event)->{
            switch(event.getActionMasked()){
                case MotionEvent.ACTION_DOWN -> {
                    pressActive=true;
                    blockedRelease=false;
                    downTime=event.getDownTime();
                }
                case MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> {
                    pressActive=false;
                    if(blockedRelease){
                        blockedRelease=false;
                        return true;
                    }
                }
                default -> { }
            }
            return blockedRelease;
        });
        if(scene!=null)scene.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View view){
                attachedOnce=true;
                root.getViewTreeObserver().addOnGlobalLayoutListener(changed);
            }
            @Override public void onViewDetachedFromWindow(View view){
                if(root.getViewTreeObserver().isAlive())root.getViewTreeObserver().removeOnGlobalLayoutListener(changed);
                scene.removeCallbacks(relayout);
                if(!fallingBack)detached.run();
            }
        });
    }

    void onDismiss(Runnable callback){detached=callback;}
    boolean isShowing(){return SlintPointCard.isShowing(host,scene);}
    void dismiss(){SlintPointCard.dismiss(host,scene);}
    void reposition(){SlintPointCard.repositionStop(scene);}

    void update(String name,String mark,int tint,String detail,String status,List<Action> actions,
                List<Action> entries,boolean chips,List<Action> footer){
        if(attachedOnce&&!isShowing())return;
        cancelPress();
        model=new Model(name,mark,tint,detail,status,List.copyOf(actions),List.copyOf(entries),chips,List.copyOf(footer));
        render();
    }

    private void cancelPress(){
        if(!pressActive)return;
        MotionEvent cancel=MotionEvent.obtain(downTime,android.os.SystemClock.uptimeMillis(),
            MotionEvent.ACTION_CANCEL,0,0,0);
        try{scene.onTouchEvent(cancel);}finally{cancel.recycle();}
        pressActive=false;
        blockedRelease=true;
    }

    private void choose(int id){
        if(!isShowing()||blockedRelease)return;
        if(id==1){SlintPointCard.back(host);return;}
        if(id>=2&&id-2<commands.size()){
            Runnable action=commands.get(id-2);
            if(action!=null)action.run();
        }
    }

    private void useFallback(){
        if(!isShowing())return;
        fallingBack=true;
        dismiss();
        fallingBack=false;
        fallback.run();
    }

    private void refreshIfResized(){
        if(model==null||!isShowing())return;
        Rect room=SlintPointCard.popupRoom(host,root);
        int wanted=Math.min(Math.round(preferredWidthDp*host.getResources().getDisplayMetrics().density),
            Math.min(room.width(),Math.round(root.getWidth()*.9f)));
        int limit=room.height();
        if(width!=wanted||lastRoomHeight!=limit||
            density!=host.getResources().getDisplayMetrics().density||
            font!=host.getResources().getConfiguration().fontScale){
            // Layout changes can arrive during a parent measurement.
            scene.removeCallbacks(relayout);
            scene.post(relayout);
        }
    }
    private final Runnable relayout=()->{if(isShowing())render();};
    private int lastRoomHeight;
    private int maxHeightDp;
    void limitHeight(int dp) {maxHeightDp=dp;}

    private void render(){
        density=host.getResources().getDisplayMetrics().density;
        font=host.getResources().getConfiguration().fontScale;
        Rect room=SlintPointCard.popupRoom(host,root);
        width=Math.min(Math.round(preferredWidthDp*density),Math.min(room.width(),Math.round(root.getWidth()*.9f)));
        lastRoomHeight=room.height();
        if(width<=0||lastRoomHeight<=0)return;
        float full=Math.max(1,width/density-32);
        float headingWidth=Math.max(1,width/density-72-(model.mark.isEmpty()?0:40));
        float header=Math.max(48,textHeight(model.name,headingWidth,18,500,4)+8);
        Layout layout=new Layout(full);
        if(!model.detail.isEmpty())layout.text(model.detail,model.mark.isEmpty()?0:5);
        layout.controls(model.actions);
        if(!model.status.isEmpty())layout.text(model.status,0);
        if(model.chips)layout.chips(model.entries);else layout.list(model.entries);
        layout.buttons(model.footer,lastRoomHeight/density-header-24-layout.y);

        float natural=header+24+layout.y;
        if(maxHeightDp>0)natural=Math.min(natural,maxHeightDp*Math.max(1,font));
        height=Math.min(lastRoomHeight,Math.round(natural*density));
        // With a large system font, keep enough title and close visible and
        // expose the remainder of the panel as a scrollable region.
        float visibleHeader=Math.min(header,Math.max(48,height/density-72));
        // Reset the scroll only for a new set of rows, and preserve the viewport
        // while the position's age or status changes.
        String key=contentKey(model);
        if(!bodyKey.equals(key)){
            bodyKey=key;
            revision++;
        }
        JSONObject data=object("name",model.name,"mark",model.mark,"tint",model.tint,
            "headingHeight",visibleHeader,"contentHeight",layout.y,"rows",layout.rows,"revision",revision);
        String wire=data.toString();
        ViewGroup.LayoutParams params=scene.getLayoutParams();
        boolean resized=params==null||params.width!=width||params.height!=height;
        if(resized||!serialized.equals(wire))cancelPress();
        serialized=wire;
        commands.clear();
        commands.addAll(layout.actions);
        if(params==null||params.width!=width||params.height!=height){
            scene.setLayoutParams(new FrameLayout.LayoutParams(width,height));
            if(scene.getParent() instanceof FrameLayout anchor){
                ViewGroup.LayoutParams anchorParams=anchor.getLayoutParams();
                if(anchorParams!=null&&anchorParams.width!=width){
                    anchorParams.width=width;
                    anchor.setLayoutParams(anchorParams);
                }
            }
        }
        scene.update(wire,dark);
        if(!attachedOnce){
            if(!SlintPointCard.showStop(host,scene,dark,point,map,closed)){
                fallingBack=true;
                fallback.run();
            }
        }else reposition();
    }

    private static String contentKey(Model model){
        StringBuilder key=new StringBuilder(model.name).append('|').append(model.chips);
        for(List<Action> group:List.of(model.actions,model.entries,model.footer)){
            key.append('|');
            for(Action action:group)key.append(action.mark).append(':').append(action.label)
                .append(':').append(action.description).append(';');
        }
        return key.toString();
    }

    private float measured(String value,float size,int weight){
        TextPaint paint=new TextPaint();
        paint.setTextSize(size*density*font);
        paint.setTypeface(Typeface.create(weight>=500?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        return paint.measureText(value)/density;
    }

    private float textHeight(String value,float width,float size,int weight,int limit){
        TextPaint paint=new TextPaint();
        paint.setTextSize(size*density*font);
        paint.setTypeface(Typeface.create(weight>=500?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        android.text.StaticLayout text=android.text.StaticLayout.Builder.obtain(value,0,value.length(),paint,
            Math.max(1,Math.round((width-4)*density))).setIncludePad(false).setMaxLines(limit).build();
        // Font metrics and rounding differ slightly between StaticLayout and
        // Slint. Keep a full line box for every baseline, including explicit
        // newlines in the vehicle timestamp, to avoid eliding the last one.
        return (float)Math.ceil(Math.max(text.getHeight()/density,
                size*font*1.45f*Math.max(1,text.getLineCount())));
    }

    private final class Layout {
        final JSONArray rows=new JSONArray();
        final List<Runnable> actions=new ArrayList<>();
        final float full;
        float y;
        Layout(float full){this.full=full;}
        void text(String value,int style){
            float h=textHeight(value,full,style==6?12:14,style==0?400:500,48);
            rows.put(object("label",value,"mark","","style",style,"left",0,"top",y,"extent",full,"height",h));
            y+=h+6;
        }
        void put(Action item,int style,float left,float width,float height,boolean first,boolean last){
            int id=actions.size()+2;
            actions.add(item.enabled?item.command:null);
            rows.put(object("label",item.label,"mark",item.mark,"tint",item.tint,"command",id,"style",style,
                "primary",item.primary,"active",item.active,"enabled",item.enabled,"first",first,"last",last,
                "left",left,"top",y,"extent",width,"height",height));
        }
        float buttonHeight(Action item,float width){
            float caption=Math.max(1,width-16-(item.mark.isEmpty()?0:28));
            return Math.max(item.primary?56:48,textHeight(item.label,caption,14,500,6)+20);
        }
        void controls(List<Action> items){
            if(items.isEmpty())return;
            float icons=0;
            int text=0;
            float widest=0;
            for(Action item:items){
                if(item.label.isEmpty())icons+=48;
                else{
                    text++;
                    widest=Math.max(widest,measured(item.label,14,500)+24+(item.mark.isEmpty()?0:28));
                }
            }
            float gap=4;
            float textWidth=text==0?0:(full-icons-gap*(items.size()-1))/text;
            if(text>0&&textWidth<widest){
                // Keep a compact row of icon actions even when the labelled
                // primary action must occupy its own row.
                float x=0;
                for(Action item:items){
                    if(item.label.isEmpty()){
                        if(x>0&&x+48>full){x=0;y+=52;}
                        put(item,1,x,Math.min(48,full),48,true,true);
                        x+=52;
                    }else{
                        if(x>0){x=0;y+=52;}
                        float h=buttonHeight(item,full);
                        put(item,1,0,full,h,true,true);
                        y+=h+4;
                    }
                }
                if(x>0)y+=52;
                y+=4;
                return;
            }
            float x=0;
            float h=text>0?56:48;
            for(Action item:items){
                float w=item.label.isEmpty()?48:textWidth;
                if(x>0&&x+w>full+.5f){x=0;y+=h+gap;}
                put(item,1,x,Math.min(w,full),h,true,true);
                x+=w+gap;
            }
            y+=h+8;
        }
        void chips(List<Action> items){
            if(items.isEmpty())return;
            float x=0,h=Math.max(48,18*font+24);
            for(Action item:items){
                float w=Math.min(full,Math.max(48,24+measured(item.label,14,500)+(item.mark.isEmpty()?0:26)));
                if(x>0&&x+w>full){x=0;y+=h+2;}
                put(item,3,x,w,h,true,true);
                x+=w+6;
            }
            y+=h+6;
        }
        void list(List<Action> items){
            for(int i=0;i<items.size();i++){
                Action item=items.get(i);
                // Station line actions and the entrance list are separate
                // groups. Each row has a trailing chevron and its own target.
                boolean entrance=item.mark.equals("METROTAB");
                boolean first=i==0||entrance!=items.get(i-1).mark.equals("METROTAB");
                boolean last=i==items.size()-1||entrance!=items.get(i+1).mark.equals("METROTAB");
                if(entrance&&first)text("Входы и выходы",6);
                float caption=Math.max(1,full-36-(item.mark.isEmpty()?12:48));
                float h=Math.max(48,textHeight(item.label,caption,14,400,8)+16);
                put(item,2,0,full,h,first,last);
                y+=h+(last?8:2);
            }
        }
        void buttons(List<Action> items,float room){
            if(items.isEmpty())return;
            float needed=4*(items.size()-1);
            float[] heights=new float[items.size()];
            for(int i=0;i<items.size();i++){
                heights[i]=buttonHeight(items.get(i),full);
                needed+=heights[i];
            }
            for(int i=0;i<items.size();i++){
                Action item=items.get(i);
                // A short vehicle popup can switch the primary action from
                // medium to small without clipping or shrinking its tap area.
                float h=heights[i];
                if(needed>room && item.primary && h==56) {
                    float caption=Math.max(1,full-16-(item.mark.isEmpty()?0:28));
                    h=Math.max(48,textHeight(item.label,caption,14,500,6)+16);
                }
                if(i>0)y+=4;
                put(item,4,0,full,h,true,true);
                y+=h;
            }
        }
    }
}
