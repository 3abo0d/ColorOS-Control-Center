<p align="center"><img src="docs/logo.png" width="160" alt="ColorOS Control Center logo"></p>

<h1 align="center">ColorOS Control Center</h1>

<p align="center">An iOS-style Control Center for ColorOS 16, built as an LSPosed module.</p>

<p align="center"><a href="https://github.com/3abo0d/ColorOS-Control-Center/releases/download/v0.1-stage1/ColorOS-CC-stage1.apk"><b>Download the latest APK (v4.28.1)</b></a></p>

> **Where the latest code is:** the newest version, with the iOS-style icons, is on the [`ios-icons`](https://github.com/3abo0d/ColorOS-Control-Center/tree/ios-icons) branch. `main` holds the older 4.8.1 source. Build from `ios-icons`.

## Features

- Liquid glass tiles (GPU shader with blur, edge lensing and a lit rim) over a blurred backdrop
- iOS-style icons with per-toggle animations: airplane, flashlight, ringer, Wi-Fi, Bluetooth and more
- Menus that grow out of the tile you hold
- Media card and player with an output picker (phone, buds, watch)
- Ringer and Do Not Disturb: tap to cycle, hold for the menu
- Built-in flashlight tile with a brightness slider
- Connectivity page, live signal bars, editable layout, app shortcut tiles
- Opens from the status icons on the right

## Requirements

- Rooted phone with LSPosed
- ColorOS 16
- Tested only on the OPPO CPH2781 with SystemUI 16.00.14. Other devices and builds may not work.

## Install

1. Back up your phone and know how to disable an LSPosed module if System UI crashes.
2. Install the APK.
3. Enable the module in LSPosed with the scope **System UI** (`com.android.systemui`).
4. Restart System UI or reboot.

To remove it, disable the module in LSPosed and restart System UI.

## Reporting a problem

Open an [issue](https://github.com/3abo0d/ColorOS-Control-Center/issues) with your phone model, ColorOS version, SystemUI version, module version, the steps to reproduce it, and the LSPosed log.

## Building

Gradle 8.9 and Java 17: `gradle assembleDebug`. GitHub Actions builds every push.

## Credits and notes

- Base icons: [Google Material Symbols](https://github.com/google/material-design-icons) (Apache 2.0), plus custom iOS-style icons drawn for this module
- Font: [Inter](https://github.com/rsms/inter) (SIL OFL)
- Not affiliated with Apple or OPPO.
- Use at your own risk.
