package cgx.coloros;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Per-icon toggle motion. Drawn in the panel's overlay, so a plane, a beam or a ripple can leave its tile
 * without changing any size or layout. Nothing runs while the panel is idle.
 */
final class TileFx extends Drawable {
    private static final Map<View, TileFx> RUNNING = new WeakHashMap<>();
    private static final Map<View, TileFx> BEAMS = new WeakHashMap<>();
    private static final Map<View, View> SKINS = new WeakHashMap<>();
    private static final Map<View, View> PILLS = new WeakHashMap<>();

    private final Overlay.CC cc;
    private final View host, disc, iconView;
    private final Drawable icon;
    private final String name;
    private final boolean on, beam;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint light = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Rect old = new Rect();
    private final float[] pt = new float[2];
    private float t, cx, cy, r, ir, alpha = 1f;
    private ValueAnimator anim;
    private ViewTreeObserver.OnPreDrawListener follow;

    private TileFx(Overlay.CC cc, View host, View disc, View iconView, Drawable icon, String name, boolean on, boolean beam) {
        this.cc = cc; this.host = host; this.disc = disc; this.iconView = iconView;
        this.icon = icon; this.name = name; this.on = on; this.beam = beam;
        light.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
    }

    // ------------------------------------------------------------------ persistent looks

    /** Coloured glass behind an active icon: sky for flight, amber for the torch, and so on. */
    static void skin(ViewGroup parent, View disc, String name, boolean active) {
        int[] c = name == null ? null : colors(name);
        put(SKINS, parent, disc, c, active && c != null, true);
    }

    /** Wi-Fi and Bluetooth fill their whole pill. */
    static void pill(ViewGroup tile, String name, boolean active, float radius) {
        boolean wifi = "wifi".equals(name), bt = "bluetooth".equals(name);
        int[] c = wifi ? new int[]{0xB0233A78, 0xB06F86AC} : bt ? new int[]{0xB0164552, 0xB0568A88} : null;
        View v = PILLS.get(tile);
        if (c == null || !active) { if (v != null) fade(v, false); return; }
        if (v == null) {
            v = new View(tile.getContext());
            tile.addView(v, 0, new FrameLayout.LayoutParams(-1, -1));
            PILLS.put(tile, v);
            v.setAlpha(0f);
        }
        v.setBackground(shade(c, radius));
        fade(v, true);
    }

    private static void put(Map<View, View> map, ViewGroup parent, View disc, int[] c, boolean show, boolean oval) {
        View v = map.get(parent);
        if (!show) { if (v != null) fade(v, false); return; }
        if (v == null) {
            v = new View(parent.getContext());
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -1);
            if (disc != null && disc.getParent() == parent) {
                FrameLayout.LayoutParams d = (FrameLayout.LayoutParams) disc.getLayoutParams();
                lp = new FrameLayout.LayoutParams(d.width, d.height, d.gravity);
                lp.leftMargin = d.leftMargin; lp.topMargin = d.topMargin;
                parent.addView(v, parent.indexOfChild(disc) + 1, lp);
            } else parent.addView(v, 0, lp);
            map.put(parent, v);
            v.setAlpha(0f);
        }
        GradientDrawable g = shade(c, 0f);
        if (oval) g.setShape(GradientDrawable.OVAL);
        v.setBackground(g);
        fade(v, true);
    }

    private static GradientDrawable shade(int[] c, float radius) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, c);
        g.setCornerRadius(radius);
        return g;
    }

    private static void fade(View v, boolean in) {
        v.animate().cancel();
        v.animate().alpha(in ? 1f : 0f).setDuration(in ? 420L : 260L).start();
    }

    private static int[] colors(String n) {
        switch (n) {
            case "plane": return new int[]{0xFF3D6499, 0xFFC4ADA0};
            case "flashlight": return new int[]{0xD08A5A34, 0xD0C9A066};
            case "bell": return new int[]{0xC07A465C, 0xC0B98A7E};
            case "moon": return new int[]{0xC0503C74, 0xC08A6E9C};
            default: return null;
        }
    }

    // ------------------------------------------------------------------ one-shot motion

    static void play(final View host, final View disc, final View iconView, final Drawable icon, final String name, final boolean on) {
        host.postDelayed(new Runnable() {
            int tries;
            @Override public void run() {
                try {
                    Overlay.CC cc = HoldMenu.hostOf(host);
                    if (cc == null || !host.isShown() || icon == null) return;
                    if (cc.page != null) { if (tries++ < 40) host.postDelayed(this, 150L); return; }   // wait for the menu to close
                    stop(RUNNING.remove(host));
                    TileFx f = new TileFx(cc, host, disc != null ? disc : host, iconView, icon, name == null ? "" : name, on, false);
                    RUNNING.put(host, f);
                    f.start("plane".equals(f.name) ? 1500L : "flashlight".equals(f.name) ? 1100L : 900L);
                } catch (Throwable e) { Hook.log("tile fx: " + e); }
            }
        }, 30L);
    }

    private void start(long ms) {
        attach();
        iconView.setAlpha(0f);
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(ms);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(a -> { t = (Float) a.getAnimatedValue(); measure(); invalidateSelf(); });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator a) {
                iconView.setAlpha(1f);
                cc.getOverlay().remove(TileFx.this);
                if (RUNNING.get(host) == TileFx.this) RUNNING.remove(host);
            }
        });
        anim.start();
    }

    private static void stop(TileFx f) {
        if (f == null) return;
        if (f.follow != null) { f.cc.getViewTreeObserver().removeOnPreDrawListener(f.follow); f.follow = null; }
        if (f.anim != null) f.anim.cancel();
        f.cc.getOverlay().remove(f);
    }

    // ------------------------------------------------------------------ torch beam (stays while the torch is on)

    static void torch(final View host, final View disc, final boolean active) {
        host.post(() -> {
            try {
                TileFx f = BEAMS.get(host);
                if (!active) {
                    if (f != null) { BEAMS.remove(host); f.fadeBeam(false); }
                    return;
                }
                Overlay.CC cc = HoldMenu.hostOf(host);
                if (f != null || cc == null) return;
                f = new TileFx(cc, host, disc != null ? disc : host, null, null, "beam", true, true);
                BEAMS.put(host, f);
                f.attach();
                f.watch();
                f.fadeBeam(true);
            } catch (Throwable e) { Hook.log("torch beam: " + e); }
        });
    }

    private void watch() {
        follow = () -> {
            if (!host.isAttachedToWindow()) { BEAMS.remove(host); host.post(() -> stop(TileFx.this)); return true; }
            float x = cx, y = cy, a = alpha;
            measure();
            if (x != cx || y != cy || a != alpha) invalidateSelf();
            return true;
        };
        cc.getViewTreeObserver().addOnPreDrawListener(follow);
    }

    private void fadeBeam(final boolean in) {
        if (anim != null) { anim.removeAllListeners(); anim.cancel(); }
        anim = ValueAnimator.ofFloat(in ? 0f : t, in ? 1f : 0f);
        anim.setDuration(in ? 800L : 300L);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(a -> { t = (Float) a.getAnimatedValue(); measure(); invalidateSelf(); });
        if (!in) anim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator a) { stop(TileFx.this); }
        });
        anim.start();
    }

    // ------------------------------------------------------------------ geometry

    private void attach() {
        setBounds(0, 0, cc.getWidth(), cc.getHeight());
        measure();
        cc.getOverlay().add(this);
    }

    /** Centre and radius of the disc in panel coordinates, following scale, tilt and paging. */
    private void measure() {
        pt[0] = disc.getWidth() / 2f; pt[1] = disc.getHeight() / 2f;
        float s = 1f, a = 1f;
        View v = disc;
        while (v != cc) {
            v.getMatrix().mapPoints(pt);
            pt[0] += v.getLeft(); pt[1] += v.getTop();
            s *= v.getScaleX(); a *= v.getAlpha();
            ViewParent parent = v.getParent();
            if (!(parent instanceof View)) { a = 0f; break; }
            v = (View) parent;
            pt[0] -= v.getScrollX(); pt[1] -= v.getScrollY();
        }
        cx = pt[0]; cy = pt[1];
        r = Math.min(disc.getWidth(), disc.getHeight()) / 2f * s;
        ir = iconView != null ? Math.min(iconView.getWidth(), iconView.getHeight()) / 2f * s : r * 0.56f;
        alpha = host.isShown() && cc.page == null ? Math.max(0f, Math.min(1f, a)) : 0f;
    }

    // ------------------------------------------------------------------ drawing

    private static float span(float t, float from, float to) { return Math.max(0f, Math.min(1f, (t - from) / (to - from))); }
    private static float ease(float x) { return x * x * (3f - 2f * x); }
    private static float wave(float x) { return (float) Math.sin(Math.PI * x); }
    private static int argb(float a, int rgb) { return (Math.round(Math.max(0f, Math.min(1f, a)) * 255) << 24) | (rgb & 0xFFFFFF); }

    @Override public void draw(Canvas c) {
        if (alpha <= 0.01f || r <= 0f) return;
        if (beam) { drawBeam(c); return; }
        float press = wave(span(t, 0f, 0.3f));
        // rim flash shared by every toggle
        float fl = 1f - span(t, 0f, 0.45f);
        if (fl > 0f) {
            p.setShader(null); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(r * 0.09f * fl);
            p.setColor(argb(0.75f * fl * alpha, 0xFFFFFF));
            c.drawCircle(cx, cy, r * (1f + 0.35f * span(t, 0f, 0.45f)), p);
            p.setStyle(Paint.Style.FILL);
        }
        float x = cx, y = cy, sx = 1f + 0.14f * press, sy = sx, rot = 0f, ia = 1f;
        float e = ease(span(t, 0f, 0.7f));
        switch (name) {
            case "plane": drawPlane(c); return;
            case "flashlight": rot = on ? -12f * wave(span(t, 0f, 0.6f)) : 8f * wave(span(t, 0f, 0.5f)); break;
            case "bell":
                rot = 24f * (float) Math.sin(t * Math.PI * 7) * (1f - t);
                waves(c, 1.0f);
                break;
            case "vibrate": x += ir * 0.22f * (float) Math.sin(t * Math.PI * 16) * (1f - t); waves(c, 0.7f); break;
            case "silent": x += ir * 0.16f * (float) Math.sin(t * Math.PI * 9) * (1f - t); break;
            case "bluetooth":
                if (on) { sx *= Math.max(0.03f, Math.abs((float) Math.cos(Math.PI * (1f - e)))) ; waves(c, 1f - span(t, 0.8f, 1f)); }
                else sx *= Math.max(0.03f, Math.abs((float) Math.cos(Math.PI * e)));
                break;
            case "moon": rot = -32f * wave(span(t, 0f, 0.5f)) + 12f * wave(span(t, 0.5f, 0.85f)); if (on) stars(c); break;
            case "rotate": rot = (on ? 360f : -360f) * ease(span(t, 0f, 0.8f)); break;
            case "settings": rot = 240f * ease(t); break;
            case "sun": rot = 180f * ease(t); sx = sy = sx + 0.18f * wave(t); break;
            case "contrast": rot = (on ? 180f : -180f) * (1f - ease(span(t, 0f, 0.7f))); break;
            case "gauge": rot = 22f * (float) Math.sin(t * Math.PI * 5) * (1f - t); break;
            case "briefcase": y -= r * 0.45f * wave(span(t, 0f, 0.45f)); sy *= 1f - 0.2f * wave(span(t, 0.45f, 0.7f)); break;
            case "map-pin": y -= r * 0.6f * wave(span(t, 0f, 0.4f)) + r * 0.18f * wave(span(t, 0.4f, 0.65f)); ripples(c, 0.45f); break;
            case "airdrop": case "nfc": case "radio": case "mirror": ripples(c, 0f); sx = sy = 1f + 0.22f * wave(span(t, 0f, 0.4f)); break;
            case "video": ripples(c, 0f); break;
            case "camera": case "scan":
                sx = sy = 1f - 0.25f * wave(span(t, 0f, 0.3f));
                p.setColor(argb(0.55f * wave(span(t, 0.2f, 0.55f)) * alpha, 0xFFFFFF));
                c.drawCircle(cx, cy, r, p);
                break;
            case "music": y -= r * 0.25f * wave(span(t, 0f, 0.35f)) + r * 0.15f * wave(span(t, 0.35f, 0.7f)); rot = 14f * (float) Math.sin(t * Math.PI * 4) * (1f - t); break;
            default: sx = sy = 1f + 0.28f * wave(span(t, 0f, 0.35f)) - 0.1f * wave(span(t, 0.35f, 0.6f)); break;
        }
        c.save();
        c.translate(x, y);
        c.rotate(rot, 0f, "bell".equals(name) ? -ir * 0.8f : 0f);   // a bell swings from its crown
        c.scale(sx, sy);
        if (on && ("wifi".equals(name) || "arrow-up-down".equals(name))) reveal(c, e);
        if ("silent".equals(name)) Icons.silent(c, 0f, 0f, ir * 2f, argb(alpha, 0xFFFFFF), ease(span(t, 0.08f, 0.55f)));
        else icon(c, ia * alpha);
        c.restore();
    }

    /** Wi-Fi lights from its dot outwards; signal bars rise from the left. The unlit part stays faint. */
    private void reveal(Canvas c, float e) {
        icon(c, 0.28f * alpha);
        path.reset();
        if ("wifi".equals(name)) path.addCircle(0f, ir * 0.75f, ir * 2f * e, Path.Direction.CW);
        else path.addRect(-ir, -ir, -ir + ir * 2f * e, ir, Path.Direction.CW);
        c.clipPath(path);
    }

    private void icon(Canvas c, float a) {
        int h = Math.round(ir);
        icon.copyBounds(old);
        int was = icon.getAlpha();
        icon.setBounds(-h, -h, h, h);
        icon.setAlpha(Math.round(255 * a));
        icon.draw(c);
        icon.setAlpha(was <= 0 ? 255 : was);
        icon.setBounds(old);
    }

    private void waves(Canvas c, float strength) {
        p.setShader(null); p.setStyle(Paint.Style.STROKE); p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeWidth(r * 0.07f);
        for (int i = 0; i < 2; i++) {
            float k = span(t, 0.1f + i * 0.14f, 0.75f + i * 0.14f);
            float a = wave(k) * strength * alpha;
            if (a <= 0f) continue;
            float d = r * (0.56f + 0.14f * i + 0.14f * k);
            p.setColor(argb(a, 0xFFFFFF));
            c.drawArc(cx - d, cy - d, cx + d, cy + d, -30f, 60f, false, p);
            c.drawArc(cx - d, cy - d, cx + d, cy + d, 150f, 60f, false, p);
        }
        p.setStyle(Paint.Style.FILL);
    }

    private void ripples(Canvas c, float drop) {
        p.setShader(null); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(r * 0.06f);
        for (int i = 0; i < 3; i++) {
            float k = span(t, drop + i * 0.14f, Math.min(1f, drop + 0.5f + i * 0.14f));
            if (k <= 0f || k >= 1f) continue;
            p.setColor(argb((1f - k) * 0.6f * alpha, 0xFFFFFF));
            c.drawCircle(cx, cy, r * (0.4f + 1.1f * k), p);
        }
        p.setStyle(Paint.Style.FILL);
    }

    private void stars(Canvas c) {
        float[][] at = {{0.55f, -0.6f, 0.12f}, {0.75f, 0.05f, 0.08f}, {-0.6f, -0.55f, 0.07f}};
        p.setShader(null);
        for (int i = 0; i < at.length; i++) {
            float k = wave(span(t, 0.1f + i * 0.15f, 0.7f + i * 0.15f));
            float x = cx + at[i][0] * r, y = cy + at[i][1] * r, s = at[i][2] * r * 1.6f * k;
            path.reset();
            path.moveTo(x, y - s); path.quadTo(x, y, x + s, y); path.quadTo(x, y, x, y + s);
            path.quadTo(x, y, x - s, y); path.quadTo(x, y, x, y - s);
            p.setColor(argb(k * alpha, 0xFFFFFF));
            c.drawPath(path, p);
        }
    }

    /** On: take off through the top, come back from below while the disc becomes sky. Off: the sky drains first. */
    private void drawPlane(Canvas c) {
        float grow = on ? 1f + 0.34f * wave(span(t, 0.15f, 0.85f)) : 1f + 0.12f * wave(span(t, 0f, 0.3f));
        float sky = on ? ease(span(t, 0.05f, 0.35f)) : 1f - ease(span(t, 0.1f, 0.45f));
        float rr = r * grow;
        p.setStyle(Paint.Style.FILL);
        p.setShader(null); p.setColor(argb(alpha, 0x3A3A3E));
        c.drawCircle(cx, cy, rr, p);
        p.setShader(new LinearGradient(cx, cy - rr, cx, cy + rr, 0xFF3D6499, 0xFFC4ADA0, Shader.TileMode.CLAMP));
        p.setAlpha(Math.round(255 * sky * alpha));
        c.drawCircle(cx, cy, rr, p);
        p.setShader(null);
        float x, y, rot, a;
        if (t < 0.42f) {
            float k = span(t, 0.06f, 0.42f), k2 = k * k;
            x = cx + r * 0.9f * wave(k * 0.5f) * k; y = cy - r * 2.5f * k2; rot = 75f * k; a = 1f - span(k, 0.75f, 1f);
        } else {
            float k = ease(span(t, 0.5f, 0.95f));
            x = cx - r * 0.8f * wave(k); y = cy + r * 2.3f * (1f - k); rot = -70f * (1f - k); a = span(t, 0.5f, 0.6f);
        }
        c.save();
        c.translate(x, y); c.rotate(rot); c.scale(grow, grow);
        icon(c, a * alpha);
        c.restore();
    }

    private void drawBeam(Canvas c) {
        float e = ease(t), top = Math.max(0f, cy - (cy) * e);
        float a = alpha * e;
        // three nested cones give soft edges without a blur pass
        for (int i = 0; i < 3; i++) {
            float near = r * (0.62f - 0.16f * i), far = r * (3.6f - 1.05f * i);
            path.reset();
            path.moveTo(cx - near, cy - r * 0.4f); path.lineTo(cx - far, top); path.lineTo(cx + far, top);
            path.lineTo(cx + near, cy - r * 0.4f); path.close();
            light.setShader(new LinearGradient(cx, cy - r * 0.4f, cx, top,
                    new int[]{argb(0.26f * a, 0xFFE2A0), argb(0.09f * a, 0xFFD890), 0x00FFD890},
                    new float[]{0f, 0.35f, 1f}, Shader.TileMode.CLAMP));
            c.drawPath(path, light);
        }
        float hy = cy - r * 0.55f;
        light.setShader(new RadialGradient(cx, hy, r * 1.25f, argb(0.75f * a, 0xFFF0C8), 0x00FFD890, Shader.TileMode.CLAMP));
        c.drawCircle(cx, hy, r * 1.25f, light);
        light.setShader(null);
        if (t < 1f) for (int i = 0; i < 14; i++) {   // sparks, only while the beam opens
            float k = span(t, (i % 5) * 0.07f, 0.6f + (i % 5) * 0.1f);
            if (k <= 0f || k >= 1f) continue;
            float dx = (float) Math.sin(i * 12.9f) * r * 1.6f * k, dy = -r * (0.7f + 2.4f * k) - (i % 3) * r * 0.3f;
            light.setColor(argb((1f - k) * alpha, 0xFFF4D6));
            c.drawCircle(cx + dx, cy + dy, r * 0.045f, light);
        }
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter f) { }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
