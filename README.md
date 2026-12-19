# ScrcpyWeb

> **Fork & Inspiration:** This project is a fork inspired by **[P6g9YHK6/Miroir](https://github.com/P6g9YHK6/Miroir)**. Miroir pioneered lightweight, completely local phone-to-browser mirroring over Wi-Fi using Android's `MediaProjection` API. This fork re-imagines that idea using **Shizuku + `scrcpy-server`** to add **full remote control**, **Opus audio forwarding**, **clipboard sync**, and **no `MediaProjection` prompt** while keeping the entire stack 100% self-hosted on the phone.

A completely self-hosted Android app that runs **`scrcpy-server` directly on your phone via Shizuku** and serves a zero-dependency **browser-based remote control client** over your local Wi-Fi network.

No PC, no Docker container, no cloud, no accounts, and no `MediaProjection` prompt.

## Features

- **100% On-Device**: Bundles upstream `scrcpy-server-v3.3.1` and serves the browser UI directly from the phone.
- **Full Remote Control**: Multi-touch, mouse click/drag, scroll wheel, right-click = Back, middle-click = Home, keyboard input, navigation keys, volume, power, rotate, notifications, and physical screen-off toggle.
- **Audio Forwarding**: Opus device audio streaming.
- **Clipboard Sync**: Bidirectional clipboard pull/send/paste between browser and phone.
- **Dual-Mode Browser Playback**:
  - **HTTPS (`:8443`)**: Uses **WebCodecs** (`VideoDecoder` + `AudioDecoder`) for ultra-low-latency hardware-accelerated playback (pure-Kotlin self-signed ECDSA P-256 cert with LAN IP SANs).
  - **HTTP (`:8080`)**: Automatic **MSE** fallback (fMP4 H.264 + WebM Opus) so it works immediately with no certificate warning.
- **Security**: 6-digit PIN authentication with brute-force rate limiting, session tokens, and QR code quick-login.
- **Battery Friendly**: Runs on demand — `scrcpy-server` only starts when a browser connects and stops 3 seconds after the last viewer disconnects.
- **Quick Settings Tile**: Toggle the server straight from the notification shade.
- **SELinux-Safe Architecture**: Connects to `scrcpy-server`'s abstract UNIX sockets inside the Shizuku `UserService` (`shell` UID 2000) and bridges them to the app over an authenticated `127.0.0.1` loopback TCP server.

## Requirements

- Android 8.0+ (Android 11+ recommended for Wireless Debugging)
- [Shizuku](https://shizuku.rikka.app/) installed and running

## Quick Start

1. Install the built APK (`app/build/outputs/apk/debug/app-debug.apk`).
2. Start **Shizuku** (via Wireless Debugging or root).
3. Open **ScrcpyWeb**, tap **Grant Shizuku Permission**, and tap **Start Server**.
4. Open the displayed **HTTPS URL** (recommended for WebCodecs) or **HTTP URL** (no cert warning) in any browser on the same Wi-Fi network, or scan the **QR code**.
5. Enter the 6-digit **PIN** shown on your phone (if not using the QR URL).

> **Note on HTTPS:** Because the phone generates a local self-signed certificate for its LAN IP, your browser will show a one-time certificate warning on the `:8443` URL. Accept it once to unlock WebCodecs ultra-low latency.

## Project Structure

- `app/src/main/java/io/github/scrcpyweb/`
  - `shizuku/` — Shizuku `UserService` (`ScrcpyShellService`) + authenticated loopback bridge
  - `scrcpy/` — `scrcpy-server-v3.3.1` binary protocol, H.264 SPS parser, session manager
  - `server/` — Pure-Kotlin ECDSA P-256 self-signed X.509 v3 cert generator, PIN auth, RFC 6455 WebSocket, dual HTTP/HTTPS server
  - `service/` — Foreground service (`MirrorService`) & Quick Settings tile (`MirrorTileService`)
- `app/src/main/assets/web/` — Zero-dependency ES-module browser client (WebCodecs + MSE fMP4/WebM fallback)
- `app/src/main/assets/scrcpy-server` — Upstream `scrcpy-server-v3.3.1`
- `web-tests/` — Node.js unit tests for SPS parsing, fMP4/WebM muxing, and scrcpy control encoders

## Building & Testing

```bash
# Browser JS syntax check & unit tests
node --test web-tests/*.test.mjs

# Android JVM unit tests & debug APK
GRADLE_USER_HOME=.gradle-home ANDROID_HOME=.android-sdk ./gradlew testDebugUnitTest assembleDebug
```

The debug APK is written to:
`app/build/outputs/apk/debug/app-debug.apk`

## Credits & Licenses

- **[P6g9YHK6/Miroir](https://github.com/P6g9YHK6/Miroir)** — Original concept and upstream fork origin (`MPL-2.0`, see [LICENSE](LICENSE))
- **[Genymobile/scrcpy](https://github.com/Genymobile/scrcpy)** — Bundled `scrcpy-server-v3.3.1` (`Apache-2.0`)
- **[RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)** — Rootless ADB/shell privilege bridge (`Apache-2.0`)
- **[zxing/zxing](https://github.com/zxing/zxing)** — On-device QR code generation (`Apache-2.0`)

