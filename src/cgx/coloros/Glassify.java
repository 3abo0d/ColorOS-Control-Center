package cgx.coloros;

import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.view.View;

/**
 * Adds independently selectable backdrop blur and AGSL edge refraction. They are deliberately not stacked
 * on the same view because ColorOS can produce incorrect sampling when both effects share one render layer.
 */
final class Glassify {
    static boolean blur = true;           // per-element backdrop blur
    static boolean lens = true;           // AGSL edge refraction (API 33+)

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
            Drawable blurDrawable;
            RuntimeShader shader;
            @Override public void onLayoutChange(View view, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                int w = r - l, h = b - t;
                if (w <= 0 || h <= 0 || !view.isAttachedToWindow()) return;
                float rad = radiusPx < 0 ? Math.min(w, h) / 2f : Math.min(radiusPx, Math.min(w, h) / 2f);
                try {
                    if (doBlur && blur && Overlay.Glow.realBlur && !Overlay.Glow.cheap && blurDrawable == null) {
                        int blurRadius = Math.max(36, BackdropBlur.radiusPx);
                        Drawable bd = RealBlur.create(view, blurRadius, rad, 0x10000000);
                        if (bd != null) {
                            blurDrawable = bd;
                            Drawable cur = view.getBackground();
                            view.setBackground(cur == null ? bd : new LayerDrawable(new Drawable[]{bd, cur}));
                        } else blurDrawable = new android.graphics.drawable.ColorDrawable(0); // don't retry
                    }
                } catch (Throwable ignore) { }
                try {
                    int lvl = Overlay.Glow.refraction;
                    float dens = view.getResources().getDisplayMetrics().density;
                    float minDim = Math.min(w, h);
                    // Tiny icons and mini-cluster controls are too small for a lens; skip them cleanly.
                    if (doLens && android.os.Build.VERSION.SDK_INT >= 33 && lens && lvl > 0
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
