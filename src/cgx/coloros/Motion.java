package cgx.coloros;

import android.content.SharedPreferences;
import android.view.View;

/** v4.1.0: shared settings and helpers for the fly-in / fly-out open and close motion. */
final class Motion {
    static boolean fly = true, railFly = true, glint = true;
    static int feel = 1;
    static float zoom = 0.07f;

    private Motion() { }

    static void load(SharedPreferences p) {
        try {
            fly = p.getInt("fly_open", 1) == 1;
            railFly = p.getInt("rail_fly", 1) == 1;
            glint = p.getInt("glint", 1) == 1;
            feel = Math.max(0, Math.min(2, p.getInt("feel", 1)));
            zoom = Math.max(0, Math.min(15, p.getInt("bg_zoom", 7))) / 100f;
        } catch (Throwable ignore) { }
    }

    /** Snappy / Smooth / Bouncy. */
    static float stiff() { return feel == 0 ? 300f : feel == 2 ? 165f : 215f; }
    static float ratio() { return feel == 0 ? 0.92f : feel == 2 ? 0.62f : 0.80f; }

    /** A full-size view grows out of (px, py) with a slight overshoot. */
    static void flyIn(final View v, float px, float py) {
        final float s0 = 0.15f;
        v.setPivotX(px); v.setPivotY(py);
        v.setScaleX(s0); v.setScaleY(s0); v.setAlpha(0f);
        new SpringDriver().start(0f, 0f, 1f, stiff(), ratio(), new SpringDriver.Update() {
            @Override public void on(float t) {
                float s = s0 + (1f - s0) * t;
                v.setScaleX(s); v.setScaleY(s);
                v.setAlpha(Math.max(0f, Math.min(1f, t * 3f)));
            }
        }, new Runnable() { @Override public void run() { v.setScaleX(1f); v.setScaleY(1f); v.setAlpha(1f); } });
    }

    /** ...and flies back into (px, py) when closed. */
    static void flyOut(final View v, float px, float py, Runnable end) {
        final float s0 = 0.15f;
        v.setPivotX(px); v.setPivotY(py);
        new SpringDriver().start(1f, 0f, 0f, 330f, 0.95f, new SpringDriver.Update() {
            @Override public void on(float t) {
                float s = s0 + (1f - s0) * Math.max(0f, t);
                v.setScaleX(s); v.setScaleY(s);
                v.setAlpha(Math.max(0f, Math.min(1f, t * 1.8f)));
            }
        }, end);
    }
}
