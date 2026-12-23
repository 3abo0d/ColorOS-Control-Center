package cgx.coloros;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * Full-screen backdrop behind the whole Control Center.
 * v4.3.0: by default this is a frozen, pre-blurred capture of what is behind the shade (see ShadeShot), drawn as one
 * bitmap, so there is no live blur cost. The old live BackgroundBlurDrawable is only used when "Live blur" is switched on.
 */
final class BackdropBlur extends View {
    /** Shared pixel radius used by per-element glass, so tiles never blur less than the panel behind them. */
    static volatile int radiusPx;
    private final int pct;
    private Bitmap cur, prev;
    private float fade = 1f;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF dst = new RectF();
    private ValueAnimator anim;

    /** Fast mode caps the radius: blur cost grows with it, and this is the one layer that is always on screen. */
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
        if (Overlay.Glow.realBlur) {
            if (radiusPx <= 0) return;
            radiusPx = Math.min(radiusPx, 40); // live blur cost grows with the radius
            Drawable b = RealBlur.create(this, radiusPx, 0f, 0x0C000000);
            if (b != null) { setBackground(b); Glassify.register(b, radiusPx, 0.4f); }
            return;
        }
        if (cur == null) cur = ShadeShot.last();
        refresh();
    }

    /** Takes a fresh capture (rate limited) and cross-fades to it. */
    void refresh() {
        if (Overlay.Glow.realBlur || pct <= 0) return;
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

    @Override protected void onDraw(Canvas c) {
        if (cur == null || Overlay.Glow.realBlur) return;
        View rv = getRootView();
        int rw = rv.getWidth(), rh = rv.getHeight();
        if (rw <= 0 || rh <= 0) { rw = getWidth(); rh = getHeight(); }
        int[] loc = new int[2];
        getLocationInWindow(loc);
        dst.set(-loc[0], -loc[1], rw - loc[0], rh - loc[1]);
        if (prev != null) { paint.setAlpha(255); c.drawBitmap(prev, null, dst, paint); }
        paint.setAlpha(Math.round(255f * fade));
        c.drawBitmap(cur, null, dst, paint);
        c.drawColor(0x24000000); // slightly darker behind, so the colour-boosted tiles stand out
    }
}
