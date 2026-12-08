# ColorOS Control Center — version 4.7.0 (version code 47)

LSPosed module for ColorOS 16 / SystemUI 16.00.14 on OPPO CPH2781. Application ID remains `cgx.coloros.cc`; LSPosed scope remains `com.android.systemui`.

## v4.7.0 changes

See V4.7.0-CHANGELOG.txt: in-panel output picker (phone / buds / watch) on the music page and media popup; smoother live-blur paging from the right bar; new "Live blur returns after paging" setting (Fast / Normal / 1 sec).

## v4.6.0 changes

Media popup uses neutral glass; page fly-in reverted to the previous version.

## v4.5.0 changes

Lighter menu animations, shorter hold, rail haptic and tilt, new open and close motion, media popup fix.

## v4.4.0 changes

See V4.4.0-CHANGELOG.txt: performance fixes for blur, sheet opening and background zoom.

## v4.3.0 changes

See V4.3.0-CHANGELOG.txt: live blur replaced by a captured, pre-blurred backdrop (one capture, one blur, no per-frame cost).

## v4.2.0 changes

See V4.2.0-CHANGELOG.txt: frozen blurred snapshot behind menus (fps-friendly), spring timings from the reference module.

## v4.1.0 changes

See V4.1.0-CHANGELOG.txt: background depth zoom, fly-in / fly-out menus and sheets, page fly-in from the bar, glass glint, drag-to-close sheets, fly feel presets.

## v3.3.0 changes

- Stabilizes live glass during page motion by avoiding forced off-screen hardware layers while platform backdrop blur is enabled.
- Removes the artificial page-opacity fade that caused visible brightness/color changes while swiping; adds a restrained page hinge tilt instead.
- Adds sequential, lightly springing row entrances to tile menus and settings/add sheets.
- Refines sheet tilt and the source-anchored menu expansion.
- Gives the expanded media player a live backdrop-blur fallback when there is no active track/artwork, with a soft gradient fallback if the ROM denies backdrop blur.
- Stops treating empty/stopped media sessions as active; paused sessions with real track metadata remain available.
- Reorders the default full connectivity page to two compact hero cards followed by wide connectivity rows, while preserving user-saved layouts.

## Preserved

- Existing module package, LSPosed scope, signing configuration, fonts, tile preferences, edit behavior, and v3.2.0 connectivity-block fixes.
- Existing user-customized connectivity ordering is not overwritten.

## Build

GitHub Actions uses Gradle 8.9 and Java 17. The workflow checks package `cgx.coloros.cc`, version code `46`, version name `4.6.0`, and APK signing.

Device testing is still required for the live backdrop blur and animation feel on ColorOS 16.
