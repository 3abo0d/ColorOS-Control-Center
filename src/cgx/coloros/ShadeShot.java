package cgx.coloros;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.SurfaceControl;
import android.view.WindowManager;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * v4.3.0: the backdrop is captured ONCE (whole display minus the shade's own windows), blurred ONCE on a worker thread,
 * and then drawn as a plain bitmap. No live blur runs per frame. The call sequence mirrors what the reference module
 * does: IWindowManager.captureDisplay(displayId, CaptureArgs, SynchronousScreenCaptureListener) with setFrameScale and
 * setExcludeLayers. If that fails, the wallpaper drawable is blurred instead.
 */
final class ShadeShot {
    interface Done { void on(Bitmap b); }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static HandlerThread thread;
    private static Handler worker;
    private static volatile boolean busy;
    private static long lastAt;
    private static volatile Bitmap last;
    private static boolean loggedFail;

    private ShadeShot() { }

    static Bitmap last() { return last; }

    static boolean request(final Context ctx, final int blurPct, final Done cb) {
        long now = SystemClock.uptimeMillis();
        if (busy || now - lastAt < 300L) return false;
        busy = true;
        lastAt = now;
        if (worker == null) {
            thread = new HandlerThread("cgx-shot");
            thread.start();
            worker = new Handler(thread.getLooper());
        }
        worker.post(new Runnable() {
            @Override public void run() {
                Bitmap out = null;
                try { out = captureDisplay(); } catch (Throwable t) { if (!loggedFail) { loggedFail = true; Hook.log("shot: captureDisplay failed: " + t); } }
                if (out != null && !usable(out)) out = null;
                if (out == null) { try { out = wallpaper(ctx); } catch (Throwable t) { Hook.log("shot: wallpaper failed: " + t); } }
                if (out != null) {
                    try { SnapBlur.blur(out, 3 + Math.round(Math.max(0, Math.min(100, blurPct)) / 100f * 8f)); } catch (Throwable t) { Hook.log("shot: blur " + t); }
                    last = out;
                }
                busy = false;
                final Bitmap fo = out;
                MAIN.post(new Runnable() { @Override public void run() { cb.on(fo); } });
            }
        });
        return true;
    }

    /** False for an all-black capture (secure layers or a failed copy). */
    private static boolean usable(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        if (w < 4 || h < 4) return false;
        for (int i = 0; i < 48; i++) {
            int p = b.getPixel((i * 37) % w, (i * 61) % h);
            int l = ((p >> 16) & 255) + ((p >> 8) & 255) + (p & 255);
            if (l > 12) return true;
        }
        return false;
    }

    private static boolean overlay(int t) {
        return t == 2000 || t == 2040 || t == 2041 || t == 2017 || t == 2014 || t == 2019 || t == 2024 || t == 2020;
    }

    /** Surfaces of the status bar / shade / nav windows, so the capture shows only what is behind them. */
    private static SurfaceControl[] shadeLayers() {
        ArrayList<SurfaceControl> out = new ArrayList<>();
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            Object lock = XposedHelpers.getObjectField(inst, "mLock");
            List<?> roots, params;
            synchronized (lock) {
                roots = new ArrayList<Object>((List<?>) XposedHelpers.getObjectField(inst, "mRoots"));
                params = new ArrayList<Object>((List<?>) XposedHelpers.getObjectField(inst, "mParams"));
            }
            for (int i = 0; i < roots.size() && i < params.size(); i++) {
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) params.get(i);
                if (lp == null || !overlay(lp.type)) continue;
                Object sc = XposedHelpers.callMethod(roots.get(i), "getSurfaceControl");
                if (sc instanceof SurfaceControl && ((SurfaceControl) sc).isValid()) out.add((SurfaceControl) sc);
            }
        } catch (Throwable t) { Hook.log("shot: shadeLayers " + t); }
        return out.toArray(new SurfaceControl[0]);
    }

    private static Bitmap captureDisplay() throws Throwable {
        final SurfaceControl[] excl = shadeLayers();
        if (excl.length == 0) throw new IllegalStateException("no shade layers to exclude");
        final Object[] box = new Object[3];
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(new Runnable() {
            @Override public void run() {
                try { send(0.125f, excl, box); } catch (Throwable t) { box[2] = t; }
                latch.countDown();
            }
        });
        if (!latch.await(1500L, TimeUnit.MILLISECONDS)) return null;
        if (box[2] != null) throw (Throwable) box[2];
        Object listener = box[0];
        Class<?> sc = (Class<?>) box[1];
        if (listener == null || sc == null) return null;
        Class<?> lc = Class.forName(sc.getName() + "$SynchronousScreenCaptureListener");
        Object buf = lc.getMethod("getBuffer").invoke(listener);
        if (buf == null) return null;
        Class<?> bc = Class.forName(sc.getName() + "$ScreenshotHardwareBuffer");
        Object secure = bc.getMethod("containsSecureLayers").invoke(buf);
        if (secure instanceof Boolean && (Boolean) secure) return null;
        Bitmap hw = (Bitmap) bc.getMethod("asBitmap").invoke(buf);
        if (hw == null) return null;
        Bitmap sw = hw.copy(Bitmap.Config.ARGB_8888, true);
        try { hw.recycle(); } catch (Throwable ignore) { }
        return sw;
    }

    private static void send(float scale, SurfaceControl[] excl, Object[] box) throws Throwable {
        Class<?> wmc = Class.forName("android.view.IWindowManager");
        Method cap = null;
        for (Method m : wmc.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("captureDisplay") && p.length == 3 && p[0] == int.class) { cap = m; break; }
        }
        if (cap == null) throw new NoSuchMethodException("IWindowManager.captureDisplay(int,*,*)");
        Class<?> argsCls = cap.getParameterTypes()[1];
        Class<?> scCls = argsCls.getDeclaringClass();
        Class<?> bld = Class.forName(argsCls.getName() + "$Builder");
        Object b = bld.getConstructor().newInstance();
        bld.getMethod("setFrameScale", float.class).invoke(b, Float.valueOf(scale));
        bld.getMethod("setExcludeLayers", SurfaceControl[].class).invoke(b, (Object) excl);
        Object args = bld.getMethod("build").invoke(b);
        Object listener = scCls.getMethod("createSyncCaptureListener").invoke(null);
        Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
        cap.invoke(wm, Integer.valueOf(0), args, listener);
        box[0] = listener;
        box[1] = scCls;
    }

    private static Bitmap wallpaper(Context ctx) {
        android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int w = Math.max(16, dm.widthPixels / 8), h = Math.max(16, dm.heightPixels / 8);
        Drawable d = android.app.WallpaperManager.getInstance(ctx).getDrawable();
        if (d == null) return null;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
        if (dw <= 0 || dh <= 0) { dw = w; dh = h; }
        float s = Math.max(w / (float) dw, h / (float) dh);
        c.translate((w - dw * s) / 2f, (h - dh * s) / 2f);
        c.scale(s, s);
        d.setBounds(0, 0, dw, dh);
        d.draw(c);
        return b;
    }
}
