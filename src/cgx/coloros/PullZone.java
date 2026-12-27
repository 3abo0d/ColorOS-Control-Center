package cgx.coloros;

import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Only a pull that starts over the right-hand status icons opens Control Center.
 * A pull from the rest of the right half is handed to ColorOS as a left-half pull (notifications).
 * debug.cgx.zone = zone width in % of the screen (default 34, 0 turns this off).
 */
final class PullZone {
    private static float shift = 0f;
    private static boolean logged;

    static void hook() throws Throwable {
        XposedBridge.hookMethod(View.class.getDeclaredMethod("dispatchPointerEvent", MotionEvent.class), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    View root = (View) p.thisObject;
                    if (!root.getClass().getName().contains("StatusBarWindowView")) return;
                    MotionEvent e = (MotionEvent) p.args[0];
                    if (e.getActionMasked() == MotionEvent.ACTION_DOWN) shift = shiftFor(root, e.getRawX());
                    if (shift == 0f) return;
                    MotionEvent m = MotionEvent.obtain(e.getDownTime(), e.getEventTime(), e.getAction(),
                            e.getRawX() + shift, e.getRawY(), e.getPressure(), e.getSize(), e.getMetaState(),
                            e.getXPrecision(), e.getYPrecision(), e.getDeviceId(), e.getEdgeFlags());
                    m.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                    p.args[0] = m;
                    p.setObjectExtra("copy", m);
                } catch (Throwable t) { shift = 0f; Hook.log("zone: " + t); }
            }

            @Override protected void afterHookedMethod(MethodHookParam p) {
                Object m = p.getObjectExtra("copy");
                if (m != null) ((MotionEvent) m).recycle();
            }
        });
    }

    private static float shiftFor(View root, float x) {
        float w = root.getResources().getDisplayMetrics().widthPixels;
        float h = root.getResources().getDisplayMetrics().heightPixels;
        int zone = 34;
        try { zone = Integer.parseInt(Hook.prop("debug.cgx.zone", "34")); } catch (NumberFormatException ignored) { }
        if (!logged) { logged = true; Hook.log("zone active on " + root.getClass().getName()); }
        if (zone <= 0 || w > h || "1".equals(Hook.prop("debug.cgx.off", "0"))) return 0f;
        float start = w * (1f - Math.min(zone, 50) / 100f);
        return x >= w * 0.5f && x < start ? w * 0.45f - x : 0f;
    }
}
