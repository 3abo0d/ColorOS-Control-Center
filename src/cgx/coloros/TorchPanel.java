package cgx.coloros;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;

/** The held flashlight: a tall brightness slider with the light above it, as on iOS. */
final class TorchPanel extends View {
    private final CameraManager cm;
    private final float d;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final RectF track = new RectF();
    private String id;
    private int max = 1, sent = -1;
    private float level;

    TorchPanel(Context c, boolean on) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        cm = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
        try {
            for (String s : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(s);
                Boolean has = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (has == null || !has) continue;
                if (id == null) id = s;
                if (Build.VERSION.SDK_INT >= 33) {
                    Integer m = ch.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
                    if (m != null && m > max) { max = m; id = s; }
                }
            }
        } catch (Throwable t) { Hook.log("torch panel: " + t); }
        level = on ? 1f : 0f;
        if (on && max > 1 && Build.VERSION.SDK_INT >= 33) {
            try { level = cm.getTorchStrengthLevel(id) / (float) max; } catch (Throwable ignore) { }
        }
    }

    @Override protected void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), Math.round(430 * d));
    }

    @Override protected void onDraw(Canvas c) {
        float cx = getWidth() / 2f, half = 52 * d;
        track.set(cx - half, 128 * d, cx + half, 384 * d);
        if (level > 0f) TorchBeam.draw(c, cx, track.top + 8 * d, 26 * d, 0f, 0.45f + 0.55f * level, 0.35f + 0.65f * level);

        clip.reset();
        clip.addRoundRect(track, 40 * d, 40 * d, Path.Direction.CW);
        c.save();
        c.clipPath(clip);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x66303034);
        c.drawRect(track, p);
        p.setColor(0xF5FFF6E2);
        c.drawRect(track.left, track.bottom - track.height() * level, track.right, track.bottom, p);
        c.restore();
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(d); p.setColor(0x55FFFFFF);
        c.drawRoundRect(track, 40 * d, 40 * d, p);
        p.setStyle(Paint.Style.FILL);
        Icons.draw(c, "flashlight", cx, track.bottom - 42 * d, 40 * d, level > 0.2f ? 0xFFE0A030 : 0xFFFFFFFF);

        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Fonts.semi(getContext()));
        p.setTextSize(17 * d); p.setColor(0xFFFFFFFF);
        c.drawText("Flashlight", cx, 410 * d, p);
        p.setTextSize(13 * d); p.setColor(0x99FFFFFF);
        c.drawText(level <= 0f ? "Off" : max > 1 ? Math.round(level * 100) + "%" : "On", cx, 428 * d, p);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN && (e.getY() < 100 * d || e.getY() > 390 * d)) return false;
        if (a == MotionEvent.ACTION_DOWN && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
            float v = Math.max(0f, Math.min(1f, (384 * d - e.getY()) / (256 * d)));
            set(max > 1 ? v : v > 0.5f ? 1f : 0f);
        }
        return true;
    }

    private void set(float v) {
        level = v;
        invalidate();
        int step = v <= 0.02f ? 0 : Math.max(1, Math.round(v * max));
        if (step == sent || id == null) return;
        sent = step;
        HoldMenu.buzz(this, android.os.VibrationEffect.EFFECT_TICK);
        try {
            if (step == 0) cm.setTorchMode(id, false);
            else if (max > 1 && Build.VERSION.SDK_INT >= 33) cm.turnOnTorchWithStrengthLevel(id, step);
            else cm.setTorchMode(id, true);
        } catch (Throwable t) { Hook.log("torch level: " + t); }
    }
}
