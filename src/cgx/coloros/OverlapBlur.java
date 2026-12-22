package cgx.coloros;

import android.animation.ValueAnimator;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * v4.8.1: while a slider is stretched over its neighbours (the rubber band at either end), the tiles it covers
 * get a soft blur that grows with the overlap and fades out when the slider springs back. Nothing is removed or
 * hidden; the slider still draws on top. Uses RenderEffect (Android 12+), so older versions simply skip it.
 */
final class OverlapBlur {
    private final View slider;
    private final HashMap<View, float[]> map = new HashMap<>();   // view -> {applied radius, radius wanted this pass}
    private ValueAnimator fade;
    private int pass;
    private final HashMap<View, Integer> seen = new HashMap<>();

    OverlapBlur(View slider) { this.slider = slider; }

    private float dp(float v) { return v * slider.getResources().getDisplayMetrics().density; }

    void update() {
        if (Build.VERSION.SDK_INT < 31) return;
        try {
            if (!(slider.getParent() instanceof ViewGroup)) return;
            if (fade != null) { fade.cancel(); fade = null; }
            ViewGroup p = (ViewGroup) slider.getParent();
            float sx = slider.getScaleX(), sy = slider.getScaleY();
            float l = slider.getLeft() + slider.getTranslationX() + slider.getPivotX() * (1f - sx);
            float t = slider.getTop() + slider.getTranslationY() + slider.getPivotY() * (1f - sy);
            float r = l + slider.getWidth() * sx, b = t + slider.getHeight() * sy;
            float unit = dp(26), maxR = dp(12);
            pass++;
            for (int i = 0; i < p.getChildCount(); i++) {
                View v = p.getChildAt(i);
                if (v == slider || v.getVisibility() != View.VISIBLE || v.getWidth() == 0) continue;
                float vl = v.getLeft() + v.getTranslationX(), vt = v.getTop() + v.getTranslationY();
                float vr = vl + v.getWidth(), vb = vt + v.getHeight();
                float ow = Math.min(r, vr) - Math.max(l, vl), oh = Math.min(b, vb) - Math.max(t, vt);
                if (ow <= 0f || oh <= 0f) continue;
                // overlap that already exists at rest (the slider's own cell) is not a "pass-over"
                float rw = Math.min(slider.getRight(), vr) - Math.max(slider.getLeft(), vl);
                float rh = Math.min(slider.getBottom(), vb) - Math.max(slider.getTop(), vt);
                if (rw > 0f && rh > 0f) continue;
                float k = Math.max(0f, Math.min(1f, Math.min(ow, oh) / unit));
                k = k * k * (3f - 2f * k);
                apply(v, k * maxR);
                seen.put(v, pass);
            }
            Iterator<Map.Entry<View, float[]>> it = map.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<View, float[]> en = it.next();
                Integer sp = seen.get(en.getKey());
                if (sp == null || sp != pass) { apply(en.getKey(), 0f); if (en.getValue()[0] == 0f) it.remove(); }
            }
        } catch (Throwable ignore) { }
    }

    private void apply(View v, float rad) {
        float[] st = map.get(v);
        if (st == null) { if (rad < 0.5f) return; st = new float[]{0f}; map.put(v, st); }
        if (Math.abs(rad - st[0]) < 0.6f && !(rad == 0f && st[0] != 0f)) return;
        st[0] = rad < 0.5f ? 0f : rad;
        v.setRenderEffect(st[0] == 0f ? null : RenderEffect.createBlurEffect(st[0], st[0], Shader.TileMode.CLAMP));
    }

    /** Finger lifted: the blur eases out while the slider springs back. */
    void release() {
        if (Build.VERSION.SDK_INT < 31 || map.isEmpty()) return;
        try {
            if (fade != null) fade.cancel();
            final HashMap<View, Float> start = new HashMap<>();
            for (Map.Entry<View, float[]> en : map.entrySet()) start.put(en.getKey(), en.getValue()[0]);
            fade = ValueAnimator.ofFloat(1f, 0f);
            fade.setDuration(340L);
            fade.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator a) {
                    float f = (float) a.getAnimatedValue();
                    for (Map.Entry<View, Float> en : start.entrySet()) apply(en.getKey(), en.getValue() * f);
                }
            });
            fade.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator a) { clearAll(); }
            });
            fade.start();
        } catch (Throwable t) { clearAll(); }
    }

    void clearAll() {
        try { for (View v : map.keySet()) v.setRenderEffect(null); } catch (Throwable ignore) { }
        map.clear();
        seen.clear();
    }
}
