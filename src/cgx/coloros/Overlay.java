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
            layoutPrefs().edit().putString(PREF_TILE_ORDER, value.toString()).apply();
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
                setListening(false);
                builtW = w;
                removeAllViews();
                btns.clear();
                final Context c = getContext();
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
                            final String[] options = {"Manage tiles", "Reorder tiles", "Tile size & spacing", "Accent color", "Motion & feel", "Open Android settings"};
                            new Dlg(c).setTitle("Control Center")
                                    .setItems(options, (dialog, which) -> {
                                        if (which == 0) showTileEditor();
                                        else if (which == 1) showTileReorderDialog();
                                        else if (which == 2) showSizingDialog();
                                        else if (which == 3) showAccentPicker();
                                        else if (which == 4) showMotionPicker();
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
                Glyph edit = new Glyph(c, Glyph.EDIT, Color.WHITE);
                edit.setBackground(new GlassBg(0x16FFFFFF, -1));
                edit.setPadding(gb / 4, gb / 4, gb / 4, gb / 4);
                edit.setContentDescription("Edit Control Center layout, tiles and colors");
                edit.setOnClickListener(v -> {
                    final String[] actions = {"Choose visible tiles", "Reorder tiles", "Tile size & spacing", "Active tile colors", "Motion & feel"};
                    new Dlg(c).setTitle("Customize Control Center")
                            .setItems(actions, (dialog, which) -> {
                                if (which == 0) showTileEditor();
                                else if (which == 1) showTileReorderDialog();
                                else if (which == 2) showSizingDialog();
                                else if (which == 3) showAccentPicker();
                                else showMotionPicker();
                            }).show();
                });
                grid.addView(edit, lp(layoutW - M - 2 * gb - dp(c, 8), top + (headH - gb) / 2, gb, gb));

                int y0 = top + headH + Math.round(8 * d);
                int step = cell + G;

                // connectivity block (2x2) + media (2x2)
                int B = 2 * cell + G;
                GlassView block = new GlassView(c, 0x20FFFFFF, Math.round(30 * d));
                grid.addView(block, lp(M, y0, B, B));
                Object[] q = new Object[]{take(pool, "airplane", "flight"), take(pool, "cell", "mobile", "sim", "data"),
                                 take(pool, "wifi", "wlan"), take(pool, "bt", "bluetooth")};
                for (int i = 0; i < 4; i++) if (q[i] == null) q[i] = any(pool);
                int qd = Math.round(B / 2f * 0.70f);
                for (int i = 0; i < 4; i++) {
                    if (q[i] == null) continue;
                    int qx = M + (i % 2) * (B / 2) + (B / 2 - qd) / 2;
                    int qy = y0 + (i / 2) * (B / 2) + (B / 2 - qd) / 2;
                    addTile(grid, q[i], qx, qy, qd, false, c);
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
                for (Object t : pool) {
                    int x = M + (idx % 4) * step, y = baseY + (idx / 4) * rowH;
                    TileBtn b = addTile(grid, t, x, y, cell, true, c);
                    idx++;
                }
                int rows = (pool.size() + 3) / 4;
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
            TileBtn b = new TileBtn(c, cl, tile, dia);
            grid.addView(b, lp(x, y, dia, dia));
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
                        if (m == MotionEvent.ACTION_DOWN) v.animate().cancel();
                        if (m == MotionEvent.ACTION_DOWN) v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(110L).start();
                        else if (m == MotionEvent.ACTION_UP || m == MotionEvent.ACTION_CANCEL)
                            v.animate().scaleX(1f).scaleY(1f).setDuration(380L)
                                    .setInterpolator(new android.view.animation.OvershootInterpolator(lvl == 2 ? 3f : 1.5f)).start();
                    } catch (Throwable ignore) { }
                    return false;
                }
            });
            setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { tileCall(cl, tile, "click"); }
            });
            setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) { tileCall(cl, tile, "longClick"); return true; }
            });
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) animate().cancel();
            if (a == MotionEvent.ACTION_DOWN) animate().scaleX(0.92f).scaleY(0.92f).setDuration(110).start();
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) animate().scaleX(1f).scaleY(1f).setDuration(190).start();
            return super.onTouchEvent(e);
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
            bg.setFill(active ? activeColor : 0x0EFFFFFF);
            setAlpha(state == 0 ? 0.42f : 1f);

            Drawable dr = SpecIcon.supports(spec) ? new SpecIcon(spec) : null;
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
            if (dr == null) dr = new SpecIcon(spec);
            icon.setImageDrawable(dr);
            icon.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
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
            setOnLongClickListener(v -> { showExpandedControl(); return true; });
            pull();
        }

        void showExpandedControl() {
            try {
                final Context c = getContext();
                LinearLayout panel = new LinearLayout(c);
                panel.setOrientation(LinearLayout.VERTICAL);
                int pad = dp(c, 18); panel.setPadding(pad, dp(c, 12), pad, dp(c, 8));
                TextView valueLabel = new TextView(c);
                valueLabel.setTextColor(Color.WHITE); valueLabel.setTextSize(14);
                valueLabel.setText(isVol ? "Volume" : "Brightness");
                panel.addView(valueLabel, new LinearLayout.LayoutParams(-1, dp(c, 30)));
                SeekBar bar = new SeekBar(c); bar.setMax(100); bar.setProgress(Math.round(value * 100));
                panel.addView(bar, new LinearLayout.LayoutParams(-1, dp(c, 48)));
                bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(SeekBar seek, int progress, boolean fromUser) {
                        if (!fromUser) return;
                        value = progress / 100f; invalidate(); push(true);
                    }
                    @Override public void onStartTrackingTouch(SeekBar seek) { }
                    @Override public void onStopTrackingTouch(SeekBar seek) { push(true); }
                });
                new Dlg(c).setTitle(isVol ? "Expanded volume" : "Expanded brightness")
                        .setView(panel).setPositiveButton("Done", null).show();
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

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            int h = Math.max(1, getHeight());
            if (a == MotionEvent.ACTION_DOWN) {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                anim = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("anim_level", 2);
                refTop = e.getRawY() - e.getY();
                edgeHit = false;
                animate().cancel();
                if (anim > 0) animate().scaleX(1.04f).scaleY(1.04f).translationY(0f).setDuration(140L)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
            }
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                float f = 1f - (e.getRawY() - refTop) / h;           // unclamped finger position
                value = Math.max(0f, Math.min(1f, f));
                float over = f < 0f ? f : (f > 1f ? f - 1f : 0f);    // how far past the end
                if (anim > 0 && over != 0f) {
                    animate().cancel();
                    float k = anim == 2 ? 0.45f : 0.25f;
                    float cap = dp(getContext(), anim == 2 ? 34 : 24);
                    setTranslationY(Math.max(-cap, Math.min(cap, -over * h * k)));
                    float st = Math.min(anim == 2 ? 0.16f : 0.09f, Math.abs(over) * (anim == 2 ? 0.9f : 0.5f));
                    setScaleY(1.04f + st);
                    setScaleX(1.04f - st * 0.5f);
                } else if (anim > 0 && !isAnimatingBack()) {
                    setTranslationY(0f); setScaleX(1.04f); setScaleY(1.04f);
                }
                boolean atEdge = value <= 0f || value >= 1f;
                if (atEdge && !edgeHit) { edgeHit = true; performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); }
                else if (!atEdge) edgeHit = false;
                postInvalidateOnAnimation();
                push(false);
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                push(true);
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                if (anim > 0) {
                    animate().cancel();
                    animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(anim == 2 ? 520L : 320L)
                            .setInterpolator(new android.view.animation.OvershootInterpolator(anim == 2 ? 2.8f : 1.4f)).start();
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
                int fillColor = isVol && shown >= 0.60f ? 0xFF0A84FF : 0xEBFFFFFF;
                fill.setColor(fillColor);
                c.drawRect(0, h * (1f - shown), w, h, fill);
                c.restore();
                int glyphColor = shown > 0.12f ? (isVol && shown >= 0.60f ? Color.WHITE : 0xFF2A2A2E) : Color.WHITE;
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
        ImageView expandedArt;
        TextView expandedTitle, expandedSub, expandedTime;
        SeekBar expandedSeek;
        Glyph expandedPlay;
        boolean userSeeking = false;
        boolean sessionQueryLogged = false;
        final Handler handler = new Handler(Looper.getMainLooper());
        final Runnable sessionPoll = new Runnable() {
            @Override public void run() {
                try { refresh(); } catch (Throwable t) { Hook.log("media poll: " + t); }
                handler.postDelayed(this, 1800L);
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
            setOnClickListener(v -> openPlayerApp());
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
                if (expandedPlay != null) expandedPlay.set(playing ? Glyph.PAUSE : Glyph.PLAY, Color.WHITE);
                if (expandedSeek != null && !userSeeking) {
                    long duration = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    long position = ps == null ? 0 : Math.max(0, ps.getPosition());
                    expandedSeek.setMax(1000);
                    expandedSeek.setProgress(duration > 0 ? (int) Math.min(1000, position * 1000 / duration) : 0);
                    if (expandedTime != null) expandedTime.setText(formatTime(position) + " / " + formatTime(duration));
                }
            } catch (Throwable t) { Hook.log("media update: " + t); }
        }

        String formatTime(long ms) {
            long sec = Math.max(0, ms / 1000);
            return String.format(Locale.ROOT, "%d:%02d", sec / 60, sec % 60);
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

        void showExpandedPlayer() {
            try {
                refresh();
                Context c = getContext();
                int pad = dp(c, 20);
                LinearLayout panel = new LinearLayout(c);
                panel.setOrientation(LinearLayout.VERTICAL);
                panel.setGravity(Gravity.CENTER_HORIZONTAL);
                panel.setPadding(pad, pad, pad, pad);
                expandedArt = new ImageView(c);
                expandedArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
                int artSize = dp(c, 190);
                panel.addView(expandedArt, new LinearLayout.LayoutParams(artSize, artSize));
                expandedTitle = new TextView(c);
                expandedTitle.setTextColor(Color.WHITE); expandedTitle.setTextSize(20);
                expandedTitle.setTypeface(Fonts.semi(getContext()));
                expandedTitle.setGravity(Gravity.CENTER); expandedTitle.setSingleLine(true);
                expandedTitle.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, dp(c, 30)); tp.topMargin = dp(c, 14);
                panel.addView(expandedTitle, tp);
                expandedSub = new TextView(c);
                expandedSub.setTextColor(0xCCFFFFFF); expandedSub.setTextSize(14); expandedSub.setTypeface(Fonts.regular(c));
                expandedSub.setGravity(Gravity.CENTER); expandedSub.setSingleLine(true);
                expandedSub.setEllipsize(TextUtils.TruncateAt.END);
                panel.addView(expandedSub, new LinearLayout.LayoutParams(-1, dp(c, 24)));
                expandedSeek = new SeekBar(c);
                LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, dp(c, 36)); sp.topMargin = dp(c, 8);
                panel.addView(expandedSeek, sp);
                expandedTime = new TextView(c);
                expandedTime.setTextColor(0xBFFFFFFF); expandedTime.setTextSize(11); expandedTime.setTypeface(Fonts.medium(c));
                expandedTime.setGravity(Gravity.CENTER);
                panel.addView(expandedTime, new LinearLayout.LayoutParams(-1, dp(c, 20)));
                LinearLayout controls = new LinearLayout(c);
                controls.setGravity(Gravity.CENTER);
                Glyph p = new Glyph(c, Glyph.PREV, Color.WHITE);
                expandedPlay = new Glyph(c, Glyph.PLAY, Color.WHITE);
                Glyph n = new Glyph(c, Glyph.NEXT, Color.WHITE);
                int control = dp(c, 54);
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(control, control); cp.setMargins(dp(c, 8), dp(c, 8), dp(c, 8), 0);
                controls.addView(p, cp);
                controls.addView(expandedPlay, cp);
                controls.addView(n, cp);
                p.setOnClickListener(v -> transport("previous"));
                n.setOnClickListener(v -> transport("next"));
                expandedPlay.setOnClickListener(v -> transport("toggle"));
                panel.addView(controls);
                expandedSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override public void onProgressChanged(SeekBar seek, int progress, boolean fromUser) {
                        if (fromUser) userSeeking = true;
                    }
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
                expandedDialog = new Dlg(c)
                        .setTitle("Now Playing")
                        .setView(panel)
                        .setPositiveButton("Open music app", (dialog, which) -> openPlayerApp())
                        .setNegativeButton("Done", null)
                        .create();
                expandedDialog.setOnDismissListener(d -> {
                    expandedDialog = null; expandedArt = null; expandedTitle = null;
                    expandedSub = null; expandedSeek = null; expandedTime = null; expandedPlay = null;
                    userSeeking = false;
                });
                Dlg.present(expandedDialog);
                update();
            } catch (Throwable t) { Hook.log("expanded player: " + t); }
        }
    }

    /** Safe vector fallback for tile states whose OPlus drawable supplier is temporarily null. */
    static final class SpecIcon extends Drawable {
        final String spec;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path path = new Path();
        final RectF r = new RectF();
        SpecIcon(String spec) { this.spec = spec == null ? "" : spec.toLowerCase(Locale.ROOT); }
        static boolean supports(String spec) {
            if (spec == null) return false;
            String s = spec.toLowerCase(Locale.ROOT);
            return s.contains("wifi") || s.contains("wlan") || s.contains("bluetooth") || s.equals("bt")
                    || s.contains("airplane") || s.contains("flight") || s.contains("cell") || s.contains("mobile") || s.contains("data")
                    || s.contains("dnd") || s.contains("zen") || s.contains("focus") || s.contains("moon")
                    || s.contains("flash") || s.contains("torch") || s.contains("hotspot") || s.contains("tether")
                    || s.contains("rotate") || s.contains("orient") || s.contains("battery") || s.contains("saver")
                    || s.contains("work") || s.contains("profile") || s.contains("home") || s.contains("device_controls")
                    || s.contains("pin") || s.contains("dark") || s.contains("quickshare") || s.contains("quick_share")
                    || s.contains("vibrate") || s.contains("musicsearch") || s.contains("music_search")
                    || s.contains("performance") || s.contains("high_performance") || s.contains("location")
                    || s.contains("nfc") || s.contains("screenrecord") || s.contains("screen_record")
                    || s.contains("screenshot") || s.contains("camera") || s.contains("wallet");
        }
        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width(), h = b.height(), s = Math.min(w, h), cx = b.exactCenterX(), cy = b.exactCenterY();
            p.setColor(Color.WHITE); p.setStrokeWidth(s * .075f); p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND); p.setStyle(Paint.Style.STROKE);
            canvas.save();
            if (spec.contains("wifi") || spec.contains("wlan")) {
                for (int i=0;i<3;i++) { float rr=s*(.18f+i*.15f); r.set(cx-rr, cy-rr*.55f, cx+rr, cy+rr*.55f); canvas.drawArc(r, 220, 100, false, p); }
                p.setStyle(Paint.Style.FILL); canvas.drawCircle(cx, cy+s*.23f, s*.055f, p);
            } else if (spec.contains("bluetooth") || spec.equals("bt")) {
                path.reset(); path.moveTo(cx,cy-s*.38f); path.lineTo(cx+s*.23f,cy-s*.16f); path.lineTo(cx-s*.18f,cy+s*.18f); path.lineTo(cx,cy+s*.38f); path.lineTo(cx,cy-s*.38f); path.moveTo(cx-s*.2f,cy-s*.2f); path.lineTo(cx+s*.2f,cy+s*.2f); path.moveTo(cx-s*.2f,cy+s*.2f); path.lineTo(cx+s*.2f,cy-s*.2f); canvas.drawPath(path,p);
            } else if (spec.contains("airplane") || spec.contains("flight")) {
                p.setStyle(Paint.Style.FILL); path.reset(); path.moveTo(cx,cy-s*.42f); path.lineTo(cx+s*.075f,cy-s*.08f); path.lineTo(cx+s*.34f,cy+s*.12f); path.lineTo(cx+s*.34f,cy+s*.22f); path.lineTo(cx+s*.075f,cy+s*.12f); path.lineTo(cx+s*.06f,cy+s*.38f); path.lineTo(cx+s*.17f,cy+s*.46f); path.lineTo(cx,cy+s*.42f); path.lineTo(cx-s*.17f,cy+s*.46f); path.lineTo(cx-s*.06f,cy+s*.38f); path.lineTo(cx-s*.075f,cy+s*.12f); path.lineTo(cx-s*.34f,cy+s*.22f); path.lineTo(cx-s*.34f,cy+s*.12f); path.lineTo(cx-s*.075f,cy-s*.08f); path.close(); canvas.drawPath(path,p);
            } else if (spec.contains("cell") || spec.contains("mobile") || spec.contains("data")) {
                canvas.drawLine(cx-s*.16f,cy-s*.3f,cx-s*.16f,cy+s*.3f,p); canvas.drawLine(cx+s*.16f,cy+s*.3f,cx+s*.16f,cy-s*.3f,p); path.reset(); path.moveTo(cx-s*.3f,cy-s*.16f); path.lineTo(cx-s*.16f,cy-s*.32f); path.lineTo(cx-s*.02f,cy-s*.16f); path.moveTo(cx+s*.02f,cy+s*.16f); path.lineTo(cx+s*.16f,cy+s*.32f); path.lineTo(cx+s*.3f,cy+s*.16f); canvas.drawPath(path,p);
            } else if (spec.contains("dnd") || spec.contains("zen") || spec.contains("focus") || spec.contains("moon")) {
                p.setStyle(Paint.Style.FILL); canvas.drawCircle(cx,cy,s*.31f,p); p.setColor(0xFF777777); canvas.drawCircle(cx+s*.15f,cy-s*.12f,s*.29f,p);
            } else if (spec.contains("flash") || spec.contains("torch")) {
                p.setStyle(Paint.Style.FILL); path.reset(); path.moveTo(cx-s*.18f,cy-s*.36f); path.lineTo(cx+s*.18f,cy-s*.36f); path.lineTo(cx+s*.13f,cy-s*.2f); path.lineTo(cx+s*.09f,cy+s*.36f); path.lineTo(cx-s*.09f,cy+s*.36f); path.lineTo(cx-s*.13f,cy-s*.2f); path.close(); canvas.drawPath(path,p);
            } else if (spec.contains("hotspot") || spec.contains("tether")) {
                for (int i=0;i<2;i++) { float rr=s*(.19f+i*.15f); r.set(cx-rr,cy-rr*.55f,cx+rr,cy+rr*.55f); canvas.drawArc(r,220,100,false,p); } p.setStyle(Paint.Style.FILL); canvas.drawRoundRect(cx-s*.28f,cy+s*.18f,cx+s*.28f,cy+s*.34f,s*.08f,s*.08f,p);
            } else if (spec.contains("rotate") || spec.contains("orient")) {
                r.set(cx-s*.3f,cy-s*.3f,cx+s*.3f,cy+s*.3f); canvas.drawArc(r,35,285,false,p); path.reset(); path.moveTo(cx+s*.2f,cy-s*.42f); path.lineTo(cx+s*.4f,cy-s*.2f); path.lineTo(cx+s*.1f,cy-s*.18f); canvas.drawPath(path,p);
            } else if (spec.contains("battery") || spec.contains("saver")) {
                r.set(cx-s*.34f,cy-s*.2f,cx+s*.28f,cy+s*.2f); canvas.drawRoundRect(r,s*.05f,s*.05f,p); canvas.drawRect(cx+s*.3f,cy-s*.08f,cx+s*.38f,cy+s*.08f,p); p.setStyle(Paint.Style.FILL); path.reset(); path.moveTo(cx-s*.12f,cy); path.lineTo(cx+s*.02f,cy-s*.13f); path.lineTo(cx+s*.02f,cy-s*.02f); path.lineTo(cx+s*.14f,cy-s*.02f); path.lineTo(cx-s*.03f,cy+s*.14f); path.lineTo(cx-s*.03f,cy+s*.04f); path.close(); canvas.drawPath(path,p);
            } else if (spec.contains("work") || spec.contains("profile")) {
                p.setStyle(Paint.Style.FILL); canvas.drawRoundRect(cx-s*.32f,cy-s*.18f,cx+s*.32f,cy+s*.25f,s*.06f,s*.06f,p); p.setStyle(Paint.Style.STROKE); r.set(cx-s*.14f,cy-s*.34f,cx+s*.14f,cy-s*.08f); canvas.drawRoundRect(r,s*.04f,s*.04f,p);
            } else if (spec.contains("home") || spec.contains("device_controls")) {
                p.setStyle(Paint.Style.FILL); path.reset(); path.moveTo(cx,cy-s*.38f); path.lineTo(cx+s*.36f,cy-s*.05f); path.lineTo(cx+s*.27f,cy-s*.05f); path.lineTo(cx+s*.27f,cy+s*.32f); path.lineTo(cx-s*.27f,cy+s*.32f); path.lineTo(cx-s*.27f,cy-s*.05f); path.lineTo(cx-s*.36f,cy-s*.05f); path.close(); canvas.drawPath(path,p);
            } else if (spec.contains("pin")) {
                p.setStyle(Paint.Style.FILL); canvas.drawCircle(cx,cy-s*.12f,s*.25f,p); path.reset(); path.moveTo(cx-s*.18f,cy); path.lineTo(cx+s*.18f,cy); path.lineTo(cx,cy+s*.42f); path.close(); canvas.drawPath(path,p);
            } else if (spec.contains("dark")) {
                canvas.drawCircle(cx,cy,s*.3f,p); p.setStyle(Paint.Style.FILL); p.setColor(0xFF777777); canvas.drawRect(cx,cy-s*.3f,cx+s*.3f,cy+s*.3f,p);
            } else if (spec.contains("quickshare") || spec.contains("quick_share")) {
                canvas.drawArc(cx-s*.32f, cy-s*.32f, cx+s*.32f, cy+s*.32f, 35, 285, false, p);
                path.reset(); path.moveTo(cx+s*.14f,cy-s*.37f); path.lineTo(cx+s*.38f,cy-s*.34f); path.lineTo(cx+s*.28f,cy-s*.12f); path.moveTo(cx-s*.14f,cy+s*.37f); path.lineTo(cx-s*.38f,cy+s*.34f); path.lineTo(cx-s*.28f,cy+s*.12f); canvas.drawPath(path,p);
            } else if (spec.contains("vibrate")) {
                p.setStyle(Paint.Style.STROKE); r.set(cx-s*.17f,cy-s*.34f,cx+s*.17f,cy+s*.34f); canvas.drawRoundRect(r,s*.06f,s*.06f,p);
                path.reset(); path.moveTo(cx-s*.29f,cy-s*.2f); path.lineTo(cx-s*.4f,cy-s*.1f); path.lineTo(cx-s*.29f,cy); path.lineTo(cx-s*.4f,cy+s*.1f); path.lineTo(cx-s*.29f,cy+s*.2f);
                path.moveTo(cx+s*.29f,cy-s*.2f); path.lineTo(cx+s*.4f,cy-s*.1f); path.lineTo(cx+s*.29f,cy); path.lineTo(cx+s*.4f,cy+s*.1f); path.lineTo(cx+s*.29f,cy+s*.2f); canvas.drawPath(path,p);
            } else if (spec.contains("musicsearch") || spec.contains("music_search")) {
                p.setStyle(Paint.Style.FILL); canvas.drawCircle(cx-s*.15f,cy+s*.2f,s*.1f,p); canvas.drawRoundRect(cx-s*.08f,cy-s*.3f,cx-s*.01f,cy+s*.19f,s*.03f,s*.03f,p);
                canvas.drawCircle(cx+s*.15f,cy+s*.1f,s*.085f,p); canvas.drawRoundRect(cx+s*.19f,cy-s*.22f,cx+s*.26f,cy+s*.09f,s*.03f,s*.03f,p); canvas.drawRoundRect(cx+s*.03f,cy-s*.28f,cx+s*.26f,cy-s*.2f,s*.02f,s*.02f,p);
            } else if (spec.contains("performance") || spec.contains("high_performance")) {
                p.setStyle(Paint.Style.STROKE); r.set(cx-s*.32f,cy-s*.32f,cx+s*.32f,cy+s*.32f); canvas.drawArc(r,180,180,false,p);
                canvas.drawLine(cx,cy,cx+s*.21f,cy-s*.18f,p); p.setStyle(Paint.Style.FILL); canvas.drawCircle(cx,cy,s*.06f,p);
            } else if (spec.contains("location")) {
                p.setStyle(Paint.Style.FILL); canvas.drawCircle(cx,cy-s*.09f,s*.22f,p); path.reset(); path.moveTo(cx-s*.18f,cy); path.lineTo(cx+s*.18f,cy); path.lineTo(cx,cy+s*.38f); path.close(); canvas.drawPath(path,p); p.setColor(0xFF777777); canvas.drawCircle(cx,cy-s*.09f,s*.07f,p);
            } else if (spec.contains("nfc")) {
                p.setStyle(Paint.Style.STROKE); r.set(cx-s*.28f,cy-s*.28f,cx+s*.28f,cy+s*.28f); canvas.drawRoundRect(r,s*.06f,s*.06f,p); path.reset(); path.moveTo(cx-s*.12f,cy+s*.13f); path.lineTo(cx-s*.12f,cy-s*.13f); path.lineTo(cx+s*.14f,cy+s*.13f); path.lineTo(cx+s*.14f,cy-s*.13f); canvas.drawPath(path,p);
            } else if (spec.contains("screenrecord") || spec.contains("screen_record")) {
                p.setStyle(Paint.Style.STROKE); r.set(cx-s*.3f,cy-s*.3f,cx+s*.3f,cy+s*.3f); canvas.drawRoundRect(r,s*.07f,s*.07f,p); p.setStyle(Paint.Style.FILL); canvas.drawCircle(cx,cy,s*.12f,p);
            } else if (spec.contains("screenshot")) {
                p.setStyle(Paint.Style.STROKE); canvas.drawLine(cx-s*.28f,cy-s*.15f,cx-s*.28f,cy-s*.3f,p); canvas.drawLine(cx-s*.28f,cy-s*.3f,cx-s*.12f,cy-s*.3f,p); canvas.drawLine(cx+s*.28f,cy-s*.15f,cx+s*.28f,cy-s*.3f,p); canvas.drawLine(cx+s*.28f,cy-s*.3f,cx+s*.12f,cy-s*.3f,p); canvas.drawLine(cx-s*.28f,cy+s*.15f,cx-s*.28f,cy+s*.3f,p); canvas.drawLine(cx-s*.28f,cy+s*.3f,cx-s*.12f,cy+s*.3f,p); canvas.drawLine(cx+s*.28f,cy+s*.15f,cx+s*.28f,cy+s*.3f,p); canvas.drawLine(cx+s*.28f,cy+s*.3f,cx+s*.12f,cy+s*.3f,p);
            } else if (spec.contains("camera")) {
                p.setStyle(Paint.Style.FILL); canvas.drawRoundRect(cx-s*.34f,cy-s*.2f,cx+s*.34f,cy+s*.25f,s*.07f,s*.07f,p); canvas.drawCircle(cx,cy+s*.02f,s*.12f,new Paint(Paint.ANTI_ALIAS_FLAG));
            } else if (spec.contains("wallet")) {
                p.setStyle(Paint.Style.FILL); canvas.drawRoundRect(cx-s*.32f,cy-s*.25f,cx+s*.32f,cy+s*.25f,s*.06f,s*.06f,p); canvas.drawRoundRect(cx+s*.02f,cy-s*.08f,cx+s*.34f,cy+s*.13f,s*.04f,s*.04f,p);
            } else {
                // Unknown/custom tile: neutral four-square system glyph, never a misleading face.
                p.setStyle(Paint.Style.FILL); float z=s*.13f; canvas.drawRoundRect(cx-z*1.9f,cy-z*1.9f,cx-z*.2f,cy-z*.2f,z*.3f,z*.3f,p); canvas.drawRoundRect(cx+z*.2f,cy-z*1.9f,cx+z*1.9f,cy-z*.2f,z*.3f,z*.3f,p); canvas.drawRoundRect(cx-z*1.9f,cy+z*.2f,cx-z*.2f,cy+z*1.9f,z*.3f,z*.3f,p); canvas.drawRoundRect(cx+z*.2f,cy+z*.2f,cx+z*1.9f,cy+z*1.9f,z*.3f,z*.3f,p);
            }
            canvas.restore();
        }
        @Override public void setAlpha(int alpha) { p.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { p.setColorFilter(cf); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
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
                    new int[]{0x48FFFFFF, 0x08FFFFFF, 0x2AFFFFFF}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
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
        static final int PLAY = 0, PAUSE = 1, PREV = 2, NEXT = 3, SUN = 4, SPEAKER = 5, GEAR = 6, EDIT = 7;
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
