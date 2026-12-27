package app.sloi.map;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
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
    private record Card(View view,Runnable close) {}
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

    static boolean back(Activity host) {
        Card card=current(host);
        if(card==null)return false;
        dismiss(host);
        card.close().run();
        return true;
    }

    /** Map-anchored stop popup. Other map controls and the transport sheet keep their focus. */
    static boolean showStop(Activity host,View body,boolean dark,java.util.function.Supplier<LatLng> initial,
                            org.maplibre.android.maps.MapLibreMap map,Runnable closed) {
        if(host.isFinishing()||host.isDestroyed()||
            !(host.findViewById(android.R.id.content) instanceof FrameLayout root))return false;
        dismiss(host);
        float d=host.getResources().getDisplayMetrics().density;
        int width=Math.min(Math.round(300*d),root.getWidth()-Math.round(20*d));
        if(width<=0)return false;
        GradientDrawable background=new GradientDrawable();
        background.setColor(dark?0xff1e2127:Color.WHITE);
        background.setCornerRadius(18*d);
        body.setBackground(background);
        body.setElevation(6*d);
        body.setClickable(true);
        Card card=new Card(body,closed);
        open.put(host,new WeakReference<>(card));
        Runnable position=()->{
            if(body.getParent()!=root)return;
            android.graphics.PointF target=map.getProjection().toScreenLocation(initial.get());
            if(host instanceof NativeMapActivity screen){
                int[] base=new int[2],origin=new int[2];
                root.getLocationOnScreen(base);screen.mapView().getLocationOnScreen(origin);
                target.offset(origin[0]-base[0],origin[1]-base[1]);
            }
            int x=Math.max(Math.round(8*d),Math.min(root.getWidth()-body.getWidth()-Math.round(8*d),
                Math.round(target.x-body.getWidth()/2f)));
            int above=Math.round(target.y-body.getHeight()-16*d);
            int y=above>=Math.round(16*d)?above:Math.round(target.y+16*d);
            y=Math.max(Math.round(16*d),Math.min(root.getHeight()-body.getHeight()-Math.round(32*d),y));
            body.setTranslationX(x);
            body.setTranslationY(y);
        };
        body.setTag(position);
        org.maplibre.android.maps.MapLibreMap.OnCameraMoveListener camera=position::run;
        body.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->position.run());
        body.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View view){map.addOnCameraMoveListener(camera);}
            @Override public void onViewDetachedFromWindow(View view){
                map.removeOnCameraMoveListener(camera);
                if(current(host)==card)open.remove(host);
            }
        });
        root.addView(body,new FrameLayout.LayoutParams(width,ViewGroup.LayoutParams.WRAP_CONTENT,Gravity.TOP|Gravity.LEFT));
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
        measure.setTextSize(19*d*font);
        measure.setFakeBoldText(true);
        int titleLines=measure.measureText(name)>width-76*d?2:1;
        measure.setTextSize(13*d*font);
        measure.setFakeBoldText(false);
        int extra=detail.isEmpty()?0:measure.measureText(detail)>width-76*d?35:20;
        int height=Math.round(d*(109+Math.max(44,(24*titleLines+extra)*font)));
        int bottom=root.getRootWindowInsets()==null?Math.round(24*d):
            root.getRootWindowInsets().getSystemWindowInsetBottom();
        FrameLayout.LayoutParams layout=new FrameLayout.LayoutParams(width,height,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        layout.bottomMargin=Math.max(bottom,Math.round(12*d));
        GradientDrawable background=new GradientDrawable();
        background.setColor(dark?0xff1e2127:Color.WHITE);
        background.setCornerRadius(26*d);
        scene.setBackground(background);
        scene.setElevation(5*d);
        scene.setClipToOutline(true);
        Card card=new Card(scene,closed);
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
        scene.setTranslationY(14*d);
        scene.setAlpha(.35f);
        root.addView(scene,layout);
        scene.animate().translationY(0).alpha(1).setDuration(240).setInterpolator(SlintMotion.SPATIAL).start();
        return true;
    }
}
