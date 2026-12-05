package cgx.coloros;

import android.graphics.drawable.Drawable;
import android.view.View;
import de.robv.android.xposed.XposedHelpers;

/** Real backdrop blur through the platform's BackgroundBlurDrawable; null when this ROM does not allow it. */
final class RealBlur {
    static Drawable create(View v, int radiusPx, float cornerPx, int tint) {
        try {
            Object vri = XposedHelpers.callMethod(v, "getViewRootImpl");
            if (vri == null) return null;
            Object d = XposedHelpers.callMethod(vri, "createBackgroundBlurDrawable");
            if (d == null) return null;
            XposedHelpers.callMethod(d, "setBlurRadius", Integer.valueOf(radiusPx));
            XposedHelpers.callMethod(d, "setCornerRadius", Float.valueOf(cornerPx));
            XposedHelpers.callMethod(d, "setColor", Integer.valueOf(tint));
            return (Drawable) d;
        } catch (Throwable t) {
            Hook.log("real blur unavailable: " + t);
            return null;
        }
    }
}
