# ColorOS Control Center replacement (stage1 package / release track)

LSPosed module for ColorOS 16 SystemUI 16.00.14. The module replaces the separated Quick Settings panel visuals while invoking ColorOS QSTile objects for native actions.

## Included in this source update

- Narrower, centered layout with reduced spacing and smaller header proportions.
- Native-child transform mirroring to help the replacement follow the separated panel's half-swipe motion.
- Persistent tile ordering editor (gear menu → Reorder tiles). A custom order fills the four connectivity positions, the next four large controls, then the remaining tile grid.
- Active-state semantic accent colors inspired by iOS system colors.
- Media card tap-through using the active MediaSession's session activity or app launch intent.
- Reduced overlay tint; the module does not create a second blur layer. ColorOS still owns the compositor blur.

## Build compatibility

The application ID, package namespace, APK filename (`ColorOS-CC-stage1.apk`), release tag (`v0.1-stage1`) and existing debug signing configuration are intentionally preserved. The version code is incremented to 6 so Android can accept it as an in-place update when the signing certificate matches the installed build.

The checked-in keystore and password are used by the existing Gradle signing configuration. Keep the repo private and restrict access: anyone with both files can sign an APK as this application.

## Limits

The media card opens the active player app when the active media session exposes a session activity or launchable package. This cannot guarantee a particular app's full-screen player UI if that app does not expose one. The ColorOS system blur radius is not changed because the relevant ColorOS blur hook/setting has not been validated on this SystemUI build. The transform mirroring uses the largest measured native panel child and must be tested on-device.

Scope: `com.android.systemui`. Logs use `[CGX]`. Disable overlay with `su -c 'setprop debug.cgx.cc 0'` then restart SystemUI; re-enable with `su -c 'setprop debug.cgx.cc 1'`.
