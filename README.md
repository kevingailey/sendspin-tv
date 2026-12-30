# Sendspin TV

A minimal fullscreen [Sendspin](https://github.com/Sendspin/spec) v1 client & Home launcher for **Android TV** and **LineageOS-based Android TV**.

Designed as a clean, always-ready "TV channel" display for Music Assistant (including Audiobookshelf podcasts): it shows only **album art, title, artist, and synchronized playback time** — all playback, queue, and volume controls stay on the Sendspin server.

## Features

- **Minimal Fullscreen UI:** Album art, title, artist (falls back to `album_artist` / `album` for podcasts), and live extrapolated elapsed/total time with a subtle ambient color wash and OLED burn-in pixel shift. No on-screen playback buttons or system bars.
- **Home Launcher Mode:** Declares `HOME` + `DEFAULT` alongside `LEANBACK_LAUNCHER` and `LAUNCHER` so your Android TV / LineageOS TV box boots straight into Sendspin TV and stays always ready to receive streams.
- **Spec-Compliant Sendspin v1 Protocol:**
  - Roles: `player@v1`, `metadata@v1`, `artwork@v1` (no `controller@v1`).
  - **Noise `KKpsk2`** (`25519_ChaChaPoly_SHA256`) with in-band re-handshake.
  - Supports **Unpaired Access** (enabled by default for quick Music Assistant approval), **Dynamic Pairing Code** (`CPACE-X25519-SHA512` 6-digit display with out-channel hold), and **Pairing PSK** (`SP:0...` token).
  - **Server-initiated by default:** Listens on port `8928` (`/sendspin`) and advertises `_sendspin._tcp.` via mDNS (`NsdManager`). Optional client-initiated mode (`ws://host:8927/sendspin` or `_sendspin-server._tcp.` discovery) available in setup.
  - **Synchronized 48 kHz / 16-bit Stereo PCM** playback via `AudioTrack` with a 2D Kalman time filter, discrete frame insert/drop soft drift correction, and perceptual volume ramp.
- **Zero Google Play Services:** Pure Kotlin, Jetpack Compose, BouncyCastle, Java-WebSocket, and OkHttp — works out of the box on LineageOS TV and AOSP builds (`minSdk = 26`).

## Controls

- **Back:** Opens a clean overlay with an **App Launcher**, **Sendspin Setup**, and **TV Settings** shortcut (press **Back** again to return to Now Playing).
- **Idle screen:** Press **OK** or **Menu** to open Sendspin Setup.
- **During playback:** Press **Menu** / **Settings** or **long-press OK** to open Sendspin Setup.
- **Dynamic pairing:** When Music Assistant starts pairing, press **OK** on your remote to display the 6-digit code; press **Back** to cancel.

## Build & Install

```bash
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Set as Default Home Launcher via ADB

```bash
adb shell cmd package set-home-activity dev.sendspintv/.MainActivity
# Or on Android 10+:
adb shell cmd role add-role-holder android.app.role.HOME dev.sendspintv
```
