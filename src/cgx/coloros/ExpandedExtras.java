package cgx.coloros;

import android.app.NotificationManager;
import android.content.Context;
import android.graphics.Color;
import android.media.AudioManager;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** v4.8.0: the two round glass buttons under the big brightness / volume pill (Ringer and Do Not Disturb). */
final class ExpandedExtras {
    private ExpandedExtras() { }

    private static String ringerName(int mode) { return mode == AudioManager.RINGER_MODE_NORMAL ? "Ring" : mode == AudioManager.RINGER_MODE_VIBRATE ? "Vibrate" : "Silent"; }
    private static String ringerIcon(int mode) { return mode == AudioManager.RINGER_MODE_NORMAL ? "bell" : mode == AudioManager.RINGER_MODE_VIBRATE ? "vibrate" : "silent"; }

    static View buttons(final Context c, boolean volume) {
        if (!volume) return screenButtons(c);
        final float d = c.getResources().getDisplayMetrics().density;
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_HORIZONTAL);
        final AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        final NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);

        final Icons.V ringIcon = new Icons.V(c, ringerIcon(am.getRingerMode()), Color.WHITE);
        final TextView ringSub = new TextView(c);
        ringSub.setText(ringerName(am.getRingerMode()));
        View ring = button(c, d, ringIcon, "Ringer", ringSub, 0x2EFFFFFF);
        ring.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    int m = am.getRingerMode();
                    int next = m == AudioManager.RINGER_MODE_NORMAL ? AudioManager.RINGER_MODE_VIBRATE
                            : m == AudioManager.RINGER_MODE_VIBRATE ? AudioManager.RINGER_MODE_SILENT : AudioManager.RINGER_MODE_NORMAL;
                    am.setRingerMode(next);
                    ringIcon.setName(ringerIcon(next));
                    ringSub.setText(ringerName(next));
                } catch (Throwable t) { Hook.log("expanded ringer: " + t); }
            }
        });
        row.addView(ring, new LinearLayout.LayoutParams(Math.round(110 * d), -2));

        final Icons.V dndIcon = new Icons.V(c, "moon", Color.WHITE);
        final TextView dndSub = new TextView(c);
        final boolean on0 = nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL;
        dndSub.setText(on0 ? "On" : "Off");
        final View dnd = button(c, d, dndIcon, "Do Not Disturb", dndSub, on0 ? 0xFF5E5CE6 : 0x2EFFFFFF);
        dnd.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    boolean on = nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL;
                    nm.setInterruptionFilter(on ? NotificationManager.INTERRUPTION_FILTER_ALL : NotificationManager.INTERRUPTION_FILTER_PRIORITY);
                    on = !on;
                    dndSub.setText(on ? "On" : "Off");
                    View disc = ((ViewGroupHolder) dnd).disc;
                    disc.setBackground(new Overlay.GlassBg(on ? 0xFF5E5CE6 : 0x2EFFFFFF, -1));
                } catch (Throwable t) { Hook.log("expanded dnd: " + t); }
            }
        });
        row.addView(dnd, new LinearLayout.LayoutParams(Math.round(110 * d), -2));
        return row;
    }

    private interface Flag { boolean get(); void set(boolean on); }

    private static View screenButtons(final Context c) {
        final float d = c.getResources().getDisplayMetrics().density;
        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_HORIZONTAL);
        final android.content.ContentResolver cr = c.getContentResolver();
        toggle(row, c, d, "moon", "Dark theme", new Flag() {
            @Override public boolean get() { return (c.getResources().getConfiguration().uiMode & 0x30) == 0x20; }
            @Override public void set(boolean on) {
                ((android.app.UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE)).setNightMode(on ? 2 : 1);
            }
        });
        toggle(row, c, d, "sun", "Night Light", new Flag() {
            @Override public boolean get() { return android.provider.Settings.Secure.getInt(cr, "night_display_activated", 0) == 1; }
            @Override public void set(boolean on) { android.provider.Settings.Secure.putInt(cr, "night_display_activated", on ? 1 : 0); }
        });
        toggle(row, c, d, "sun", "Auto", new Flag() {
            @Override public boolean get() { return android.provider.Settings.System.getInt(cr, "screen_brightness_mode", 0) == 1; }
            @Override public void set(boolean on) { android.provider.Settings.System.putInt(cr, "screen_brightness_mode", on ? 1 : 0); }
        });
        return row;
    }

    private static void toggle(LinearLayout row, Context c, float d, String icon, String title, final Flag flag) {
        boolean on = false;
        try { on = flag.get(); } catch (Throwable t) { Hook.log("screen button: " + t); }
        final boolean[] state = {on};
        final TextView sub = new TextView(c);
        sub.setText(on ? "On" : "Off");
        final View col = button(c, d, new Icons.V(c, icon, Color.WHITE), title, sub, on ? 0xFF0A84FF : 0x2EFFFFFF);
        col.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    flag.set(!state[0]);
                    state[0] = !state[0];
                    sub.setText(state[0] ? "On" : "Off");
                    ((ViewGroupHolder) col).disc.setBackground(new Overlay.GlassBg(state[0] ? 0xFF0A84FF : 0x2EFFFFFF, -1));
                } catch (Throwable t) { Hook.log("screen button: " + t); }
            }
        });
        row.addView(col, new LinearLayout.LayoutParams(Math.round(92 * d), -2));
    }

    /** Column with a round glass disc on top and a two-line label below; keeps a handle on the disc. */
    private static final class ViewGroupHolder extends LinearLayout {
        FrameLayout disc;
        ViewGroupHolder(Context c) { super(c); }
    }

    private static View button(Context c, float d, Icons.V icon, String title, TextView sub, int fill) {
        ViewGroupHolder col = new ViewGroupHolder(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout disc = new FrameLayout(c);
        disc.setBackground(new Overlay.GlassBg(fill, -1));
        int is = Math.round(28 * d);
        disc.addView(icon, new FrameLayout.LayoutParams(is, is, Gravity.CENTER));
        col.disc = disc;
        col.addView(disc, new LinearLayout.LayoutParams(Math.round(64 * d), Math.round(64 * d)));
        TextView t = new TextView(c);
        t.setText(title); t.setTextColor(Color.WHITE); t.setTextSize(13); t.setTypeface(Fonts.semi(c)); t.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-2, -2);
        tp.topMargin = Math.round(8 * d);
        col.addView(t, tp);
        sub.setTextColor(0x99FFFFFF); sub.setTextSize(12); sub.setTypeface(Fonts.regular(c)); sub.setGravity(Gravity.CENTER);
        col.addView(sub, new LinearLayout.LayoutParams(-2, -2));
        col.setClickable(true);
        final FrameLayout discRef = disc;
        col.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) { HoldMenu.tilt(discRef, e, 6f); return false; }
        });
        return col;
    }
}
