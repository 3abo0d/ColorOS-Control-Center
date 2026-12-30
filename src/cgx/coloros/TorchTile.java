package cgx.coloros;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;

/**
 * Our own flashlight control, used when SystemUI offers no torch tile. It answers the same calls the panel makes on a
 * QSTile (spec, state, listening), so it can be placed, moved and removed like any other tile.
 */
public final class TorchTile {
    public static final class State {
        public int state = 1;
        public CharSequence label = "Flashlight", secondaryLabel = "";
        public Object icon, iconSupplier;
    }

    private static TorchTile instance;
    static Runnable changed;

    private final CameraManager cm;
    private String id;
    private boolean on;

    private TorchTile(Context c) {
        cm = (CameraManager) c.getApplicationContext().getSystemService(Context.CAMERA_SERVICE);
        try {
            for (String s : cm.getCameraIdList()) {
                Boolean has = cm.getCameraCharacteristics(s).get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (has != null && has) { id = s; break; }
            }
            cm.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override public void onTorchModeChanged(String camera, boolean enabled) {
                    if (!camera.equals(id)) return;
                    on = enabled;
                    if (changed != null) changed.run();
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (Throwable t) { Hook.log("torch: " + t); }
    }

    static TorchTile get(Context c) {
        if (instance == null) instance = new TorchTile(c.getApplicationContext() != null ? c.getApplicationContext() : c);
        return instance.id == null ? null : instance;
    }

    void toggle() {
        try { cm.setTorchMode(id, !on); } catch (Throwable t) { Hook.log("torch toggle: " + t); }
    }

    public String getTileSpec() { return "flashlight"; }
    public boolean isAvailable() { return true; }
    public State getState() {
        State s = new State();
        s.state = on ? 2 : 1;
        s.secondaryLabel = on ? "On" : "Off";
        return s;
    }
    public void setListening(Object who, boolean listening) { }
    public void addCallback(Object callback) { }
    public void removeCallback(Object callback) { }
}
