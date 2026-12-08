package cgx.coloros;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import de.robv.android.xposed.XposedHelpers;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * v4.7.0: in-panel audio output picker (phone, Bluetooth buds, watch, speakers) so the media page and the media popup
 * never have to open Settings. State comes from the public AudioManager API; switching uses the platform's own
 * BluetoothAdapter calls (SystemUI holds the privileged permission). If a call is refused the old Settings panel opens.
 */
final class OutputPicker {
    static final class Item {
        String name, sub, addr;
        int kind; // 0 phone, 1 buds / headset, 2 watch, 3 speaker, 4 other
        boolean active, connected;
        BluetoothDevice dev;
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private OutputPicker() { }

    private static boolean isBt(int t) {
        return t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                || t == AudioDeviceInfo.TYPE_HEARING_AID || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                || t == AudioDeviceInfo.TYPE_BLE_SPEAKER || t == AudioDeviceInfo.TYPE_BLE_BROADCAST;
    }

    private static String up(String s) { return s == null ? "" : s.toUpperCase(Locale.ROOT); }

    private static BluetoothAdapter adapter(Context c) {
        try {
            BluetoothManager bm = (BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
            return bm == null ? null : bm.getAdapter();
        } catch (Throwable t) { return null; }
    }

    /** Fills the set of connected Bluetooth audio addresses and the set currently carrying media. */
    private static void audioState(Context c, Set<String> connected, Set<String> active, String[] activeName) {
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            for (AudioDeviceInfo di : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (isBt(di.getType())) connected.add(up(di.getAddress()));
            }
            if (Build.VERSION.SDK_INT >= 33) {
                AudioAttributes aa = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();
                for (AudioDeviceInfo di : am.getAudioDevicesForAttributes(aa)) {
                    if (!isBt(di.getType())) continue;
                    active.add(up(di.getAddress()));
                    if (activeName != null && activeName[0] == null && di.getProductName() != null) activeName[0] = di.getProductName().toString();
                }
            }
        } catch (Throwable t) { Hook.log("audio state: " + t); }
    }

    /** Short name of where media is playing right now, for the pill label. */
    static String activeLabel(Context c) {
        Set<String> cn = new HashSet<>(), ac = new HashSet<>();
        String[] nm = new String[1];
        audioState(c, cn, ac, nm);
        if (ac.isEmpty()) return "This Phone";
        String n = null;
        try {
            BluetoothAdapter ad = adapter(c);
            if (ad != null) n = ad.getRemoteDevice(ac.iterator().next()).getAlias();
        } catch (Throwable ignore) { }
        if (TextUtils.isEmpty(n)) n = nm[0];
        return TextUtils.isEmpty(n) ? "Bluetooth audio" : n;
    }

    private static int kindOf(BluetoothDevice d, boolean connectedAudio) {
        try {
            BluetoothClass bc = d.getBluetoothClass();
            if (bc != null) {
                int major = bc.getMajorDeviceClass(), dev = bc.getDeviceClass();
                if (major == BluetoothClass.Device.Major.WEARABLE) return dev == BluetoothClass.Device.WEARABLE_WRIST_WATCH ? 2 : (connectedAudio ? 1 : 2);
                if (major == BluetoothClass.Device.Major.AUDIO_VIDEO) {
                    if (dev == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES || dev == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET
                            || dev == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE) return 1;
                    if (dev == BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER || dev == BluetoothClass.Device.AUDIO_VIDEO_PORTABLE_AUDIO
                            || dev == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO || dev == BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO) return 3;
                    return 4;
                }
            }
        } catch (Throwable ignore) { }
        return connectedAudio ? 1 : -1;
    }

    static List<Item> list(Context c) {
        List<Item> out = new ArrayList<>();
        Set<String> conn = new HashSet<>(), act = new HashSet<>();
        audioState(c, conn, act, null);
        Item phone = new Item();
        phone.name = "This Phone";
        phone.kind = 0;
        phone.connected = true;
        phone.active = act.isEmpty();
        phone.sub = phone.active ? "Playing here" : "Phone speaker";
        out.add(phone);
        try {
            BluetoothAdapter ad = adapter(c);
            if (ad != null && ad.isEnabled()) {
                List<Item> on = new ArrayList<>(), off = new ArrayList<>();
                for (BluetoothDevice d : ad.getBondedDevices()) {
                    String addr = up(d.getAddress());
                    boolean isConn = conn.contains(addr);
                    int kind = kindOf(d, isConn);
                    if (kind < 0) continue;
                    Item it = new Item();
                    String n = null;
                    try { n = d.getAlias(); } catch (Throwable ignore) { }
                    if (TextUtils.isEmpty(n)) n = d.getName();
                    it.name = TextUtils.isEmpty(n) ? addr : n;
                    it.addr = addr;
                    it.dev = d;
                    it.kind = kind;
                    it.connected = isConn;
                    it.active = act.contains(addr);
                    it.sub = it.active ? "Playing here" : (isConn ? "Connected" : "Tap to connect");
                    (isConn ? on : off).add(it);
                }
                out.addAll(on);
                out.addAll(off);
            }
        } catch (Throwable t) { Hook.log("bonded devices: " + t); }
        return out;
    }

    /** Starts the switch. Returns false when nothing could be attempted, so the caller can open the system panel instead. */
    static boolean switchTo(final Context c, final Item it, final Consumer<Boolean> cb) {
        BluetoothAdapter ad = adapter(c);
        if (ad == null) return false;
        try {
            if (it.kind == 0) {
                XposedHelpers.callMethod(ad, "removeActiveDevice", Integer.valueOf(0));
            } else {
                if (it.dev == null) return false;
                if (it.connected) {
                    Object r = XposedHelpers.callMethod(ad, "setActiveDevice", it.dev, Integer.valueOf(0));
                    if (r instanceof Boolean && !((Boolean) r)) Hook.log("setActiveDevice returned false for " + it.name);
                } else {
                    XposedHelpers.callMethod(it.dev, "connect");
                }
            }
        } catch (Throwable t) {
            Hook.log("output switch: " + t);
            return false;
        }
        poll(c, it, ad, 0, cb);
        return true;
    }

    private static void poll(final Context c, final Item it, final BluetoothAdapter ad, final int n, final Consumer<Boolean> cb) {
        MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                Set<String> cn = new HashSet<>(), ac = new HashSet<>();
                audioState(c, cn, ac, null);
                boolean ok = it.kind == 0 ? ac.isEmpty() : (Build.VERSION.SDK_INT >= 33 ? ac.contains(up(it.addr)) : cn.contains(up(it.addr)));
                if (ok) { cb.accept(Boolean.TRUE); return; }
                if (it.kind != 0 && it.dev != null && cn.contains(up(it.addr)) && n % 3 == 1) {
                    try { XposedHelpers.callMethod(ad, "setActiveDevice", it.dev, Integer.valueOf(0)); } catch (Throwable t) { Hook.log("activate retry: " + t); }
                }
                if (n >= 12) { cb.accept(Boolean.FALSE); return; }
                poll(c, it, ad, n + 1, cb);
            }
        }, n == 0 ? 500L : 700L);
    }

    // ------------------------------------------------------------------ UI

    private static void dismissNow(FrameLayout host) {
        try {
            View old = host.findViewWithTag("outpicker");
            if (old != null) host.removeView(old);
        } catch (Throwable ignore) { }
    }

    private static void dismiss(final FrameLayout host, final View layer) {
        try {
            layer.animate().alpha(0f).setDuration(120L).withEndAction(new Runnable() {
                @Override public void run() { try { host.removeView(layer); } catch (Throwable ignore) { } }
            }).start();
        } catch (Throwable t) { try { host.removeView(layer); } catch (Throwable ignore) { } }
    }

    /** Opens the picker as a glass card above the anchor pill. fallback opens the system panel; onChanged refreshes labels. */
    static void show(final FrameLayout host, final View anchor, final Runnable fallback, final Runnable onChanged) {
        final Context c = host.getContext();
        final float d = c.getResources().getDisplayMetrics().density;
        dismissNow(host);
        final FrameLayout layer = new FrameLayout(c);
        layer.setTag("outpicker");
        layer.setClickable(true);
        layer.setBackgroundColor(0x4D000000);
        layer.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dismiss(host, layer); }
        });
        final LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(new Overlay.GlassBg(0xF21C1C1E, Math.round(28 * d)));
        card.setPadding(Math.round(10 * d), Math.round(12 * d), Math.round(10 * d), Math.round(8 * d));
        card.setClickable(true);

        TextView title = new TextView(c);
        title.setText("Play on");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setTypeface(Fonts.semi(c));
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setPadding(Math.round(10 * d), 0, 0, 0);
        card.addView(title, new LinearLayout.LayoutParams(-1, Math.round(36 * d)));

        final LinearLayout rows = new LinearLayout(c);
        rows.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(c);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(rows, new FrameLayout.LayoutParams(-1, -2));
        card.addView(sv, new LinearLayout.LayoutParams(-1, -2));

        TextView more = new TextView(c);
        more.setText("Other speakers & TVs\u2026");
        more.setTextColor(0xB3FFFFFF);
        more.setTextSize(14);
        more.setTypeface(Fonts.medium(c));
        more.setGravity(Gravity.CENTER);
        more.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dismiss(host, layer); fallback.run(); }
        });
        card.addView(more, new LinearLayout.LayoutParams(-1, Math.round(42 * d)));

        int hostW = host.getWidth() > 0 ? host.getWidth() : Math.round(360 * d);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.min(hostW - Math.round(32 * d), Math.round(340 * d)), -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        int[] a = new int[2], h = new int[2];
        anchor.getLocationInWindow(a);
        host.getLocationInWindow(h);
        int anchorTop = a[1] - h[1];
        lp.bottomMargin = host.getHeight() > 0 ? Math.max(Math.round(16 * d), host.getHeight() - anchorTop + Math.round(8 * d)) : Math.round(16 * d);
        lp.topMargin = Math.round(60 * d);
        layer.addView(card, lp);
        host.addView(layer, new FrameLayout.LayoutParams(-1, -1));

        fill(c, d, rows, host, layer, fallback, onChanged);

        layer.setAlpha(0f);
        card.setTranslationY(12 * d);
        layer.animate().alpha(1f).setDuration(160L).start();
        card.animate().translationY(0f).setDuration(200L).start();
    }

    private static void fill(final Context c, final float d, final LinearLayout rows, final FrameLayout host, final FrameLayout layer,
                             final Runnable fallback, final Runnable onChanged) {
        rows.removeAllViews();
        int n = 0;
        for (final Item it : list(c)) {
            if (n++ >= 8) break;
            final TextView[] subRef = new TextView[1];
            View row = row(c, d, it, subRef);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (it.active) { dismiss(host, layer); return; }
                    subRef[0].setText(it.kind == 0 ? "Switching\u2026" : "Connecting\u2026");
                    boolean tried = switchTo(c, it, new Consumer<Boolean>() {
                        @Override public void accept(Boolean ok) {
                            if (ok) {
                                try { onChanged.run(); } catch (Throwable ignore) { }
                                fill(c, d, rows, host, layer, fallback, onChanged);
                                MAIN.postDelayed(new Runnable() { @Override public void run() { dismiss(host, layer); } }, 350L);
                            } else if (layer.isAttachedToWindow()) {
                                try { Toast.makeText(c, "Couldn't switch output", Toast.LENGTH_SHORT).show(); } catch (Throwable ignore) { }
                                fill(c, d, rows, host, layer, fallback, onChanged);
                            }
                        }
                    });
                    if (!tried) { dismiss(host, layer); fallback.run(); }
                }
            });
            rows.addView(row, new LinearLayout.LayoutParams(-1, Math.round(58 * d)));
        }
    }

    private static View row(Context c, float d, Item it, TextView[] subOut) {
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Math.round(10 * d), 0, Math.round(12 * d), 0);
        if (it.active) row.setBackground(new Overlay.GlassBg(0x26FFFFFF, Math.round(20 * d)));
        Ico ico = new Ico(c, it.kind, Color.WHITE);
        ico.setBackground(new Overlay.GlassBg(it.active ? 0x40FFFFFF : 0x22FFFFFF, -1));
        row.addView(ico, new LinearLayout.LayoutParams(Math.round(40 * d), Math.round(40 * d)));
        LinearLayout tx = new LinearLayout(c);
        tx.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(c);
        name.setText(it.name);
        name.setTextColor(Color.WHITE);
        name.setTextSize(16);
        name.setTypeface(Fonts.medium(c));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        TextView sub = new TextView(c);
        sub.setText(it.sub);
        sub.setTextColor(0x99FFFFFF);
        sub.setTextSize(12);
        sub.setTypeface(Fonts.regular(c));
        sub.setSingleLine(true);
        tx.addView(name, new LinearLayout.LayoutParams(-1, -2));
        tx.addView(sub, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, -2, 1f);
        tl.leftMargin = Math.round(12 * d);
        row.addView(tx, tl);
        if (it.active) row.addView(new Icons.V(c, "check", Color.WHITE), new LinearLayout.LayoutParams(Math.round(24 * d), Math.round(24 * d)));
        subOut[0] = sub;
        return row;
    }

    /** Small drawn device icons: phone, headphones, watch, speaker; anything else uses the Bluetooth glyph. */
    static final class Ico extends View {
        final int kind, color;
        static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG);
        static final RectF R = new RectF();

        Ico(Context c, int kind, int color) { super(c); this.kind = kind; this.color = color; }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight(), s = Math.min(w, h), cx = w / 2f, cy = h / 2f;
            P.setColor(color);
            P.setStyle(Paint.Style.STROKE);
            P.setStrokeWidth(s * 0.075f);
            P.setStrokeCap(Paint.Cap.ROUND);
            switch (kind) {
                case 0:
                    R.set(cx - s * 0.17f, cy - s * 0.30f, cx + s * 0.17f, cy + s * 0.30f);
                    cv.drawRoundRect(R, s * 0.06f, s * 0.06f, P);
                    cv.drawLine(cx - s * 0.05f, cy + s * 0.21f, cx + s * 0.05f, cy + s * 0.21f, P);
                    break;
                case 1:
                    R.set(cx - s * 0.27f, cy - s * 0.30f, cx + s * 0.27f, cy + s * 0.24f);
                    cv.drawArc(R, 180f, 180f, false, P);
                    P.setStyle(Paint.Style.FILL);
                    R.set(cx - s * 0.32f, cy - 0.02f * s, cx - s * 0.17f, cy + s * 0.28f);
                    cv.drawRoundRect(R, s * 0.05f, s * 0.05f, P);
                    R.set(cx + s * 0.17f, cy - 0.02f * s, cx + s * 0.32f, cy + s * 0.28f);
                    cv.drawRoundRect(R, s * 0.05f, s * 0.05f, P);
                    break;
                case 2:
                    R.set(cx - s * 0.16f, cy - s * 0.18f, cx + s * 0.16f, cy + s * 0.18f);
                    cv.drawRoundRect(R, s * 0.08f, s * 0.08f, P);
                    cv.drawLine(cx - s * 0.08f, cy - s * 0.18f, cx - s * 0.08f, cy - s * 0.32f, P);
                    cv.drawLine(cx + s * 0.08f, cy - s * 0.18f, cx + s * 0.08f, cy - s * 0.32f, P);
                    cv.drawLine(cx - s * 0.08f, cy + s * 0.18f, cx - s * 0.08f, cy + s * 0.32f, P);
                    cv.drawLine(cx + s * 0.08f, cy + s * 0.18f, cx + s * 0.08f, cy + s * 0.32f, P);
                    break;
                case 3:
                    R.set(cx - s * 0.18f, cy - s * 0.30f, cx + s * 0.18f, cy + s * 0.30f);
                    cv.drawRoundRect(R, s * 0.07f, s * 0.07f, P);
                    cv.drawCircle(cx, cy + s * 0.12f, s * 0.08f, P);
                    cv.drawCircle(cx, cy - s * 0.14f, s * 0.035f, P);
                    break;
                default:
                    Icons.draw(cv, "bluetooth", cx, cy, s * 0.62f, color);
                    break;
            }
        }
    }
}
