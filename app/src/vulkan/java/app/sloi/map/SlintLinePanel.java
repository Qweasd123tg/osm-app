package app.sloi.map;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.view.View;
import android.widget.FrameLayout;

import org.json.JSONArray;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

import static app.sloi.map.NativePlacesStore.object;

/** Selected line, separate from the live vehicle popup. Switching direction
 * keeps one Slint tree and restores the corresponding stop list offset. */
final class SlintLinePanel extends FrameLayout implements LabWidgets.LinePanel {
    private final SlintScene scene;
    private final BiConsumer<Integer,Integer> switchDirection;
    private final IntConsumer chooseStop;
    private final TextPaint paint=new TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private int positionVersion;
    private int maximum, lastWidth, header, content, offset, direction, selected=-1, color;
    private boolean dark, reveal, rebuild=true;
    private List<LabTransit.Direction> directions=List.of();
    private List<LabTransit.Stop> stops=List.of();
    private JSONArray rows, headings;

    static LabWidgets.LinePanel create(Context context, BiConsumer<Integer,Integer> switchDirection,
                                       IntConsumer chooseStop, Runnable failed) {
        if(!SlintRender.available(context))return null;
        SlintLinePanel panel=new SlintLinePanel(context,switchDirection,chooseStop,failed);
        return panel.scene==null?null:panel;
    }

    private SlintLinePanel(Context context, BiConsumer<Integer,Integer> switchDirection,
                           IntConsumer chooseStop,Runnable failed) {
        super(context);
        density=getResources().getDisplayMetrics().density;
        this.switchDirection=switchDirection;
        this.chooseStop=chooseStop;
        scene=SlintScene.create(context,SlintScene.LINE,this::choose,failed);
        if(scene!=null)addView(scene,new LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT));
    }

    private void choose(int command) {
        int tab=command>>>16;
        if(tab==0x7fff) {
            offset=command&0xffff;
        } else if(tab>0 && tab<=directions.size()){
            if(tab-1!=direction)switchDirection.accept(tab-1,Math.round((command&0xffff)*density));
        } else if(command>0 && command<=stops.size()){
            selected=command-1;
            chooseStop.accept(selected);
        }
    }

    @Override public View view(){return this;}
    @Override public int scrollPosition(){return Math.round(offset*density);}
    @Override public void heightLimit(int pixels){maximum=pixels;}

    @Override public void display(List<LabTransit.Direction> directions, int direction, List<LabTransit.Stop> stops,
                                  int selected, int color, boolean dark, int scroll){
        if(positionVersion==0 || this.direction!=direction || !this.stops.equals(stops)) {
            offset=Math.round(scroll/density);
            positionVersion++;
        }
        this.directions=directions;
        this.direction=direction;
        this.stops=stops;
        this.selected=selected;
        this.color=color;
        this.dark=dark;
        reveal=false;
        rebuild=true;
        requestLayout();
    }

    @Override public void reveal(int index) {
        if(index<0||index>=stops.size())return;
        selected=index;
        positionVersion++;
        reveal=true;
        if(!rebuild)present();
    }

    private void present(){
        scene.update(object("directions",headings,"direction",direction,"color",color,"header",header,
                "stops",rows,"height",content,"current",selected,"reveal",reveal,"offset",offset,"positionVersion",positionVersion).toString(),dark);
    }

    /** Cache the measured lines until the width or the underlying stop list changes. */
    private void measureRows(int width) {
        float scale=getResources().getConfiguration().fontScale;
        headings=new JSONArray();
        header=0;
        paint.setTypeface(Typeface.DEFAULT);
        paint.setTextSize(13*scale*density);
        float room=Math.max(1,width/(float)directions.size()-34*density);
        for(LabTransit.Direction dir:directions){
            String terminal=LabTransit.displayName(dir.terminal())
                .replaceFirst("(?iu) *[(](?:посадки|высадки)[^)]*[)]$","").trim();
            int lines=paint.measureText(terminal)>room?2:1;
            header=Math.max(header,Math.max(64,Math.round(18+(20+18*lines)*scale)));
            headings.put(object("label",dir.id()==1?"Туда":"Обратно","terminal",terminal));
        }
        rows=new JSONArray();
        int y=0;
        int textWidth=Math.max(1,width-Math.round(64*density));
        paint.setTextSize(16*scale*density);
        // Allow space for the selected row's medium weight without changing
        // the rest of the list's vertical positions when it becomes active.
        paint.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        for(LabTransit.Stop stop:stops){
            String label=stop.displayName();
            int lines=1;
            if(paint.measureText(label)>textWidth){
                lines=android.text.StaticLayout.Builder.obtain(label,0,label.length(),paint,textWidth)
                    .setIncludePad(false).setMaxLines(3).build().getLineCount();
            }
            int height=Math.max(56,Math.round(18+22*lines*scale));
            rows.put(object("label",label,"top",y,"height",height));
            y+=height+2;
        }
        content=Math.max(0,y-2);
    }

    @Override protected void onMeasure(int w,int h) {
        int width=MeasureSpec.getSize(w);
        if(width>0 && (rebuild||lastWidth!=width)){
            lastWidth=width;
            rebuild=false;
            measureRows(width);
            present();
        }
        int height=Math.round((header+8+content)*density);
        if(maximum>0)height=Math.min(height,maximum);
        super.onMeasure(w,MeasureSpec.makeMeasureSpec(resolveSize(height,h),MeasureSpec.EXACTLY));
    }
}
