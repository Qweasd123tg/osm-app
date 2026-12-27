package app.sloi.map;

import android.app.Application;
import android.widget.FrameLayout;
import org.maplibre.android.maps.MapLibreMap;

public final class VulkanApplication extends Application implements LabPlatform.Provider {
    @Override public LabPlatform create(NativeMapActivity activity, FrameLayout root, MapLibreMap map, LabMobility mobility) {
        return new NativeFeatures(activity, root, map, mobility);
    }
}
