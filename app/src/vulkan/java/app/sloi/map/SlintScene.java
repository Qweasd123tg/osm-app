package app.sloi.map;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityManager;

import java.util.Objects;
import java.util.function.IntConsumer;

/** A single Slint component tree, including layout, hit tests and scrolling.
 * The bitmap belongs to this view. The UI thread borrows it only during frame(). */
final class SlintScene extends View {
    static final int SHEET=1, PLACES=2, TRANSPORT=3, MENU=4, TRIP=5, OPTIONS=6, OFFLINE=7;
    static final int POINT=9, POPUP=10, GUIDE=11, WATCH_PICKER=12, LINE=13, WIND=14;
    static final int BOOKMARK_EDITOR=8;
    private static native long frame(int id, int kind, Bitmap target, int width, int height,
        float density, float fontScale, int flags, String model, int event, float x, float y);
    private static native void dispose(int id);
    private final int handle=View.generateViewId();
    private final int kind;
    private final IntConsumer action;
    private final Runnable fallback;
    private final AccessibilityManager manager;
    private final AccessibilityManager.TouchExplorationStateChangeListener exploration=enabled->{
        if(enabled) fail();
    };
    private final Runnable next=()->submit(-1,0,0,0);
    private String model;
    private boolean dark, changed=true, failed, tracking, queued, allocated;
    private Bitmap target;

    static SlintScene create(Context context,int kind,IntConsumer action,Runnable fallback) {
        if(!SlintRender.available(context))return null;
        return new SlintScene(context,kind,action,fallback);
    }

    private SlintScene(Context context,int kind,IntConsumer action,Runnable fallback) {
        super(context);
        this.kind=kind;
        this.action=action;
        this.fallback=fallback;
        manager=context.getSystemService(AccessibilityManager.class);
        setClickable(true);
        setFocusable(false);
    }
    void update(String data,boolean night) {
        if(dark==night && Objects.equals(model,data))return;
        model=Objects.requireNonNull(data);
        changed=true;
        dark=night;
        if(isAttachedToWindow() && getWidth()>0) submit(-1,0,0,0);
    }
    private void fail() {
        if(failed)return;
        failed=true;
        stopFrames();
        post(()->{ if(isAttachedToWindow()) fallback.run(); });
    }
    private void stopFrames() {
        if(queued)removeCallbacks(next);
        queued=false;
    }
    private void release() {
        stopFrames();
        tracking=false;
        if(allocated){
            try {dispose(handle);} catch(LinkageError ignored) {}
        }
        target=null;
        allocated=false;
        changed=true;
    }
    @Override protected void onAttachedToWindow(){
        super.onAttachedToWindow();
        if(manager!=null)manager.addTouchExplorationStateChangeListener(exploration);
        if(getWidth()>0)submit(-1,0,0,0);
    }
    @Override protected void onDetachedFromWindow(){
        if(manager!=null)manager.removeTouchExplorationStateChangeListener(exploration);
        release();
        super.onDetachedFromWindow();
    }
    @Override protected void onVisibilityChanged(View observed,int visibility){
        super.onVisibilityChanged(observed,visibility);
        if(visibility==VISIBLE)submit(-1,0,0,0);
        else stopFrames();
    }
    @Override protected void onWindowVisibilityChanged(int visibility){
        super.onWindowVisibilityChanged(visibility);
        if(visibility==VISIBLE)submit(-1,0,0,0);
        else stopFrames();
    }
    @Override protected void onSizeChanged(int w,int h,int oldW,int oldH){
        if(w<=0||h<=0){release();return;}
        if((long)w*h>12_000_000||w>8192||h>8192){ fail();return; }
        target=null;
        changed=true;
        submit(-1,0,0,0);
    }

    private void submit(int event,float x,float y,int wheel) {
        stopFrames();
        if(failed||model==null||!isShown()||getWindowVisibility()!=VISIBLE)return;
        int w=getWidth(),h=getHeight();
        if(w<=0||h<=0)return;
        if(!SlintRender.available(getContext())){fail();return;}
        long result;
        try {
            if(target==null || target.getWidth()!=w || target.getHeight()!=h){
                target=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
                target.setDensity(getResources().getDisplayMetrics().densityDpi);
            }
            allocated=true;
            result=frame(handle,kind,target,w,h,getResources().getDisplayMetrics().density,
                getResources().getConfiguration().fontScale,
                (dark?1:0)|(android.animation.ValueAnimator.areAnimatorsEnabled()?0:4)|(wheel<<8),
                changed?model:null,event,x,y);
        } catch(LinkageError|OutOfMemoryError unavailable) {
            Log.w("SloiScene","Unable to open Slint scene "+kind,unavailable);
            release(); fail(); return;
        }
        if(result==-1L){
            Log.w("SloiScene","Slint scene unavailable "+kind);
            release(); fail();return;
        }
        changed=false;
        if((result&1L)!=0)invalidate();
        int delay=((int)result)>>>1;
        if(delay>0){
            queued=true;
            if(delay<=16)postOnAnimation(next);
            else postOnAnimationDelayed(next,delay-8);
        }
        int command=(int)(result>>32);
        if(command!=0 && isEnabled() && event!=MotionEvent.ACTION_CANCEL){
            // Scroll-position reports are bookkeeping, not clicks.
            if(event==MotionEvent.ACTION_UP && command>>>16!=0x7fff)
                playSoundEffect(android.view.SoundEffectConstants.CLICK);
            action.accept(command);
        }
    }

    // Instrumentation verifies a completed transition stops scheduling frames.
    boolean pendingFrame() {return queued;}
    int generation() {return target==null ? 0 : target.getGenerationId();}

    @Override protected void onDraw(Canvas canvas){
        if(target!=null)canvas.drawBitmap(target,0,0,null);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if(!isEnabled()||failed)return false;
        int type=e.getActionMasked();
        if(type==MotionEvent.ACTION_DOWN) tracking=true;
        if(!tracking)return true;
        if(e.getPointerCount()>1)type=MotionEvent.ACTION_CANCEL;
        if(type==MotionEvent.ACTION_UP||type==MotionEvent.ACTION_CANCEL)tracking=false;
        ViewParent parent=getParent();
        // The trip rail and the form's IME-aware ScrollView own scrolling.
        // Android cancels the child tap as soon as the parent takes the drag.
        if(parent!=null && kind!=TRIP && kind!=BOOKMARK_EDITOR)
            parent.requestDisallowInterceptTouchEvent(tracking);
        submit(type,e.getX(),e.getY(),0);
        return true;
    }
    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        if(kind==BOOKMARK_EDITOR || kind==TRIP)return super.onGenericMotionEvent(e);
        if(e.getActionMasked()==MotionEvent.ACTION_SCROLL && isEnabled()){
            int distance=Math.round(e.getAxisValue(MotionEvent.AXIS_VSCROLL)*48*getResources().getDisplayMetrics().density);
            submit(MotionEvent.ACTION_SCROLL,e.getX(),e.getY(),distance);
            return true;
        }
        return super.onGenericMotionEvent(e);
    }
}
