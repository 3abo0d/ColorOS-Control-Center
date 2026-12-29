package cgx.coloros;

import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.RenderEffect;
import android.graphics.Shader;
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
    private boolean ready;

    Grow(Overlay.CC host, View page, View card, View content, View anchor, View caption, float radius, int fill, float blurDp, boolean tileComesBack) {
        this.host = host; this.page = page; this.card = card; this.content = content;
        this.anchors = new View[]{anchor, caption};
        this.radius = radius; this.fill = fill; this.tileComesBack = tileComesBack;
        this.blurPx = blurDp * page.getResources().getDisplayMetrics().density;
        int[] at = new int[2];
        anchor.getLocationInWindow(at);
        from = new float[]{at[0], at[1], anchor.getWidth() * anchor.getScaleX(), anchor.getHeight() * anchor.getScaleY()};
        ghost = fill == 0 ? new GradientDrawable() : null;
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
        lead.start(pos, 0f, 0f, 240f, 0.95f, new SpringDriver.Update() {
            @Override public void on(float v) { pos = Math.max(0f, v); }
        }, null);
        spring.start(now, 0f, 0f, 300f, 0.95f, new SpringDriver.Update() {
            @Override public void on(float v) { apply(Math.max(0f, v)); }
        }, new Runnable() { @Override public void run() { restore(); end.run(); } });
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
        curRad = mix(Math.min(w, h) / 2f, radius, clamp(v) * clamp(v));   // stays blob-round while it forms
        float light = clamp(v / 0.85f);
        if (ghost != null) {
            ghost.setColor(mixColor(0x80FFFFFF, 0x00FFFFFF, light));
            ghost.setCornerRadius(curRad);
            card.setClipToOutline(v < 0.95f);
        } else {
            Drawable bg = card.getBackground();
            if (bg instanceof Overlay.GlassBg) {
                ((Overlay.GlassBg) bg).setFill(mixColor(0x80FFFFFF, fill, light));
                ((Overlay.GlassBg) bg).setRadius(Math.round(curRad));
            }
            card.setClipToOutline(true);
        }
        card.invalidateOutline();
        float s = w / Math.max(1f, r - l);
        content.setPivotX(0f); content.setPivotY(0f);
        content.setScaleX(s); content.setScaleY(s);
        content.setAlpha(clamp((v - 0.3f) / 0.65f));
        card.setAlpha(clamp(v * 8f));
        float k = clamp(v);
        if (page.getBackground() != null) page.getBackground().setAlpha(Math.round(255f * k));
        for (View a : anchors) if (a != null) a.setAlpha(tileComesBack ? clamp((v - 0.35f) / 0.5f) : clamp(1f - v * 8f));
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
