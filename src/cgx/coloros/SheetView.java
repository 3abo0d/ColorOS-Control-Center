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
    private final float panelH, panelW;
    private int hostW, hostH, bottomM;
    private float oPx, oPy;
    private boolean dragged;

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
        attachDrag(head, host);
        ScrollView sv = new ScrollView(c);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(content, new FrameLayout.LayoutParams(-1, -2));
        col.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));
        panel.addView(col, new FrameLayout.LayoutParams(-1, -1));
        int w = Math.max(host.getWidth() - Math.round(20 * d), 1);
        panelH = Math.max(host.getHeight(), Math.round(600 * d)) * frac;
        panelW = w;
        hostW = host.getWidth(); hostH = Math.max(host.getHeight(), Math.round(600 * d)); bottomM = Math.round(14 * d);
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
        Drawable b = RealBlur.create(this, Glassify.sheetRadius(), radius, 0x88101014);
        if (b != null) panel.setBackground(new LayerDrawable(new Drawable[]{b, new Overlay.GlassBg(0x18FFFFFF, radius)}));
    }

    /** Where the sheet flies in from / back to (host coordinates). Negative = unknown, falls back to the bottom centre. */
    void setOrigin(float x, float y) {
        float left = (hostW - panelW) / 2f, top = hostH - bottomM - panelH;
        if (x < 0f || y < 0f) { x = hostW / 2f; y = hostH - bottomM; }
        oPx = x - left; oPy = y - top;
    }

    private void setScrim(float a) {
        try { Drawable bg = getBackground(); if (bg != null) bg.setAlpha(Math.round(255f * Math.max(0f, Math.min(1f, a)))); } catch (Throwable ignore) { }
    }

    /** iOS-style: drag the title bar down to dismiss, with a rubber band and the background zooming back as you go. */
    private void attachDrag(View head, final Overlay.CC host) {
        final float dd = getResources().getDisplayMetrics().density;
        head.setOnTouchListener(new View.OnTouchListener() {
            float y0;
            android.view.VelocityTracker vt;
            @Override public boolean onTouch(View v, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    spring.cancel();
                    y0 = e.getRawY();
                    if (vt != null) vt.recycle();
                    vt = android.view.VelocityTracker.obtain();
                    vt.addMovement(e);
                    return true;
                }
                if (vt == null) return false;
                if (a == MotionEvent.ACTION_MOVE) {
                    vt.addMovement(e);
                    float dy = e.getRawY() - y0;
                    float ty = dy >= 0f ? dy : dy * 0.15f;
                    panel.setTranslationY(ty);
                    host.bgDirect(1f - Math.max(0f, Math.min(1f, ty / panelH)) * 0.8f);
                    return true;
                }
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    vt.computeCurrentVelocity(1000);
                    float vy = vt.getYVelocity();
                    vt.recycle();
                    vt = null;
                    float ty = panel.getTranslationY();
                    if (a == MotionEvent.ACTION_UP && (ty > 120f * dd || vy > 1500f)) {
                        dragged = true;
                        host.closePage();
                    } else {
                        final float from = ty;
                        spring.start(1f, 0f, 0f, Motion.stiff(), Motion.ratio(), new SpringDriver.Update() {
                            @Override public void on(float t) { panel.setTranslationY(t * from); }
                        }, new Runnable() { @Override public void run() { panel.setTranslationY(0f); } });
                        host.zoomBg(true);
                    }
                    return true;
                }
                return true;
            }
        });
    }

    void animateIn() {
        if (!Motion.fly) {
            final float from = panel.getTranslationY();
            spring.start(1f, 0f, 0f, Motion.stiff() * 0.9f, Math.max(0.6f, Motion.ratio() + 0.02f), new SpringDriver.Update() {
                @Override public void on(float v) {
                    panel.setTranslationY(v * from);
                    panel.setRotationX(Math.min(Tilt.deg * 0.6f, 14f) * v);
                    float scale = 1f - 0.018f * v;
                    panel.setScaleX(scale); panel.setScaleY(scale);
                }
            }, new Runnable() { @Override public void run() { Glint.play(panel); } });
            return;
        }
        // v4.1.0: the sheet flies out of the spot you touched
        final float s0 = 0.12f;
        panel.setPivotX(oPx); panel.setPivotY(oPy);
        panel.setTranslationY(0f);
        panel.setScaleX(s0); panel.setScaleY(s0); panel.setAlpha(0f);
        setScrim(0f);
        final float tilt = Math.min(Tilt.deg * 0.6f, 14f);
        spring.start(0f, 0f, 1f, Motion.stiff(), Motion.ratio(), new SpringDriver.Update() {
            @Override public void on(float v) {
                float s = s0 + (1f - s0) * v;
                panel.setScaleX(s); panel.setScaleY(s);
                panel.setAlpha(Math.max(0f, Math.min(1f, v * 3f)));
                panel.setRotationX((1f - v) * tilt);
                setScrim(v);
            }
        }, new Runnable() {
            @Override public void run() {
                panel.setScaleX(1f); panel.setScaleY(1f); panel.setAlpha(1f); panel.setRotationX(0f); setScrim(1f);
                if (Tilt.haptic) { try { performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignore) { } }
            }
        });
        Glint.play(panel);
    }

    void animateOut(final Runnable end) {
        if (Motion.fly && !dragged) {
            final float s0 = 0.12f;
            final float tilt = Math.min(Tilt.deg * 0.6f, 14f);
            spring.start(1f, 0f, 0f, Motion.CLOSE_K, Motion.CLOSE_R, new SpringDriver.Update() {
                @Override public void on(float v) {
                    float s = s0 + (1f - s0) * Math.max(0f, v);
                    panel.setScaleX(s); panel.setScaleY(s);
                    panel.setAlpha(Math.max(0f, Math.min(1f, v * 1.8f)));
                    panel.setRotationX((1f - v) * tilt);
                    setScrim(v);
                }
            }, end);
            return;
        }
        final float to = panelH + Math.round(90 * getResources().getDisplayMetrics().density);
        final float from = panel.getTranslationY() / to;
        spring.start(from, 0f, 1f, 260f, 1.0f, new SpringDriver.Update() {
            @Override public void on(float v) {
                panel.setTranslationY(v * to);
                panel.setRotationX(Math.min(Tilt.deg * 0.6f, 14f) * v);
                float scale = 1f - 0.018f * v;
                panel.setScaleX(scale); panel.setScaleY(scale);
                setScrim(1f - v);
            }
        }, end);
    }
}
