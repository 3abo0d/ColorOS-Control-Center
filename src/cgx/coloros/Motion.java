package cgx.coloros;

import android.content.SharedPreferences;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import java.util.WeakHashMap;

/** v4.1.0: shared settings and helpers for the fly-in / fly-out open and close motion. */
final class Motion {
    static boolean fly = true, railFly = true, glint = true, snap = true;
    static int snapPct = 50;
    /** Closing is critically damped and fast (Samsung: response 0.30 s, damping 1.0). */
    static final float CLOSE_K = 520f, CLOSE_R = 0.95f;
    static int feel = 1;
    /** Background zoom spring: critically damped, settles in roughly a quarter second. */
    static final float ZOOM_K = 800f;
    static float zoom = 0.07f;
    /** Pages opened with morphPage, so flyOut can shrink them back into their tile. */
    private static final WeakHashMap<View, Morph> MORPHS = new WeakHashMap<>();

    private Motion() { }

    static void load(SharedPreferences p) {
        try {
            fly = p.getInt("fly_open", 1) == 1;
            railFly = p.getInt("rail_fly", 1) == 1;
            glint = p.getInt("glint", 1) == 1;
            snap = p.getInt("snap_on", 1) == 1;
            snapPct = Math.max(0, Math.min(100, p.getInt("snap_blur", 50)));
            feel = Math.max(0, Math.min(2, p.getInt("feel", 1)));
            zoom = Math.max(0, Math.min(15, p.getInt("bg_zoom_v2", 0))) / 100f;
        } catch (Throwable ignore) { }
    }

    /**
     * Snappy / Smooth / Bouncy. Smooth = the reference module's panel-open spring (response 0.38 s, damping 0.82);
     * stiffness = (2 pi / response)^2.
     */
    static float stiff() { return feel == 0 ? 440f : feel == 2 ? 190f : 225f; }
    /** v4.8.0: Smooth now overshoots a little (about 5 %) and settles without a second wobble, like the liquid-glass reference. */
    static float ratio() { return feel == 0 ? 0.85f : feel == 2 ? 0.52f : 0.70f; }

    /** Blur radius for the 1/6-scale snapshot. */
    static int snapRadius() { return 1 + Math.round(snapPct / 100f * 5f); }

    /** Container transform: at 0 the view covers the source rect exactly, at 1 it sits in its own place. */
    static final class Morph {
        private final View v;
        private final float sx, sy, dx, dy;

        private Morph(View v, float sx, float sy, float dx, float dy) { this.v = v; this.sx = sx; this.sy = sy; this.dx = dx; this.dy = dy; }

        /** Call once v is laid out and before any scale or translation is put on it. */
        static Morph of(View v, float[] from) {
            v.setRotationX(0f); v.setRotationY(0f);
            v.setScaleX(1f); v.setScaleY(1f);
            v.setTranslationX(0f); v.setTranslationY(0f);
            v.setPivotX(0f); v.setPivotY(0f);
            int[] at = new int[2];
            v.getLocationInWindow(at);
            return new Morph(v, from[2] / Math.max(1, v.getWidth()), from[3] / Math.max(1, v.getHeight()), from[0] - at[0], from[1] - at[1]);
        }

        void apply(float t) {
            v.setScaleX(sx + (1f - sx) * t); v.setScaleY(sy + (1f - sy) * t);
            v.setTranslationX(dx * (1f - t)); v.setTranslationY(dy * (1f - t));
            v.setAlpha(Math.max(0f, Math.min(1f, t * 4f)));
        }
    }

    /** Runs r after the next layout pass, before that frame is drawn. */
    static void whenLaidOut(final View v, final Runnable r) {
        v.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                v.getViewTreeObserver().removeOnPreDrawListener(this);
                r.run();
                return true;
            }
        });
    }

    /** Grows the page's card out of a tile. False if the page has no single card (caller uses flyIn). */
    static boolean morphPage(final View page, final float[] from) {
        if (!(page instanceof ViewGroup) || ((ViewGroup) page).getChildCount() != 1) return false;
        final View card = ((ViewGroup) page).getChildAt(0);
        if (!(card instanceof Overlay.CardShell) || ((Overlay.CardShell) card).fill) return false;
        card.setAlpha(0f);
        whenLaidOut(card, new Runnable() {
            @Override public void run() {
                final Morph m = Morph.of(card, from);
                MORPHS.put(page, m);
                m.apply(0f);
                new SpringDriver().start(0f, 0f, 1f, stiff(), ratio(), new SpringDriver.Update() {
                    @Override public void on(float t) { m.apply(t); }
                }, new Runnable() { @Override public void run() { m.apply(1f); } });
            }
        });
        return true;
    }

    /** A full-size view grows out of (px, py) with a slight overshoot. */
    static void flyIn(final View v, float px, float py) {
        final float s0 = 0.15f;
        v.setPivotX(px); v.setPivotY(py);
        v.setScaleX(s0); v.setScaleY(s0); v.setAlpha(0f);
        v.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        new SpringDriver().start(0f, 0f, 1f, stiff(), ratio(), new SpringDriver.Update() {
            @Override public void on(float t) {
                float s = s0 + (1f - s0) * t;
                v.setScaleX(s); v.setScaleY(s);
                v.setAlpha(Math.max(0f, Math.min(1f, t * 3f)));
            }
        }, new Runnable() { @Override public void run() { v.setScaleX(1f); v.setScaleY(1f); v.setAlpha(1f); v.setLayerType(View.LAYER_TYPE_NONE, null); } });
    }

    /** ...and flies back into (px, py) when closed. */
    static void flyOut(final View v, float px, float py, Runnable end) {
        final Morph m = MORPHS.remove(v);
        if (m != null) {
            new SpringDriver().start(1f, 0f, 0f, CLOSE_K, CLOSE_R, new SpringDriver.Update() {
                @Override public void on(float t) {
                    m.apply(Math.max(0f, t));
                    if (v.getBackground() != null) v.getBackground().mutate().setAlpha(Math.round(255f * Math.max(0f, Math.min(1f, t))));
                }
            }, end);
            return;
        }
        final float s0 = 0.15f;
        v.setPivotX(px); v.setPivotY(py);
        v.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        new SpringDriver().start(1f, 0f, 0f, CLOSE_K, CLOSE_R, new SpringDriver.Update() {
            @Override public void on(float t) {
                float s = s0 + (1f - s0) * Math.max(0f, t);
                v.setScaleX(s); v.setScaleY(s);
                v.setAlpha(Math.max(0f, Math.min(1f, t * 1.8f)));
            }
        }, end);
    }
}
