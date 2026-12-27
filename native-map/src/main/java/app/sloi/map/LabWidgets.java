package app.sloi.map;

import android.content.Context;
import android.widget.Button;
import android.view.View;
import java.util.function.Supplier;
import android.widget.TextView;
import java.util.List;

/** Supplies shared widgets to the integrated app and the standalone map laboratory. */
interface LabWidgets {
    LabWidgets ANDROID = new LabWidgets() {};

    static LabWidgets from(Context context) {
        Object application = context.getApplicationContext();
        return application instanceof LabWidgets factory ? factory : ANDROID;
    }

    default TextView text(Context context) {
        return new TextView(context);
    }

    default Button button(Context context) {
        return new Button(context);
    }

    default View tripCard(Context context, LabRouter.Route route, int position, int total,
                          boolean active, boolean dark, Runnable start, Supplier<View> fallback) {
        return fallback.get();
    }

    default LabTimeline timeline(Context context, List<LabTimeline.Segment> segments, boolean dark) {
        return new LabTimeline(context, segments, dark);
    }

    default LabScale scale(Context context) {
        return new LabScale(context);
    }

    default void icon(TextView view, String name, int color, int sizePx) {
        view.setCompoundDrawables(new LabIcon(LabIcon.Kind.valueOf(name), sizePx, color), null, null, null);
    }
}
