# ☽ Sunnah Radio

Audio-only player and recorder for the **@SaudiSunnahTv** YouTube live stream and **@sunnatvsa** X live broadcasts.
Saves bandwidth, reconnects by itself, and records speech to small Opus files.

## Download

| Platform | Link | Notes |
|---|---|---|
| **Android** (8.0+) | [**SunnahRadio-android.apk**](https://github.com/AB0x/SunnahRadio/releases/download/android-latest/SunnahRadio-android.apk) | Open on the phone → allow "install unknown apps" for your browser/Files when asked |
| **Windows** (10/11, 64-bit) | [**SunnahRadio-win64.zip**](https://github.com/AB0x/SunnahRadio/releases/latest/download/SunnahRadio-win64.zip) | Unzip, run `SunnahRadio.exe` (keep the `bin` folder next to it) |

These links always point to the newest build.

## Features (both apps)

- **Audio only.** On YouTube it plays the sound-only stream (itag 233/234) with no video downloaded; on X it uses the smallest stream and discards the picture.
- **Source choice:** YouTube or X, with **auto-switch** to the other one when your choice isn't live, and switch-back when it returns.
- **Watchdog:** reconnects automatically on drops, stalls and expired links. If nothing is live, it keeps checking every 60 s.
- **Recording:** Opus mono 24 kbps (~11 MB/hour), split hourly, and it keeps recording while muted.
  - Windows: `Recordings` folder next to the app
  - Android: `Music/SunnahRadio` (phones without an Opus encoder save AAC instead)
- **Android:** keeps playing in the background with lock-screen and notification controls.

## Build

Both apps are built by GitHub Actions on every push:

- `.github/workflows/build.yml`: Windows exe (PyInstaller), with yt-dlp, ffmpeg and deno bundled.
- `.github/workflows/android.yml`: Android APK (Kotlin, Media3, NewPipeExtractor), with unit tests and an emulator test that plays and records a live HLS stream before publishing.
