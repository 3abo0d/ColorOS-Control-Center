package cgx.coloros;

import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.SharedPreferences;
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
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Toast;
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
import java.util.Collections;
import java.util.Comparator;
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
    static final String PREFS = "cgx_cc_layout";
    static final String PREF_TILE_ORDER = "tile_order_v2";
    static final String PREF_TILE_VISIBLE = "tile_visible_v1";
    // Geometry adapted from the Samsung reference APK's CCView: U=68.43, GAP=14.99.
    static final int REF_TILE_UNIT_DP = 68;
    static final int REF_TILE_GAP_DP = 15;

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
            root.addView(cc, new ViewGroup.LayoutParams(-1, -1));
            Hook.log("overlay attached over " + natives.size() + " native child(ren)");
        } catch (Throwable t) { Hook.log("overlay attach failed: " + t); }
    }

    /**
     * AlertDialog.Builder that works from SystemUI: the plain SystemUI context has no activity
     * window token, so show() threw BadTokenException (the Edit-button crash). We theme the
     * context and attach the dialog as an overlay-type window instead.
     */
    static final class Dlg extends AlertDialog.Builder {
        static final List<AlertDialog> OPEN = new ArrayList<>();
        Dlg(Context c) {
            super(new android.view.ContextThemeWrapper(c, android.R.style.Theme_DeviceDefault_Dialog_Alert));
        }
        @Override public AlertDialog show() {
            AlertDialog d = create();
            present(d);
            return d;
        }
        static void present(AlertDialog d) {
            final int[] types = {2038 /* TYPE_APPLICATION_OVERLAY */, 2008 /* TYPE_STATUS_BAR_SUB_PANEL */, 2009 /* TYPE_KEYGUARD_DIALOG */};
            for (int type : types) {
                try {
                    if (d.getWindow() != null) d.getWindow().setType(type);
                    d.show();
                    OPEN.add(d);
                    return;
                } catch (Throwable t) { Hook.log("dialog type " + type + " failed: " + t); }
            }
        }
        static void dismissAll() {
            for (AlertDialog d : new ArrayList<>(OPEN)) { try { d.dismiss(); } catch (Throwable ignore) { } }
            OPEN.clear();
        }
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
        final Map<View, Integer> originalVisibility = new IdentityHashMap<>();
        View motionSource;
        long motionSourceArea = 0;
        boolean motionSourceLogged = false, nativeWasOpaque = false;
        final Handler main = new Handler(Looper.getMainLooper());
        final Map<Object, TileBtn> btns = new IdentityHashMap<>();
        final List<Object> listened = new ArrayList<>();
        Slider bright, vol;
        Media media;
        Object cbProxy;
        int builtW = -1;
        boolean listening = false, loggedTiles = false, ready = false;

        final Runnable refreshRun = new Runnable() { @Override public void run() { refreshAll(); } };
        final ViewTreeObserver.OnPreDrawListener keepHidden = new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if (ready) for (View v : natives) if (v.getVisibility() != View.INVISIBLE) v.setVisibility(View.INVISIBLE);
                if (ready) syncNativeMotion();
                return true;
            }
        };

        CC(Context c, ClassLoader cl, Object interactor, List<View> natives) {
            super(c);
            this.cl = cl; this.interactor = interactor; this.natives = natives;
            setClipChildren(false);
            setClipToPadding(false);
            setBackgroundColor(Color.TRANSPARENT);
            for (View v : natives) originalVisibility.put(v, v.getVisibility());
        }

        void hideNativeVisibility() {
            ready = true;
            for (View v : natives) v.setVisibility(View.INVISIBLE);
        }

        void restoreNativeVisibility() {
            for (View v : natives) {
                Integer old = originalVisibility.get(v);
                if (old != null) v.setVisibility(old);
            }
        }

        // The separated panel's native content may receive its own gesture translation.
        // Mirror the largest native child so our replacement follows the same half-swipe.
        void syncNativeMotion() {
            View candidate = motionSource;
            long bestArea = motionSourceArea;
            if (candidate != null && candidate.getParent() != getParent()) {
                candidate = null;
                bestArea = 0;
            }
            for (View v : natives) {
                long area = (long) Math.max(0, v.getWidth()) * Math.max(0, v.getHeight());
                if (area > bestArea) { bestArea = area; candidate = v; }
            }
            if (candidate != motionSource || (candidate != null && candidate.getParent() != getParent())) {
                motionSource = candidate;
                motionSourceArea = bestArea;
                if (candidate != null && !motionSourceLogged) {
                    motionSourceLogged = true;
                    Hook.log("overlay motion source=" + candidate.getClass().getName()
                            + " size=" + candidate.getWidth() + "x" + candidate.getHeight());
                }
            }
            if (candidate == null) return;
            setTranslationX(candidate.getTranslationX());
            setTranslationY(candidate.getTranslationY());
            setScaleX(candidate.getScaleX());
            setScaleY(candidate.getScaleY());
            setRotation(candidate.getRotation());
            // NEVER mirror the native view's visibility: build() forces the natives INVISIBLE, and
            // copying that onto this overlay hid every tile. Alpha is mirrored only once the native
            // panel has been seen opaque, so a natively-transparent resting state can't blank us.
            float nativeAlpha = Math.max(0f, Math.min(1f, candidate.getAlpha()));
            if (nativeAlpha > 0.95f) nativeWasOpaque = true;
            setAlpha(nativeWasOpaque ? nativeAlpha : 1f);
            if (getVisibility() != View.VISIBLE) setVisibility(View.VISIBLE);
        }

        SharedPreferences layoutPrefs() {
            return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        }

        List<String> currentTileOrder(List<Object> tiles) {
            List<String> order = new ArrayList<>();
            String saved = layoutPrefs().getString(PREF_TILE_ORDER, "");
            if (!saved.isEmpty()) {
                for (String spec : saved.split("\\|")) if (!spec.isEmpty()) order.add(spec);
            }
            for (Object tile : tiles) {
                String spec = specOf(tile);
                if (!spec.isEmpty() && !order.contains(spec)) order.add(spec);
            }
            return order;
        }

        List<Object> visibleTiles(List<Object> tiles) {
            if (!layoutPrefs().contains(PREF_TILE_VISIBLE)) return tiles;
            String saved = layoutPrefs().getString(PREF_TILE_VISIBLE, "");
            java.util.HashSet<String> visible = new java.util.HashSet<>();
            for (String spec : saved.split("\\|")) if (!spec.isEmpty()) visible.add(spec);
            List<Object> out = new ArrayList<>();
            for (Object tile : tiles) if (visible.contains(specOf(tile))) out.add(tile);
            return out;
        }

        List<Object> applySavedOrder(List<Object> tiles) {
            String saved = layoutPrefs().getString(PREF_TILE_ORDER, "");
            if (saved.isEmpty()) return tiles;
            final Map<String, Integer> rank = new java.util.HashMap<>();
            String[] specs = saved.split("\\|");
            for (int i = 0; i < specs.length; i++) rank.put(specs[i], i);
            Collections.sort(tiles, new Comparator<Object>() {
                @Override public int compare(Object a, Object b) {
                    int ra = rank.containsKey(specOf(a)) ? rank.get(specOf(a)) : Integer.MAX_VALUE;
                    int rb = rank.containsKey(specOf(b)) ? rank.get(specOf(b)) : Integer.MAX_VALUE;
                    return Integer.compare(ra, rb);
                }
            });
            return tiles;
        }

        String displayName(Object tile) {
            try {
                Object state = XposedHelpers.callMethod(tile, "getState");
                Object label = state == null ? null : XposedHelpers.getObjectField(state, "label");
                if (label != null && !String.valueOf(label).trim().isEmpty()) return String.valueOf(label);
            } catch (Throwable ignore) { }
            return specOf(tile);
        }

        void saveOrder(List<String> order) {
            StringBuilder value = new StringBuilder();
            for (String spec : order) {
                if (spec == null || spec.isEmpty()) continue;
                if (value.length() > 0) value.append('|');
                value.append(spec.replace("|", ""));
            }
            layoutPrefs().edit().putString(PREF_TILE_ORDER, value.toString()).remove("tile_pos_v1").apply();
            if (getWidth() > 0) build(getWidth());
        }

        void showSizingDialog() {
            final Context c = getContext();
            final int savedSize = layoutPrefs().getInt("tile_unit_dp", REF_TILE_UNIT_DP);
            final int savedGap = layoutPrefs().getInt("tile_gap_dp", REF_TILE_GAP_DP);
            LinearLayout panel = new LinearLayout(c);
            panel.setOrientation(LinearLayout.VERTICAL);
            int pad = dp(c, 18);
            panel.setPadding(pad, dp(c, 10), pad, dp(c, 4));

            TextView sizeLabel = new TextView(c);
            sizeLabel.setTextColor(Color.WHITE);
            sizeLabel.setTextSize(14);
            sizeLabel.setText("Tile size: " + savedSize + " dp");
            panel.addView(sizeLabel, new LinearLayout.LayoutParams(-1, dp(c, 28)));
            SeekBar sizeBar = new SeekBar(c);
            sizeBar.setMax(24); // 56..80 dp
            sizeBar.setProgress(Math.max(0, Math.min(24, savedSize - 56)));
            panel.addView(sizeBar, new LinearLayout.LayoutParams(-1, dp(c, 42)));
            sizeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seek, int progress, boolean fromUser) {
                    sizeLabel.setText("Tile size: " + (56 + progress) + " dp");
                }
                @Override public void onStartTrackingTouch(SeekBar seek) { }
                @Override public void onStopTrackingTouch(SeekBar seek) { }
            });

            TextView gapLabel = new TextView(c);
            gapLabel.setTextColor(Color.WHITE);
            gapLabel.setTextSize(14);
            gapLabel.setText("Tile spacing: " + savedGap + " dp");
            panel.addView(gapLabel, new LinearLayout.LayoutParams(-1, dp(c, 28)));
            SeekBar gapBar = new SeekBar(c);
            gapBar.setMax(16); // 8..24 dp
            gapBar.setProgress(Math.max(0, Math.min(16, savedGap - 8)));
            panel.addView(gapBar, new LinearLayout.LayoutParams(-1, dp(c, 42)));
            gapBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seek, int progress, boolean fromUser) {
                    gapLabel.setText("Tile spacing: " + (8 + progress) + " dp");
                }
                @Override public void onStartTrackingTouch(SeekBar seek) { }
                @Override public void onStopTrackingTouch(SeekBar seek) { }
            });

            new Dlg(c).setTitle("Apple-style grid sizing")
                    .setView(panel)
                    .setPositiveButton("Apply", (dialog, which) -> {
                        layoutPrefs().edit()
                                .putInt("tile_unit_dp", 56 + sizeBar.getProgress())
                                .putInt("tile_gap_dp", 8 + gapBar.getProgress())
                                .apply();
                        if (getWidth() > 0) build(getWidth());
                    })
                    .setNeutralButton("Samsung reference", (dialog, which) -> {
                        layoutPrefs().edit()
                                .putInt("tile_unit_dp", REF_TILE_UNIT_DP)
                                .putInt("tile_gap_dp", REF_TILE_GAP_DP)
                                .apply();
                        if (getWidth() > 0) build(getWidth());
                    })
                    .setNegativeButton("Cancel", null).show();
        }

        void showMotionPicker() {
            try {
                final String[] names = {"Off", "Subtle", "Bouncy (iOS-like)"};
                new Dlg(getContext()).setTitle("Motion & feel")
                        .setSingleChoiceItems(names, layoutPrefs().getInt("anim_level", 2), (dialog, which) -> {
                            layoutPrefs().edit().putInt("anim_level", which).apply();
                            dialog.dismiss();
                        }).setNegativeButton("Cancel", null).show();
            } catch (Throwable t) { Hook.log("motion picker: " + t); }
        }

        void showAccentPicker() {
            final String[] names = {"Automatic (per tile)", "iOS Blue", "Purple", "Green", "Orange", "Red", "Cyan"};
            final int[] colors = {0, 0xFF0A84FF, 0xFFBF5AF2, 0xFF30D158, 0xFFFF9F0A, 0xFFFF453A, 0xFF64D2FF};
            try {
                new Dlg(getContext()).setTitle("Active tile color")
                        .setItems(names, (dialog, which) -> {
                            layoutPrefs().edit().putInt("accent_override", colors[which]).apply();
                            refreshAll();
                        }).setNegativeButton("Cancel", null).show();
            } catch (Throwable t) { Hook.log("accent picker: " + t); }
        }

        void showTileEditor() {
            try {
                final List<Object> tiles = readTiles();
                if (tiles.isEmpty()) { Hook.log("tile editor: ColorOS tile list is not ready"); return; }
                final List<String> order = currentTileOrder(tiles);
                final String savedVisible = layoutPrefs().getString(PREF_TILE_VISIBLE, "");
                final java.util.HashSet<String> visibleSet = new java.util.HashSet<>();
                if (!layoutPrefs().contains(PREF_TILE_VISIBLE)) visibleSet.addAll(order);
                else for (String spec : savedVisible.split("\\|")) if (!spec.isEmpty()) visibleSet.add(spec);
                final String[] labels = new String[order.size()];
                final boolean[] checked = new boolean[order.size()];
                final Map<String, Object> bySpec = new java.util.HashMap<>();
                for (Object tile : tiles) bySpec.put(specOf(tile), tile);
                for (int i = 0; i < order.size(); i++) {
                    Object tile = bySpec.get(order.get(i));
                    labels[i] = tile == null ? order.get(i) : displayName(tile);
                    checked[i] = visibleSet.contains(order.get(i));
                }
                new Dlg(getContext())
                        .setTitle("Choose visible tiles")
                        .setMultiChoiceItems(labels, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                        .setPositiveButton("Save", (dialog, which) -> {
                            StringBuilder value = new StringBuilder();
                            for (int i = 0; i < order.size(); i++) if (checked[i]) {
                                if (value.length() > 0) value.append('|');
                                value.append(order.get(i));
                            }
                            layoutPrefs().edit().putString(PREF_TILE_VISIBLE, value.toString()).apply();
                            build(getWidth());
                        })
                        .setNeutralButton("Reorder", (dialog, which) -> showTileReorderDialog())
                        .setNegativeButton("Cancel", null)
                        .show();
            } catch (Throwable t) { Hook.log("tile editor: " + t); }
        }

        void showTileReorderDialog() {
            try {
                final List<String> order = currentTileOrder(readTiles());
                final List<Object> tiles = readTiles();
                if (order.isEmpty()) return;
                final Map<String, Object> bySpec = new java.util.HashMap<>();
                for (Object tile : tiles) bySpec.put(specOf(tile), tile);
                final String[] labels = new String[order.size()];
                for (int i = 0; i < order.size(); i++) {
                    Object tile = bySpec.get(order.get(i));
                    labels[i] = (i + 1) + ". " + (tile == null ? order.get(i) : displayName(tile));
                }
                new Dlg(getContext()).setTitle("Reorder tiles")
                        .setItems(labels, (dialog, which) -> showTileMoveOptions(order, which))
                        .setNeutralButton("Reset order", (dialog, which) -> {
                            layoutPrefs().edit().remove(PREF_TILE_ORDER).apply();
                            build(getWidth());
                        })
                        .setNegativeButton("Close", null).show();
            } catch (Throwable t) { Hook.log("tile reorder: " + t); }
        }

        void showTileMoveOptions(final List<String> order, final int selected) {
            try {
            final String[] actions = {"Move up", "Move down", "Move to top", "Move to bottom"};
            new Dlg(getContext())
                    .setTitle(order.get(selected))
                    .setItems(actions, (dialog, action) -> {
                        int target = selected;
                        if (action == 0) target = Math.max(0, selected - 1);
                        else if (action == 1) target = Math.min(order.size() - 1, selected + 1);
                        else if (action == 2) target = 0;
                        else if (action == 3) target = order.size() - 1;
                        if (target != selected) {
                            String value = order.remove(selected);
                            order.add(target, value);
                            saveOrder(order);
                            showTileEditor();
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            } catch (Throwable t) { Hook.log("tile move dialog: " + t); }
        }

        // ---------------------------------------------------------------- edit mode + pages
        boolean editing;
        View page;
        Runnable pageClosed;
        final List<TileBtn> extra = new ArrayList<>();
        List<Object> connTiles = new ArrayList<>();
        List<Object> lowerSnapshot = new ArrayList<>();
        final List<android.animation.Animator> wobbles = new ArrayList<>();
        int gM, gBaseY, gStep, gRowH, gCell, gGap;
        final List<int[]> lowerPos = new ArrayList<>();
        List<int[]> lowerCells = new ArrayList<>();
        List<Object> lastTiles = new ArrayList<>();
        final Runnable rebuildRun = new Runnable() { @Override public void run() { if (getWidth() > 0) build(getWidth()); } };

        int animLevel() { return layoutPrefs().getInt("anim_level", 2); }

        void cancelWobbles() {
            for (android.animation.Animator a : wobbles) { try { a.cancel(); } catch (Throwable ignore) { } }
            wobbles.clear();
        }

        void wobble(View v) {
            if (animLevel() == 0) return;
            try {
                android.animation.ObjectAnimator a = android.animation.ObjectAnimator.ofFloat(v, "rotation", -1.8f, 1.8f);
                a.setDuration(105L + (long) (Math.random() * 60));
                a.setRepeatMode(android.animation.ValueAnimator.REVERSE);
                a.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                a.start();
                wobbles.add(a);
            } catch (Throwable ignore) { }
        }

        void dropPage() {
            page = null;
            Runnable r = pageClosed;
            pageClosed = null;
            if (r != null) { try { r.run(); } catch (Throwable ignore) { } }
        }

        void closePage() {
            final View p = page;
            if (p == null) return;
            blurBehind(null, false);
            dropPage();
            if (animLevel() > 0) {
                p.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(170L)
                        .withEndAction(new Runnable() { @Override public void run() { removeView(p); } }).start();
            } else removeView(p);
        }

        void blurBehind(View except, boolean on) {
            try {
                if (android.os.Build.VERSION.SDK_INT < 31) return;
                android.graphics.RenderEffect fx = on ? android.graphics.RenderEffect.createBlurEffect(34f, 34f, android.graphics.Shader.TileMode.CLAMP) : null;
                for (int i = 0; i < getChildCount(); i++) { View ch = getChildAt(i); if (ch != except) ch.setRenderEffect(fx); }
            } catch (Throwable ignore) { }
        }

        void showPage(View v) {
            closePage();
            page = v;
            addView(v, new FrameLayout.LayoutParams(-1, -1));
            blurBehind(v, true);
            if (animLevel() > 0) {
                v.setAlpha(0f); v.setScaleX(0.92f); v.setScaleY(0.92f);
                android.animation.ObjectAnimator fade = android.animation.ObjectAnimator.ofFloat(v, "alpha", 0f, 1f);
                fade.setDuration(200L);
                fade.start();
                v.animate().scaleX(1f).scaleY(1f).setDuration(animLevel() == 2 ? 600L : 320L)
                        .setInterpolator(new Spring(0.55f, 12f)).start();
            }
        }

        void showConnectivityPage() {
            try {
                if (page != null || connTiles.isEmpty() || editing) return;
                final Context c = getContext();
                final float d = c.getResources().getDisplayMetrics().density;
                FrameLayout pg = new FrameLayout(c);
                pg.setBackgroundColor(0xB30B0B10);
                pg.setClickable(true);
                pg.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { closePage(); } });
                int n = Math.min(6, connTiles.size());
                int dia = Math.round(86 * d), gap = Math.round(22 * d), labelH = Math.round(24 * d);
                int cols = 3, rows = (n + cols - 1) / cols;
                int bw = cols * dia + (cols - 1) * gap, bh = rows * (dia + labelH) + (rows - 1) * gap;
                int padC = Math.round(26 * d);
                FrameLayout box = new FrameLayout(c);
                box.addView(new GlassView(c, 0x26FFFFFF, Math.round(38 * d)), new FrameLayout.LayoutParams(bw + 2 * padC, bh + 2 * padC));
                for (int i = 0; i < n; i++) {
                    int x = padC + (i % cols) * (dia + gap), y = padC + (i / cols) * (dia + labelH + gap);
                    TileBtn b = new TileBtn(c, cl, connTiles.get(i), dia);
                    box.addView(b, lp(x, y, dia, dia));
                    TextView tv = new TextView(c);
                    tv.setTextColor(0xE6FFFFFF); tv.setTextSize(12); tv.setTypeface(Fonts.medium(c));
                    tv.setGravity(Gravity.CENTER_HORIZONTAL); tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
                    b.labelView = tv;
                    box.addView(tv, lp(x - Math.round(6 * d), y + dia + Math.round(4 * d), dia + Math.round(12 * d), labelH));
                    extra.add(b);
                }
                TextView title = new TextView(c);
                title.setText("Connectivity"); title.setTextColor(Color.WHITE); title.setTextSize(20); title.setTypeface(Fonts.semi(c));
                FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                tp.topMargin = Math.round(150 * d);
                pg.addView(title, tp);
                pg.addView(box, new FrameLayout.LayoutParams(bw + 2 * padC, bh + 2 * padC, Gravity.CENTER));
                showPage(pg);
                refreshAll();
            } catch (Throwable t) { Hook.log("connectivity page: " + t); }
        }

        java.util.LinkedHashSet<String> visibleSpecs(List<Object> tiles) {
            java.util.LinkedHashSet<String> v = new java.util.LinkedHashSet<>();
            if (!layoutPrefs().contains(PREF_TILE_VISIBLE)) { for (Object t : tiles) v.add(specOf(t)); }
            else for (String sp : layoutPrefs().getString(PREF_TILE_VISIBLE, "").split("\\|")) if (!sp.isEmpty()) v.add(sp);
            return v;
        }

        void saveVisible(java.util.Set<String> v) {
            StringBuilder sb = new StringBuilder();
            for (String sp : v) {
                if (sp == null || sp.isEmpty()) continue;
                if (sb.length() > 0) sb.append('|');
                sb.append(sp.replace("|", ""));
            }
            layoutPrefs().edit().putString(PREF_TILE_VISIBLE, sb.toString()).apply();
            if (getWidth() > 0) build(getWidth());
        }

        void reorderLower(int from, int to) {
            List<String> lower = new ArrayList<>();
            for (Object t : lowerSnapshot) lower.add(specOf(t));
            String moved = lower.remove(from);
            lower.add(to, moved);
            List<String> out = new ArrayList<>();
            for (String sp : currentTileOrder(readTiles())) if (!lower.contains(sp)) out.add(sp);
            out.addAll(lower);
            saveOrder(out);
        }

        static boolean cellsFree(boolean[][] occ, int c0, int r0, int w, int h) {
            if (r0 < 0 || r0 + h > occ.length || c0 < 0 || c0 + w > 4) return false;
            for (int r = r0; r < r0 + h; r++) for (int cI = c0; cI < c0 + w; cI++) if (occ[r][cI]) return false;
            return true;
        }

        static void markCells(boolean[][] occ, int c0, int r0, int w, int h) {
            for (int r = r0; r < r0 + h && r < occ.length; r++) for (int cI = c0; cI < c0 + w && cI < 4; cI++) occ[r][cI] = true;
        }

        java.util.Map<String, int[]> posMap() {
            java.util.LinkedHashMap<String, int[]> m = new java.util.LinkedHashMap<>();
            for (String e : layoutPrefs().getString("tile_pos_v1", "").split("\\|")) {
                int bI = e.lastIndexOf(':');
                if (bI <= 0) continue;
                int aI = e.lastIndexOf(':', bI - 1);
                if (aI <= 0) continue;
                try { m.put(e.substring(0, aI), new int[]{Integer.parseInt(e.substring(aI + 1, bI)), Integer.parseInt(e.substring(bI + 1))}); }
                catch (Throwable ignore) { }
            }
            return m;
        }

        void savePos(java.util.Map<String, int[]> m) {
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, int[]> en : m.entrySet()) {
                if (sb.length() > 0) sb.append('|');
                sb.append(en.getKey().replace("|", "")).append(':').append(en.getValue()[0]).append(':').append(en.getValue()[1]);
            }
            layoutPrefs().edit().putString("tile_pos_v1", sb.toString()).apply();
        }

        /** Current on-screen cell of every lower tile, so later edits never reshuffle the others. */
        java.util.Map<String, int[]> freezeLayout() {
            java.util.LinkedHashMap<String, int[]> m = new java.util.LinkedHashMap<>();
            for (int i = 0; i < lowerSnapshot.size() && i < lowerCells.size(); i++)
                m.put(specOf(lowerSnapshot.get(i)), new int[]{lowerCells.get(i)[0], lowerCells.get(i)[1]});
            return m;
        }

        int[] sizeOf(String spec) {
            for (String e : layoutPrefs().getString("tile_size_v2", "").split("\\|")) {
                int i = e.lastIndexOf(':');
                if (i <= 0 || !e.substring(0, i).equals(spec)) continue;
                try {
                    String[] wh = e.substring(i + 1).split("x");
                    return new int[]{Math.max(1, Math.min(4, Integer.parseInt(wh[0]))), Math.max(1, Math.min(3, Integer.parseInt(wh[1])))};
                } catch (Throwable ignore) { }
            }
            return new int[]{1, 1};
        }

        void putSize(String spec, int w, int h) {
            StringBuilder sb = new StringBuilder();
            for (String e : layoutPrefs().getString("tile_size_v2", "").split("\\|")) {
                int i = e.lastIndexOf(':');
                if (e.isEmpty() || (i > 0 && e.substring(0, i).equals(spec))) continue;
                if (sb.length() > 0) sb.append('|');
                sb.append(e);
            }
            if (w > 1 || h > 1) { if (sb.length() > 0) sb.append('|'); sb.append(spec).append(':').append(w).append('x').append(h); }
            layoutPrefs().edit().putString("tile_size_v2", sb.toString()).apply();
        }

        List<int[]> layoutCells(List<Object> pool, boolean[][] occ) {
            java.util.Map<String, int[]> pm = posMap();
            int n = pool.size();
            int[][] res = new int[n][];
            for (int i = 0; i < n; i++) {
                String sp = specOf(pool.get(i));
                int[] sz = sizeOf(sp);
                int[] p = pm.get(sp);
                if (p == null) continue;
                int c0 = Math.max(0, Math.min(p[0], 4 - sz[0])), r0 = Math.max(0, p[1]);
                if (cellsFree(occ, c0, r0, sz[0], sz[1])) { markCells(occ, c0, r0, sz[0], sz[1]); res[i] = new int[]{c0, r0, sz[0], sz[1]}; }
            }
            for (int i = 0; i < n; i++) {
                if (res[i] != null) continue;
                int[] sz = sizeOf(specOf(pool.get(i)));
                boolean placed = false;
                for (int r = 0; r + sz[1] <= occ.length && !placed; r++) {
                    for (int cI = 0; cI + sz[0] <= 4 && !placed; cI++) {
                        if (cellsFree(occ, cI, r, sz[0], sz[1])) { markCells(occ, cI, r, sz[0], sz[1]); res[i] = new int[]{cI, r, sz[0], sz[1]}; placed = true; }
                    }
                }
                if (!placed) res[i] = new int[]{0, 0, 1, 1};
            }
            List<int[]> out = new ArrayList<>();
            for (int[] r : res) out.add(r);
            return out;
        }

        /** Drop a tile on a grid cell: free cell moves it, an equal-sized tile there swaps places. */
        boolean moveTo(int index, int col, int row) {
            int[] me = lowerCells.get(index);
            List<Integer> hit = new ArrayList<>();
            for (int i = 0; i < lowerCells.size(); i++) {
                if (i == index) continue;
                int[] o = lowerCells.get(i);
                if (col < o[0] + o[2] && o[0] < col + me[2] && row < o[1] + o[3] && o[1] < row + me[3]) hit.add(i);
            }
            java.util.Map<String, int[]> m = freezeLayout();
            String mySpec = specOf(lowerSnapshot.get(index));
            if (hit.isEmpty()) m.put(mySpec, new int[]{col, row});
            else if (hit.size() == 1) {
                int[] o = lowerCells.get(hit.get(0));
                if (o[2] != me[2] || o[3] != me[3]) return false;
                m.put(specOf(lowerSnapshot.get(hit.get(0))), new int[]{me[0], me[1]});
                m.put(mySpec, new int[]{o[0], o[1]});
            } else return false;
            savePos(m);
            if (getWidth() > 0) build(getWidth());
            return true;
        }

        void applySize(int index, int nw, int nh) {
            int[] me = lowerCells.get(index);
            java.util.Map<String, int[]> m = freezeLayout();
            String sp = specOf(lowerSnapshot.get(index));
            boolean[][] occ = new boolean[40][4];
            for (int i = 0; i < lowerCells.size(); i++) {
                if (i == index) continue;
                int[] o = lowerCells.get(i);
                markCells(occ, o[0], o[1], o[2], o[3]);
            }
            int col = Math.min(me[0], 4 - nw), row = me[1];
            if (!cellsFree(occ, col, row, nw, nh)) {
                boolean found = false;
                for (int r = 0; r + nh <= occ.length && !found; r++) {
                    for (int cI = 0; cI + nw <= 4 && !found; cI++) {
                        if (cellsFree(occ, cI, r, nw, nh)) { col = cI; row = r; found = true; }
                    }
                }
            }
            m.put(sp, new int[]{col, row});
            savePos(m);
            putSize(sp, nw, nh);
            if (getWidth() > 0) build(getWidth());
        }

        void setupEdit(final FrameLayout grid, final TileBtn b, final int index) {
            final Context c = getContext();
            b.editMode = true;
            wobble(b);
            final int[] pp = lowerPos.get(index);
            final int x = pp[0], y = pp[1], wT = pp[2], hT = pp[3];
            final String spec = specOf(b.tile);
            TextView badge = new TextView(c);
            badge.setText("\u2212"); badge.setTextColor(Color.WHITE); badge.setTextSize(16);
            badge.setTypeface(Fonts.semi(c)); badge.setGravity(Gravity.CENTER);
            badge.setBackground(new GlassBg(0xFF48484A, -1));
            badge.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    java.util.Map<String, int[]> keep = freezeLayout();
                    keep.remove(spec);
                    savePos(keep);
                    java.util.Set<String> vs = visibleSpecs(readTiles());
                    vs.remove(spec);
                    saveVisible(vs);
                }
            });
            grid.addView(badge, lp(x - dp(c, 4), y - dp(c, 4), dp(c, 24), dp(c, 24)));

            final Handle hd = new Handle(c);
            grid.addView(hd, lp(x + wT - dp(c, 24), y + hT - dp(c, 24), dp(c, 34), dp(c, 34)));
            hd.setOnTouchListener(new View.OnTouchListener() {
                float sx, sy;
                int nw = pp[6], nh = pp[7];
                @Override public boolean onTouch(View v, MotionEvent e) {
                    int a = e.getActionMasked();
                    if (a == MotionEvent.ACTION_DOWN) {
                        sx = e.getRawX(); sy = e.getRawY(); nw = pp[6]; nh = pp[7];
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        v.bringToFront();
                        return true;
                    }
                    float dx = e.getRawX() - sx, dy = e.getRawY() - sy;
                    int w2 = Math.max(1, Math.min(4 - pp[4], Math.round((wT + dx + gGap) / (float) gStep)));
                    int h2 = Math.max(1, Math.min(3, 1 + Math.round((hT + dy - gCell) / (float) gRowH)));
                    android.view.ViewGroup.LayoutParams lp0 = b.getLayoutParams();
                    if (a == MotionEvent.ACTION_MOVE) {
                        if (w2 != nw || h2 != nh) {
                            nw = w2; nh = h2;
                            lp0.width = nw * gCell + (nw - 1) * gGap;
                            lp0.height = (nh - 1) * gRowH + gCell;
                            b.setLayoutParams(lp0);
                            hd.setTranslationX(lp0.width - wT);
                            hd.setTranslationY(lp0.height - hT);
                            if (b.labelView != null) b.labelView.setAlpha(0.3f);
                        }
                        return true;
                    }
                    if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                        if (a == MotionEvent.ACTION_UP && (nw != pp[6] || nh != pp[7])) applySize(index, nw, nh);
                        else {
                            lp0.width = wT; lp0.height = hT;
                            b.setLayoutParams(lp0);
                            hd.setTranslationX(0f); hd.setTranslationY(0f);
                            if (b.labelView != null) b.labelView.setAlpha(1f);
                        }
                    }
                    return true;
                }
            });

            final float[] down = new float[2];
            b.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) {
                    int a = e.getActionMasked();
                    if (a == MotionEvent.ACTION_DOWN) {
                        down[0] = e.getRawX(); down[1] = e.getRawY();
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        v.bringToFront();
                        v.animate().cancel();
                        v.animate().scaleX(1.08f).scaleY(1.08f).setDuration(120L).start();
                        return true;
                    }
                    float dx = e.getRawX() - down[0], dy = e.getRawY() - down[1];
                    if (a == MotionEvent.ACTION_MOVE) {
                        v.setTranslationX(dx); v.setTranslationY(dy);
                        if (b.labelView != null) { b.labelView.setTranslationX(dx); b.labelView.setTranslationY(dy); }
                        return true;
                    }
                    if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                        int tcol = Math.max(0, Math.min(4 - pp[6], Math.round((x + dx - gM) / (float) gStep)));
                        int trow = Math.max(0, Math.min(38, Math.round((y + dy - gBaseY) / (float) gRowH)));
                        boolean moved = a == MotionEvent.ACTION_UP && (tcol != pp[4] || trow != pp[5])
                                && Math.abs(dx) + Math.abs(dy) > dp(c, 12) && moveTo(index, tcol, trow);
                        if (!moved) {
                            v.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(260L)
                                    .setInterpolator(new Spring(0.55f, 12f)).start();
                            if (b.labelView != null) b.labelView.animate().translationX(0f).translationY(0f).setDuration(220L).start();
                        }
                    }
                    return true;
                }
            });
        }

        void addEmptySlot(FrameLayout grid, int x, int y) {
            View f = new View(getContext());
            f.setBackground(new GlassBg(0x0AFFFFFF, -1));
            grid.addView(f, lp(x, y, gCell, gCell));
        }

        void addPlusSlot(FrameLayout grid, int x, int y, final List<Object> allTiles) {
            final Context c = getContext();
            FrameLayout f = new FrameLayout(c);
            f.setBackground(new GlassBg(0x12FFFFFF, -1));
            int ps = Math.round(gCell * 0.5f);
            FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams(ps, ps);
            pp.gravity = Gravity.CENTER;
            f.addView(new Icons.V(c, "plus", 0xCCFFFFFF), pp);
            f.setClickable(true);
            f.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { showAddTiles(allTiles); } });
            grid.addView(f, lp(x, y, gCell, gCell));
            TextView tv = new TextView(c);
            tv.setText("Add"); tv.setTextColor(0xBFFFFFFF); tv.setTextSize(11); tv.setTypeface(Fonts.medium(c));
            tv.setGravity(Gravity.CENTER_HORIZONTAL); tv.setSingleLine(true);
            grid.addView(tv, lp(x - dp(c, 4), y + gCell + dp(c, 3), gCell + dp(c, 8), dp(c, 20)));
        }

        int spanOf(String spec) {
            for (String e : layoutPrefs().getString("tile_span_v1", "").split("\\|")) {
                int i = e.lastIndexOf(':');
                if (i > 0 && e.substring(0, i).equals(spec)) {
                    try { return Math.max(1, Math.min(4, Integer.parseInt(e.substring(i + 1)))); } catch (Throwable ignore) { }
                }
            }
            return 1;
        }

        void setSpan(String spec, int span) {
            StringBuilder sb = new StringBuilder();
            for (String e : layoutPrefs().getString("tile_span_v1", "").split("\\|")) {
                int i = e.lastIndexOf(':');
                if (e.isEmpty() || (i > 0 && e.substring(0, i).equals(spec))) continue;
                if (sb.length() > 0) sb.append('|');
                sb.append(e);
            }
            if (span > 1) { if (sb.length() > 0) sb.append('|'); sb.append(spec).append(':').append(span); }
            layoutPrefs().edit().putString("tile_span_v1", sb.toString()).apply();
            if (getWidth() > 0) build(getWidth());
        }

        static String niceSpecName(String spec) {
            switch (spec) {
                case "bt": return "Bluetooth"; case "internet": return "Internet"; case "cell": return "Mobile data";
                case "dnd": return "Do Not Disturb"; case "flashlight": return "Flashlight"; case "airplane": return "Airplane mode";
                case "rotation": return "Auto-rotate"; case "battery": return "Battery Saver"; case "saver": return "Data Saver";
                case "hotspot": return "Hotspot"; case "location": return "Location"; case "nfc": return "NFC"; case "cast": return "Cast";
                case "inversion": return "Color inversion"; case "colorcorrection": return "Color correction"; case "night": return "Night Light";
                case "dark": return "Dark theme"; case "work": return "Work mode"; case "qr_code_scanner": return "QR scanner";
                case "onehanded": return "One-handed mode"; case "controls": return "Device controls"; case "wallet": return "Wallet";
                case "screenrecord": return "Screen record"; case "reduce_brightness": return "Extra dim"; case "alarm": return "Alarm";
                case "mictoggle": return "Mic access"; case "cameratoggle": return "Camera access"; case "reverse": return "Reverse charging";
                case "font_scaling": return "Font size"; case "record_issue": return "Record issue"; case "hearing_devices": return "Hearing devices";
                case "dream": return "Screen saver"; case "fgsmanager": return "Running apps"; case "wifi": return "Wi-Fi";
                default: return TileBtn.displayFallbackLabel(spec);
            }
        }

        /** Tiles ColorOS offers but the user has not added yet: stock lists from SystemUI resources + apps with a TileService. */
        List<String[]> availableSpecs() {
            java.util.LinkedHashMap<String, String> out = new java.util.LinkedHashMap<>();
            java.util.Set<String> have = new java.util.HashSet<>();
            for (Object t : readTiles()) have.add(specOf(t));
            try {
                Class<?> rs = Class.forName("com.android.systemui.R$string", false, cl);
                for (java.lang.reflect.Field f : rs.getFields()) {
                    if (!f.getName().contains("quick_settings_tiles")) continue;
                    try {
                        String list = getContext().getString(f.getInt(null));
                        for (String sp : list.split(",")) {
                            sp = sp.trim();
                            if (sp.isEmpty() || sp.startsWith("custom(") || have.contains(sp) || out.containsKey(sp)) continue;
                            out.put(sp, niceSpecName(sp));
                        }
                    } catch (Throwable ignore) { }
                }
            } catch (Throwable t) { Hook.log("available stock tiles: " + t); }
            try {
                android.content.pm.PackageManager pm = getContext().getPackageManager();
                Intent qs = new Intent("android.service.quicksettings.action.QS_TILE");
                for (android.content.pm.ResolveInfo ri : pm.queryIntentServices(qs, 0)) {
                    if (ri.serviceInfo == null) continue;
                    String sp = "custom(" + new android.content.ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name).flattenToString() + ")";
                    if (have.contains(sp) || out.containsKey(sp)) continue;
                    String nm = String.valueOf(ri.serviceInfo.loadLabel(pm));
                    String app = String.valueOf(ri.serviceInfo.applicationInfo.loadLabel(pm));
                    out.put(sp, nm.equals(app) ? nm : nm + " (" + app + ")");
                }
            } catch (Throwable t) { Hook.log("available app tiles: " + t); }
            List<String[]> res = new ArrayList<>();
            for (java.util.Map.Entry<String, String> e : out.entrySet()) res.add(new String[]{e.getKey(), e.getValue()});
            return res;
        }

        /** Really adds a tile to the system Quick Settings (works for tiles that were never shown). */
        boolean hostAdd(String spec) {
            try {
                Class<?> ts = Class.forName("com.android.systemui.qs.pipeline.shared.TileSpec", false, cl);
                Object tsObj;
                try { tsObj = XposedHelpers.callStaticMethod(ts, "create", spec); }
                catch (Throwable e1) { tsObj = XposedHelpers.callMethod(XposedHelpers.getStaticObjectField(ts, "Companion"), "create", spec); }
                for (java.lang.reflect.Method m : interactor.getClass().getMethods()) {
                    if (!m.getName().equals("addTile")) continue;
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length == 2 && p[0].isAssignableFrom(ts) && p[1] == int.class) { m.invoke(interactor, tsObj, -1); return true; }
                    if (p.length == 1 && p[0].isAssignableFrom(ts)) { m.invoke(interactor, tsObj); return true; }
                }
                StringBuilder names = new StringBuilder();
                for (java.lang.reflect.Method m : interactor.getClass().getMethods()) if (m.getName().toLowerCase(Locale.ROOT).contains("tile")) names.append(m.getName()).append(' ');
                Hook.log("interactor has no addTile; tile methods: " + names);
            } catch (Throwable t) { Hook.log("interactor addTile failed: " + t); }
            try {
                android.content.ContentResolver cr = getContext().getContentResolver();
                String cur = Settings.Secure.getString(cr, "sysui_qs_tiles");
                if (cur == null || cur.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (Object t : readTiles()) { if (sb.length() > 0) sb.append(','); sb.append(specOf(t)); }
                    cur = sb.toString();
                }
                return Settings.Secure.putString(cr, "sysui_qs_tiles", cur.isEmpty() ? spec : cur + "," + spec);
            } catch (Throwable t) { Hook.log("secure setting addTile failed: " + t); }
            return false;
        }

        void showAddTiles(List<Object> allTiles) {
            try {
                final java.util.Set<String> vis = visibleSpecs(allTiles);
                final List<String> specs = new ArrayList<>();
                final List<String> names = new ArrayList<>();
                final List<Boolean> isNew = new ArrayList<>();
                for (Object t : allTiles) {
                    String sp = specOf(t);
                    if (!vis.contains(sp) && !specs.contains(sp)) { specs.add(sp); names.add(displayName(t)); isNew.add(false); }
                }
                for (String[] a : availableSpecs()) { specs.add(a[0]); names.add(a[1] + "  \u2022 new"); isNew.add(true); }
                if (specs.isEmpty()) {
                    new Dlg(getContext()).setTitle("Add tiles")
                            .setMessage("Every tile ColorOS offers is already on your Control Center.")
                            .setPositiveButton("OK", null).show();
                    return;
                }
                final boolean[] checked = new boolean[specs.size()];
                new Dlg(getContext()).setTitle("Add tiles")
                        .setMultiChoiceItems(names.toArray(new String[0]), checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                        .setPositiveButton("Add", (dialog, which) -> {
                            boolean any = false;
                            for (int i = 0; i < checked.length; i++) {
                                if (!checked[i]) continue;
                                if (isNew.get(i)) hostAdd(specs.get(i));
                                vis.add(specs.get(i));
                                any = true;
                            }
                            if (any) {
                                saveVisible(vis);
                                main.postDelayed(rebuildRun, 900L);
                                main.postDelayed(rebuildRun, 2200L);
                            }
                        })
                        .setNegativeButton("Cancel", null).show();
            } catch (Throwable t) { Hook.log("add tiles: " + t); }
        }

        void showBlockCustomizer() {
            try {
                final Context c = getContext();
                final List<Object> tiles = lastTiles;
                final String[] cur = layoutPrefs().getString("conn_slots", "").split("\\|", -1);
                final String[] pos = {"Top left", "Top right", "Bottom left", "Bottom right"};
                final String[] glassNames = {"Light", "Normal", "Strong"};
                String[] items = new String[6];
                for (int i = 0; i < 4; i++) {
                    String sp = i < cur.length ? cur[i] : "";
                    String nm = "Automatic";
                    if (!sp.isEmpty()) { nm = niceSpecName(sp); for (Object t : tiles) if (specOf(t).equals(sp)) nm = displayName(t); }
                    items[i] = pos[i] + ": " + nm;
                }
                final int glass = Math.max(0, Math.min(2, layoutPrefs().getInt("block_glass", 1)));
                items[4] = "Glass: " + glassNames[glass];
                items[5] = "Reset block";
                new Dlg(c).setTitle("Connectivity block")
                        .setItems(items, (dialog, which) -> {
                            if (which < 4) pickBlockSlot(which, tiles);
                            else if (which == 4) { layoutPrefs().edit().putInt("block_glass", (glass + 1) % 3).apply(); if (getWidth() > 0) build(getWidth()); }
                            else { layoutPrefs().edit().remove("conn_slots").remove("block_glass").apply(); if (getWidth() > 0) build(getWidth()); }
                        }).setNegativeButton("Close", null).show();
            } catch (Throwable t) { Hook.log("block customizer: " + t); }
        }

        void pickBlockSlot(final int slot, final List<Object> tiles) {
            try {
                final List<String> specs = new ArrayList<>();
                List<String> names = new ArrayList<>();
                specs.add(""); names.add("Automatic");
                for (Object t : tiles) { String sp = specOf(t); if (!specs.contains(sp)) { specs.add(sp); names.add(displayName(t)); } }
                new Dlg(getContext()).setTitle("Choose tile")
                        .setItems(names.toArray(new String[0]), (dialog, which) -> {
                            String[] cur = layoutPrefs().getString("conn_slots", "").split("\\|", -1);
                            String[] next = new String[4];
                            for (int i = 0; i < 4; i++) next[i] = i < cur.length ? cur[i] : "";
                            next[slot] = specs.get(which);
                            layoutPrefs().edit().putString("conn_slots", String.join("|", next)).apply();
                            if (getWidth() > 0) build(getWidth());
                        }).setNegativeButton("Cancel", null).show();
            } catch (Throwable t) { Hook.log("pick block slot: " + t); }
        }

        void showStylePicker() {
            try {
                final String[] names = {"Colored icon on frosted glass", "Solid color tile (classic)"};
                new Dlg(getContext()).setTitle("Active tile style")
                        .setSingleChoiceItems(names, layoutPrefs().getInt("active_style", 0), (dialog, which) -> {
                            layoutPrefs().edit().putInt("active_style", which).apply();
                            dialog.dismiss();
                            refreshAll();
                        }).setNegativeButton("Cancel", null).show();
            } catch (Throwable t) { Hook.log("style picker: " + t); }
        }

        void showGlowPicker() {
            try {
                final String[] names = {"Off", "Soft", "Bright"};
                new Dlg(getContext()).setTitle("Contour glow")
                        .setSingleChoiceItems(names, layoutPrefs().getInt("glow_level", 2), (dialog, which) -> {
                            layoutPrefs().edit().putInt("glow_level", which).apply();
                            dialog.dismiss();
                            if (getWidth() > 0) build(getWidth());
                        }).setNegativeButton("Cancel", null).show();
            } catch (Throwable t) { Hook.log("glow picker: " + t); }
        }

        void refreshExtras() {
            for (TileBtn b : new ArrayList<>(extra)) {
                try {
                    Object st = XposedHelpers.callMethod(b.tile, "getState");
                    if (st != null) b.apply(st);
                } catch (Throwable t) { /* not ready */ }
            }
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
            if (retries >= 40) return;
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
            main.removeCallbacks(retryRun);
            Dlg.dismissAll();
            setListening(false);
            if (media != null) media.stop();
            restoreNativeVisibility();
            ready = false;
            setTranslationX(0f); setTranslationY(0f); setScaleX(1f); setScaleY(1f); setRotation(0f); setAlpha(1f);
        }

        @Override public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            try {
                if (visible) {
                    if (btns.isEmpty() && retries == 0) scheduleRetry();
                    setListening(true);
                    refreshAll();
                    if (bright != null) bright.pull();
                    if (vol != null) vol.pull();
                    if (media != null) media.start();
                } else {
                    closePage();
                    if (editing) { editing = false; cancelWobbles(); main.post(rebuildRun); }
                    setListening(false);
                    if (media != null) media.stop();
                }
            } catch (Throwable t) { Hook.log("visibility: " + t); }
        }

        List<Object> readTiles() {
            List<Object> out = new ArrayList<>();
            try {
                List<?> l = (List<?>) XposedHelpers.callMethod(interactor, "getCurrentQSTiles");
                for (Object t : l) {
                    if (t == null) continue;
                    String spec = specOf(t);
                    if (spec.isEmpty()) {
                        Hook.log("skip tile with empty spec: " + t.getClass().getName());
                        continue;
                    }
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
                if (w <= 0) return;
                List<Object> allTiles = readTiles();
                if (allTiles.isEmpty()) {
                    // Never replace a working panel with an empty overlay. ColorOS can
                    // briefly return an empty QSTile list while the separated panel reloads.
                    if (!ready) restoreNativeVisibility();
                    Hook.log("overlay build deferred: QSTiles temporarily empty; preserving current panel");
                    scheduleRetry();
                    return;
                }
                main.removeCallbacks(retryRun);
                retries = 0;
                lastTiles = allTiles;
                setListening(false);
                builtW = w;
                removeAllViews();
                btns.clear();
                extra.clear();
                cancelWobbles();
                dropPage();
                final Context c = getContext();
                Glow.level = layoutPrefs().getInt("glow_level", 2);
                float d = c.getResources().getDisplayMetrics().density;
                int M = dp(c, 14);
                int requestedSizeDp = Math.max(56, Math.min(80,
                        layoutPrefs().getInt("tile_unit_dp", REF_TILE_UNIT_DP)));
                int requestedGapDp = Math.max(8, Math.min(24,
                        layoutPrefs().getInt("tile_gap_dp", REF_TILE_GAP_DP)));
                int G = dp(c, requestedGapDp);
                int maxCell = Math.max(dp(c, 44), (w - 2 * M - 3 * G) / 4);
                int cell = Math.min(dp(c, requestedSizeDp), maxCell);
                int layoutW = 4 * cell + 2 * M + 3 * G;
                List<Object> pool = applySavedOrder(visibleTiles(new ArrayList<>(allTiles)));
                boolean customOrder = !layoutPrefs().getString(PREF_TILE_ORDER, "").isEmpty();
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
                int top = Math.round(26 * d), headH = Math.round(48 * d);
                TextView date = new TextView(c);
                date.setText(new SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(new Date()));
                date.setTextColor(Color.WHITE);
                date.setTextSize(18);
                date.setTypeface(Fonts.semi(getContext()));
                date.setGravity(Gravity.CENTER_VERTICAL);
                grid.addView(date, lp(M, top, layoutW / 2, headH));
                int gb = Math.round(40 * d);
                Glyph gear = new Glyph(c, Glyph.GEAR, Color.WHITE);
                gear.setBackground(new GlassBg(0x16FFFFFF, -1));
                gear.setPadding(gb / 4, gb / 4, gb / 4, gb / 4);
                gear.setContentDescription("Control Center settings and tile editor");
                gear.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try {
                            final String[] options = {"Manage tiles", "Reorder tiles", "Tile size & spacing", "Accent color", "Motion & feel", "Tile style", "Contour glow", "Connectivity block", "Open Android settings"};
                            new Dlg(c).setTitle("Control Center")
                                    .setItems(options, (dialog, which) -> {
                                        if (which == 0) showTileEditor();
                                        else if (which == 1) showTileReorderDialog();
                                        else if (which == 2) showSizingDialog();
                                        else if (which == 3) showAccentPicker();
                                        else if (which == 4) showMotionPicker();
                                        else if (which == 5) showStylePicker();
                                        else if (which == 6) showGlowPicker();
                                        else if (which == 7) showBlockCustomizer();
                                        else {
                                            try {
                                                Intent i = new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                                c.startActivity(i);
                                            } catch (Throwable t) { Hook.log("settings: " + t); }
                                        }
                                    }).show();
                        } catch (Throwable t) { Hook.log("control center menu: " + t); }
                    }
                });
                grid.addView(gear, lp(layoutW - M - gb, top + (headH - gb) / 2, gb, gb));
                Glyph edit = new Glyph(c, editing ? Glyph.CHECK : Glyph.EDIT, Color.WHITE);
                edit.setBackground(new GlassBg(0x16FFFFFF, -1));
                edit.setPadding(gb / 4, gb / 4, gb / 4, gb / 4);
                edit.setContentDescription("Edit Control Center layout, tiles and colors");
                edit.setOnClickListener(v -> { editing = !editing; closePage(); build(getWidth()); });
                edit.setOnLongClickListener(v -> {
                    final String[] actions = {"Choose visible tiles", "Reorder tiles", "Tile size & spacing", "Active tile colors", "Motion & feel", "Tile style", "Contour glow", "Connectivity block"};
                    new Dlg(c).setTitle("Customize Control Center")
                            .setItems(actions, (dialog, which) -> {
                                if (which == 0) showTileEditor();
                                else if (which == 1) showTileReorderDialog();
                                else if (which == 2) showSizingDialog();
                                else if (which == 3) showAccentPicker();
                                else if (which == 4) showMotionPicker();
                                else if (which == 5) showStylePicker();
                                else if (which == 6) showGlowPicker();
                                else showBlockCustomizer();
                            }).show();
                    return true;
                });
                grid.addView(edit, lp(layoutW - M - 2 * gb - dp(c, 8), top + (headH - gb) / 2, gb, gb));

                int y0 = top + headH + Math.round(8 * d);
                int step = cell + G;

                // connectivity block (2x2) + media (2x2)
                int B = 2 * cell + G;
                int blockFill = new int[]{0x12FFFFFF, 0x20FFFFFF, 0x3CFFFFFF}[Math.max(0, Math.min(2, layoutPrefs().getInt("block_glass", 1)))];
                GlassView block = new GlassView(c, blockFill, Math.round(30 * d));
                grid.addView(block, lp(M, y0, B, B));
                block.setOnLongClickListener(v -> { showConnectivityPage(); return true; });
                block.setOnClickListener(v -> { if (editing) showBlockCustomizer(); });
                String[] cs = layoutPrefs().getString("conn_slots", "").split("\\|", -1);
                String[][] defaults = {{"airplane", "flight"}, {"cell", "mobile", "sim", "data"}, {"wifi", "wlan"}, {"bt", "bluetooth"}};
                Object[] q = new Object[4];
                for (int i = 0; i < 4; i++) {
                    String want = i < cs.length ? cs[i] : "";
                    if (!want.isEmpty()) {
                        for (Object o : allTiles) if (specOf(o).equals(want)) { q[i] = o; pool.remove(o); break; }
                    } else q[i] = take(pool, defaults[i]);
                }
                for (int i = 0; i < 4; i++) if (q[i] == null) q[i] = any(pool);
                connTiles.clear();
                for (Object o : q) if (o != null) connTiles.add(o);
                for (String k : new String[]{"hotspot", "tether", "nfc", "location"})
                    for (Object o : allTiles) if (specOf(o).contains(k) && !connTiles.contains(o)) { connTiles.add(o); break; }
                int qd = Math.round(B / 2f * 0.70f);
                for (int i = 0; i < 4; i++) {
                    if (q[i] == null) continue;
                    int qx = M + (i % 2) * (B / 2) + (B / 2 - qd) / 2;
                    int qy = y0 + (i / 2) * (B / 2) + (B / 2 - qd) / 2;
                    TileBtn qb = addTile(grid, q[i], qx, qy, qd, false, c);
                    qb.onLong = new Runnable() { @Override public void run() { showConnectivityPage(); } };
                }
                media = null;
                try {
                    Media m = new Media(c, 2 * cell + G, B);
                    grid.addView(m, lp(M + 2 * step, y0, 2 * cell + G, B));
                    media = m;
                } catch (Throwable mt) { Hook.log("media init failed, tiles continue without it: " + mt); }

                // 2x2 single tiles + two sliders
                Object[] s = new Object[]{take(pool, "rotat", "orient"), take(pool, "dnd", "zen", "disturb", "focus", "moon"),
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

                // everything else: 4 per row, with labels. Hidden tiles are intentionally absent.
                int labelH = Math.round(20 * d);
                int rowH = cell + G + labelH;
                int baseY = y0 + 4 * step;
                int idx = 0;
                gM = M; gBaseY = baseY; gStep = step; gRowH = rowH; gCell = cell; gGap = G;
                lowerSnapshot = new ArrayList<>(pool);
                lowerPos.clear();
                final boolean[][] occ = new boolean[40][4];
                lowerCells = layoutCells(pool, occ);
                int usedRows = 0;
                for (Object t : pool) {
                    int[] cc = lowerCells.get(idx);
                    int tx = M + cc[0] * step, ty = baseY + cc[1] * rowH;
                    int wTile = cc[2] * cell + (cc[2] - 1) * G;
                    int hTile = (cc[3] - 1) * rowH + cell;
                    lowerPos.add(new int[]{tx, ty, wTile, hTile, cc[0], cc[1], cc[2], cc[3]});
                    TileBtn b = addTileSized(grid, t, tx, ty, cell, wTile, hTile, true, c);
                    if (editing) setupEdit(grid, b, idx);
                    usedRows = Math.max(usedRows, cc[1] + cc[3]);
                    idx++;
                }
                if (editing) {
                    boolean plusDone = false;
                    for (int r = 0; r <= usedRows && r < 39; r++) {
                        for (int cI = 0; cI < 4; cI++) {
                            if (occ[r][cI]) continue;
                            int ex = M + cI * step, ey = baseY + r * rowH;
                            if (!plusDone) { addPlusSlot(grid, ex, ey, allTiles); plusDone = true; }
                            else addEmptySlot(grid, ex, ey);
                        }
                    }
                    usedRows = usedRows + 1;
                }
                int rows = usedRows;
                int total = baseY + rows * rowH + Math.round(140 * d);
                FrameLayout.LayoutParams gridParams = new FrameLayout.LayoutParams(layoutW, total, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                sv.addView(grid, gridParams);
                addView(sv, new FrameLayout.LayoutParams(-1, -1));
                hideNativeVisibility();
                refreshAll();
                requestLayout();
                if (isShown()) setListening(true);
                Hook.log("overlay built: w=" + w + " layoutW=" + layoutW + " cellPx=" + cell + " cellDp=" + Math.round(cell / d) + " gapDp=" + requestedGapDp + " customOrder=" + customOrder + " visibleTiles=" + pool.size() + " tileViews=" + btns.size() + " availableTiles=" + allTiles.size());
            } catch (Throwable t) {
                Hook.log("overlay build failed, restoring native panel: " + t);
                try { getViewTreeObserver().removeOnPreDrawListener(keepHidden); } catch (Throwable ignore) { }
                restoreNativeVisibility();
                removeAllViews();
            }
        }

        TileBtn addTile(FrameLayout grid, Object tile, int x, int y, int dia, boolean label, Context c) {
            return addTile(grid, tile, x, y, dia, dia, label, c);
        }

        TileBtn addTile(FrameLayout grid, Object tile, int x, int y, int dia, int wTile, boolean label, Context c) {
            return addTileSized(grid, tile, x, y, dia, wTile, dia, label, c);
        }

        TileBtn addTileSized(FrameLayout grid, Object tile, int x, int y, int dia, int wTile, int hTile, boolean label, Context c) {
            TileBtn b = new TileBtn(c, cl, tile, dia);
            final boolean tall = hTile > dia + 2;
            final boolean wide = !tall && wTile > dia + 2;
            if (wide) b.setWide(dia);
            if (tall) b.setTall(dia);
            grid.addView(b, lp(x, y, wTile, hTile));
            btns.put(tile, b);
            if (label) {
                TextView tv = new TextView(c);
                tv.setTextColor(0xBFFFFFFF);
                tv.setTypeface(Fonts.medium(c));
                tv.setTextSize(11);
                tv.setGravity(Gravity.CENTER_HORIZONTAL);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                b.labelView = tv;
                if (wide) {
                    int lx = x + Math.round(dia * 0.98f);
                    tv.setTextSize(14); tv.setTextColor(Color.WHITE); tv.setTypeface(Fonts.semi(c));
                    tv.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                    grid.addView(tv, lp(lx, y, Math.max(dp(c, 20), wTile - (lx - x) - dp(c, 12)), dia));
                } else if (tall) {
                    int tpad = Math.round(dia * 0.23f);
                    tv.setTextSize(16); tv.setTextColor(Color.WHITE); tv.setTypeface(Fonts.semi(c));
                    tv.setSingleLine(false); tv.setMaxLines(2);
                    tv.setGravity(Gravity.BOTTOM | Gravity.START);
                    grid.addView(tv, lp(x + tpad, y + hTile - dp(c, 62), wTile - 2 * tpad, dp(c, 50)));
                } else {
                    grid.addView(tv, lp(x - dp(c, 4), y + dia + dp(c, 3), dia + dp(c, 8), dp(c, 20)));
                }
            }
            return b;
        }

        void refreshAll() {
            refreshExtras();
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
        boolean editMode;
        Runnable onLong;

        TileBtn(Context c, final ClassLoader cl, final Object tile, int dia) {
            super(c);
            this.tile = tile;
            bg = new GlassBg(0x0EFFFFFF, -1);
            setBackground(bg);
            icon = new ImageView(c);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int pad = Math.round(dia * 0.23f);
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(dia - 2 * pad, dia - 2 * pad);
            p.gravity = Gravity.CENTER;
            addView(icon, p);
            setClickable(true);
            setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent ev) {
                    try {
                        int lvl = v.getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("anim_level", 2);
                        if (lvl == 0) return false;
                        int m = ev.getActionMasked();
                        if (m == MotionEvent.ACTION_DOWN) {
                            v.animate().cancel();
                            v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(130L)
                                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                            bg.touchTo(1f);
                        } else if (m == MotionEvent.ACTION_UP || m == MotionEvent.ACTION_CANCEL) {
                            v.animate().scaleX(1f).scaleY(1f).setDuration(lvl == 2 ? 640L : 380L)
                                    .setInterpolator(new Spring(lvl == 2 ? 0.40f : 0.62f, 13.5f)).start();
                            bg.touchTo(0f);
                        }
                    } catch (Throwable ignore) { }
                    return false;
                }
            });
            setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { if (!editMode) tileCall(cl, tile, "click"); }
            });
            setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    if (editMode) return true;
                    if (onLong != null) { onLong.run(); return true; }
                    tileCall(cl, tile, "longClick"); return true;
                }
            });
        }


        void setTall(int dia) {
            int pad = Math.round(dia * 0.23f);
            FrameLayout.LayoutParams ip = (FrameLayout.LayoutParams) icon.getLayoutParams();
            ip.gravity = Gravity.TOP | Gravity.START;
            ip.leftMargin = pad; ip.topMargin = pad / 2;
            icon.setLayoutParams(ip);
            bg.setRadius(Math.round(34 * getContext().getResources().getDisplayMetrics().density));
        }

        void setWide(int dia) {
            int pad = Math.round(dia * 0.23f);
            FrameLayout.LayoutParams ip = (FrameLayout.LayoutParams) icon.getLayoutParams();
            ip.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
            ip.leftMargin = pad;
            icon.setLayoutParams(ip);
        }

        void apply(Object st) {
            int state = 1;
            try { state = XposedHelpers.getIntField(st, "state"); }
            catch (Throwable t) { Hook.log("tile state read failed " + specOf(tile) + ": " + t.getClass().getSimpleName()); }
            boolean active = state == 2;
            String spec = specOf(tile);
            int activeColor = 0xFF0A84FF;
            if (spec.contains("airplane") || spec.contains("flash") || spec.contains("torch")) activeColor = 0xFFFF9F0A;
            else if (spec.contains("dnd") || spec.contains("zen") || spec.contains("focus")) activeColor = 0xFFBF5AF2;
            else if (spec.contains("battery") || spec.contains("saver")) activeColor = 0xFF30D158;
            else if (spec.contains("work") || spec.contains("profile")) activeColor = 0xFFBF5AF2;
            int chosenAccent = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("accent_override", 0);
            if (chosenAccent != 0) activeColor = chosenAccent;
            setAlpha(state == 0 ? 0.42f : 1f);

            String lab = "";
            try { Object l0 = XposedHelpers.getObjectField(st, "label"); if (l0 != null) lab = String.valueOf(l0).toLowerCase(Locale.ROOT); } catch (Throwable ignore) { }
            final String key = spec + " " + lab;
            String nm = Icons.nameFor(key);
            int typeColor = nm == null ? 0xFF0A84FF : Icons.colorFor(nm);
            if (chosenAccent != 0) typeColor = chosenAccent;
            int style = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("active_style", 0);
            final int iconColor;
            if (style == 1) { bg.setFill(active ? activeColor : 0x0EFFFFFF); iconColor = Color.WHITE; }
            else { bg.setFill(0x16FFFFFF); iconColor = active ? typeColor : 0xF2FFFFFF; }
            bg.setGlow(0xFFFFFFFF, active ? 0.45f : 0.3f);
            Drawable dr = SpecIcon.supports(key) ? new SpecIcon(key, iconColor) : null;
            try {
                if (dr == null) {
                Object ic = XposedHelpers.getObjectField(st, "icon");
                if (ic == null) {
                    Object sup = XposedHelpers.getObjectField(st, "iconSupplier");
                    if (sup instanceof Supplier) ic = ((Supplier<?>) sup).get();
                }
                if (ic != null) {
                    Object drawable = XposedHelpers.callMethod(ic, "getDrawable", getContext());
                    if (drawable instanceof Drawable) {
                        Drawable candidate = ((Drawable) drawable).mutate();
                        if (candidate.getIntrinsicWidth() > 0 && candidate.getIntrinsicHeight() > 0) dr = candidate;
                    }
                }
                }
            } catch (Throwable t) {
                Hook.log("tile icon fallback " + spec + ": " + t.getClass().getSimpleName());
            }
            if (dr == null) dr = new SpecIcon(key, iconColor);
            icon.setImageDrawable(dr);
            if (dr instanceof SpecIcon) icon.clearColorFilter(); else icon.setColorFilter(iconColor, PorterDuff.Mode.SRC_IN);
            if (labelView != null) {
                try {
                    Object label = XposedHelpers.getObjectField(st, "label");
                    labelView.setText(label == null ? displayFallbackLabel(spec) : String.valueOf(label));
                } catch (Throwable t) { labelView.setText(displayFallbackLabel(spec)); }
            }
        }

        static String displayFallbackLabel(String spec) {
            if (spec == null || spec.isEmpty()) return "Control";
            String value = spec.replace('_', ' ').replace('-', ' ');
            return value.substring(0, 1).toUpperCase(Locale.ROOT) + value.substring(1);
        }

    }

    static final class Slider extends View {
        final boolean isVol;
        float value;
        long lastWrite;
        float shown = -1f, refTop;
        int anim = 2;
        boolean edgeHit;
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path clip = new Path();
        final RectF rf = new RectF();
        final GlassBg bg = new GlassBg(0x0EFFFFFF, -2);

        Slider(Context c, boolean isVol) {
            super(c);
            this.isVol = isVol;
            setBackground(bg);
            fill.setColor(0xEBFFFFFF);
            anim = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("anim_level", 2);
            setContentDescription(isVol ? "Volume slider. Tap for expanded control" : "Brightness slider. Tap for expanded control");
            pull();
        }

        static CC ccOf(View v) {
            android.view.ViewParent p = v.getParent();
            while (p != null) { if (p instanceof CC) return (CC) p; p = p.getParent(); }
            return null;
        }

        void showExpandedControl() {
            try {
                final CC host = ccOf(this);
                if (host == null || inPage) return;
                final Context c = getContext();
                final float d = c.getResources().getDisplayMetrics().density;
                final FrameLayout pg = new FrameLayout(c);
                pg.setBackgroundColor(0x59000000);
                pg.setClickable(true);
                pg.setOnClickListener(v -> host.closePage());
                LinearLayout col = new LinearLayout(c);
                col.setOrientation(LinearLayout.VERTICAL);
                col.setGravity(Gravity.CENTER_HORIZONTAL);
                TextView title = new TextView(c);
                title.setText(isVol ? "Volume" : "Brightness");
                title.setTextColor(Color.WHITE); title.setTextSize(24); title.setTypeface(Fonts.semi(c));
                col.addView(title, new LinearLayout.LayoutParams(-2, -2));
                final Slider big = new Slider(c, isVol);
                big.inPage = true;
                LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(Math.round(170 * d), Math.round(380 * d));
                bp.topMargin = Math.round(22 * d);
                col.addView(big, bp);
                final TextView pct = new TextView(c);
                pct.setTextColor(0xCCFFFFFF); pct.setTextSize(18); pct.setTypeface(Fonts.medium(c));
                pct.setText(Math.round(big.value * 100) + "%");
                big.onValue = new Runnable() { @Override public void run() { pct.setText(Math.round(big.value * 100) + "%"); } };
                LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-2, -2);
                pp.topMargin = Math.round(16 * d);
                col.addView(pct, pp);
                pg.addView(col, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
                host.showPage(pg);
                host.pageClosed = new Runnable() { @Override public void run() { pull(); invalidate(); } };
            } catch (Throwable t) { Hook.log("expanded slider: " + t); }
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

        boolean dragging, longFired, inPage;
        float downRawX, downRawY;
        Runnable onValue;
        final Runnable longRun = new Runnable() {
            @Override public void run() {
                if (dragging || inPage) return;
                longFired = true;
                try { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignore) { }
                animate().cancel();
                animate().scaleX(1f).scaleY(1f).translationY(0f).setDuration(160L).start();
                showExpandedControl();
            }
        };

        void updateFromTouch(MotionEvent e, int h) {
            float f = 1f - (e.getRawY() - refTop) / h;           // unclamped finger position
            value = Math.max(0f, Math.min(1f, f));
            float over = f < 0f ? f : (f > 1f ? f - 1f : 0f);    // how far past the end
            if (anim > 0 && over != 0f) {
                animate().cancel();
                float cap = dp(getContext(), anim == 2 ? 40 : 26);
                float mag = (1f - 1f / (Math.abs(over) * h * 0.6f / cap + 1f)) * cap; // iOS-style rubber band
                setTranslationY(over < 0f ? mag : -mag);
                float st = Math.min(anim == 2 ? 0.16f : 0.09f, Math.abs(over) * (anim == 2 ? 0.9f : 0.5f));
                setScaleY(1.04f + st);
                setScaleX(1.04f - st * 0.5f);
            } else if (anim > 0) {
                setTranslationY(0f); setScaleX(1.04f); setScaleY(1.04f);
            }
            boolean atEdge = value <= 0f || value >= 1f;
            if (atEdge && !edgeHit) { edgeHit = true; performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); }
            else if (!atEdge) edgeHit = false;
            postInvalidateOnAnimation();
            push(false);
            if (onValue != null) onValue.run();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            int h = Math.max(1, getHeight());
            if (a == MotionEvent.ACTION_DOWN) {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                anim = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("anim_level", 2);
                refTop = e.getRawY() - e.getY();
                downRawX = e.getRawX(); downRawY = e.getRawY();
                dragging = false; longFired = false; edgeHit = false;
                animate().cancel();
                if (anim > 0) animate().scaleX(1.04f).scaleY(1.04f).translationY(0f).setDuration(140L)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                if (!inPage) postDelayed(longRun, 550L);
                return true;
            }
            if (longFired) {
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    setTranslationY(0f); setScaleX(1f); setScaleY(1f);
                }
                return true;
            }
            if (a == MotionEvent.ACTION_MOVE) {
                if (!dragging && Math.abs(e.getRawY() - downRawY) + Math.abs(e.getRawX() - downRawX) > dp(getContext(), 8)) {
                    dragging = true;
                    removeCallbacks(longRun);
                }
                if (dragging) updateFromTouch(e, h);
                return true;
            }
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                removeCallbacks(longRun);
                if (a == MotionEvent.ACTION_UP && !dragging) updateFromTouch(e, h);   // a plain tap sets the level
                push(true);
                if (onValue != null) onValue.run();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                if (anim > 0) {
                    animate().cancel();
                    animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(anim == 2 ? 780L : 420L)
                            .setInterpolator(new Spring(anim == 2 ? 0.38f : 0.6f, 13.5f)).start();
                } else { setTranslationY(0f); setScaleX(1f); setScaleY(1f); }
            }
            return true;
        }

        boolean isAnimatingBack() { return false; }

        @Override protected void onDraw(Canvas c) {
            try {
                int w = getWidth(), h = getHeight();
                float r = w / 2f;
                clip.reset();
                rf.set(0, 0, w, h);
                clip.addRoundRect(rf, r, r, Path.Direction.CW);
                c.save();
                c.clipPath(clip);
                // frame-synchronised easing toward the real value (instant when animations are off)
                if (shown < 0f || anim == 0) shown = value;
                else if (Math.abs(value - shown) > 0.003f) { shown += (value - shown) * 0.4f; postInvalidateOnAnimation(); }
                else shown = value;
                int fillColor = 0xF5FFFFFF;
                fill.setColor(fillColor);
                c.drawRect(0, h * (1f - shown), w, h, fill);
                c.restore();
                rf.set(0, 0, w, h);
                Glow.draw(c, rf, r, isVol ? 0xFF0A84FF : 0xFFFFD60A, 0.55f);
                int glyphColor = shown > 0.12f ? (isVol ? 0xFF32ADE6 : 0xFFFFC400) : Color.WHITE;
                Glyph.draw(c, isVol ? Glyph.SPEAKER : Glyph.SUN, w / 2f, h - w * 0.55f, w * 0.48f, glyphColor);
            } catch (Throwable t) { /* skip frame */ }
        }
    }

    static final class Media extends FrameLayout {
        final ImageView art;
        final TextView title, sub;
        final Glyph prev, play, next;
        MediaController mc;
        AlertDialog expandedDialog;
        View expandedPage;
        ImageView expandedBg;
        ImageView expandedArt;
        TextView expandedTitle, expandedSub, expandedTime, expandedTimeEnd;
        SeekBar expandedSeek;
        Glyph expandedPlay;
        boolean userSeeking = false;
        boolean sessionQueryLogged = false;
        final Handler handler = new Handler(Looper.getMainLooper());
        final Runnable sessionPoll = new Runnable() {
            @Override public void run() {
                try { refresh(); } catch (Throwable t) { Hook.log("media poll: " + t); }
                handler.postDelayed(this, expandedPage != null ? 500L : 1800L);
            }
        };
        final MediaController.Callback cb = new MediaController.Callback() {
            @Override public void onMetadataChanged(MediaMetadata m) { update(); }
            @Override public void onPlaybackStateChanged(PlaybackState s) { update(); }
            @Override public void onSessionDestroyed() { refresh(); }
        };

        Media(Context c, int w, int h) {
            super(c);
            setBackground(new GlassBg(0x18FFFFFF, dp(c, 26)));
            setClickable(true);
            setFocusable(true);
            setContentDescription("Open expanded music player");
            setOnClickListener(v -> showExpandedPlayer());
            int pad = dp(c, 12), as = dp(c, 44);
            art = new ImageView(c);
            art.setScaleType(ImageView.ScaleType.CENTER_CROP);
            art.setBackgroundColor(0x18FFFFFF);
            art.setClipToOutline(true);
            final int rad = dp(c, 10);
            art.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), rad); }
            });
            addView(art, pos(pad, pad, as, as));
            title = new TextView(c);
            title.setTextColor(Color.WHITE); title.setTextSize(14); title.setSingleLine(true);
            title.setTypeface(Fonts.semi(getContext()));
            title.setEllipsize(TextUtils.TruncateAt.END);
            addView(title, pos(pad, pad + as + dp(c, 5), w - 2 * pad, dp(c, 20)));
            sub = new TextView(c);
            sub.setTextColor(0xCFFFFFFF); sub.setTextSize(11); sub.setTypeface(Fonts.regular(c)); sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            addView(sub, pos(pad, pad + as + dp(c, 25), w - 2 * pad, dp(c, 16)));
            int gb = dp(c, 34), by = h - pad - gb;
            prev = new Glyph(c, Glyph.PREV, Color.WHITE);
            play = new Glyph(c, Glyph.PLAY, Color.WHITE);
            next = new Glyph(c, Glyph.NEXT, Color.WHITE);
            addView(prev, pos(w / 6 - gb / 2, by, gb, gb));
            addView(play, pos(w / 2 - gb / 2, by, gb, gb));
            addView(next, pos(w * 5 / 6 - gb / 2, by, gb, gb));
            prev.setOnClickListener(v -> transport("previous"));
            next.setOnClickListener(v -> transport("next"));
            play.setOnClickListener(v -> transport("toggle"));
            update();
        }

        static FrameLayout.LayoutParams pos(int x, int y, int w, int h) {
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
            p.leftMargin = x; p.topMargin = y; p.gravity = Gravity.TOP | Gravity.START;
            return p;
        }

        void start() {
            // Deferred: session lookup must never run inside tile build / visibility callbacks.
            handler.removeCallbacks(sessionPoll);
            handler.postDelayed(sessionPoll, 700L);
        }

        void stop() {
            handler.removeCallbacks(sessionPoll);
            if (mc != null) {
                try { mc.unregisterCallback(cb); } catch (Throwable ignore) { }
            }
        }

        void transport(String action) {
            try {
                if (mc == null) { refresh(); }
                if (mc == null) { Hook.log("media control: no active session for " + action); return; }
                if ("previous".equals(action)) mc.getTransportControls().skipToPrevious();
                else if ("next".equals(action)) mc.getTransportControls().skipToNext();
                else {
                    PlaybackState st = mc.getPlaybackState();
                    if (st != null && st.getState() == PlaybackState.STATE_PLAYING) mc.getTransportControls().pause();
                    else mc.getTransportControls().play();
                }
                update();
            } catch (Throwable t) { Hook.log("media control " + action + ": " + t); }
        }

        void refresh() {
            MediaController pick = null;
            try {
                MediaSessionManager msm = (MediaSessionManager) getContext().getSystemService(Context.MEDIA_SESSION_SERVICE);
                List<MediaController> sessions = msm == null ? Collections.<MediaController>emptyList() : msm.getActiveSessions(null);
                for (MediaController candidate : sessions) {
                    PlaybackState state = candidate.getPlaybackState();
                    if (state != null && (state.getState() == PlaybackState.STATE_PLAYING
                            || state.getState() == PlaybackState.STATE_BUFFERING)) { pick = candidate; break; }
                }
                if (pick == null && !sessions.isEmpty()) pick = sessions.get(0);
            } catch (Throwable t) {
                if (!sessionQueryLogged) { sessionQueryLogged = true; Hook.log("media sessions unavailable: " + t); }
            }
            if (mc != pick) {
                if (mc != null) { try { mc.unregisterCallback(cb); } catch (Throwable ignore) { } }
                mc = pick;
                if (mc != null) { try { mc.registerCallback(cb, handler); } catch (Throwable t) { Hook.log("media callback: " + t); } }
                Hook.log("media session selected=" + (mc == null ? "none" : mc.getPackageName()));
            }
            update();
        }

        void update() {
            try {
                MediaMetadata md = mc == null ? null : mc.getMetadata();
                PlaybackState ps = mc == null ? null : mc.getPlaybackState();
                CharSequence t = md == null ? null : md.getText(MediaMetadata.METADATA_KEY_TITLE);
                CharSequence a = md == null ? null : md.getText(MediaMetadata.METADATA_KEY_ARTIST);
                String titleText = TextUtils.isEmpty(t) ? "Not Playing" : String.valueOf(t);
                String artistText = a == null ? (mc == null ? "Tap to open music player" : mc.getPackageName()) : String.valueOf(a);
                title.setText(titleText);
                sub.setText(artistText);
                Bitmap bm = md == null ? null : md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (bm == null && md != null) bm = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                art.setImageBitmap(bm);
                boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
                play.set(playing ? Glyph.PAUSE : Glyph.PLAY, Color.WHITE);
                if (expandedTitle != null) expandedTitle.setText(titleText);
                if (expandedSub != null) expandedSub.setText(artistText);
                if (expandedArt != null) expandedArt.setImageBitmap(bm);
                if (expandedBg != null) expandedBg.setImageBitmap(bm);
                if (expandedPlay != null) expandedPlay.set(playing ? Glyph.PAUSE : Glyph.PLAY, Color.WHITE);
                if (expandedSeek != null && !userSeeking) {
                    long duration = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    long position = ps == null ? 0 : Math.max(0, ps.getPosition());
                    expandedSeek.setMax(1000);
                    expandedSeek.setProgress(duration > 0 ? (int) Math.min(1000, position * 1000 / duration) : 0);
                    if (expandedTime != null) expandedTime.setText(formatTime(position));
                    if (expandedTimeEnd != null) expandedTimeEnd.setText(formatTime(duration));
                }
            } catch (Throwable t) { Hook.log("media update: " + t); }
        }

        String formatTime(long ms) {
            long sec = Math.max(0, ms / 1000);
            return String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60);
        }

        void openPlayerApp() {
            try {
                if (mc != null) {
                    PendingIntent sessionIntent = mc.getSessionActivity();
                    if (sessionIntent != null) { sessionIntent.send(); return; }
                    String pkg = mc.getPackageName();
                    if (pkg != null) {
                        Intent launch = getContext().getPackageManager().getLaunchIntentForPackage(pkg);
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            getContext().startActivity(launch);
                            return;
                        }
                    }
                }
                String[] knownPlayers = {"com.spotify.music", "com.google.android.apps.youtube.music", "com.oplus.music", "com.google.android.music"};
                for (String player : knownPlayers) {
                    Intent fallback = getContext().getPackageManager().getLaunchIntentForPackage(player);
                    if (fallback != null) {
                        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        getContext().startActivity(fallback);
                        return;
                    }
                }
                Toast.makeText(getContext(), "No launchable music app is installed", Toast.LENGTH_SHORT).show();
            } catch (Throwable t) { Hook.log("media app launch: " + t); }
        }

        CC findCC() {
            android.view.ViewParent p = getParent();
            while (p != null) { if (p instanceof CC) return (CC) p; p = p.getParent(); }
            return null;
        }

        void clearExpanded() {
            expandedPage = null; expandedArt = null; expandedTitle = null; expandedSub = null;
            expandedBg = null; expandedSeek = null; expandedTime = null; expandedTimeEnd = null; expandedPlay = null; userSeeking = false;
        }

        static void tintSeek(SeekBar s) {
            s.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
            s.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0x4DFFFFFF));
            s.setThumbTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        }

        void openOutputSwitcher() {
            try {
                Intent i = new Intent("com.android.settings.panel.action.MEDIA_OUTPUT").setPackage("com.android.settings")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (mc != null) i.putExtra("com.android.settings.panel.extra.PACKAGE_NAME", mc.getPackageName());
                getContext().startActivity(i);
            } catch (Throwable t) {
                try { getContext().startActivity(new Intent("android.settings.panel.action.VOLUME").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
                catch (Throwable t2) { Hook.log("output switcher: " + t2); }
            }
        }

        void showExpandedPlayer() {
            try {
                if (expandedPage != null) return;
                final CC host = findCC();
                if (host == null) { openPlayerApp(); return; }
                refresh();
                final Context c = getContext();
                final float d = c.getResources().getDisplayMetrics().density;
                int hostW = host.getWidth() > 0 ? host.getWidth() : Math.round(360 * d);
                final FrameLayout pg = new FrameLayout(c);
                pg.setBackgroundColor(0x59000000);
                pg.setClickable(true);
                pg.setOnClickListener(v -> host.closePage());

                int cardW = Math.round(hostW * 0.89f);
                int pad = Math.round(20 * d);
                final int sr = Math.round(34 * d);
                final CardShell shell = new CardShell(c);
                shell.setBackgroundColor(0xFF3C3C40);
                shell.setClickable(true);
                shell.setClipToOutline(true);
                shell.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), sr); }
                });
                expandedBg = new ImageView(c);
                expandedBg.setScaleType(ImageView.ScaleType.CENTER_CROP);
                expandedBg.setScaleX(1.5f); expandedBg.setScaleY(1.5f);
                try { if (android.os.Build.VERSION.SDK_INT >= 31) expandedBg.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(60f, 60f, android.graphics.Shader.TileMode.CLAMP)); } catch (Throwable ignore) { }
                shell.addView(expandedBg, new FrameLayout.LayoutParams(-1, -1));
                View scrim = new View(c);
                scrim.setBackground(new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0x26000000, 0x66000000}));
                shell.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
                LinearLayout card = new LinearLayout(c);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(pad, Math.round(18 * d), pad, Math.round(14 * d));
                shell.addView(card, new FrameLayout.LayoutParams(-1, -2));
                shell.content = card;
                View rim = new View(c);
                rim.setBackground(new GlassBg(0x00000000, sr));
                shell.addView(rim, new FrameLayout.LayoutParams(-1, -1));
                pg.addView(shell, new FrameLayout.LayoutParams(cardW, -2, Gravity.CENTER));

                LinearLayout head = new LinearLayout(c);
                head.setGravity(Gravity.CENTER_VERTICAL);
                TextView ht = new TextView(c);
                ht.setText("Media player"); ht.setTextColor(Color.WHITE); ht.setTextSize(24); ht.setTypeface(Fonts.semi(c));
                head.addView(ht, new LinearLayout.LayoutParams(0, -2, 1f));
                Icons.V outp = new Icons.V(c, "airplay", Color.WHITE);
                outp.setOnClickListener(v -> openOutputSwitcher());
                head.addView(outp, new LinearLayout.LayoutParams(Math.round(40 * d), Math.round(40 * d)));
                card.addView(head, new LinearLayout.LayoutParams(-1, Math.round(44 * d)));

                int artSize = Math.round((cardW - 2 * pad) * 0.62f);
                expandedArt = new ImageView(c);
                expandedArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
                expandedArt.setBackgroundColor(0x22FFFFFF);
                expandedArt.setClipToOutline(true);
                final int rad = Math.round(26 * d);
                expandedArt.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), rad); }
                });
                LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(artSize, artSize);
                ap.gravity = Gravity.CENTER_HORIZONTAL; ap.topMargin = Math.round(12 * d);
                card.addView(expandedArt, ap);

                expandedTitle = new TextView(c);
                expandedTitle.setTextColor(Color.WHITE); expandedTitle.setTextSize(19); expandedTitle.setTypeface(Fonts.semi(c));
                expandedTitle.setGravity(Gravity.CENTER); expandedTitle.setSingleLine(true); expandedTitle.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, Math.round(32 * d));
                tp.topMargin = Math.round(16 * d);
                card.addView(expandedTitle, tp);
                expandedSub = new TextView(c);
                expandedSub.setTextColor(0xB3FFFFFF); expandedSub.setTextSize(16); expandedSub.setTypeface(Fonts.regular(c));
                expandedSub.setGravity(Gravity.CENTER); expandedSub.setSingleLine(true); expandedSub.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(expandedSub, new LinearLayout.LayoutParams(-1, Math.round(26 * d)));

                LinearLayout seekRow = new LinearLayout(c);
                seekRow.setGravity(Gravity.CENTER_VERTICAL);
                expandedTime = new TextView(c);
                expandedTime.setTextColor(0xA6FFFFFF); expandedTime.setTextSize(13); expandedTime.setTypeface(Fonts.medium(c));
                expandedTime.setText("00:00");
                expandedSeek = new SeekBar(c);
                tintSeek(expandedSeek);
                expandedTimeEnd = new TextView(c);
                expandedTimeEnd.setTextColor(0xA6FFFFFF); expandedTimeEnd.setTextSize(13); expandedTimeEnd.setTypeface(Fonts.medium(c));
                expandedTimeEnd.setText("00:00"); expandedTimeEnd.setGravity(Gravity.END);
                seekRow.addView(expandedTime, new LinearLayout.LayoutParams(Math.round(46 * d), -2));
                seekRow.addView(expandedSeek, new LinearLayout.LayoutParams(0, Math.round(36 * d), 1f));
                seekRow.addView(expandedTimeEnd, new LinearLayout.LayoutParams(Math.round(46 * d), -2));
                LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, Math.round(40 * d));
                sp.topMargin = Math.round(10 * d);
                card.addView(seekRow, sp);
                expandedSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(SeekBar seek, int progress, boolean fromUser) { if (fromUser) userSeeking = true; }
                    @Override public void onStartTrackingTouch(SeekBar seek) { userSeeking = true; }
                    @Override public void onStopTrackingTouch(SeekBar seek) {
                        try {
                            MediaMetadata md = mc == null ? null : mc.getMetadata();
                            long duration = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                            if (mc != null && duration > 0) mc.getTransportControls().seekTo(duration * seek.getProgress() / 1000L);
                        } catch (Throwable t) { Hook.log("media seek: " + t); }
                        userSeeking = false;
                        update();
                    }
                });

                LinearLayout controls = new LinearLayout(c);
                controls.setGravity(Gravity.CENTER);
                Glyph pv = new Glyph(c, Glyph.PREV, Color.WHITE);
                expandedPlay = new Glyph(c, Glyph.PLAY, Color.WHITE);
                Glyph nx = new Glyph(c, Glyph.NEXT, Color.WHITE);
                int ch = Math.round(60 * d);
                controls.addView(pv, new LinearLayout.LayoutParams(0, ch, 1f));
                controls.addView(expandedPlay, new LinearLayout.LayoutParams(0, ch, 1f));
                controls.addView(nx, new LinearLayout.LayoutParams(0, ch, 1f));
                pv.setOnClickListener(v -> transport("previous"));
                nx.setOnClickListener(v -> transport("next"));
                expandedPlay.setOnClickListener(v -> transport("toggle"));
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, ch);
                cp.topMargin = Math.round(8 * d);
                card.addView(controls, cp);

                LinearLayout volRow = new LinearLayout(c);
                volRow.setGravity(Gravity.CENTER_VERTICAL);
                final AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
                SeekBar vol = new SeekBar(c);
                tintSeek(vol);
                vol.setMax(100);
                final int maxV = am == null ? 1 : Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                if (am != null) vol.setProgress(am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / maxV);
                vol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(SeekBar seek, int progress, boolean fromUser) {
                        if (fromUser && am != null) { try { am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(progress * maxV / 100f), 0); } catch (Throwable ignore) { } }
                    }
                    @Override public void onStartTrackingTouch(SeekBar seek) { }
                    @Override public void onStopTrackingTouch(SeekBar seek) { }
                });
                volRow.addView(new Icons.V(c, "volume-1", 0x99FFFFFF), new LinearLayout.LayoutParams(Math.round(30 * d), Math.round(30 * d)));
                volRow.addView(vol, new LinearLayout.LayoutParams(0, Math.round(40 * d), 1f));
                volRow.addView(new Icons.V(c, "volume-2", 0x99FFFFFF), new LinearLayout.LayoutParams(Math.round(30 * d), Math.round(30 * d)));
                LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(-1, Math.round(44 * d));
                vp.topMargin = Math.round(6 * d);
                card.addView(volRow, vp);

                TextView open = new TextView(c);
                open.setText("Open app"); open.setTextColor(0xCCFFFFFF); open.setTextSize(13); open.setTypeface(Fonts.medium(c));
                open.setGravity(Gravity.CENTER);
                open.setOnClickListener(v -> { host.closePage(); openPlayerApp(); });
                LinearLayout.LayoutParams op = new LinearLayout.LayoutParams(-1, Math.round(34 * d));
                op.topMargin = Math.round(2 * d);
                card.addView(open, op);

                expandedPage = pg;
                host.showPage(pg);
                host.pageClosed = new Runnable() { @Override public void run() { clearExpanded(); } };
                update();
            } catch (Throwable t) { Hook.log("expanded player: " + t); }
        }
    }

    /** Tile icon: filled Material Symbol drawn in a given color. */
    static final class SpecIcon extends Drawable {
        final String name;
        final int color;
        SpecIcon(String key, int color) { String n = Icons.nameFor(key); name = n == null ? "layout-grid" : n; this.color = color; }
        static boolean supports(String key) { return Icons.nameFor(key) != null; }
        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            Icons.draw(canvas, name, b.exactCenterX(), b.exactCenterY(), Math.min(b.width(), b.height()), color);
        }
        @Override public void setAlpha(int alpha) { invalidateSelf(); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** FrameLayout whose height follows its content child; the backdrop layers are stretched to match. */
    static final class CardShell extends FrameLayout {
        View content;
        CardShell(Context c) { super(c); }
        @Override protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            content.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int h = content.getMeasuredHeight();
            setMeasuredDimension(w, h);
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch == content) continue;
                ch.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
            }
        }
    }

    /** The curved resize grip drawn at a tile's bottom-right corner in edit mode. */
    static final class Handle extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        Handle(Context c) {
            super(c);
            p.setStyle(Paint.Style.STROKE); p.setColor(Color.WHITE); p.setStrokeCap(Paint.Cap.ROUND);
            setClickable(true);
        }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth();
            p.setStrokeWidth(w * 0.15f);
            r.set(-w * 0.7f, -w * 0.7f, w * 0.88f, w * 0.88f);
            c.drawArc(r, 8f, 74f, false, p);
        }
    }

    /** Damped-spring easing (underdamped when zeta < 1) for iOS-style bounce. */
    static final class Spring implements android.animation.TimeInterpolator {
        final double zeta, omega, wd;
        Spring(float zeta, float omega) { this.zeta = zeta; this.omega = omega; this.wd = omega * Math.sqrt(1 - zeta * zeta); }
        @Override public float getInterpolation(float t) {
            if (t <= 0f) return 0f;
            if (t >= 1f) return 1f;
            double e = Math.exp(-zeta * omega * t);
            return (float) (1.0 - e * (Math.cos(wd * t) + (zeta * omega / wd) * Math.sin(wd * t)));
        }
    }

    /** "Contour glow": a thin white edge light (soft inner halo + crisp hairline), never tinted. */
    static final class Glow {
        static int level = 2; // 0 off, 1 soft, 2 bright
        static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG);
        static final Path CLIP = new Path();
        static final RectF IN = new RectF();
        static final java.util.HashMap<Integer, android.graphics.BlurMaskFilter> BLUR = new java.util.HashMap<>();

        static void draw(Canvas c, RectF r, float rad, int ignoredColor, float strength) {
            if (level <= 0 || strength <= 0f) return;
            try {
                float w = Math.min(r.width(), r.height());
                float k = Math.min(1f, strength * (level == 2 ? 1f : 0.6f));
                float sw = Math.max(2f, w * 0.03f);
                int blurPx = Math.max(2, Math.round(sw * 1.2f));
                android.graphics.BlurMaskFilter bf = BLUR.get(blurPx);
                if (bf == null) { bf = new android.graphics.BlurMaskFilter(blurPx, android.graphics.BlurMaskFilter.Blur.NORMAL); BLUR.put(blurPx, bf); }
                c.save();
                CLIP.reset();
                CLIP.addRoundRect(r, rad, rad, Path.Direction.CW);
                c.clipPath(CLIP);
                P.setStyle(Paint.Style.STROKE);
                P.setStrokeWidth(sw);
                P.setMaskFilter(bf);
                P.setColor(0x00FFFFFF | (Math.round(255 * 0.20f * k) << 24));
                IN.set(r.left + sw * 0.2f, r.top + sw * 0.2f, r.right - sw * 0.2f, r.bottom - sw * 0.2f);
                c.drawRoundRect(IN, rad, rad, P);
                P.setMaskFilter(null);
                P.setStrokeWidth(Math.max(1f, w * 0.010f));
                P.setColor(0x00FFFFFF | (Math.round(255 * 0.55f * k) << 24));
                float hh = P.getStrokeWidth() / 2f;
                IN.set(r.left + hh, r.top + hh, r.right - hh, r.bottom - hh);
                c.drawRoundRect(IN, rad, rad, P);
                c.restore();
            } catch (Throwable ignore) { }
        }
    }

    /** Plain rounded glass panel. */
    static final class GlassView extends View {
        GlassView(Context c, int fill, int radius) { super(c); setBackground(new GlassBg(fill, radius)); }
    }

    /** Translucent fill + iOS-style gradient rim. radius -1 = circle/capsule by shortest side, -2 = capsule. */
    static final class GlassBg extends Drawable {
        int fill;
        int radius;
        final Paint f = new Paint(Paint.ANTI_ALIAS_FLAG), rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF rf = new RectF();
        int glowColor = 0xFFFFFFFF;
        float glowStrength = 0.3f, touch;

        void setGlow(int color, float strength) {
            if (color != glowColor || strength != glowStrength) { glowColor = color; glowStrength = strength; invalidateSelf(); }
        }

        void touchTo(float target) {
            try {
                android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(touch, target);
                a.setDuration(240L);
                a.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                    @Override public void onAnimationUpdate(android.animation.ValueAnimator va) { touch = (float) va.getAnimatedValue(); invalidateSelf(); }
                });
                a.start();
            } catch (Throwable ignore) { }
        }

        GlassBg(int fill, int radius) {
            this.fill = fill; this.radius = radius;
            rim.setStyle(Paint.Style.STROKE);
        }

        void setFill(int c) { if (c != fill) { fill = c; invalidateSelf(); } }
        void setRadius(int r) { if (r != radius) { radius = r; invalidateSelf(); } }

        @Override protected void onBoundsChange(Rect b) {
            rim.setStrokeWidth(Math.max(1f, b.width() * 0.008f + 0.8f));
            rim.setShader(new LinearGradient(b.left, b.top, b.right, b.bottom,
                    Glow.level > 0 ? new int[]{0x70FFFFFF, 0x10FFFFFF, 0x48FFFFFF} : new int[]{0x48FFFFFF, 0x08FFFFFF, 0x2AFFFFFF},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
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
                rf.set(b);
                Glow.draw(c, rf, rad, glowColor, glowStrength + touch * 0.6f);
            } catch (Throwable t) { /* skip */ }
        }

        @Override public void setAlpha(int a) { f.setAlpha(a); rim.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter cf) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Small drawn icons so we depend on no resources. */
    static final class Glyph extends View {
        static final int PLAY = 0, PAUSE = 1, PREV = 2, NEXT = 3, SUN = 4, SPEAKER = 5, GEAR = 6, EDIT = 7, CHECK = 8;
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
                if (type == GEAR) { Icons.draw(c, "settings", cx, cy, s * 0.95f, color); return; }
                if (type == EDIT) { Icons.draw(c, "square-pen", cx, cy, s * 0.95f, color); return; }
                if (type == CHECK) { Icons.draw(c, "check", cx, cy, s * 1.05f, color); return; }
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
                    case EDIT:
                        P.setStyle(Paint.Style.STROKE); P.setStrokeWidth(s * .10f); P.setStrokeCap(Paint.Cap.ROUND); P.setStrokeJoin(Paint.Join.ROUND);
                        R.set(cx - s * .29f, cy - s * .29f, cx + s * .29f, cy + s * .29f); c.drawRoundRect(R, s * .07f, s * .07f, P);
                        PATH.moveTo(cx - s * .12f, cy + s * .13f); PATH.lineTo(cx - s * .06f, cy - s * .04f); PATH.lineTo(cx + s * .17f, cy - s * .27f); PATH.lineTo(cx + s * .29f, cy - s * .15f); PATH.lineTo(cx + s * .06f, cy + s * .08f); PATH.close(); c.drawPath(PATH, P); break;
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
