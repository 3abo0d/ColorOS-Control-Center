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
    static final int REF_TILE_UNIT_DP = 72;
    static final int REF_TILE_GAP_DP = 14;

    /** Same size on every screen: our views see it as 415 dp wide. */
    static Context scaled(Context base) {
        try {
            android.util.DisplayMetrics dm = base.getResources().getDisplayMetrics();
            android.view.ContextThemeWrapper w = new android.view.ContextThemeWrapper(base, base.getTheme());
            android.content.res.Configuration o = new android.content.res.Configuration();
            o.densityDpi = Math.round(Math.min(dm.widthPixels, dm.heightPixels) * 160f / 415f);
            w.applyOverrideConfiguration(o);
            return w;
        } catch (Throwable t) { Hook.log("scale: " + t); return base; }
    }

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
            CC cc = new CC(scaled(root.getContext()), cl, interactor, natives);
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
        if (tile instanceof TorchTile) { if ("click".equals(name)) ((TorchTile) tile).toggle(); return; }
        try {
            Class<?> qst = XposedHelpers.findClassIfExists("com.android.systemui.plugins.qs.QSTile", cl);
            Class<?> exp = XposedHelpers.findClassIfExists("com.android.systemui.animation.Expandable", cl);
            Method m = qst.getMethod(name, exp);
            m.invoke(tile, new Object[]{null});
        } catch (Throwable t) { Hook.log("tile." + name + " failed: " + t); }
    }

    // ------------------------------------------------------------------ root overlay
    static final class CC extends FrameLayout {
        private final android.view.ViewTreeObserver.OnPreDrawListener glassFollow = Liquid.follow();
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
            try {
                // iOS-style pull: the sheet hinges from the top edge and tilts toward you as it opens
                float open = Math.max(0f, Math.min(1f, candidate.getAlpha()));
                setCameraDistance(12000f * getResources().getDisplayMetrics().density);
                setPivotX(getWidth() / 2f); setPivotY(0f);
                setRotationX((1f - open) * 16f * Tilt.k());
            } catch (Throwable ignore) { }
            // NEVER mirror the native view's visibility: build() forces the natives INVISIBLE, and
            // copying that onto this overlay hid every tile. Alpha is mirrored only once the native
            // panel has been seen opaque, so a natively-transparent resting state can't blank us.
            float nativeAlpha = Math.max(0f, Math.min(1f, candidate.getAlpha()));
            if (nativeAlpha > 0.95f) nativeWasOpaque = true;
            if (nativeWasOpaque) {
                // v4.8.1: progress follows the finger. A half swipe that is held (alpha still 1, panel already lifted) now
                // shows the tiles half-closed and they come back if the finger returns.
                float lift = Math.max(0f, -candidate.getTranslationY());
                float cp = Math.max(1f - nativeAlpha, Math.min(1f, lift / dp(getContext(), 120)));
                boolean opening = android.os.SystemClock.uptimeMillis() < openingUntil;   // the fly-in owns the tiles for its first 0.7 s
                if (cp > 0.004f) { if (!opening) { closing = true; closeMotion(1f - cp); } }
                else if (closing) { closeMotion(1f); closing = false; }
            }
            setAlpha(nativeWasOpaque ? nativeAlpha : 1f);
            // the backdrop must stay glued to the screen: undo every pull transform (shift, scale, tilt) on it
            BackdropBlur bd = backdrop;
            if (bd != null) {
                android.graphics.Matrix inv = new android.graphics.Matrix();
                if (getMatrix().invert(inv)) bd.setAnimationMatrix(inv);
                if (prevNativeAlpha < 0.05f && nativeAlpha >= 0.05f) bd.open();
            }
            prevNativeAlpha = nativeAlpha;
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

        /** ColorOS placeholder tiles for the stock media card and sliders; our own widgets replace them. */
        static boolean isStockFake(String spec) {
            return spec.contains("innerfake_media") || spec.contains("innerfake_brightness");
        }

        static String friendly(String spec) {
            if (spec.contains("innerfake_device")) return "Smart devices";
            return spec;
        }

        String displayName(Object tile) {
            try {
                Object state = XposedHelpers.callMethod(tile, "getState");
                Object label = state == null ? null : XposedHelpers.getObjectField(state, "label");
                if (label != null && !String.valueOf(label).trim().isEmpty()) return String.valueOf(label);
            } catch (Throwable ignore) { }
            return friendly(specOf(tile));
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

        // ---- v4.1.0: background depth zoom + remembered touch origin for the fly-in
        final SpringDriver bgSpring = new SpringDriver();
        float bgT, bgPx = -1f, bgPy = -1f, lastTx = -1f, lastTy = -1f, pageOx = -1f, pageOy = -1f;

        // ---- v4.8.0: hold an empty spot of a grid for Edit Controls / Tidy Up / Tidy Each Page
        boolean bgArmed;
        float bgDownX, bgDownY;
        final Runnable bgHoldRun = new Runnable() {
            @Override public void run() {
                if (!bgArmed) return;
                bgArmed = false;
                try { HoldMenu.performHaptic(CC.this); } catch (Throwable ignore) { }
                HoldMenu.openBackground(CC.this, bgDownX, bgDownY);
            }
        };
        /** Only the grids call this (for touches no tile took), so tiles keep their own long press. */
        final View.OnTouchListener bgTouch = new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN && !editing && page == null) {
                    bgArmed = true; bgDownX = lastTx; bgDownY = lastTy;
                    removeCallbacks(bgHoldRun);
                    postDelayed(bgHoldRun, HoldMenu.holdMs + 150L);
                }
                return false;
            }
        };

        @Override public boolean dispatchTouchEvent(MotionEvent e) {
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) { lastTx = e.getX(); lastTy = e.getY(); bgArmed = false; removeCallbacks(bgHoldRun); }
            else if (bgArmed) {
                if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL || act == MotionEvent.ACTION_POINTER_DOWN) { bgArmed = false; removeCallbacks(bgHoldRun); }
                else if (act == MotionEvent.ACTION_MOVE) {
                    float sl = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    if (Math.abs(e.getX() - bgDownX) > sl || Math.abs(e.getY() - bgDownY) > sl) { bgArmed = false; removeCallbacks(bgHoldRun); }
                }
            }
            return super.dispatchTouchEvent(e);
        }

        /** Tidy Up packs the tiles of this page back to the saved order; Tidy Each Page does both pages. */
        void tidy(boolean allPages) {
            try {
                java.util.Map<String, int[]> m = posMap();
                if (allPages) m.clear();
                else {
                    int pg = pager != null && pager.curPage() == 3 ? 1 : 0;
                    java.util.Iterator<String> it = m.keySet().iterator();
                    while (it.hasNext()) if (pageOf(it.next()) == pg) it.remove();
                }
                writePos(m);
                if (getWidth() > 0) build(getWidth());
            } catch (Throwable t) { Hook.log("tidy: " + t); }
        }

        /** Edit mode: the wide "Add a Control" button under the last row. */
        void addControlPill(FrameLayout g, int layoutW, int y, Context c) {
            LinearLayout pill = new LinearLayout(c);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER);
            pill.setBackground(new GlassBg(0x26FFFFFF, dp(c, 23)));
            pill.addView(new Icons.V(c, "plus", Color.WHITE), new LinearLayout.LayoutParams(dp(c, 20), dp(c, 20)));
            TextView t = new TextView(c);
            t.setText("Add a Control"); t.setTextColor(Color.WHITE); t.setTextSize(16); t.setTypeface(Fonts.semi(c));
            t.setPadding(dp(c, 8), 0, 0, 0);
            pill.addView(t, new LinearLayout.LayoutParams(-2, -2));
            pill.setClickable(true);
            pill.setOnClickListener(v -> showAddSheet());
            int w = dp(c, 210);
            g.addView(pill, lp((layoutW - w) / 2, y, w, dp(c, 46)));
        }

        void applyBg() {
            Glassify.pulse();
            float z = 1f + Motion.zoom * bgT;
            float cx = bgPx >= 0f ? bgPx : getWidth() / 2f, cy = bgPy >= 0f ? bgPy : getHeight() / 2f;
            Pager p = pager;
            if (p != null) { p.setPivotX(cx); p.setPivotY(cy); p.setScaleX(z); p.setScaleY(z); }
            ImageView sn = snap;
            if (sn != null) { sn.setPivotX(cx + snapOx); sn.setPivotY(cy + snapOy); sn.setScaleX(z); sn.setScaleY(z); }
        }

        // ---- v4.2.0: frozen, blurred snapshot of everything behind a menu (one copy + one tiny blur, then static).
        // The reference module does the same thing: capture once, blur once, sample the image. No live blur per frame.
        ImageView snap;
        BackdropBlur backdrop;
        float prevNativeAlpha;
        int snapOx, snapOy;
        boolean capturing, replacing;

        void captureThen(final Runnable then) {
            if (capturing) return;
            if (!Motion.snap || snap != null || pager == null || getWidth() <= 0 || android.os.Build.VERSION.SDK_INT < 31) { then.run(); return; }
            final boolean[] fired = {false};
            final Runnable go = new Runnable() {
                @Override public void run() {
                    if (fired[0]) return;
                    fired[0] = true;
                    capturing = false;
                    main.removeCallbacks(this);
                    if (isAttachedToWindow()) then.run();
                }
            };
            try {
                Object vri = XposedHelpers.callMethod(this, "getViewRootImpl");
                android.view.Surface surf = vri == null ? null : (android.view.Surface) XposedHelpers.getObjectField(vri, "mSurface");
                View rv = getRootView();
                if (surf == null || !surf.isValid() || rv.getWidth() <= 0 || rv.getHeight() <= 0) { then.run(); return; }
                final int rw = rv.getWidth(), rh = rv.getHeight();
                final android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(Math.max(8, rw / 6), Math.max(8, rh / 6), android.graphics.Bitmap.Config.ARGB_8888);
                int[] loc = new int[2];
                getLocationInWindow(loc);
                final int lx = loc[0], ly = loc[1];
                capturing = true;
                main.postDelayed(go, 120L);
                android.view.PixelCopy.request(surf, null, bmp, new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                    @Override public void onPixelCopyFinished(int result) {
                        if (fired[0]) return;
                        go.run();
                        if (result != android.view.PixelCopy.SUCCESS) { Hook.log("snap copy result " + result); return; }
                        LazyRows.IO.execute(new Runnable() {
                            @Override public void run() {
                                try { SnapBlur.blur(bmp, Motion.snapRadius()); }
                                catch (Throwable t) { Hook.log("snap blur: " + t); return; }
                                main.post(new Runnable() { @Override public void run() { if (page != null) showSnap(bmp, rw, rh, lx, ly); } });
                            }
                        });
                    }
                }, main);
            } catch (Throwable t) {
                capturing = false;
                Hook.log("snapshot: " + t);
                if (!fired[0]) { fired[0] = true; then.run(); }
            }
        }

        void showSnap(android.graphics.Bitmap blurred, int rw, int rh, int lx, int ly) {
            if (snap != null || pager == null) return;
            final ImageView iv = new ImageView(getContext());
            iv.setScaleType(ImageView.ScaleType.FIT_XY);
            iv.setImageBitmap(blurred);
            iv.setTag("snap");
            iv.setAlpha(0f);
            snapOx = lx; snapOy = ly;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(rw, rh, Gravity.TOP | Gravity.START);
            lp.leftMargin = -lx; lp.topMargin = -ly;
            addView(iv, indexOfChild(pager) + 1, lp);
            snap = iv;
            applyBg();
            iv.animate().alpha(1f).setDuration(100L).withEndAction(new Runnable() {
                @Override public void run() { if (snap == iv && pager != null && page != null) pager.setVisibility(View.INVISIBLE); }
            }).start();
        }

        void hideSnap() {
            final ImageView sv = snap;
            if (sv == null) return;
            snap = null;
            if (pager != null) pager.setVisibility(View.VISIBLE);
            sv.animate().cancel();
            sv.animate().alpha(0f).setDuration(170L).withEndAction(new Runnable() {
                @Override public void run() { try { removeView(sv); } catch (Throwable ignore) { } }
            }).start();
        }

        void bgDirect(float t) {
            bgSpring.cancel();
            bgT = Math.max(0f, Math.min(1f, t));
            applyBg();
        }

        /** The Control Center behind an open menu or page zooms in toward you; it settles back when the page closes. */
        void zoomBg(boolean on) {
            final float target = (on && Motion.zoom > 0.001f && animLevel() > 0) ? 1f : 0f;
            bgSpring.start(bgT, 0f, target, Motion.ZOOM_K, 1f, new SpringDriver.Update() {
                @Override public void on(float v) { bgT = v; applyBg(); }
            }, new Runnable() { @Override public void run() { bgT = target; applyBg(); } });
        }
        final List<TileBtn> extra = new ArrayList<>();
        final List<ConnCard> connCards = new ArrayList<>();
        View blockGroup;
        FrameLayout gridRef;
        List<Object> connTiles = new ArrayList<>();
        List<Object> lowerSnapshot = new ArrayList<>();
        final List<android.animation.Animator> wobbles = new ArrayList<>();
        int gM, gBaseY, gStep, gRowH, gCell, gGap;
        Pager pager;
        final PageData[] pd = {new PageData(), new PageData()};
        int curPageIdx;
        final List<String> itemKeys = new ArrayList<>();
        final List<Integer> itemKinds = new ArrayList<>();
        final List<Object> itemTiles = new ArrayList<>();
        final List<int[]> itemPos = new ArrayList<>();
        List<int[]> itemCells = new ArrayList<>();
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
            zoomBg(false);
            if (!replacing) hideSnap();
            Runnable r = pageClosed;
            pageClosed = null;
            if (r != null) { try { r.run(); } catch (Throwable ignore) { } }
        }

        void closePage() {
            final View p = page;
            if (p == null) return;
            final Grow mg = p == mediaPage ? mediaGrow : null;
            if (mg == null && !(p instanceof HoldMenu)) blurBehind(null, false);
            dropPage();
            if (mg != null) {
                mediaGrow = null; mediaPage = null;
                p.setClickable(false);
                mg.close(new Runnable() { @Override public void run() { removeView(p); } });
                return;
            }
            if (p instanceof SheetView) {
                ((SheetView) p).animateOut(new Runnable() { @Override public void run() { removeView(p); } });
                return;
            }
            if (p instanceof HoldMenu) {
                ((HoldMenu) p).animateOut(new Runnable() { @Override public void run() { removeView(p); } });
                return;
            }
            if (animLevel() > 0 && Motion.fly) {
                Motion.flyOut(p, pageOx >= 0f ? pageOx : getWidth() / 2f, pageOy >= 0f ? pageOy : getHeight() / 2f,
                        new Runnable() { @Override public void run() { removeView(p); } });
            } else if (animLevel() > 0) {
                p.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(170L)
                        .withEndAction(new Runnable() { @Override public void run() { removeView(p); } }).start();
            } else removeView(p);
        }

        void blurBehind(View except, boolean on) {
            try {
                if (android.os.Build.VERSION.SDK_INT < 31) return;
                android.graphics.RenderEffect fx = on ? android.graphics.RenderEffect.createBlurEffect(8f * getResources().getDisplayMetrics().density, 8f * getResources().getDisplayMetrics().density, android.graphics.Shader.TileMode.CLAMP) : null;
                for (int i = 0; i < getChildCount(); i++) { View ch = getChildAt(i); if (ch != except && (!on || ch.getTag() == null)) ch.setRenderEffect(fx); }
            } catch (Throwable ignore) { }
        }

        Grow mediaGrow;
        View mediaPage;

        void showPage(final View v) {
            if ((v instanceof HoldMenu || v instanceof SheetView || "media".equals(v.getTag())) && page == null && snap == null && Motion.snap) {
                if (capturing) return;
                showPageNow(v);
            } else showPageNow(v);
        }

        void showPageNow(View v) {
            replacing = page != null;
            closePage();
            replacing = false;
            page = v;
            addView(v, new FrameLayout.LayoutParams(-1, -1));
            float px = lastTx, py = lastTy;
            if (v instanceof HoldMenu) { px = ((HoldMenu) v).originX(); py = ((HoldMenu) v).originY(); }
            pageOx = px; pageOy = py;
            float[] from = tileRectAt(px, py);
            if (bgT < 0.02f) { bgPx = px; bgPy = py; }
            zoomBg(true);
            if (v instanceof HoldMenu && ((HoldMenu) v).anchor != null && animLevel() > 0 && Motion.fly) {
                ((HoldMenu) v).from = new float[4];
                ((HoldMenu) v).animateIn();
                return;
            }
            if ("media".equals(v.getTag()) && animLevel() > 0 && media != null && media.getWidth() > 0 && ((ViewGroup) v).getChildAt(0) instanceof CardShell) {
                CardShell shell = (CardShell) ((ViewGroup) v).getChildAt(0);
                mediaPage = v;
                mediaGrow = new Grow(this, v, shell, shell.content, media, null, 34 * getResources().getDisplayMetrics().density, 0xD01C1C1E, 8f, false);
                mediaGrow.open();
                return;
            }
            blurBehind(v, true);
            if (v instanceof SheetView) { ((SheetView) v).setOrigin(px, py); ((SheetView) v).animateIn(); return; }
            if (v instanceof HoldMenu) { if (animLevel() > 0) ((HoldMenu) v).from = from; ((HoldMenu) v).animateIn(); return; }
            if (animLevel() > 0 && Motion.fly && from != null && Motion.morphPage(v, from)) return;
            if (animLevel() > 0 && Motion.fly) { Motion.flyIn(v, px >= 0f ? px : getWidth() / 2f, py >= 0f ? py : getHeight() / 2f); return; }
            if (animLevel() > 0) {
                v.setAlpha(0f); v.setScaleX(0.92f); v.setScaleY(0.92f);
                android.animation.ObjectAnimator fade = android.animation.ObjectAnimator.ofFloat(v, "alpha", 0f, 1f);
                fade.setDuration(200L);
                fade.start();
                v.animate().scaleX(1f).scaleY(1f).setDuration(animLevel() == 2 ? 600L : 320L)
                        .setInterpolator(new Spring(0.55f, 12f)).start();
            }
        }

        /** Window rect {x, y, w, h} of the largest tile under (px, py), or null when the touch was not on a tile. */
        float[] tileRectAt(float px, float py) {
            if (pager == null || px < 0f || py < 0f) return null;
            int[] o = new int[2];
            getLocationInWindow(o);
            float[] best = new float[]{0f, 0f, 0f, 0f};
            findTile(pager, o[0] + px, o[1] + py, best);
            return best[2] > 0f ? best : null;
        }

        private void findTile(View v, float x, float y, float[] best) {
            if (v.getVisibility() != View.VISIBLE) return;
            int w = v.getWidth(), h = v.getHeight();
            Drawable bg = v.getBackground();
            boolean tile = bg instanceof GlassBg || bg instanceof android.graphics.drawable.LayerDrawable || v instanceof TileBtn || v instanceof Slider;
            if (tile && w > 0 && h > 0 && w < getWidth() * 0.95f && h < getHeight() * 0.45f && (float) w * h > best[2] * best[3]) {
                int[] l = new int[2];
                v.getLocationInWindow(l);
                if (x >= l[0] && x <= l[0] + w && y >= l[1] && y <= l[1] + h) { best[0] = l[0]; best[1] = l[1]; best[2] = w; best[3] = h; }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) findTile(g.getChildAt(i), x, y, best);
            }
        }

        void showConnectivityPage() {
            try {
                if (pager == null || editing || pager.curPage() == 2) return;
                if (pager.curPage() == 0 && blockGroup != null && blockGroup.getWidth() > 0) {
                    int[] a = new int[2], b = new int[2];
                    blockGroup.getLocationInWindow(a);
                    pager.getLocationInWindow(b);
                    float cx = a[0] - b[0] + blockGroup.getWidth() / 2f, cy = a[1] - b[1] + blockGroup.getHeight() / 2f;
                    pager.expandTo(2, cx, cy, Math.max(0.2f, blockGroup.getWidth() / (float) Math.max(1, pager.getWidth())));
                } else pager.goTo(2, 0f);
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

        void writePos(java.util.Map<String, int[]> m) {
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, int[]> en : m.entrySet()) {
                if (sb.length() > 0) sb.append('|');
                sb.append(en.getKey().replace("|", "")).append(':').append(en.getValue()[0]).append(':').append(en.getValue()[1]);
            }
            layoutPrefs().edit().putString("tile_pos_v1", sb.toString()).apply();
        }

        /** Merge positions into the saved set so the other page keeps its layout. */
        void savePos(java.util.Map<String, int[]> upd) {
            java.util.Map<String, int[]> all = posMap();
            all.putAll(upd);
            writePos(all);
        }

        void removePos(String key) {
            java.util.Map<String, int[]> all = posMap();
            all.remove(key);
            writePos(all);
        }

        int pageOf(String spec) {
            for (String e : layoutPrefs().getString("tile_page_v1", "").split("\\|")) if (e.equals(spec)) return 1;
            return 0;
        }

        void setPageOf(String spec, int page) {
            StringBuilder sb = new StringBuilder();
            for (String e : layoutPrefs().getString("tile_page_v1", "").split("\\|")) {
                if (e.isEmpty() || e.equals(spec)) continue;
                if (sb.length() > 0) sb.append('|');
                sb.append(e);
            }
            if (page == 1) { if (sb.length() > 0) sb.append('|'); sb.append(spec.replace("|", "")); }
            layoutPrefs().edit().putString("tile_page_v1", sb.toString()).apply();
        }

        /** Current on-screen cell of every item on a page, so later edits never reshuffle the others. */
        java.util.Map<String, int[]> freezeLayout(PageData P) {
            java.util.LinkedHashMap<String, int[]> m = new java.util.LinkedHashMap<>();
            for (int i = 0; i < P.keys.size() && i < P.cells.size(); i++)
                m.put(P.keys.get(i), new int[]{P.cells.get(i)[0], P.cells.get(i)[1]});
            return m;
        }

        int[] defaultPos(String key) {
            switch (key) {
                case "w:block": return new int[]{0, 0};
                case "w:media": return new int[]{2, 0};
                case "w:bright": return new int[]{2, 2};
                case "w:volume": return new int[]{3, 2};
                default: return null;
            }
        }

        int[] sizeOf(String key) {
            switch (key) {
                case "w:block": return new int[]{2, 2};
                case "w:media": return new int[]{layoutPrefs().getString("tile_size_v2", "").contains("w:media:4x2") ? 4 : 2, 2};
                case "w:bright": case "w:volume": return new int[]{1, 2};
                default: break;
            }
            for (String e : layoutPrefs().getString("tile_size_v2", "").split("\\|")) {
                int i = e.lastIndexOf(':');
                if (i <= 0 || !e.substring(0, i).equals(key)) continue;
                try {
                    String[] wh = e.substring(i + 1).split("x");
                    return new int[]{Math.max(1, Math.min(4, Integer.parseInt(wh[0]))), Math.max(1, Math.min(3, Integer.parseInt(wh[1])))};
                } catch (Throwable ignore) { }
            }
            return key.contains("innerfake_device") ? new int[]{2, 1} : new int[]{1, 1};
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

        List<int[]> layoutCells(PageData P, boolean[][] occ) {
            java.util.Map<String, int[]> pm = posMap();
            int n = P.keys.size();
            int[][] res = new int[n][];
            for (int i = 0; i < n; i++) {
                String key = P.keys.get(i);
                int[] sz = sizeOf(key);
                int[] p = pm.get(key);
                if (p == null) p = defaultPos(key);
                if (p == null) continue;
                int c0 = Math.max(0, Math.min(p[0], 4 - sz[0])), r0 = Math.max(0, p[1]);
                if (cellsFree(occ, c0, r0, sz[0], sz[1])) { markCells(occ, c0, r0, sz[0], sz[1]); res[i] = new int[]{c0, r0, sz[0], sz[1]}; }
            }
            for (int i = 0; i < n; i++) {
                if (res[i] != null) continue;
                int[] sz = sizeOf(P.keys.get(i));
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

        /** Drop an item on a cell: free cell moves it, an equal-size item swaps, small tiles in the way get pushed aside. */
        boolean moveTo(PageData P, int index, int col, int row) {
            int[] me = P.cells.get(index);
            if (col == me[0] && row == me[1]) return false;
            List<Integer> hit = new ArrayList<>();
            for (int i = 0; i < P.cells.size(); i++) {
                if (i == index) continue;
                int[] o = P.cells.get(i);
                if (col < o[0] + o[2] && o[0] < col + me[2] && row < o[1] + o[3] && o[1] < row + me[3]) hit.add(i);
            }
            java.util.Map<String, int[]> m = freezeLayout(P);
            String myKey = P.keys.get(index);
            if (hit.size() == 1) {
                int h0 = hit.get(0);
                int[] o = P.cells.get(h0);
                if (o[2] == me[2] && o[3] == me[3]) {
                    m.put(P.keys.get(h0), new int[]{me[0], me[1]});
                    m.put(myKey, new int[]{o[0], o[1]});
                    savePos(m);
                    if (getWidth() > 0) build(getWidth());
                    return true;
                }
            }
            for (int h0 : hit) if (P.kinds.get(h0) != 0) return false;
            boolean[][] occ = new boolean[40][4];
            for (int i = 0; i < P.cells.size(); i++) {
                if (i == index || hit.contains(i)) continue;
                int[] o = P.cells.get(i);
                markCells(occ, o[0], o[1], o[2], o[3]);
            }
            if (!cellsFree(occ, col, row, me[2], me[3])) return false;
            markCells(occ, col, row, me[2], me[3]);
            m.put(myKey, new int[]{col, row});
            for (int h0 : hit) {
                int[] o = P.cells.get(h0);
                boolean placed = false;
                for (int r = 0; r + o[3] <= occ.length && !placed; r++) {
                    for (int cI = 0; cI + o[2] <= 4 && !placed; cI++) {
                        if (cellsFree(occ, cI, r, o[2], o[3])) { markCells(occ, cI, r, o[2], o[3]); m.put(P.keys.get(h0), new int[]{cI, r}); placed = true; }
                    }
                }
                if (!placed) return false;
            }
            savePos(m);
            if (getWidth() > 0) build(getWidth());
            return true;
        }

        void applySize(PageData P, int index, int nw, int nh) {
            int[] me = P.cells.get(index);
            java.util.Map<String, int[]> m = freezeLayout(P);
            String sp = P.keys.get(index);
            boolean[][] occ = new boolean[40][4];
            for (int i = 0; i < P.cells.size(); i++) {
                if (i == index) continue;
                int[] o = P.cells.get(i);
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

        /** Lays out one page's widgets and tiles on the free-cell grid; returns the number of rows used. */
        int buildGrid(final PageData P, FrameLayout grid, List<Object> poolPage, boolean widgets, final Object[] q, List<Object> allTiles,
                      int blockFill, int M, int step, int cell, int G, int rowH, int baseY, float d) {
            final Context c = getContext();
            P.keys.clear(); P.kinds.clear(); P.tiles.clear(); P.pos.clear();
            if (widgets) {
                String[] wk = {"w:block", "w:media", "w:bright", "w:volume"};
                for (int i = 0; i < 4; i++) {
                    if (i == 0 && layoutPrefs().getInt("block_off", 0) == 1) continue;
                    P.keys.add(wk[i]); P.kinds.add(i + 1); P.tiles.add(null);
                }
            }
            for (Object t : poolPage) { P.keys.add(specOf(t)); P.kinds.add(0); P.tiles.add(t); }
            for (String pkg : appPkgs()) if (pageOf("app:" + pkg) == (P == pd[1] ? 1 : 0)) { P.keys.add("app:" + pkg); P.kinds.add(5); P.tiles.add(null); }
            final boolean[][] occ = new boolean[40][4];
            P.cells = layoutCells(P, occ);
            final boolean tapOpens = layoutPrefs().getInt("block_tap", 0) == 0;
            int usedRows = 0;
            for (int idx = 0; idx < P.keys.size(); idx++) {
                int[] cc = P.cells.get(idx);
                int tx = M + cc[0] * step, ty = baseY + cc[1] * rowH;
                int wTile = cc[2] * cell + (cc[2] - 1) * G;
                int hTile = cc[3] == 1 ? cell : cc[3] * rowH - G;
                P.pos.add(new int[]{tx, ty, wTile, hTile, cc[0], cc[1], cc[2], cc[3]});
                usedRows = Math.max(usedRows, cc[1] + cc[3]);
                int kind = P.kinds.get(idx);
                if (kind == 5) { buildAppTile(P, grid, idx, tx, ty, cell, c); continue; }
                if (kind == 0) {
                    TileBtn b0 = addTileSized(grid, P.tiles.get(idx), tx, ty, cell, wTile, hTile, true, c);
                    if (editing) setupEdit(P, grid, b0, idx);
                    continue;
                }
                Group g = new Group(c);
                grid.addView(g, lp(tx, ty, wTile, hTile));
                if (kind == 1) {
                    blockGroup = g;
                    GlassView block = new GlassView(c, blockFill, Math.round(30 * d));
                    g.addView(block, new FrameLayout.LayoutParams(-1, -1));
                    final boolean[] held = {false};
                    final float[] at = new float[2];
                    final Runnable hold = () -> { held[0] = true; try { HoldMenu.performHaptic(block); } catch (Throwable ignore) { } HoldMenu.openConn(this, block); };
                    block.setOnTouchListener((v, e) -> {
                        int a = e.getActionMasked();
                        if (a == MotionEvent.ACTION_DOWN) { held[0] = false; at[0] = e.getRawX(); at[1] = e.getRawY(); main.postDelayed(hold, HoldMenu.holdMs); }
                        else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL || Math.abs(e.getRawX() - at[0]) > 24 || Math.abs(e.getRawY() - at[1]) > 24) main.removeCallbacks(hold);
                        return false;
                    });
                    block.setOnClickListener(v -> { if (!held[0]) HoldMenu.openConn(this, block); });
                    float halfMin = Math.min(wTile / 2f, hTile / 2f);
                    int hw = wTile / 2, hh = hTile / 2;
                    for (int i = 0; i < BLOCK_SLOTS; i++) {
                        if (q[i] == null) continue;
                        int qd, qx, qy;
                        if (i < 3) {   // airplane, quick share, and the big Wi-Fi circle (bottom-left)
                            qd = Math.round(halfMin * 0.74f);
                            int[] cx = {0, hw, 0}, cy = {0, 0, hh};
                            qx = cx[i] + (hw - qd) / 2; qy = cy[i] + (hh - qd) / 2;
                        } else {       // centered 2x2 mini cluster in the bottom-right quarter
                            qd = Math.round(halfMin * 0.36f);
                            int clusterGap = Math.round(halfMin * 0.07f);
                            int groupW = 2 * qd + clusterGap;
                            int offsetX = Math.max(0, (hw - groupW) / 2);
                            int offsetY = Math.max(0, (hh - groupW) / 2);
                            int k = i - 3;
                            qx = hw + offsetX + (k % 2) * (qd + clusterGap);
                            qy = hh + offsetY + (k / 2) * (qd + clusterGap);
                        }
                        TileBtn qb = addTile(g, q[i], qx, qy, qd, false, c);
                        qb.solid = true;
                        qb.bg.flat = true;   // circles inside the block are flat, like the reference
                        qb.onLong = new Runnable() { @Override public void run() { HoldMenu.openConn(CC.this, blockGroup); } };
                    }
                } else if (kind == 2) {
                    try {
                        Media m = new Media(c, wTile, hTile);
                        g.addView(m, new FrameLayout.LayoutParams(-1, -1));
                        media = m;
                    } catch (Throwable mt) { Hook.log("media init failed, tiles continue without it: " + mt); }
                } else if (kind == 3) {
                    bright = new Slider(c, false);
                    g.addView(bright, new FrameLayout.LayoutParams(-1, -1));
                } else {
                    vol = new Slider(c, true);
                    g.addView(vol, new FrameLayout.LayoutParams(-1, -1));
                }
                if (editing) setupWidgetEdit(P, g, idx);
                if (editing && (kind == 1 || kind == 2)) {
                    final int at0 = idx, wide = wTile > hTile * 3 / 2 ? 2 : 4;
                    TextView badge = new TextView(c);
                    badge.setText(kind == 1 ? "\u2212" : "\u2194"); badge.setTextColor(Color.WHITE); badge.setTextSize(16);
                    badge.setGravity(Gravity.CENTER);
                    badge.setBackground(new GlassBg(0x99000000, -1));
                    badge.setContentDescription(kind == 1 ? "Remove connectivity block" : "Resize music player");
                    if (kind == 1) badge.setOnClickListener(v -> { layoutPrefs().edit().putInt("block_off", 1).apply(); build(getWidth()); });
                    else badge.setOnClickListener(v -> applySize(P, at0, wide, 2));
                    grid.addView(badge, lp(kind == 1 ? tx - dp(c, 4) : tx + wTile - dp(c, 24), kind == 1 ? ty - dp(c, 4) : ty + hTile - dp(c, 24), dp(c, 28), dp(c, 28)));
                }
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
            return usedRows;
        }

        void setupEdit(final PageData P, final FrameLayout grid, final TileBtn b, final int index) {
            final Context c = getContext();
            b.editMode = true;
            wobble(b);
            final int[] pp = P.pos.get(index);
            final int x = pp[0], y = pp[1], wT = pp[2], hT = pp[3];
            final String spec = P.keys.get(index);
            TextView badge = new TextView(c);
            badge.setText("\u2212"); badge.setTextColor(Color.WHITE); badge.setTextSize(16);
            badge.setTypeface(Fonts.semi(c)); badge.setGravity(Gravity.CENTER);
            badge.setBackground(new GlassBg(0x47FFFFFF, -1));
            badge.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    savePos(freezeLayout(P));
                    removePos(spec);
                    if (layoutPrefs().getInt("block_off", 0) == 1) layoutPrefs().edit().putString("block_gone", layoutPrefs().getString("block_gone", "") + "|" + spec).apply();
                    java.util.Set<String> vs = visibleSpecs(readTiles());
                    vs.remove(spec);
                    saveVisible(vs);
                }
            });
            grid.addView(badge, lp(x - dp(c, 4), y - dp(c, 4), dp(c, 24), dp(c, 24)));

            final int curPage = P == pd[1] ? 1 : 0;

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
                    int w2 = Math.max(1, Math.min(4 - pp[4], pp[6] + Math.round(dx / (float) gStep)));
                    int h2 = Math.max(1, Math.min(3, pp[7] + Math.round(dy / (float) gRowH)));
                    android.view.ViewGroup.LayoutParams lp0 = b.getLayoutParams();
                    if (a == MotionEvent.ACTION_MOVE) {
                        if (w2 != nw || h2 != nh) {
                            nw = w2; nh = h2;
                            lp0.width = nw * gCell + (nw - 1) * gGap;
                            lp0.height = nh == 1 ? gCell : nh * gRowH - gGap;
                            b.setLayoutParams(lp0);
                            hd.setTranslationX(lp0.width - wT);
                            hd.setTranslationY(lp0.height - hT);
                            if (b.labelView != null) b.labelView.setAlpha(0.3f);
                        }
                        return true;
                    }
                    if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                        if (a == MotionEvent.ACTION_UP && (nw != pp[6] || nh != pp[7])) applySize(P, index, nw, nh);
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
                        boolean moved = a == MotionEvent.ACTION_UP && Math.abs(dx) + Math.abs(dy) > dp(c, 12) && moveTo(P, index, tcol, trow);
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

        /** Edit mode for the connectivity block, media card and sliders: drag the whole widget; tap a block slot to swap its tile. */
        void setupWidgetEdit(final PageData P, final Group g, final int index) {
            final Context c = getContext();
            g.intercept = true;
            wobble(g);
            final int[] pp = P.pos.get(index);
            final int kind = P.kinds.get(index);
            final float[] down = new float[2];
            g.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) {
                    int a = e.getActionMasked();
                    if (a == MotionEvent.ACTION_DOWN) {
                        down[0] = e.getRawX(); down[1] = e.getRawY();
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        v.bringToFront();
                        v.animate().cancel();
                        v.animate().scaleX(1.03f).scaleY(1.03f).setDuration(120L).start();
                        return true;
                    }
                    float dx = e.getRawX() - down[0], dy = e.getRawY() - down[1];
                    if (a == MotionEvent.ACTION_MOVE) { v.setTranslationX(dx); v.setTranslationY(dy); return true; }
                    if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                        boolean moved = false;
                        if (a == MotionEvent.ACTION_UP && Math.abs(dx) + Math.abs(dy) > dp(c, 12)) {
                            int tcol = Math.max(0, Math.min(4 - pp[6], Math.round((pp[0] + dx - gM) / (float) gStep)));
                            int trow = Math.max(0, Math.min(38, Math.round((pp[1] + dy - gBaseY) / (float) gRowH)));
                            moved = moveTo(P, index, tcol, trow);
                        } else if (a == MotionEvent.ACTION_UP && kind == 1) {
                            int slot = blockSlotAt(e.getX(), e.getY(), pp[2], pp[3]);
                            showBlockSlotPicker(slot);
                        } else if (a == MotionEvent.ACTION_UP && kind == 5 && e.getX() < dp(c, 32) && e.getY() < dp(c, 32)) {
                            removeAppTile(P.keys.get(index).substring(4));
                        }
                        if (!moved) v.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(260L)
                                .setInterpolator(new Spring(0.55f, 12f)).start();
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

        // ------------------------------------------------------------ connectivity page, app tiles, open animation
        static String normalizeTileText(String value) {
            return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "");
        }

        static String tileSearchText(Object tile) {
            StringBuilder out = new StringBuilder(specOf(tile));
            try {
                Object state = XposedHelpers.callMethod(tile, "getState");
                if (state != null) {
                    for (String field : new String[]{"label", "secondaryLabel", "contentDescription"}) {
                        try {
                            Object value = XposedHelpers.getObjectField(state, field);
                            if (value != null) out.append(' ').append(value);
                        } catch (Throwable ignored) { }
                    }
                }
            } catch (Throwable ignored) { }
            return normalizeTileText(out.toString());
        }

        static boolean tileMatches(Object tile, String key) {
            String needle = normalizeTileText(key);
            return !needle.isEmpty() && tileSearchText(tile).contains(needle);
        }

        static Object findTile(List<Object> all, java.util.Set<Object> used, String... keys) {
            // Prefer stable internal specs; fall back to the displayed QS label for vendor-specific specs.
            for (String k : keys) for (Object t : all)
                if (!used.contains(t) && normalizeTileText(specOf(t)).contains(normalizeTileText(k))) { used.add(t); return t; }
            for (String k : keys) for (Object t : all)
                if (!used.contains(t) && tileMatches(t, k)) { used.add(t); return t; }
            return null;
        }

        void addConn(FrameLayout f, Object tile, int x, int y, int w, int h, boolean wide, Context c) {
            ConnCard cc = new ConnCard(c, cl, tile, wide, w, h);
            f.addView(cc, lp(x, y, w, h));
            connCards.add(cc);
        }

        static final String[][] CONN_DEF = {
                {"bt", "1", "bt", "bluetooth"}, {"hotspot", "1", "hotspot", "tether"},
                {"data", "2", "cell", "mobile", "data"}, {"airplane", "2", "airplane", "flight"},
                {"wifi", "2", "wifi", "wlan", "internet"}, {"quickshare", "2", "quickshare", "quick_share", "share"},
                {"vpn", "2", "vpn"}, {"nfc", "2", "nfc"}};

        void saveConn(List<String> order, java.util.Map<String, Boolean> wide, java.util.Set<String> hidden) {
            StringBuilder sb = new StringBuilder();
            for (String id : order) { if (sb.length() > 0) sb.append('|'); sb.append(id).append(':').append(Boolean.TRUE.equals(wide.get(id)) ? 2 : 1); }
            layoutPrefs().edit().putString("conn_order_v1", sb.toString()).putString("conn_hidden_v1", String.join("|", hidden)).apply();
            if (getWidth() > 0) build(getWidth());
        }

        View buildConnPage(final Context c, List<Object> allTiles, int M, int layoutW, int top, int headH, float d) {
            connCards.clear();
            ScrollView sv = new ScrollView(c);
            sv.setVerticalScrollBarEnabled(false);
            sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            final FrameLayout f = new FrameLayout(c);
            f.setClipChildren(false);
            int W = layoutW - 2 * M, gap = dp(c, 10), pillH = dp(c, 70), sq = (W - gap) / 2;
            java.util.Set<Object> used = new java.util.HashSet<>();
            final java.util.Map<String, Object> tl = new java.util.LinkedHashMap<>();
            for (String[] def : CONN_DEF) {
                Object t = findTile(allTiles, used, java.util.Arrays.copyOfRange(def, 2, def.length));
                if (t != null) tl.put(def[0], t);
            }
            final java.util.Set<String> hidden = new java.util.LinkedHashSet<>();
            for (String h0 : layoutPrefs().getString("conn_hidden_v1", "").split("\\|")) if (!h0.isEmpty()) hidden.add(h0);
            final List<String> order = new ArrayList<>();
            final java.util.Map<String, Boolean> wide = new java.util.HashMap<>();
            for (String e : layoutPrefs().getString("conn_order_v1", "").split("\\|")) {
                int i = e.indexOf(':');
                if (i <= 0) continue;
                String id = e.substring(0, i);
                if (tl.containsKey(id) && !hidden.contains(id) && !order.contains(id)) { order.add(id); wide.put(id, e.endsWith(":2")); }
            }
            for (String[] def : CONN_DEF) if (tl.containsKey(def[0]) && !hidden.contains(def[0]) && !order.contains(def[0])) { order.add(def[0]); wide.put(def[0], def[1].equals("2")); }

            final List<int[]> rects = new ArrayList<>();
            int y = top + headH + dp(c, 4), col = 0;
            for (String id : order) {
                if (Boolean.TRUE.equals(wide.get(id))) {
                    if (col == 1) { y += sq + gap; col = 0; }
                    rects.add(new int[]{M, y, W, pillH}); y += pillH + gap;
                } else {
                    rects.add(new int[]{M + col * (sq + gap), y, sq, sq});
                    if (col == 1) { y += sq + gap; col = 0; } else col = 1;
                }
            }
            if (col == 1) y += sq + gap;
            for (int i = 0; i < order.size(); i++) {
                final String id = order.get(i);
                final int[] r = rects.get(i);
                final boolean wd = Boolean.TRUE.equals(wide.get(id));
                final ConnCard cc = new ConnCard(c, cl, tl.get(id), wd, r[2], r[3]);
                f.addView(cc, lp(r[0], r[1], r[2], r[3]));
                connCards.add(cc);
                if (!editing) continue;
                final int idx = i;
                wobble(cc);
                cc.setOnClickListener(null); cc.setOnLongClickListener(null);
                cc.setOnTouchListener(new View.OnTouchListener() {
                    float sx, sy;
                    @Override public boolean onTouch(View v, MotionEvent e) {
                        int a = e.getActionMasked();
                        if (a == MotionEvent.ACTION_DOWN) { sx = e.getRawX(); sy = e.getRawY(); v.bringToFront(); if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true); return true; }
                        float dx = e.getRawX() - sx, dy = e.getRawY() - sy;
                        if (a == MotionEvent.ACTION_MOVE) { v.setTranslationX(dx); v.setTranslationY(dy); v.setScaleX(1.05f); v.setScaleY(1.05f); return true; }
                        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                            float cx = r[0] + r[2] / 2f + dx, cy = r[1] + r[3] / 2f + dy;
                            int target = -1;
                            for (int k = 0; k < rects.size(); k++) { int[] q = rects.get(k); if (k != idx && cx >= q[0] && cx <= q[0] + q[2] && cy >= q[1] && cy <= q[1] + q[3]) { target = k; break; } }
                            if (target >= 0) { order.remove(id); order.add(target, id); saveConn(order, wide, hidden); }
                            else { v.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(260L).setInterpolator(new Spring(0.5f, 12f)).start(); }
                        }
                        return true;
                    }
                });
                TextView rm = new TextView(c);
                rm.setText("\u2212"); rm.setTextColor(Color.WHITE); rm.setTextSize(16); rm.setTypeface(Fonts.semi(c)); rm.setGravity(Gravity.CENTER);
                rm.setBackground(new GlassBg(0x47FFFFFF, -1));
                rm.setOnClickListener(v -> { hidden.add(id); order.remove(id); saveConn(order, wide, hidden); });
                f.addView(rm, lp(r[0] - dp(c, 4), r[1] - dp(c, 4), dp(c, 24), dp(c, 24)));
                TextView rs = new TextView(c);
                rs.setText(wd ? "\u21e5" : "\u2194"); rs.setTextColor(Color.WHITE); rs.setTextSize(13); rs.setTypeface(Fonts.semi(c)); rs.setGravity(Gravity.CENTER);
                rs.setBackground(new GlassBg(0x47FFFFFF, -1));
                rs.setOnClickListener(v -> { wide.put(id, !wd); saveConn(order, wide, hidden); });
                f.addView(rs, lp(r[0] + r[2] - dp(c, 20), r[1] - dp(c, 4), dp(c, 24), dp(c, 24)));
            }
            if (editing && !hidden.isEmpty()) {
                TextView add = new TextView(c);
                add.setText("+  Add (" + hidden.size() + ")"); add.setTextColor(Color.WHITE); add.setTextSize(15); add.setTypeface(Fonts.semi(c)); add.setGravity(Gravity.CENTER);
                add.setBackground(new GlassBg(0x38FFFFFF, -1));
                add.setOnClickListener(v -> {
                    LinearLayout lc = new LinearLayout(c);
                    lc.setOrientation(LinearLayout.VERTICAL);
                    for (final String hid : new ArrayList<>(hidden)) {
                        Object t = tl.get(hid);
                        if (t == null) continue;
                        lc.addView(previewRow(specOf(t), displayName(t), "Connectivity page", "Add", new Runnable() {
                            @Override public void run() { hidden.remove(hid); if (!order.contains(hid)) order.add(hid); closePage(); saveConn(order, wide, hidden); }
                        }));
                    }
                    showPage(new SheetView(c, this, "Add to connectivity", lc, 0.6f));
                });
                f.addView(add, lp(M, y, W, dp(c, 52)));
                y += dp(c, 64);
            }
            sv.addView(f, new FrameLayout.LayoutParams(layoutW, y + dp(c, 120), Gravity.TOP | Gravity.CENTER_HORIZONTAL));
            return sv;
        }

        List<String> appPkgs() {
            List<String> out = new ArrayList<>();
            for (String e : layoutPrefs().getString("app_tiles_v1", "").split("\\|")) if (!e.isEmpty()) out.add(e);
            return out;
        }

        void saveApps(List<String> l) { layoutPrefs().edit().putString("app_tiles_v1", String.join("|", l)).apply(); }

        void addAppTile(String pkg, int page) {
            List<String> l = appPkgs();
            if (!l.contains(pkg)) l.add(pkg);
            saveApps(l);
            setPageOf("app:" + pkg, page);
            if (getWidth() > 0) build(getWidth());
        }

        void removeAppTile(String pkg) {
            List<String> l = appPkgs();
            l.remove(pkg);
            saveApps(l);
            removePos("app:" + pkg);
            setPageOf("app:" + pkg, 0);
            if (getWidth() > 0) build(getWidth());
        }

        void launchApp(String pkg) {
            try {
                Intent i = getContext().getPackageManager().getLaunchIntentForPackage(pkg);
                if (i != null) { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(i); }
            } catch (Throwable t) { Hook.log("launch " + pkg + ": " + t); }
        }

        List<String[]> launchableApps() {
            List<String[]> out = new ArrayList<>();
            try {
                android.content.pm.PackageManager pm = getContext().getPackageManager();
                java.util.Set<String> have = new java.util.HashSet<>(appPkgs());
                java.util.Set<String> seen = new java.util.HashSet<>();
                Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
                    String pkg = ri.activityInfo.packageName;
                    if (have.contains(pkg) || !seen.add(pkg)) continue;
                    out.add(new String[]{pkg, String.valueOf(ri.loadLabel(pm))});
                }
                java.util.Collections.sort(out, (x, y) -> x[1].compareToIgnoreCase(y[1]));
            } catch (Throwable t) { Hook.log("apps: " + t); }
            return out;
        }

        void buildAppTile(PageData P, FrameLayout grid, int idx, int tx, int ty, int cell, Context c) {
            final String pkg = P.keys.get(idx).substring(4);
            final Group g = new Group(c);
            g.setClipChildren(false);
            grid.addView(g, lp(tx, ty, cell, cell + dp(c, 22)));
            FrameLayout disc = new FrameLayout(c);
            disc.setBackground(new GlassBg(0x16FFFFFF, -1));
            ImageView iv = new ImageView(c);
            String label = pkg;
            try {
                android.content.pm.PackageManager pm = c.getPackageManager();
                iv.setImageDrawable(pm.getApplicationIcon(pkg));
                label = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
            } catch (Throwable ignore) { }
            int ip = Math.round(cell * 0.2f);
            disc.addView(iv, new FrameLayout.LayoutParams(cell - 2 * ip, cell - 2 * ip, Gravity.CENTER));
            g.addView(disc, new FrameLayout.LayoutParams(cell, cell));
            TextView tv = new TextView(c);
            tv.setText(label); tv.setTextColor(0xBFFFFFFF); tv.setTextSize(11); tv.setTypeface(Fonts.medium(c));
            tv.setGravity(Gravity.CENTER_HORIZONTAL); tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
            FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(cell + dp(c, 8), dp(c, 20));
            tl.topMargin = cell + dp(c, 3); tl.leftMargin = -dp(c, 4);
            g.addView(tv, tl);
            g.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { if (!editing) launchApp(pkg); } });
            if (editing) {
                TextView badge = new TextView(c);
                badge.setText("\u2212"); badge.setTextColor(Color.WHITE); badge.setTextSize(16);
                badge.setTypeface(Fonts.semi(c)); badge.setGravity(Gravity.CENTER);
                badge.setBackground(new GlassBg(0x47FFFFFF, -1));
                g.addView(badge, new FrameLayout.LayoutParams(dp(c, 24), dp(c, 24)));
                setupWidgetEdit(P, g, idx);
            }
        }

        /** Controls fly in from the pull corner, row after row, and settle with a spring. */
        void playOpen() {
            try {
                closing = false;
                openingUntil = android.os.SystemClock.uptimeMillis() + 700L;
                if (editing || gridRef == null || layoutPrefs().getInt("open_anim", 1) == 0) return;
                float d = getContext().getResources().getDisplayMetrics().density;
                for (int i = 0; i < gridRef.getChildCount(); i++) {
                    View v = gridRef.getChildAt(i);
                    int row = Math.max(0, (v.getTop() - gBaseY) / Math.max(1, gRowH));
                    long delay = row * 26L + Math.max(0, v.getLeft() / Math.max(1, gStep)) * 8L;
                    v.animate().cancel();
                    v.setAlpha(0f); v.setScaleX(0.78f); v.setScaleY(0.78f); v.setTranslationX(0f); v.setTranslationY(-(34 + row * 16) * d);
                    v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setStartDelay(delay).setDuration(520L)
                            .setInterpolator(new Spring(0.68f, 13f)).start();
                }
            } catch (Throwable ignore) { }
        }

        boolean closing;
        long openingUntil;

        /** While the shade is being closed, controls shrink and lift away row by row, following the finger. */
        void closeMotion(float open) {
            if (editing || gridRef == null || layoutPrefs().getInt("open_anim", 1) == 0) return;
            float p = 1f - open;
            float d = getContext().getResources().getDisplayMetrics().density;
            for (int i = 0; i < gridRef.getChildCount(); i++) {
                View v = gridRef.getChildAt(i);
                int row = Math.max(0, (v.getTop() - gBaseY) / Math.max(1, gRowH));
                // the opening animation played backwards: lower rows start leaving first, each row a little later than the last
                float pr = Math.max(0f, Math.min(1f, p * 1.4f - row * 0.07f));
                pr = pr * pr * (3f - 2f * pr);
                v.animate().cancel();
                v.setAlpha(1f - 0.9f * pr);
                float sc = 1f - 0.22f * pr;
                v.setScaleX(sc); v.setScaleY(sc);
                v.setTranslationY(-pr * (34 + row * 16) * d);
            }
        }

        // ------------------------------------------------------------ sheets (settings, add tiles, block slot)
        View previewRow(final String spec, String name, String sub, String actionLabel, final Runnable action) {
            final Context c = getContext();
            LinearLayout row = new LinearLayout(c);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(c, 8), 0, dp(c, 8));
            FrameLayout pv = new FrameLayout(c);
            pv.setBackground(new GlassBg(0x1EFFFFFF, -1));
            if (spec.startsWith("custom(") && spec.indexOf('/') > 7) {
                final String pkg = spec.substring(7, spec.indexOf('/'));
                final ImageView iv = new ImageView(c);
                pv.addView(iv, new FrameLayout.LayoutParams(dp(c, 32), dp(c, 32), Gravity.CENTER));
                LazyRows.IO.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            final Drawable icon = c.getPackageManager().getApplicationIcon(pkg);
                            LazyRows.MAIN.post(new Runnable() { @Override public void run() { iv.setImageDrawable(icon); } });
                        } catch (Throwable ignore) { }
                    }
                });
            }
            if (pv.getChildCount() == 0) {
                String n = Icons.nameFor(spec + " " + name.toLowerCase(Locale.ROOT));
                String nm = n == null ? "layout-grid" : n;
                pv.addView(new Icons.V(c, nm, Icons.colorFor(nm)), new FrameLayout.LayoutParams(dp(c, 34), dp(c, 34), Gravity.CENTER));
            }
            row.addView(pv, new LinearLayout.LayoutParams(dp(c, 52), dp(c, 52)));
            LinearLayout txt = new LinearLayout(c);
            txt.setOrientation(LinearLayout.VERTICAL);
            TextView nt = new TextView(c);
            nt.setText(name); nt.setTextColor(Color.WHITE); nt.setTextSize(16); nt.setTypeface(Fonts.medium(c));
            nt.setSingleLine(true); nt.setEllipsize(TextUtils.TruncateAt.END);
            txt.addView(nt);
            if (sub != null && !sub.isEmpty()) {
                TextView st = new TextView(c);
                st.setText(sub); st.setTextColor(0x99FFFFFF); st.setTextSize(12);
                txt.addView(st);
            }
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, -2, 1f);
            tl.leftMargin = dp(c, 12);
            row.addView(txt, tl);
            final TextView btn = new TextView(c);
            btn.setText(actionLabel); btn.setTextColor(0xFF1C1C1E); btn.setTextSize(13); btn.setTypeface(Fonts.semi(c));
            btn.setGravity(Gravity.CENTER);
            btn.setBackground(new GlassBg(0xF2FFFFFF, -1));
            btn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    action.run();
                    btn.setText("\u2713"); btn.setEnabled(false); btn.setAlpha(0.5f);
                }
            });
            row.addView(btn, new LinearLayout.LayoutParams(dp(c, 72), dp(c, 34)));
            return row;
        }

        void showAddSheet() {
            try {
                final Context c = getContext();
                final List<Object> tiles = lastTiles;
                final java.util.Set<String> vis = visibleSpecs(tiles);
                final int addPage = pager != null && pager.curPage() == 3 ? 1 : 0;
                final LinearLayout col = new LinearLayout(c);
                col.setOrientation(LinearLayout.VERTICAL);
                final List<Supplier<View>> items = new ArrayList<>();
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (Object t : tiles) {
                    final String sp = specOf(t);
                    if (vis.contains(sp) || isStockFake(sp) || !seen.add(sp)) continue;
                    if (items.isEmpty()) items.add(() -> Ui.header(c, "Removed from your layout"));
                    final String name = displayName(t);
                    items.add(() -> previewRow(sp, name, "Hidden", "Add", () -> { vis.add(sp); setPageOf(sp, addPage); saveVisible(vis); }));
                }
                final TextView loading = new TextView(c);
                loading.setText("Loading\u2026");
                loading.setTextColor(0xB3FFFFFF); loading.setTextSize(15);
                loading.setPadding(0, dp(c, 24), 0, dp(c, 24));
                col.addView(loading);
                final java.util.Set<String> have = new java.util.HashSet<>();
                for (Object t : readTiles()) have.add(specOf(t));
                showPage(new SheetView(c, this, "Add tiles", col, 0.8f));
                LazyRows.IO.execute(() -> {
                    final List<String[]> avail = availableSpecs(have);
                    final List<String[]> apps = launchableApps();
                    // let the fly-in finish before building rows
                    main.postDelayed(() -> {
                        try {
                            col.removeView(loading);
                            if (!avail.isEmpty()) items.add(() -> Ui.header(c, "New tiles"));
                            for (final String[] a : avail) {
                                items.add(() -> previewRow(a[0], a[1], a[0].startsWith("custom(") ? "App tile" : "System tile", "Add", () -> {
                                    hostAdd(a[0]);
                                    vis.add(a[0]);
                                    setPageOf(a[0], addPage);
                                    saveVisible(vis);
                                    main.postDelayed(rebuildRun, 900L);
                                    main.postDelayed(rebuildRun, 2200L);
                                }));
                            }
                            if (!apps.isEmpty()) items.add(() -> Ui.header(c, "Apps (shortcut tiles)"));
                            for (final String[] a : apps) {
                                items.add(() -> previewRow("custom(" + a[0] + "/app)", a[1], "Opens the app", "Add", () -> addAppTile(a[0], addPage)));
                            }
                            if (items.isEmpty()) {
                                loading.setText("Every tile your phone offers is already on your Control Center.");
                                col.addView(loading);
                            } else LazyRows.onScroll(col, items, 12);
                        } catch (Throwable t) { Hook.log("add sheet fill: " + t); }
                    }, 300L);
                });
            } catch (Throwable t) { Hook.log("add sheet: " + t); }
        }

        void showBlockSlotPicker(final int slot) {
            try {
                final Context c = getContext();
                LinearLayout col = new LinearLayout(c);
                col.setOrientation(LinearLayout.VERTICAL);
                col.addView(previewRow("", "Automatic", "Default tile for this slot", "Use", new Runnable() {
                    @Override public void run() { setBlockSlot(slot, ""); }
                }));
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (Object t : lastTiles) {
                    final String sp = specOf(t);
                    if (isStockFake(sp) || !seen.add(sp)) continue;
                    col.addView(previewRow(sp, displayName(t), "", "Use", new Runnable() {
                        @Override public void run() { setBlockSlot(slot, sp); }
                    }));
                }
                showPage(new SheetView(c, this, "Connectivity slot", col, 0.72f));
            } catch (Throwable t) { Hook.log("slot picker: " + t); }
        }

        void setBlockSlot(int slot, String spec) {
            String[] cur = layoutPrefs().getString("conn_slots_v2", "").split("\\|", -1);
            String[] next = new String[BLOCK_SLOTS];
            for (int i = 0; i < BLOCK_SLOTS; i++) next[i] = i < cur.length ? cur[i] : "";
            next[slot] = spec;
            layoutPrefs().edit().putString("conn_slots_v2", String.join("|", next)).apply();
            closePage();
            main.postDelayed(rebuildRun, 320L);
        }

        void showSettingsSheet() {
            try {
                final Context c = getContext();
                final android.content.SharedPreferences pf = layoutPrefs();
                LinearLayout col = new LinearLayout(c);
                col.setOrientation(LinearLayout.VERTICAL);
                final List<Supplier<View>> items = new ArrayList<>();
                final LinearLayout colRef = col;
                // v4.8.0: grouped by what they change; the duplicate "Background blur" and the two conflicting corner options are gone
                items.add(() -> Ui.header(c, "Preset"));
                items.add(() -> Ui.segmented(c, "Effects preset (Smooth = highest FPS)", new String[]{"Smooth", "Balanced", "Max glass"}, pf.getInt("preset", 1), i -> {
                    android.content.SharedPreferences.Editor ed = pf.edit().putInt("preset", i).putInt("real_blur", 0);
                    if (i == 0) ed.putInt("blur_quality", 0).putInt("tile_blur", 0).putInt("refraction", 0).putInt("bg_blur", 40);
                    else if (i == 1) ed.putInt("blur_quality", 0).putInt("tile_blur", 0).putInt("refraction", 1).putInt("bg_blur", 50);
                    else ed.putInt("blur_quality", 1).putInt("tile_blur", 1).putInt("refraction", 1).putInt("bg_blur", 60);
                    ed.apply();
                    HoldMenu.load(pf);
                    Glassify.blur = pf.getInt("tile_blur", 1) != 0;
                    if (getWidth() > 0) build(getWidth());
                }));
                items.add(() -> Ui.segmented(c, "Auto performance (drops to Fast if laggy)", new String[]{"Off", "On"}, pf.getInt("auto_perf", 1), i -> { pf.edit().putInt("auto_perf", i).apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.segmented(c, "FPS counter", new String[]{"Off", "On"}, pf.getInt("fps_meter", 0), i -> { pf.edit().putInt("fps_meter", i).apply(); if (getWidth() > 0) build(getWidth()); }));

                items.add(() -> Ui.header(c, "Look"));
                items.add(() -> Ui.colors(c, "Accent color", new int[]{0, 0xFF0A84FF, 0xFF30D158, 0xFFFF9F0A, 0xFFFF453A, 0xFFBF5AF2, 0xFF64D2FF}, pf.getInt("accent_override", 0), i -> { pf.edit().putInt("accent_override", i).apply(); refreshAll(); }));
                items.add(() -> Ui.segmented(c, "Active tile style", new String[]{"Colored icon", "Solid tile"}, pf.getInt("active_style", 0), i -> { pf.edit().putInt("active_style", i).apply(); refreshAll(); }));
                items.add(() -> Ui.segmented(c, "Corner style", new String[]{"Squircle", "Round"}, pf.getInt("corner_style", 1) == 1 ? 0 : 1, i -> {
                    pf.edit().putInt("corner_style", i == 0 ? 1 : 0).putInt("corner_lvl", i).apply();
                    HoldMenu.load(pf);
                    if (getWidth() > 0) build(getWidth());
                }));
                items.add(() -> Ui.segmented(c, "Font (Custom = Download/cc-font.ttf)", new String[]{"Inter", "System", "Custom"}, pf.getInt("font_mode", 0), i -> { pf.edit().putInt("font_mode", i).apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.segmented(c, "Status bar strip", new String[]{"Off", "On"}, pf.getInt("status_strip", 1), i -> { pf.edit().putInt("status_strip", i).apply(); if (getWidth() > 0) build(getWidth()); }));

                items.add(() -> Ui.header(c, "Glass and blur"));
                items.add(() -> Ui.seek(c, "Background blur (%)", 0, 100, pf.getInt("bg_blur", 60), i -> { pf.edit().putInt("bg_blur", i).apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.segmented(c, "Blur behind menus (frozen snapshot, no lag)", new String[]{"Off", "On"}, pf.getInt("snap_on", 1), i -> { pf.edit().putInt("snap_on", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.seek(c, "Behind-menu blur (%)", 0, 100, pf.getInt("snap_blur", 50), i -> { pf.edit().putInt("snap_blur", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.segmented(c, "Tile frost (no FPS cost)", new String[]{"Off", "On"}, pf.getInt("tile_blur", 1), i -> { pf.edit().putInt("tile_blur", i).apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.segmented(c, "Edge refraction", new String[]{"Off", "Subtle", "Strong"}, pf.getInt("refraction", 1), i -> { pf.edit().putInt("refraction", i).apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.segmented(c, "Contour glow", new String[]{"Off", "Soft", "Bright"}, pf.getInt("glow_level", 2), i -> { pf.edit().putInt("glow_level", i).apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.segmented(c, "Connectivity block glass", new String[]{"Light", "Normal", "Strong"}, pf.getInt("block_glass", 1), i -> { pf.edit().putInt("block_glass", i).apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.segmented(c, "Blur quality (Fast = smoothest)", new String[]{"Fast", "Quality"}, pf.getInt("blur_quality", 0), i -> { pf.edit().putInt("blur_quality", i).apply(); HoldMenu.load(pf); if (getWidth() > 0) build(getWidth()); }));

                items.add(() -> Ui.header(c, "Motion"));
                items.add(() -> Ui.segmented(c, "Animation amount", new String[]{"Off", "Subtle", "Bouncy"}, pf.getInt("anim_level", 2), i -> pf.edit().putInt("anim_level", i).apply()));
                items.add(() -> Ui.segmented(c, "Animation feel", new String[]{"Snappy", "Smooth", "Bouncy"}, pf.getInt("feel", 1), i -> { pf.edit().putInt("feel", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.segmented(c, "Menu spring", new String[]{"Soft", "Normal", "Snappy"}, pf.getInt("spring_lvl", 1), i -> { pf.edit().putInt("spring_lvl", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.segmented(c, "Menus open", new String[]{"Slide up", "Fly from touch"}, pf.getInt("fly_open", 1), i -> { pf.edit().putInt("fly_open", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.segmented(c, "Page switch from the bar", new String[]{"Vertical", "Fly in"}, pf.getInt("rail_fly", 1), i -> { pf.edit().putInt("rail_fly", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.segmented(c, "iOS open animation", new String[]{"Off", "On"}, pf.getInt("open_anim", 1), i -> pf.edit().putInt("open_anim", i).apply()));
                items.add(() -> Ui.seek(c, "Background zoom (%)", 0, 15, pf.getInt("bg_zoom_v2", 0), i -> { pf.edit().putInt("bg_zoom_v2", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.segmented(c, "Glass glint", new String[]{"Off", "On"}, pf.getInt("glint", 1), i -> { pf.edit().putInt("glint", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.segmented(c, "Tilt on page switch", new String[]{"Off", "On"}, pf.getInt("tilt_page", 1), i -> { pf.edit().putInt("tilt_page", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.seek(c, "Tilt angle (\u00b0)", 0, 25, pf.getInt("tilt_deg", Tilt.DEFAULT_DEG), i -> { pf.edit().putInt("tilt_deg", i).apply(); HoldMenu.load(pf); Tilt.preview(colRef); }));
                items.add(() -> Ui.button(c, "Reset tilt angle (12\u00b0)", () -> { pf.edit().putInt("tilt_deg", Tilt.DEFAULT_DEG).apply(); HoldMenu.load(pf); Tilt.preview(colRef); }));
                items.add(() -> Ui.segmented(c, "Parallax (moves with your phone)", new String[]{"Off", "On"}, pf.getInt("parallax", 0), i -> { pf.edit().putInt("parallax", i).apply(); HoldMenu.load(pf); if (pager != null) pager.startPar(); }));

                items.add(() -> Ui.header(c, "Touch"));
                items.add(() -> Ui.segmented(c, "Hold time", new String[]{"Fast", "Normal", "Slow"}, pf.getInt("hold_lvl", 1), i -> { pf.edit().putInt("hold_lvl", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.segmented(c, "Haptic feedback", new String[]{"Off", "On"}, pf.getInt("haptics", 1), i -> { pf.edit().putInt("haptics", i).apply(); HoldMenu.load(pf); }));
                items.add(() -> Ui.segmented(c, "Connectivity block", new String[]{"Show", "Hide"}, pf.getInt("block_off", 0), i -> { pf.edit().putInt("block_off", i).remove("block_gone").apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.segmented(c, "Tap on connectivity block", new String[]{"Open menu", "Toggle tile"}, pf.getInt("block_tap", 0), i -> { pf.edit().putInt("block_tap", i).apply(); if (getWidth() > 0) build(getWidth()); }));

                items.add(() -> Ui.header(c, "Layout"));
                items.add(() -> Ui.seek(c, "Tile size (dp)", 56, 80, pf.getInt("tile_unit_dp", REF_TILE_UNIT_DP), i -> { pf.edit().putInt("tile_unit_dp", i).apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.seek(c, "Spacing (dp)", 8, 24, pf.getInt("tile_gap_dp", REF_TILE_GAP_DP), i -> { pf.edit().putInt("tile_gap_dp", i).apply(); if (getWidth() > 0) build(getWidth()); }));
                items.add(() -> Ui.button(c, "Reset layout", () -> {
                    pf.edit().remove("tile_pos_v1").remove("tile_size_v2").remove(PREF_TILE_ORDER).remove("conn_slots_v2").apply();
                    if (getWidth() > 0) build(getWidth());
                }));
                items.add(() -> Ui.button(c, "Open Android settings", () -> {
                    try { c.startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
                    catch (Throwable t) { Hook.log("settings: " + t); }
                }));
                showPage(new SheetView(c, this, "Control Center", col, 0.82f));
                LazyRows.later(col, items, 9);
            } catch (Throwable t) { Hook.log("settings sheet: " + t); }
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
            f.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { showAddSheet(); } });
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
            java.util.Set<String> have = new java.util.HashSet<>();
            for (Object t : readTiles()) have.add(specOf(t));
            return availableSpecs(have);
        }

        List<String[]> availableSpecs(java.util.Set<String> have) {
            java.util.LinkedHashMap<String, String> out = new java.util.LinkedHashMap<>();
            try {
                Class<?> rs = Class.forName("com.android.systemui.R$string", false, cl);
                for (java.lang.reflect.Field f : rs.getFields()) {
                    if (!f.getName().contains("tiles")) continue;
                    try {
                        String list = getContext().getString(f.getInt(null));
                        for (String sp : list.split(",")) {
                            sp = sp.trim();
                            if (sp.isEmpty() || !sp.matches("[a-z][a-z0-9_]*") || have.contains(sp) || out.containsKey(sp)) continue;
                            out.put(sp, niceSpecName(sp));
                        }
                    } catch (Throwable ignore) { }
                }
            } catch (Throwable t) { Hook.log("available stock tiles: " + t); }
            try {
                Class<?> ra = Class.forName("com.android.systemui.R$array", false, cl);
                for (java.lang.reflect.Field f : ra.getFields()) {
                    if (!f.getName().contains("tile")) continue;
                    try {
                        for (String sp : getContext().getResources().getStringArray(f.getInt(null))) {
                            sp = sp.trim();
                            if (sp.isEmpty() || !sp.matches("[a-z][a-z0-9_]*") || have.contains(sp) || out.containsKey(sp)) continue;
                            out.put(sp, niceSpecName(sp));
                        }
                    } catch (Throwable ignore) { }
                }
            } catch (Throwable t) { Hook.log("available array tiles: " + t); }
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
                final String[] cur = layoutPrefs().getString("conn_slots_v2", "").split("\\|", -1);
                final String[] pos = {"Top left", "Top right", "Big circle", "Mini 1", "Mini 2", "Mini 3", "Mini 4"};
                final String[] glassNames = {"Light", "Normal", "Strong"};
                String[] items = new String[BLOCK_SLOTS + 2];
                for (int i = 0; i < BLOCK_SLOTS; i++) {
                    String sp = i < cur.length ? cur[i] : "";
                    String nm = "Automatic";
                    if (!sp.isEmpty()) { nm = niceSpecName(sp); for (Object t : tiles) if (specOf(t).equals(sp)) nm = displayName(t); }
                    items[i] = pos[i] + ": " + nm;
                }
                final int glass = Math.max(0, Math.min(2, layoutPrefs().getInt("block_glass", 1)));
                items[BLOCK_SLOTS] = "Glass: " + glassNames[glass];
                items[BLOCK_SLOTS + 1] = "Reset block";
                new Dlg(c).setTitle("Connectivity block")
                        .setItems(items, (dialog, which) -> {
                            if (which < BLOCK_SLOTS) pickBlockSlot(which, tiles);
                            else if (which == BLOCK_SLOTS) { layoutPrefs().edit().putInt("block_glass", (glass + 1) % 3).apply(); if (getWidth() > 0) build(getWidth()); }
                            else { layoutPrefs().edit().remove("conn_slots_v2").remove("block_glass").apply(); if (getWidth() > 0) build(getWidth()); }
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
                            String[] cur = layoutPrefs().getString("conn_slots_v2", "").split("\\|", -1);
                            String[] next = new String[BLOCK_SLOTS];
                            for (int i = 0; i < BLOCK_SLOTS; i++) next[i] = i < cur.length ? cur[i] : "";
                            next[slot] = specs.get(which);
                            layoutPrefs().edit().putString("conn_slots_v2", String.join("|", next)).apply();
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
            for (ConnCard cc : new ArrayList<>(connCards)) {
                try { Object st = XposedHelpers.callMethod(cc.tile, "getState"); if (st != null) cc.apply(st); } catch (Throwable ignore) { }
            }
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
            getViewTreeObserver().addOnPreDrawListener(glassFollow);
            getViewTreeObserver().addOnPreDrawListener(keepHidden);
        }

        @Override protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            try { getViewTreeObserver().removeOnPreDrawListener(keepHidden); } catch (Throwable ignore) { }
            try { getViewTreeObserver().removeOnPreDrawListener(glassFollow); } catch (Throwable ignore) { }
            main.removeCallbacks(retryRun);
            Dlg.dismissAll();
            setListening(false);
            if (media != null) media.stop();
            restoreNativeVisibility();
            ready = false;
            setTranslationX(0f); setTranslationY(0f); setScaleX(1f); setScaleY(1f); setRotation(0f); setRotationX(0f); setAlpha(1f);
        }

        final Runnable onTop = new Runnable() {
            @Override public void run() {
                if (!isAttachedToWindow() || !isShown()) return;
                bringToFront();
            }
        };

        final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!isAttachedToWindow() || !isShown()) return;
                try {
                    if (!editing) {
                        setListening(true);
                        refreshAll();
                        if (bright != null && !bright.dragging) bright.pull();
                        if (vol != null && !vol.dragging) vol.pull();
                        if (media != null && !media.polling) media.start();
                        for (TileBtn t : btns.values()) t.invalidate();
                    }
                } catch (Throwable t) { Hook.log("live tick: " + t); }
                main.postDelayed(this, 1000L);
            }
        };

        @Override public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            main.removeCallbacks(onTop);
            main.removeCallbacks(tick);
            if (visible) main.postDelayed(tick, 1000L);
            if (visible) main.post(onTop);
            try {
                if (visible) {
                    if (btns.isEmpty() && retries == 0) scheduleRetry();
                    setListening(true);
                    refreshAll();
                    if (bright != null) bright.pull();
                    if (vol != null) vol.pull();
                    if (media != null) media.start();
                    if (backdrop != null) backdrop.open();
                    playOpen();
                } else {
                    closePage();
                    curPageIdx = 0;
                    if (pager != null) pager.jumpTo(0);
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
            if (!out.isEmpty()) {
                boolean torch = false;
                for (Object t : out) if (specOf(t).contains("flash") || specOf(t).contains("torch")) torch = true;
                TorchTile own = torch ? null : TorchTile.get(getContext());
                if (own != null) {
                    TorchTile.changed = () -> { main.removeCallbacks(refreshRun); main.postDelayed(refreshRun, 30); };
                    out.add(own);
                }
            }
            return out;
        }

        static final int BLOCK_SLOTS = 7;

        static int blockSlotAt(float x, float y, float w, float h) {
            if (x < w / 2f) return y < h / 2f ? 0 : 2;
            if (y < h / 2f) return 1;
            return 3 + (x > w * 0.75f ? 1 : 0) + (y > h * 0.75f ? 2 : 0);
        }

        static Object take(List<Object> pool, String... keys) {
            // Internal spec first, visible label second (e.g. ColorOS Quick Share vendor specs).
            for (String k : keys)
                for (int i = 0; i < pool.size(); i++)
                    if (normalizeTileText(specOf(pool.get(i))).contains(normalizeTileText(k))) return pool.remove(i);
            for (String k : keys)
                for (int i = 0; i < pool.size(); i++)
                    if (tileMatches(pool.get(i), k)) return pool.remove(i);
            return null;
        }

        FrameLayout.LayoutParams lp(int x, int y, int w, int h) {
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
            p.leftMargin = x; p.topMargin = y; p.gravity = Gravity.TOP | Gravity.START;
            return p;
        }

        /** One-time switch to the reference layout. Everything stays editable afterwards. */
        void applyRedesign(List<Object> all) {
            StringBuilder pos = new StringBuilder("w:media:0:0|w:block:0:2|w:bright:2:2|w:volume:3:2");
            StringBuilder size = new StringBuilder("w:media:4x2");
            java.util.Set<Object> used = new java.util.HashSet<>();
            java.util.Set<String> shown = visibleSpecs(all);
            boolean filtered = layoutPrefs().contains(PREF_TILE_VISIBLE);
            String[][] items = {
                    {"0", "4", "2x1", "dnd", "zen", "disturb"}, {"2", "4", "2x1", "ringer", "mute", "ringmode"},
                    {"0", "5", "2x2", "rotat", "orient"}, {"2", "5", "2x1", "batterysaver", "powersav", "battery"},
                    {"2", "6", "1x1", "timer", "alarm", "clock"}, {"3", "6", "1x1", "cast", "mirror"},
                    {"0", "7", "1x1", "flash", "torch"}, {"1", "7", "1x1", "qr", "scan"},
                    {"2", "7", "1x1", "dark", "uinight"}};
            for (String[] it : items) {
                Object t = findTile(all, used, java.util.Arrays.copyOfRange(it, 3, it.length));
                if (t == null) continue;
                String spec = specOf(t).replace("|", "");
                pos.append('|').append(spec).append(':').append(it[0]).append(':').append(it[1]);
                if (!"1x1".equals(it[2])) size.append('|').append(spec).append(':').append(it[2]);
                shown.add(specOf(t));
            }
            String apps = layoutPrefs().getString("app_tiles_v1", "");
            try {
                getContext().getPackageManager().getPackageInfo("com.oplus.camera", 0);
                if (!apps.contains("com.oplus.camera")) apps = apps.isEmpty() ? "com.oplus.camera" : apps + "|com.oplus.camera";
                pos.append("|app:com.oplus.camera:3:7");
            } catch (Throwable ignore) { }
            SharedPreferences.Editor ed = layoutPrefs().edit();
            if (filtered) ed.putString(PREF_TILE_VISIBLE, String.join("|", shown));
            ed.putString("tile_pos_v1", pos.toString()).putString("tile_size_v2", size.toString())
                    .putString("app_tiles_v1", apps).remove("tile_page_v1").remove("conn_slots_v2")
                    .remove("conn_order_v1").remove("block_gone").putInt("block_off", 0)
                    .putInt("tile_unit_dp", 62).putInt("tile_gap_dp", 15)
                    .putInt("tile_blur", 0).putInt("refraction", 0).putInt("bg_blur", 60)
                    .putInt("mig_redesign", 1).commit();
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
                final View keepSheet = page instanceof SheetView ? page : null;
                setListening(false);
                builtW = w;
                snap = null; capturing = false;
                removeAllViews();
                btns.clear();
                extra.clear();
                cancelWobbles();
                if (keepSheet == null) dropPage();
                final Context c = getContext();
                Glow.level = layoutPrefs().getInt("glow_level", 2);
                if (layoutPrefs().getInt("mig_snap", 0) == 0) {
                    // v4.3.0: live blur is the cause of the lag; switch everyone to the snapshot backdrop once
                    layoutPrefs().edit().putInt("real_blur", 0).putInt("tile_blur", 0).putInt("blur_quality", 0).putInt("mig_snap", 1).apply();
                    HoldMenu.load(layoutPrefs());
                }
                Glow.realBlur = false;
                Glow.refraction = layoutPrefs().getInt("refraction", 1);
                Glassify.blur = layoutPrefs().getInt("tile_blur", 1) != 0;
                HoldMenu.load(layoutPrefs());
                Glow.squircle = layoutPrefs().getInt("corner_style", 1) == 1;
                Fonts.mode = layoutPrefs().getInt("font_mode", 0);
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
                pool.removeIf(t -> isStockFake(specOf(t)));
                for (Object t : pool) if (specOf(t).contains("innerfake_device")) Hook.log("innerfake_device is in the layout, page " + pageOf(specOf(t)));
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
                gridRef = grid;
                grid.setOnTouchListener(bgTouch);
                setClipChildren(false);

                // header: add/edit on the left (hold for settings), power menu on the right
                int stripH = Math.round(28 * d);
                final boolean strip = layoutPrefs().getInt("status_strip", 1) == 1;
                int top = Math.round(74 * d), headH = Math.round(48 * d);
                int gb = Math.round(30 * d), side = Math.max(dp(c, 8), M - dp(c, 9));
                Glyph edit = new Glyph(c, editing ? Glyph.CHECK : Glyph.PLUS, Color.WHITE);
                edit.setBackground(new GlassBg(0x1CFFFFFF, -1));
                edit.setPadding(gb / 5, gb / 5, gb / 5, gb / 5);
                edit.setContentDescription("Edit Control Center, hold for settings");
                edit.setOnClickListener(v -> { if (editing) { editing = false; closePage(); build(getWidth()); } else HoldMenu.openPlus(this, v); });
                edit.setOnLongClickListener(v -> { showSettingsSheet(); return true; });
                grid.addView(edit, lp(side, Math.round(18 * d), gb, gb));
                Glyph power = new Glyph(c, Glyph.POWER, Color.WHITE);
                power.setBackground(new GlassBg(0x1CFFFFFF, -1));
                power.setPadding(gb / 5, gb / 5, gb / 5, gb / 5);
                power.setContentDescription("Power menu");
                power.setOnClickListener(v -> {
                    try {
                        Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
                        XposedHelpers.callMethod(wm, "showGlobalActions");
                    } catch (Throwable t) { Hook.log("power menu: " + t); }
                });
                grid.addView(power, lp(layoutW - side - gb, Math.round(18 * d), gb, gb));

                int y0 = top + headH;
                int step = cell + G;
                int rowH = cell + G;
                int baseY = y0;
                gM = M; gBaseY = baseY; gStep = step; gRowH = rowH; gCell = cell; gGap = G;
                int blockFill = new int[]{0x12FFFFFF, 0x20FFFFFF, 0x3CFFFFFF}[Math.max(0, Math.min(2, layoutPrefs().getInt("block_glass", 1)))];

                if (layoutPrefs().getInt("mig_torch", 0) == 0) {   // put the flashlight on the panel once
                    SharedPreferences.Editor ed = layoutPrefs().edit().putInt("mig_torch", 1);
                    if (layoutPrefs().contains(PREF_TILE_VISIBLE)) {
                        java.util.Set<String> v = visibleSpecs(allTiles);
                        for (Object t : allTiles) if (specOf(t).contains("flash") || specOf(t).contains("torch")) v.add(specOf(t));
                        ed.putString(PREF_TILE_VISIBLE, String.join("|", v));
                    }
                    ed.commit();
                    build(w);
                    return;
                }

                if (layoutPrefs().getInt("mig_redesign", 0) == 0) {
                    applyRedesign(allTiles);
                    build(w);
                    return;
                }

                if (layoutPrefs().getInt("mig_scale", 0) == 0) {
                    layoutPrefs().edit().putInt("tile_unit_dp", 60).putInt("tile_gap_dp", 15).putInt("mig_scale", 1).commit();
                    build(w);
                    return;
                }

                String[] cs = layoutPrefs().getString("conn_slots_v2", "").split("\\|", -1);
                String[][] defaults = {{"airplane", "flight"}, {"quickshare", "quick_share", "share"}, {"wifi", "wlan"}, {"cell", "mobile", "sim", "data"}, {"bt", "bluetooth"}, {"hotspot", "tether"}, {"vpn", "nfc", "location"}};
                final Object[] q = new Object[BLOCK_SLOTS];
                for (int i = 0; i < BLOCK_SLOTS; i++) {
                    String want = i < cs.length ? cs[i] : "";
                    if (!want.isEmpty()) {
                        for (Object o : allTiles) if (specOf(o).equals(want)) { q[i] = o; pool.remove(o); break; }
                    } else q[i] = take(pool, defaults[i]);
                }
                // Do not fill missing semantic slots with an unrelated tile (e.g. Focus in Quick Share's slot).
                connTiles.clear();
                for (Object o : q) if (o != null) connTiles.add(o);
                for (String k : new String[]{"hotspot", "tether", "nfc", "location"})
                    for (Object o : allTiles) if (specOf(o).contains(k) && !connTiles.contains(o)) { connTiles.add(o); break; }

                if (layoutPrefs().getInt("block_off", 0) == 1) {
                    String gone = "|" + layoutPrefs().getString("block_gone", "") + "|";
                    for (Object o : connTiles) if (!pool.contains(o) && !gone.contains("|" + specOf(o) + "|")) pool.add(o);
                }

                if (!customOrder) {
                    List<Object> first = new ArrayList<>();
                    Object[] pref = new Object[]{take(pool, "rotat", "orient"), take(pool, "dnd", "zen", "disturb", "focus", "moon"),
                            take(pool, "flash", "torch"), take(pool, "hotspot", "tether")};
                    for (Object o : pref) if (o != null) first.add(o);
                    pool.addAll(0, first);
                }
                lowerSnapshot = new ArrayList<>(pool);
                List<Object> pool0 = new ArrayList<>(), pool1 = new ArrayList<>();
                for (Object t : pool) (pageOf(specOf(t)) == 1 ? pool1 : pool0).add(t);
                media = null;
                int usedRows = buildGrid(pd[0], grid, pool0, true, q, allTiles, blockFill, M, step, cell, G, rowH, baseY, d);
                if (editing) addControlPill(grid, layoutW, baseY + usedRows * rowH + dp(c, 8), c);
                int rows = usedRows;
                int total = baseY + rows * rowH + Math.round(140 * d);
                FrameLayout.LayoutParams gridParams = new FrameLayout.LayoutParams(layoutW, total, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                sv.addView(grid, gridParams);

                View musicPage = null;
                if (media != null) {
                    try { musicPage = media.buildMusicPage(this); } catch (Throwable mt) { Hook.log("music page: " + mt); }
                }
                if (musicPage == null) {
                    TextView np = new TextView(c);
                    np.setText("Music player unavailable"); np.setTextColor(0x99FFFFFF); np.setGravity(Gravity.CENTER);
                    musicPage = np;
                }

                ScrollView msv = new ScrollView(c);
                msv.setVerticalScrollBarEnabled(false);
                msv.setOverScrollMode(View.OVER_SCROLL_NEVER);
                FrameLayout mg = new FrameLayout(c);
                mg.setClipChildren(false);
                mg.setOnTouchListener(bgTouch);
                TextView mt = new TextView(c);
                mt.setText("Home"); mt.setTextColor(Color.WHITE); mt.setTextSize(18);
                mt.setTypeface(Fonts.semi(c)); mt.setGravity(Gravity.CENTER_VERTICAL);
                mg.addView(mt, lp(M, top, layoutW / 2, headH));
                int rows2 = buildGrid(pd[1], mg, pool1, false, q, allTiles, blockFill, M, step, cell, G, rowH, baseY, d);
                if (editing) addControlPill(mg, layoutW, baseY + rows2 * rowH + dp(c, 8), c);
                if (pool1.isEmpty() && !editing) {
                    TextView hint = new TextView(c);
                    hint.setText("A second page for your controls.\nTap the pencil, then the arrow on a tile to move it here.");
                    hint.setTextColor(0x99FFFFFF); hint.setTextSize(14);
                    mg.addView(hint, lp(M, baseY, layoutW - 2 * M, dp(c, 70)));
                }
                msv.addView(mg, new FrameLayout.LayoutParams(layoutW, baseY + rows2 * rowH + Math.round(140 * d), Gravity.TOP | Gravity.CENTER_HORIZONTAL));

                View connPage = buildConnPage(c, allTiles, M, layoutW, top, headH, d);
                final Pager pg2 = new Pager(c);
                pg2.addPage(sv);
                pg2.addPage(musicPage);
                pg2.addPage(connPage);
                final boolean home = editing || !pool1.isEmpty();
                if (home) pg2.addPage(msv);
                else curPageIdx = Math.min(curPageIdx, 2);
                pager = pg2;
                applyBg();
                pg2.locked = false;
                backdrop = new BackdropBlur(c, layoutPrefs().getInt("bg_blur", 60));
                addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
                addView(pg2, new FrameLayout.LayoutParams(-1, -1));

                final RailView rail = new RailView(c, pg2, home ? new String[]{"heart", "music", "antenna", "house"} : new String[]{"heart", "music", "antenna"});
                pg2.onPage = new Runnable() {
                    @Override public void run() {
                        rail.sync();
                        if (Math.abs(pg2.pos - Math.round(pg2.pos)) < 0.02f) curPageIdx = pg2.curPage();
                    }
                };
                FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(dp(c, 44), rail.heightPx(), Gravity.END | Gravity.CENTER_VERTICAL);
                rlp.rightMargin = dp(c, 2);
                addView(rail, rlp);
                if (strip) {
                    FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(layoutW - 2 * M, stripH, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                    sp.topMargin = Math.round(81 * d);
                    addView(new StatusStrip(c), sp);
                }
                if (layoutPrefs().getInt("fps_meter", 0) == 1) {
                    FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
                    fl.topMargin = dp(c, 70); fl.leftMargin = dp(c, 10);
                    addView(new FpsMeter(c), fl);
                }
                if (Glassify.quality == 1 && layoutPrefs().getInt("auto_perf", 1) == 1)
                    addView(new AutoPerf(c, layoutPrefs()), new FrameLayout.LayoutParams(1, 1));
                pg2.jumpTo(curPageIdx);
                Pager.boost(this);
                if (keepSheet != null) {
                    addView(keepSheet, new FrameLayout.LayoutParams(-1, -1));
                    page = keepSheet;
                    blurBehind(keepSheet, true);
                }
                hideNativeVisibility();
                refreshAll();
                requestLayout();
                if (isShown()) setListening(true);
                Hook.log("overlay built: w=" + w + " layoutW=" + layoutW + " cellPx=" + cell + " cellDp=" + Math.round(cell / d) + " gapDp=" + requestedGapDp + " customOrder=" + customOrder + " visibleTiles=" + pool.size() + " tileViews=" + btns.size() + " availableTiles=" + allTiles.size());
            } catch (Throwable t) {
                Hook.log("overlay build failed, restoring native panel: " + t);
                try { getViewTreeObserver().removeOnPreDrawListener(keepHidden); } catch (Throwable ignore) { }
            try { getViewTreeObserver().removeOnPreDrawListener(glassFollow); } catch (Throwable ignore) { }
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
                    tv.setSingleLine(false); tv.setMaxLines(2);
                    grid.addView(tv, lp(lx, y, Math.max(dp(c, 20), wTile - (lx - x) - dp(c, 5)), dia));
                } else if (tall) {
                    int tpad = Math.round(dia * 0.23f);
                    tv.setTextSize(16); tv.setTextColor(Color.WHITE); tv.setTypeface(Fonts.semi(c));
                    tv.setSingleLine(false); tv.setMaxLines(2);
                    tv.setGravity(Gravity.BOTTOM | Gravity.START);
                    grid.addView(tv, lp(x + tpad, y + hTile - dp(c, 62), wTile - 2 * tpad, dp(c, 50)));
                } else {
                    tv.setVisibility(View.GONE); // iOS: no captions under small circles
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
        Runnable onTap;
        boolean wideMode;
        View disc;
        private int fxKey = -1;

        private void addDisc(int size, int left, int top, int gravity) {
            disc = new View(getContext());
            GlassBg db = new GlassBg(0x33FFFFFF, -1);
            db.flat = true;
            disc.setBackground(db);
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(size, size, gravity);
            p.leftMargin = left; p.topMargin = top;
            addView(disc, 0, p);
            FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(Math.round(size * 0.56f), Math.round(size * 0.56f), gravity);
            ip.leftMargin = left + Math.round(size * 0.22f);
            ip.topMargin = gravity == (Gravity.TOP | Gravity.START) ? top + Math.round(size * 0.22f) : 0;
            icon.setLayoutParams(ip);
        }
        boolean solid;
        boolean held;
        float downX, downY;
        final Runnable holdRun = new Runnable() { @Override public void run() { held = true; fireLong(); } };

        void fireLong() {
            if (editMode) return;
            if (onLong != null) { onLong.run(); return; }
            try { HoldMenu.performHaptic(this); } catch (Throwable ignore) { }
            HoldMenu.open(HoldMenu.hostOf(this), this, tile);
        }

        TileBtn(Context c, final ClassLoader cl, final Object tile, int dia) {
            super(c);
            this.tile = tile;
            bg = new GlassBg(0x0EFFFFFF, -1);
            bg.rich = true;
            setBackground(bg);
            Glassify.apply(this, -1f, true, false);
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
                        int m0 = ev.getActionMasked();
                        if (m0 == MotionEvent.ACTION_DOWN) { held = false; downX = ev.getRawX(); downY = ev.getRawY(); removeCallbacks(holdRun); if (!editMode) postDelayed(holdRun, HoldMenu.kind(tile) != 0 ? 1000L : HoldMenu.holdMs); }
                        else if (m0 == MotionEvent.ACTION_MOVE) { if (Math.abs(ev.getRawX() - downX) > 24 || Math.abs(ev.getRawY() - downY) > 24) removeCallbacks(holdRun); }
                        else if (m0 == MotionEvent.ACTION_UP || m0 == MotionEvent.ACTION_CANCEL) removeCallbacks(holdRun);
                        int lvl = v.getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("anim_level", 2);
                        if (lvl == 0) return false;
                        int m = ev.getActionMasked();
                        if (m == MotionEvent.ACTION_DOWN) {
                            v.animate().cancel();
                            float to = v.getWidth() > v.getHeight() * 3 / 2 ? 1.05f : 0.93f;   // pills swell, round buttons dip
                            v.animate().scaleX(to).scaleY(to).setDuration(130L)
                                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                            bg.touchTo(1f);
                        } else if (m == MotionEvent.ACTION_MOVE) { if (v.getWidth() <= v.getHeight() * 3 / 2) HoldMenu.tilt(v, ev, 9f);
                        } else if (m == MotionEvent.ACTION_UP || m == MotionEvent.ACTION_CANCEL) {
                            v.animate().scaleX(1f).scaleY(1f).setDuration(lvl == 2 ? 640L : 380L)
                                    .setInterpolator(new Spring(lvl == 2 ? 0.40f : 0.62f, 13.5f)).start();
                            bg.touchTo(0f);
                            HoldMenu.springBack(v);
                        }
                        if (m == MotionEvent.ACTION_DOWN && v.getWidth() <= v.getHeight() * 3 / 2) HoldMenu.tilt(v, ev, 9f);
                    } catch (Throwable ignore) { }
                    return false;
                }
            });
            setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (editMode) return;
                    if (held) { held = false; return; }
                    if (onTap != null) { onTap.run(); return; }
                    if (HoldMenu.kind(tile) != 0) { removeCallbacks(holdRun); cycle(HoldMenu.kind(tile)); return; }
                    tileCall(cl, tile, "click");
                }
            });
            setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) { fireLong(); return true; }
            });
            setLongClickable(false); // our own timer below decides when a hold counts (Hold time setting)
        }


        /** Ringer: Sound, Vibrate, Mute. Focus: Off, Priority, Alarms, Total silence. */
        void cycle(int kind) {
            try {
                HoldMenu.performHaptic(this);
                if (kind == 1) {
                    AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
                    int m = am.getRingerMode();
                    am.setRingerMode(m == AudioManager.RINGER_MODE_NORMAL ? AudioManager.RINGER_MODE_VIBRATE
                            : m == AudioManager.RINGER_MODE_VIBRATE ? AudioManager.RINGER_MODE_SILENT : AudioManager.RINGER_MODE_NORMAL);
                } else {
                    android.app.NotificationManager nm = (android.app.NotificationManager) getContext().getSystemService(Context.NOTIFICATION_SERVICE);
                    int f = nm.getCurrentInterruptionFilter();
                    nm.setInterruptionFilter(f == android.app.NotificationManager.INTERRUPTION_FILTER_ALL ? android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY
                            : f == android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY ? android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS
                            : f == android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS ? android.app.NotificationManager.INTERRUPTION_FILTER_NONE
                            : android.app.NotificationManager.INTERRUPTION_FILTER_ALL);
                }
                for (long wait : new long[]{80L, 450L}) postDelayed(() -> {
                    try { Object st = XposedHelpers.callMethod(tile, "getState"); if (st != null) apply(st); } catch (Throwable ignore) { }
                }, wait);
            } catch (Throwable t) { Hook.log("cycle: " + t); tileCall(getContext().getClassLoader(), tile, "click"); }
        }

        void setTall(int dia) {
            wideMode = true;
            int m = Math.round(dia * 0.2f);
            addDisc(Math.round(dia * 0.7f), m, m, Gravity.TOP | Gravity.START);
            bg.setRadius(Math.round(34 * getContext().getResources().getDisplayMetrics().density));
        }

        void setWide(int dia) {
            wideMode = true;
            addDisc(Math.round(dia * 0.74f), Math.round(dia * 0.13f), 0, Gravity.START | Gravity.CENTER_VERTICAL);
        }

        void apply(Object st) {
            int state = 1;
            try { state = XposedHelpers.getIntField(st, "state"); }
            catch (Throwable t) { Hook.log("tile state read failed " + specOf(tile) + ": " + t.getClass().getSimpleName()); }
            boolean active = state == 2;
            String spec = specOf(tile);
            int focus = 0;   // the live Do Not Disturb mode: the tile's own state can lag behind it
            if (HoldMenu.kind(tile) == 2) {
                android.app.NotificationManager n0 = (android.app.NotificationManager) getContext().getSystemService(Context.NOTIFICATION_SERVICE);
                focus = n0.getCurrentInterruptionFilter();
                active = focus > android.app.NotificationManager.INTERRUPTION_FILTER_ALL;
            }
            int activeColor = 0xFF0A84FF;
            if (spec.contains("airplane") || spec.contains("flash") || spec.contains("torch")) activeColor = 0xFFFF9F0A;
            else if (spec.contains("dnd") || spec.contains("zen") || spec.contains("focus")) activeColor = 0xFFBF5AF2;
            else if (spec.contains("battery") || spec.contains("saver")) activeColor = 0xFFFFCC00;
            else if (spec.contains("work") || spec.contains("profile")) activeColor = 0xFFBF5AF2;
            int chosenAccent = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("accent_override", 0);
            if (chosenAccent != 0) activeColor = chosenAccent;
            setAlpha(state == 0 ? 0.42f : 1f);

            String lab = "";
            try { Object l0 = XposedHelpers.getObjectField(st, "label"); if (l0 != null) lab = String.valueOf(l0).toLowerCase(Locale.ROOT); } catch (Throwable ignore) { }
            final String key = spec + " " + lab;
            String nm = Icons.nameFor(key);
            int ringMode = 0;
            if ("bell".equals(nm) || "vibrate".equals(nm) || "silent".equals(nm)) {   // the icon follows the real ringer mode
                AudioManager am0 = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
                ringMode = am0.getRingerMode();
                nm = ringMode == AudioManager.RINGER_MODE_NORMAL ? "bell" : ringMode == AudioManager.RINGER_MODE_VIBRATE ? "vibrate" : "silent";
            }
            int typeColor = nm == null ? 0xFF0A84FF : Icons.colorFor(nm);
            if (chosenAccent != 0) typeColor = chosenAccent;
            int style = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("active_style", 0);
            final boolean rot = "rotate".equals(nm), silent = "silent".equals(nm);
            final int iconColor;
            if (rot && wideMode) { bg.setFill(0x22FFFFFF); iconColor = active ? Color.WHITE : 0xFF0A84FF; }   // text stays readable: never a white slab
            else if (rot && !active && !wideMode) { bg.setFill(0xF2FFFFFF); iconColor = 0xFFFF453A; }   // iOS: locked = white tile, red icon
            else if (style == 1 || solid) {
                if (solid && (spec.contains("cell") || spec.contains("mobile") || spec.contains("sim") || spec.contains("data"))) activeColor = 0xFF30D158;
                bg.setFill(active ? activeColor : 0x0EFFFFFF); iconColor = Color.WHITE; }
            else { bg.setFill(0x22FFFFFF);
                boolean onSkin = "plane".equals(nm) || "flashlight".equals(nm) || "bell".equals(nm) || "moon".equals(nm) || "wifi".equals(nm) || "bluetooth".equals(nm);
                iconColor = (active && !rot && !onSkin) ? typeColor : 0xF2FFFFFF; }
            bg.setGlow(0xFFFFFFFF, active ? 0.45f : 0.3f);
            Drawable dr = (rot && active) ? null : (SpecIcon.supports(key) ? new SpecIcon(key, iconColor) : null);
            if (ringMode != 0 || "bell".equals(nm) || "silent".equals(nm)) dr = SpecIcon.named(nm, iconColor);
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
            if (dr == null) dr = rot ? SpecIcon.named("rotate-on", iconColor) : (spec.contains("innerfake_device") ? SpecIcon.named("house", iconColor) : new SpecIcon(key, iconColor));
            if ("arrow-up-down".equals(nm)) dr = new SignalIcon(iconColor, signalLevel(getContext()));
            icon.setImageDrawable(dr);
            if (dr instanceof SpecIcon) icon.clearColorFilter(); else icon.setColorFilter(iconColor, PorterDuff.Mode.SRC_IN);

            // looks and motion: coloured glass while active, a one-shot animation when it changes
            boolean lit = "bell".equals(nm) ? ringMode == AudioManager.RINGER_MODE_NORMAL : active;
            if (!solid) {
                TileFx.skin(this, disc, nm, lit);
            } else TileFx.skin(this, disc, "plane".equals(nm) || "flashlight".equals(nm) ? nm : null, lit);
            if ("flashlight".equals(nm)) TileFx.torch(this, disc, active && !editMode);
            int now = (active ? 1 : 0) + ringMode * 2 + focus * 10;
            if (state != 0) {
                if (fxKey >= 0 && fxKey != now && !editMode && getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("anim_level", 2) > 0)
                    TileFx.play(this, disc, icon, dr, nm, lit);
                fxKey = now;
            }
            if (labelView != null) {
                String title;
                try {
                    Object label = XposedHelpers.getObjectField(st, "label");
                    title = label == null ? displayFallbackLabel(spec) : String.valueOf(label);
                } catch (Throwable t) { title = displayFallbackLabel(spec); }
                title = HoldMenu.fix(title);
                if ("moon".equals(nm)) title = wideMode ? "Do Not\nDisturb" : "Do Not Disturb";
                if (rot) title = "Rotation Lock";
                final boolean ringer = "bell".equals(nm) || "vibrate".equals(nm) || silent;
                if (ringer) title = "Ringer";
                if (spec.contains("innerfake_device")) title = "Smart devices";
                if (wideMode) {
                    String sub = "";
                    try { Object sl = XposedHelpers.getObjectField(st, "secondaryLabel"); if (sl != null) sub = String.valueOf(sl); } catch (Throwable ignore) { }
                    if (sub.isEmpty() && state != 0 && !spec.contains("innerfake")) sub = state == 2 ? "On" : "Off";
                    if (ringer) {
                        AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
                        int m = am.getRingerMode();
                        sub = m == AudioManager.RINGER_MODE_NORMAL ? "Sound" : m == AudioManager.RINGER_MODE_VIBRATE ? "Vibrate" : "Mute";
                    }
                    if (focus != 0) sub = focus == android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY ? "Priority"
                            : focus == android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS ? "Alarms" : focus == android.app.NotificationManager.INTERRUPTION_FILTER_NONE ? "Silence" : "Off";
                    if (rot) { sub = ""; }
                    if ("moon".equals(nm) && !active) sub = "";
                    if (sub.isEmpty()) labelView.setText(title);
                    else {
                        android.text.SpannableString ss = new android.text.SpannableString(title + "\n" + sub);
                        ss.setSpan(new android.text.style.RelativeSizeSpan(0.82f), title.length() + 1, ss.length(), 0);
                        ss.setSpan(new android.text.style.ForegroundColorSpan(0x99FFFFFF), title.length() + 1, ss.length(), 0);
                        labelView.setText(ss);
                    }
                } else labelView.setText(title);
                if (wideMode && title.length() >= 11 && !rot && !"moon".equals(nm)) {
                    labelView.setText(title);   // long names get the room of both lines, no state line
                    android.text.SpannableString fit = new android.text.SpannableString(labelView.getText());
                    fit.setSpan(new android.text.style.RelativeSizeSpan(0.78f), 0, title.length(), 0);
                    labelView.setText(fit);
                }
            }
        }

        static int signalLevel(Context c) {
            try {
                android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
                int sub = android.telephony.SubscriptionManager.getDefaultDataSubscriptionId();
                if (sub >= 0) tm = tm.createForSubscriptionId(sub);
                android.telephony.SignalStrength s = tm.getSignalStrength();
                return s == null ? 0 : s.getLevel();
            } catch (Throwable t) { return 4; }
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
        final OverlapBlur ob = new OverlapBlur(this);
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path clip = new Path();
        final RectF rf = new RectF();
        final GlassBg bg = new GlassBg(0x0EFFFFFF, -2);

        Slider(Context c, boolean isVol) {
            super(c);
            this.isVol = isVol;
            setBackground(bg);
            Glassify.apply(this, -1f, false, true);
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
                pg.setBackgroundColor(0x66000000);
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
                LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(Math.round(176 * d), Math.round(372 * d));
                bp.topMargin = Math.round(20 * d);
                col.addView(big, bp);
                final TextView pct = new TextView(c);
                pct.setTextColor(0xCCFFFFFF); pct.setTextSize(18); pct.setTypeface(Fonts.medium(c));
                pct.setText(Math.round(big.value * 100) + "%");
                big.onValue = new Runnable() { @Override public void run() { pct.setText(Math.round(big.value * 100) + "%"); } };
                LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-2, -2);
                pp.topMargin = Math.round(16 * d);
                col.addView(pct, pp);
                try {
                    LinearLayout.LayoutParams xp = new LinearLayout.LayoutParams(-2, -2);
                    xp.topMargin = Math.round(22 * d);
                    col.addView(ExpandedExtras.buttons(c, isVol), xp);
                } catch (Throwable t) { Hook.log("expanded extras: " + t); }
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
                HoldMenu.buzz(Slider.this, android.os.VibrationEffect.EFFECT_CLICK);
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
            if (atEdge && !edgeHit) { edgeHit = true; HoldMenu.buzz(this, android.os.VibrationEffect.EFFECT_TICK); }
            else if (!atEdge) edgeHit = false;
            if (!inPage && anim > 0) ob.update();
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
                    ob.release();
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
                ob.release();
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
                Glow.cheap = dragging || Math.abs(value - shown) > 0.003f;
                Glow.draw(c, rf, r, isVol ? 0xFF0A84FF : 0xFFFFD60A, 0.55f);
                Glow.cheap = false;
                int glyphColor = shown > 0.12f ? (isVol ? 0xFF32ADE6 : 0xFFFFC400) : Color.WHITE;
                Glyph.draw(c, isVol ? Glyph.SPEAKER : Glyph.SUN, w / 2f, h - w * 0.55f, w * 0.48f, glyphColor);
            } catch (Throwable t) { /* skip frame */ }
        }
    }

    /** Thin seekable playback bar: elapsed, track with a soft glow, remaining. */
    static final class PlayBar extends View {
        private final Media m;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d;
        private float drag = -1f, x0, x1;

        PlayBar(Context c, Media m) { super(c); this.m = m; d = c.getResources().getDisplayMetrics().density; }

        private long duration() {
            MediaMetadata md = m.mc == null ? null : m.mc.getMetadata();
            return md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
        }

        private static String time(long ms) { long s = Math.max(0, ms) / 1000; return s / 60 + ":" + (s % 60 < 10 ? "0" : "") + s % 60; }

        @Override protected void onDraw(Canvas c) {
            long dur = duration(), at = 0;
            PlaybackState ps = m.mc == null ? null : m.mc.getPlaybackState();
            boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
            if (ps != null) {
                at = ps.getPosition();
                if (playing) at += (long) ((android.os.SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime()) * ps.getPlaybackSpeed());
            }
            at = Math.max(0, Math.min(dur, at));
            float f = drag >= 0f ? drag : (dur > 0 ? (float) at / dur : 0f);
            if (drag >= 0f) at = (long) (dur * f);
            float cy = getHeight() / 2f, r = 2f * d;
            p.setTextSize(9f * d);
            p.setColor(0xB3FFFFFF);
            String a = time(at), b = "-" + time(dur - at);
            p.setTextAlign(Paint.Align.LEFT); c.drawText(a, 0, cy + 3f * d, p);
            p.setTextAlign(Paint.Align.RIGHT); c.drawText(b, getWidth(), cy + 3f * d, p);
            x0 = p.measureText(a) + 6f * d;
            x1 = getWidth() - p.measureText(b) - 6f * d;
            p.setColor(0x40FFFFFF); c.drawRoundRect(x0, cy - r, x1, cy + r, r, r, p);
            float end = x0 + (x1 - x0) * f;
            p.setColor(0x33FFFFFF); c.drawRoundRect(x0, cy - 2 * r, end, cy + 2 * r, 2 * r, 2 * r, p);
            p.setColor(Color.WHITE); c.drawRoundRect(x0, cy - r, end, cy + r, r, r, p);
            if (isShown()) postInvalidateDelayed(playing ? 500L : 1500L);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            long dur = duration();
            if (dur <= 0 || x1 <= x0) return false;
            int a = e.getActionMasked();
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            drag = Math.max(0f, Math.min(1f, (e.getX() - x0) / (x1 - x0)));
            if (a == MotionEvent.ACTION_UP) m.mc.getTransportControls().seekTo((long) (dur * drag));
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) drag = -1f;
            invalidate();
            return true;
        }
    }

    /** Four cellular bars; bars above the current signal level are dimmed. */
    static final class SignalIcon extends Drawable {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int color, level;
        SignalIcon(int color, int level) { this.color = color; this.level = level; }
        @Override public void draw(Canvas c) {
            float u = getBounds().width() / 24f, x = getBounds().left, y = getBounds().top;
            for (int i = 0; i < 4; i++) {
                p.setColor(color);
                if (i >= level) p.setAlpha(80);
                c.drawRoundRect(x + (3 + i * 5f) * u, y + (15 - i * 3.3f) * u, x + (6.4f + i * 5f) * u, y + 20 * u, 1.1f * u, 1.1f * u, p);
            }
        }
        @Override public int getIntrinsicWidth() { return 96; }
        @Override public int getIntrinsicHeight() { return 96; }
        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter cf) { p.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    static final class Media extends FrameLayout {
        final ImageView art;
        final TextView title, sub;
        final Glyph prev, play, next;
        MediaController mc;
        final ArrayList<TextView> outLabels = new ArrayList<>();
        AlertDialog expandedDialog;
        View expandedPage;
        ImageView expandedBg;
        ImageView expandedArt;
        TextView expandedTitle, expandedSub, expandedTime, expandedTimeEnd;
        SeekBar expandedSeek;
        Glyph expandedPlay;
        boolean userSeeking = false;
        // the music page keeps its own references: the mini-player menu reuses expanded* and used to wipe them
        ImageView pArt, pBg;
        TextView pTitle, pSub, pTime, pTimeEnd;
        Glyph pPlay;
        SeekBar pSeek;
        boolean sessionQueryLogged = false, polling = false;
        final Handler handler = new Handler(Looper.getMainLooper());
        final Runnable sessionPoll = new Runnable() {
            @Override public void run() {
                try { refresh(); } catch (Throwable t) { Hook.log("media poll: " + t); }
                handler.postDelayed(this, pageOpen() ? 500L : 1000L);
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
            Glassify.apply(this, dp(c, 26), false, true);
            setClickable(true);
            setFocusable(true);
            setContentDescription("Open expanded music player");
            setOnClickListener(v -> showExpandedPlayer());
            setOnTouchListener((v, e) -> {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) v.animate().scaleX(1.03f).scaleY(1.03f).setDuration(120L).start();
                else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) v.animate().scaleX(1f).scaleY(1f).setDuration(220L).start();
                return false;
            });
            int pad = dp(c, 12), as = dp(c, 44);
            art = new ImageView(c);
            art.setScaleType(ImageView.ScaleType.CENTER_CROP);
            art.setBackgroundColor(Color.TRANSPARENT);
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
            PlayBar bar = new PlayBar(c, this);
            addView(bar, pos(pad, by - dp(c, 17), w - 2 * pad, dp(c, 16)));
            if (w > h * 3 / 2) { // wide card: large art left, text and buttons right
                int side = dp(c, 51), x = pad + side + dp(c, 12), rw = w - x - pad - dp(c, 26);
                FrameLayout hold = new FrameLayout(c);
                hold.setBackground(new GlassBg(0x26FFFFFF, rad));
                hold.addView(new Icons.V(c, "music", 0xE6FFFFFF), new FrameLayout.LayoutParams(side / 2, side / 2, Gravity.CENTER));
                addView(hold, 0, pos(pad, pad, side, side));
                art.setLayoutParams(pos(pad, pad, side, side));
                title.setLayoutParams(pos(x, pad + dp(c, 10), rw, dp(c, 20)));
                sub.setLayoutParams(pos(x, pad + dp(c, 29), rw, dp(c, 16)));
                Icons.V out = new Icons.V(c, "airplay", Color.WHITE);
                addView(out, pos(w - pad - dp(c, 20), pad, dp(c, 20), dp(c, 20)));
                bar.setVisibility(View.GONE);
                prev.setLayoutParams(pos(w / 4 - gb / 2, by, gb, gb));
                next.setLayoutParams(pos(w * 3 / 4 - gb / 2, by, gb, gb));
            }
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
            polling = true;
            handler.removeCallbacks(sessionPoll);
            handler.postDelayed(sessionPoll, 700L);
        }

        void stop() {
            polling = false;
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
                MediaController pausedWithMetadata = null;
                for (MediaController candidate : sessions) {
                    PlaybackState state = candidate.getPlaybackState();
                    MediaMetadata metadata = candidate.getMetadata();
                    boolean hasTrack = metadata != null && (!TextUtils.isEmpty(metadata.getText(MediaMetadata.METADATA_KEY_TITLE))
                            || !TextUtils.isEmpty(metadata.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE))
                            || !TextUtils.isEmpty(metadata.getText(MediaMetadata.METADATA_KEY_ARTIST))
                            || metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) != null
                            || metadata.getBitmap(MediaMetadata.METADATA_KEY_ART) != null);
                    if (state != null && (state.getState() == PlaybackState.STATE_PLAYING
                            || state.getState() == PlaybackState.STATE_BUFFERING) && hasTrack) { pick = candidate; break; }
                    if (pausedWithMetadata == null && state != null && state.getState() == PlaybackState.STATE_PAUSED && hasTrack)
                        pausedWithMetadata = candidate;
                }
                if (pick == null) pick = pausedWithMetadata;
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
                if (TextUtils.isEmpty(t) && md != null) t = md.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                CharSequence a = md == null ? null : md.getText(MediaMetadata.METADATA_KEY_ARTIST);
                String titleText = TextUtils.isEmpty(t) ? "Not Playing" : String.valueOf(t);
                String artistText = a == null ? (mc == null ? "" : mc.getPackageName()) : String.valueOf(a);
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
                if (expandedBg != null) {
                    expandedBg.setImageBitmap(bm);
                    try {
                        if (android.os.Build.VERSION.SDK_INT >= 31 && bm != null)
                            expandedBg.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(70f, 70f, android.graphics.Shader.TileMode.CLAMP));
                        else if (android.os.Build.VERSION.SDK_INT >= 31) expandedBg.setRenderEffect(null);
                    } catch (Throwable ignore) { }
                }
                if (expandedPlay != null) expandedPlay.set(playing ? Glyph.PAUSE : Glyph.PLAY, Color.WHITE);
                if (expandedSeek != null && !userSeeking) {
                    long duration = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    long position = ps == null ? 0 : Math.max(0, ps.getPosition());
                    expandedSeek.setMax(1000);
                    expandedSeek.setProgress(duration > 0 ? (int) Math.min(1000, position * 1000 / duration) : 0);
                    if (expandedTime != null) expandedTime.setText(formatTime(position));
                    if (expandedTimeEnd != null) expandedTimeEnd.setText(formatTime(duration));
                }
                if (pTitle != null && pTitle != expandedTitle) {
                    pTitle.setText(titleText);
                    if (pSub != null) pSub.setText(artistText);
                    if (pArt != null) pArt.setImageBitmap(bm);
                    if (pBg != null) {
                        pBg.setImageBitmap(bm);
                        try {
                            if (android.os.Build.VERSION.SDK_INT >= 31)
                                pBg.setRenderEffect(bm != null ? android.graphics.RenderEffect.createBlurEffect(70f, 70f, android.graphics.Shader.TileMode.CLAMP) : null);
                        } catch (Throwable ignore) { }
                    }
                    if (pPlay != null) pPlay.set(playing ? Glyph.PAUSE : Glyph.PLAY, Color.WHITE);
                    if (pSeek != null && !userSeeking) {
                        long dur = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                        long pos = ps == null ? 0 : Math.max(0, ps.getPosition());
                        pSeek.setMax(1000);
                        pSeek.setProgress(dur > 0 ? (int) Math.min(1000, pos * 1000 / dur) : 0);
                        if (pTime != null) pTime.setText(formatTime(pos));
                        if (pTimeEnd != null) pTimeEnd.setText(formatTime(dur));
                    }
                }
            } catch (Throwable t) { Hook.log("media update: " + t); }
        }

        String formatTime(long ms) {
            long sec = Math.max(0, ms / 1000);
            return String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60);
        }

        void prepareExpandedBackdrop(final ImageView target, final int cornerPx) {
            final android.graphics.drawable.GradientDrawable fallback = new android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                    new int[]{0x14FFFFFF, 0x08FFFFFF, 0x00000000});
            fallback.setCornerRadius(Math.max(0, cornerPx));
            target.setBackground(fallback);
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
            float d = s.getResources().getDisplayMetrics().density;
            android.graphics.drawable.GradientDrawable back = new android.graphics.drawable.GradientDrawable(), fill = new android.graphics.drawable.GradientDrawable();
            back.setColor(0x40FFFFFF); back.setCornerRadius(3 * d);
            fill.setColor(0xF2FFFFFF); fill.setCornerRadius(3 * d);
            android.graphics.drawable.LayerDrawable l = new android.graphics.drawable.LayerDrawable(new Drawable[]{back,
                    new android.graphics.drawable.ClipDrawable(fill, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL)});
            l.setId(0, android.R.id.background); l.setId(1, android.R.id.progress);
            for (int i = 0; i < 2; i++) { l.setLayerHeight(i, Math.round(6 * d)); l.setLayerGravity(i, Gravity.CENTER_VERTICAL | Gravity.FILL_HORIZONTAL); }
            s.setProgressDrawable(l);
            s.setThumb(null);
            s.setSplitTrack(false);
            s.setPadding(0, 0, 0, 0);
        }

        View buildMusicPage(final CC host) {
            try {
                refresh();
                final Context c = getContext();
                final float d = c.getResources().getDisplayMetrics().density;
                int hostW = host.getWidth() > 0 ? host.getWidth() : Math.round(360 * d);
                final FrameLayout pg = new FrameLayout(c);
                int cardW = Math.round(hostW * 0.72f), pad = Math.round(20 * d);
                final int sr = Math.round(34 * d);
                LinearLayout col = new LinearLayout(c);
                col.setOrientation(LinearLayout.VERTICAL);
                col.setGravity(Gravity.CENTER_HORIZONTAL);
                final CardShell shell = new CardShell(c);
                shell.setBackground(new GlassBg(0xB81C1C1E, sr));
                shell.setClipToOutline(true);
                shell.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), sr); }
                });
                expandedBg = new ImageView(c);
                expandedBg.setScaleType(ImageView.ScaleType.CENTER_CROP);
                expandedBg.setScaleX(1.6f); expandedBg.setScaleY(1.6f);
                prepareExpandedBackdrop(expandedBg, Math.round(30 * d));
                shell.addView(expandedBg, new FrameLayout.LayoutParams(-1, -1));
                View scrim = new View(c);
                scrim.setBackgroundColor(0x33000000);
                shell.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
                LinearLayout card = new LinearLayout(c);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(pad, pad, pad, pad);
                shell.addView(card, new FrameLayout.LayoutParams(-1, -2));
                shell.content = card;

                int artSize = Math.round((cardW - 2 * pad) * 0.84f);
                FrameLayout artBox = new FrameLayout(c);
                artBox.setBackground(new GlassBg(0x0AFFFFFF, Math.round(24 * d)));
                artBox.setClipToOutline(true);
                artBox.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), 24 * d); }
                });
                int ns = Math.round(artSize * 0.4f);
                artBox.addView(new Icons.V(c, "music", 0x80FFFFFF), new FrameLayout.LayoutParams(ns, ns, Gravity.CENTER));
                expandedArt = new ImageView(c);
                expandedArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
                artBox.addView(expandedArt, new FrameLayout.LayoutParams(-1, -1));
                LinearLayout.LayoutParams abp = new LinearLayout.LayoutParams(artSize, artSize);
                abp.gravity = Gravity.CENTER_HORIZONTAL;
                card.addView(artBox, abp);

                LinearLayout titleRow = new LinearLayout(c);
                titleRow.setGravity(Gravity.CENTER_VERTICAL);
                expandedTitle = new TextView(c);
                expandedTitle.setTextColor(Color.WHITE); expandedTitle.setTextSize(16); expandedTitle.setTypeface(Fonts.semi(c));
                expandedTitle.setSingleLine(true); expandedTitle.setEllipsize(TextUtils.TruncateAt.END);
                titleRow.addView(expandedTitle, new LinearLayout.LayoutParams(0, -2, 1f));
                Icons.V more = new Icons.V(c, "more", 0xCCFFFFFF);
                more.setOnClickListener(v -> openPlayerApp());
                titleRow.addView(more, new LinearLayout.LayoutParams(Math.round(24 * d), Math.round(24 * d)));
                LinearLayout.LayoutParams trp = new LinearLayout.LayoutParams(-1, Math.round(26 * d));
                trp.topMargin = Math.round(14 * d);
                card.addView(titleRow, trp);
                expandedSub = new TextView(c);
                expandedSub.setTextColor(0xB3FFFFFF); expandedSub.setTextSize(15); expandedSub.setTypeface(Fonts.regular(c));
                expandedSub.setSingleLine(true); expandedSub.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(expandedSub, new LinearLayout.LayoutParams(-1, -2));

                expandedSeek = new SeekBar(c);
                tintSeek(expandedSeek);
                LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, Math.round(18 * d));
                sp.topMargin = Math.round(8 * d);
                card.addView(expandedSeek, sp);
                LinearLayout times = new LinearLayout(c);
                expandedTime = new TextView(c);
                expandedTime.setTextColor(0xA6FFFFFF); expandedTime.setTextSize(12); expandedTime.setTypeface(Fonts.medium(c)); expandedTime.setText("00:00");
                expandedTimeEnd = new TextView(c);
                expandedTimeEnd.setTextColor(0xA6FFFFFF); expandedTimeEnd.setTextSize(12); expandedTimeEnd.setTypeface(Fonts.medium(c));
                expandedTimeEnd.setText("00:00"); expandedTimeEnd.setGravity(Gravity.END);
                times.addView(expandedTime, new LinearLayout.LayoutParams(0, -2, 1f));
                times.addView(expandedTimeEnd, new LinearLayout.LayoutParams(0, -2, 1f));
                card.addView(times, new LinearLayout.LayoutParams(-1, -2));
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
                Glyph pv = new Glyph(c, Glyph.PREV, 0xEBFFFFFF);
                expandedPlay = new Glyph(c, Glyph.PLAY, Color.WHITE);
                Glyph nx = new Glyph(c, Glyph.NEXT, 0xEBFFFFFF);
                int ch = Math.round(46 * d);
                controls.addView(pv, new LinearLayout.LayoutParams(0, ch, 1f));
                controls.addView(expandedPlay, new LinearLayout.LayoutParams(0, ch, 1f));
                controls.addView(nx, new LinearLayout.LayoutParams(0, ch, 1f));
                pv.setOnClickListener(v -> transport("previous"));
                nx.setOnClickListener(v -> transport("next"));
                expandedPlay.setOnClickListener(v -> transport("toggle"));
                card.addView(controls, new LinearLayout.LayoutParams(-1, ch));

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
                volRow.addView(new Icons.V(c, "volume-1", 0x99FFFFFF), new LinearLayout.LayoutParams(Math.round(28 * d), Math.round(28 * d)));
                volRow.addView(vol, new LinearLayout.LayoutParams(0, Math.round(38 * d), 1f));
                volRow.addView(new Icons.V(c, "volume-2", 0x99FFFFFF), new LinearLayout.LayoutParams(Math.round(28 * d), Math.round(28 * d)));
                card.addView(volRow, new LinearLayout.LayoutParams(-1, Math.round(30 * d)));

                card.addView(speakerPill(c, d, "", false, pg), pillLp(d, 6, 34));
                View rim = new View(c);
                rim.setBackground(new GlassBg(0x00000000, sr));
                shell.addView(rim, new FrameLayout.LayoutParams(-1, -1));
                col.addView(shell, new LinearLayout.LayoutParams(cardW, -2));
                FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
                at.topMargin = Math.round((host.getHeight() > 0 ? host.getHeight() : getResources().getDisplayMetrics().heightPixels) * 0.14f);
                pg.addView(col, at);
                expandedPage = pg;
                pArt = expandedArt; pBg = expandedBg; pTitle = expandedTitle; pSub = expandedSub;
                pTime = expandedTime; pTimeEnd = expandedTimeEnd; pPlay = expandedPlay; pSeek = expandedSeek;
                update();
                return pg;
            } catch (Throwable t) { Hook.log("music page: " + t); return null; }
        }

        LinearLayout.LayoutParams pillLp(float d, int topDp, int hDp) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Math.round(hDp * d));
            lp.topMargin = Math.round(topDp * d);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            return lp;
        }

        View speakerPill(Context c, float d, String text, final boolean standalone, final FrameLayout host) {
            final LinearLayout pill = new LinearLayout(c);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setPadding(Math.round(16 * d), 0, Math.round(20 * d), 0);
            pill.setBackground(new GlassBg(standalone ? 0x30FFFFFF : 0x26FFFFFF, -1));
            pill.addView(new Icons.V(c, "airplay", Color.WHITE), new LinearLayout.LayoutParams(Math.round(28 * d), Math.round(28 * d)));
            final TextView t = new TextView(c);
            t.setText(standalone ? text : OutputPicker.activeLabel(c));
            t.setTextColor(Color.WHITE); t.setTextSize(15); t.setTypeface(Fonts.medium(c));
            t.setSingleLine(true); t.setEllipsize(TextUtils.TruncateAt.END); t.setMaxWidth(Math.round(200 * d));
            if (!standalone) {
                outLabels.add(t);
                final Runnable tick = new Runnable() {
                    @Override public void run() {
                        if (!t.isAttachedToWindow()) return;
                        t.setText(OutputPicker.activeLabel(t.getContext()));
                        t.postDelayed(this, 2000L);
                    }
                };
                pill.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) { t.removeCallbacks(tick); t.post(tick); }
                    @Override public void onViewDetachedFromWindow(View v) { t.removeCallbacks(tick); }
                });
            }
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-2, -2);
            tl.leftMargin = Math.round(10 * d);
            pill.addView(t, tl);
            pill.setOnClickListener(v -> { if (standalone) openOutputSwitcher(); else openPicker(pill, host); });
            return pill;
        }

        /** v4.7.0: in-panel output picker (phone / buds / watch) instead of the Settings panel. */
        void openPicker(View anchor, FrameLayout host) {
            try {
                OutputPicker.show(host, anchor, new Runnable() { @Override public void run() { openOutputSwitcher(); } },
                        new Runnable() { @Override public void run() { refreshOutLabels(); } });
            } catch (Throwable t) { Hook.log("output picker: " + t); openOutputSwitcher(); }
        }

        void refreshOutLabels() {
            String s = OutputPicker.activeLabel(getContext());
            for (TextView t : outLabels) t.setText(s);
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

        View buildPlayerView(final boolean full, final CC host) {
            try {
                refresh();
                final Context c = getContext();
                final float d = c.getResources().getDisplayMetrics().density;
                int hostW = host.getWidth() > 0 ? host.getWidth() : Math.round(360 * d);
                final FrameLayout pg = new FrameLayout(c);
                pg.setBackgroundColor(full ? 0 : 0x66000000);
                if (!full) pg.setTag("media");
                pg.setClickable(true);
                if (!full) pg.setOnClickListener(v -> host.closePage());

                int cardW = full ? hostW : Math.round(hostW * 0.72f);
                int pad = Math.round((full ? 34 : 20) * d);
                final int sr = full ? 0 : Math.round(34 * d);
                final CardShell shell = new CardShell(c);
                shell.setBackground(new GlassBg(0xB81C1C1E, sr));
                shell.fill = full;
                if (full) {
                    shell.setBackground(new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR, new int[]{0xB32C2C5A, 0xB31A3A5C, 0xB31C1C1E}));
                    shell.addView(new GlassView(c, 0x14000000, 0), new FrameLayout.LayoutParams(-1, -1));
                }
                shell.setClickable(true);
                shell.setClipToOutline(true);
                shell.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), sr); }
                });
                expandedBg = new ImageView(c);
                expandedBg.setScaleType(ImageView.ScaleType.CENTER_CROP);
                expandedBg.setScaleX(1.5f); expandedBg.setScaleY(1.5f);
                prepareExpandedBackdrop(expandedBg, sr);
                shell.addView(expandedBg, new FrameLayout.LayoutParams(-1, -1));
                View scrim = new View(c);
                scrim.setBackground(new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, full ? new int[]{0x26000000, 0x66000000} : new int[]{0x00000000, 0x00000000}));
                shell.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
                LinearLayout card = new LinearLayout(c);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(pad, Math.round((full ? 64 : 18) * d), pad, Math.round((full ? 40 : 14) * d));
                if (full) card.setGravity(Gravity.CENTER_VERTICAL);
                shell.addView(card, new FrameLayout.LayoutParams(-1, -2));
                shell.content = card;
                View rim = new View(c);
                rim.setBackground(new GlassBg(0x00000000, sr));
                pg.addView(shell, full ? new FrameLayout.LayoutParams(-1, -1) : new FrameLayout.LayoutParams(cardW, -2, Gravity.CENTER));
                if (!full) shell.setTranslationY(-Math.round(16 * d));

                LinearLayout head = new LinearLayout(c);
                head.setGravity(Gravity.CENTER_VERTICAL);
                TextView ht = new TextView(c);
                ht.setText("Media player"); ht.setTextColor(Color.WHITE); ht.setTextSize(24); ht.setTypeface(Fonts.semi(c));
                head.addView(ht, new LinearLayout.LayoutParams(0, -2, 1f));
                Icons.V outp = new Icons.V(c, "airplay", Color.WHITE);
                outp.setOnClickListener(v -> openPicker(outp, pg));
                head.addView(outp, new LinearLayout.LayoutParams(Math.round(40 * d), Math.round(40 * d)));
                card.addView(head, new LinearLayout.LayoutParams(-1, Math.round(44 * d)));
                if (!full) head.setVisibility(View.GONE);

                int artSize = full ? Math.min(cardW - 2 * pad, Math.round(360 * d)) : Math.round((cardW - 2 * pad) * 0.84f);
                expandedArt = new ImageView(c);
                expandedArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
                expandedArt.setBackgroundColor(Color.TRANSPARENT);
                expandedArt.setClipToOutline(true);
                final int rad = Math.round(26 * d);
                expandedArt.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), rad); }
                });
                LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(artSize, artSize);
                ap.gravity = Gravity.CENTER_HORIZONTAL; ap.topMargin = full ? Math.round(12 * d) : 0;
                FrameLayout artHolder = new FrameLayout(c);
                artHolder.setBackground(new GlassBg(0x14FFFFFF, rad));
                int note = Math.round(artSize * 0.4f);
                artHolder.addView(new Icons.V(c, "music", 0x80FFFFFF), new FrameLayout.LayoutParams(note, note, Gravity.CENTER));
                artHolder.addView(expandedArt, new FrameLayout.LayoutParams(-1, -1));
                card.addView(artHolder, ap);
                if (!full) artHolder.setOnClickListener(v -> { host.closePage(); openPlayerApp(); });

                expandedTitle = new TextView(c);
                expandedTitle.setTextColor(Color.WHITE); expandedTitle.setTextSize(19); expandedTitle.setTypeface(Fonts.semi(c));
                expandedTitle.setGravity(Gravity.CENTER); expandedTitle.setSingleLine(true); expandedTitle.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, Math.round(32 * d));
                tp.topMargin = Math.round((full ? 16 : 10) * d);
                card.addView(expandedTitle, tp);
                expandedSub = new TextView(c);
                expandedSub.setTextColor(0xB3FFFFFF); expandedSub.setTextSize(16); expandedSub.setTypeface(Fonts.regular(c));
                expandedSub.setGravity(Gravity.CENTER); expandedSub.setSingleLine(true); expandedSub.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(expandedSub, new LinearLayout.LayoutParams(-1, Math.round(26 * d)));
                if (!full) expandedSub.setVisibility(View.GONE);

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
                sp.topMargin = Math.round((full ? 10 : 0) * d);
                if (!full) sp.height = Math.round(32 * d);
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
                int ch = Math.round((full ? 60 : 46) * d);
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
                vp.topMargin = Math.round((full ? 6 : 2) * d);
                if (!full) vp.height = Math.round(34 * d);
                card.addView(volRow, vp);
                card.addView(speakerPill(c, d, "", false, pg), pillLp(d, 6, 40));

                TextView open = new TextView(c);
                open.setText("Open app"); open.setTextColor(0xCCFFFFFF); open.setTextSize(13); open.setTypeface(Fonts.medium(c));
                open.setGravity(Gravity.CENTER);
                open.setOnClickListener(v -> { host.closePage(); openPlayerApp(); });
                LinearLayout.LayoutParams op = new LinearLayout.LayoutParams(-1, Math.round(34 * d));
                op.topMargin = Math.round(2 * d);
                if (full) card.addView(open, op);

                if (!full) {
                    expandedTitle.setGravity(Gravity.START); expandedTitle.setTextSize(16);
                    expandedSub.setGravity(Gravity.START); expandedSub.setTextSize(13);
                }
                expandedPage = pg;
                update();
                return pg;
            } catch (Throwable t) { Hook.log("expanded player: " + t); return null; }
        }

        boolean pageOpen() {
            CC h = findCC();
            return h != null && h.pager != null && h.pager.curPage() == 1;
        }

        void showExpandedPlayer() {
            CC host = findCC();
            if (host == null) { openPlayerApp(); return; }
            try {
                host.showPage(buildPlayerView(false, host));
                host.pageClosed = new Runnable() { @Override public void run() { if (!pageOpen()) clearExpanded(); } };
            } catch (Throwable t) { Hook.log("mini player: " + t); if (host.pager != null) host.pager.goTo(1, 0f); }
        }
    }

    /** Tile icon: filled Material Symbol drawn in a given color. */
    static final class SpecIcon extends Drawable {
        String name;
        final int color;
        static SpecIcon named(String n, int color) { SpecIcon s = new SpecIcon("", color); s.name = n; return s; }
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
        boolean fill;
        CardShell(Context c) { super(c); }
        @Override protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            int hh = MeasureSpec.getSize(hSpec);
            if (fill && hh > 0) content.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY));
            else content.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            int h = fill && hh > 0 ? hh : content.getMeasuredHeight();
            setMeasuredDimension(w, h);
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch == content) continue;
                ch.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
            }
        }
    }

    /** Items (widgets and tiles) laid out on one Control Center page. */
    static final class PageData {
        final List<String> keys = new ArrayList<>();
        final List<Integer> kinds = new ArrayList<>();
        final List<Object> tiles = new ArrayList<>();
        final List<int[]> pos = new ArrayList<>();
        List<int[]> cells = new ArrayList<>();
    }

    /** Container for a movable widget; in edit mode it swallows touches so the whole widget can be dragged. */
    static final class Group extends FrameLayout {
        boolean intercept;
        Group(Context c) { super(c); }
        @Override public boolean onInterceptTouchEvent(MotionEvent e) { return intercept || super.onInterceptTouchEvent(e); }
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
    static final class Squircle {
        static void path(Path p, RectF r, float rad) {
            p.reset();
            float e = Math.min(rad * 1.28f, Math.min(r.width(), r.height()) / 2f), k = e * 0.72f;
            float l = r.left, t = r.top, rt = r.right, b = r.bottom;
            p.moveTo(l + e, t);
            p.lineTo(rt - e, t);
            p.cubicTo(rt - e + k, t, rt, t + e - k, rt, t + e);
            p.lineTo(rt, b - e);
            p.cubicTo(rt, b - e + k, rt - e + k, b, rt - e, b);
            p.lineTo(l + e, b);
            p.cubicTo(l + e - k, b, l, b - e + k, l, b - e);
            p.lineTo(l, t + e);
            p.cubicTo(l, t + e - k, l + e - k, t, l + e, t);
            p.close();
        }
    }

    static final class Glow {
        static int level = 2, refraction = 1;
        static boolean realBlur = true, cheap, squircle = true;
        static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG);
        static final Path CLIP = new Path(), SH = new Path();
        static final RectF IN = new RectF();
        static final java.util.HashMap<Integer, android.graphics.BlurMaskFilter> BLUR = new java.util.HashMap<>();

        static boolean squ(RectF r, float rad) { return squircle && rad > 0f && rad < Math.min(r.width(), r.height()) / 2f * 0.92f; }

        static void shape(Canvas c, RectF r, float rad, Paint p) {
            if (squ(r, rad)) { Squircle.path(SH, r, rad); c.drawPath(SH, p); }
            else c.drawRoundRect(r, rad, rad, p);
        }

        static int argb(float a, int rgb) { return (Math.round(255 * a) << 24) | (rgb & 0xFFFFFF); }

        static void draw(Canvas c, RectF r, float rad, int ignoredColor, float strength) {
            if (level <= 0 && refraction <= 0) return;
            try {
                float w = Math.min(r.width(), r.height());
                c.save();
                CLIP.reset();
                if (squ(r, rad)) Squircle.path(CLIP, r, rad); else CLIP.addRoundRect(r, rad, rad, Path.Direction.CW);
                c.clipPath(CLIP);
                P.setShader(null);
                P.setStyle(Paint.Style.STROKE);
                if (level > 0 && strength > 0f) {
                    float k = Math.min(1f, strength * (level == 2 ? 1f : 0.6f));
                    float sw = Math.max(2f, w * 0.03f);
                    int blurPx = Math.max(2, Math.round(sw * 1.2f));
                    android.graphics.BlurMaskFilter bf = BLUR.get(blurPx);
                    if (bf == null) { bf = new android.graphics.BlurMaskFilter(blurPx, android.graphics.BlurMaskFilter.Blur.NORMAL); BLUR.put(blurPx, bf); }
                    P.setStrokeWidth(sw);
                    P.setMaskFilter(bf);
                    P.setColor(argb(0.20f * k, 0xFFFFFF));
                    IN.set(r.left + sw * 0.2f, r.top + sw * 0.2f, r.right - sw * 0.2f, r.bottom - sw * 0.2f);
                    if (!cheap) shape(c, IN, rad, P);
                    P.setMaskFilter(null);
                    P.setStrokeWidth(Math.max(1f, w * 0.010f));
                    P.setColor(argb(0.55f * k, 0xFFFFFF));
                    float hh = P.getStrokeWidth() / 2f;
                    IN.set(r.left + hh, r.top + hh, r.right - hh, r.bottom - hh);
                    shape(c, IN, rad, P);
                }
                if (refraction > 0 && !cheap) bevel(c, r, rad, w);
                P.setShader(null);
                c.restore();
            } catch (Throwable ignore) { }
        }

        /** Glass edge: bright bevel plus a thin cyan/magenta fringe, the way a lens splits light at its rim. */
        static void bevel(Canvas c, RectF r, float rad, float w) {
            float k = refraction == 2 ? 1f : 0.55f;
            float sw = Math.max(2f, w * 0.045f), h = sw / 2f;
            P.setMaskFilter(null);
            P.setStrokeWidth(sw);
            IN.set(r.left + h, r.top + h, r.right - h, r.bottom - h);
            P.setShader(new LinearGradient(r.left, r.top, r.right, r.bottom,
                    new int[]{argb(0.80f * k, 0xFFFFFF), argb(0f, 0xFFFFFF), argb(0f, 0xFFFFFF), argb(0.50f * k, 0xFFFFFF)},
                    new float[]{0f, 0.32f, 0.68f, 1f}, Shader.TileMode.CLAMP));
            shape(c, IN, rad, P);
            float f = Math.max(1f, w * 0.012f), o = sw + f / 2f;
            IN.set(r.left + o, r.top + o, r.right - o, r.bottom - o);
            P.setStrokeWidth(f);
            P.setShader(new LinearGradient(r.left, r.top, r.right, r.bottom,
                    new int[]{argb(0.45f * k, 0x40E0FF), argb(0f, 0x40E0FF), argb(0f, 0xFF60E0), argb(0.40f * k, 0xFF60E0)},
                    new float[]{0f, 0.30f, 0.70f, 1f}, Shader.TileMode.CLAMP));
            shape(c, IN, rad, P);
            P.setShader(null);
        }
    }

    /** Plain rounded glass panel. */
    static final class GlassView extends View {
        final int fillC, radC;
        GlassView(Context c, int fill, int radius) { super(c); fillC = fill; radC = radius; setBackground(new GlassBg(fill, radius)); Glassify.apply(this, radius, false, true); }
    }

    /** Translucent fill + iOS-style gradient rim. radius -1 = circle/capsule by shortest side, -2 = capsule. */
    static final class GlassBg extends Drawable {
        int fill;
        int radius;
        final Paint f = new Paint(Paint.ANTI_ALIAS_FLAG), rim = new Paint(Paint.ANTI_ALIAS_FLAG), sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF rf = new RectF();
        int glowColor = 0xFFFFFFFF;
        float glowStrength = 0.3f, touch;
        boolean rich, flat;
        private final Liquid liquid = new Liquid();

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
            rim.setStrokeWidth(2f);
            rim.setShader(new LinearGradient(b.left, b.top, b.right, b.bottom,
                    new int[]{0x5AFFFFFF, 0x14FFFFFF, 0x10FFFFFF, 0x40FFFFFF},
                    new float[]{0f, 0.3f, 0.7f, 1f}, Shader.TileMode.CLAMP));
        }

        @Override public void draw(Canvas c) {
            try {
                Rect b = getBounds();
                float half = Math.min(b.width(), b.height()) / 2f;
                float rad = radius < 0 ? half : Math.min(radius, half);
                rf.set(b);
                int paint = fill, alpha = fill >>> 24;
                boolean pane = !flat && (fill & 0xFFFFFF) == 0xFFFFFF && alpha > 0 && alpha <= 0x50;     // glass tile
                boolean dark = !flat && alpha >= 0x60 && ((fill >> 16) & 255) < 0x45 && ((fill >> 8) & 255) < 0x45 && (fill & 255) < 0x45;   // menu card
                if (pane) paint = alpha > 0x28 ? 0xC03A3A3C : 0xB82A2A2C;
                if ((pane || dark) && liquid.draw(c, this, b, rad, dark ? 0.72f : 0.5f, (pane && alpha > 0x28 ? 0.05f : 0f) + touch * 0.1f)) {
                    if (touch > 0.01f) Glow.draw(c, rf, rad, glowColor, touch * 0.6f);
                    return;
                }
                f.setColor(paint);
                Glow.shape(c, rf, rad, f);
                float h = rim.getStrokeWidth() / 2f;
                rf.set(b.left + h, b.top + h, b.right - h, b.bottom - h);
                if (!flat) Glow.shape(c, rf, rad, rim);
                rf.set(b);
                if (touch > 0.01f) Glow.draw(c, rf, rad, glowColor, touch * 0.6f);
            } catch (Throwable t) { /* skip */ }
        }

        @Override public void setAlpha(int a) { f.setAlpha(a); rim.setAlpha(a); sheen.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter cf) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Small drawn icons so we depend on no resources. */
    static final class Glyph extends View {
        static final int PLUS = 9, POWER = 10, PLAY = 0, PAUSE = 1, PREV = 2, NEXT = 3, SUN = 4, SPEAKER = 5, GEAR = 6, EDIT = 7, CHECK = 8;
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
                if (type == PLUS || type == POWER) {
                    P.setStyle(Paint.Style.STROKE); P.setStrokeCap(Paint.Cap.ROUND); P.setStrokeWidth(s * 0.12f); P.setColor(color);
                    if (type == PLUS) {
                        c.drawLine(cx - s * 0.36f, cy, cx + s * 0.36f, cy, P);
                        c.drawLine(cx, cy - s * 0.36f, cx, cy + s * 0.36f, P);
                    } else {
                        R.set(cx - s * 0.36f, cy - s * 0.34f, cx + s * 0.36f, cy + s * 0.38f);
                        c.drawArc(R, -55f, 290f, false, P);
                        c.drawLine(cx, cy - s * 0.44f, cx, cy - s * 0.04f, P);
                    }
                    P.setStyle(Paint.Style.FILL);
                    return;
                }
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
