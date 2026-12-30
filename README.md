# Sendspin TV

A minimal fullscreen [Sendspin](https://github.com/Sendspin/spec) v1 client & Home launcher for **Android TV** and **LineageOS-based Android TV**.

Designed as a clean, always-ready "TV channel" display for Music Assistant (including Audiobookshelf podcasts): it shows only **album art, title, artist, and synchronized playback time** — all playback, queue, and volume controls stay on the Sendspin server.

## Features

- **Minimal Fullscreen UI:** Near-fullscreen album art (`1024×1024`), title, artist (falls back to `album_artist` / `album` for podcasts), and live extrapolated elapsed/total (or `-remaining`) time with an optional full-bleed pre-blurred cover art backdrop, gentle pause dimming (after 10s paused), night screen-off listening mode (**D-Pad Down**), transient 1.6s volume/mute confirmation pill, and OLED burn-in pixel shift. No permanent playback buttons or system bars.
- **Always-Ready Home Launcher, Foreground Service & Read-Only `MediaSession`:** Declares `HOME` + `DEFAULT` alongside `LEANBACK_LAUNCHER` and `LAUNCHER`, runs the Sendspin listener inside a persistent `mediaPlayback` foreground service (auto-started on boot), publishes read-only metadata/state to Android's system `MediaSession` (for Home Assistant / HDMI-CEC visibility), wakes the display and snaps back to the foreground automatically when Music Assistant starts playback, and fades the idle screen to pure black after 2 minutes of inactivity.
- **Network Auto-Recovery:** Watches Android `ConnectivityManager` network changes to automatically refresh its displayed IP and re-advertise `_sendspin._tcp.` over mDNS after Wi-Fi/Ethernet drops or router reboots.
- **Spec-Compliant Sendspin v1 Protocol:**
  - Roles: `player@v1`, `metadata@v1`, `artwork@v1` (no `controller@v1`).
  - **Noise `KKpsk2`** (`25519_ChaChaPoly_SHA256`) with in-band re-handshake.
  - Supports **Unpaired Access** (enabled by default for quick Music Assistant approval), **Dynamic Pairing Code** (`CPACE-X25519-SHA512` with both 6-digit and `SP:1` **QR code** emission + out-channel hold), and **Pairing PSK** (`SP:0...` token).
  - **Server-initiated by default:** Listens on port `8928` (`/sendspin`) and advertises `_sendspin._tcp.` via mDNS (`NsdManager`). Optional client-initiated mode (`ws://host:8927/sendspin` or `_sendspin-server._tcp.` discovery) available in setup.
  - **Lossless FLAC & PCM Playback:** Advertises 48 kHz / 16-bit stereo **FLAC** (decoded via Android's built-in AOSP `MediaCodec`) with **PCM** fallback, 2D Kalman clock synchronization, discrete frame insert/drop soft drift correction, empirical Wi-Fi jitter adaptation (`min_buffer_ms`), per-output-route `output_delay_ms` persistence (HDMI / Bluetooth / USB / Optical), smooth perceptual volume ramping, and a live diagnostics strip inside Setup.
- **Zero Google Play Services & OTA Self-Updates:** Pure Kotlin, Jetpack Compose, BouncyCastle, Java-WebSocket, OkHttp, and ZXing QR — works out of the box on LineageOS TV and AOSP builds (`minSdk = 26`), with one-click OTA updates directly from GitHub Releases inside Setup.

## Controls

- **Back:** Opens a clean overlay with an **App Launcher**, **Sendspin Setup**, and **TV Settings** shortcut (press **Back** again to return to Now Playing).
- **D-Pad Down (during playback):** Night screen-off mode — fades the display to pure black while audio keeps playing (press any key to wake).
- **Idle screen:** Press **OK** or **Menu** to open Sendspin Setup.
- **During playback:** Press **Menu** / **Settings** or **long-press OK** to open Sendspin Setup (includes live codec/clock/buffer/route diagnostics).
- **Dynamic pairing:** When Music Assistant starts pairing, press **OK** on your remote to show the 6-digit code or scannable QR code; press **Back** to cancel.

## Build & Install

```bash
./gradlew testDebugUnitTest assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

### Set as Default Home Launcher via ADB

```bash
adb shell cmd package set-home-activity dev.sendspintv/.MainActivity
# Or on Android 10+:
adb shell cmd role add-role-holder android.app.role.HOME dev.sendspintv
```
