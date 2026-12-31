package cgx.coloros;

import android.content.Context;
import android.graphics.Color;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import de.robv.android.xposed.XposedHelpers;
import java.util.Locale;

/** Big connectivity control for the full-screen connectivity page: icon disc, title and live state. */
final class ConnCard extends FrameLayout {
    final Object tile;
    private final Overlay.GlassBg discBg;
    private final Icons.V iconV;
    private final TextView title, sub;

    final boolean wideCard;
    private final FrameLayout discView;
    private int fxKey = -1;

    ConnCard(Context c, final ClassLoader cl, Object tile, boolean wide, int w, int h) {
        super(c);
        this.tile = tile;
        this.wideCard = wide;
        final float d = c.getResources().getDisplayMetrics().density;
        setBackground(new Overlay.GlassBg(0x1CFFFFFF, wide ? -1 : Math.round(34 * d)));
        Glassify.apply(this, wide ? -1f : Math.round(34 * d), true, false);
        int dia = Math.round((wide ? 46 : 54) * d);
        FrameLayout disc = new FrameLayout(c);
        discView = disc;
        discBg = new Overlay.GlassBg(0x44FFFFFF, -1);
        discBg.flat = true;
        disc.setBackground(discBg);
        iconV = new Icons.V(c, "layout-grid", Color.WHITE);
        int inner = Math.round(dia * 0.64f);
        disc.addView(iconV, new FrameLayout.LayoutParams(inner, inner, Gravity.CENTER));
        int pad = Math.round(16 * d);
        FrameLayout.LayoutParams dl = new FrameLayout.LayoutParams(dia, dia);
        if (wide) { dl.gravity = Gravity.START | Gravity.CENTER_VERTICAL; dl.leftMargin = Math.round(14 * d); }
        else { dl.gravity = Gravity.TOP | Gravity.START; dl.leftMargin = pad; dl.topMargin = pad; }
        addView(disc, dl);
        LinearLayout txt = new LinearLayout(c);
        txt.setOrientation(LinearLayout.VERTICAL);
        title = new TextView(c);
        title.setTextColor(Color.WHITE); title.setTextSize(wide ? 16 : 18); title.setTypeface(Fonts.semi(c));
        title.setSingleLine(true); title.setEllipsize(TextUtils.TruncateAt.END);
        sub = new TextView(c);
        sub.setTextColor(0xA6FFFFFF); sub.setTextSize(13); sub.setTypeface(Fonts.regular(c));
        sub.setSingleLine(true); sub.setEllipsize(TextUtils.TruncateAt.END);
        txt.addView(title);
        txt.addView(sub);
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(-1, -2);
        if (wide) { tl.gravity = Gravity.CENTER_VERTICAL | Gravity.START; tl.leftMargin = Math.round(14 * d) + dia + Math.round(12 * d); tl.rightMargin = pad; }
        else { tl.gravity = Gravity.BOTTOM | Gravity.START; tl.leftMargin = pad; tl.rightMargin = pad; tl.bottomMargin = pad; }
        addView(txt, tl);
        setClickable(true);
        setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    v.animate().cancel();
                    v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(120L).start();
                } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(620L).setInterpolator(new Overlay.Spring(0.42f, 13.5f)).start();
                }
                return false;
            }
        });
        final Object t = tile;
        setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { Overlay.tileCall(cl, t, "click"); }
        });
        setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { Overlay.tileCall(cl, t, "longClick"); return true; }
        });
    }

    /** Small up/down chevron pair shown after the state text of cards that open a chooser. */
    static final class Chev extends android.graphics.drawable.Drawable {
        final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        Chev() { p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeCap(android.graphics.Paint.Cap.ROUND); p.setStrokeJoin(android.graphics.Paint.Join.ROUND); p.setColor(0xB3FFFFFF); }
        @Override public void draw(android.graphics.Canvas c) {
            android.graphics.Rect b = getBounds();
            float w = b.width(), h = b.height();
            p.setStrokeWidth(Math.max(1.4f, h * 0.11f));
            android.graphics.Path a = new android.graphics.Path();
            a.moveTo(b.left + w * 0.12f, b.top + h * 0.40f); a.lineTo(b.left + w * 0.5f, b.top + h * 0.14f); a.lineTo(b.left + w * 0.88f, b.top + h * 0.40f);
            a.moveTo(b.left + w * 0.12f, b.top + h * 0.62f); a.lineTo(b.left + w * 0.5f, b.top + h * 0.88f); a.lineTo(b.left + w * 0.88f, b.top + h * 0.62f);
            c.drawPath(a, p);
        }
        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(android.graphics.ColorFilter f) { }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    void apply(Object st) {
        int state = 1;
        String label = "", secondary = "";
        try { state = XposedHelpers.getIntField(st, "state"); } catch (Throwable ignore) { }
        try { Object l = XposedHelpers.getObjectField(st, "label"); if (l != null) label = String.valueOf(l); } catch (Throwable ignore) { }
        try { Object s = XposedHelpers.getObjectField(st, "secondaryLabel"); if (s != null) secondary = String.valueOf(s); } catch (Throwable ignore) { }
        String spec = Overlay.specOf(tile);
        String nm = Icons.nameFor(spec + " " + label.toLowerCase(Locale.ROOT));
        if (nm == null) nm = "layout-grid";
        boolean active = state == 2;
        if ("plane".equals(nm)) {   // same source of truth as the main panel
            active = android.provider.Settings.Global.getInt(getContext().getContentResolver(), android.provider.Settings.Global.AIRPLANE_MODE_ON, 0) == 1;
            state = active ? 2 : 1;
            secondary = active ? "On" : "Off";
        }
        iconV.setName(nm);
        iconV.setColor(Color.WHITE);
        discBg.setFill(active ? Icons.colorFor(nm) : 0x44FFFFFF);
        title.setText("moon".equals(nm) ? "Focus" : (label.isEmpty() ? Overlay.TileBtn.displayFallbackLabel(spec) : label));
        if (secondary.isEmpty()) secondary = state == 0 ? "" : (active ? "On" : "Off");
        String sk = (spec + " " + label).toLowerCase(Locale.ROOT);
        if (!wideCard && !secondary.isEmpty() && (sk.contains("wifi") || sk.contains("wlan") || sk.contains("bluetooth") || sk.contains("share") || sk.contains("bt"))) {
            android.text.SpannableString ss = new android.text.SpannableString(secondary + "  ");
            Chev ch = new Chev();
            int hpx = Math.max(10, Math.round(sub.getTextSize()));
            ch.setBounds(0, 0, Math.round(hpx * 0.7f), hpx);
            ss.setSpan(new android.text.style.ImageSpan(ch, android.text.style.ImageSpan.ALIGN_BASELINE), ss.length() - 1, ss.length(), 0);
            sub.setText(ss);
        } else sub.setText(secondary);
        setAlpha(state == 0 ? 0.5f : 1f);
        TileFx.skin(discView, null, nm, active);
        if (state != 0) {
            int now = active ? 1 : 0;
            if (fxKey >= 0 && fxKey != now) TileFx.play(this, discView, iconV, new Overlay.SpecIcon(spec + " " + label.toLowerCase(Locale.ROOT), Color.WHITE), nm, active);
            fxKey = now;
        }
    }
}
