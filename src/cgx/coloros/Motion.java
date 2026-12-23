package cgx.coloros;

import android.content.SharedPreferences;
import android.view.View;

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

