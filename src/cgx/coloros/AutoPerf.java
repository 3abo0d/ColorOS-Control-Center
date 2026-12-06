package cgx.coloros;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.Choreographer;
import android.view.View;
import android.widget.Toast;

/**
 * Watches for slow frames while pages move (the same idea as the reference app's frame logger).
 * If Quality mode keeps dropping frames, it switches itself to Fast blur. Idle when already on Fast.
 */
final class AutoPerf extends View implements Choreographer.FrameCallback {
    private final SharedPreferences pf;
    private long last, windowStart;
    private int slow;
    private boolean running;

    AutoPerf(Context c, SharedPreferences pf) {
        super(c);
        this.pf = pf;
        setTag("autoperf");
    }

    private void begin() {
        if (running || Glassify.quality != 1 || !isShown()) return;
        running = true; last = 0; windowStart = 0; slow = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void halt() {
        running = false;
        Choreographer.getInstance().removeFrameCallback(this);
    }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); begin(); }
    @Override protected void onDetachedFromWindow() { super.onDetachedFromWindow(); halt(); }
    @Override protected void onVisibilityChanged(View changed, int vis) {
        super.onVisibilityChanged(changed, vis);
        if (vis == VISIBLE) begin(); else halt();
    }

    @Override public void doFrame(long t) {
        if (!running) return;
        if (last != 0) {
            long dt = t - last;
            if (dt > 25000000L && dt < 500000000L && Glassify.isMoving()) slow++;
        }
        last = t;
        if (windowStart == 0) windowStart = t;
        if (t - windowStart > 3000000000L) {
            if (slow >= 10) { downgrade(); return; }
            slow = 0; windowStart = t;
        }
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void downgrade() {
        halt();
        try {
            pf.edit().putInt("blur_quality", 0).apply();
            Glassify.quality = 0;
            Toast.makeText(getContext(), "Slow frames detected: switched to Fast blur. Reopen the Control Center.", Toast.LENGTH_LONG).show();
        } catch (Throwable ignore) { }
    }
}
