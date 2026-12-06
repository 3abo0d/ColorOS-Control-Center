package cgx.coloros;

import android.content.SharedPreferences;
import android.view.View;

/** Single source of truth for the iOS-style tilt angle (Settings > Tilt angle). */
final class Tilt {
    static final int DEFAULT_DEG = 12;
    static float deg = DEFAULT_DEG;
    static boolean page = true, haptic = true, parallax;

    private Tilt() { }

    static void load(SharedPreferences p) {
        try { page = p.getInt("tilt_page", 1) == 1; haptic = p.getInt("haptics", 1) == 1; parallax = p.getInt("parallax", 0) == 1; } catch (Throwable ignore) { }
        try { deg = Math.max(0, Math.min(25, p.getInt("tilt_deg", DEFAULT_DEG))); } catch (Throwable ignore) { }
    }

    /** 1.0 at the default angle; used to scale every other tilt in the app. */
    static float k() { return deg / DEFAULT_DEG; }

    /** Live preview: tilts a view to the chosen angle and springs it back. */
    static void preview(final View v) {
        if (v == null) return;
        final SpringDriver sp = new SpringDriver();
        v.setCameraDistance(10000f * v.getResources().getDisplayMetrics().density);
        v.setPivotX(v.getWidth() / 2f);
        v.setPivotY(0f);
        sp.start(1f, 0f, 0f, 170f, 0.55f, new SpringDriver.Update() {
            @Override public void on(float t) { v.setRotationX(Math.min(deg * 0.6f, 14f) * t); }
        }, new Runnable() { @Override public void run() { v.setRotationX(0f); } });
    }
}
