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

/** Vertical pager (iOS 18 style): drag or fling between pages, spring snap. Keeps the shade from stealing upward drags. */
final class Pager extends FrameLayout {
    final List<View> pages = new ArrayList<>();
    float pos;
    boolean locked;
    Runnable onPage;
    private final SpringDriver spring = new SpringDriver();
    private final int slop, bottomZone;
    private float downY, downX, lastY;
    private boolean dragging, layers;
    private VelocityTracker vt;

    Pager(Context c) {
        super(c);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        bottomZone = Math.round(100 * c.getResources().getDisplayMetrics().density);
        setClipChildren(false);
    }

    /** Ask the system for the display's high refresh rate while we animate (API 35+, silently ignored before). */
    static void boost(View v) {
        try {
            float rate = 120f;
            try { rate = View.class.getField("REQUESTED_FRAME_RATE_CATEGORY_HIGH").getFloat(null); } catch (Throwable ignore) { }
            View.class.getMethod("setRequestedFrameRate", float.class).invoke(v, rate);
        } catch (Throwable ignore) { }
    }

    private void setLayers(boolean on) {
        if (layers == on) return;
        layers = on;
        for (View v : pages) v.setLayerType(on ? LAYER_TYPE_HARDWARE : LAYER_TYPE_NONE, null);
    }

    void addPage(View v) {
        pages.add(v);
        addView(v, new FrameLayout.LayoutParams(-1, -1));
        apply();
    }

    int curPage() { return Math.round(pos); }

    void apply() {
        float h = getHeight() > 0 ? getHeight() : 1f;
        for (int i = 0; i < pages.size(); i++) {
            View v = pages.get(i);
            float dist = Math.abs(i - pos);
            v.setTranslationY((i - pos) * h);
            float s = 1f - 0.05f * Math.min(1f, dist);
            v.setScaleX(s);
            v.setScaleY(s);
            v.setAlpha(1f - 0.55f * Math.min(1f, dist));
            v.setVisibility(dist >= 1.02f ? INVISIBLE : VISIBLE);
        }
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) { super.onSizeChanged(w, h, ow, oh); apply(); }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) { super.onLayout(changed, l, t, r, b); apply(); }

    private void notifyPage() { if (onPage != null) onPage.run(); }

    void goTo(int page, float velocityPagesPerSec) {
        final int target = Math.max(0, Math.min(pages.size() - 1, page));
        boost(this);
        setLayers(true);
        spring.start(pos, velocityPagesPerSec, target, 170f, 0.82f, new SpringDriver.Update() {
            @Override public void on(float value) { pos = value; apply(); notifyPage(); }
        }, new Runnable() {
            @Override public void run() { pos = target; apply(); notifyPage(); setLayers(false); }
        });
    }

    void jumpTo(int page) {
        spring.cancel();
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
        if (locked) return false;
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            downY = lastY = e.getY();
            downX = e.getX();
            dragging = false;
            if (vt != null) vt.recycle();
            vt = VelocityTracker.obtain();
            vt.addMovement(e);
            // Upward drags would otherwise close the whole shade. Keep them for paging, except from the bottom edge.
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
                // last page and nothing left to scroll: hand an upward drag back to the shade so it can close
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
