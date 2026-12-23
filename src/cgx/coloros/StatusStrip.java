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
        Context c = getContext();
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
        invalidate();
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

        /* Same solid iOS battery as the status bar module: dim body, level fill, half-moon tip. */
        float rx = getWidth() - 2 * d, bw = 25.2f * d, bh = 13 * d, left = rx - bw - 2.3f * d;
        int fill = charging ? 0xFF20C944 : (battery <= 20 ? 0xFFFF3B30 : Color.WHITE);
        p.setStyle(Paint.Style.FILL);
        p.setColor(battery >= 100 ? fill : 0x59FFFFFF);
        float tip = left + bw + 1.15f * d;
        r.set(tip - 1.15f * d, cy - 1.87f * d, tip + 1.15f * d, cy + 1.87f * d);
        c.drawArc(r, -90, 180, true, p);
        r.set(left, cy - bh / 2f, left + bw, cy + bh / 2f);
        p.setColor(0x59FFFFFF);
        if (battery < 100) c.drawRoundRect(r, 4.2f * d, 4.2f * d, p);
        int clip = c.save();
        c.clipRect(left, r.top, left + bw * battery / 100f, r.bottom);
        p.setColor(fill);
        c.drawRoundRect(r, 4.2f * d, 4.2f * d, p);
        c.restoreToCount(clip);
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
