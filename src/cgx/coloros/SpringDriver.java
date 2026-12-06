package cgx.coloros;

import android.animation.ValueAnimator;

/** Damped spring that can start with a velocity (finger fling) and settles exactly on its target. */
final class SpringDriver {
    interface Update { void on(float value); }

    private ValueAnimator va;
    private double x, v, target, k, c;
    private long last;
    private Update cb;
    private Runnable done;

    void start(float from, float velocity, float to, float stiffness, float ratio, Update cb, Runnable done) {
        cancel();
        x = from; v = velocity; target = to; k = stiffness; c = 2.0 * ratio * Math.sqrt(stiffness);
        this.cb = cb; this.done = done; last = 0;
        va = ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(4000L);
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) { step(); }
        });
        va.start();
    }

    private void step() {
        long now = System.nanoTime();
        double dt = last == 0 ? 1.0 / 60 : Math.min(0.1, (now - last) / 1e9);
        last = now;
        int sub = Math.max(4, (int) Math.ceil(dt / 0.004));
        double h = dt / sub;
        for (int i = 0; i < sub; i++) {
            double a = -k * (x - target) - c * v;
            v += a * h;
            x += v * h;
        }
        if (Math.abs(x - target) < 0.0008 && Math.abs(v) < 0.02) {
            x = target;
            cb.on((float) x);
            cancel();
            Runnable d = done;
            done = null;
            if (d != null) d.run();
            return;
        }
        cb.on((float) x);
    }

    void cancel() {
        if (va != null) { va.removeAllUpdateListeners(); va.cancel(); va = null; }
    }
}
