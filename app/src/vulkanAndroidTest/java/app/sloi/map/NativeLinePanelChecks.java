package app.sloi.map;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the Android wrapper and Slint gesture stream together, with a
 * fixture line that never changes the real map, transport data or settings. */
final class NativeLinePanelChecks {
    private final Instrumentation instrumentation;
    private final Activity activity;
    private final AtomicInteger picked = new AtomicInteger(-1);
    private final AtomicInteger nextDirection = new AtomicInteger(-1);
    private final AtomicInteger directionOffset = new AtomicInteger();
    private final AtomicBoolean fallback = new AtomicBoolean();
    private final List<LabTransit.Stop> forward = stops("А");
    private final List<LabTransit.Stop> reverse = stops("Б");
    private final List<LabTransit.Direction> directions = List.of(
        new LabTransit.Direction(1, "Север", "", forward),
        new LabTransit.Direction(2, "Юг", "", reverse)
    );
    private LabWidgets.LinePanel panel;
    private SlintScene scene;
    private float density, width, height, header;
    private long downTime;

    static void run(Instrumentation instrumentation, Activity activity) throws Exception {
        new NativeLinePanelChecks(instrumentation, activity).exercise();
    }

    private NativeLinePanelChecks(Instrumentation instrumentation, Activity activity) {
        this.instrumentation = instrumentation;
        this.activity = activity;
    }

    private static List<LabTransit.Stop> stops(String prefix) {
        List<LabTransit.Stop> stops = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            stops.add(new LabTransit.Stop("Остановка " + prefix + i,
                30.3 + i * .001, 59.9 + i * .001, prefix + i));
        }
        return List.copyOf(stops);
    }

    private void exercise() throws Exception {
        FrameLayout host = ui(() -> (FrameLayout) activity.findViewById(android.R.id.content));
        try {
            ui(() -> {
                density = host.getResources().getDisplayMetrics().density;
                float scale = host.getResources().getConfiguration().fontScale;
                // Both fixture terminals are short enough to fit on one line.
                header = Math.max(64, Math.round(18 + 38 * scale));
                panel = SlintLinePanel.create(activity, (direction, offset) -> {
                    nextDirection.set(direction);
                    directionOffset.set(offset);
                }, picked::set, () -> fallback.set(true));
                require(panel != null, "Missing Slint line panel");
                panel.heightLimit(Math.min(Math.round(300 * density), host.getHeight()));
                panel.display(directions, 0, forward, -1, 0xffd9534f, false, 0);
                host.addView(panel.view(), new FrameLayout.LayoutParams(
                    Math.min(Math.round(320 * density), host.getWidth()),
                    ViewGroup.LayoutParams.WRAP_CONTENT));
                scene = (SlintScene) ((ViewGroup) panel.view()).getChildAt(0);
                return null;
            });
            settled();
            ui(() -> {
                require(!fallback.get() && scene.generation() != 0, "Missing rendered Slint line scene");
                width = scene.getWidth() / density;
                height = scene.getHeight() / density;
                require(width > 220 && height - header > 190, "Insufficient space for line gesture fixture");
                return null;
            });
            float listMiddle = (height + header + 8) / 2;
            float firstStop = header + 8 + 24;
            float rowX = width / 3;

            press(rowX, firstStop, true);
            press(width / 4, 28, false);
            press(3 * width / 4, 28, true);
            require(picked.get() == -1 && nextDirection.get() == -1,
                "Cancelled or already selected button invoked a line action");

            press(rowX, firstStop, false);
            require(picked.get() == 0, "First forward stop did not receive a tap");
            picked.set(-1);

            // Drag from a stop near the bottom of the list. Use multiple
            // samples and a deliberate pause before release to avoid a fling.
            float start = height - 18;
            float end = header + 8 + 18;
            touch(MotionEvent.ACTION_DOWN, rowX, start);
            for (int i = 1; i <= 10; i++) {
                SystemClock.sleep(24);
                touch(MotionEvent.ACTION_MOVE, rowX, start + (end - start) * i / 10f);
            }
            SystemClock.sleep(150);
            touch(MotionEvent.ACTION_MOVE, rowX, end);
            touch(MotionEvent.ACTION_UP, rowX, end);
            settled();
            require(picked.get() == -1 && nextDirection.get() == -1, "Scrolling invoked a line action");

            press(3 * width / 4, 28, false);
            require(nextDirection.get() == 1, "Reverse direction did not receive a tap");
            int forwardOffset = directionOffset.get();
            require(forwardOffset > Math.round(56 * density), "Scrolling did not move the line list");
            require(Math.abs(ui(panel::scrollPosition)-forwardOffset)<=Math.round(2*density),
                "A renderer change would lose the current list viewport");

            // These updates mirror the controls' direction switch callback:
            // save the previous viewport and restore the outgoing list later.
            display(1, -1, false, 0);
            press(rowX, firstStop, false);
            require(picked.get() == 0, "Reverse direction did not start at its own first stop");
            press(width / 4, 28, false);
            require(nextDirection.get() == 0 && directionOffset.get() <= Math.round(2 * density),
                "Reverse direction inherited the forward viewport");

            display(0, -1, false, forwardOffset);
            picked.set(-1);
            press(rowX, firstStop, false);
            require(picked.get() > 0, "Restored forward viewport still shows its first stop");

            // A theme/model refresh of the same direction must preserve the
            // actual viewport, even when the controller's cached offset is 0.
            display(0, picked.get(), true, 0);
            nextDirection.set(-1);
            press(3 * width / 4, 28, false);
            require(nextDirection.get() == 1 &&
                Math.abs(directionOffset.get() - forwardOffset) <= Math.round(2 * density),
                "Same-direction refresh lost the saved viewport");

            // A stop selected on the map must be revealed in the panel. A
            // subsequent same-direction refresh must leave it within reach.
            int reveal = 14;
            ui(() -> { panel.reveal(reveal); return null; });
            settled();
            display(0, reveal, false, 0);
            picked.set(-1);
            press(rowX, listMiddle, true);
            require(picked.get() == -1, "Cancelled revealed stop was selected");
            press(rowX, listMiddle, false);
            require(picked.get() == reveal, "Revealed stop was not centered after refresh");
            require(!fallback.get(), "Line panel unexpectedly switched to fallback");
        } finally {
            ui(() -> {
                if (panel != null) host.removeView(panel.view());
                return null;
            });
            instrumentation.waitForIdleSync();
        }
    }

    private void display(int direction, int selected, boolean dark, int offset) throws Exception {
        ui(() -> {
            panel.display(directions, direction, direction == 0 ? forward : reverse,
                selected, 0xffd9534f, dark, offset);
            return null;
        });
        settled();
    }

    private void settled() {
        // Also lets the direction transition and the Flickable settle before
        // checking an exact stop location.
        SystemClock.sleep(650);
        instrumentation.waitForIdleSync();
    }

    private void press(float x, float y, boolean cancel) throws Exception {
        touch(MotionEvent.ACTION_DOWN, x, y);
        SystemClock.sleep(36);
        touch(cancel ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP, x, y);
    }

    private void touch(int type, float x, float y) throws Exception {
        ui(() -> {
            long now = SystemClock.uptimeMillis();
            if (type == MotionEvent.ACTION_DOWN) downTime = now;
            MotionEvent event = MotionEvent.obtain(downTime, now, type, x * density, y * density, 0);
            try {
                require(panel.view().dispatchTouchEvent(event), "Line panel rejected gesture");
            } finally {
                event.recycle();
            }
            return null;
        });
    }

    private static void require(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }

    private <T> T ui(Callable<T> command) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try { result.set(command.call()); }
            catch (Throwable problem) { failure.set(problem); }
        });
        if (failure.get() != null) throw new AssertionError("Native line panel UI check failed", failure.get());
        return result.get();
    }
}
