package cgx.coloros;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Liquid glass for one tile: the blurred picture of what is behind the panel, sampled at the tile's real screen
 * position, saturated, smoked, bent inward along the edge (lens), with a little colour split and a lit rim.
 * One GPU pass per tile, no live capture: it reuses ShadeShot's single picture.
 */
final class Liquid {
    static final String SRC =
            "uniform shader img;\n"
            + "uniform float2 size; uniform float2 lt; uniform float2 origin; uniform float2 screen; uniform float2 tex;\n"
            + "uniform float radius; uniform float bevel; uniform float smoke; uniform float lit;\n"
            + "float box(float2 p) { float2 q = abs(p - size * 0.5) - size * 0.5 + float2(radius);\n"
            + "  return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - radius; }\n"
            + "float3 look(float2 p) { return img.eval(clamp(p, float2(0.0), screen) / screen * tex).rgb; }\n"
            + "half4 main(float2 xy) {\n"
            + "  float2 p = xy - lt;\n"
            + "  float s = box(p);\n"
            + "  float cov = clamp(0.5 - s, 0.0, 1.0);\n"
            + "  if (cov <= 0.0) return half4(0.0);\n"
            + "  float2 g = float2(box(p + float2(1.0, 0.0)) - box(p - float2(1.0, 0.0)), box(p + float2(0.0, 1.0)) - box(p - float2(0.0, 1.0)));\n"
            + "  float2 n = g / max(length(g), 0.001);\n"
            + "  float depth = max(-s, 0.0);\n"
            + "  float e = clamp(1.0 - depth / bevel, 0.0, 1.0);\n"
            + "  float2 at = origin + p + n * (e * e * bevel * 2.2);\n"           // the edge reaches outward: lens
            + "  float3 c = look(at);\n"
            + "  c.r = look(at + n * (e * bevel * 0.35)).r;\n"
            + "  c.b = look(at - n * (e * bevel * 0.35)).b;\n"
            + "  float l = dot(c, float3(0.299, 0.587, 0.114));\n"
            + "  c = clamp(mix(float3(l), c, 1.75), 0.0, 1.0);\n"
            + "  float k = smoke * (1.0 - 0.6 * e * e);\n"                        // less smoke at the edge: colour shows there
            + "  float3 o = mix(c, float3(0.095, 0.095, 0.105), k);\n"
            + "  float line = 1.0 - smoothstep(0.6, 2.6, depth);\n"
            + "  float a = max(dot(n, float2(-0.55, -0.835)), 0.0);\n"
            + "  float b = max(dot(n, float2(0.55, 0.835)), 0.0);\n"
            + "  o += line * (0.07 + 0.42 * a * a + 0.30 * b * b + lit) * (float3(0.75) + c * 0.8);\n"
            + "  o += e * e * e * c * 0.30 + float3(lit * 0.25);\n"
            + "  return half4(half3(clamp(o, 0.0, 1.0) * cov), half(cov));\n"
            + "}\n";

    private static final Map<View, int[]> seen = new WeakHashMap<>();
    private static Bitmap drawn;

    private RuntimeShader shader;
    private Paint paint;
    private Bitmap bound;
    private final int[] at = new int[2];
    private boolean broken;

    /** Draws the glass into the bounds; false = not possible here, caller paints its plain tint instead. */
    boolean draw(Canvas c, Drawable owner, Rect b, float radius, float smoke, float lit) {
        if (broken || Build.VERSION.SDK_INT < 33 || !c.isHardwareAccelerated() || b.isEmpty()) return false;
        Bitmap shot = ShadeShot.last();
        if (shot == null || !(owner.getCallback() instanceof View)) return false;
        View v = (View) owner.getCallback();
        try {
            if (shader == null) {
                shader = new RuntimeShader(SRC);
                paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                paint.setShader(shader);
            }
            if (shot != bound) {
                BitmapShader bs = new BitmapShader(shot, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                bs.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
                shader.setInputShader("img", bs);
                bound = shot;
            }
            drawn = shot;
            v.getLocationOnScreen(at);
            seen.put(v, new int[]{at[0], at[1]});
            Rect screen = ((WindowManager) v.getContext().getSystemService(android.content.Context.WINDOW_SERVICE)).getMaximumWindowMetrics().getBounds();
            float d = v.getResources().getDisplayMetrics().density;
            shader.setFloatUniform("size", b.width(), b.height());
            shader.setFloatUniform("lt", b.left, b.top);
            shader.setFloatUniform("origin", at[0] + b.left, at[1] + b.top);
            shader.setFloatUniform("screen", screen.width(), screen.height());
            shader.setFloatUniform("tex", shot.getWidth(), shot.getHeight());
            shader.setFloatUniform("radius", radius);
            shader.setFloatUniform("bevel", Math.max(1f, Math.min(14f * d, Math.min(b.width(), b.height()) * 0.28f)));
            shader.setFloatUniform("smoke", smoke);
            shader.setFloatUniform("lit", lit);
            c.drawRect(b, paint);
            return true;
        } catch (Throwable t) {
            broken = true;
            Hook.log("liquid glass: " + t);
            return false;
        }
    }

    /** Redraw glass whose tile moved (pull, scroll, page swipe) or whose picture changed. */
    static ViewTreeObserver.OnPreDrawListener follow() {
        return new ViewTreeObserver.OnPreDrawListener() {
            private final int[] now = new int[2];
            private Bitmap shown;
            @Override public boolean onPreDraw() {
                boolean fresh = ShadeShot.last() != shown;
                shown = ShadeShot.last();
                for (Map.Entry<View, int[]> e : seen.entrySet()) {
                    View v = e.getKey();
                    if (v == null || !v.isAttachedToWindow()) continue;
                    v.getLocationOnScreen(now);
                    if (fresh || now[0] != e.getValue()[0] || now[1] != e.getValue()[1]) v.invalidate();
                }
                return true;
            }
        };
    }
}
