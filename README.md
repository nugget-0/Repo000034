# Nugget Toolbox

An Android app full of device checks, encoders and decoders, made of one web page (`app/src/main/assets/index.html`) inside a WebView.

**Download the latest APK:** https://github.com/nugget-0/repo000034/releases/latest/download/NuggetToolbox.apk

Every push to `main` builds a new APK with GitHub Actions and publishes it as a release. All builds are signed with the same key (`app/nugget.keystore`), so a new APK installs over the old one.

## Tools

- **Device:** overview, screen and refresh rate, battery, network, GPU, storage, sensors with bubble level and GPS, media and voices, feature support, touch test, dead pixel test, keyboard test, performance and CPU benchmark, speaker tones and vibration
- **Encode & decode:** Base64, Base64URL, URL, HTML entities, hex, binary, Unicode escapes, Morse, ROT13, Caesar, Atbash, A1Z26, reverse
- **Convert & generate:** hashes (MD5, CRC32, SHA), JWT decoder, number bases, timestamps, colours, JSON, text tools, UUIDs and passwords, file inspector
- **Floating tools:** a bubble that floats over any app (needs "Display over other apps") and opens a small resizable window with a calculator, notes, stopwatch and countdown, unit converter, on-screen ruler, crosshair overlay and quick decoders. Its page is `app/src/main/assets/overlay.html` and auto-updates like the main page.
- **1000% battery:** shows the real battery ×10 on the status bar (873% = 87.3%), with a box to set how many zeros the max has (2 = 100%, 4 = 10000%, no real limit; digits finer than the phone measures count down smoothly at the real drain speed), rows setting with shrink-to-fit, and fake extras: network type text like 10G with data arrows, signal bars (any count) and custom text, and with the last digit worked out from the charge counter. Runs as an accessibility service (`BatteryService.java`) because only accessibility overlays can draw on the status bar; turn it on under Settings → Accessibility → Installed apps.
- **Status bar widgets:** battery temperature (°C/°F), a fake Wi-Fi icon (any number of rings, data arrows) and a clock with seconds and milliseconds, each on the left or right side its own overlay with its own position, size and colour. Same accessibility service as the 1000% battery.
- **Extra dim:** a dark (optionally warm) layer over the whole screen to go below the lowest brightness, capped at 95%, with an "Extra dim" quick settings tile (`DimTileService.java`). Uses the same accessibility service.
