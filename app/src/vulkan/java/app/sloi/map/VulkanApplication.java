package app.sloi.map;

import android.app.Application;
import android.widget.FrameLayout;
import org.maplibre.android.maps.MapLibreMap;

public final class VulkanApplication extends Application implements LabPlatform.Provider, LabWidgets, MainActivity.NativeHost {
    NativeWatchMarker activeMarker; // Coordinates only, survives activity recreation in the same watch.
    private java.lang.ref.WeakReference<NativeMapActivity> nativeWindow=new java.lang.ref.WeakReference<>(null);
    @Override public void opening(NativeMapActivity activity) {
        nativeWindow=new java.lang.ref.WeakReference<>(activity);
    }
    @Override public boolean hasNativeWindow() {
        NativeMapActivity window=nativeWindow.get();
        return window!=null && !window.isDestroyed() && !window.isFinishing();
    }
    @Override public android.widget.TextView text(android.content.Context c) { return SlintRender.text(c); }
    @Override public android.widget.Button button(android.content.Context c) { return SlintRender.button(c); }
    @Override public LabTimeline timeline(android.content.Context c,java.util.List<LabTimeline.Segment> rows,boolean dark) {
        return SlintRender.timeline(c,rows,dark);
    }
    @Override public android.view.View tripCard(android.content.Context c, LabRouter.Route route, int position,
                int total, boolean active, boolean dark, Runnable start,
                java.util.function.Supplier<android.view.View> fallback) {
        return SlintTripCard.create(c,route,position,total,active,dark,start,fallback);
    }
    @Override public LabWidgets.LinePanel linePanel(android.content.Context context,
            java.util.function.BiConsumer<Integer,Integer> change, java.util.function.IntConsumer pick,
            Runnable failed) {
        return SlintLinePanel.create(context,change,pick,failed);
    }
    @Override public LabScale scale(android.content.Context c) { return SlintRender.scale(c); }
    @Override public void icon(android.widget.TextView v,String name,int color,int sizePx) {
        SlintRender.icon(v,name,color,sizePx);
    }
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level>=TRIM_MEMORY_UI_HIDDEN) SlintRender.trim();
    }
    @Override public LabPlatform create(NativeMapActivity activity, FrameLayout root, MapLibreMap map, LabMobility mobility) {
        return new NativeFeatures(activity, root, map, mobility);
    }
}
