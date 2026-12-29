package app.sloi.map;

import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A small on-map editor. Only the card consumes touches, so a second tap,
 * panning along the street and zooming never have to dismiss a dialog. */
final class NativeSkatePanel {
    private static final int WRAP = -2, MATCH = -1;
    private final NativeMapActivity screen;
    private final LabControls host;
    private final Runnable close, undo, reset, review;
    private LinearLayout card, actions;
    private TextView title, hint;
    private Button undoButton, resetButton, next;
    private boolean night;

    NativeSkatePanel(NativeMapActivity screen, Runnable close, Runnable undo, Runnable reset, Runnable review) {
        this.screen = screen;
        this.host = screen.controls();
        this.close = close;
        this.undo = undo;
        this.reset = reset;
        this.review = review;
    }

    private int dp(float n) { return Math.round(n * screen.getResources().getDisplayMetrics().density); }

    private GradientDrawable surface(int fill, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private Button button(String label, int fill, int ink, Runnable action) {
        Button button = SlintRender.button(screen);
        button.setText(label);
        button.setTextSize(14);
        button.setTextColor(ink);
        button.setPadding(dp(4),dp(5),dp(4),dp(5));
        button.setGravity(Gravity.CENTER);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x26000000 | (ink & 0xffffff)),
            surface(fill,24), null));
        button.setOnClickListener(v -> { if (card != null && v.isShown()) action.run(); });
        return button;
    }

    private void create(boolean dark) {
        night = dark;
        MaterialPalette colors = MaterialPalette.of(dark);
        card = new LinearLayout(screen);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        card.setBackground(surface(colors.container, 28));
        card.setElevation(dp(6));
        card.setPadding(dp(12),dp(6),dp(12),dp(12));
        LinearLayout row = new LinearLayout(screen);
        row.setGravity(Gravity.CENTER_VERTICAL);
        title = SlintRender.text(screen);
        title.setPadding(dp(6),0,0,0);
        title.setTextSize(17);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextColor(colors.ink);
        row.addView(title, new LinearLayout.LayoutParams(0,WRAP,1));
        Button exit = button("",colors.high,colors.ink,close);
        exit.setPadding(dp(13),0,dp(13),0);
        exit.setContentDescription("Закрыть редактор покрытия");
        SlintRender.icon(exit,"CLOSE",colors.ink,dp(22));
        row.addView(exit,dp(48),dp(48));
        card.addView(row,MATCH,WRAP);
        hint = SlintRender.text(screen);
        hint.setTextSize(14);
        hint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        hint.setPadding(dp(6),dp(2),dp(6),dp(4));
        card.addView(hint,MATCH,WRAP);
        actions = new LinearLayout(screen);
        actions.setPadding(0,dp(8),0,0);
        undoButton = button("Отменить", colors.highest, colors.ink, undo);
        resetButton = button("Очистить", colors.highest, colors.ink, reset);
        next = button("Далее", colors.primary, colors.onPrimary, review);
        for (Button button : new Button[]{undoButton, resetButton, next}) {
            var layout = new LinearLayout.LayoutParams(0, MATCH, button == next ? .89f : 1);
            if (button != undoButton) layout.setMarginStart(dp(6));
            actions.addView(button, layout);
        }
        card.addView(actions,MATCH,WRAP);
        // LabControls already has the safe drawing insets.
        var params = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        params.setMargins(dp(12), 0, dp(12), dp(12));
        card.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            int width = host.getWidth()-host.getPaddingLeft()-host.getPaddingRight();
            int target = width > dp(480) ? dp(456) : MATCH;
            if (params.width != target) { params.width = target; v.setLayoutParams(params); }
        });
        host.addView(card, params);
        if (ValueAnimator.areAnimatorsEnabled()) {
            card.setTranslationY(dp(16));
            card.setAlpha(0);
            card.animate().alpha(1).translationY(0).setDuration(210).setInterpolator(SlintMotion.SPATIAL).start();
        }
    }

    void show(boolean dark, NativeSkateDraft draft, boolean replacing, String error) {
        if (card != null && dark != night) hide();
        if (card == null) create(dark);
        var selected = draft.selection();
        boolean has = selected != null;
        boolean busy = draft.busy();
        title.setText(has ? NativeSkateDraft.kind(selected.first().part().tags().kind()) + " · "
            + NativeSkateDraft.distance(NativeOutdoorRoads.length(selected.points()))
            : replacing ? "Изменить границы" : "Покрытие для скейта");
        String prompt = !has ? "Коснитесь дороги или тротуара на карте"
            : draft.refined() ? "Коснитесь линии, чтобы сдвинуть конец"
            : "Выберите второй конец на карте или оцените этот участок";
        hint.setTextColor(error == null ? MaterialPalette.of(dark).muted : MaterialPalette.of(dark).error);
        hint.setText(error != null ? error : busy ? "Выбираем участок…" : prompt);
        actions.setVisibility(has || draft.hasUndo() ? View.VISIBLE : View.GONE);
        resetButton.setVisibility(has ? View.VISIBLE : View.GONE);
        next.setVisibility(has ? View.VISIBLE : View.GONE);
        undoButton.setEnabled(draft.hasUndo());
        undoButton.setText(!has ? "Вернуть участок" : "Отменить");
        undoButton.setContentDescription(!has ? "Вернуть участок" : "Отменить последнее касание");
        next.setEnabled(!busy);
        next.setAlpha(busy ? .5f : 1);
    }

    void hide() {
        if (card == null) return;
        card.animate().cancel();
        host.removeView(card);
        card = actions = null;
        title = hint = null;
        undoButton = resetButton = next = null;
    }
}
