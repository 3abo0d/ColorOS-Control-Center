package cgx.coloros;

import android.view.View;

/**
 * v4.0.0: the row-by-row reveal is gone. It rebuilt pages as staggered rows on every switch, which
 * caused the half-loaded look and the lag. Pages and menus now appear whole; only the tilt animates.
 * The methods are kept (as no-ops) so existing call sites stay valid.
 */
final class RowReveal {
    private RowReveal() { }
    static void revealDeep(View root, float density, long stepMs) { }
    static void reveal(View root, float density, long stepMs) { }
}
