package cgx.coloros;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;

/**
 * The reference "tile becomes the menu" motion. The card's real bounds travel from the pressed tile to the menu
 * (no stretching), its content scales with the width and fades in, the pressed-light fill darkens on the way,
 * and everything behind blurs and dims in step. Closing runs the same path backwards.
 */
final class Grow {
    private final Overlay.CC host;
    private final View page, card, content;
    private final View[] anchors;          // the tile (and its caption) that turns into the menu
    private final float[] from;            // window rect of the tile
    private final float radius, blurPx;
    private final int fill;                // final card fill, 0 = no card (floating pills)
    private final boolean tileComesBack;   // small dropdowns show the tile again underneath
    private final SpringDriver spring = new SpringDriver();   // size, fade, blur
    private final SpringDriver lead = new SpringDriver();     // position, slightly ahead of the size
    private float pos;
    private final GradientDrawable ghost;
    private int l, t, r, b;
    private float fl, ft, fw, fh, now, curRad;
    private int lastBlur = -1;
    private boolean ready, closing, done;
    private final float startRad;          // the pressed tile's own corner radius
    private BitmapDrawable tileShot;       // picture of the tile, fading out while the menu fades in

    Grow(Overlay.CC host, View page, View card, View content, View anchor, View caption, float radius, int fill, float blurDp, boolean tileComesBack) {
        this.host = host; this.page = page; this.card = card; this.content = content;
        this.anchors = new View[]{anchor, caption};
        this.radius = radius; this.fill = fill; this.tileComesBack = tileComesBack;
        this.blurPx = blurDp * page.getResources().getDisplayMetrics().density;
        int[] at = new int[2];
        anchor.getLocationInWindow(at);
        from = new float[]{at[0], at[1], anchor.getWidth() * anchor.getScaleX(), anchor.getHeight() * anchor.getScaleY()};
        ghost = fill == 0 ? new GradientDrawable() : null;
        float half = Math.min(anchor.getWidth(), anchor.getHeight()) / 2f;
        float rad = half;
        if (anchor.getBackground() instanceof Overlay.GlassBg) {
            int own = ((Overlay.GlassBg) anchor.getBackground()).radius;
            if (own >= 0) rad = Math.min(own, half);
        } else if (half > 48f * page.getResources().getDisplayMetrics().density) {
            rad = 34f * page.getResources().getDisplayMetrics().density;   // big square tiles and the block
        }
        startRad = rad;
        try {
            Bitmap pic = Bitmap.createBitmap(anchor.getWidth(), anchor.getHeight(), Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(pic);
            anchor.draw(cv);
            if (caption != null && caption.getVisibility() == View.VISIBLE) {
                cv.translate(caption.getLeft() - anchor.getLeft(), caption.getTop() - anchor.getTop());
                caption.draw(cv);
            }
            tileShot = new BitmapDrawable(page.getResources(), pic);
            tileShot.setFilterBitmap(true);
        } catch (Throwable t) { tileShot = null; }   // hardware artwork cannot be drawn in software: skip the picture
    }

    void open() {
        card.setAlpha(0f);
        if (page.getBackground() != null) page.getBackground().mutate().setAlpha(0);
        Motion.whenLaidOut(card, new Runnable() {
            @Override public void run() {
                measure();
                apply(0f);
                lead.start(0f, 0f, 1f, 210f * HoldMenu.springScale, 0.82f, new SpringDriver.Update() {
                    @Override public void on(float v) { pos = v; }
                }, null);
                spring.start(0f, 0f, 1f, 140f * HoldMenu.springScale, 0.76f, new SpringDriver.Update() {
                    @Override public void on(float v) { apply(v); }
                }, new Runnable() { @Override public void run() { settle(); } });
            }
        });
    }

    void close(final Runnable end) {
        if (!ready) { restore(); end.run(); return; }
        closing = true;
        final Runnable finish = new Runnable() { @Override public void run() {
            if (done) return;
            done = true; restore(); end.run();
        } };
        lead.start(pos, 0f, 0f, 240f, 0.95f, new SpringDriver.Update() {
            @Override public void on(float v) { pos = Math.max(0f, v); }
        }, null);
        spring.start(now, 0f, 0f, 300f, 0.95f, new SpringDriver.Update() {
            @Override public void on(float v) {
                if (done) return;
                apply(Math.max(0f, v));
                if (v < 0.04f) card.post(finish);   // do not wait out the spring's long tail
            }
        }, finish);
    }

    private void measure() {
        ready = true;
        l = card.getLeft(); t = card.getTop(); r = card.getRight(); b = card.getBottom();
        int[] at = new int[2];
        card.getLocationInWindow(at);
        fl = from[0] - (at[0] - l); ft = from[1] - (at[1] - t); fw = from[2]; fh = from[3];
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), curRad); }
        });
        if (ghost != null) card.setBackground(ghost);
        if (tileShot != null) card.getOverlay().add(tileShot);
    }

    private static float mix(float a, float b, float k) { return a + (b - a) * k; }
    private static float clamp(float v) { return v < 0f ? 0f : v > 1f ? 1f : v; }

    private static int mixColor(int a, int b, float k) {
        return Color.argb(Math.round(mix(Color.alpha(a), Color.alpha(b), k)), Math.round(mix(Color.red(a), Color.red(b), k)),
                Math.round(mix(Color.green(a), Color.green(b), k)), Math.round(mix(Color.blue(a), Color.blue(b), k)));
    }

    private void apply(float v) {
        now = v;
        float w = Math.max(1f, mix(fw, r - l, v)), h = Math.max(1f, mix(fh, b - t, v));
        // travel by the centre, so the shape flows toward its place while it is still swelling
        float x = mix(fl + fw / 2f, (l + r) / 2f, pos) - w / 2f, y = mix(ft + fh / 2f, (t + b) / 2f, pos) - h / 2f;
        card.setLeftTopRightBottom(Math.round(x), Math.round(y), Math.round(x + w), Math.round(y + h));
        curRad = mix(startRad, radius, clamp(v));   // the tile's corners turn into the menu's corners: never a circle
        float light = clamp(v / 0.4f);
        if (ghost != null) {   // floating pills: a dark pane that melts away once they are out
            ghost.setColor(mixColor(0xC0262628, 0x00262628, clamp((v - 0.35f) / 0.6f)));
            ghost.setCornerRadius(curRad);
            card.setClipToOutline(v < 0.95f);
        } else {
            Drawable bg = card.getBackground();
            if (bg instanceof Overlay.GlassBg) {
                ((Overlay.GlassBg) bg).setFill(mixColor(0x00262628, fill, light));
                ((Overlay.GlassBg) bg).setRadius(Math.round(curRad));
            }
            card.setClipToOutline(true);
        }
        if (tileShot != null) {   // kept at its own size in the middle of the growing shape, so it never stretches
            int tl = Math.round((w - fw) / 2f), tt = Math.round((h - fh) / 2f);
            tileShot.setBounds(tl, tt, tl + Math.round(fw), tt + Math.round(fh));
            tileShot.setAlpha(Math.round(255f * clamp(1f - v / 0.4f)));
        }
        card.invalidateOutline();
        float s = w / Math.max(1f, r - l);
        content.setPivotX(0f); content.setPivotY(0f);
        content.setScaleX(s); content.setScaleY(s);
        content.setAlpha(clamp((v - 0.12f) / 0.55f));
        card.setAlpha(v > 0.001f ? 1f : 0f);
        float k = clamp(v);
        if (page.getBackground() != null) page.getBackground().setAlpha(Math.round(255f * k));
        for (View a : anchors) if (a != null) a.setAlpha(tileComesBack ? clamp((v - 0.35f) / 0.5f) : clamp(1f - v * 8f));
        if (closing) {   // last stretch: the shape fades away while the real tile fades back in
            card.setAlpha(clamp(v / 0.3f));
            for (View a : anchors) if (a != null) a.setAlpha(clamp(1f - v / 0.3f));
        }
        blur(k);
    }

    /** Blur in 4 px steps: a new RenderEffect only when it visibly changes. */
    private void blur(float k) {
        int px = Math.round(blurPx * k / 6f) * 6;
        if (px == lastBlur || Build.VERSION.SDK_INT < 31 || host.page != page && host.page != null) return;
        lastBlur = px;
        RenderEffect fx = px <= 0 ? null : RenderEffect.createBlurEffect(px, px, Shader.TileMode.CLAMP);
        for (int i = 0; i < host.getChildCount(); i++) {
            View ch = host.getChildAt(i);
            if (ch != page && ch.getTag() == null) ch.setRenderEffect(fx);
        }
    }

    private void settle() {
        lead.cancel();
        pos = 1f;
        apply(1f);
        if (card instanceof ViewGroup) card.setLeftTopRightBottom(l, t, r, b);
    }

    void restore() {
        spring.cancel();
        lead.cancel();
        for (View a : anchors) if (a != null) a.setAlpha(1f);
        if (host.page == null) host.blurBehind(null, false);
    }
}
