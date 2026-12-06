# ColorOS Control Center — version 3.3.0 (version code 33)

LSPosed module for ColorOS 16 / SystemUI 16.00.14 on OPPO CPH2781. Application ID remains `cgx.coloros.cc`; LSPosed scope remains `com.android.systemui`.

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

GitHub Actions uses Gradle 8.9 and Java 17. The workflow checks package `cgx.coloros.cc`, version code `33`, version name `3.3.0-motion-blur`, and APK signing.

Device testing is still required for the live backdrop blur and animation feel on ColorOS 16.
