package cgx.coloros;

import android.graphics.Bitmap;

/** Small CPU box blur (3 passes ~ gaussian) for the low-resolution backdrop snapshot. Premultiplied-correct. */
final class SnapBlur {
    private SnapBlur() { }

    static void blur(Bitmap b, int r) {
        if (b == null || r < 1) return;
        int w = b.getWidth(), h = b.getHeight(), n = w * h;
        int[] px = new int[n];
        b.getPixels(px, 0, w, 0, 0, w, h);
        int[][] ch = new int[4][n];
        for (int i = 0; i < n; i++) {
            int p = px[i], a = p >>> 24;
            ch[0][i] = a;
            ch[1][i] = ((p >> 16) & 255) * a / 255;
            ch[2][i] = ((p >> 8) & 255) * a / 255;
            ch[3][i] = (p & 255) * a / 255;
        }
        int[] tmp = new int[n];
        for (int c = 0; c < 4; c++) {
            for (int pass = 0; pass < 3; pass++) {
                box(ch[c], tmp, w, h, r, true);
                box(tmp, ch[c], w, h, r, false);
            }
        }
        for (int i = 0; i < n; i++) {
            int a = Math.min(255, ch[0][i]);
            if (a <= 0) { px[i] = 0; continue; }
            int rr = Math.min(255, ch[1][i] * 255 / a), gg = Math.min(255, ch[2][i] * 255 / a), bb = Math.min(255, ch[3][i] * 255 / a);
            px[i] = (a << 24) | (rr << 16) | (gg << 8) | bb;
        }
        b.setPixels(px, 0, w, 0, 0, w, h);
    }

    private static int cl(int v, int hi) { return v < 0 ? 0 : (v > hi ? hi : v); }

    private static void box(int[] s, int[] d, int w, int h, int r, boolean horiz) {
        int len = horiz ? w : h, lines = horiz ? h : w, div = 2 * r + 1, hi = len - 1;
        for (int line = 0; line < lines; line++) {
            int base = horiz ? line * w : line, step = horiz ? 1 : w;
            int sum = 0;
            for (int k = -r; k <= r; k++) sum += s[base + cl(k, hi) * step];
            for (int i = 0; i < len; i++) {
                d[base + i * step] = sum / div;
                sum += s[base + cl(i + r + 1, hi) * step] - s[base + cl(i - r, hi) * step];
            }
        }
    }
}
