package cgx.coloros;

import android.view.Choreographer;

/**
 * Damped spring that can start with a velocity (finger fling) and settles exactly on its target.
 * v4.8.0: driven straight from the Choreographer, so every step uses the real vsync frame time. The old
 * ValueAnimator-based clock used System.nanoTime() inside the callback, which jittered by a few milliseconds
 * per frame and made long springs look slightly uneven.
 */
final class SpringDriver {
    interface Update { void on(float value); }

    private double x, v, target, k, c;
    private long lastNs;
    private Update cb;
    private Runnable done;
    private boolean running;
    private int gen;
    private final Choreographer.FrameCallback fc = new Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) { frame(frameTimeNanos); }
    };

    void start(float from, float velocity, float to, float stiffness, float ratio, Update cb, Runnable done) {
        cancel();
        x = from; v = velocity; target = to; k = stiffness; c = 2.0 * ratio * Math.sqrt(stiffness);
        this.cb = cb; this.done = done; lastNs = 0;
        running = true;
        gen++;
        Choreographer.getInstance().postFrameCallback(fc);
    }

    private void frame(long now) {
        if (!running) return;
        final int g = gen;
        // first frame: assume a 90 Hz step; later frames use the real vsync delta, capped so a hitch slows
        // the motion down a little instead of making it jump
        double dt = lastNs == 0 ? 1.0 / 90 : Math.min(1.0 / 30, Math.max(0.001, (now - lastNs) / 1e9));
        lastNs = now;
        int sub = Math.max(3, (int) Math.ceil(dt / 0.004));
        double h = dt / sub;
        for (int i = 0; i < sub; i++) {
            double a = -k * (x - target) - c * v;
            v += a * h;
            x += v * h;
        }
        if (Math.abs(x - target) < 0.0008 && Math.abs(v) < 0.02) {
            x = target;
            running = false;
            cb.on((float) x);
            Runnable d = done;
            done = null;
            if (d != null) d.run();
            return;
        }
        cb.on((float) x);
        // the callback may have cancelled or restarted this driver; only keep going if it did neither
        if (running && g == gen) Choreographer.getInstance().postFrameCallback(fc);
    }

    void cancel() {
        running = false;
        gen++;
        Choreographer.getInstance().removeFrameCallback(fc);
    }
}
