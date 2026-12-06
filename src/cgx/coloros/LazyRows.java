package cgx.coloros;

import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewParent;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** v4.4.0: sheets open with only the visible rows built; slow lookups run off the UI thread. */
final class LazyRows {
    static final ExecutorService IO = Executors.newFixedThreadPool(2);
    static final Handler MAIN = new Handler(Looper.getMainLooper());

    private LazyRows() { }

    private static void add(LinearLayout col, List<Supplier<View>> items, int[] next, int n) {
        for (int i = 0; i < n && next[0] < items.size(); i++) {
            try { col.addView(items.get(next[0]++).get()); } catch (Throwable t) { Hook.log("lazy row: " + t); }
        }
    }

    /** Builds `first` rows now and the rest a few per frame once the sheet has landed. */
    static void later(final LinearLayout col, final List<Supplier<View>> items, int first) {
        final int[] next = {0};
        add(col, items, next, first);
        col.postDelayed(new Runnable() {
            @Override public void run() {
                add(col, items, next, 3);
                if (next[0] < items.size()) col.postDelayed(this, 16L);
            }
        }, 420L);
    }

    /** Builds `first` rows now and more only as the user scrolls towards the end (for long lists). */
    static void onScroll(final LinearLayout col, final List<Supplier<View>> items, int first) {
        final int[] next = {0};
        add(col, items, next, first);
        ViewParent p = col.getParent();
        if (!(p instanceof ScrollView)) { add(col, items, next, items.size()); return; }
        final ScrollView sv = (ScrollView) p;
        sv.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            @Override public void onScrollChange(View v, int x, int y, int ox, int oy) {
                if (next[0] < items.size() && col.getHeight() - y - sv.getHeight() < sv.getHeight()) add(col, items, next, 6);
            }
        });
    }
}
