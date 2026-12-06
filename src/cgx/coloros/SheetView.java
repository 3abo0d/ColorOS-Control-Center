package cgx.coloros;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A panel that springs up over the Control Center, with real backdrop blur when the ROM allows it. */
final class SheetView extends FrameLayout {
    final FrameLayout panel;
    final int radius;
    private final SpringDriver spring = new SpringDriver();
    private boolean blurTried;
    private final float panelH;

    SheetView(Context c, final Overlay.CC host, String title, View content, float frac) {
        super(c);
        float d = c.getResources().getDisplayMetrics().density;
        setBackgroundColor(0x59000000);
        setClickable(true);
        setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { host.closePage(); } });
        radius = Math.round(32 * d);
        panel = new FrameLayout(c);
        panel.setClickable(true);
        panel.setClipToOutline(true);
        panel.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radius); }
        });
        panel.setBackground(new Overlay.GlassBg(0xF01C1C1E, radius));
        Glassify.apply(panel, radius, false, false);
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * d);
        col.setPadding(pad, Math.round(16 * d), pad, Math.round(8 * d));
        LinearLayout head = new LinearLayout(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(c);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(22);
        t.setTypeface(Fonts.semi(c));
        head.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        FrameLayout x = new FrameLayout(c);
        x.setBackground(new Overlay.GlassBg(0x30FFFFFF, -1));
        x.addView(new Icons.V(c, "close", Color.WHITE), new FrameLayout.LayoutParams(-1, -1));
        x.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { host.closePage(); } });
        head.addView(x, new LinearLayout.LayoutParams(Math.round(36 * d), Math.round(36 * d)));
        col.addView(head, new LinearLayout.LayoutParams(-1, Math.round(48 * d)));
        ScrollView sv = new ScrollView(c);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(content, new FrameLayout.LayoutParams(-1, -2));
        col.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));
        panel.addView(col, new FrameLayout.LayoutParams(-1, -1));
        int w = Math.max(host.getWidth() - Math.round(20 * d), 1);
        panelH = Math.max(host.getHeight(), Math.round(600 * d)) * frac;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, Math.round(panelH), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = Math.round(14 * d);
        addView(panel, lp);
        panel.setTranslationY(panelH + Math.round(80 * d));
        panel.setCameraDistance(10000f * d);
        panel.setPivotX(w / 2f);
        panel.setPivotY(panelH);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        // an upward drag would otherwise close the whole shade instead of scrolling the sheet
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        return super.dispatchTouchEvent(e);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (blurTried || !Overlay.Glow.realBlur) return;
        blurTried = true;
        Drawable b = RealBlur.create(this, Math.max(BackdropBlur.radiusPx, 80), radius, 0x88101014);
        if (b != null) panel.setBackground(new LayerDrawable(new Drawable[]{b, new Overlay.GlassBg(0x18FFFFFF, radius)}));
    }

    void animateIn() {
        final float from = panel.getTranslationY();
        spring.start(1f, 0f, 0f, 190f, 0.82f, new SpringDriver.Update() {
            @Override public void on(float v) {
                panel.setTranslationY(v * from);
                panel.setRotationX(7f * v);
                float scale = 1f - 0.018f * v;
                panel.setScaleX(scale); panel.setScaleY(scale);
            }
        }, null);
        RowReveal.reveal(panel.getChildAt(0) instanceof android.view.ViewGroup
                ? ((android.view.ViewGroup) panel.getChildAt(0)).getChildAt(1) : null,
                getResources().getDisplayMetrics().density, 22L);
    }

    void animateOut(final Runnable end) {
        final float to = panelH + Math.round(90 * getResources().getDisplayMetrics().density);
        final float from = panel.getTranslationY() / to;
        spring.start(from, 0f, 1f, 260f, 1.0f, new SpringDriver.Update() {
            @Override public void on(float v) {
                panel.setTranslationY(v * to);
                panel.setRotationX(7f * v);
                float scale = 1f - 0.018f * v;
                panel.setScaleX(scale); panel.setScaleY(scale);
            }
        }, end);
    }
}
