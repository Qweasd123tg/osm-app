package app.sloi.map;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityManager;

import java.nio.ByteBuffer;
import java.util.function.IntConsumer;

/** Small event-driven Slint surface. The map, IME, and Android lifecycle stay independent. */
final class SlintDock extends View implements LabPlatform.Dock {
    private static native int frame(int id,ByteBuffer pixels,int width,int height,float density,
                                    float fontScale,int flags,int event,float x,float y,String place);
    private static native void release(int id);
    private final IntConsumer action;
    private final Runnable fallback;
    private final int handle = View.generateViewId();
    private final AccessibilityManager accessibility;
    private final AccessibilityManager.TouchExplorationStateChangeListener exploration = enabled -> {
        if (enabled) fail();
    };
    private int flags=-1;
    private String place="";
    private boolean labelChanged=true;
    private boolean failed, tracking, pendingFrame;
    private final Runnable drawFrame=()->{
        pendingFrame=false;
        submit(-1,0,0);
    };
    private ByteBuffer pixels;
    private Bitmap bitmap;

    static SlintDock create(Context context,IntConsumer action,Runnable fallback) {
        if (!BuildConfig.SLOI_SLINT) return null;
        AccessibilityManager manager=context.getSystemService(AccessibilityManager.class);
        if (manager!=null && manager.isTouchExplorationEnabled()) return null;
        if (context.getResources().getConfiguration().fontScale>1.23f) return null;
        try {
            System.loadLibrary("sloi_ui");
            return new SlintDock(context,action,fallback,manager);
        } catch (LinkageError unavailable) {
            Log.w("SloiDock","Slint unavailable",unavailable);
            return null;
        }
    }
    private SlintDock(Context context,IntConsumer action,Runnable fallback,AccessibilityManager manager) {
        super(context);
        this.action=action;
        this.fallback=fallback;
        this.accessibility=manager;
        setClickable(true);
        setFocusable(false);
        setContentDescription("Поиск, маршрут и транспорт");
        setElevation(4*getResources().getDisplayMetrics().density);
    }
    public View view() { return this; }
    public void update(boolean dark,boolean watching,String label,boolean enabled) {
        if(!place.equals(label)) {
            place=label;
            labelChanged=true;
            setContentDescription(place.isEmpty()?"Поиск, маршрут и транспорт":
                    "Поиск · "+place+", маршрут и транспорт");
        }
        setEnabled(enabled);
        if(!enabled&&tracking){
            tracking=false;
            submit(MotionEvent.ACTION_CANCEL,0,0);
        }
        int next=(dark ? 1:0) | (watching ? 2:0)
            | (android.animation.ValueAnimator.areAnimatorsEnabled()?0:4);
        if (flags!=next || labelChanged) {
            flags=next;
            submit(-1,0,0);
        }
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (accessibility!=null) accessibility.addTouchExplorationStateChangeListener(exploration);
        // Reattaching a dock of unchanged size does not trigger onSizeChanged.
        if(bitmap==null && getWidth()>0 && getHeight()>0) allocate(getWidth(),getHeight());
    }
    @Override protected void onDetachedFromWindow() {
        if (accessibility!=null) accessibility.removeTouchExplorationStateChangeListener(exploration);
        removeCallbacks(drawFrame);
        pendingFrame=false;
        tracking=false;
        try { release(handle); } catch (LinkageError ignored) {}
        pixels=null;
        bitmap=null;
        super.onDetachedFromWindow();
    }
    @Override protected void onSizeChanged(int w,int h,int oldW,int oldH) {
        allocate(w,h);
    }
    private void allocate(int w,int h) {
        labelChanged=true;
        bitmap=null;
        pixels=null;
        if (w<=0 || h<=0) return;
        if ((long)w*h>2_000_000 || w/getResources().getDisplayMetrics().density<270) {
            fail(); return;
        }
        bitmap=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        pixels=ByteBuffer.allocateDirect(bitmap.getByteCount());
        submit(-1,0,0);
    }
    private void fail() {
        if (failed) return;
        failed=true;
        post(fallback);
    }
    private void submit(int event,float x,float y) {
        if (pixels==null || bitmap==null || failed || flags<0) return;
        int result;
        try {
            result=frame(handle,pixels,bitmap.getWidth(),bitmap.getHeight(),
                getResources().getDisplayMetrics().density,getResources().getConfiguration().fontScale,
                flags,event,x,y,labelChanged?place:null);
            labelChanged=false;
        } catch (LinkageError unavailable) { fail(); return; }
        if (result<0) { fail(); return; }
        if ((result&8)!=0) {
            pixels.rewind();
            bitmap.copyPixelsFromBuffer(pixels);
            invalidate();
        }
        if ((result&16)!=0&&!pendingFrame&&isAttachedToWindow()) {
            pendingFrame=true;
            postOnAnimation(drawFrame);
        }
        if ((result&7)!=0 && isEnabled()) {
            performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            action.accept(result&7);
        }
    }
    @Override protected void onDraw(Canvas canvas) {
        if (bitmap!=null) canvas.drawBitmap(bitmap,0,0,null);
    }
    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return true;
        int type=event.getActionMasked();
        if (type==MotionEvent.ACTION_DOWN) tracking=true;
        if (!tracking) return true;
        if (event.getPointerCount()>1) type=MotionEvent.ACTION_CANCEL;
        if (type==MotionEvent.ACTION_UP || type==MotionEvent.ACTION_CANCEL) tracking=false;
        submit(type,event.getX(),event.getY());
        return true;
    }
}
