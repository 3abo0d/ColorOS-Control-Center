package cgx.coloros;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

/** A soft specular streak that sweeps once across a glass panel as it lands. Not touchable, removes itself. */
final class Glint extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float t;

    private Glint(android.content.Context c) { super(c); }

    static void play(final FrameLayout host) {
        if (!Motion.glint || host == null) return;
        try {
            final Glint g = new Glint(host.getContext());
            host.addView(g, new FrameLayout.LayoutParams(-1, -1));
            ValueAnimator va = ValueAnimator.ofFloat(0f, 1f);
            va.setStartDelay(140L);
            va.setDuration(720L);
            va.setInterpolator(new DecelerateInterpolator(1.4f));
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator a) { g.t = (Float) a.getAnimatedValue(); g.invalidate(); }
            });
            va.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator a) { try { host.removeView(g); } catch (Throwable ignore) { } }
            });
            va.start();
        } catch (Throwable t) { Hook.log("glint: " + t); }
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (w <= 0f || h <= 0f) return;
        float bw = w * 0.5f;
        float cx = -bw + t * (w + 2f * bw);
        paint.setShader(new LinearGradient(cx - bw / 2f, 0f, cx + bw / 2f, 0f,
                new int[]{0x00FFFFFF, 0x30FFFFFF, 0x00FFFFFF}, null, Shader.TileMode.CLAMP));
        c.save();
        c.rotate(-18f, w / 2f, h / 2f);
        c.drawRect(-h, -h, w + h, h * 2f, paint);
        c.restore();
    }
}
