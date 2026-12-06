package cgx.coloros;

import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.view.View;

/**
 * Gives a view our own glass: real backdrop blur behind it plus an AGSL lens at its rim that bends and splits
 * what is drawn there. Every step is optional: if the ROM refuses it the view just keeps its flat glass.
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
    static void apply(final View v, final float radiusPx, final boolean doBlur) {
        v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            Drawable blurDrawable;
            RuntimeShader shader;
            @Override public void onLayoutChange(View view, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                int w = r - l, h = b - t;
                if (w <= 0 || h <= 0 || !view.isAttachedToWindow()) return;
                float rad = radiusPx < 0 ? Math.min(w, h) / 2f : Math.min(radiusPx, Math.min(w, h) / 2f);
                try {
                    if (doBlur && blur && Overlay.Glow.realBlur && !Overlay.Glow.cheap && blurDrawable == null) {
                        Drawable bd = RealBlur.create(view, 36, rad, 0x10000000);
                        if (bd != null) {
                            blurDrawable = bd;
                            Drawable cur = view.getBackground();
                            view.setBackground(cur == null ? bd : new LayerDrawable(new Drawable[]{bd, cur}));
                        } else blurDrawable = new android.graphics.drawable.ColorDrawable(0); // don't retry
                    }
                } catch (Throwable ignore) { }
                try {
                    int lvl = Overlay.Glow.refraction;
                    if (android.os.Build.VERSION.SDK_INT >= 33 && lens && lvl > 0 && !Overlay.Glow.cheap) {
                        if (shader == null) shader = new RuntimeShader(SRC);
                        float dens = view.getResources().getDisplayMetrics().density;
                        shader.setFloatUniform("size", (float) w, (float) h);
                        shader.setFloatUniform("radius", rad);
                        shader.setFloatUniform("depth", Math.min(Math.min(w, h) * 0.42f, 16f * dens));
                        shader.setFloatUniform("amount", (lvl == 2 ? 9f : 5f) * dens);
                        shader.setFloatUniform("fringe", lvl == 2 ? 0.16f : 0.08f);
                        view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"));
                    }
                } catch (Throwable t2) { lens = false; Hook.log("lens shader unavailable: " + t2); }
            }
        });
    }

    static void apply(View v, float radiusPx) { apply(v, radiusPx, true); }
}
