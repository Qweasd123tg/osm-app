package app.sloi.map;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;

import java.util.WeakHashMap;

/** Move the page as a whole. Spatial motion belongs to the panel, while
 * fades and edge-anchored transitions must never overshoot their bounds. */
final class SlintMotion {
    static final Interpolator ENTER=MaterialMotion.SLOW_EFFECTS;
    static final PathInterpolator EXIT=new PathInterpolator(.4f,0,.72f,1);
    static final Interpolator SPATIAL=MaterialMotion.SPATIAL;
    private static final WeakHashMap<View,View> shades=new WeakHashMap<>();
    private SlintMotion(){}

    static class PanelDialog extends Dialog {
        private View page;
        private boolean full, search, closing;
        PanelDialog(Context context,int theme){ super(context,theme); }
        @Override public void cancel(){ close(this,true); }
        private void finish(boolean cancel) {
            closing=false;
            if(cancel)super.cancel();else super.dismiss();
        }
        @Override public boolean dispatchTouchEvent(MotionEvent event){
            return closing || super.dispatchTouchEvent(event);
        }
    }

    static void shade(View sheet,View shade){ shades.put(sheet,shade); }
    static void show(Dialog dialog,View root,boolean page){
        show(dialog,root,page,false);
    }
    static void show(Dialog dialog,View root,boolean page,boolean reverse){
        if(dialog.getWindow()!=null)dialog.getWindow().setWindowAnimations(0);
        dialog.show();
        enter(dialog,root,page,false,reverse);
    }
    static void replace(Dialog dialog){
        if(dialog instanceof PanelDialog owner && owner.page!=null) {
            owner.page.animate().cancel();
            View shade=shades.get(owner.page);
            if(shade!=null)shade.animate().cancel();
            owner.closing=false;
        }
        dialog.dismiss();
    }
    static void enter(Dialog dialog,View root,boolean page,boolean search){
        enter(dialog,root,page,search,false);
    }
    private static void enter(Dialog dialog,View root,boolean page,boolean search,boolean reverse){
        if(dialog instanceof PanelDialog owner) {
            owner.page=root;
            owner.full=page;
            owner.search=search;
            owner.closing=false;
        }
        if(!ValueAnimator.areAnimatorsEnabled())return;
        // A parent sheet is already underneath the detail conceptually.
        // Replaying the full slide-up on Back makes the map flash through.
        if(reverse && !page) {
            root.setTranslationY(0);
            root.setAlpha(1);
            return;
        }
        View shade=shades.get(root);
        if(shade!=null){
            shade.setAlpha(0);
            shade.animate().alpha(1).setDuration(180).setInterpolator(ENTER).start();
        }
        if(page){
            float offset=24*root.getResources().getDisplayMetrics().density;
            root.setTranslationX(search?0:reverse?-offset:offset);
            root.setTranslationY(search?offset:0);
            root.setAlpha(search?0:reverse?.84f:.9f);
            root.animate().translationX(0).translationY(0).alpha(1).setDuration(reverse?200:240).setInterpolator(MaterialMotion.EFFECTS).start();
            return;
        }
        // The window is sized only after show(). Take the real height at
        // its first layout to prevent a one-frame flash at the end position.
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener(){
            public void onLayoutChange(View view,int l,int t,int r,int b,int ol,int ot,int or,int ob){
                if(b<=t)return;
                view.removeOnLayoutChangeListener(this);
                if(dialog instanceof PanelDialog owner && owner.closing)return;
                view.setTranslationY(b-t);
                view.animate().translationY(0).setDuration(300).setInterpolator(ENTER).start();
            }
        });
    }

    static void close(Dialog dialog,boolean cancel){
        if(!(dialog instanceof PanelDialog owner)){
            if(cancel)dialog.cancel();else dialog.dismiss();
            return;
        }
        if(owner.closing)return;
        View view=owner.page;
        if(!owner.isShowing()||view==null||!view.isAttachedToWindow()||view.getHeight()==0
                ||!ValueAnimator.areAnimatorsEnabled()){
            owner.finish(cancel);
            return;
        }
        owner.closing=true;
        view.animate().cancel();
        View shade=shades.get(view);
        if(shade!=null)shade.animate().alpha(0).setDuration(180).setInterpolator(EXIT).start();
        float dp=view.getResources().getDisplayMetrics().density;
        if(owner.full){
            if(owner.search)view.animate().translationY(24*dp);else view.animate().translationX(24*dp);
            view.animate().alpha(0);
        }else view.animate().translationY(view.getHeight()*1.05f);
        view.animate().setDuration(owner.full&&!owner.search?190:210).setInterpolator(EXIT)
            .withEndAction(()->{ if(owner.isShowing())owner.finish(cancel); }).start();
    }

    static View.OnTouchListener drag(Dialog dialog,View root){
        return drag(root,()->close(dialog,true));
    }
    static View.OnTouchListener drag(View root,Runnable dismiss){
        return new View.OnTouchListener(){
            final float d=root.getResources().getDisplayMetrics().density;
            float startX,startY,initial;
            long start;
            int active=-1;
            boolean moving;
            @Override public boolean onTouch(View v,MotionEvent e){
                int type=e.getActionMasked();
                if(type==MotionEvent.ACTION_DOWN){
                    root.animate().cancel();
                    start=e.getEventTime();
                    startX=e.getRawX();
                    startY=e.getRawY();
                    initial=Math.max(0,root.getTranslationY());
                    active=e.getPointerId(0);
                    moving=false;
                    return true;
                }
                if(active<0)return false;
                if(e.getPointerCount()>1||e.getPointerId(0)!=active)type=MotionEvent.ACTION_CANCEL;
                if(type==MotionEvent.ACTION_MOVE||type==MotionEvent.ACTION_UP){
                    float dy=e.getRawY()-startY;
                    if(!moving && dy>=6*d && dy>=Math.abs(e.getRawX()-startX))moving=true;
                    if(moving)root.setTranslationY(Math.min(root.getHeight(),Math.max(0,initial+dy)));
                }
                if(type==MotionEvent.ACTION_UP||type==MotionEvent.ACTION_CANCEL){
                    active=-1;
                    float travelled=Math.max(0,root.getTranslationY()-initial)/d;
                    if(type==MotionEvent.ACTION_UP && moving &&
                        dismissDrag(travelled,root.getHeight()/d,e.getEventTime()-start))dismiss.run();
                    else if(!ValueAnimator.areAnimatorsEnabled())root.setTranslationY(0);
                    else root.animate().translationY(0).alpha(1).setDuration(260).setInterpolator(SPATIAL).start();
                }
                return true;
            }
        };
    }
    static boolean dismissDrag(float travel,float height,long elapsed){
        return height>0 && (travel>=Math.min(height*.24f,96) || travel>34 && travel/Math.max(1,elapsed)>.55f);
    }
}
