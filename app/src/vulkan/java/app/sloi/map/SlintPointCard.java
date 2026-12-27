package app.sloi.map;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Toast;

import org.maplibre.android.geometry.LatLng;

import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

import static app.sloi.map.NativePlacesStore.object;

/** The place is a floating card. Panning outside it continues to reach MapLibre. */
final class SlintPointCard {
    private static final WeakHashMap<Activity, WeakReference<Dialog>> open=new WeakHashMap<>();
    private SlintPointCard(){}

    static void dismiss(Activity host){
        WeakReference<Dialog> current=open.remove(host);
        Dialog card=current==null ? null:current.get();
        if(card!=null && card.isShowing())card.dismiss();
    }

    static boolean show(Activity host,boolean dark,String name,String subtitle,LatLng point,boolean saved,
                        Runnable from,Runnable to,Runnable save,Runnable share){
        if(host.isFinishing()||host.isDestroyed()||!SlintRender.available(host))return false;
        dismiss(host);
        String coordinates=NativePlacesSearch.coordinateLabel(point.getLatitude(),point.getLongitude());
        String detail=subtitle==null||subtitle.equals(coordinates)||subtitle.equals(name)?"":subtitle;
        Dialog card=new Dialog(host,NativeSheet.theme(dark));
        Window window=card.getWindow();
        if(window==null)return false;
        card.requestWindowFeature(Window.FEATURE_NO_TITLE);
        card.setCanceledOnTouchOutside(false);
        Runnable[] commands={to,from,save,share};
        SlintScene scene=SlintScene.create(host,SlintScene.POINT,id->{
            if(!card.isShowing())return;
            if(id==1)card.cancel();
            if(id==2){
                ClipboardManager clipboard=host.getSystemService(ClipboardManager.class);
                if(clipboard!=null){
                    clipboard.setPrimaryClip(ClipData.newPlainText(name,coordinates));
                    if(android.os.Build.VERSION.SDK_INT<33)
                        Toast.makeText(host,"Координаты скопированы",Toast.LENGTH_SHORT).show();
                }
            }
            if(id>=3&&id<=6){
                if(id!=6)card.dismiss();
                commands[id-3].run();
            }
        },()->{
            if(!card.isShowing())return;
            card.dismiss();
            new SlintAlert.Builder(host,dark).setTitle(name)
                .setItems(new String[]{"Сюда","Отсюда","Сохранить место","Поделиться"},(d,i)->commands[i].run())
                .show();
        });
        if(scene==null)return false;
        scene.update(object("name",name,"detail",detail,"coordinates",coordinates,"saved",saved).toString(),dark);
        card.setContentView(scene);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        window.setGravity(Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        window.setWindowAnimations(0);
        int bars=View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        window.getDecorView().setSystemUiVisibility(dark?0:bars);
        var metrics=host.getResources().getDisplayMetrics();
        float d=metrics.density;
        int width=Math.min(Math.round(480*d),metrics.widthPixels-Math.round(20*d));
        TextPaint measure=new TextPaint();
        float font=host.getResources().getConfiguration().fontScale;
        measure.setTextSize(19*d*font);
        int titleLines=measure.measureText(name)>width-90*d?2:1;
        measure.setTextSize(13*d*font);
        int extra=detail.isEmpty()?0:measure.measureText(detail)>width-90*d?40:22;
        int height=Math.round(d*(109+Math.max(44,(25*titleLines+extra)*font)));
        card.setOnDismissListener(v->{
            WeakReference<Dialog> reference=open.get(host);
            if(reference!=null&&reference.get()==card)open.remove(host);
        });
        open.put(host,new WeakReference<>(card));
        card.show();
        window.setLayout(width,height);
        scene.setTranslationY(14*d);
        scene.setAlpha(.35f);
        scene.animate().translationY(0).alpha(1).setDuration(240).setInterpolator(SlintMotion.SPATIAL).start();
        return true;
    }
}
