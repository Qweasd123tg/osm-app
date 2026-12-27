package app.sloi.map;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;

/**
 * Android is the window, focus, accessibility and IME host. The visible controls
 * share a Slint presenter; a view only requests a texture when its model changes.
 * No full-screen overlay or frame loop sits on top of the map.
 */
final class SlintRender {
    private static final int LABEL=0, BUTTON=1, SWITCH=2, SLIDER=3, SELECT=4, INPUT=5,
        ICON=6, SCALE=7, TIMELINE=8, MENU_ITEM=9;
    private static final int NIGHT=1, MEDIUM=2, CENTER=4, END=8, ACTIVE=16, MULTI=32, PRESSED=64;
    private static final int LIMIT=2_097_152;
    private static boolean loaded, broken;
    private static ByteBuffer buffer;
    private static SharedPreferences preferences;
    private static AccessibilityManager accessibility;

    private static native boolean draw(ByteBuffer buffer,int width,int height,float density,
        int role,int flags,float textSize,int ink,int accent,int fill,float radius,
        String icon,float iconSize,String text,String detail,float progress);
    private static native void dispose();
    private SlintRender() {}

    static boolean available(Context context) {
        if (!BuildConfig.SLOI_SLINT || broken) return false;
        if (preferences==null) {
            Context app=context.getApplicationContext();
            preferences=app.getSharedPreferences("vulkan-map",0);
            accessibility=app.getSystemService(AccessibilityManager.class);
        }
        if (!preferences.getBoolean("slint",true) || (accessibility!=null && accessibility.isTouchExplorationEnabled())
                || context.getResources().getConfiguration().fontScale>1.23f) return false;
        if (!loaded) {
            try { System.loadLibrary("sloi_ui"); loaded=true; }
            catch (LinkageError error) { broken=true; Log.w("SloiUI","Slint unavailable",error); }
        }
        return loaded;
    }
    static void trim() {
        buffer=null;
        if (loaded && !broken) {
            try { dispose(); } catch (LinkageError ignored) {}
        }
    }
    private static NativeMapActivity screen(Context context) {
        while (context instanceof ContextWrapper wrapper) {
            if (context instanceof NativeMapActivity a) return a;
            context=wrapper.getBaseContext();
        }
        return null;
    }
    private static boolean night(Context context) {
        NativeMapActivity a=screen(context);
        return a!=null && a.night();
    }
    private static int dp(Context context,float value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }
    private static int foreground(Context context) { return night(context)?0xffe5e9f1:0xff1e2531; }

    /** Equal fields imply an identical texture, even when Android invalidates a parent. */
    private record Model(int width,int height,float density,int role,int flags,float size,
                         int ink,int accent,int fill,float radius,String mark,int markSize,
                         String text,String detail,float progress) {}
    private static final class Texture {
        private Bitmap bitmap;
        private Model rendered;
        private String mark="";
        private int iconSize,iconColor;
        void reset() { bitmap=null; rendered=null; }
        boolean paint(View host,Canvas c,int x,int y,int width,int height,int role,int flags,float size,
                int ink,String copy,String detail,float value,int fill,float radius) {
            if (width<=0 || height<=0 || (long)width*height>LIMIT || !available(host.getContext())) return false;
            float d=host.getResources().getDisplayMetrics().density;
            if (night(host.getContext())) flags|=NIGHT;
            if (host.isPressed()) flags|=PRESSED;
            Model model=new Model(width,height,d,role,flags,size,ink,iconColor,fill,radius,mark,iconSize,
                copy,detail,value);
            if (!model.equals(rendered)) {
                int bytes=width*height*4;
                if (buffer==null || buffer.capacity()<bytes)
                    buffer=ByteBuffer.allocateDirect(Math.min(LIMIT*4,((bytes+65535)/65536)*65536));
                boolean ok;
                try {
                    buffer.clear();
                    ok=draw(buffer,width,height,d,role,flags,size,ink,iconColor,fill,radius,mark,iconSize,copy,detail,value);
                } catch(LinkageError failure) {
                    broken=true;
                    Log.w("SloiUI","Widget renderer unavailable",failure);
                    return false;
                }
                if (!ok) {
                    if (BuildConfig.DEBUG) Log.w("SloiUI","Control draw failed: "+role);
                    return false;
                }
                if (bitmap==null || bitmap.getWidth()!=width || bitmap.getHeight()!=height)
                    bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
                bitmap.setDensity(host.getResources().getDisplayMetrics().densityDpi);
                buffer.rewind();
                bitmap.copyPixelsFromBuffer(buffer);
                rendered=model;
            }
            c.drawBitmap(bitmap,x,y,null);
            return true;
        }
        boolean text(TextView host,Canvas c,boolean button) {
            String value=host.getText().toString();
            if (value.isEmpty() && mark.isEmpty()) return false;
            int gravity=Gravity.getAbsoluteGravity(host.getGravity(),host.getLayoutDirection());
            int flags=0;
            Typeface face=host.getTypeface();
            if (button || (face!=null && (face.isBold() || (Build.VERSION.SDK_INT>=28 && face.getWeight()>=500))))
                flags|=MEDIUM;
            switch (gravity & Gravity.HORIZONTAL_GRAVITY_MASK) {
                case Gravity.CENTER_HORIZONTAL -> flags|=CENTER;
                case Gravity.RIGHT -> flags|=END;
            }
            if (host.getMaxLines()!=1) flags|=MULTI;
            int x=value.isEmpty()?0:host.getPaddingLeft();
            int width=value.isEmpty()?host.getWidth():host.getWidth()-x-host.getPaddingRight();
            int y=value.isEmpty()?0:host.getPaddingTop();
            int h=value.isEmpty()?host.getHeight():host.getHeight()-y-host.getPaddingBottom();
            if (!value.isEmpty() && (gravity & Gravity.VERTICAL_GRAVITY_MASK)!=Gravity.CENTER_VERTICAL
                    && host.getLayout()!=null && host.getLayout().getHeight()>0) {
                int fit=Math.min(h,host.getLayout().getHeight()+dp(host.getContext(),2));
                if ((gravity & Gravity.VERTICAL_GRAVITY_MASK)==Gravity.BOTTOM) y+=h-fit;
                h=fit;
            }
            return paint(host,c,x+host.getScrollX(),y+host.getScrollY(),width,h,button?BUTTON:LABEL,
                flags,host.getTextSize(),host.getCurrentTextColor(),value,"",0,Color.TRANSPARENT,dp(host.getContext(),12));
        }
    }
    private interface Graphic { Texture texture(); }
    private static final class Label extends TextView implements Graphic {
        private final Texture layer=new Texture();
        public Texture texture() { return layer; }
        Label(Context context) { super(context); setTextColor(foreground(context)); }
        @Override protected void onDraw(Canvas c) { if (!layer.text(this,c,false)) super.onDraw(c); }
        @Override protected void onDetachedFromWindow(){layer.reset();super.onDetachedFromWindow();}
    }
    private static final class Action extends Button implements Graphic {
        private final Texture layer=new Texture();
        public Texture texture() { return layer; }
        Action(Context context) {
            super(context);
            setAllCaps(false);
            setTextColor(night(context)?0xffabc7ff:0xff2454ad);
            setMinHeight(dp(context,44));
            setMinWidth(0);
            setMinimumWidth(0);
            setStateListAnimator(null);
            setPadding(dp(context,12),dp(context,6),dp(context,12),dp(context,6));
            GradientDrawable bg=new GradientDrawable();
            bg.setCornerRadius(dp(context,18));
            bg.setColor(night(context)?0xff2c333f:0xffedf1f8);
            setBackground(bg);
        }
        @Override protected void onDraw(Canvas c) { if(!layer.text(this,c,true)) super.onDraw(c); }
        @Override protected void onDetachedFromWindow(){layer.reset();super.onDetachedFromWindow();}
    }
    static Button button(Context c){return new Action(c);}
    static TextView text(Context c){return new Label(c);}

    static void icon(TextView v,String name,int color,int size) {
        if (v instanceof Graphic paint) {
            Texture t=paint.texture();
            t.mark=name; t.iconColor=color; t.iconSize=size;
        }
        Drawable placeholder;
        String fallback=switch(name) {
            case "CITYBUS","TRAM","TROLLEY" -> "BUS";
            default -> name;
        };
        try {placeholder=new LabIcon(LabIcon.Kind.valueOf(fallback),size,color);}
        catch(IllegalArgumentException unknown) {placeholder=new AndroidGlyph(name,color);}
        // The Slint label starts 7 dp after the glyph. Android measures
        // WRAP_CONTENT using the compound drawable and its own font metrics.
        // Include that gap plus rounding room for medium-weight text.
        if (v.length()!=0) v.setCompoundDrawablePadding(
            Math.max(v.getCompoundDrawablePadding(),dp(v.getContext(),11)));
        placeholder.setBounds(0,0,size,size);
        v.setCompoundDrawables(placeholder,null,null,null);
        v.invalidate();
    }
    private static final class AndroidGlyph extends Drawable {
        private final android.graphics.Paint p=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final String mark;
        AndroidGlyph(String name,int color) {
            p.setColor(color);
            p.setTextAlign(android.graphics.Paint.Align.CENTER);
            mark=switch(name) {
                case "BACK"->"←"; case "HISTORY","CLOCK"->"◷"; case "HOME"->"⌂";
                case "MORE"->"⋮"; case "PLUS"->"+";case "MAP"->"▧"; case "METRO","METROTAB"->"M"; default->"◆";
            };
        }
        public void draw(Canvas canvas){
            p.setTextSize(getBounds().height());
            canvas.drawText(mark,getBounds().exactCenterX(),getBounds().exactCenterY()-(p.ascent()+p.descent())/2,p);
        }
        public int getOpacity(){return android.graphics.PixelFormat.TRANSLUCENT;}
        public void setColorFilter(android.graphics.ColorFilter f){p.setColorFilter(f);}
        public void setAlpha(int a){p.setAlpha(a);}
    }
    static CheckBox toggle(Context c) {
        return new CheckBox(c) {
            final Texture layer=new Texture();
            float progress;
            android.animation.ValueAnimator animator;
            {
                setButtonDrawable((Drawable)null);
                setBackground(null);
                setTextSize(15);
                setTextColor(foreground(c));
                setGravity(Gravity.CENTER_VERTICAL);
                setMinHeight(dp(c,44));
                setPadding(0,0,dp(c,54),0);
            }
            @Override public CharSequence getAccessibilityClassName(){return "android.widget.Switch";}
            @Override public void setChecked(boolean on){
                boolean previous=isChecked();
                super.setChecked(on);
                if (animator!=null) animator.cancel();
                if (previous==on || !isLaidOut()) {progress=on?1:0;return;}
                animator=android.animation.ValueAnimator.ofFloat(progress,on?1:0);
                animator.setDuration(155);
                animator.addUpdateListener(a->{progress=(float)a.getAnimatedValue();invalidate();});
                animator.start();
            }
            @Override protected void onDraw(Canvas canvas) {
                if (layer.paint(this,canvas,0,0,getWidth(),getHeight(),SWITCH,0,getTextSize(),getCurrentTextColor(),
                        getText().toString(),"",progress,0,0)) return;
                super.onDraw(canvas);
                float d=getResources().getDisplayMetrics().density;
                android.graphics.Paint p=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                p.setColor(isChecked()?0xff2e60c6:0xffb1bac8);
                float mid=getHeight()/2f;
                canvas.drawRoundRect(getWidth()-45*d,mid-13*d,getWidth()-3*d,mid+13*d,13*d,13*d,p);
                p.setColor(Color.WHITE);
                canvas.drawCircle(getWidth()-(32-16*progress)*d,mid,10*d,p);
            }
            @Override protected void onDetachedFromWindow(){if(animator!=null)animator.end();layer.reset();super.onDetachedFromWindow();}
        };
    }
    static SeekBar slider(Context c) {
        return new SeekBar(c) {
            final Texture layer=new Texture();
            {setMinHeight(dp(c,42));setPadding(dp(c,10),0,dp(c,10),0);}
            @Override protected synchronized void onDraw(Canvas canvas) {
                float value=(getProgress()-getMin())/(float)Math.max(1,getMax()-getMin());
                if(!layer.paint(this,canvas,0,0,getWidth(),getHeight(),SLIDER,0,0,0,"","",value,0,0))
                    super.onDraw(canvas);
            }
        };
    }
    static Spinner spinner(Context c) {
        return new Spinner(c,Spinner.MODE_DIALOG) {
            final Texture layer=new Texture();
            { setBackground(null);setMinimumHeight(dp(c,48));setPadding(dp(c,13),0,dp(c,38),0); }
            @Override protected void dispatchDraw(Canvas canvas) {
                String text=getSelectedItem()==null?"":getSelectedItem().toString();
                if(!layer.paint(this,canvas,0,0,getWidth(),getHeight(),SELECT,0,dp(c,15),foreground(c),text,"",0,0,0))
                    super.dispatchDraw(canvas);
            }
            @Override public boolean performClick(){
                Activity host=screen(c);
                if (host==null || getAdapter()==null || !available(c)) return super.performClick();
                CharSequence[] values=new CharSequence[getAdapter().getCount()];
                for (int i=0;i<values.length;i++) values[i]=String.valueOf(getAdapter().getItem(i));
                new SlintAlert.Builder(host).setTitle(getPrompt()==null?"Выберите вариант":getPrompt())
                    .setSingleChoiceItems(values,getSelectedItemPosition(),(dialog,which)->{
                        setSelection(which);
                        dialog.dismiss();
                    }).setNegativeButton("Отмена",null).show();
                return true;
            }
        };
    }
    static EditText edit(Context c) {
        return new EditText(c) {
            final Texture layer=new Texture();
            {
                GradientDrawable bg=new GradientDrawable();
                bg.setColor(night(c)?0xff303741:0xffedf1f8);
                bg.setCornerRadius(dp(c,14));
                setBackground(bg);
                setMinHeight(dp(c,48));
                setPadding(dp(c,13),dp(c,9),dp(c,13),dp(c,9));
                setTextColor(foreground(c));
                setHintTextColor(night(c)?0xffaebacf:0xff5e6980);
            }
            // IME owns composition, handles, selection and the caret during editing.
            @Override protected void onDraw(Canvas canvas){
                boolean hint=getText().length()==0;
                if(isFocused() || getCompoundDrawables()[0]!=null ||
                     !layer.paint(this,canvas,getScrollX(),getScrollY(),getWidth(),getHeight(),INPUT,getMaxLines()==1?0:MULTI,
                         getTextSize(),hint?getCurrentHintTextColor():getCurrentTextColor(),
                         hint?Objects.toString(getHint(),""):getText().toString(),"",0,0,0))
                    super.onDraw(canvas);
            }
        };
    }

    static LabScale scale(Context context) {
        return new LabScale(context) {
            final Texture layer=new Texture();
            @Override protected void onDraw(Canvas c) {
                if(!layer.paint(this,c,0,0,getWidth(),getHeight(),SCALE,0,dp(context,11),ink(),label(),"",0,0,0))
                    super.onDraw(c);
            }
        };
    }
    static LabTimeline timeline(Context context,List<LabTimeline.Segment> segments,boolean night) {
        return new LabTimeline(context,segments,night) {
            final Texture layer=new Texture();
            String encoded;
            @Override protected void onDraw(Canvas c) {
                if(encoded==null) {
                    StringBuilder body=new StringBuilder();
                    for(Part p:parts()) {
                        String icon=switch(p.segment().mode()){
                            case "wait"->"CLOCK"; case "walk"->"WALK"; case "bike"->"BIKE";
                            case "metro"->"METRO"; case "tram"->"TRAM"; case "trolley"->"TROLLEY"; default->"BUS";
                        };
                        body.append(p.segment().seconds()).append('\t').append(p.fill()).append('\t').append(p.ink())
                            .append('\t').append(icon).append('\t').append(clean(p.full()))
                            .append('\t').append(clean(p.shortLabel())).append('\n');
                    }
                    encoded=body.toString();
                }
                if(!layer.paint(this,c,0,0,getWidth(),getHeight(),TIMELINE,0,dp(context,12),0,encoded,"",0,0,0))
                    super.onDraw(c);
            }
            private String clean(String s){return s.replace('\n',' ').replace('\t',' ');}
            @Override protected void onDetachedFromWindow(){layer.reset();super.onDetachedFromWindow();}
        };
    }

    static final class Item extends TextView {
        private final Texture layer=new Texture();
        private final String title,detail;
        Item(Context c,String title,String detail,String mark,boolean active) {
            super(c);
            this.title=title;this.detail=detail;
            layer.mark=mark;
            setTextSize(15);
            setTextColor(foreground(c));
            setText(detail.isEmpty()?title:title+"\n"+detail);
            setPadding(dp(c,50),dp(c,8),dp(c,8),dp(c,8));
            setMinimumHeight(dp(c,53));
            setGravity(Gravity.CENTER_VERTICAL);
            setActivated(active);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        }
        @Override protected void onDraw(Canvas c) {
            if(!layer.paint(this,c,0,0,getWidth(),getHeight(),MENU_ITEM,isActivated()?ACTIVE:0,getTextSize(),
                    getCurrentTextColor(),title,detail,0,0,0)) super.onDraw(c);
        }
    }
}
