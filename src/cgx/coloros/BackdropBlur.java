package cgx.coloros;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.View;

/** Our own full-screen backdrop blur behind the whole Control Center, independent of the system blur setting. */
final class BackdropBlur extends View {
    private final int pct;

    BackdropBlur(Context c, int pct) { super(c); this.pct = pct; setTag("backdrop"); }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!Overlay.Glow.realBlur || pct <= 0) return;
        Drawable b = RealBlur.create(this, Math.round(pct * 1.8f), 0f, 0x22000000);
        if (b != null) setBackground(b);
    }
}
