# ColorOS Control Center backend (stage 1)

LSPosed module, scope: System UI (ColorOS 16.0.5, SystemUI 16.00.14).

Stage 1 = probe + glass rim on the *native* FluidGlass backgrounds. Blur stays ColorOS's own
compositor blur. Logs are prefixed `[CGX]` in the LSPosed log.

All ColorOS code lives in package `cgx.coloros` so it can be dropped into the Samsung
`dev.flexy.controlcenter` source later as its ColorOS backend.

Props: see the header comment in `Hook.java` (`debug.cgx.*`).
