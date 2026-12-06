package cgx.coloros;

import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.LinearLayout;
import android.view.animation.DecelerateInterpolator;

/** Lightweight staggered row entrance; uses property transforms only (no per-frame drawing). */
final class RowReveal {
    private RowReveal() { }

    static void revealDeep(View root, float density, long stepMs) {
        if (root instanceof ScrollView) {
            ScrollView scroll = (ScrollView) root;
            if (scroll.getChildCount() > 0) root = scroll.getChildAt(0);
        }
        if (root instanceof LinearLayout && ((LinearLayout) root).getOrientation() == LinearLayout.VERTICAL) {
            reveal(root, density, stepMs);
            return;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) revealDeep(group.getChildAt(i), density, stepMs);
        }
    }

    static void reveal(View root, float density, long stepMs) {
        if (root instanceof ScrollView) {
            ScrollView scroll = (ScrollView) root;
            if (scroll.getChildCount() > 0) root = scroll.getChildAt(0);
        }
        if (!(root instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) root;
        int count = group.getChildCount();
        for (int i = 0; i < count; i++) {
            final View row = group.getChildAt(i);
            if (row == null) continue;
            row.animate().cancel();
            row.setAlpha(0f);
            row.setTranslationY(12f * density);
            row.setScaleX(0.985f);
            row.setScaleY(0.985f);
            row.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                    .setStartDelay(Math.min(320L, i * stepMs))
                    .setDuration(220L)
                    .setInterpolator(new DecelerateInterpolator(1.65f))
                    .start();
        }
    }
}
