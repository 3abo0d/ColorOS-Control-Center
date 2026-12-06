package cgx.coloros;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.View;

/** Our own full-screen backdrop blur behind the whole Control Center, independent of the system blur setting. */
final class BackdropBlur extends View {
    /** Shared pixel radius used by per-element glass, so tiles never blur less than the panel behind them. */
    static volatile int radiusPx;
    private final int pct;

    /** Fast mode caps the radius: blur cost grows with it, and this is the one layer that is always on screen. */
    static int calc(int pct) { int r = Math.round(pct * 1.8f); return Glassify.quality == 0 ? Math.min(r, 60) : r; }

    BackdropBlur(Context c, int pct) {
        super(c);
        this.pct = Math.max(0, Math.min(100, pct));
        radiusPx = calc(this.pct);
        setTag("backdrop");
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        radiusPx = calc(pct);
        if (!Overlay.Glow.realBlur || radiusPx <= 0) return;
        Drawable b = RealBlur.create(this, radiusPx, 0f, 0x22000000);
        if (b != null) { setBackground(b); Glassify.register(b, radiusPx, 0.4f); }
    }
}
