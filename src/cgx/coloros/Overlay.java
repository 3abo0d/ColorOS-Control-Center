package cgx.coloros;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Stage 2: replaces the visuals of the separated ColorOS Control Center with our own
 * Apple-style layout and our own tile views. Tile behaviour (click, long click, state) still
 * comes from ColorOS's real QSTile objects, so every tile keeps working.
 * The native panel stays alive but invisible; blur behind it is the ColorOS window blur.
 * Kill switch: setprop debug.cgx.cc 0 (takes effect next time the panel is loaded).
 */
final class Overlay {
    static final String TAG_CC = "cgx_cc_overlay";

    static void attach(Object controller, View rootView, ClassLoader cl) {
        try {
            if (!(rootView instanceof ViewGroup)) return;
            if ("0".equals(Hook.prop("debug.cgx.cc", "1")) || "1".equals(Hook.prop("debug.cgx.off", "0"))) {
                Hook.log("overlay disabled by prop");
                return;
            }
            ViewGroup root = (ViewGroup) rootView;
            for (int i = 0; i < root.getChildCount(); i++) {
                View v = root.getChildAt(i);
                if (TAG_CC.equals(v.getTag())) { ((CC) v).reload(); return; }
            }
            Object mgr = XposedHelpers.getObjectField(controller, "separateQSManager");
            Object interactor = XposedHelpers.getObjectField(mgr, "currentTilesInteractor");
            if (interactor == null) { Hook.log("overlay: currentTilesInteractor is null"); return; }
            List<View> natives = new ArrayList<>();
            for (int i = 0; i < root.getChildCount(); i++) natives.add(root.getChildAt(i));
            CC cc = new CC(root.getContext(), cl, interactor, natives);
            cc.setTag(TAG_CC);
            root.addView(cc, new FrameLayout.LayoutParams(-1, -1));
            Hook.log("overlay attached over " + natives.size() + " native child(ren)");
        } catch (Throwable t) { Hook.log("overlay attach failed: " + t); }
    }

    static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    static String specOf(Object tile) {
        try { String s = (String) XposedHelpers.callMethod(tile, "getTileSpec"); return s == null ? "" : s.toLowerCase(Locale.ROOT); }
        catch (Throwable t) { return ""; }
    }

    static void tileCall(ClassLoader cl, Object tile, String name) {
        try {
            Class<?> qst = XposedHelpers.findClassIfExists("com.android.systemui.plugins.qs.QSTile", cl);
            Class<?> exp = XposedHelpers.findClassIfExists("com.android.systemui.animation.Expandable", cl);
            Method m = qst.getMethod(name, exp);
            m.invoke(tile, new Object[]{null});
        } catch (Throwable t) { Hook.log("tile." + name + " failed: " + t); }
    }

    // ------------------------------------------------------------------ root overlay
    static final class CC extends FrameLayout {
        final ClassLoader cl;
        final Object interactor;
        final List<View> natives;
        final Handler main = new Handler(Looper.getMainLooper());
        final Map<Object, TileBtn> btns = new IdentityHashMap<>();
        final List<Object> listened = new ArrayList<>();
        Slider bright, vol;
        Media media;
        Object cbProxy;
        int builtW = -1;
        boolean listening = false, loggedTiles = false;

        final Runnable refreshRun = new Runnable() { @Override public void run() { refreshAll(); } };
        final ViewTreeObserver.OnPreDrawListener keepHidden = new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                for (View v : natives) if (v.getVisibility() != View.INVISIBLE) v.setVisibility(View.INVISIBLE);
                return true;
            }
        };

        CC(Context c, ClassLoader cl, Object interactor, List<View> natives) {
            super(c);
            this.cl = cl; this.interactor = interactor; this.natives = natives;
            setClipChildren(false);
            for (View v : natives) v.setVisibility(View.INVISIBLE);
        }

        int retries = 0;
        final Runnable retryRun = new Runnable() {
            @Override public void run() {
                try {
                    List<Object> t = readTiles();
                    if (retries < 3 || !t.isEmpty()) Hook.log("overlay retry #" + retries + ": tiles=" + t.size() + " specs=" + specCount());
                    if (!t.isEmpty() && getWidth() > 0) { build(getWidth()); return; }
                } catch (Throwable th) { Hook.log("retry: " + th); }
                scheduleRetry();
            }
        };

        int specCount() {
            try { return ((List<?>) XposedHelpers.callMethod(interactor, "getCurrentTilesSpecs")).size(); }
            catch (Throwable t) { return -1; }
        }

        void scheduleRetry() {
            if (retries >= 14) return;
            retries++;
            main.removeCallbacks(retryRun);
            main.postDelayed(retryRun, 300L + 250L * retries);
        }

        void reload() { retries = 0; if (getWidth() > 0) build(getWidth()); }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (w > 0 && w != builtW) {
                builtW = w;
                post(new Runnable() { @Override public void run() { if (getWidth() > 0) build(getWidth()); } });
            }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            getViewTreeObserver().addOnPreDrawListener(keepHidden);
        }

        @Override protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            try { getViewTreeObserver().removeOnPreDrawListener(keepHidden); } catch (Throwable ignore) { }
            setListening(false);
        }

        @Override public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            try {
                if (visible) {
                    if (btns.isEmpty()) { retries = 0; scheduleRetry(); }
                    setListening(true);
                    refreshAll();
                    if (bright != null) bright.pull();
                    if (vol != null) vol.pull();
                    if (media != null) media.refresh();
                } else setListening(false);
            } catch (Throwable t) { Hook.log("visibility: " + t); }
        }

        List<Object> readTiles() {
            List<Object> out = new ArrayList<>();
            try {
                List<?> l = (List<?>) XposedHelpers.callMethod(interactor, "getCurrentQSTiles");
                for (Object t : l) {
                    if (t == null) continue;
                    try { if (Boolean.FALSE.equals(XposedHelpers.callMethod(t, "isAvailable"))) continue; } catch (Throwable ignore) { }
                    out.add(t);
                }
            } catch (Throwable t) { Hook.log("readTiles: " + t); }
            return out;
        }

        static Object take(List<Object> pool, String... keys) {
            for (String k : keys)
                for (int i = 0; i < pool.size(); i++)
                    if (specOf(pool.get(i)).contains(k)) return pool.remove(i);
            return null;
        }

        static Object any(List<Object> pool) { return pool.isEmpty() ? null : pool.remove(0); }

        FrameLayout.LayoutParams lp(int x, int y, int w, int h) {
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
            p.leftMargin = x; p.topMargin = y; p.gravity = Gravity.TOP | Gravity.START;
            return p;
        }

        void build(int w) {
            try {
                setListening(false);
                builtW = w;
                removeAllViews();
                btns.clear();
                final Context c = getContext();
                float d = c.getResources().getDisplayMetrics().density;
                int M = Math.round(22 * d), G = Math.round(12 * d);
                int cell = (w - 2 * M - 3 * G) / 4;
                List<Object> pool = readTiles();
                if (!loggedTiles) {
                    loggedTiles = true;
                    StringBuilder sb = new StringBuilder("overlay tiles (" + pool.size() + "):");
                    for (Object t : pool) sb.append(' ').append(specOf(t));
                    Hook.log(sb.toString());
                }
                ScrollView sv = new ScrollView(c);
                sv.setVerticalScrollBarEnabled(false);
                sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
                FrameLayout grid = new FrameLayout(c);
                grid.setClipChildren(false);

                // header: date + settings button
                int top = Math.round(48 * d), headH = Math.round(56 * d);
                TextView date = new TextView(c);
                date.setText(new SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(new Date()));
                date.setTextColor(Color.WHITE);
                date.setTextSize(22);
                date.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                date.setGravity(Gravity.CENTER_VERTICAL);
                grid.addView(date, lp(M, top, w / 2, headH));
                int gb = Math.round(44 * d);
                Glyph gear = new Glyph(c, Glyph.GEAR, Color.WHITE);
                gear.setBackground(new GlassBg(0x2EFFFFFF, -1));
                gear.setPadding(gb / 4, gb / 4, gb / 4, gb / 4);
                gear.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try {
                            Intent i = new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            c.startActivity(i);
                        } catch (Throwable t) { Hook.log("settings: " + t); }
                    }
                });
                grid.addView(gear, lp(w - M - gb, top + (headH - gb) / 2, gb, gb));

                int y0 = top + headH + Math.round(8 * d);
                int step = cell + G;

                // connectivity block (2x2) + media (2x2)
                int B = 2 * cell + G;
                GlassView block = new GlassView(c, 0x2EFFFFFF, Math.round(30 * d));
                grid.addView(block, lp(M, y0, B, B));
                Object[] q = {take(pool, "airplane", "flight"), take(pool, "cell", "mobile", "sim", "data"),
                              take(pool, "wifi", "wlan"), take(pool, "bt", "blue")};
                for (int i = 0; i < 4; i++) if (q[i] == null) q[i] = any(pool);
                int qd = Math.round(B / 2f * 0.74f);
                for (int i = 0; i < 4; i++) {
                    if (q[i] == null) continue;
                    int qx = M + (i % 2) * (B / 2) + (B / 2 - qd) / 2;
                    int qy = y0 + (i / 2) * (B / 2) + (B / 2 - qd) / 2;
                    addTile(grid, q[i], qx, qy, qd, false, c);
                }
                media = new Media(c, 2 * cell + G, B);
                grid.addView(media, lp(M + 2 * step, y0, 2 * cell + G, B));

                // 2x2 single tiles + two sliders
                Object[] s = {take(pool, "rotat", "orient"), take(pool, "dnd", "zen", "disturb", "focus", "moon"),
                              take(pool, "flash", "torch"), take(pool, "hotspot", "tether")};
                for (int i = 0; i < 4; i++) if (s[i] == null) s[i] = any(pool);
                for (int i = 0; i < 4; i++) {
                    if (s[i] == null) continue;
                    addTile(grid, s[i], M + (i % 2) * step, y0 + (2 + i / 2) * step, cell, false, c);
                }
                bright = new Slider(c, false);
                vol = new Slider(c, true);
                grid.addView(bright, lp(M + 2 * step, y0 + 2 * step, cell, B));
                grid.addView(vol, lp(M + 3 * step, y0 + 2 * step, cell, B));

                // everything else: 4 per row, with labels
                int labelH = Math.round(22 * d);
                int rowH = cell + G + labelH;
                int baseY = y0 + 4 * step;
                int idx = 0;
                for (Object t : pool) {
                    int x = M + (idx % 4) * step, y = baseY + (idx / 4) * rowH;
                    TileBtn b = addTile(grid, t, x, y, cell, true, c);
                    idx++;
                }
                int rows = (pool.size() + 3) / 4;
                int total = baseY + rows * rowH + Math.round(140 * d);
                sv.addView(grid, new FrameLayout.LayoutParams(w, total));
                addView(sv, new FrameLayout.LayoutParams(-1, -1));
                refreshAll();
                requestLayout();
                if (isShown()) setListening(true);
                if (btns.isEmpty()) scheduleRetry();
                Hook.log("overlay built: w=" + w + " cell=" + cell + " tiles=" + btns.size());
            } catch (Throwable t) {
                Hook.log("overlay build failed, restoring native panel: " + t);
                try { getViewTreeObserver().removeOnPreDrawListener(keepHidden); } catch (Throwable ignore) { }
                for (View v : natives) v.setVisibility(View.VISIBLE);
                removeAllViews();
            }
        }

        TileBtn addTile(FrameLayout grid, Object tile, int x, int y, int dia, boolean label, Context c) {
            TileBtn b = new TileBtn(c, cl, tile, dia);
            grid.addView(b, lp(x, y, dia, dia));
            btns.put(tile, b);
            if (label) {
                TextView tv = new TextView(c);
                tv.setTextColor(0xBFFFFFFF);
                tv.setTextSize(11);
                tv.setGravity(Gravity.CENTER_HORIZONTAL);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                b.labelView = tv;
                grid.addView(tv, lp(x - dp(c, 4), y + dia + dp(c, 3), dia + dp(c, 8), dp(c, 20)));
            }
            return b;
        }

        void refreshAll() {
            for (Map.Entry<Object, TileBtn> e : btns.entrySet()) {
                try {
                    Object st = XposedHelpers.callMethod(e.getKey(), "getState");
                    if (st != null) e.getValue().apply(st);
                } catch (Throwable t) { /* tile not ready */ }
            }
        }

        Object callbackProxy() {
            if (cbProxy != null) return cbProxy;
            try {
                Class<?> cbc = XposedHelpers.findClassIfExists("com.android.systemui.plugins.qs.QSTile$Callback", cl);
                cbProxy = Proxy.newProxyInstance(cl, new Class<?>[]{cbc}, new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method m, Object[] a) {
                        String n = m.getName();
                        if ("onStateChanged".equals(n)) { main.removeCallbacks(refreshRun); main.postDelayed(refreshRun, 30); }
                        else if ("hashCode".equals(n)) return System.identityHashCode(proxy);
                        else if ("equals".equals(n)) return proxy == a[0];
                        else if ("toString".equals(n)) return "CGX.cb";
                        return null;
                    }
                });
            } catch (Throwable t) { Hook.log("callback proxy: " + t); }
            return cbProxy;
        }

        void setListening(boolean on) {
            if (on == listening) return;
            listening = on;
            Object cb = on ? callbackProxy() : cbProxy;
            if (on) {
                listened.clear();
                listened.addAll(btns.keySet());
            }
            for (Object t : listened) {
                try {
                    if (on) {
                        if (cb != null) XposedHelpers.callMethod(t, "addCallback", cb);
                        XposedHelpers.callMethod(t, "setListening", this, Boolean.TRUE);
                    } else {
                        XposedHelpers.callMethod(t, "setListening", this, Boolean.FALSE);
                        if (cb != null) XposedHelpers.callMethod(t, "removeCallback", cb);
                    }
                } catch (Throwable ignore) { }
            }
            if (!on) listened.clear();
        }
    }

    // ------------------------------------------------------------------ pieces
    static final class TileBtn extends FrameLayout {
        final GlassBg bg;
        final ImageView icon;
        TextView labelView;
        final Object tile;

        TileBtn(Context c, final ClassLoader cl, final Object tile, int dia) {
            super(c);
            this.tile = tile;
            bg = new GlassBg(0x2EFFFFFF, -1);
            setBackground(bg);
            icon = new ImageView(c);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int pad = Math.round(dia * 0.27f);
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(dia - 2 * pad, dia - 2 * pad);
            p.gravity = Gravity.CENTER;
            addView(icon, p);
            setClickable(true);
            setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { tileCall(cl, tile, "click"); }
            });
            setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) { tileCall(cl, tile, "longClick"); return true; }
            });
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start();
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) animate().scaleX(1f).scaleY(1f).setDuration(120).start();
            return super.onTouchEvent(e);
        }

        void apply(Object st) {
            try {
                int s = XposedHelpers.getIntField(st, "state"); // 0 unavailable, 1 inactive, 2 active
                boolean active = s == 2;
                bg.setFill(active ? 0xEBFFFFFF : 0x2EFFFFFF);
                setAlpha(s == 0 ? 0.45f : 1f);
                Object ic = XposedHelpers.getObjectField(st, "icon");
                if (ic == null) {
                    Object sup = XposedHelpers.getObjectField(st, "iconSupplier");
                    if (sup instanceof Supplier) ic = ((Supplier<?>) sup).get();
                }
                Drawable dr = null;
                if (ic != null) dr = (Drawable) XposedHelpers.callMethod(ic, "getDrawable", getContext());
                if (dr != null) { dr = dr.mutate(); icon.setImageDrawable(dr); }
                icon.setColorFilter(active ? 0xFF1C1C1E : 0xFFFFFFFF, PorterDuff.Mode.SRC_IN);
                if (labelView != null) {
                    CharSequence l = (CharSequence) XposedHelpers.getObjectField(st, "label");
                    labelView.setText(l == null ? "" : l);
                }
            } catch (Throwable t) { /* keep last good look */ }
        }
    }

    static final class Slider extends View {
        final boolean isVol;
        float value;
        long lastWrite;
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path clip = new Path();
        final RectF rf = new RectF();
        final GlassBg bg = new GlassBg(0x2EFFFFFF, -2);

        Slider(Context c, boolean isVol) {
            super(c);
            this.isVol = isVol;
            setBackground(bg);
            fill.setColor(0xEBFFFFFF);
            pull();
        }

        void pull() {
            try {
                if (isVol) {
                    AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
                    value = am.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                } else {
                    value = Settings.System.getInt(getContext().getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128) / 255f;
                }
            } catch (Throwable t) { /* keep */ }
            invalidate();
        }

        void push(boolean force) {
            long now = System.currentTimeMillis();
            if (!force && now - lastWrite < 40) return;
            lastWrite = now;
            try {
                if (isVol) {
                    AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(value * am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0);
                } else {
                    Settings.System.putInt(getContext().getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, Math.max(1, Math.round(value * 255)));
                }
            } catch (Throwable t) { Hook.log("slider write: " + t); }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                value = Math.max(0f, Math.min(1f, 1f - e.getY() / Math.max(1, getHeight())));
                invalidate();
                push(false);
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                push(true);
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
            }
            return true;
        }

        @Override protected void onDraw(Canvas c) {
            try {
                int w = getWidth(), h = getHeight();
                float r = w / 2f;
                clip.reset();
                rf.set(0, 0, w, h);
                clip.addRoundRect(rf, r, r, Path.Direction.CW);
                c.save();
                c.clipPath(clip);
                c.drawRect(0, h * (1f - value), w, h, fill);
                c.restore();
                Glyph.draw(c, isVol ? Glyph.SPEAKER : Glyph.SUN, w / 2f, h - w * 0.55f, w * 0.62f,
                        value > 0.12f ? 0xFF2A2A2E : 0xFFFFFFFF);
            } catch (Throwable t) { /* skip frame */ }
        }
    }

    static final class Media extends FrameLayout {
        final ImageView art;
        final TextView title, sub;
        final Glyph prev, play, next;
        MediaController mc;
        final MediaController.Callback cb = new MediaController.Callback() {
            @Override public void onMetadataChanged(MediaMetadata m) { update(); }
            @Override public void onPlaybackStateChanged(PlaybackState s) { update(); }
            @Override public void onSessionDestroyed() { refresh(); }
        };

        Media(Context c, int w, int h) {
            super(c);
            setBackground(new GlassBg(0x2EFFFFFF, dp(c, 30)));
            int pad = dp(c, 16), as = dp(c, 52);
            art = new ImageView(c);
            art.setScaleType(ImageView.ScaleType.CENTER_CROP);
            art.setBackgroundColor(0x22FFFFFF);
            art.setClipToOutline(true);
            final int rad = dp(c, 12);
            art.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), rad); }
            });
            addView(art, pos(pad, pad, as, as));
            title = new TextView(c);
            title.setTextColor(Color.WHITE); title.setTextSize(15); title.setSingleLine(true);
            title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            title.setEllipsize(TextUtils.TruncateAt.END);
            addView(title, pos(pad, pad + as + dp(c, 8), w - 2 * pad, dp(c, 22)));
            sub = new TextView(c);
            sub.setTextColor(0xB3FFFFFF); sub.setTextSize(13); sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            addView(sub, pos(pad, pad + as + dp(c, 30), w - 2 * pad, dp(c, 20)));
            int gb = dp(c, 44), by = h - pad - gb;
            prev = new Glyph(c, Glyph.PREV, Color.WHITE);
            play = new Glyph(c, Glyph.PLAY, Color.WHITE);
            next = new Glyph(c, Glyph.NEXT, Color.WHITE);
            addView(prev, pos(w / 6 - gb / 2, by, gb, gb));
            addView(play, pos(w / 2 - gb / 2, by, gb, gb));
            addView(next, pos(w * 5 / 6 - gb / 2, by, gb, gb));
            prev.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { try { if (mc != null) mc.getTransportControls().skipToPrevious(); } catch (Throwable ignore) { } } });
            next.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { try { if (mc != null) mc.getTransportControls().skipToNext(); } catch (Throwable ignore) { } } });
            play.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try {
                        if (mc == null) return;
                        PlaybackState s = mc.getPlaybackState();
                        if (s != null && s.getState() == PlaybackState.STATE_PLAYING) mc.getTransportControls().pause();
                        else mc.getTransportControls().play();
                    } catch (Throwable ignore) { }
                }
            });
            update();
        }

        static FrameLayout.LayoutParams pos(int x, int y, int w, int h) {
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
            p.leftMargin = x; p.topMargin = y; p.gravity = Gravity.TOP | Gravity.START;
            return p;
        }

        void refresh() {
            MediaController pick = null;
            try {
                MediaSessionManager msm = (MediaSessionManager) getContext().getSystemService(Context.MEDIA_SESSION_SERVICE);
                List<MediaController> l = msm.getActiveSessions(null);
                for (MediaController m : l) {
                    PlaybackState s = m.getPlaybackState();
                    if (s != null && s.getState() == PlaybackState.STATE_PLAYING) { pick = m; break; }
                }
                if (pick == null && !l.isEmpty()) pick = l.get(0);
            } catch (Throwable t) { Hook.log("media sessions: " + t); }
            if (mc != null) { try { mc.unregisterCallback(cb); } catch (Throwable ignore) { } }
            mc = pick;
            if (mc != null) { try { mc.registerCallback(cb, new Handler(Looper.getMainLooper())); } catch (Throwable ignore) { } }
            update();
        }

        void update() {
            try {
                MediaMetadata md = mc == null ? null : mc.getMetadata();
                PlaybackState ps = mc == null ? null : mc.getPlaybackState();
                CharSequence t = md == null ? null : md.getText(MediaMetadata.METADATA_KEY_TITLE);
                CharSequence a = md == null ? null : md.getText(MediaMetadata.METADATA_KEY_ARTIST);
                title.setText(TextUtils.isEmpty(t) ? "Not playing" : t);
                sub.setText(a == null ? "" : a);
                Bitmap bm = md == null ? null : md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (bm == null && md != null) bm = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                art.setImageBitmap(bm);
                boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
                play.set(playing ? Glyph.PAUSE : Glyph.PLAY, Color.WHITE);
            } catch (Throwable t) { /* keep */ }
        }
    }

    /** Plain rounded glass panel. */
    static final class GlassView extends View {
        GlassView(Context c, int fill, int radius) { super(c); setBackground(new GlassBg(fill, radius)); }
    }

    /** Translucent fill + iOS-style gradient rim. radius -1 = circle/capsule by shortest side, -2 = capsule. */
    static final class GlassBg extends Drawable {
        int fill;
        final int radius;
        final Paint f = new Paint(Paint.ANTI_ALIAS_FLAG), rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF rf = new RectF();

        GlassBg(int fill, int radius) {
            this.fill = fill; this.radius = radius;
            rim.setStyle(Paint.Style.STROKE);
        }

        void setFill(int c) { if (c != fill) { fill = c; invalidateSelf(); } }

        @Override protected void onBoundsChange(Rect b) {
            rim.setStrokeWidth(Math.max(1f, b.width() * 0.008f + 0.8f));
            rim.setShader(new LinearGradient(b.left, b.top, b.right, b.bottom,
                    new int[]{0x99FFFFFF, 0x14FFFFFF, 0x66FFFFFF}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        }

        @Override public void draw(Canvas c) {
            try {
                Rect b = getBounds();
                float half = Math.min(b.width(), b.height()) / 2f;
                float rad = radius < 0 ? half : Math.min(radius, half);
                f.setColor(fill);
                rf.set(b);
                c.drawRoundRect(rf, rad, rad, f);
                float h = rim.getStrokeWidth() / 2f;
                rf.set(b.left + h, b.top + h, b.right - h, b.bottom - h);
                c.drawRoundRect(rf, rad, rad, rim);
            } catch (Throwable t) { /* skip */ }
        }

        @Override public void setAlpha(int a) { f.setAlpha(a); rim.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter cf) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Small drawn icons so we depend on no resources. */
    static final class Glyph extends View {
        static final int PLAY = 0, PAUSE = 1, PREV = 2, NEXT = 3, SUN = 4, SPEAKER = 5, GEAR = 6;
        int type, color;
        static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG);
        static final Path PATH = new Path();
        static final RectF R = new RectF();

        Glyph(Context c, int type, int color) { super(c); this.type = type; this.color = color; setClickable(true); }

        void set(int t, int col) { type = t; color = col; invalidate(); }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth() - getPaddingLeft() - getPaddingRight();
            int h = getHeight() - getPaddingTop() - getPaddingBottom();
            draw(c, type, getPaddingLeft() + w / 2f, getPaddingTop() + h / 2f, Math.min(w, h), color);
        }

        static void draw(Canvas c, int type, float cx, float cy, float s, int color) {
            try {
                P.setColor(color);
                P.setStyle(Paint.Style.FILL);
                P.setStrokeCap(Paint.Cap.ROUND);
                PATH.reset();
                switch (type) {
                    case PLAY:
                        PATH.moveTo(cx - s * .2f, cy - s * .3f); PATH.lineTo(cx + s * .3f, cy); PATH.lineTo(cx - s * .2f, cy + s * .3f); PATH.close();
                        c.drawPath(PATH, P); break;
                    case PAUSE:
                        R.set(cx - s * .24f, cy - s * .28f, cx - s * .06f, cy + s * .28f); c.drawRoundRect(R, s * .04f, s * .04f, P);
                        R.set(cx + s * .06f, cy - s * .28f, cx + s * .24f, cy + s * .28f); c.drawRoundRect(R, s * .04f, s * .04f, P); break;
                    case NEXT:
                        PATH.moveTo(cx - s * .3f, cy - s * .22f); PATH.lineTo(cx + s * .1f, cy); PATH.lineTo(cx - s * .3f, cy + s * .22f); PATH.close();
                        c.drawPath(PATH, P);
                        R.set(cx + s * .14f, cy - s * .22f, cx + s * .26f, cy + s * .22f); c.drawRoundRect(R, s * .03f, s * .03f, P); break;
                    case PREV:
                        PATH.moveTo(cx + s * .3f, cy - s * .22f); PATH.lineTo(cx - s * .1f, cy); PATH.lineTo(cx + s * .3f, cy + s * .22f); PATH.close();
                        c.drawPath(PATH, P);
                        R.set(cx - s * .26f, cy - s * .22f, cx - s * .14f, cy + s * .22f); c.drawRoundRect(R, s * .03f, s * .03f, P); break;
                    case SUN:
                        c.drawCircle(cx, cy, s * .15f, P);
                        P.setStyle(Paint.Style.STROKE); P.setStrokeWidth(s * .07f);
                        for (int k = 0; k < 8; k++) {
                            double a = Math.PI / 4 * k;
                            c.drawLine(cx + (float) Math.cos(a) * s * .26f, cy + (float) Math.sin(a) * s * .26f,
                                       cx + (float) Math.cos(a) * s * .38f, cy + (float) Math.sin(a) * s * .38f, P);
                        } break;
                    case SPEAKER:
                        PATH.moveTo(cx - s * .36f, cy - s * .12f); PATH.lineTo(cx - s * .2f, cy - s * .12f); PATH.lineTo(cx, cy - s * .3f);
                        PATH.lineTo(cx, cy + s * .3f); PATH.lineTo(cx - s * .2f, cy + s * .12f); PATH.lineTo(cx - s * .36f, cy + s * .12f); PATH.close();
                        c.drawPath(PATH, P);
                        P.setStyle(Paint.Style.STROKE); P.setStrokeWidth(s * .07f);
                        R.set(cx - s * .1f, cy - s * .2f, cx + s * .2f, cy + s * .2f); c.drawArc(R, -45, 90, false, P);
                        R.set(cx - s * .1f, cy - s * .34f, cx + s * .34f, cy + s * .34f); c.drawArc(R, -45, 90, false, P); break;
                    case GEAR:
                        P.setStyle(Paint.Style.STROKE); P.setStrokeWidth(s * .09f);
                        c.drawCircle(cx, cy, s * .2f, P);
                        for (int k = 0; k < 8; k++) {
                            double a = Math.PI / 4 * k;
                            c.drawLine(cx + (float) Math.cos(a) * s * .27f, cy + (float) Math.sin(a) * s * .27f,
                                       cx + (float) Math.cos(a) * s * .37f, cy + (float) Math.sin(a) * s * .37f, P);
                        } break;
                    default: break;
                }
            } catch (Throwable t) { /* skip */ }
        }
    }
}
