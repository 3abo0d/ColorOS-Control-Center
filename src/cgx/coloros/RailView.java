package cgx.coloros;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/** Right-edge page bar: hold and slide and the icon under your finger magnifies like a dock while the page zooms out. */
final class RailView extends View {
    private final String[] names;
    private final Pager pager;
    private final float pitch, base, density;
    private float mag, fy;
    private int last = -1;
    private final SpringDriver magSpring = new SpringDriver();

    RailView(Context c, Pager pager, String[] names) {
        super(c);
        this.pager = pager;
        this.names = names;
        density = c.getResources().getDisplayMetrics().density;
        pitch = 50 * density;
        base = 21 * density;
        setTag("rail");
    }

    int heightPx() { return Math.round(pitch * names.length); }

    void sync() { invalidate(); }

    private int idxAt(float y) { return Math.max(0, Math.min(names.length - 1, (int) (y / pitch))); }

    @Override protected void onDraw(Canvas c) {
        int cur = pager.curPage();
        int near = idxAt(fy);
        float cx = getWidth() - 20 * density;
        for (int i = 0; i < names.length; i++) {
            float cy = pitch * (i + 0.5f);
            float dd = (cy - fy) / pitch;
            float s = 1f + 1.9f * mag * (float) Math.exp(-dd * dd * 0.9);
            float size = base * s * (i == cur ? 1.1f : 1f);
            boolean hot = mag > 0.05f && i == near;
            Icons.draw(c, names[i], cx - (s - 1f) * base * 0.35f, cy, size, (i == cur || hot) ? Color.WHITE : 0x8CFFFFFF);
        }
    }

    private void buzz() {
        if (!Tilt.haptic) return;
        try {
            android.os.Vibrator vb = (android.os.Vibrator) getContext().getSystemService(android.content.Context.VIBRATOR_SERVICE);
            vb.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_CLICK));
        } catch (Throwable t) {
            try { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignore) { }
        }
    }

    private void select(int i) {
        if (i == last) return;
        last = i;
        buzz();
        if (Motion.railFly && pager.getWidth() > 0) {
            int[] a = new int[2], b = new int[2];
            getLocationInWindow(a);
            pager.getLocationInWindow(b);
            pager.flyTo(i, pager.getWidth(), a[1] - b[1] + fy);
        } else pager.goTo(i, 0f);
    }

    private void animateMag(final float to) {
        magSpring.start(mag, 0f, to, 240f, 0.72f, new SpringDriver.Update() {
            @Override public void on(float v) { mag = v; invalidate(); }
        }, null);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            fy = e.getY();
            last = -1;
            Glassify.hold(true);
            animateMag(1f);
            pager.animateScrub(true);
            select(idxAt(fy));
            return true;
        }
        if (a == MotionEvent.ACTION_MOVE) {
            fy = e.getY();
            select(idxAt(fy));
            invalidate();
            return true;
        }
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            Glassify.hold(false);
            animateMag(0f);
            pager.animateScrub(false);
            return true;
        }
        return true;
    }
}
