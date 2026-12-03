package cgx.coloros;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Set;

/**
 * Stage 1 ColorOS 16 backend (SystemUI 16.00.14).
 * Every hook target below was read from the device's own SystemUI dex (no guessed signatures).
 * Nothing here draws blur: blur stays ColorOS's own compositor blur.
 *
 * Props (all optional, read live):
 *   debug.cgx.off=1          disable everything
 *   debug.cgx.rim=0          disable the glass rim (default 1)
 *   debug.cgx.rim_alpha=140  rim peak alpha 0..255
 *   debug.cgx.rim_dp=1       rim width in dp (float)
 *   debug.cgx.rim_radius_dp=24  max corner radius in dp
 *   debug.cgx.rim_skip=3,5   FluidGlassResourceUtil bg type ints to leave untouched
 */
public class Hook implements IXposedHookLoadPackage {
    static final String PKG = "com.android.systemui";
    static final String C_QSIMPL = "com.oplus.systemui.qs.OplusQSImpl";
    static final String C_QSCONT = "com.oplus.systemui.qs.OplusQSContainerImpl";
    static final String C_FGUTILS = "com.oplusos.systemui.common.util.FluidGlassUtils";
    static final String C_FGRES = "com.oplus.systemui.qs.base.util.FluidGlassResourceUtil";

    static WeakReference<View> qsRoot = new WeakReference<>(null);
    static int dumps = 0;
    static final Set<Integer> seenTypes = new HashSet<>();
    static long propStamp = 0;
    static boolean off, rim;
    static int rimAlpha = 140;
    static float rimDp = 1f, rimRadiusDp = 24f;
    static Set<Integer> skip = new HashSet<>();

    static void log(String s) { XposedBridge.log("[CGX] " + s); }

    static String prop(String k, String def) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            return (String) c.getMethod("get", String.class, String.class).invoke(null, k, def);
        } catch (Throwable t) { return def; }
    }

    static void refreshProps() {
        long now = System.currentTimeMillis();
        if (now - propStamp < 3000) return;
        propStamp = now;
        try {
            off = "1".equals(prop("debug.cgx.off", "0"));
            rim = !"0".equals(prop("debug.cgx.rim", "1"));
            rimAlpha = Math.max(0, Math.min(255, Integer.parseInt(prop("debug.cgx.rim_alpha", "140"))));
            rimDp = Float.parseFloat(prop("debug.cgx.rim_dp", "1"));
            rimRadiusDp = Float.parseFloat(prop("debug.cgx.rim_radius_dp", "24"));
            Set<Integer> s = new HashSet<>();
            for (String p : prop("debug.cgx.rim_skip", "").split(",")) {
                p = p.trim();
                if (!p.isEmpty()) s.add(Integer.parseInt(p));
            }
            skip = s;
        } catch (Throwable t) { log("prop parse: " + t); }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) return;
        final ClassLoader cl = lp.classLoader;
        log("stage1 loaded in " + lp.processName);
        try { hookProbe(cl); } catch (Throwable t) { log("hookProbe failed: " + t); }
        try { hookContainer(cl); } catch (Throwable t) { log("hookContainer failed: " + t); }
        try { hookRim(cl); } catch (Throwable t) { log("hookRim failed: " + t); }
    }

    // ---- 1. state report once the Oplus QS component exists ----
    static void hookProbe(final ClassLoader cl) {
        Class<?> qs = XposedHelpers.findClassIfExists(C_QSIMPL, cl);
        if (qs == null) { log("MISSING " + C_QSIMPL); return; }
        XposedHelpers.findAndHookMethod(qs, "onComponentCreated",
                "com.android.systemui.qs.dagger.QSComponent", android.os.Bundle.class,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try { report(cl); } catch (Throwable t) { log("report: " + t); }
                    }
                });
        // first time the panel becomes visible: dump the (now populated) view tree
        XposedHelpers.findAndHookMethod(qs, "setQsVisible", boolean.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!(Boolean) p.args[0] || dumps >= 2) return;
                new Handler(Looper.getMainLooper()).postDelayed(Hook::dumpTree, 1200);
            }
        });
        log("hooked " + C_QSIMPL);
    }

    static void report(ClassLoader cl) {
        StringBuilder sb = new StringBuilder("state:");
        Class<?> fg = XposedHelpers.findClassIfExists(C_FGUTILS, cl);
        if (fg != null) {
            try {
                Object inst = XposedHelpers.getStaticObjectField(fg, "INSTANCE");
                sb.append(" fluidGlass.isSupported=").append(XposedHelpers.callMethod(inst, "isSupported"));
            } catch (Throwable t) { sb.append(" isSupported=? ").append(t.getClass().getSimpleName()); }
            try { sb.append(" cachedEnabled=").append(XposedHelpers.getStaticBooleanField(fg, "cachedEnabled")); }
            catch (Throwable t) { sb.append(" cachedEnabled=? ").append(t.getClass().getSimpleName()); }
        } else sb.append(" FluidGlassUtils MISSING");
        String[] ps = {"persist.sys.oplus.anim_level", "debug.systemui.gaussblur_level",
                "persist.sys.oplus.systemui.dynamic_blur", "persist.sysui.disableBlur", "debug.cgx.rim"};
        for (String k : ps) sb.append(' ').append(k).append('=').append(prop(k, "<unset>"));
        log(sb.toString());
    }

    // ---- 2. remember the QS container, dump hierarchy for stage 2 ----
    static void hookContainer(ClassLoader cl) {
        Class<?> c = XposedHelpers.findClassIfExists(C_QSCONT, cl);
        if (c == null) { log("MISSING " + C_QSCONT); return; }
        XposedHelpers.findAndHookMethod(c, "onFinishInflate", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                qsRoot = new WeakReference<>((View) p.thisObject);
                log("QS container inflated: " + p.thisObject.getClass().getName());
                if (dumps < 2) new Handler(Looper.getMainLooper()).post(Hook::dumpTree);
            }
        });
        log("hooked " + C_QSCONT);
    }

    static void dumpTree() {
        try {
            View root = qsRoot.get();
            if (root == null || dumps >= 2) return;
            dumps++;
            StringBuilder sb = new StringBuilder("viewtree #" + dumps + "\n");
            walk(root, 0, sb, new int[]{0});
            log(sb.toString());
        } catch (Throwable t) { log("dump: " + t); }
    }

    static void walk(View v, int d, StringBuilder sb, int[] n) {
        if (n[0]++ > 260 || d > 8) return;
        String id = "";
        try { if (v.getId() != View.NO_ID) id = " #" + v.getResources().getResourceEntryName(v.getId()); } catch (Throwable ignore) { id = " #" + v.getId(); }
        for (int i = 0; i < d; i++) sb.append("  ");
        sb.append(v.getClass().getName()).append(id)
          .append(" ").append(v.getWidth()).append('x').append(v.getHeight())
          .append(v.getVisibility() == View.VISIBLE ? "" : " (gone/inv)").append('\n');
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), d + 1, sb, n);
        }
    }

    // ---- 3. glass rim on the native FluidGlass backgrounds (static drawable, no extra blur) ----
    static void hookRim(ClassLoader cl) {
        Class<?> res = XposedHelpers.findClassIfExists(C_FGRES, cl);
        if (res == null) { log("MISSING " + C_FGRES); return; }
        XposedHelpers.findAndHookMethod(res, "getFluidGlassBg", Context.class, int.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    refreshProps();
                    Object r = p.getResult();
                    if (!(r instanceof Drawable)) return;
                    Drawable d = (Drawable) r;
                    int type = (Integer) p.args[1];
                    synchronized (seenTypes) {
                        if (seenTypes.add(type))
                            log("bg type=" + type + " -> " + d.getClass().getName() + " cs=" + (d.getConstantState() != null));
                    }
                    if (off || !rim || skip.contains(type) || d instanceof Rim) return;
                    Context ctx = (Context) p.args[0];
                    float dens = ctx.getResources().getDisplayMetrics().density;
                    Drawable.ConstantState cs = d.getConstantState();
                    Drawable inner = cs != null ? cs.newDrawable(ctx.getResources()).mutate() : d;
                    p.setResult(new Rim(inner, rimDp * dens, rimRadiusDp * dens, rimAlpha));
                } catch (Throwable t) { log("rim: " + t); }
            }
        });
        log("hooked " + C_FGRES);
    }

    /** Wraps a native glass background and strokes an iOS-style gradient rim over it. */
    static final class Rim extends Drawable implements Drawable.Callback {
        final Drawable inner;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        final float stroke, radius;
        final int peak;

        Rim(Drawable inner, float stroke, float radius, int peak) {
            this.inner = inner; this.stroke = stroke; this.radius = radius; this.peak = peak;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(stroke);
            inner.setCallback(this);
        }

        @Override protected void onBoundsChange(Rect b) {
            inner.setBounds(b);
            int hi = (peak << 24) | 0xFFFFFF, mid = ((peak / 8) << 24) | 0xFFFFFF, lo = ((peak * 6 / 10) << 24) | 0xFFFFFF;
            p.setShader(new LinearGradient(b.left, b.top, b.right, b.bottom,
                    new int[]{hi, mid, lo}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        }

        @Override public void draw(Canvas c) {
            inner.draw(c);
            Rect b = getBounds();
            float h = stroke / 2f;
            r.set(b.left + h, b.top + h, b.right - h, b.bottom - h);
            float rad = Math.min(radius, Math.min(r.width(), r.height()) / 2f);
            c.drawRoundRect(r, rad, rad, p);
        }

        @Override public void setAlpha(int a) { inner.setAlpha(a); invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter f) { inner.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public boolean isStateful() { return inner.isStateful(); }
        @Override protected boolean onStateChange(int[] s) { return inner.setState(s); }
        @Override protected boolean onLevelChange(int l) { return inner.setLevel(l); }
        @Override public boolean setVisible(boolean v, boolean restart) { inner.setVisible(v, restart); return super.setVisible(v, restart); }
        @Override public int getIntrinsicWidth() { return inner.getIntrinsicWidth(); }
        @Override public int getIntrinsicHeight() { return inner.getIntrinsicHeight(); }
        @Override public boolean getPadding(Rect out) { return inner.getPadding(out); }
        @Override public void getOutline(Outline o) { inner.getOutline(o); }
        @Override public void invalidateDrawable(Drawable who) { invalidateSelf(); }
        @Override public void scheduleDrawable(Drawable who, Runnable what, long when) { scheduleSelf(what, when); }
        @Override public void unscheduleDrawable(Drawable who, Runnable what) { unscheduleSelf(what); }
    }
}
