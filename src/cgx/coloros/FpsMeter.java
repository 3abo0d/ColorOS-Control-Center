package cgx.coloros;

import android.content.Context;
import android.graphics.Color;
import android.view.Choreographer;
import android.widget.TextView;

/** Tiny live FPS badge (Settings > FPS counter) so blur and tilt changes can be judged by number, not feel. */
final class FpsMeter extends TextView implements Choreographer.FrameCallback {
    private long start;
    private int frames;

    FpsMeter(Context c) {
        super(c);
        setTag("fps");
        setTextColor(Color.WHITE);
        setTextSize(11f);
        setBackgroundColor(0x99000000);
        int p = Math.round(5 * c.getResources().getDisplayMetrics().density);
        setPadding(p, p / 2, p, p / 2);
        setText("-- fps");
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        start = 0; frames = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        Choreographer.getInstance().removeFrameCallback(this);
    }

    @Override public void doFrame(long t) {
        if (start == 0) start = t;
        frames++;
        long el = t - start;
        if (el >= 500000000L) {
            setText(Math.round(frames * 1e9 / el) + " fps");
            start = t; frames = 0;
        }
        Choreographer.getInstance().postFrameCallback(this);
    }
}
