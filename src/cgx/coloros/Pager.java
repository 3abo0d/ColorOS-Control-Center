package cgx.coloros;

import android.content.Context;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import java.util.ArrayList;
import java.util.List;

/** Vertical pager: drag, fling, scrub or expand from a source view; everything moves on springs. */
final class Pager extends FrameLayout {
    final List<View> pages = new ArrayList<>();
    float pos, scrub;
    private boolean tiltOn;
    float parX, parY;
    private android.hardware.SensorManager sm;
    private android.hardware.SensorEventListener sl;

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); startPar(); }
    @Override protected void onDetachedFromWindow() { super.onDetachedFromWindow(); stopPar(); }

    /** Parallax: pages lean a few degrees with the phone's tilt, relative to how you are holding it. Off by default. */
    void startPar() {
        stopPar();
        if (!Tilt.parallax) return;
        try {
            sm = (android.hardware.SensorManager) getContext().getSystemService(Context.SENSOR_SERVICE);
            android.hardware.Sensor s = sm == null ? null : sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER);
            if (s == null) return;
            sl = new android.hardware.SensorEventListener() {
                float bx, bz; boolean init;
                @Override public void onSensorChanged(android.hardware.SensorEvent e) {
                    float x = e.values[0], z = e.values[2];
                    if (!init) { bx = x; bz = z; init = true; }
                    bx += (x - bx) * 0.02f; bz += (z - bz) * 0.02f;
                    float max = 4f * Tilt.k();
                    float ty = Math.max(-1f, Math.min(1f, -(x - bx) / 3f)) * max;
                    float tx = Math.max(-1f, Math.min(1f, (z - bz) / 3f)) * max;
                    float ny = parY + (ty - parY) * 0.2f, nx = parX + (tx - parX) * 0.2f;
                    if (Math.abs(ny - parY) > 0.05f || Math.abs(nx - parX) > 0.05f) { parY = ny; parX = nx; apply(); }
                }
                @Override public void onAccuracyChanged(android.hardware.Sensor sensor, int accuracy) { }
            };
            sm.registerListener(sl, s, android.hardware.SensorManager.SENSOR_DELAY_UI);
        } catch (Throwable t) { Hook.log("parallax: " + t); }
    }

    void stopPar() {
        try { if (sm != null && sl != null) sm.unregisterListener(sl); } catch (Throwable ignore) { }
        sl = null; parX = 0f; parY = 0f;
    }
    boolean locked;
    Runnable onPage;
    private final SpringDriver spring = new SpringDriver(), scrubSpring = new SpringDriver(), expSpring = new SpringDriver();
    private final int slop, bottomZone;
    private final float density;
    private float downY, downX, lastY;
    private boolean dragging, layers, busy;
    private VelocityTracker vt;

    Pager(Context c) {
        super(c);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        density = c.getResources().getDisplayMetrics().density;
        bottomZone = Math.round(64 * density);
        setClipChildren(false);
    }

    static void boost(View v) {
        try {
            float rate = 120f;
            try { rate = View.class.getField("REQUESTED_FRAME_RATE_CATEGORY_HIGH").getFloat(null); } catch (Throwable ignore) { }
            View.class.getMethod("setRequestedFrameRate", float.class).invoke(v, rate);
        } catch (Throwable ignore) { }
    }

    private void setLayers(boolean on) {
        // BackgroundBlurDrawable samples the live window behind each page. Forcing an off-screen
        // hardware layer while it moves can make that sample disappear or change tint on ColorOS.
        // The views are already hardware accelerated; reserve explicit layers for blur-disabled mode.
        boolean use = on && !Overlay.Glow.realBlur;
        if (layers == use) return;
        layers = use;
        for (View v : pages) v.setLayerType(use ? LAYER_TYPE_HARDWARE : LAYER_TYPE_NONE, null);
    }

    void addPage(View v) {
        pages.add(v);
        addView(v, new FrameLayout.LayoutParams(-1, -1));
        apply();
    }

    int curPage() { return Math.round(pos); }

    void apply() {
        if (busy) return;
        float h = getHeight() > 0 ? getHeight() : 1f;
        float sc = 1f - 0.16f * scrub;
        for (int i = 0; i < pages.size(); i++) {
            View v = pages.get(i);
            float offset = i - pos;
            float dist = Math.abs(offset);
            v.setTranslationY(offset * h);
            v.setTranslationX(0f);
            float s = (1f - 0.025f * Math.min(1f, dist)) * sc;
            v.setPivotX(getWidth() * 0.5f);
            v.setPivotY(offset >= 0f ? 0f : h);
            v.setCameraDistance(10000f * density);
            v.setScaleX(s);
            v.setScaleY(s);
            // Do not fade the page to half-opacity while it is moving: that caused the visible
            // brightness/color jump and made glass details look as if they vanished mid-swipe.
            v.setAlpha(tiltOn ? 1f - 0.2f * Math.min(1f, dist) : 1f);
            v.setRotationX((tiltOn ? Math.max(-1f, Math.min(1f, -offset)) * Tilt.deg * 0.55f : 0f) + parX);
            v.setRotationY(parY);
            v.setVisibility(dist >= 1.06f ? INVISIBLE : VISIBLE);
        }
        if (Math.abs(pos - Math.round(pos)) > 0.001f || scrub > 0.001f) Glassify.pulse();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) { super.onSizeChanged(w, h, ow, oh); apply(); }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) { super.onLayout(changed, l, t, r, b); apply(); }

    private void notifyPage() { if (onPage != null) onPage.run(); }

    private void endBusy() {
        expSpring.cancel();
        if (!busy) return;
        busy = false;
        for (View v : pages) { v.setPivotX(getWidth() / 2f); v.setPivotY(getHeight() / 2f); }
    }

    void animateScrub(final boolean on) {
        setLayers(true);
        scrubSpring.start(scrub, 0f, on ? 1f : 0f, 230f, 0.78f, new SpringDriver.Update() {
            @Override public void on(float v) { scrub = v; apply(); Glassify.pulse(); }
        }, new Runnable() {
            @Override public void run() { if (!on) setLayers(false); }
        });
    }

    void goTo(int page, float velocityPagesPerSec) {
        endBusy();
        final int target = Math.max(0, Math.min(pages.size() - 1, page));
        if (Math.abs(pos - target) > 0.02f) {
        }
        boost(this);
        if (Tilt.haptic && Math.abs(pos - target) > 0.02f) { try { performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignore) { } }
        setLayers(true);
        tiltOn = Tilt.page && Tilt.deg > 0.5f && Math.abs(pos - target) > 0.02f;
        spring.start(pos, velocityPagesPerSec, target, 170f, 0.82f, new SpringDriver.Update() {
            @Override public void on(float value) { pos = value; apply(); notifyPage(); }
        }, new Runnable() {
            @Override public void run() { tiltOn = false; pos = target; apply(); notifyPage(); setLayers(false); }
        });
    }

    /** Opens a page by growing it out of a source rectangle (the connectivity block), the way a card unfolds. */
    void expandTo(int page, final float cx, final float cy, final float fromScale) {
        final int target = Math.max(0, Math.min(pages.size() - 1, page));
        final int old = curPage();
        if (target == old) return;
        spring.cancel();
        endBusy();
        boost(this);
        setLayers(true);
        final View from = pages.get(old), to = pages.get(target);
        busy = true;
        pos = target;
        for (View v : pages) v.setVisibility(INVISIBLE);
        from.setVisibility(VISIBLE);
        to.setVisibility(VISIBLE);
        from.setTranslationY(0f);
        to.setTranslationY(0f);
        to.setPivotX(cx);
        to.setPivotY(cy);
        to.setScaleX(fromScale);
        to.setScaleY(fromScale);
        to.setAlpha(0f);
        final float tk = Tilt.k();
        to.setRotationX(-7f * tk);
        to.setRotationY((cx < getWidth() * 0.5f ? -1f : 1f) * 4f * tk);
        from.setRotationX(2.5f * tk);
        notifyPage();
        expSpring.start(0f, 0f, 1f, 150f, 0.76f, new SpringDriver.Update() {
            @Override public void on(float t) {
                Glassify.pulse();
                float s = fromScale + (1f - fromScale) * t;
                to.setScaleX(s);
                to.setScaleY(s);
                to.setAlpha(Math.max(0f, Math.min(1f, t * 2.4f)));
                to.setRotationX(-7f * tk * (1f - t));
                to.setRotationY((cx < getWidth() * 0.5f ? -1f : 1f) * 4f * tk * (1f - t));
                from.setAlpha(Math.max(0f, 1f - t * 1.6f));
                from.setRotationX(2.5f * tk * (1f - t));
                float fs = 1f + 0.06f * Math.min(1f, t);
                from.setScaleX(fs);
                from.setScaleY(fs);
            }
        }, new Runnable() {
            @Override public void run() { endBusy(); apply(); setLayers(false); }
        });
    }

    /** v4.1.0: page switch from the right-hand bar. The new page flies out of the bar at (ox, oy), the old one recedes. */
    void flyTo(int page, final float ox, final float oy) {
        final int target = Math.max(0, Math.min(pages.size() - 1, page));
        final int old = curPage();
        if (target == old) return;
        spring.cancel();
        endBusy();
        apply();
        boost(this);
        setLayers(true);
        final View from = pages.get(old), to = pages.get(target);
        busy = true;
        pos = target;
        for (View v : pages) v.setVisibility(INVISIBLE);
        from.setVisibility(VISIBLE);
        to.setVisibility(VISIBLE);
        from.setTranslationY(0f);
        to.setTranslationY(0f);
        to.setCameraDistance(10000f * density);
        from.setCameraDistance(10000f * density);
        to.setAlpha(0f);
        final float tk = Tilt.k();
        final float w = Math.max(1, getWidth()), h = Math.max(1, getHeight());
        notifyPage();
        expSpring.start(0f, 0f, 1f, Motion.stiff() * 0.7f, Math.max(0.5f, Motion.ratio() - 0.08f), new SpringDriver.Update() {
            @Override public void on(float t) {
                Glassify.pulse();
                float sc = 1f - 0.16f * scrub;
                float c = Math.max(0f, Math.min(1f, t));
                float s = (0.28f + 0.72f * t) * sc;
                to.setPivotX(ox + (w / 2f - ox) * c);
                to.setPivotY(oy + (h / 2f - oy) * c);
                to.setScaleX(s); to.setScaleY(s);
                to.setTranslationX((1f - t) * w * 0.08f);
                to.setAlpha(Math.min(1f, t * 2.6f));
                to.setRotationY((1f - t) * -16f * tk);
                from.setPivotX(w / 2f); from.setPivotY(h / 2f);
                float fs = (1f - 0.08f * c) * sc;
                from.setScaleX(fs); from.setScaleY(fs);
                from.setAlpha(Math.max(0f, 1f - c * 2.2f));
                from.setTranslationX(-c * w * 0.07f);
                from.setRotationY(c * 8f * tk);
            }
        }, new Runnable() {
            @Override public void run() { endBusy(); apply(); setLayers(false); notifyPage(); }
        });
    }

    void jumpTo(int page) {
        spring.cancel();
        endBusy();
        setLayers(false);
        pos = Math.max(0, Math.min(pages.size() - 1, page));
        apply();
        notifyPage();
    }

    private boolean canPage(float dy) {
        if (locked) return false;
        int cur = curPage();
        View pg = pages.get(cur);
        if (dy < 0) {
            if (cur >= pages.size() - 1) return false;
            return !(pg instanceof ScrollView) || !pg.canScrollVertically(1);
        }
        if (cur <= 0) return false;
        return !(pg instanceof ScrollView) || !pg.canScrollVertically(-1);
    }

    private boolean nothingBelow() {
        int cur = curPage();
        if (cur < pages.size() - 1) return false;
        View pg = pages.get(cur);
        return !(pg instanceof ScrollView) || !pg.canScrollVertically(1);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        if (locked || busy) return false;
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            downY = lastY = e.getY();
            downX = e.getX();
            dragging = false;
            if (vt != null) vt.recycle();
            vt = VelocityTracker.obtain();
            vt.addMovement(e);
            if (getParent() != null && e.getY() < getHeight() - bottomZone) getParent().requestDisallowInterceptTouchEvent(true);
            boolean midFlight = Math.abs(pos - Math.round(pos)) > 0.02f;
            spring.cancel();
            if (midFlight) { dragging = true; setLayers(true); return true; }
            return false;
        }
        if (a == MotionEvent.ACTION_MOVE) {
            if (vt != null) vt.addMovement(e);
            float dy = e.getY() - downY;
            if (Math.abs(dy) > slop && Math.abs(dy) > Math.abs(e.getX() - downX) * 1.2f) {
                if (canPage(dy)) {
                    dragging = true;
                    lastY = e.getY();
                    setLayers(true);
                    boost(this);
                    return true;
                }
                if (dy < 0 && nothingBelow() && getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
            }
        }
        return false;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (vt == null) vt = VelocityTracker.obtain();
        vt.addMovement(e);
        int a = e.getActionMasked();
        float h = Math.max(1, getHeight());
        if (a == MotionEvent.ACTION_DOWN) { lastY = e.getY(); return true; }
        if (a == MotionEvent.ACTION_MOVE) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            float dy = e.getY() - lastY;
            lastY = e.getY();
            float max = pages.size() - 1;
            float delta = -dy / h;
            if ((pos <= 0f && delta < 0f) || (pos >= max && delta > 0f)) delta *= 0.35f;
            pos = Math.max(-0.25f, Math.min(max + 0.25f, pos + delta));
            apply();
            notifyPage();
            return true;
        }
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            vt.computeCurrentVelocity(1000);
            float vPages = -vt.getYVelocity() / h;
            vt.recycle();
            vt = null;
            dragging = false;
            goTo(Math.round(pos + vPages * 0.22f), vPages);
            return true;
        }
        return true;
    }
}
