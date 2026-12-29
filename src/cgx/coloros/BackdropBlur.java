package cgx.coloros;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.util.DisplayMetrics;
import android.view.View;

/**
 * Full-screen backdrop behind the whole Control Center: one frozen, pre-blurred capture (see ShadeShot) under a dark dim.
 * v4.9.0: it no longer works out its own position. It paints far past its bounds on every side (edge pixels repeat),
 * so a mid-pull offset or a stale panel height cannot leave an uncovered strip. The live-blur path is gone.
 */
final class BackdropBlur extends View {
    /** Shared pixel radius used by per-element glass, so tiles never blur less than the panel behind them. */
    static volatile int radiusPx;
    private static final int DIM = 0x99000000;
    private final int pct;
    private Bitmap cur, prev;
    private float fade = 1f;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Matrix matrix = new Matrix();
    private ValueAnimator anim;

    /** Fast mode caps the radius: blur cost grows with it. */
    static int calc(int pct) { int r = Math.round(pct * 1.8f); return Glassify.quality == 0 ? Math.min(r, 60) : r; }

    BackdropBlur(Context c, int pct) {
        super(c);
        this.pct = Math.max(0, Math.min(100, pct));
        radiusPx = calc(this.pct);
        setTag("backdrop");
    }

    boolean hasShot() { return cur != null; }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        radiusPx = calc(pct);
        if (cur == null) cur = ShadeShot.last();
        refresh();
    }

    /** Takes a fresh capture (rate limited) and cross-fades to it. */
    void refresh() {
        if (pct <= 0) return;
        ShadeShot.request(getContext(), pct, new ShadeShot.Done() {
            @Override public void on(Bitmap b) { if (b != null && isAttachedToWindow()) swap(b); }
        });
    }

    private void swap(Bitmap b) {
        if (anim != null) anim.cancel();
        prev = cur;
        cur = b;
        fade = 0f;
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(prev == null ? 220L : 160L);
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) { fade = (Float) a.getAnimatedValue(); invalidate(); }
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) { prev = null; fade = 1f; invalidate(); }
        });
        anim.start();
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (anim != null) { anim.cancel(); anim = null; }
    }

    private void cover(Canvas c, Bitmap b, int alpha, int w, int h) {
        BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        matrix.setScale(w / (float) b.getWidth(), h / (float) b.getHeight());
        s.setLocalMatrix(matrix);
        paint.setShader(s);
        paint.setAlpha(alpha);
        c.drawRect(-w, -h, 2 * w, 2 * h, paint);
        paint.setShader(null);
    }

    @Override protected void onDraw(Canvas c) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = Math.max(getWidth(), dm.widthPixels), h = Math.max(getHeight(), dm.heightPixels);
        if (prev != null) cover(c, prev, 255, w, h);
        if (cur != null) cover(c, cur, Math.round(255f * fade), w, h);
        paint.setColor(DIM);
        c.drawRect(-w, -h, 2 * w, 2 * h, paint);
    }
}
