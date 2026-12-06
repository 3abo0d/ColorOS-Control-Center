package cgx.coloros;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.View;

/** Our own full-screen backdrop blur behind the whole Control Center, independent of the system blur setting. */
final class BackdropBlur extends View {
    /** Shared pixel radius used by per-element glass, so tiles never blur less than the panel behind them. */
    static volatile int radiusPx;
    private final int pct;

    BackdropBlur(Context c, int pct) {
        super(c);
        this.pct = Math.max(0, Math.min(100, pct));
        radiusPx = Math.round(this.pct * 1.8f);
        setTag("backdrop");
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        radiusPx = Math.round(pct * 1.8f);
        if (!Overlay.Glow.realBlur || radiusPx <= 0) return;
        Drawable b = RealBlur.create(this, radiusPx, 0f, 0x22000000);
        if (b != null) setBackground(b);
    }
}
