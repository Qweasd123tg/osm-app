package app.sloi.map;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ScrollView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Drives the actual Android/Slint wind inspector with a local forecast.
 * The backing view checks hit routing in the same hierarchy as the map host. */
final class NativeWindPanelChecks {
    private static final int EXPAND = 1, COLLAPSE = 2, SETTINGS = 3, ABOUT = 4;
    private final Instrumentation test;
    private final NativeMapActivity activity;
    private final float density;
    private final AtomicInteger command = new AtomicInteger(-1);
    private final AtomicInteger actions = new AtomicInteger();
    private final AtomicInteger mapTaps = new AtomicInteger();

    private FrameLayout fixture, host;
    private NativeWindPanel panel;
    private boolean dark, expanded;
    private int selected;
    private double bearing = 90, openSpeed = Double.NaN;
    private int band = 1;
    private long downTime;

    static void check(Instrumentation test, NativeMapActivity activity) throws Exception {
        new NativeWindPanelChecks(test, activity).exercise();
    }

    private NativeWindPanelChecks(Instrumentation test, NativeMapActivity activity) {
        this.test = test;
        this.activity = activity;
        density = activity.getResources().getDisplayMetrics().density;
    }

    private NativeWindPanel.Model model() {
        List<NativeWindPanel.Hour> hours = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String label = i == 0 ? "Сейчас" : (12 + i) + ":00";
            hours.add(new NativeWindPanel.Hour(label, i + ",5", i == selected));
        }
        return new NativeWindPanel.Model("5,5 м/с", "Ветер в точке",
            "2,3 м/с · 52% от открытого места", "На 10 м · от СЗ · 5,5 м/с",
            "Open-Meteo · прогноз", bearing, band, hours).withScale(openSpeed);
    }

    private void publish() {
        panel.update(model(), dark, expanded);
    }

    private void choose(int value) {
        command.set(value);
        actions.incrementAndGet();
        if (value == EXPAND) {
            expanded = true;
            publish();
        } else if (value == COLLAPSE) {
            expanded = false;
            publish();
        } else if (value >= 100 && value < 112) {
            selected = value - 100;
            publish();
        }
    }

    private void exercise() throws Exception {
        FrameLayout root = ui(() -> (FrameLayout) activity.findViewById(android.R.id.content));
        try {
            ui(() -> {
                require(SlintRender.available(activity), "Wind check requires Slint UI");
                fixture = new FrameLayout(activity);
                fixture.setElevation(dp(32));
                View map = new View(activity);
                map.setBackgroundColor(Color.rgb(218, 230, 224));
                map.setOnTouchListener((v, touch) -> {
                    if (touch.getActionMasked() == MotionEvent.ACTION_UP) mapTaps.incrementAndGet();
                    return true;
                });
                fixture.addView(map, new FrameLayout.LayoutParams(-1, -1));
                host = new FrameLayout(activity);
                host.setClickable(false);
                host.setFocusable(false);
                fixture.addView(host, new FrameLayout.LayoutParams(-1, -1));
                root.addView(fixture, new FrameLayout.LayoutParams(
                    Math.min(root.getWidth(), dp(380)), Math.min(root.getHeight(), dp(620)), Gravity.CENTER));
                panel = new NativeWindPanel(activity, host, this::choose);
                publish();
                return null;
            });
            await("Collapsed wind chip was not rendered", () -> ui(() ->
                host.getChildCount() == 1 && childRendered(0)));
            SlintScene chip = ui(() -> (SlintScene) host.getChildAt(0));
            Rect chipRect = bounds(chip);
            require(chipRect.width() >= dp(60) && chipRect.height() >= dp(48),
                "Wind chip lost its minimum touch target");
            require(ui(panel::coveredHeight) == 0, "Collapsed wind chip reported a covered map");
            click(chipRect.centerX(), chipRect.centerY(), true);
            require(actions.get() == 0, "Cancelled chip tap opened the panel");
            mapTap(dp(12), chipRect.centerY());

            // The active chip is a real rendered snapshot, including the
            // compass bearing. A data-only refresh must redraw it in place.
            settled();
            int before = ui(() -> pixels(chip));
            ui(() -> {
                bearing = 200;
                band = 2;
                publish();
                return null;
            });
            settled();
            require(ui(() -> host.getChildAt(0) == chip && pixels(chip) != before),
                "Wind snapshot did not update the same chip");

            actionAt(chipRect.centerX(), chipRect.centerY(), EXPAND);
            await("Expanded wind inspector was not rendered", () -> ui(() ->
                host.getChildCount() == 2 && childRendered(1)));
            SlintScene body = ui(() -> (SlintScene)host.getChildAt(1));
            Rect card = bounds(body);
            require(card.height() >= dp(230), "Wind inspector has no room for forecast controls");
            require(ui(panel::coveredHeight) >= card.height(), "Wind inspector did not reserve its covered area");
            mapTap(dp(12), (chipRect.bottom + card.top) / 2);

            int ordinaryHeight = card.height(), ordinaryBottom = card.bottom;
            ui(() -> {
                openSpeed = 2.45;
                publish();
                return null;
            });
            settled();
            card = bounds(body);
            require(card.height() - ordinaryHeight >= dp(10) && card.bottom == ordinaryBottom,
                "Speed legend did not reserve its own height above the unchanged footer");
            require(ui(() -> host.getChildAt(1) == body && containsSpeedRamp(body, false)),
                "Quantitative light legend was not rendered left-to-right");

            // The forecast row is 62dp high and sits just above the fixed
            // 64dp footer. Its labels should be clickable and horizontally scrollable.
            float hourY = card.bottom - dp(95);
            float firstX = card.left + dp(45);
            actionAt(firstX, hourY, 100);
            int oldActions = actions.get();
            click(firstX, hourY, true);
            require(actions.get() == oldActions, "Cancelled hour tap selected a forecast");

            float startX = card.right - dp(26);
            float endX = card.left + dp(25);
            touch(MotionEvent.ACTION_DOWN, startX, hourY);
            for (int i = 1; i <= 10; i++) {
                SystemClock.sleep(24);
                touch(MotionEvent.ACTION_MOVE, startX + (endX - startX) * i / 10f, hourY);
            }
            SystemClock.sleep(180);
            touch(MotionEvent.ACTION_MOVE, endX, hourY);
            touch(MotionEvent.ACTION_UP, endX, hourY);
            settled();
            require(actions.get() == oldActions, "Scrolling the forecast selected an hour");

            float visibleX = hourHit(card, hourY);
            int picked = command.get();
            require(picked > 100 && picked < 112, "Clock row did not scroll to later hours");

            // The selected row and scroll offset survive a weather update,
            // a new probe direction and a different theme.
            ui(() -> {
                bearing = 315;
                band = 0;
                dark = true;
                publish();
                return null;
            });
            settled();
            require(ui(() -> host.getChildAt(1) == body && selected == picked - 100),
                "Wind refresh replaced the inspector or selected hour");
            require(ui(() -> containsSpeedRamp(body, true)),
                "Quantitative dark legend did not update its palette");
            actionAt(visibleX, hourY, picked);
            actionAt(card.centerX() - dp(68), card.bottom - dp(34), ABOUT);
            actionAt(card.centerX() + dp(68), card.bottom - dp(34), SETTINGS);

            float closeX = card.right - dp(38);
            float closeY = card.top + dp(38);
            oldActions = actions.get();
            click(closeX, closeY, true);
            require(actions.get() == oldActions && ui(() -> host.getChildCount() == 2),
                "Cancelled close removed the inspector");
            actionAt(closeX, closeY, COLLAPSE);
            await("Collapsed wind inspector stayed attached", () -> ui(() ->
                host.getChildCount() == 1 && panel.coveredHeight() == 0));
            require(ui(() -> body.generation() == 0 && !body.pendingFrame()),
                "Closed wind inspector retained a Slint buffer or animation");
            mapTap(dp(12), dp(240));

            // Reflow to an ordinary narrow phone first, then a short window
            // where the native scrollable inspector keeps its actions reachable.
            resize(root, 320, 620);
            await("Wind chip was clipped at compact width", () -> ui(() ->
                host.getWidth() <= dp(320) && childRendered(0)));
            SlintScene narrowChip = ui(() -> (SlintScene) host.getChildAt(0));
            chipRect = bounds(narrowChip);
            require(chipRect.left >= 0 && chipRect.right <= ui(host::getWidth),
                "Compact wind chip leaves the viewport");
            actionAt(chipRect.centerX(), chipRect.centerY(), EXPAND);
            await("Narrow wind inspector was not rendered", () -> ui(() ->
                host.getChildCount() == 2 && childRendered(1)));
            Rect narrow = bounds(ui(() -> host.getChildAt(1)));
            require(narrow.left >= dp(8) && narrow.right <= ui(host::getWidth) - dp(8),
                "Narrow wind inspector lost its map margins");

            resize(root, 320, 300);
            await("Short window has no scrollable native wind inspector", () -> ui(() ->
                host.getChildCount() == 2 && host.getChildAt(1) instanceof ScrollView));
            ScrollView fallback = ui(() -> (ScrollView)host.getChildAt(1));
            require(ui(() -> hasText(fallback, "0 м/с")
                && hasText(fallback, "2,5 м/с") && hasText(fallback, "≥ 4,9 м/с")
                && hasDescription(fallback, "Шкала скорости у земли")),
                "Accessible native inspector lost its quantitative legend");
            Button settings = ui(() -> button(fallback, "Настройки"));
            require(settings != null, "Native wind inspector lost its settings action");
            Button about = ui(() -> button(fallback, "О модели"));
            require(about != null, "Native wind inspector lost its model information");
            await("Short inspector has no laid-out content", () -> ui(() ->
                fallback.getHeight() > 0 && fallback.getChildAt(0).getHeight() > fallback.getHeight()));
            Rect box = bounds(fallback);
            int start = box.bottom - dp(15), end = box.top + dp(10);
            touch(MotionEvent.ACTION_DOWN, box.centerX(), start);
            for (int step = 1; step <= 10; step++) {
                SystemClock.sleep(22);
                touch(MotionEvent.ACTION_MOVE, box.centerX(), start + (end - start) * step / 10f);
            }
            touch(MotionEvent.ACTION_UP, box.centerX(), end);
            settled();
            require(ui(fallback::getScrollY) > 0, "Swipe did not scroll the Android inspector");
            Rect visible = bounds(settings);
            Rect fallbackBounds = bounds(fallback);
            require(visible.intersect(fallbackBounds) && visible.height() > dp(24),
                "Wind settings " + visible + " outside " + fallbackBounds + " after scroll "
                    + ui(fallback::getScrollY));
            actionAt(visible.centerX(), visible.centerY(), SETTINGS);
            mapTap(dp(10), dp(70));

            ui(() -> {
                panel.hide();
                return null;
            });
            require(ui(() -> host.getChildCount() == 0 && panel.coveredHeight() == 0),
                "Hiding wind left a touch surface over the map");
            mapTap(dp(70), dp(70));

        } finally {
            ui(() -> {
                if (panel != null) panel.close();
                if (fixture != null) root.removeView(fixture);
                return null;
            });
            test.waitForIdleSync();
        }
    }

    private boolean childRendered(int index) {
        if (host.getChildCount() <= index) return false;
        return host.getChildAt(index) instanceof SlintScene scene
            && scene.getWidth() > 0 && scene.getHeight() > 0 && scene.generation() != 0;
    }

    private static int pixels(View view) {
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            view.draw(new Canvas(bitmap));
            int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
            bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
            return Arrays.hashCode(pixels);
        } finally {
            bitmap.recycle();
        }
    }

    private boolean containsSpeedRamp(View view, boolean dark) {
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            view.draw(new Canvas(bitmap));
            int pad = dp(view.getWidth() < dp(336) ? 12 : 16);
            int width = view.getWidth() - 2 * pad;
            int[] columns = {pad + Math.round(width * .25f), pad + Math.round(width * .50f),
                pad + Math.round(width * .62f), pad + Math.round(width * .95f)};
            int[] expected = dark ? new int[]{0xff57e1da, 0xff95c0ff, 0xffffc071, 0xffff916f}
                : new int[]{0xff00989c, 0xff175ed5, 0xffdb5a0c, 0xffc43c25};
            for (int y = dp(70); y < view.getHeight() - dp(90); y++) {
                boolean matches = true;
                for (int i = 0; i < columns.length; i++) {
                    int pixel = bitmap.getPixel(columns[i], y);
                    int color = expected[i];
                    matches &= Math.abs(Color.red(pixel) - Color.red(color)) < 28
                        && Math.abs(Color.green(pixel) - Color.green(color)) < 28
                        && Math.abs(Color.blue(pixel) - Color.blue(color)) < 28;
                }
                if (matches) return true;
            }
            return false;
        } finally {
            bitmap.recycle();
        }
    }

    private static boolean hasText(View view, String label) {
        if (view instanceof android.widget.TextView item && label.contentEquals(item.getText())) return true;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++)
            if (hasText(group.getChildAt(i), label)) return true;
        return false;
    }

    private static boolean hasDescription(View view, String start) {
        CharSequence description = view.getContentDescription();
        if (description != null && description.toString().startsWith(start)) return true;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++)
            if (hasDescription(group.getChildAt(i), start)) return true;
        return false;
    }

    private static Button button(View view, String label) {
        if (view instanceof Button item && label.contentEquals(item.getText())) return item;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            Button child = button(group.getChildAt(i), label);
            if (child != null) return child;
        }
        return null;
    }

    private Rect bounds(View view) throws Exception {
        return ui(() -> {
            // The local viewport of a ScrollView begins at its scroll offset.
            // offsetDescendantRectToMyCoords subtracts that offset exactly once.
            Rect rect = new Rect();
            view.getDrawingRect(rect);
            fixture.offsetDescendantRectToMyCoords(view, rect);
            return rect;
        });
    }

    private void resize(FrameLayout root, int width, int height) throws Exception {
        ui(() -> {
            fixture.setLayoutParams(new FrameLayout.LayoutParams(Math.min(dp(width), root.getWidth()),
                Math.min(dp(height), root.getHeight()), Gravity.CENTER));
            return null;
        });
        settled();
    }

    private float hourHit(Rect card, float y) throws Exception {
        for (int delta : new int[]{0, 8, -8, 18}) {
            float x = card.left + dp(45 + delta);
            int before = actions.get();
            click(x, y, false);
            if (actions.get() != before) {
                require(actions.get() == before + 1, "Multiple actions from one hour tap");
                return x;
            }
        }
        throw new AssertionError("No forecast hour available in the scrolled row");
    }

    private void actionAt(float x, float y, int expected) throws Exception {
        int before = actions.get();
        click(x, y, false);
        // Framework Button.performClick() is posted at the end of the UP event.
        // Slint dispatches synchronously. Wait for both to reach the same boundary.
        await("No wind action " + expected + " at " + x + ", " + y, () -> actions.get() > before);
        require(command.get() == expected && actions.get() == before + 1,
            "Wind action mismatch. Wanted " + expected + ", got " + command.get());
    }

    private void mapTap(float x, float y) throws Exception {
        int before = mapTaps.get(), priorActions = actions.get();
        click(x, y, false);
        require(mapTaps.get() == before + 1 && actions.get() == priorActions,
            "The wind overlay intercepted a map tap outside its cards");
    }

    private void click(float x, float y, boolean cancel) throws Exception {
        touch(MotionEvent.ACTION_DOWN, x, y);
        SystemClock.sleep(36);
        touch(cancel ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP, x, y);
    }

    private void touch(int type, float x, float y) throws Exception {
        ui(() -> {
            long now = SystemClock.uptimeMillis();
            if (type == MotionEvent.ACTION_DOWN) downTime = now;
            MotionEvent event = MotionEvent.obtain(downTime, now, type, x, y, 0);
            try {
                require(fixture.dispatchTouchEvent(event), "Wind fixture rejected gesture type " + type);
            } finally {
                event.recycle();
            }
            return null;
        });
    }

    private void settled() {
        SystemClock.sleep(650);
        test.waitForIdleSync();
    }

    private void await(String message, Callable<Boolean> condition) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 5000;
        while (SystemClock.uptimeMillis() < deadline) {
            test.waitForIdleSync();
            if (condition.call()) return;
            SystemClock.sleep(24);
        }
        require(condition.call(), message);
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private <T> T ui(Callable<T> call) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        test.runOnMainSync(() -> {
            try { result.set(call.call()); }
            catch (Throwable problem) { failure.set(problem); }
        });
        if (failure.get() != null) throw new AssertionError("Native wind panel UI check failed", failure.get());
        return result.get();
    }
}
