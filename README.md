# ColorOS Control Center — version 0.7.0-tile-visibility-fix (version code 9)

LSPosed module for ColorOS 16 / SystemUI 16.00.14 on OPPO CPH2781. It replaces the separated QS panel visuals and uses ColorOS QSTile objects for real toggle actions.

## Changes in version 7

- Defers first overlay build until ColorOS exposes a non-empty QSTile list; native controls remain visible during initialization.
- Prevents empty tile circles when an OPlus tile drawable is temporarily unavailable by using a per-spec vector fallback icon.
- Adds a persistent multi-select tile visibility editor (hide/show existing current QS tiles) and a separate reorder flow.
- Makes the full media card open an in-module expanded player with artwork, track/artist, seek bar, previous/play/next and optional app handoff.
- Polls for active media sessions while the panel is visible so a session started after opening can appear.
- Reduces tile/card glass tint and rim intensity without touching unverified global ColorOS blur properties.
- Reduces tile diameter and centers the grid while preserving the 4-column layout.
- Keeps the connectivity and common-control slots assigned by tile spec even after custom ordering, so enabling reorder cannot put arbitrary tiles into those special positions.
- Skips entries without a stable tile spec and falls back to a vector glyph when a tile drawable reports no intrinsic size, reducing blank tile surfaces.
- Adds a fallback launch search for common installed music players when the active media session does not publish a launch activity.
- Uses per-control semantic active colors; volume fill turns iOS blue above 60%.

## Preserved

- Application ID: `cgx.coloros.cc`
- APK output name: `ColorOS-CC-stage1.apk`
- Release tag: `v0.1-stage1`
- Signing config/keystore: existing `cgx-release.jks`, alias `cgx`
- LSPosed scope: `com.android.systemui`

Version code is now 9 and version name `0.7.0-tile-visibility-fix`. In-place update requires the signing certificate SHA-256 to match the installed version. The workflow verifies the APK signature but cannot compare with your phone's installed cert unless you provide its fingerprint.

## Notes

The tile editor manages visibility/order among ColorOS QS tile objects already present in `getCurrentQSTiles`; it does not create unsupported native tiles that ColorOS has not loaded. The expanded player uses Android `MediaController` transport controls; a music app handoff is optional and depends on the active session publishing a session activity or launchable package. The exact system compositor blur radius is not changed because no validated ColorOS 16 blur-radius hook is present in this source. This revision lowers the overlay glass tint only; it does not claim to lower the underlying system blur. The core connectivity and common-control slots remain spec-assigned; the editor reorders the remaining available tiles and manages visibility. The UI uses Android's system sans-serif face and native/vector glyph fallback; it does not redistribute Apple's proprietary SF Pro or SF Symbols assets.

Disable overlay: `su -c 'setprop debug.cgx.cc 0'` then restart SystemUI. Re-enable with `su -c 'setprop debug.cgx.cc 1'`.


## Version 8 geometry update (Samsung reference measurements)

The reference APK was inspected at DEX level. Its `dev.flexy.controlcenter.CCView` static fields include `U=68.43`, `GAP=14.99`, `OPEN_SCALE=0.92`, `ROW_SCALE=0.96`, and `LONG_PRESS_MS=350`. The ColorOS adaptation uses a 68dp default tile unit and 15dp default gutter, with the same 4-column Apple composition. The total content width is calculated from tile size, spacing, and margins and centered in the available SystemUI width; the previous arbitrary 0.88 width and 0.74 cell-size shrink were removed.

The gear menu now includes a live tile-size/spacing preference dialog (56–80dp tile unit, 8–24dp gutter) and a one-tap Samsung-reference reset. Common system controls use a consistent custom vector glyph set; unknown/custom tiles retain their ColorOS-provided drawable when available and use a neutral grid fallback rather than the previous generic face. Tile press scale is adjusted to 0.92 with a longer settle animation based on the reference's press/open values.

No Samsung-specific APIs or proprietary code are copied into the ColorOS hook. The geometry and interaction measurements are adapted as parameters. The reference APK did not contain a standalone drawable/font asset folder; it uses DEX-side glyph/symbol handling and external font loading. The current build therefore keeps original ColorOS drawables for unrecognized custom tiles and original vector glyphs for common controls.


## Version 0.7.0 tile visibility fix

- Fixed the replacement overlay visibility loop: native QS children are intentionally hidden, so their `INVISIBLE` state and alpha must not be copied back onto the replacement overlay. Native translation, scale, and rotation are still mirrored. The pager/parent remains responsible for showing or hiding the full panel.
- Media card construction is isolated from the tile grid. If media initialization fails, a simple Music placeholder is added and the remaining real ColorOS tiles still build.
- Media session callbacks are unregistered and the old controller reference is cleared when the panel stops, allowing callback registration again on the next open.
- The native ColorOS tile objects and click/long-press actions are retained. Background blur behavior is unchanged.
