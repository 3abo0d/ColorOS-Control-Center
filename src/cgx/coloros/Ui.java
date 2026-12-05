package cgx.coloros;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.Locale;
import java.util.function.IntConsumer;

/** Small settings-sheet building blocks (headers, segmented controls, sliders, color dots, buttons). */
final class Ui {
    static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    static TextView header(Context c, String t) {
        TextView tv = new TextView(c);
        tv.setText(t.toUpperCase(Locale.ROOT));
        tv.setTextColor(0x99FFFFFF);
        tv.setTextSize(12);
        tv.setTypeface(Fonts.semi(c));
        tv.setLetterSpacing(0.06f);
        tv.setPadding(dp(c, 4), dp(c, 18), 0, dp(c, 8));
        return tv;
    }

    private static TextView label(Context c, String t) {
        TextView l = new TextView(c);
        l.setText(t);
        l.setTextColor(Color.WHITE);
        l.setTextSize(15);
        l.setTypeface(Fonts.medium(c));
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private static void paint(TextView[] b, int sel, Context c) {
        for (int i = 0; i < b.length; i++) {
            boolean on = i == sel;
            b[i].setBackground(on ? new Overlay.GlassBg(0xF2FFFFFF, dp(c, 13)) : null);
            b[i].setTextColor(on ? 0xFF1C1C1E : 0xCCFFFFFF);
        }
    }

    static View segmented(final Context c, String label, String[] opts, int sel, final IntConsumer on) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(c, 6), 0, dp(c, 6));
        box.addView(label(c, label), new LinearLayout.LayoutParams(-1, dp(c, 28)));
        LinearLayout seg = new LinearLayout(c);
        seg.setBackground(new Overlay.GlassBg(0x22FFFFFF, dp(c, 16)));
        seg.setPadding(dp(c, 3), dp(c, 3), dp(c, 3), dp(c, 3));
        final TextView[] btns = new TextView[opts.length];
        for (int i = 0; i < opts.length; i++) {
            final int idx = i;
            TextView b = new TextView(c);
            b.setText(opts[i]);
            b.setGravity(Gravity.CENTER);
            b.setTextSize(13);
            b.setTypeface(Fonts.medium(c));
            btns[i] = b;
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { paint(btns, idx, c); on.accept(idx); }
            });
            seg.addView(b, new LinearLayout.LayoutParams(0, dp(c, 34), 1f));
        }
        paint(btns, sel, c);
        box.addView(seg, new LinearLayout.LayoutParams(-1, dp(c, 40)));
        return box;
    }

    static View seek(Context c, final String label, final int min, int max, int cur, final IntConsumer onCommit) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(c, 6), 0, dp(c, 6));
        final TextView l = label(c, label + "  " + cur);
        box.addView(l, new LinearLayout.LayoutParams(-1, dp(c, 28)));
        SeekBar sb = new SeekBar(c);
        sb.setMax(max - min);
        sb.setProgress(cur - min);
        sb.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        sb.setProgressBackgroundTintList(ColorStateList.valueOf(0x4DFFFFFF));
        sb.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) { l.setText(label + "  " + (min + p)); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { onCommit.accept(min + s.getProgress()); }
        });
        box.addView(sb, new LinearLayout.LayoutParams(-1, dp(c, 40)));
        return box;
    }

    static View colors(final Context c, String label, final int[] cols, int current, final IntConsumer on) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(c, 6), 0, dp(c, 6));
        box.addView(label(c, label), new LinearLayout.LayoutParams(-1, dp(c, 28)));
        LinearLayout row = new LinearLayout(c);
        final View[] dots = new View[cols.length];
        for (int i = 0; i < cols.length; i++) {
            final int idx = i;
            View dv = new View(c);
            dv.setBackground(new Overlay.GlassBg(cols[i] == 0 ? 0x55FFFFFF : (0xFF000000 | cols[i]), -1));
            dv.setAlpha(cols[i] == current ? 1f : 0.5f);
            dots[i] = dv;
            dv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    for (int j = 0; j < dots.length; j++) dots[j].setAlpha(j == idx ? 1f : 0.5f);
                    on.accept(cols[idx]);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(c, 34), dp(c, 34));
            lp.rightMargin = dp(c, 12);
            row.addView(dv, lp);
        }
        box.addView(row, new LinearLayout.LayoutParams(-2, dp(c, 40)));
        return box;
    }

    static View button(Context c, String text, final Runnable r) {
        TextView b = new TextView(c);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setTypeface(Fonts.medium(c));
        b.setGravity(Gravity.CENTER);
        b.setBackground(new Overlay.GlassBg(0x26FFFFFF, dp(c, 16)));
        b.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { r.run(); } });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(c, 46));
        lp.topMargin = dp(c, 10);
        b.setLayoutParams(lp);
        return b;
    }
}
