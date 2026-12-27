package app.sloi.map;

import android.app.Activity;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.text.TextPaint;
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
    record Action(String label,String mark,int tint,Runnable command,boolean primary,boolean active,String description){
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
    private boolean attachedOnce,fallingBack;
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
        model=new Model(name,mark,tint,detail,status,List.copyOf(actions),List.copyOf(entries),chips,List.copyOf(footer));
        render();
    }

    private void choose(int id){
        if(!isShowing())return;
        if(id==1){SlintPointCard.back(host);return;}
        if(id>=2&&id-2<commands.size())commands.get(id-2).run();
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
        float full=Math.max(1,width/density-24);
        float headingWidth=Math.max(1,width/density-50-(model.mark.isEmpty()?0:41));
        float header=Math.max(36,textHeight(model.name,headingWidth,16,600,4)+4);
        Layout layout=new Layout(full);
        commands.clear();
        if(!model.detail.isEmpty())layout.text(model.detail,model.mark.isEmpty()?0:5);
        layout.controls(model.actions);
        if(!model.status.isEmpty())layout.text(model.status,0);
        if(model.chips)layout.chips(model.entries);else layout.rows(model.entries,2);
        layout.rows(model.footer,4);

        float natural=header+24+layout.y;
        if(maxHeightDp>0)natural=Math.min(natural,maxHeightDp*Math.max(1,font));
        height=Math.min(lastRoomHeight,Math.round(natural*density));
        // With a large system font, keep enough title and close visible and
        // expose the remainder of the panel as a scrollable region.
        float visibleHeader=Math.min(header,Math.max(36,height/density-72));
        JSONObject data=object("name",model.name,"mark",model.mark,"tint",model.tint,
            "headingHeight",visibleHeader,"contentHeight",layout.y,"rows",layout.rows);
        ViewGroup.LayoutParams params=scene.getLayoutParams();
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
        scene.update(data.toString(),dark);
        if(!attachedOnce){
            if(!SlintPointCard.showStop(host,scene,dark,point,map,closed)){
                fallingBack=true;
                fallback.run();
            }
        }else reposition();
    }

    private float measured(String value,float size,int weight){
        TextPaint paint=new TextPaint();
        paint.setTextSize(size*density*font);
        paint.setTypeface(Typeface.create(weight>=600?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        return paint.measureText(value)/density;
    }

    private float textHeight(String value,float width,float size,int weight,int limit){
        TextPaint paint=new TextPaint();
        paint.setTextSize(size*density*font);
        paint.setTypeface(Typeface.create(weight>=600?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        android.text.StaticLayout text=android.text.StaticLayout.Builder.obtain(value,0,value.length(),paint,
            Math.max(1,Math.round(width*density))).setIncludePad(false).setMaxLines(limit).build();
        return Math.max(size*font,Math.min(text.getHeight()/density,size*font*1.4f*limit));
    }

    private final class Layout {
        final JSONArray rows=new JSONArray();
        final float full;
        float y;
        Layout(float full){this.full=full;}
        void text(String value,int style){
            float h=textHeight(value,full,style==5?14:13,style==5?550:400,48);
            rows.put(object("label",value,"mark","","style",style,"left",0,"top",y,"extent",full,"height",h));
            y+=h+6;
        }
        void put(Action item,int style,float left,float width,float height){
            int id=commands.size()+2;
            commands.add(item.command);
            rows.put(object("label",item.label,"mark",item.mark,"tint",item.tint,"command",id,"style",style,
                "primary",item.primary,"active",item.active,"left",left,"top",y,"extent",width,"height",height));
        }
        void controls(List<Action> items){
            if(items.isEmpty())return;
            // Group text actions as in the place card. Each icon-only action
            // keeps a 44dp touch target. At narrow widths use a second row.
            float reserved=0;
            int text=0;
            for(Action a:items)if(a.label.isEmpty())reserved+=44;else text++;
            float gap=5;
            float textWidth=text==0?0:(full-reserved-gap*(items.size()-1))/text;
            if(text>0&&textWidth<70){
                rows(items,1);
                return;
            }
            float x=0;
            float h=Math.max(44,18*font+20);
            for(Action a:items){
                float w=a.label.isEmpty()?44:textWidth;
                if(x+w>full+.5f){x=0;y+=h+gap;}
                put(a,1,x,w,h);
                x+=w+gap;
            }
            y+=h+8;
        }
        void chips(List<Action> items){
            if(items.isEmpty())return;
            float x=0,h=Math.max(36,18*font+12);
            for(Action a:items){
                float w=Math.min(full,Math.max(44,14+measured(a.label,14,600)+(a.mark.isEmpty()?0:23)));
                if(x>0&&x+w>full){x=0;y+=h+6;}
                put(a,3,x,w,h);
                x+=w+6;
            }
            y+=h+6;
        }
        void rows(List<Action> items,int style){
            for(Action a:items){
                float w=a.mark.isEmpty()?full-16:full-42;
                float h=Math.max(44,textHeight(a.label,w,14,500,3)+16);
                put(a,style,0,full,h);
                y+=h+4;
            }
        }
    }
}
