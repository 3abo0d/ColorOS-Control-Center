package cgx.coloros;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.WeakHashMap;

import de.robv.android.xposed.XposedHelpers;

/** Glass menu that springs out of a tile (with a 3D tilt) above the Control Center. One per hold. */
final class HoldMenu extends FrameLayout {
    final Overlay.CC host;
    final FrameLayout card;
    final LinearLayout col;
    final Object tile;
    final String spec, label, key, nm;
    final List<ConnCard> cards = new ArrayList<>();
    private final SpringDriver spring = new SpringDriver();
    private final Handler h = new Handler(Looper.getMainLooper());
    private final float d;
    private float ox, oy;
    private int cardLeft, cardTop;
    private boolean conn;

    static float tiltScale = 1f, springScale = 1f;
    static int holdMs = 200;

    static void load(android.content.SharedPreferences p) {
        try {
            Tilt.load(p); Motion.load(p); tiltScale = Tilt.k(); Glassify.loadQuality(p); Glassify.loadDelay(p);
            springScale = new float[]{0.7f, 1f, 1.45f}[Math.max(0, Math.min(2, p.getInt("spring_lvl", 1)))];
            holdMs = new int[]{140, 200, 360}[Math.max(0, Math.min(2, p.getInt("hold_lvl", 1)))];
            Overlay.Glow.squircle = p.getInt("corner_lvl", 0) == 0;
        } catch (Throwable ignore) { }
    }

    // ------------------------------------------------------------------ shared tilt helper
    private static final WeakHashMap<View, SpringDriver> BACK = new WeakHashMap<>();

    /** Tilts a view toward the finger like a card on a table, then springs back on release. */
    static void tilt(final View v, MotionEvent e, float maxDeg) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) { springBack(v); return; }
        maxDeg *= tiltScale;
        if (maxDeg <= 0f) return;
        float w = v.getWidth(), hh = v.getHeight();
        if (w <= 0 || hh <= 0) return;
        SpringDriver sd = BACK.get(v);
        if (sd != null) sd.cancel();
        float nx = Math.max(-1f, Math.min(1f, (e.getX() - w / 2f) / (w / 2f)));
        float ny = Math.max(-1f, Math.min(1f, (e.getY() - hh / 2f) / (hh / 2f)));
        v.setCameraDistance(9000f * v.getResources().getDisplayMetrics().density);
        v.setRotationY(nx * maxDeg);
        v.setRotationX(-ny * maxDeg);
    }

    static void springBack(final View v) {
        final float ry = v.getRotationY(), rx = v.getRotationX();
        if (ry == 0f && rx == 0f) return;
        SpringDriver sd = BACK.get(v);
        if (sd == null) { sd = new SpringDriver(); BACK.put(v, sd); }
        sd.start(1f, 0f, 0f, 240f * springScale, 0.45f, new SpringDriver.Update() {
            @Override public void on(float t) { v.setRotationY(ry * t); v.setRotationX(rx * t); }
        }, null);
    }

    static Overlay.CC hostOf(View v) {
        android.view.ViewParent p = v.getParent();
        while (p != null) { if (p instanceof Overlay.CC) return (Overlay.CC) p; p = p.getParent(); }
        return null;
    }

    static void performHaptic(View v) { buzz(v, android.os.VibrationEffect.EFFECT_CLICK); }

    /** Drives the vibrator directly: ColorOS ignores some of the view haptic constants. */
    static void buzz(View v, int effect) {
        if (!Tilt.haptic) return;
        try {
            android.os.Vibrator vb = (android.os.Vibrator) v.getContext().getSystemService(Context.VIBRATOR_SERVICE);
            vb.vibrate(android.os.VibrationEffect.createPredefined(effect));
        } catch (Throwable t) { v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); }
    }

    /** ColorOS calls it "Power saving"; we call it what iOS does. */
    static String fix(String t) {
        if (t == null) return "";
        String l = t.toLowerCase(Locale.ROOT);
        if (l.contains("power saving") || l.contains("battery saver") || l.equals("power saver")) return "Battery Saver";
        if (l.contains("high perf")) return "Performance";
        return t;
    }

    /** 1 = ringer, 2 = Do Not Disturb, 0 = anything else. These two open on a tap, like the reference. */
    static int kind(Object tile) {
        try {
            String k = Overlay.specOf(tile);
            try { Object st = XposedHelpers.callMethod(tile, "getState"); k += " " + String.valueOf(XposedHelpers.getObjectField(st, "label")).toLowerCase(Locale.ROOT); }
            catch (Throwable ignore) { }
            String n = Icons.nameFor(k);
            if ("moon".equals(n)) return 2;
            return "bell".equals(n) || "silent".equals(n) || "vibrate".equals(n) ? 1 : 0;
        } catch (Throwable t) { return 0; }
    }

    View anchor;
    private Grow grow;
    private int style;   // 0 card, 1 ringer dropdown, 2 floating pills

    // ------------------------------------------------------------------ entry points
    static void open(Overlay.CC host, View anchor, Object tile) {
        try {
            if (host == null || host.getWidth() <= 0 || host.editing) return;
            HoldMenu m = new HoldMenu(host, anchor, 0f, 0f, tile, false);
            m.buildTile();
            host.showPage(m);
        } catch (Throwable t) { Hook.log("holdmenu open: " + t); Overlay.tileCall(host.cl, tile, "longClick"); }
    }

    static void openConn(Overlay.CC host, View anchor) {
        try {
            if (host == null || host.getWidth() <= 0 || host.editing) return;
            HoldMenu m = new HoldMenu(host, anchor, 0f, 0f, null, true);
            m.buildConn();
            host.showPage(m);
        } catch (Throwable t) { Hook.log("holdmenu conn: " + t); host.showConnectivityPage(); }
    }

    /** v4.8.0: hold an empty spot of the grid for Edit Controls / Tidy Up / Tidy Each Page / Add a Control. */
    static void openBackground(Overlay.CC host, float x, float y) {
        try {
            if (host == null || host.getWidth() <= 0 || host.editing || host.page != null) return;
            HoldMenu m = new HoldMenu(host, null, x, y, null, false);
            m.buildBackground();
            host.showPage(m);
        } catch (Throwable t) { Hook.log("holdmenu background: " + t); }
    }

    /** The + button's dropdown. */
    static void openPlus(Overlay.CC host, View anchor) {
        try {
            if (host == null || host.getWidth() <= 0 || host.page != null) return;
            HoldMenu m = new HoldMenu(host, anchor, 0f, 0f, null, false);
            m.style = 3;
            m.buildBackground();
            host.showPage(m);
        } catch (Throwable t) { Hook.log("plus menu: " + t); }
    }

    private HoldMenu(final Overlay.CC host, View anchor, float px, float py, Object tile, boolean conn) {
        super(host.getContext());
        this.host = host;
        this.tile = tile;
        this.conn = conn;
        this.anchor = anchor;
        Context c = getContext();
        d = c.getResources().getDisplayMetrics().density;
        spec = tile == null ? "" : Overlay.specOf(tile);
        String l = "";
        if (tile != null) {
            try { Object st = XposedHelpers.callMethod(tile, "getState"); Object lo = XposedHelpers.getObjectField(st, "label"); if (lo != null) l = String.valueOf(lo); }
            catch (Throwable ignore) { }
        }
        label = l;
        key = (spec + " " + l.toLowerCase(Locale.ROOT));
        String n = Icons.nameFor(key);
        nm = n == null ? "" : n;
        setBackgroundColor(0x3A000000);
        setClickable(true);
        setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { host.closePage(); } });
        if (anchor != null) {
            int[] a = new int[2], b = new int[2];
            anchor.getLocationInWindow(a);
            host.getLocationInWindow(b);
            ox = a[0] - b[0] + anchor.getWidth() / 2f;
            oy = a[1] - b[1] + anchor.getHeight() / 2f;
        } else { ox = px; oy = py; }
        card = new FrameLayout(c);
        card.setClickable(true);
        card.setClipToOutline(true);
        final int rad = Math.round(34 * d);
        card.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), rad); }
        });
        card.setBackground(new Overlay.GlassBg(0xB81C1C1E, rad));
        Glassify.apply(card, rad, false, true);
        col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        int p = Math.round(16 * d);
        col.setPadding(p, p, p, p);
    }

    // ------------------------------------------------------------------ small view builders
    private TextView text(String s, float sp, int color, boolean semi) {
        TextView t = new TextView(getContext());
        t.setText(s); t.setTextSize(sp); t.setTextColor(color); t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setTypeface(semi ? Fonts.semi(getContext()) : Fonts.regular(getContext()));
        return t;
    }

    private int dp(float v) { return Math.round(v * d); }

    private View iconDisc(String name, int color, int size) {
        FrameLayout f = new FrameLayout(getContext());
        f.setBackground(new Overlay.GlassBg(0x2EFFFFFF, -1));
        ImageView iv = new ImageView(getContext());
        Drawable dr = name == null || name.isEmpty() ? new Overlay.SpecIcon(key, color) : Overlay.SpecIcon.named(name, color);
        iv.setImageDrawable(dr);
        int pad = Math.round(size * 0.24f);
        f.addView(iv, new FrameLayout.LayoutParams(size - 2 * pad, size - 2 * pad, Gravity.CENTER));
        f.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return f;
    }

    private View row(String icon, int iconColor, String title, String sub, final Runnable tap) {
        LinearLayout r = new LinearLayout(getContext());
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(12), dp(10), dp(12), dp(10));
        r.setBackground(new Overlay.GlassBg(0x18FFFFFF, dp(22)));
        r.addView(iconDisc(icon, iconColor, dp(38)));
        LinearLayout tx = new LinearLayout(getContext());
        tx.setOrientation(LinearLayout.VERTICAL);
        tx.setPadding(dp(12), 0, 0, 0);
        tx.addView(text(title, 16, Color.WHITE, true));
        if (sub != null && !sub.isEmpty()) tx.addView(text(sub, 12.5f, 0x99FFFFFF, false));
        r.addView(tx, new LinearLayout.LayoutParams(0, -2, 1f));
        if (tap != null) {
            r.setClickable(true);
            r.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { tap.run(); } });
            r.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) { tilt(v, e, 5f); return false; }
            });
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(7);
        r.setLayoutParams(lp);
        return r;
    }

    private View chips(String[] names, int selected, final IntCb cb) {
        final LinearLayout l = new LinearLayout(getContext());
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setBackground(new Overlay.GlassBg(0x14FFFFFF, dp(20)));
        l.setPadding(dp(4), dp(4), dp(4), dp(4));
        final TextView[] tv = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            TextView t = text(names[i], 13, i == selected ? Color.BLACK : Color.WHITE, true);
            t.setGravity(Gravity.CENTER);
            t.setBackground(new Overlay.GlassBg(i == selected ? 0xF2FFFFFF : 0x00000000, dp(16)));
            tv[i] = t;
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    for (int j = 0; j < tv.length; j++) {
                        tv[j].setTextColor(j == idx ? Color.BLACK : Color.WHITE);
                        tv[j].setBackground(new Overlay.GlassBg(j == idx ? 0xF2FFFFFF : 0x00000000, dp(16)));
                    }
                    cb.on(idx);
                }
            });
            l.addView(t, new LinearLayout.LayoutParams(0, dp(38), 1f));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        l.setLayoutParams(lp);
        return l;
    }

    /** Video-style option stack: full-width glass pills, the chosen one solid white. */
    private View pills(String[] names, String[] icons, int selected, final IntCb cb) {
        final LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        final int n = names.length;
        final LinearLayout[] pl = new LinearLayout[n];
        final TextView[] tv = new TextView[n];
        final Icons.V[] ic = new Icons.V[n];
        for (int i = 0; i < n; i++) {
            final int idx = i;
            LinearLayout r = new LinearLayout(getContext());
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(18), 0, dp(18), 0);
            if (icons != null && icons[i] != null) {
                ic[i] = new Icons.V(getContext(), icons[i], Color.WHITE);
                LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(22), dp(22));
                ip.rightMargin = dp(12);
                r.addView(ic[i], ip);
            }
            tv[i] = text(names[i], 16, Color.WHITE, true);
            r.addView(tv[i], new LinearLayout.LayoutParams(0, -2, 1f));
            r.setClickable(true);
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    paintPills(pl, tv, ic, idx);
                    cb.on(idx);
                    headRefreshSoon();
                }
            });
            r.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) { tilt(v, e, 4f); return false; }
            });
            pl[i] = r;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(48));
            lp.topMargin = dp(i == 0 ? 6 : 7);
            box.addView(r, lp);
        }
        paintPills(pl, tv, ic, selected);
        return box;
    }

    private void paintPills(LinearLayout[] pl, TextView[] tv, Icons.V[] ic, int sel) {
        for (int j = 0; j < pl.length; j++) {
            boolean on = j == sel;
            pl[j].setBackground(new Overlay.GlassBg(on ? 0xF5FFFFFF : 0x1EFFFFFF, dp(24)));
            tv[j].setTextColor(on ? 0xFF1C1C1E : Color.WHITE);
            if (ic[j] != null) ic[j].setColor(on ? 0xFF1C1C1E : 0xE6FFFFFF);
        }
    }

    /** Plain icon + title row for the background menu (no box, like the reference). */
    private View menuRow(String icon, String title, final Runnable tap) {
        LinearLayout r = new LinearLayout(getContext());
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(8), 0, dp(8), 0);
        Icons.V iv = new Icons.V(getContext(), icon, Color.WHITE);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(24), dp(24));
        ip.rightMargin = dp(16);
        r.addView(iv, ip);
        r.addView(text(title, 17, Color.WHITE, true), new LinearLayout.LayoutParams(0, -2, 1f));
        r.setClickable(true);
        r.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { tap.run(); } });
        r.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) { tilt(v, e, 3f); return false; }
        });
        r.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(52)));
        return r;
    }

    interface IntCb { void on(int v); }
    interface FloatCb { void on(float v); }

    /** Horizontal glass slider, 0..1. */
    private final class GSlider extends View {
        float p;
        final FloatCb cb;
        final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        GSlider(Context c, float start, FloatCb cb) { super(c); p = start; this.cb = cb; }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            float w = getWidth(), hh = getHeight(), r = hh / 2f;
            paint.setColor(0x33FFFFFF);
            cv.drawRoundRect(0, 0, w, hh, r, r, paint);
            cv.save();
            cv.clipRect(0, 0, Math.max(hh, w * p), hh);
            paint.setColor(0xF2FFFFFF);
            cv.drawRoundRect(0, 0, w, hh, r, r, paint);
            cv.restore();
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) return true;
            p = Math.max(0f, Math.min(1f, e.getX() / Math.max(1, getWidth())));
            invalidate();
            cb.on(p);
            return true;
        }
    }

    private View slider(float start, FloatCb cb) {
        GSlider s = new GSlider(getContext(), start, cb);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(40));
        lp.topMargin = dp(10);
        s.setLayoutParams(lp);
        return s;
    }

    private View section(String s) {
        TextView t = text(s.toUpperCase(Locale.ROOT), 11, 0x80FFFFFF, true);
        t.setPadding(dp(6), dp(12), 0, 0);
        return t;
    }

    // ------------------------------------------------------------------ tile menu content
    private int stateOf() {
        try { return XposedHelpers.getIntField(XposedHelpers.callMethod(tile, "getState"), "state"); } catch (Throwable t) { return 1; }
    }

    private String subOf() {
        try {
            Object st = XposedHelpers.callMethod(tile, "getState");
            Object sl = XposedHelpers.getObjectField(st, "secondaryLabel");
            if (sl != null && String.valueOf(sl).length() > 0) return String.valueOf(sl);
        } catch (Throwable ignore) { }
        int s = stateOf();
        return s == 2 ? "On" : s == 1 ? "Off" : "Unavailable";
    }

    private String liveTitle() {
        String t = label.isEmpty() ? Overlay.TileBtn.displayFallbackLabel(spec) : label;
        try {
            Object st = XposedHelpers.callMethod(tile, "getState");
            Object l = XposedHelpers.getObjectField(st, "label");
            if (l != null && String.valueOf(l).length() > 0) t = String.valueOf(l);
        } catch (Throwable ignore) { }
        if ("moon".equals(nm)) t = "Focus";
        if (spec.contains("innerfake_device")) t = "Smart devices";
        return fix(t);
    }

    /** Header row (icon, name, state, switch). Built from the live tile state so it can be rebuilt after a change. */
    private LinearLayout makeHead(Context c) {
        String title = liveTitle();
        final boolean active = stateOf() == 2;
        String hn = nm;
        try { String n2 = Icons.nameFor(spec + " " + title.toLowerCase(Locale.ROOT)); if (n2 != null && !"moon".equals(nm)) hn = n2; } catch (Throwable ignore) { }
        int color = hn.isEmpty() ? 0xFF0A84FF : Icons.colorFor(hn);
        LinearLayout head = new LinearLayout(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(4), dp(2), dp(4), dp(4));
        head.addView(iconDisc(hn, active ? color : 0xFFFFFFFF, dp(44)));
        LinearLayout tx = new LinearLayout(c);
        tx.setOrientation(LinearLayout.VERTICAL);
        tx.setPadding(dp(12), 0, 0, 0);
        tx.addView(text(title, 18, Color.WHITE, true));
        tx.addView(text(subOf(), 13, 0x99FFFFFF, false));
        head.addView(tx, new LinearLayout.LayoutParams(0, -2, 1f));
        head.addView(pill(active), new LinearLayout.LayoutParams(dp(52), dp(32)));
        head.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { Overlay.tileCall(host.cl, tile, "click"); h.postDelayed(new Runnable() { @Override public void run() { buildTile(); } }, 380L); }
        });
        return head;
    }

    private final Runnable headRefresh = new Runnable() {
        @Override public void run() {
            try {
                if (conn || tile == null || col.getChildCount() == 0 || getParent() == null) return;
                col.removeViewAt(0);
                col.addView(makeHead(getContext()), 0);
            } catch (Throwable t) { Hook.log("head refresh: " + t); }
        }
    };

    /** The stock tile updates a moment after we change the setting, so refresh the header twice. */
    private void headRefreshSoon() {
        h.removeCallbacks(headRefresh);
        h.postDelayed(headRefresh, 320L);
        h.postDelayed(headRefresh, 950L);
    }

    private void buildTile() {
        col.removeAllViews();
        final Context c = getContext();
        if (nm.equals("moon")) { dndMenu(c); return; }
        if (nm.equals("silent") || nm.equals("vibrate") || nm.equals("bell")) { ringerMenu(c); return; }
        if (nm.equals("flashlight")) { torchMenu(c); return; }
        col.addView(makeHead(c));

        try { extras(c); } catch (Throwable t) { Hook.log("holdmenu extras " + spec + ": " + t); }

        col.addView(row("settings", 0xFFFFFFFF, "Settings", "Open " + liveTitle(), new Runnable() {
            @Override public void run() { host.closePage(); Overlay.tileCall(host.cl, tile, "longClick"); }
        }));
        finish(280);
    }

    /** The light slider floats on its own, with no card behind it. */
    private void torchMenu(final Context c) {
        style = 2;
        boolean on = false;
        try { on = XposedHelpers.getIntField(XposedHelpers.callMethod(tile, "getState"), "state") == 2; } catch (Throwable ignore) { }
        card.setBackground(null);
        col.setPadding(0, 0, 0, 0);
        col.addView(new TorchPanel(c, on), new LinearLayout.LayoutParams(-1, -2));
        finish(240);
    }

    /** Small dropdown right above the tile: Sound / Vibrate / Mute. */
    private void ringerMenu(final Context c) {
        style = 1;
        final AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        final String[] names = {"Sound", "Vibrate", "Mute"}, icons = {"bell", "vibrate", "silent"};
        final int[] modes = {AudioManager.RINGER_MODE_NORMAL, AudioManager.RINGER_MODE_VIBRATE, AudioManager.RINGER_MODE_SILENT};
        final Icons.V[] checks = new Icons.V[3];
        col.setPadding(dp(12), dp(6), dp(12), dp(6));
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout r = new LinearLayout(c);
            r.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(15), dp(15));
            ip.rightMargin = dp(12);
            r.addView(new Icons.V(c, icons[i], Color.WHITE), ip);
            r.addView(text(names[i], 14, Color.WHITE, false), new LinearLayout.LayoutParams(0, -2, 1f));
            checks[i] = new Icons.V(c, "check", Color.WHITE);
            checks[i].setVisibility(am.getRingerMode() == modes[i] ? View.VISIBLE : View.INVISIBLE);
            r.addView(checks[i], new LinearLayout.LayoutParams(dp(13), dp(13)));
            r.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try { am.setRingerMode(modes[idx]); } catch (Throwable t) { Hook.log("ringer: " + t); Overlay.tileCall(host.cl, tile, "click"); }
                    for (int j = 0; j < 3; j++) checks[j].setVisibility(j == idx ? View.VISIBLE : View.INVISIBLE);
                    h.postDelayed(new Runnable() { @Override public void run() { host.closePage(); } }, 180L);
                }
            });
            col.addView(r, new LinearLayout.LayoutParams(-1, dp(36)));
        }
        finish(132);
    }

    /** Four floating pills in the middle of the screen, no card behind them. */
    private void dndMenu(final Context c) {
        style = 2;
        final android.app.NotificationManager nmg = (android.app.NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        final String[] names = {"Off", "Priority only", "Alarms only", "Total silence"}, icons = {"bell", "moon", "alarm", "silent"};
        final int[] fl = {android.app.NotificationManager.INTERRUPTION_FILTER_ALL, android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS, android.app.NotificationManager.INTERRUPTION_FILTER_NONE};
        final FrameLayout[] pl = new FrameLayout[4];
        final TextView[] tv = new TextView[4];
        final Icons.V[] ic = new Icons.V[4];
        card.setBackground(null);
        col.setPadding(0, 0, 0, 0);
        int sel = 0;
        for (int i = 0; i < 4; i++) if (nmg.getCurrentInterruptionFilter() == fl[i]) sel = i;
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            pl[i] = new FrameLayout(c);
            ic[i] = new Icons.V(c, icons[i], Color.WHITE);
            FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER_VERTICAL);
            ip.leftMargin = dp(18);
            pl[i].addView(ic[i], ip);
            tv[i] = text(names[i], 15, Color.WHITE, true);
            pl[i].addView(tv[i], new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
            pl[i].setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try { nmg.setInterruptionFilter(fl[idx]); } catch (Throwable t) { Hook.log("focus: " + t); Overlay.tileCall(host.cl, tile, "click"); }
                    paintDnd(pl, tv, ic, idx);
                    h.postDelayed(new Runnable() { @Override public void run() { host.closePage(); } }, 180L);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(50));
            if (i > 0) lp.topMargin = dp(15);
            col.addView(pl[i], lp);
        }
        paintDnd(pl, tv, ic, sel);
        finish(220);
    }

    private void paintDnd(FrameLayout[] pl, TextView[] tv, Icons.V[] ic, int sel) {
        for (int j = 0; j < 4; j++) {
            boolean on = j == sel;
            pl[j].setBackground(new Overlay.GlassBg(on ? 0xF5FFFFFF : 0x22FFFFFF, -1));
            tv[j].setTextColor(on ? 0xFF1C1C1E : Color.WHITE);
            ic[j].setColor(on ? 0xFF5E5CE6 : Color.WHITE);
        }
    }

    private View pill(boolean on) {
        FrameLayout f = new FrameLayout(getContext());
        f.setBackground(new Overlay.GlassBg(on ? 0xFF30D158 : 0x40FFFFFF, -1));
        View k = new View(getContext());
        k.setBackground(new Overlay.GlassBg(0xFFFFFFFF, -1));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER_VERTICAL);
        lp.leftMargin = dp(3);
        f.addView(k, lp);
        k.setTranslationX(on ? dp(20) : 0);
        return f;
    }

    private boolean keyHas(String... parts) {
        String k = key.toLowerCase(Locale.ROOT);
        for (String p : parts) if (k.contains(p)) return true;
        return false;
    }

    private void extras(final Context c) throws Throwable {
        if (keyHas("timeout", "screen_off", "screenoff", "screen off")) { timeoutMenu(c); return; }
        if (keyHas("timer", "stopwatch", "countdown") || (spec.startsWith("custom(") && keyHas("clock"))) { timerMenu(c); return; }
        if (nm.equals("wifi")) {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) c.getSystemService(Context.WIFI_SERVICE);
            String cur = wm.getConnectionInfo() == null ? "" : String.valueOf(wm.getConnectionInfo().getSSID()).replace("\"", "");
            if (!cur.isEmpty() && !cur.contains("unknown ssid")) col.addView(row("wifi", 0xFF0A84FF, cur, "Connected", null));
            List<android.net.wifi.ScanResult> sr = wm.getScanResults();
            if (sr != null && !sr.isEmpty()) {
                java.util.Collections.sort(sr, new java.util.Comparator<android.net.wifi.ScanResult>() {
                    @Override public int compare(android.net.wifi.ScanResult a, android.net.wifi.ScanResult b) { return b.level - a.level; }
                });
                col.addView(section("Nearby"));
                java.util.HashSet<String> seen = new java.util.HashSet<>();
                int n = 0;
                for (android.net.wifi.ScanResult r : sr) {
                    String s = r.SSID == null ? "" : r.SSID;
                    if (s.isEmpty() || s.equals(cur) || !seen.add(s)) continue;
                    col.addView(row("wifi", 0xFFFFFFFF, s, android.net.wifi.WifiManager.calculateSignalLevel(r.level, 5) * 25 + "% signal", new Runnable() {
                        @Override public void run() { host.closePage(); Overlay.tileCall(host.cl, tile, "longClick"); }
                    }));
                    if (++n >= 4) break;
                }
            }
        } else if (nm.equals("bluetooth")) {
            android.bluetooth.BluetoothAdapter ad = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (ad != null && ad.isEnabled()) {
                col.addView(section("Devices"));
                int n = 0;
                for (final android.bluetooth.BluetoothDevice dv : ad.getBondedDevices()) {
                    boolean on = false; int bat = -1;
                    try { on = (Boolean) dv.getClass().getMethod("isConnected").invoke(dv); } catch (Throwable ignore) { }
                    try { bat = (Integer) dv.getClass().getMethod("getBatteryLevel").invoke(dv); } catch (Throwable ignore) { }
                    String s = on ? "Connected" : "Not connected";
                    if (on && bat >= 0) s += " · " + bat + "% battery";
                    final boolean isOn = on;
                    String nmx = dv.getName() == null ? dv.getAddress() : dv.getName();
                    col.addView(row("bluetooth", on ? 0xFF0A84FF : 0xFFFFFFFF, nmx, s, new Runnable() {
                        @Override public void run() {
                            try { dv.getClass().getMethod(isOn ? "disconnect" : "connect").invoke(dv); }
                            catch (Throwable t) { Hook.log("bt connect: " + t); }
                            h.postDelayed(new Runnable() { @Override public void run() { buildTile(); } }, 900L);
                        }
                    }));
                    if (++n >= 5) break;
                }
            }
        } else if (nm.equals("silent") || nm.equals("vibrate") || nm.equals("bell")) {
            final AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            int m = am.getRingerMode();
            col.addView(pills(new String[]{"Ring", "Vibrate", "Silent"}, new String[]{"bell", "vibrate", "silent"}, m == AudioManager.RINGER_MODE_NORMAL ? 0 : m == AudioManager.RINGER_MODE_VIBRATE ? 1 : 2, new IntCb() {
                @Override public void on(int v) {
                    try { am.setRingerMode(v == 0 ? AudioManager.RINGER_MODE_NORMAL : v == 1 ? AudioManager.RINGER_MODE_VIBRATE : AudioManager.RINGER_MODE_SILENT); }
                    catch (Throwable t) { Hook.log("ringer: " + t); Overlay.tileCall(host.cl, tile, "click"); }
                }
            }));
            final int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_RING));
            col.addView(slider(am.getStreamVolume(AudioManager.STREAM_RING) / (float) max, new FloatCb() {
                @Override public void on(float v) { try { am.setStreamVolume(AudioManager.STREAM_RING, Math.round(v * max), 0); } catch (Throwable ignore) { } }
            }));
        } else if (nm.equals("flashlight") && android.os.Build.VERSION.SDK_INT >= 33) {
            final android.hardware.camera2.CameraManager cm = (android.hardware.camera2.CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
            for (final String id : cm.getCameraIdList()) {
                android.hardware.camera2.CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer mx = cc.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
                if (mx == null || mx <= 1) continue;
                final int max = mx;
                col.addView(section("Brightness"));
                col.addView(slider(0.6f, new FloatCb() {
                    @Override public void on(float v) { try { cm.turnOnTorchWithStrengthLevel(id, Math.max(1, Math.round(v * max))); } catch (Throwable ignore) { } }
                }));
                break;
            }
        } else if (nm.equals("battery-low")) {
            android.os.BatteryManager bm = (android.os.BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
            int pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
            col.addView(row("battery-charging", 0xFF30D158, "Battery " + pct + "%", ((android.os.PowerManager) c.getSystemService(Context.POWER_SERVICE)).isPowerSaveMode() ? "Low power mode is on" : "Normal", null));
        } else if (nm.equals("moon")) {
            final android.app.NotificationManager nmg = (android.app.NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            int f = nmg.getCurrentInterruptionFilter();
            col.addView(pills(new String[]{"Off", "Priority only", "Alarms only", "Total silence"}, new String[]{"bell", "moon", "alarm", "silent"},
                    f == android.app.NotificationManager.INTERRUPTION_FILTER_NONE ? 3 : f == android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS ? 2 : f == android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY ? 1 : 0, new IntCb() {
                @Override public void on(int v) {
                    int[] fl = {android.app.NotificationManager.INTERRUPTION_FILTER_ALL, android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                            android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS, android.app.NotificationManager.INTERRUPTION_FILTER_NONE};
                    try { nmg.setInterruptionFilter(fl[v]); }
                    catch (Throwable t) { Hook.log("focus: " + t); Overlay.tileCall(host.cl, tile, "click"); }
                }
            }));
        }
    }

    // ------------------------------------------------------------------ v4.8.0: screen timeout, timer, background menus
    private void timeoutMenu(final Context c) {
        final int[] ms = {15000, 30000, 60000, 120000, 300000, 600000, 1800000};
        String[] names = {"15 seconds", "30 seconds", "1 minute", "2 minutes", "5 minutes", "10 minutes", "30 minutes"};
        int cur = 30000;
        try { cur = android.provider.Settings.System.getInt(c.getContentResolver(), android.provider.Settings.System.SCREEN_OFF_TIMEOUT); }
        catch (Throwable ignore) { }
        int sel = 0, best = Integer.MAX_VALUE;
        for (int i = 0; i < ms.length; i++) {
            int dd = Math.abs(ms[i] - cur);
            if (dd < best) { best = dd; sel = i; }
        }
        col.addView(section("Turn off after"));
        col.addView(pills(names, null, sel, new IntCb() {
            @Override public void on(int v) {
                try { android.provider.Settings.System.putInt(c.getContentResolver(), android.provider.Settings.System.SCREEN_OFF_TIMEOUT, ms[v]); }
                catch (Throwable t) { Hook.log("screen timeout: " + t); }
            }
        }));
    }

    /** Ruler dial: drag sideways to set minutes, with a tick of haptics per minute. */
    private final class TimerDial extends View {
        float val = 15f;
        int lastTick = 15;
        float downX, downVal;
        final android.graphics.Paint tickP = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.Paint txtP = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.Path tri = new android.graphics.Path();
        Runnable onChange;
        TimerDial(Context c) {
            super(c);
            tickP.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            tickP.setStrokeWidth(dp(2));
            txtP.setTextAlign(android.graphics.Paint.Align.CENTER);
            txtP.setTextSize(dp(12) * 1f);
            txtP.setTypeface(Fonts.medium(c));
            setBackground(new Overlay.GlassBg(0x18FFFFFF, dp(22)));
        }
        int minutes() { return Math.max(1, Math.round(val)); }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            float w = getWidth(), hh = getHeight(), cx = w / 2f;
            float ppm = w / 24f;                       // 24 minutes visible
            int from = Math.max(0, (int) Math.floor(val - 13)), to = Math.min(180, (int) Math.ceil(val + 13));
            float base = hh - dp(24);
            for (int m = from; m <= to; m++) {
                float x = cx + (m - val) * ppm;
                float fade = 1f - Math.min(1f, Math.abs(x - cx) / (w / 2f));
                int a = Math.round(255 * (0.25f + 0.75f * fade));
                boolean big = m % 5 == 0;
                tickP.setColor((a << 24) | 0xFFFFFF);
                cv.drawLine(x, base, x, base - dp(big ? 30 : 17), tickP);
                if (big) {
                    txtP.setColor((a << 24) | 0xFFFFFF);
                    cv.drawText(String.valueOf(m), x, base - dp(38), txtP);
                }
            }
            tri.reset();
            tri.moveTo(cx - dp(6), hh - dp(10));
            tri.lineTo(cx + dp(6), hh - dp(10));
            tri.lineTo(cx, hh - dp(18));
            tri.close();
            tickP.setColor(0xFFFFFFFF);
            tickP.setStyle(android.graphics.Paint.Style.FILL);
            cv.drawPath(tri, tickP);
            tickP.setStyle(android.graphics.Paint.Style.STROKE);
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: downX = e.getX(); downVal = val; return true;
                case MotionEvent.ACTION_MOVE: {
                    float ppm = getWidth() / 24f;
                    val = Math.max(1f, Math.min(180f, downVal - (e.getX() - downX) / ppm));
                    int mi = Math.round(val);
                    if (mi != lastTick) { lastTick = mi; HoldMenu.buzz(HoldMenu.this, android.os.VibrationEffect.EFFECT_TICK); }
                    invalidate();
                    if (onChange != null) onChange.run();
                    return true;
                }
                default: return true;
            }
        }
    }

    private void timerMenu(final Context c) {
        col.addView(section("Timer"));
        final TimerDial dial = new TimerDial(c);
        LinearLayout.LayoutParams dp0 = new LinearLayout.LayoutParams(-1, dp(112));
        dp0.topMargin = dp(8);
        col.addView(dial, dp0);
        LinearLayout bottom = new LinearLayout(c);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(dp(2), dp(14), dp(2), dp(4));
        TextView start = text("Start Timer", 16, 0xFF1C1C1E, true);
        start.setGravity(Gravity.CENTER);
        start.setBackground(new Overlay.GlassBg(0xFFFF9F0A, dp(22)));
        start.setPadding(dp(20), 0, dp(20), 0);
        bottom.addView(start, new LinearLayout.LayoutParams(-2, dp(44)));
        View sp = new View(c);
        bottom.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
        final TextView time = text("15:00", 30, Color.WHITE, true);
        bottom.addView(time, new LinearLayout.LayoutParams(-2, -2));
        col.addView(bottom);
        dial.onChange = new Runnable() { @Override public void run() { time.setText(String.format(Locale.US, "%d:00", dial.minutes())); } };
        start.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    android.content.Intent it = new android.content.Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
                            .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, dial.minutes() * 60)
                            .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    c.startActivity(it);
                    host.closePage();
                } catch (Throwable t) { Hook.log("start timer: " + t); Overlay.tileCall(host.cl, tile, "click"); }
            }
        });
    }

    private void buildBackground() {
        col.removeAllViews();
        col.setPadding(dp(10), dp(8), dp(10), dp(8));
        col.addView(menuRow("square-pen", "Edit Controls", new Runnable() {
            @Override public void run() { host.closePage(); host.editing = true; host.build(host.getWidth()); }
        }));
        col.addView(menuRow("layout-grid", "Tidy Up", new Runnable() {
            @Override public void run() { host.closePage(); host.tidy(false); }
        }));
        col.addView(menuRow("refresh-cw", "Tidy Each Page", new Runnable() {
            @Override public void run() { host.closePage(); host.tidy(true); }
        }));
        col.addView(menuRow("plus", "Add a Control", new Runnable() { @Override public void run() { host.showAddSheet(); } }));
        col.addView(menuRow("settings", "Settings", new Runnable() { @Override public void run() { host.showSettingsSheet(); } }));
        finish(style == 3 ? 190 : 250);
    }

    // ------------------------------------------------------------------ connectivity block menu
    /** The block opens into the reference grid: airplane pill, four big squares, then pills. */
    private void buildConn() {
        style = 2;
        col.removeAllViews();
        col.setPadding(0, 0, 0, 0);
        card.setBackground(null);
        final Context c = getContext();
        List<Object> all = host.readTiles();
        java.util.Set<Object> used = new java.util.HashSet<>();
        String[][] want = {{"airplane", "flight"}, {"wifi", "wlan", "internet"}, {"quickshare", "quick_share", "share"},
                {"cell", "mobile", "data"}, {"bt", "bluetooth"}, {"hotspot", "tether"}, {"vpn"}, {"location", "nfc"}};
        int W = Math.min(host.getWidth() - dp(32), dp(292)), gap = dp(10), pill = dp(58), sq = (W - gap) / 2;
        LinearLayout row = null;
        for (int i = 0; i < want.length; i++) {
            Object o = Overlay.CC.findTile(all, used, want[i]);
            if (o == null) continue;
            boolean square = i >= 1 && i <= 4;
            ConnCard cc = new ConnCard(c, host.cl, o, !square, square ? sq : W, square ? sq : pill);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(square ? sq : W, square ? sq : pill);
            if (!square) { lp.topMargin = col.getChildCount() > 0 ? gap : 0; col.addView(cc, lp); row = null; }
            else {
                if (row == null || row.getChildCount() == 2) {
                    row = new LinearLayout(c);
                    LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(W, sq);
                    rp.topMargin = gap;
                    col.addView(row, rp);
                } else lp.leftMargin = gap;
                row.addView(cc, lp);
            }
            host.connCards.add(cc);
            cards.add(cc);
            try { Object st = XposedHelpers.callMethod(o, "getState"); if (st != null) cc.apply(st); } catch (Throwable ignore) { }
        }
        finish(W);
    }

    // ------------------------------------------------------------------ placement and animation
    private void finish(int widthDp) {
        int w = conn ? widthDp : Math.min(host.getWidth() - dp(32), dp(widthDp));
        ScrollView sv = new ScrollView(getContext());
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        if (col.getParent() != null) ((ViewGroup) col.getParent()).removeView(col);
        sv.addView(col, new FrameLayout.LayoutParams(-1, -2));
        card.removeAllViews();
        card.addView(sv, new FrameLayout.LayoutParams(-1, -2));
        int maxH = Math.round(host.getHeight() * 0.78f);
        card.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST));
        int ch = Math.min(card.getMeasuredHeight(), maxH);
        int hostH = host.getHeight();
        cardLeft = Math.max(dp(16), Math.min(host.getWidth() - w - dp(16), Math.round(ox - w / 2f)));
        int below = Math.round(oy) + dp(40);
        cardTop = below + ch + dp(24) <= hostH ? below : Math.max(dp(70), Math.round(oy) - dp(40) - ch);
        if (conn) cardTop = Math.max(dp(90), Math.min(cardTop, hostH - ch - dp(40)));
        if (getChildCount() > 0) { // refresh after a toggle: just resize in place
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
            lp.width = w; lp.height = ch; card.setLayoutParams(lp);
            return;
        }
        if (style == 1 && anchor != null) {
            int[] a = new int[2], o = new int[2];
            anchor.getLocationInWindow(a); host.getLocationInWindow(o);
            cardLeft = Math.max(dp(8), Math.min(host.getWidth() - w - dp(8), a[0] - o[0] + anchor.getWidth() - w));
            cardTop = Math.max(dp(8), a[1] - o[1] - ch - dp(7));
        } else if (style == 3 && anchor != null) {
            int[] a = new int[2], o = new int[2];
            anchor.getLocationInWindow(a); host.getLocationInWindow(o);
            cardLeft = Math.max(dp(8), a[0] - o[0]);
            cardTop = a[1] - o[1] + anchor.getHeight() + dp(6);
        } else if (style == 2) {
            cardLeft = (host.getWidth() - w) / 2;
            cardTop = Math.max(dp(60), Math.round(hostH * 0.4f) - ch / 2);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, ch);
        lp.leftMargin = cardLeft; lp.topMargin = cardTop;
        addView(card, lp);
        card.setAlpha(0f);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        return super.dispatchTouchEvent(e);
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        h.removeCallbacksAndMessages(null);
        spring.cancel();
        if (grow != null) grow.restore();
        host.connCards.removeAll(cards);
    }

    /** Window rect of the pressed tile; when set the card grows out of exactly that shape. */
    float[] from;
    private Motion.Morph morph;

    float originX() { return ox; }
    float originY() { return oy; }

    void animateIn() {
        if (style == 3 || kind(tile) != 0) performHaptic(this);
        if (anchor != null && Motion.fly && from != null) {
            boolean small = style == 1 || style == 3;
            setBackgroundColor(0x66000000);
            View caption = anchor instanceof Overlay.TileBtn ? ((Overlay.TileBtn) anchor).labelView : null;
            grow = new Grow(host, this, card, card.getChildAt(0), anchor, caption, d * (small ? 16 : 34),
                    style == 2 ? 0 : 0xD01C1C1E, 8f, small);
            grow.open();
            return;
        }
        card.setCameraDistance(10000f * d);
        if (from == null || !Motion.fly) { card.setPivotX(ox - cardLeft); card.setPivotY(oy - cardTop); }
        final float side = (ox - (cardLeft + card.getLayoutParams().width / 2f)) > 0 ? -1f : 1f;
        final float tk = Tilt.k();
        // v4.1.0: the card flies out of the pressed tile (pivot = the tile) instead of just popping
        final float s0 = Motion.fly ? 0.12f : 0.76f;
        card.setScaleX(s0); card.setScaleY(s0); card.setAlpha(0f);
        card.setRotationX(-9f * tk);
        card.setRotationY(7f * side * tk);
        card.setLayerType(LAYER_TYPE_HARDWARE, null);
        // v4.8.0: rows rise into place one after another while the card flies out of the tile
        final int nRows = conn ? 0 : col.getChildCount();
        final float rise = dp(12);
        for (int i = 0; i < nRows; i++) { View ch = col.getChildAt(i); ch.setAlpha(0f); ch.setTranslationY(rise); }
        final Runnable go = () -> spring.start(0f, 0f, 1f, Motion.stiff() * springScale, Motion.ratio(), new SpringDriver.Update() {
            @Override public void on(float v) {
                float s = s0 + (1f - s0) * v;
                if (morph != null) morph.apply(v); else { card.setScaleX(s); card.setScaleY(s); }
                card.setAlpha(Math.max(0f, Math.min(1f, v * 3f)));
                card.setRotationX((1f - v) * -9f * tk);
                card.setRotationY((1f - v) * 7f * side * tk);
                for (int i = 0; i < nRows; i++) {
                    float t = Math.max(0f, Math.min(1f, (v - 0.10f - i * 0.05f) / 0.5f));
                    View ch = col.getChildAt(i);
                    if (ch != null) { ch.setAlpha(t); ch.setTranslationY((1f - t) * rise); }
                }
            }
        }, new Runnable() { @Override public void run() {
            card.setLayerType(LAYER_TYPE_NONE, null);
            for (int i = 0; i < col.getChildCount(); i++) { View ch = col.getChildAt(i); ch.setAlpha(1f); ch.setTranslationY(0f); }
            Glint.play(card);
        } });
        if (from != null && Motion.fly) Motion.whenLaidOut(card, () -> { morph = Motion.Morph.of(card, from); morph.apply(0f); go.run(); });
        else go.run();
        fadeScrim(0, 255, 150L);
    }

    void animateOut(final Runnable end) {
        if (grow != null) { setClickable(false); grow.close(end); return; }
        final float s0 = Motion.fly ? 0.12f : 0.5f;
        card.setLayerType(LAYER_TYPE_HARDWARE, null);
        spring.start(1f, 0f, 0f, Motion.CLOSE_K, Motion.CLOSE_R, new SpringDriver.Update() {
            @Override public void on(float v) {
                float s = s0 + (1f - s0) * Math.max(0f, v);
                if (morph != null) morph.apply(Math.max(0f, v)); else { card.setScaleX(s); card.setScaleY(s); }
                card.setAlpha(Math.max(0f, Math.min(1f, v * 1.8f)));
                card.setRotationX((1f - v) * -12f * Tilt.k());
            }
        }, end);
        fadeScrim(255, 0, 190L);
    }

    private void fadeScrim(int from, int to, long ms) {
        final Drawable bg = getBackground();
        if (bg == null) return;
        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofInt(from, to);
        a.setDuration(ms);
        a.addUpdateListener(x -> bg.setAlpha((Integer) x.getAnimatedValue()));
        a.start();
    }
}

