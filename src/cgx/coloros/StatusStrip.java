package cgx.coloros;

import android.app.AlarmManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.provider.Settings;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import android.view.View;

/** Carrier, signal, Wi-Fi on the left; alarm, ringer, rotation lock and battery on the right, like the iOS status row. */
final class StatusStrip extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private String carrier = "";
    private int signal, battery = 100, ringer = AudioManager.RINGER_MODE_NORMAL;
    private boolean wifi, alarm, charging, rotLock;
    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); postDelayed(this, 5000L); }
    };

    StatusStrip(Context c) { super(c); setTag("strip"); }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); refresh(); postDelayed(tick, 5000L); }

    @Override protected void onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow(); }

    void refresh() {
        final Context c = getContext();
        Off.worker().post(() -> { load(c); postInvalidate(); });
    }

    private void load(Context c) {
        try {
            Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int l = b.getIntExtra("level", 0), s = Math.max(1, b.getIntExtra("scale", 100));
                battery = l * 100 / s;
                int st = b.getIntExtra("status", 0);
                charging = st == 2 || st == 5;
            }
        } catch (Throwable ignore) { }
        try {
            TelephonyManager tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
            carrier = tm.getNetworkOperatorName();
            SignalStrength ss = tm.getSignalStrength();
            signal = ss == null ? 0 : ss.getLevel();
        } catch (Throwable ignore) { }
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
            wifi = nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Throwable ignore) { }
        try { alarm = ((AlarmManager) c.getSystemService(Context.ALARM_SERVICE)).getNextAlarmClock() != null; } catch (Throwable ignore) { }
        try { ringer = ((AudioManager) c.getSystemService(Context.AUDIO_SERVICE)).getRingerMode(); } catch (Throwable ignore) { }
        try { rotLock = Settings.System.getInt(c.getContentResolver(), "accelerometer_rotation", 1) == 0; } catch (Throwable ignore) { }
    }

    @Override protected void onDraw(Canvas c) {
        float d = getResources().getDisplayMetrics().density, cy = getHeight() / 2f;
        p.setTypeface(Fonts.semi(getContext()));
        p.setTextSize(14.5f * d);
        p.setTextAlign(Paint.Align.LEFT);
        p.setStyle(Paint.Style.FILL);
        float x = 2 * d;
        for (int i = 0; i < 4; i++) {
            p.setColor(i < signal ? Color.WHITE : 0x55FFFFFF);
            float bh = (4 + i * 2.6f) * d;
            r.set(x, cy + 6 * d - bh, x + 3.2f * d, cy + 6 * d);
            c.drawRoundRect(r, d, d, p);
            x += 4.6f * d;
        }
        x += 4 * d;
        p.setColor(Color.WHITE);
        if (!carrier.isEmpty()) { c.drawText(carrier, x, cy + 5 * d, p); x += p.measureText(carrier) + 6 * d; }
        if (wifi) Icons.draw(c, "wifi", x + 9 * d, cy, 19 * d, Color.WHITE);

        float rx = getWidth() - 2 * d, bw = 25 * d, bh = 12 * d;
        r.set(rx - bw - 2 * d, cy - bh / 2f, rx - 2 * d, cy + bh / 2f);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.2f * d);
        p.setColor(0x99FFFFFF);
        c.drawRoundRect(r, 3.6f * d, 3.6f * d, p);
        p.setStyle(Paint.Style.FILL);
        r.set(rx - 2 * d + 0.8f * d, cy - 2.2f * d, rx - 0.2f * d, cy + 2.2f * d);
        c.drawRoundRect(r, d, d, p);
        float inset = 1.8f * d, full = bw - 2 * inset;
        p.setColor(charging ? 0xFF20C944 : (battery <= 20 ? 0xFFFF453A : Color.WHITE));
        r.set(rx - bw - 2 * d + inset, cy - bh / 2f + inset, rx - bw - 2 * d + inset + full * Math.max(0.06f, battery / 100f), cy + bh / 2f - inset);
        c.drawRoundRect(r, 2f * d, 2f * d, p);
        p.setColor(Color.WHITE);
        p.setTextAlign(Paint.Align.RIGHT);
        String pct = battery + "%";
        float tx = rx - bw - 8 * d;
        c.drawText(pct, tx, cy + 5 * d, p);
        float ix = tx - p.measureText(pct) - 14 * d;
        if (rotLock) { Icons.draw(c, "rotate", ix, cy, 18 * d, Color.WHITE); ix -= 22 * d; }
        if (ringer != AudioManager.RINGER_MODE_NORMAL) { Icons.draw(c, ringer == AudioManager.RINGER_MODE_SILENT ? "silent" : "vibrate", ix, cy, 18 * d, Color.WHITE); ix -= 22 * d; }
        if (alarm) Icons.draw(c, "alarm", ix, cy, 18 * d, Color.WHITE);
    }
}
