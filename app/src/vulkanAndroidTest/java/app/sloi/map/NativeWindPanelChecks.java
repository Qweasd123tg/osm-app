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
    private static final int EXPAND = 1, COLLAPSE = 2, SETTINGS = 3, ABOUT = 4, PROFILE = 5, RETURN = 6, FOLD = 7;
    private final Instrumentation test;
    private final NativeMapActivity activity;
    private final float density;
    private final AtomicInteger command = new AtomicInteger(-1);
    private final AtomicInteger actions = new AtomicInteger();
    private final AtomicInteger mapTaps = new AtomicInteger();

    private FrameLayout fixture, host;
    private NativeWindPanel panel;
    private boolean dark, expanded, hasProfile, profileShowing, returnToPoint;
    private boolean folded;
    private int activeLevel;
    private boolean pendingLevel;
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
        var result = new NativeWindPanel.Model("5,5 м/с", "Ветер в точке",
            "2,3 м/с · 52% от открытого места", "На 10 м · от СЗ · 5,5 м/с",
            "Open-Meteo · прогноз", bearing, band, hours).withScale(openSpeed);
        if (hasProfile) result = result.withProfile(Arrays.asList(
            new NativeWindPanel.Level("103 м", "8 м/с", 90, 2, 1, .9, "7,2 м/с"),
            new NativeWindPanel.Level("66 м", "6 м/с", 45, 1, .75, .9, "7,2 м/с"),
            new NativeWindPanel.Level("42 м", "4 м/с", 0, 0, .50, .6, "4,8 м/с"),
            new NativeWindPanel.Level("27 м", "2 м/с", 20, 0, .25, .3, "2,4 м/с"),
            new NativeWindPanel.Level("17 м", "Здание", Double.NaN, 1, -1, .9, "7,2 м/с"),
            new NativeWindPanel.Level("10 м", "Нет данных", Double.NaN, 1, -1),
            new NativeWindPanel.Level("5,25 м", "0 м/с", Double.NaN, 0, 0),
            new NativeWindPanel.Level("1,75 м", "1 м/с", 70, 0, .125, .25, "2 м/с")
        ), profileShowing, activeLevel, pendingLevel).withFolded(folded);
        return returnToPoint ? result.withReturn() : result;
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
            profileShowing = false;
            folded = false;
            publish();
        } else if (value == PROFILE) {
            profileShowing = !profileShowing;
            if (!profileShowing) folded = false;
            publish();
        } else if (value == RETURN) {
            returnToPoint = false;
            publish();
        } else if (value == FOLD && profileShowing) {
            folded = !folded;
            publish();
        } else if (value >= 200 && value <= 207 && profileShowing) {
            activeLevel = value - 200;
            pendingLevel = true;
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

            // The profile is part of the inspector and leaves enough of the
            // map uncovered to move the probe. Its footer stays fixed in Slint.
            resize(root, 380, 620);
            ui(() -> {
                hasProfile = true;
                activeLevel = 7;
                publish();
                return null;
            });
            await("Profile action was not rendered", () -> ui(() -> childRendered(1)));
            Rect ordinary = bounds(ui(() -> host.getChildAt(1)));
            actionAt(ordinary.centerX() - dp(68), ordinary.bottom - dp(34), PROFILE);
            settled();
            View chart = ui(() -> host.getChildAt(1));
            Rect profile = bounds(chart);
            require(ui(() -> profileShowing && chart instanceof SlintScene && profile.top >= host.getHeight() / 5),
                "Wind profile covered the map or did not use Slint");
            require(ui(() -> containsProfileBars(chart, true) && containsProfileReferences(chart, true)),
                "Dark profile did not draw proportional colored bars and reference markers");
            mapTap(dp(12), dp(80));
            ui(() -> {
                dark = false;
                publish();
                return null;
            });
            settled();
            require(ui(() -> host.getChildAt(1) == chart && containsProfileBars(chart, false) && containsProfileReferences(chart, false)),
                "Theme change replaced or lost the profile chart");
            int rowY = ui(() -> profileReferenceY(chart, false));
            require(rowY >= 0, "Could not locate first reference row");
            int rowHeight = dp(Math.max(36, 30 * activity.getResources().getConfiguration().fontScale));
            int beforeSwipe = actions.get();
            touch(MotionEvent.ACTION_DOWN, profile.left + dp(65), profile.top + rowY);
            touch(MotionEvent.ACTION_MOVE, profile.left + dp(105), profile.top + rowY);
            touch(MotionEvent.ACTION_UP, profile.left + dp(105), profile.top + rowY);
            settled();
            require(actions.get() == beforeSwipe, "Dragging a profile row selected a height");
            actionAt(profile.left + dp(60), profile.top + rowY + rowHeight, 206);
            require(ui(() -> activeLevel == 6 && pendingLevel), "66 m did not become the pending map slice");
            ui(() -> {
                pendingLevel = false;
                publish();
                return null;
            });
            settled();
            Rect afterSelection = bounds(chart);
            actionAt(afterSelection.right - dp(86), afterSelection.top + dp(38), FOLD);
            settled();
            Rect compact = bounds(chart);
            require(ui(() -> folded && profileShowing && activeLevel == 6 && host.getChildAt(1) == chart)
                    && compact.height() <= dp(155) && compact.height() < afterSelection.height() / 2,
                "Compact profile lost selection or did not release map space");
            mapTap(dp(12), dp(80));
            actionAt(compact.centerX() - dp(68), compact.bottom - dp(34), 205);
            settled();
            require(ui(() -> folded && activeLevel == 5 && pendingLevel), "Lower height changed the compact mode");
            Rect lower = bounds(chart);
            actionAt(lower.centerX() + dp(68), lower.bottom - dp(34), 206);
            ui(() -> {
                pendingLevel = false;
                publish();
                return null;
            });
            settled();
            Rect compactAgain = bounds(chart);
            actionAt(compactAgain.right - dp(86), compactAgain.top + dp(38), FOLD);
            settled();
            require(ui(() -> !folded && profileShowing && activeLevel == 6 && host.getChildAt(1) == chart),
                "Unfolding did not restore chart and selected height");
            afterSelection = bounds(chart);
            actionAt(afterSelection.centerX() + dp(68), afterSelection.bottom - dp(34), ABOUT);
            actionAt(afterSelection.centerX() - dp(68), afterSelection.bottom - dp(34), PROFILE);
            settled();
            ui(() -> {
                returnToPoint = true;
                publish();
                return null;
            });
            settled();
            ordinary = bounds(ui(() -> host.getChildAt(1)));
            actionAt(ordinary.centerX() - dp(68), ordinary.bottom - dp(34), RETURN);
            settled();
            ordinary = bounds(ui(() -> host.getChildAt(1)));
            actionAt(ordinary.centerX() - dp(68), ordinary.bottom - dp(34), PROFILE);
            resize(root, 320, 300);
            await("Short profile has no scrollable native inspector", () -> ui(() ->
                host.getChildCount() == 2 && host.getChildAt(1) instanceof ScrollView));
            ScrollView shortProfile = ui(() -> (ScrollView)host.getChildAt(1));
            require(ui(() -> hasText(shortProfile, "103 м") && hasText(shortProfile, "1,75 м")
                && hasText(shortProfile, "Здание") && hasText(shortProfile, "Нет данных")
                && hasDescription(shortProfile, "На высоте 66 м. 6 м/с. По ветру на 45° от севера. На открытом месте 7,2 м/с")
                && hasDescription(shortProfile, "На высоте 17 м. Здание. На открытом месте 7,2 м/с")
                && hasText(shortProfile, "Риска — ветер на открытом месте · север ↑")
                && hasText(shortProfile, "Нажмите на высоту, чтобы увидеть поток")
                && hasText(shortProfile, "Ветер на 66 м")
                && !hasText(shortProfile, "Настройки")),
                "Native profile lost its slice values or accessible directions");
            View blocked = ui(() -> itemWithDescription(shortProfile, "На высоте 17 м. Здание"));
            require(blocked != null && ui(blocked::performClick), "Accessible blocked row was not actionable");
            await("Blocked row did not select the 17 m map slice", () -> ui(() ->
                activeLevel == 3 && pendingLevel && blocked.isSelected()
                    && hasText(shortProfile, "Считаем ветер на 17 м…")
                    && hasDescription(blocked, "На высоте 17 м. Здание. На открытом месте 7,2 м/с. Выбранная высота. Загрузка карты")));
            // Even the extremely narrow Android surface can keep the same
            // accessible height controls and local building status.
            resize(root, 240, 300);
            View foldDown = ui(() -> itemWithDescription(shortProfile, "Свернуть профиль ветра"));
            require(foldDown != null && ui(foldDown::performClick), "Native profile has no fold action");
            await("Native folded inspector lost local building status", () -> ui(() ->
                folded && activeLevel == 3 && host.getChildAt(1) == shortProfile
                    && hasText(shortProfile, "Считаем ветер на 17 м…")
                    && hasText(shortProfile, "Здание")
                    && button(shortProfile, "Ниже · 10 м") != null
                    && button(shortProfile, "Выше · 27 м") != null));
            Button higher = ui(() -> button(shortProfile, "Выше · 27 м"));
            require(ui(higher::performClick), "Native folded neighbor action was disabled");
            await("Native neighbor action did not select 27 meters", () -> ui(() -> folded && activeLevel == 4
                && hasText(shortProfile, "2 м/с") && hasText(shortProfile, "Считаем ветер на 27 м…")));
            View foldUp = ui(() -> itemWithDescription(shortProfile, "Развернуть профиль ветра"));
            require(foldUp != null && ui(foldUp::performClick), "Native profile has no unfold action");
            await("Native compact mode did not reopen the selected chart", () -> ui(() ->
                !folded && profileShowing && activeLevel == 4));
            resize(root, 320, 300);
            Button back = ui(() -> button(shortProfile, "Назад"));
            require(back != null && ui(() -> button(shortProfile, "О модели") != null),
                "Native profile lost its back or information action");
            await("Short chart has no laid-out rows", () -> ui(() ->
                shortProfile.getHeight() > 0 && shortProfile.getChildAt(0).getHeight() > shortProfile.getHeight()));
            ui(() -> {
                shortProfile.fullScroll(View.FOCUS_DOWN);
                return null;
            });
            settled();
            Rect backRect = bounds(back);
            require(backRect.intersect(bounds(shortProfile)) && backRect.height() > dp(24),
                "Native profile footer did not scroll into view");
            actionAt(backRect.centerX(), backRect.centerY(), PROFILE);
            require(ui(() -> !profileShowing), "Back did not restore the ordinary inspector");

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

    private boolean containsProfileBars(View view, boolean dark) {
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            view.draw(new Canvas(bitmap));
            int width = bitmap.getWidth();
            int[] colors = dark ? new int[]{0xffffb76b, 0xffa8c8ff, 0xff62d8d7}
                : new int[]{0xffa65a10, 0xff305fbc, 0xff087f83};
            int[] longest = new int[3];
            // The numeric columns and arrowheads are excluded. The largest
            // solid contiguous run in a chart row is the fill of its track.
            for (int y = dp(145); y < bitmap.getHeight() - dp(64); y++) {
                int[] runs = new int[3];
                for (int x = dp(65); x < width - dp(105); x++) {
                    int pixel = bitmap.getPixel(x, y);
                    for (int i = 0; i < colors.length; i++) {
                        int color = colors[i];
                        if (Math.abs(Color.red(pixel)-Color.red(color)) < 18
                                && Math.abs(Color.green(pixel)-Color.green(color)) < 18
                                && Math.abs(Color.blue(pixel)-Color.blue(color)) < 18) {
                            longest[i] = Math.max(longest[i], ++runs[i]);
                        } else runs[i] = 0;
                    }
                }
            }
            return longest[0] > dp(50) && longest[1] > dp(35) && longest[2] > dp(23)
                && longest[0] > longest[1] && longest[1] > longest[2];
        } finally {
            bitmap.recycle();
        }
    }

    private boolean containsProfileReferences(View view, boolean dark) {
        return profileReferenceY(view, dark) >= 0;
    }

    private int profileReferenceY(View view, boolean dark) {
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            view.draw(new Canvas(bitmap));
            int step = dp(Math.max(36, 30 * activity.getResources().getConfiguration().fontScale));
            int width = bitmap.getWidth();
            int strong = dark ? 0xffffb76b : 0xffa65a10;
            int empty = dark ? 0xff2a2f38 : 0xfff0f3f8;
            // The first two fixture slices share the same reference value.
            // One mark crosses its filled bar, the other the empty track.
            for (int y = dp(145); y < bitmap.getHeight() - dp(64) - step; y++) {
                for (int x = width / 2; x < width - dp(105); x++) {
                    if (!similar(bitmap.getPixel(x-dp(5), y), strong)
                            || !similar(bitmap.getPixel(x-dp(5), y+step), empty)) continue;
                    if (marker(bitmap, x, y) && marker(bitmap, x, y+step)) return y;
                }
            }
            return -1;
        } finally {
            bitmap.recycle();
        }
    }

    private boolean marker(Bitmap bitmap, int x, int y) {
        int radius = dp(2);
        boolean core = false, edge = false;
        for (int dx = -radius; dx <= radius; dx++) {
            int pixel = bitmap.getPixel(x+dx, y);
            int r = Color.red(pixel), g = Color.green(pixel), b = Color.blue(pixel);
            core |= r < 140 && g < 140 && b < 145 && Math.abs(r-b) < 55 && Math.abs(g-b) < 55;
            edge |= r > 185 && g > 185 && b > 185;
        }
        return core && edge;
    }

    private static boolean similar(int first, int second) {
        return Math.abs(Color.red(first)-Color.red(second)) < 22
            && Math.abs(Color.green(first)-Color.green(second)) < 22
            && Math.abs(Color.blue(first)-Color.blue(second)) < 22;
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

    private static View itemWithDescription(View view, String start) {
        CharSequence description = view.getContentDescription();
        if (description != null && description.toString().startsWith(start)) return view;
        if (view instanceof ViewGroup group) for (int i = 0; i < group.getChildCount(); i++) {
            View item = itemWithDescription(group.getChildAt(i), start);
            if (item != null) return item;
        }
        return null;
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
