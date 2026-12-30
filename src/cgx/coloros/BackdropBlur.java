package cgx.coloros;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewParent;

/**
 * Full-screen backdrop: ONE blurred capture per opening, faded in once, then static.
 * It always covers the whole window; CC cancels its own pull transform on this view (see syncNativeMotion),
 * so nothing drawn here depends on where the finger was when it was drawn.
 */
final class BackdropBlur extends View {
    static volatile int radiusPx;
    private final int pct;
    private Bitmap cur;
    private float fade = 1f;
    private long openedAt;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect dst = new Rect();
    private ValueAnimator anim;

    static int calc(int pct) { int r = Math.round(pct * 1.8f); return Glassify.quality == 0 ? Math.min(r, 60) : r; }

    BackdropBlur(Context c, int pct) {
        super(c);
        this.pct = Math.max(0, Math.min(100, pct));
        radiusPx = calc(this.pct);
        setTag("backdrop");
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        cur = ShadeShot.last();          // rebuilds reuse the capture: no reload, no flash
        if (cur == null) open();
    }

    /** Called when the panel starts to open. Extra calls during the same pull are ignored. */
    void open() {
        long now = SystemClock.uptimeMillis();
        if (pct <= 0 || now - openedAt < 800L) return;
        openedAt = now;
        boolean accepted = ShadeShot.request(getContext(), pct, new ShadeShot.Done() {
            @Override public void on(Bitmap b) { if (b != null) show(b); }
        });
        if (accepted) { cur = null; invalidate(); }   // never show the previous app's picture
    }

    private void show(Bitmap b) {
        if (anim != null) anim.cancel();
        cur = b;
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(160L);
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) { fade = (Float) a.getAnimatedValue(); invalidate(); }
        });
        anim.start();
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (anim != null) { anim.cancel(); anim = null; }
        fade = 1f;
    }

    @Override protected void onDraw(Canvas c) {
        View root = getRootView();
        // position from layout only (never from translation), so a half-open draw cannot be left behind
        int x = 0, y = 0;
        for (View v = this; v != root; ) {
            x += v.getLeft(); y += v.getTop();
            ViewParent p = v.getParent();
            if (!(p instanceof View)) break;
            v = (View) p;
        }
        dst.set(-x, -y, Math.max(getWidth(), root.getWidth() - x), Math.max(getHeight(), root.getHeight() - y));
        if (cur != null) {
            paint.setAlpha(Math.round(255f * fade));
            c.drawBitmap(cur, null, dst, paint);
        }
        paint.setColor(0x99000000);
        c.drawRect(dst, paint);
        paint.setColor(0xFF000000);
    }
}
