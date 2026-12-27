package app.sloi.map;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Drives the real notification destination dialog with synthetic routes and
 * local callbacks. No notification, transport request or preference is created. */
final class NativeWatchPickerChecks {
    private final Instrumentation instrumentation;
    private final Activity activity;
    private final float density;

    // The same display name refers to two different boarding platforms.
    private final LabTransit.Stop forwardStation = new LabTransit.Stop(
        "Чёрная речка", 30.30, 59.98, "forward-platform");
    private final LabTransit.Stop reverseStation = new LabTransit.Stop(
        "Чёрная речка", 30.31, 59.98, "reverse-platform");
    private final LabTransit.Stop another = new LabTransit.Stop(
        "Обводный канал", 30.32, 59.92, "different-platform");
    private final List<LabTransit.Stop> forward = List.of(
        another, forwardStation,
        new LabTransit.Stop("Лесная", 30.34, 59.98),
        new LabTransit.Stop("Площадь Мужества", 30.36, 60.00),
        new LabTransit.Stop("Север", 30.38, 60.02)
    );
    private final List<LabTransit.Stop> reverse = List.of(
        new LabTransit.Stop("Юг", 30.30, 59.90),
        reverseStation, another,
        new LabTransit.Stop("Лесная", 30.34, 59.98),
        new LabTransit.Stop("Север", 30.38, 60.02)
    );
    private final List<LabTransit.Direction> directions = List.of(
        new LabTransit.Direction(1, "Север", "", forward),
        new LabTransit.Direction(2, "Юг", "", reverse)
    );
    private final LabTransit.Vehicle vehicle = new LabTransit.Vehicle(
        "test:bus", "test-line", "bus", "26", "224", "А222АА",
        30.30, 59.98, 90, 1000, 1000, true, 1);

    private NativeWatchPickerChecks(Instrumentation instrumentation, Activity activity) {
        this.instrumentation = instrumentation;
        this.activity = activity;
        density = activity.getResources().getDisplayMetrics().density;
    }

    static void run(Instrumentation instrumentation, Activity activity) throws Exception {
        NativeWatchPickerChecks check = new NativeWatchPickerChecks(instrumentation, activity);
        check.directionAndFilter();
        check.compactResult();
        check.backCancels();
    }

    private static final class Choice {
        final CountDownLatch completed = new CountDownLatch(1);
        final AtomicReference<LabTransit.Stop> stop = new AtomicReference<>();
        final AtomicInteger picks = new AtomicInteger();
        final AtomicInteger maps = new AtomicInteger();
        final AtomicInteger cancellations = new AtomicInteger();
    }

    private void directionAndFilter() throws Exception {
        Choice choice = new Choice();
        SlintWatchPicker picker = show(false, 0, choice);
        try {
            Surface surface = surface(picker);
            require(ui(surface.field::getHeight) == dp(56),
                "Default watch picker failed to keep the ordinary search layout");
            setQuery(surface, "ЧЕРНАЯ -- РЕЧКА");

            // Editing the search model during a press must not reinterpret
            // the pending pointer release as a tap on a newly matching stop.
            float first = firstNormalStop(surface);
            long downTime = touch(surface, MotionEvent.ACTION_DOWN, centerX(surface), first, 0);
            setQuery(surface, "Обводный");
            touch(surface, MotionEvent.ACTION_UP, centerX(surface), first, downTime);
            assertWaiting(picker, choice, "Changing the query while pressed selected a different stop");

            setQuery(surface, "ЧЕРНАЯ -- РЕЧКА");
            first = firstNormalStop(surface);
            press(surface, centerX(surface), first, true);
            assertWaiting(picker, choice, "A cancelled stop tap selected a destination");

            // Two short terminal labels yield 48dp rows. The second row ends
            // 36dp above the native search field (section title and spacing).
            float secondDirection = ui(surface.field::getTop) - dp(60);
            press(surface, centerX(surface), secondDirection, false);
            assertWaiting(picker, choice, "A direction tab selected a destination");
            require(ui(() -> "ЧЕРНАЯ -- РЕЧКА".contentEquals(surface.field.getText())),
                "Switching directions lost the search filter");

            press(surface, centerX(surface), firstNormalStop(surface), false);
            assertPicked(picker, choice, reverseStation);
        } finally {
            dismiss(picker);
        }
    }

    private void compactResult() throws Exception {
        Choice choice = new Choice();
        SlintWatchPicker picker = show(true, 0, choice);
        try {
            Surface surface = surface(picker);
            int width = ui(surface.scene::getWidth);
            int fullSearchTop = ui(surface.field::getTop);
            // Simulate the constrained window resulting from adjustResize.
            // No IME, hardware keyboard or device configuration is modified.
            ui(() -> {
                picker.getWindow().setLayout(width, dp(330));
                return null;
            });
            await("Watch picker did not reflow its search into compact layout", () ->
                ui(() -> surface.field.getHeight() == dp(48)
                    && surface.field.getTop() < fullSearchTop && surface.scene.getHeight() <= dp(330)));
            require(ui(surface.scene::getHeight) > dp(272),
                "Compact test window is too short for the ordinary footer");
            setQuery(surface, "чёрная речка");

            // The compact scroll skips the direction group for the filter.
            // A single 56dp result aligns against the 68dp fixed footer
            // with an 8dp gap when its preceding content exceeds the viewport.
            float resultY = ui(surface.scene::getHeight) - dp(68 + 8 + 28);
            require(resultY > ui(() -> surface.field.getBottom()),
                "Compact result falls behind the search field");
            press(surface, centerX(surface), resultY, false);
            assertPicked(picker, choice, forwardStation);
        } finally {
            dismiss(picker);
        }
    }

    private void backCancels() throws Exception {
        Choice choice = new Choice();
        SlintWatchPicker picker = show(false, 1, choice);
        try {
            Surface surface = surface(picker);
            setQuery(surface, "нет такой остановки");
            ui(() -> {
                picker.onBackPressed();
                return null;
            });
            require(choice.completed.await(5, TimeUnit.SECONDS), "Back did not cancel watch picker");
            await("Cancelled picker remained visible", () -> ui(() -> !picker.isShowing()));
            require(choice.cancellations.get() == 1 && choice.picks.get() == 0
                && choice.maps.get() == 0, "Back selected a destination");
        } finally {
            dismiss(picker);
        }
    }

    private SlintWatchPicker show(boolean dark, int direction, Choice choice) throws Exception {
        return ui(() -> {
            SlintWatchPicker picker = new SlintWatchPicker(activity, dark, vehicle, forward,
                directions, direction, stop -> {
                    choice.stop.set(stop);
                    choice.picks.incrementAndGet();
                    choice.completed.countDown();
                }, () -> {
                    choice.maps.incrementAndGet();
                    choice.completed.countDown();
                }, () -> {
                    choice.cancellations.incrementAndGet();
                    choice.completed.countDown();
                });
            picker.show();
            return picker;
        });
    }

    private record Surface(SlintScene scene, EditText field, ViewGroup root) {}

    private Surface surface(SlintWatchPicker picker) throws Exception {
        await("Watch picker was not measured in Slint", () -> ui(() -> {
            View decor = picker.getWindow().getDecorView();
            SlintScene scene = childOf(decor, SlintScene.class);
            EditText field = childOf(decor, EditText.class);
            return picker.isShowing() && scene != null && scene.generation() != 0
                && field != null && field.isShown() && field.getWidth() > 0 && field.getHeight() > 0;
        }));
        // The real picker places its native field over the Slint surface.
        return ui(() -> {
            View decor = picker.getWindow().getDecorView();
            SlintScene scene = childOf(decor, SlintScene.class);
            EditText field = childOf(decor, EditText.class);
            require(scene.getParent() == field.getParent(), "Search field did not overlay the Slint picker");
            return new Surface(scene, field, (ViewGroup) scene.getParent());
        });
    }

    private void setQuery(Surface surface, String query) throws Exception {
        ui(() -> {
            surface.field.setText(query);
            return null;
        });
        instrumentation.waitForIdleSync();
        require(ui(() -> query.contentEquals(surface.field.getText())), "Picker lost the entered search text");
    }

    private float firstNormalStop(Surface surface) throws Exception {
        // 56dp row begins 6dp below the fixed search field.
        return ui(surface.field::getBottom) + dp(6 + 28);
    }

    private float centerX(Surface surface) throws Exception {
        return ui(surface.scene::getWidth) / 2f;
    }

    private void press(Surface surface, float x, float y, boolean cancel) throws Exception {
        long downTime = touch(surface, MotionEvent.ACTION_DOWN, x, y, 0);
        touch(surface, cancel ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP, x, y, downTime);
    }

    private long touch(Surface surface, int type, float x, float y, long downTime) throws Exception {
        return ui(() -> {
            long now = SystemClock.uptimeMillis();
            long start = type == MotionEvent.ACTION_DOWN ? now : downTime;
            MotionEvent event = MotionEvent.obtain(start, now, type, x, y, 0);
            try {
                require(surface.root.dispatchTouchEvent(event), "Picker rejected touch type " + type);
            } finally {
                event.recycle();
            }
            return start;
        });
    }

    private void assertWaiting(SlintWatchPicker picker, Choice choice, String message) throws Exception {
        require(ui(picker::isShowing) && choice.completed.getCount() == 1, message);
    }

    private void assertPicked(SlintWatchPicker picker, Choice choice, LabTransit.Stop expected) throws Exception {
        require(choice.completed.await(5, TimeUnit.SECONDS), "Watch picker did not deliver the matching stop");
        require(expected.equals(choice.stop.get()) && choice.picks.get() == 1 && choice.maps.get() == 0
            && choice.cancellations.get() == 0, "Watch picker delivered the wrong platform or multiple callbacks");
        await("Picker remained visible after selecting a stop", () -> ui(() -> !picker.isShowing()));
    }

    private void dismiss(SlintWatchPicker picker) throws Exception {
        ui(() -> {
            if (picker.isShowing()) picker.dismiss();
            return null;
        });
        instrumentation.waitForIdleSync();
    }

    private void await(String message, Callable<Boolean> condition) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 5000;
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.waitForIdleSync();
            if (condition.call()) return;
            SystemClock.sleep(24);
        }
        require(condition.call(), message);
    }

    private static <T extends View> T childOf(View root, Class<T> type) {
        if (type.isInstance(root)) return type.cast(root);
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T match = childOf(group.getChildAt(i), type);
                if (match != null) return match;
            }
        }
        return null;
    }

    private int dp(float value) {
        return Math.round(density * value);
    }

    private static void require(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }

    private <T> T ui(Callable<T> command) throws Exception {
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try { value.set(command.call()); }
            catch (Throwable problem) { failure.set(problem); }
        });
        if (failure.get() != null) throw new AssertionError("Watch picker UI check failed", failure.get());
        return value.get();
    }
}
