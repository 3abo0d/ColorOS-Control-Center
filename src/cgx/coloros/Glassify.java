package cgx.coloros;

import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.view.View;
import android.os.Handler;
import android.os.Looper;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import de.robv.android.xposed.XposedHelpers;

/**
 * Adds independently selectable backdrop blur and AGSL edge refraction. They are deliberately not stacked
 * on the same view because ColorOS can produce incorrect sampling when both effects share one render layer.
 */
final class Glassify {
    static boolean blur = true;           // per-element backdrop blur
    static boolean lens = true;           // AGSL edge refraction (API 33+)
    /** 0 = Fast: tiles ride on the one full-screen backdrop blur (looks the same, far cheaper). 1 = Quality: per-tile blur. */
    static int quality = 0;

    static void loadQuality(android.content.SharedPreferences p) {
        try { quality = p.getInt("blur_quality", 0) == 1 ? 1 : 0; } catch (Throwable ignore) { }
    }

    static int sheetRadius() {
        int bg = BackdropBlur.radiusPx;
        return quality == 0 ? Math.min(64, Math.max(40, bg)) : Math.max(80, bg);
    }

    // ---- motion pulse: live-blur radius is lowered while pages move, then ramps back after a short delay ----
    private static final class Entry {
        final WeakReference<Drawable> d; final int radius; final float factor; int cur = -1;
        Entry(Drawable d, int r, float f) { this.d = new WeakReference<>(d); radius = r; factor = f; }
    }
    private static final ArrayList<Entry> ENTRIES = new ArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static boolean moving, held;
    private static int ramp;
    /** v4.7.0: how long the blur stays lowered after paging stops (setting: Fast / Normal / 1 sec). */
    static int restoreMs = 450;

    static void loadDelay(android.content.SharedPreferences p) {
        try { restoreMs = new int[]{140, 450, 1000}[Math.max(0, Math.min(2, p.getInt("blur_delay", 1)))]; } catch (Throwable ignore) { }
    }

    /** Brings the radius back in three small steps instead of one big re-blur, so the return does not hitch. */
    private static final Runnable RAMP = new Runnable() {
        @Override public void run() {
            if (moving) return;
            ramp++;
            float t = Math.min(1f, ramp / 3f);
            setAll(t);
            if (t < 1f) MAIN.postDelayed(this, 40L);
        }
    };
    private static final Runnable RESTORE = new Runnable() {
        @Override public void run() {
            if (held) return;
            moving = false; ramp = 0;
            MAIN.removeCallbacks(RAMP);
            MAIN.post(RAMP);
        }
    };

    static boolean isMoving() { return moving; }

    static void register(Drawable d, int radius, float motionFactor) { ENTRIES.add(new Entry(d, radius, motionFactor)); }

    private static void lower() {
        if (!moving) { moving = true; MAIN.removeCallbacks(RAMP); setAll(0f); }
    }

    /** Call from any per-frame motion; cheap. The blur comes back restoreMs after the motion stops. */
    static void pulse() {
        if (ENTRIES.isEmpty()) return;
        lower();
        if (!held) { MAIN.removeCallbacks(RESTORE); MAIN.postDelayed(RESTORE, restoreMs); }
    }

    /** Finger on the page bar: keep the blur lowered the whole time, restore only after release plus the delay. */
    static void hold(boolean on) {
        held = on;
        if (ENTRIES.isEmpty()) return;
        MAIN.removeCallbacks(RESTORE);
        if (on) lower(); else MAIN.postDelayed(RESTORE, restoreMs);
    }

    /** t = 0 lowered blur, t = 1 full blur. */
    private static void setAll(float t) {
        for (Iterator<Entry> it = ENTRIES.iterator(); it.hasNext(); ) {
            Entry e = it.next();
            Drawable d = e.d.get();
            if (d == null) { it.remove(); continue; }
            int low = Math.round(e.radius * e.factor);
            int r = low + Math.round((e.radius - low) * t);
            if (r == e.cur) continue;
            e.cur = r;
            try { XposedHelpers.callMethod(d, "setBlurRadius", Integer.valueOf(r)); } catch (Throwable ignore) { }
        }
    }

    private static final String SRC =
            "uniform shader content;\n"
          + "uniform float2 size;\n"
          + "uniform float radius;\n"
          + "uniform float depth;\n"
          + "uniform float amount;\n"
          + "uniform float fringe;\n"
          + "half4 main(float2 c) {\n"
          + "  float2 p = c - size * 0.5;\n"
          + "  float2 q = abs(p) - (size * 0.5 - radius);\n"
          + "  float2 gq = max(q, 0.0);\n"
          + "  float sd = length(gq) + min(max(q.x, q.y), 0.0) - radius;\n"
          + "  if (sd > 0.0) return content.eval(c);\n"
          + "  if (sd < -depth) return content.eval(c);\n"
          + "  float t = clamp(-sd / depth, 0.0, 1.0);\n"
          + "  float k = (1.0 - t) * (1.0 - t);\n"
          + "  float2 g;\n"
          + "  if (length(gq) > 0.001) g = normalize(gq) * sign(p);\n"
          + "  else if (q.x > q.y) g = float2(sign(p.x), 0.0);\n"
          + "  else g = float2(0.0, sign(p.y));\n"
          + "  float2 d = -g * amount * k;\n"
          + "  half4 r = content.eval(c + d * (1.0 + fringe));\n"
          + "  half4 gr = content.eval(c + d);\n"
          + "  half4 b = content.eval(c + d * (1.0 - fringe));\n"
          + "  return half4(r.r, gr.g, b.b, max(max(r.a, gr.a), b.a));\n"
          + "}\n";

    /** Call once after a view is built; it finishes itself on first layout. Radius is in px, or -1 for a full pill. */
    static void apply(final View v, final float radiusPx, final boolean doBlur, final boolean doLens) {
        v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            boolean frosted;
            RuntimeShader shader;
            @Override public void onLayoutChange(View view, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                int w = r - l, h = b - t;
                if (w <= 0 || h <= 0 || !view.isAttachedToWindow()) return;
                float rad = radiusPx < 0 ? Math.min(w, h) / 2f : Math.min(radiusPx, Math.min(w, h) / 2f);
                // v4.4.0: no live blur per element. The backdrop is already blurred, so tiles only add a static frost.
                if (doBlur && blur && !frosted) {
                    frosted = true;
                    Drawable frost = new Overlay.GlassBg(0x14FFFFFF, Math.round(rad));
                    Drawable cur = view.getBackground();
                    view.setBackground(cur == null ? frost : new LayerDrawable(new Drawable[]{frost, cur}));
                }
                try {
                    int lvl = Overlay.Glow.refraction;
                    float dens = view.getResources().getDisplayMetrics().density;
                    float minDim = Math.min(w, h);
                    // Tiny icons and mini-cluster controls are too small for a lens; skip them cleanly.
                    if (doLens && quality == 1 && android.os.Build.VERSION.SDK_INT >= 33 && lens && lvl > 0
                            && !Overlay.Glow.cheap && minDim >= 64f * dens) {
                        if (shader == null) shader = new RuntimeShader(SRC);
                        shader.setFloatUniform("size", (float) w, (float) h);
                        shader.setFloatUniform("radius", rad);
                        shader.setFloatUniform("depth", Math.min(minDim * 0.42f, 16f * dens));
                        float wantedAmount = (lvl == 2 ? 6f : 3f) * dens;
                        shader.setFloatUniform("amount", Math.min(wantedAmount, minDim * 0.06f));
                        shader.setFloatUniform("fringe", lvl == 2 ? 0.05f : 0.025f);
                        view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"));
                    }
                } catch (Throwable t2) { lens = false; Hook.log("lens shader unavailable: " + t2); }
            }
        });
    }

    /** Full control over the two effects; never stack a backdrop drawable and shader on one view. */
    static void apply(final View v, final float radiusPx, final boolean doBlur) {
        apply(v, radiusPx, doBlur, !doBlur);
    }

    static void apply(View v, float radiusPx) { apply(v, radiusPx, true, false); }
}
