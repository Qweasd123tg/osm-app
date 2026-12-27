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

    interface LinePanel {
        View view();
        void heightLimit(int pixels);
        void display(List<LabTransit.Direction> directions,int direction,List<LabTransit.Stop> stops,
                     int current,int color,boolean dark,int scroll);
        void reveal(int index);
        int scrollPosition();
    }
    default LinePanel linePanel(Context context,java.util.function.BiConsumer<Integer,Integer> change,
                                java.util.function.IntConsumer pick,Runnable failed) { return null; }

    default LabTimeline timeline(Context context, List<LabTimeline.Segment> segments, boolean dark) {
        return new LabTimeline(context, segments, dark);
    }

    default LabScale scale(Context context) {
        return new LabScale(context);
    }

    default void icon(TextView view, String name, int color, int sizePx) {
        view.setCompoundDrawables(new LabIcon(name, sizePx, color), null, null, null);
    }
}
