package cgx.coloros;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;

/**
 * Work that must stay off SystemUI's main thread. While the radios switch (airplane mode) the phone process can take
 * seconds to answer, and a question asked on the main thread freezes the whole panel until it does.
 */
final class Off {
    private static Handler worker;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile int level = 4;
    private static long asked;
    static Runnable changed;

    static synchronized Handler worker() {
        if (worker == null) {
            HandlerThread t = new HandlerThread("cgx-off");
            t.start();
            worker = new Handler(t.getLooper());
        }
        return worker;
    }

    /** Last known mobile signal bars; a fresh reading is fetched in the background. */
    static int signal(Context c) {
        final Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        long now = SystemClock.uptimeMillis();
        if (now - asked > 700L) {
            asked = now;
            worker().post(() -> {
                int v = 4;
                try {
                    TelephonyManager tm = (TelephonyManager) app.getSystemService(Context.TELEPHONY_SERVICE);
                    int sub = SubscriptionManager.getDefaultDataSubscriptionId();
                    if (sub >= 0) tm = tm.createForSubscriptionId(sub);
                    SignalStrength s = tm.getSignalStrength();
                    v = s == null ? 0 : s.getLevel();
                } catch (Throwable ignore) { }
                if (v != level) {
                    level = v;
                    if (changed != null) MAIN.post(changed);
                }
            });
        }
        return level;
    }

    /** If the main thread stops answering right after a toggle, write down where it is stuck. */
    static void watch(final String why) {
        final boolean[] answered = {false};
        MAIN.postDelayed(() -> answered[0] = true, 100L);
        worker().postDelayed(() -> {
            if (answered[0]) return;
            StringBuilder sb = new StringBuilder("main thread stuck after " + why + ":");
            for (StackTraceElement e : Looper.getMainLooper().getThread().getStackTrace()) sb.append("\n  at ").append(e);
            Hook.log(sb.toString());
        }, 1200L);
    }
}
