package cgx.coloros;

import android.content.Context;
import android.graphics.Typeface;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Inter (SIL OFL) bundled in the module APK assets; falls back to system fonts if loading fails. */
final class Fonts {
    static String modulePath;
    private static final String[] FILES = {"Inter-Regular.ttf", "Inter-Medium.ttf", "Inter-SemiBold.ttf"};
    private static final Typeface[] cache = new Typeface[3];
    private static boolean failed;

    static Typeface regular(Context c) { return get(c, 0); }
    static Typeface medium(Context c) { return get(c, 1); }
    static Typeface semi(Context c) { return get(c, 2); }

    static int mode; // 0 Inter, 1 system font, 2 custom file in Download
    private static Typeface customTf;
    private static boolean customTried;

    private static Typeface weighted(Typeface base, int i) { return Typeface.create(base, i == 0 ? 400 : (i == 1 ? 500 : 600), false); }

    private static Typeface special(int i) {
        if (mode == 1) return weighted(Typeface.DEFAULT, i);
        if (mode == 2) {
            if (!customTried) {
                customTried = true;
                try { customTf = Typeface.createFromFile("/sdcard/Download/cc-font.ttf"); }
                catch (Throwable t) { customTf = null; Hook.log("custom font: " + t); }
            }
            if (customTf != null) return weighted(customTf, i);
        }
        return null;
    }

    private static synchronized Typeface get(Context c, int i) {
        Typeface sp = special(i);
        if (sp != null) return sp;
        if (cache[i] != null) return cache[i];
        if (!failed) {
            try {
                File f = extract(c, FILES[i]);
                Typeface t = f == null ? null : Typeface.createFromFile(f);
                if (t != null) { cache[i] = t; return t; }
                failed = true;
            } catch (Throwable t) { failed = true; Hook.log("font load failed, using system font: " + t); }
        }
        Typeface fb;
        if (i == 0) fb = Typeface.DEFAULT;
        else if (i == 1) fb = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        else fb = Typeface.create(Typeface.create("sans-serif-medium", Typeface.NORMAL), 600, false);
        cache[i] = fb;
        return fb;
    }

    private static String findModulePath() {
        if (modulePath != null && new File(modulePath).exists()) return modulePath;
        try {
            Matcher m = Pattern.compile("(/[^\\s:\\]\\[\"]*cgx\\.coloros[^\\s:\\]\\[\"]*\\.apk)").matcher(String.valueOf(Hook.class.getClassLoader()));
            if (m.find()) return m.group(1);
        } catch (Throwable ignore) { }
        return null;
    }

    private static File extract(Context c, String name) throws Exception {
        String path = findModulePath();
        if (path == null) return null;
        File dir = new File(c.getCacheDir(), "cgx_fonts");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, name);
        try (ZipFile zf = new ZipFile(path)) {
            ZipEntry e = zf.getEntry("assets/fonts/" + name);
            if (e == null) return null;
            if (out.exists() && out.length() == e.getSize()) return out;
            try (InputStream in = zf.getInputStream(e); FileOutputStream fo = new FileOutputStream(out)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
            }
        }
        return out;
    }
}
