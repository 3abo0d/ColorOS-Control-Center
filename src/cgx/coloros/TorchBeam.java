package cgx.coloros;

import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;

/**
 * Soft warm light from a torch. The cone is blurred once into a small picture and then only scaled, so it can stay on
 * for as long as the torch does at no real cost.
 */
final class TorchBeam {
    private static final int W = 192, H = 384, BLUR = 14;
    private static Bitmap cone;
    private static final Paint PIC = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private static final Paint GLOW = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final RectF DST = new RectF();
    static {
        PIC.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
        GLOW.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
    }

    private static Bitmap cone() {
        if (cone != null) return cone;
        cone = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(cone);
        layer(c, 0.085f, 0.43f, BLUR, 0x78FFE7B0, 0x40FFD58A);
        layer(c, 0.055f, 0.17f, BLUR * 0.7f, 0x78FFF6DC, 0x20FFE2A8);
        return cone;
    }

    /** near and far are half widths as a share of the picture width; the light leaves from the bottom. */
    private static void layer(Canvas c, float near, float far, float blur, int bright, int middle) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setMaskFilter(new BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL));
        p.setShader(new LinearGradient(0f, H - BLUR * 2f, 0f, 0f, new int[]{bright, middle, 0x00FFD58A},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
        Path path = new Path();
        path.moveTo(W * (0.5f - near), H - BLUR * 2f);
        path.lineTo(W * (0.5f - far), 0f);
        path.lineTo(W * (0.5f + far), 0f);
        path.lineTo(W * (0.5f + near), H - BLUR * 2f);
        path.close();
        c.drawPath(path, p);
    }

    /** cx, cy, r describe the lamp's disc; the beam reaches from it up to top. */
    static void draw(Canvas c, float cx, float cy, float r, float top, float spread, float alpha) {
        if (alpha <= 0.01f || r <= 0f) return;
        float mouth = cy - r * 0.55f;
        if (mouth - top > 1f) {
            float half = r * 4.2f * spread;
            float below = (mouth - top) * (BLUR * 2f) / (H - BLUR * 2f);
            DST.set(cx - half, top, cx + half, mouth + below);
            PIC.setAlpha(Math.round(255 * Math.min(1f, alpha)));
            c.drawBitmap(cone(), null, DST, PIC);
        }
        glow(c, cx, mouth, r, 0xFFF1CC, 0.45f * alpha);   // the lamp itself
        glow(c, cx, cy, r * 2.7f, 0xFFC878, 0.16f * alpha);       // spill onto the neighbouring tiles
    }

    private static void glow(Canvas c, float x, float y, float radius, int rgb, float a) {
        int alpha = Math.round(255 * Math.max(0f, Math.min(1f, a)));
        GLOW.setColor(0xFFFFFFFF);   // the paint's own alpha scales the gradient, so keep it full
        GLOW.setShader(new RadialGradient(x, y, radius, (alpha << 24) | rgb, rgb, Shader.TileMode.CLAMP));
        c.drawCircle(x, y, radius, GLOW);
    }
}
