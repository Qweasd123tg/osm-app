package app.sloi.map;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.function.IntConsumer;

import static app.sloi.map.NativeWindPanel.Model;

/**
 * Resize just the bottom sheet. Slint lays out the new height once; the
 * compositor moves the top edge, keeping the map camera and bottom inset fixed.
 */
final class NativeWindPanelMotion implements View.OnTouchListener {
    private final FrameLayout host;
    private final NativeWindPanel panel;
    private final IntConsumer choose;
    private final float density;
    private final int slop;
    private final ViewOutlineProvider edge = new ViewOutlineProvider() {
        @Override public void getOutline(View v, Outline outline) {
            int bottom = Math.max(1, v.getHeight() - Math.max(0, Math.round(v.getTranslationY())));
            outline.setRoundRect(0, 0, v.getWidth(), bottom, 28*density);
        }
    };
    private View animated;
    private ImageView outgoing;
    private Model model;
    private int pointer = -1;
    private float x, y;
    private long started;
    private boolean dragged;

    NativeWindPanelMotion(FrameLayout host, NativeWindPanel panel, IntConsumer choose) {
        this.host = host;
        this.panel = panel;
        this.choose = choose;
        density = host.getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(host.getContext()).getScaledTouchSlop();
    }

    void update(Model before, Model after, boolean dark, boolean inspect) {
        View old = panel.inspectorView();
        boolean change = inspect && before != null && old instanceof SlintScene && old.isLaidOut()
            && !before.returnToPoint() && !after.returnToPoint()
            && (before.profileShowing() != after.profileShowing() || before.folded() != after.folded());
        boolean shrinking = change && before.profileShowing() && !before.folded();
        boolean animate = change && ValueAnimator.areAnimatorsEnabled();
        int visible = change ? old.getHeight() - Math.round(old.getTranslationY()) : 0;
        if (change || !inspect || after.returnToPoint()) stop();
        if (animate && shrinking) capture(old, visible);
        model = after;
        panel.update(after, dark, inspect);
        View card = panel.inspectorView();
        if (card instanceof SlintScene) card.setOnTouchListener(this);
        if (!animate || card != old) {
            if (old != card) stop();
            return;
        }
        int height = card.getLayoutParams().height;
        if (height > visible && outgoing == null) {
            slide(card, height - visible, 0, false);
        } else if (outgoing != null) {
            slide(outgoing, old.getHeight() - visible, Math.max(0, old.getHeight() - height), true);
        }
    }

    // During contraction the real scene already has its final short height.
    // The temporary, non-interactive copy only covers the outgoing chart.
    private void capture(View card, int visible) {
        int w = card.getWidth(), h = card.getHeight();
        if (w < 1 || h < 1 || visible < 1 || (long)w*h > 2_000_000) return;
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        card.draw(new Canvas(bitmap));
        outgoing = new ImageView(host.getContext());
        outgoing.setImageBitmap(bitmap);
        outgoing.setClipToOutline(true);
        outgoing.layout(card.getLeft(), card.getTop(), card.getRight(), card.getBottom());
        host.getOverlay().add(outgoing);
    }

    private void slide(View view, float from, float to, boolean fade) {
        animated = view;
        view.setOutlineProvider(edge);
        view.setTranslationY(from);
        view.invalidateOutline();
        view.animate().translationY(to).setDuration(292).setInterpolator(MaterialMotion.SLOW_EFFECTS)
            .setUpdateListener(a -> {
                view.invalidateOutline();
                if (fade) view.setAlpha(Math.min(1, 2.3f*(1-a.getAnimatedFraction())));
            }).withEndAction(this::stop).start();
    }

    void stop() {
        pointer = -1;
        if (animated != null) {
            animated.animate().setUpdateListener(null).cancel();
            animated = null;
        }
        if (outgoing != null) {
            host.getOverlay().remove(outgoing);
            outgoing.setImageDrawable(null);
            outgoing = null;
        }
        View card = panel.inspectorView();
        if (card != null && card.getOutlineProvider() == edge) {
            card.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
            card.setTranslationY(0);
            card.invalidateOutline();
        }
    }

    // Only the free area of the header owns a vertical drag. The graph,
    // forecast, close and expand controls keep their regular Slint gestures.
    @Override public boolean onTouch(View v, MotionEvent event) {
        int type = event.getActionMasked();
        if (type == MotionEvent.ACTION_DOWN) {
            if (model == null || !model.profileShowing() || event.getY() > panel.headerHeight()
                    || event.getX() > v.getWidth()-128*density) return false;
            stop();
            pointer = event.getPointerId(0);
            started = event.getEventTime();
            x = event.getRawX();
            y = event.getRawY();
            dragged = false;
            return true;
        }
        if (pointer == -1) return false;
        if (event.getPointerCount() > 1 || event.getPointerId(0) != pointer) type = MotionEvent.ACTION_CANCEL;
        float travel = (event.getRawY()-y) * (model.folded() ? -1 : 1);
        if (type == MotionEvent.ACTION_MOVE || type == MotionEvent.ACTION_UP) {
            if (!dragged && travel > slop && travel > Math.abs(event.getRawX()-x)) dragged = true;
            if (dragged && ValueAnimator.areAnimatorsEnabled()) {
                v.setOutlineProvider(edge);
                v.setTranslationY(model.folded() ? -Math.min(14*density, Math.max(0, travel)*.20f)
                    : Math.max(0, Math.min(v.getHeight()-110*density, travel)));
                v.invalidateOutline();
            }
        }
        if (type == MotionEvent.ACTION_UP || type == MotionEvent.ACTION_CANCEL) {
            pointer = -1;
            if (type == MotionEvent.ACTION_UP && dragged
                    && SlintMotion.dismissDrag(travel/density, v.getHeight()/density, event.getEventTime()-started)) {
                choose.accept(7);
            } else if (v.getTranslationY() != 0 && ValueAnimator.areAnimatorsEnabled()) {
                slide(v, v.getTranslationY(), 0, false);
            } else stop();
        }
        return true;
    }
}
