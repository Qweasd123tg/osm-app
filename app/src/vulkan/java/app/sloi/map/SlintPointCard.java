package app.sloi.map;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.drawable.GradientDrawable;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.maplibre.android.geometry.LatLng;

import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

import static app.sloi.map.NativePlacesStore.object;

/** A card within the map window: the surrounding map retains its touch gestures and focus. */
final class SlintPointCard {
    private record Card(View view,Runnable close,boolean anchored) {}
    private static final WeakHashMap<Activity, WeakReference<Card>> open=new WeakHashMap<>();
    private SlintPointCard(){}

    private static Card current(Activity host) {
        WeakReference<Card> reference=open.get(host);
        return reference==null?null:reference.get();
    }

    static boolean isShowing(Activity host) {
        Card card=current(host);
        return card!=null && card.view().getParent()!=null;
    }

    static void dismiss(Activity host){
        Card card=current(host);
        open.remove(host);
        if(card!=null&&card.view().getParent() instanceof ViewGroup parent)
            parent.removeView(card.view());
    }

    static boolean dismissPopup(Activity host){
        Card card=current(host);
        if(card==null||!card.anchored()||card.view().getParent()==null)return false;
        dismiss(host);
        return true;
    }

    static boolean back(Activity host) {
        Card card=current(host);
        if(card==null)return false;
        dismiss(host);
        card.close().run();
        return true;
    }

    /** Map-space available to a popup. The native controls may occupy its lower portion. */
    static android.graphics.Rect popupRoom(Activity host,FrameLayout root){
        float density=host.getResources().getDisplayMetrics().density;
        int padding=Math.round(8*density);
        int top=padding;
        int bottom=root.getHeight()-padding;
        if(host instanceof NativeMapActivity screen){
            int[] base=new int[2],origin=new int[2];
            root.getLocationOnScreen(base);
            screen.mapView().getLocationOnScreen(origin);
            int offset=origin[1]-base[1];
            top=Math.max(top,offset+padding);
            bottom=Math.min(bottom,offset+screen.mapView().getHeight()-screen.controls().popupCoveredHeight()-padding);
            // Keep the layers button reachable when a line panel is open.
            int belowTools=offset+screen.controls().popupToolbarBottom()+padding;
            if(bottom-belowTools>=Math.round(192*density))top=Math.max(top,belowTools);
        }
        // A very tall editor or a short split-screen window may leave a tiny map strip.
        // Retain enough space for the accessible close and route controls.
        int minimum=Math.min(root.getHeight()-2*padding,Math.round(144*density));
        bottom=Math.min(root.getHeight()-padding,Math.max(bottom,top+minimum));
        return new android.graphics.Rect(padding,top,Math.max(padding+1,root.getWidth()-padding),Math.max(top+1,bottom));
    }

    static boolean isShowing(Activity host,View body) {
        Card card=current(host);
        return card!=null && card.view().isAttachedToWindow()
            && (card.view()==body || body.getParent()==card.view());
    }

    static boolean dismiss(Activity host,View body){
        if(!isShowing(host,body))return false;
        dismiss(host);
        return true;
    }

    /** Map-anchored popup. The surrounding map continues receiving its own touch stream. */
    static boolean showStop(Activity host,View body,boolean dark,java.util.function.Supplier<LatLng> initial,
                            org.maplibre.android.maps.MapLibreMap map,Runnable closed) {
        if(host.isFinishing()||host.isDestroyed()||
            !(host.findViewById(android.R.id.content) instanceof FrameLayout root))return false;
        dismiss(host);
        float d=host.getResources().getDisplayMetrics().density;
        int width=Math.min(Math.round(300*d),Math.round(root.getWidth()*.9f));
        if(width<=0)return false;

        int paper=MaterialPalette.of(dark).surface;
        GradientDrawable background=new GradientDrawable();
        background.setColor(paper);
        background.setCornerRadius(24*d);
        body.setBackground(background);
        body.setElevation(6*d);
        body.setClipToOutline(true);
        body.setClickable(true);

        // Keep the pointer outside the content bounds so touching the map next
        // to a popup behaves like any other map gesture.
        final int pointer=Math.round(10*d);
        FrameLayout anchor=new FrameLayout(host) {
            private final android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Path path=new android.graphics.Path();
            @Override protected void onDraw(android.graphics.Canvas canvas){
                if(!(getTag() instanceof NativePopupPosition position) || position.side()==0)return;
                int tip=position.side();
                int y=tip>0?getHeight()-pointer:pointer;
                float cx=position.pointerX();
                paint.setColor(paper);
                path.reset();
                path.moveTo(cx-pointer,y);
                path.lineTo(cx+pointer,y);
                path.lineTo(cx,y+tip*pointer);
                path.close();
                canvas.drawPath(path,paint);
            }
            @Override public boolean dispatchTouchEvent(android.view.MotionEvent event){
                if(event.getActionMasked()==android.view.MotionEvent.ACTION_DOWN
                    && (event.getY()<pointer || event.getY()>=getHeight()-pointer))return false;
                return super.dispatchTouchEvent(event);
            }
        };
        anchor.setWillNotDraw(false);
        anchor.setPadding(0,pointer,0,pointer);
        anchor.setClipChildren(false);
        anchor.setClipToPadding(false);
        anchor.setElevation(12*d);
        int contentWidth=body.getLayoutParams()!=null&&body.getLayoutParams().width>0?body.getLayoutParams().width:width;
        int contentHeight=body.getLayoutParams()!=null?body.getLayoutParams().height:ViewGroup.LayoutParams.WRAP_CONTENT;
        anchor.addView(body,new FrameLayout.LayoutParams(contentWidth,contentHeight));

        Card card=new Card(anchor,closed,true);
        open.put(host,new WeakReference<>(card));
        Runnable position=()->{
            if(anchor.getParent()!=root||body.getWidth()==0||body.getHeight()==0)return;
            android.graphics.PointF target=map.getProjection().toScreenLocation(initial.get());
            if(!Float.isFinite(target.x)||!Float.isFinite(target.y))return;
            if(host instanceof NativeMapActivity screen){
                int[] base=new int[2],origin=new int[2];
                root.getLocationOnScreen(base);screen.mapView().getLocationOnScreen(origin);
                target.offset(origin[0]-base[0],origin[1]-base[1]);
            }
            android.graphics.Rect room=popupRoom(host,root);
            NativePopupPosition next=NativePopupPosition.place(room.left,room.top,room.right,room.bottom,
                body.getWidth(),body.getHeight(),target.x,target.y,d);
            anchor.setTranslationX(next.x());
            anchor.setTranslationY(next.y()-pointer);
            if(!next.equals(anchor.getTag())){
                anchor.setTag(next);
                anchor.invalidate();
            }
        };
        // The tag is a simple side indicator used by the tip's draw pass.
        body.setTag(position);
        org.maplibre.android.maps.MapLibreMap.OnCameraMoveListener camera=position::run;
        android.view.ViewTreeObserver.OnGlobalLayoutListener layout=position::run;
        boolean[] manual={false};
        org.maplibre.android.maps.MapLibreMap.OnCameraMoveStartedListener started=reason->
            manual[0]|=reason==org.maplibre.android.maps.MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE;
        org.maplibre.android.maps.MapLibreMap.OnCameraIdleListener idle=()->{
            if(anchor.getParent()!=root)return;
            if(manual[0]&&host instanceof NativeMapActivity screen){
                android.graphics.PointF target=map.getProjection().toScreenLocation(initial.get());
                if(target.x<0||target.y<0||target.x>screen.mapView().getWidth()||target.y>screen.mapView().getHeight()){
                    dismiss(host,body);
                    return;
                }
            }
            manual[0]=false;
            position.run();
        };
        anchor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View view){
                map.addOnCameraMoveListener(camera);
                map.addOnCameraMoveStartedListener(started);
                map.addOnCameraIdleListener(idle);
                root.getViewTreeObserver().addOnGlobalLayoutListener(layout);
            }
            @Override public void onViewDetachedFromWindow(View view){
                map.removeOnCameraMoveListener(camera);
                map.removeOnCameraMoveStartedListener(started);
                map.removeOnCameraIdleListener(idle);
                if(root.getViewTreeObserver().isAlive())root.getViewTreeObserver().removeOnGlobalLayoutListener(layout);
                if(current(host)==card)open.remove(host);
            }
        });
        root.addView(anchor,new FrameLayout.LayoutParams(contentWidth,ViewGroup.LayoutParams.WRAP_CONTENT,Gravity.TOP|Gravity.LEFT));
        if(android.animation.ValueAnimator.areAnimatorsEnabled()){
            body.setAlpha(.35f);
            body.setTranslationY(4*d);
            body.animate().translationY(0).alpha(1).setDuration(170).setInterpolator(SlintMotion.SPATIAL).start();
        }
        return true;
    }

    static void repositionStop(View body){
        if(body.getTag() instanceof Runnable position)body.post(position);
    }

    static boolean show(Activity host,boolean dark,String name,String subtitle,LatLng point,boolean saved,
                        Runnable closed,Runnable from,Runnable to,Runnable save,Runnable share){
        if(host.isFinishing()||host.isDestroyed()||!SlintRender.available(host)||
            !(host.findViewById(android.R.id.content) instanceof FrameLayout root))return false;
        dismiss(host);
        String coordinates=NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude());
        String detail=subtitle==null||subtitle.equals(coordinates)||subtitle.equals(name)?"":subtitle;
        Runnable[] commands={to,from,save,share};
        SlintScene scene=SlintScene.create(host,SlintScene.POINT,id->{
            if(!isShowing(host))return;
            if(id==1)back(host);
            if(id==2){
                ClipboardManager clipboard=host.getSystemService(ClipboardManager.class);
                if(clipboard!=null){
                    clipboard.setPrimaryClip(ClipData.newPlainText(name,coordinates));
                    if(android.os.Build.VERSION.SDK_INT<33)
                        Toast.makeText(host,"Координаты скопированы",Toast.LENGTH_SHORT).show();
                }
            }
            if(id>=3&&id<=6){
                if(id!=6)dismiss(host);
                commands[id-3].run();
            }
        },()->{
            if(!isShowing(host))return;
            dismiss(host);
            new SlintAlert.Builder(host,dark).setTitle(name)
                .setItems(new String[]{"Сюда","Отсюда",saved?"Изменить закладку":"Сохранить место","Поделиться"},(d,i)->commands[i].run())
                .setOnCancelListener(d->closed.run()).show();
        });
        if(scene==null)return false;
        scene.update(object("name",name,"detail",detail,"coordinates",coordinates,"saved",saved).toString(),dark);
        float d=host.getResources().getDisplayMetrics().density;
        float font=host.getResources().getConfiguration().fontScale;
        int available=root.getWidth()>0?root.getWidth():host.getResources().getDisplayMetrics().widthPixels;
        int width=Math.max(1,Math.min(Math.round(480*d),available-Math.round(20*d)));
        TextPaint measure=new TextPaint();
        measure.setTextSize(20*d*font);
        measure.setFakeBoldText(true);
        int titleLines=measure.measureText(name)>width-78*d?2:1;
        measure.setTextSize(14*d*font);
        measure.setFakeBoldText(false);
        int extra=detail.isEmpty()?0:measure.measureText(detail)>width-78*d?40:20;
        int height=Math.round(d*(128+Math.max(34,(27*titleLines+extra+2)*font)));
        int bottom=root.getRootWindowInsets()==null?Math.round(24*d):
            root.getRootWindowInsets().getSystemWindowInsetBottom();
        FrameLayout.LayoutParams layout=new FrameLayout.LayoutParams(width,height,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        layout.bottomMargin=Math.max(bottom,Math.round(12*d));
        GradientDrawable background=new GradientDrawable();
        background.setColor(MaterialPalette.of(dark).surface);
        background.setCornerRadius(28*d);
        scene.setBackground(background);
        scene.setElevation(5*d);
        scene.setClipToOutline(true);
        Card card=new Card(scene,closed,false);
        open.put(host,new WeakReference<>(card));
        scene.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View view){}
            @Override public void onViewDetachedFromWindow(View view){
                if(current(host)==card)open.remove(host);
                if(host instanceof NativeMapActivity screen)screen.placeCardHeight(0);
            }
        });
        scene.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(host instanceof NativeMapActivity screen)screen.placeCardHeight(b-t);
        });
        // Only the handle and title are draggable. Copy, bookmark and share
        // keep their own pointer stream even when the finger drifts upward.
        View.OnTouchListener drag=SlintMotion.drag(scene,()->{
            if(current(host)==card)back(host);
        });
        scene.setOnTouchListener(new View.OnTouchListener(){
            boolean dragging;
            public boolean onTouch(View view,android.view.MotionEvent event) {
                int type=event.getActionMasked();
                if(type==android.view.MotionEvent.ACTION_DOWN)
                    dragging=event.getY()<view.getHeight()-112*d && event.getX()<view.getWidth()-56*d;
                if(!dragging)return false;
                boolean handled=drag.onTouch(view,event);
                if(type==android.view.MotionEvent.ACTION_UP||type==android.view.MotionEvent.ACTION_CANCEL)dragging=false;
                return handled;
            }
        });
        root.addView(scene,layout);
        if(android.animation.ValueAnimator.areAnimatorsEnabled()){
            scene.setTranslationY(24*d);
            scene.setAlpha(.35f);
            scene.animate().translationY(0).alpha(1).setDuration(240).setInterpolator(MaterialMotion.EFFECTS).start();
        }
        return true;
    }
}
