<p align="center">
  <img src="desktop/app.png" alt="TruePhoneCam logo" width="128" height="128">
</p>

<h1 align="center">TruePhoneCam</h1>

<p align="center">
  <b>Your Android phone as a webcam for Windows.</b><br>
  Hardware H.264 from the phone, a live preview on the PC, and<br>
  OBS Virtual Camera support for Zoom, Discord, Meet and Teams.<br>
  Local network only, no account, no cloud, no watermark.
</p>

<p align="center">
  <a href="https://github.com/JuanFragoso234/TruePhoneCam/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/JuanFragoso234/TruePhoneCam?label=latest%20release"></a>
  <img alt="Platform" src="https://img.shields.io/badge/platform-Windows%20%7C%20Android-1f6feb">
  <img alt="Android" src="https://img.shields.io/badge/Android-7.0%2B-informational">
  <img alt="Made with" src="https://img.shields.io/badge/.NET-8-512bd4?logo=dotnet">
  <img alt="Licence" src="https://img.shields.io/github/license/JuanFragoso234/TruePhoneCam">
</p>

<p align="center">
  <b>English</b> · <a href="README.es.md">Español</a>
</p>

---

An Android app (min SDK 24, Android 7.0) that captures the **front camera**,
encodes it to **H.264 in hardware** with MediaCodec, and streams it over the
local network. A small Windows desktop app decodes the stream, shows a preview,
and republishes it locally so **OBS Virtual Camera** can present it to Zoom,
Discord, Meet, Teams, etc. as a real webcam.

## Installation

Two parts: the **phone app** streams, the **Windows viewer** receives. Install
both on the same Wi-Fi network.

### 1. Phone (Android 7.0+)

1. Open **[Releases → v1.0.0](../../releases/latest)** and download
   `TruePhoneCam-android-debug.apk` to the phone (or transfer it over USB).
2. Tap the APK. Android will ask to allow installs from that app (browser /
   file manager): **Settings → allow *Install unknown apps***, then install.
   Play Protect may say "unknown developer". Tap **More details → Install
   anyway**. The APK is a debug build (see [About the APK](#about-the-apk)).
3. Open **TruePhoneCam**, allow **Camera** access (front camera only), choose
   resolution / frame rate / bitrate, and tap **Start**.
4. Note the **IP address** the app shows, e.g. `192.168.1.42`.

> Keep the app in the foreground. Android releases the camera when the app is
> backgrounded.

### 2. Windows viewer (Windows 10/11, x64)

1. Download `TruePhoneCam-win-x64.zip` from the same Releases page and unzip it
   anywhere, e.g. `C:\Program Files\TruePhoneCam`. Everything it needs is
   inside; no .NET install required.
2. Install **ffmpeg** (needed to decode the stream; it is *not* bundled):
   - easiest: `winget install Gyan.FFmpeg`, **or**
   - download the *essentials* build from <https://gyan.dev/ffmpeg/builds/> and
     copy `ffmpeg.exe` next to `TruePhoneCam.exe`.
   The app also finds ffmpeg on `PATH`, in `ffmpeg\bin\`, or in
   `C:\ffmpeg\bin`. **ffmpeg ready** appears at the bottom-right when it works.
3. Run `TruePhoneCam.exe`. The first time, SmartScreen may show
   "Windows protected your PC" → **More info → Run anyway** (the build is not
   code-signed yet). Defender may also scan the unsigned download for a moment.
4. Type the phone's IP, click **Connect**. The preview appears within a second.

### 3. Use it in Zoom / Discord / Meet

The viewer republishes the frames at `http://127.0.0.1:8090/stream`. To expose
that as a normal camera:

1. Install [OBS Studio](https://obsproject.com/) (the virtual camera ships with it).
2. OBS → **Sources → + → Media Source** → untick *Local File* → *Input URL*
   `http://127.0.0.1:8090/stream` (or press **Copy OBS URL** in the viewer).
3. Make sure the source is visible, then **Start Virtual Camera**.
4. In your call app, pick the camera **OBS Virtual Camera**.

> The phone keeps streaming and the viewer keeps running; OBS is capturing a
> live source, not a recording.

### Ports used

| Port | Where | Purpose |
|---|---|---|
| 8081 | phone | H.264 video stream (TCP) |
| 8080 | phone | status page and `/info` JSON (HTTP) |
| 8090 | PC | local MJPEG relay for OBS (`127.0.0.1` only) |

### Uninstall

Windows: close the viewer (it unregisters its per-user camera filter), then
delete the folder. Phone: uninstall **TruePhoneCam** as any other app.

## Download

Prebuilt binaries are attached to the **[Releases](../../releases/latest)** page:

| Asset | What it is |
|---|---|
| `TruePhoneCam-android-debug.apk` | Phone app (Android 7.0+). **Sideload it**: enable *Install unknown apps* for your browser or file manager, open the APK, allow *Camera* access. |
| `TruePhoneCam-win-x64.zip` | Windows viewer (self-contained, no .NET install needed) + the virtual-camera driver. **ffmpeg is not bundled** — install it as described in [`desktop/README.md`](desktop/README.md). |
| `SHA256SUMS.txt` | SHA-256 of every file, so you can verify a download instead of trusting it. |

### About the APK

`TruePhoneCam-android-debug.apk` is a **debug build**, signed with a
throwaway Android debug key (`CN=Android Debug`) rather than a real release
key. It installs fine, but:

- Play Protect may show "unknown developer" / "unsafe app" warnings. That is
  expected for any sideloaded APK. Tap *More details* → *Install anyway*, or
  build it yourself from `app/` and trust your own build.
- Because of the debug key it can't be updated in place by a future build
  unless that build uses the same key. Uninstall the old one first if an
  update refuses to install.
- It is **not** a Play Store release and won't appear in any store. This is
  deliberate: the app needs the camera and only talks to your own LAN.

Build a signed release APK yourself when you're ready (see **Build** below),
or verify the download:

```powershell
Get-FileHash .\TruePhoneCam-android-debug.apk -Algorithm SHA256
# compare with the line for TruePhoneCam-android-debug.apk in SHA256SUMS.txt
```

Verify on Windows PowerShell:

```powershell
Get-FileHash .\TruePhoneCam.exe -Algorithm SHA256
# compare with the line for TruePhoneCam.exe in SHA256SUMS.txt
```

The viewer is **not code-signed** yet, so SmartScreen may warn on first run
("Windows protected your PC" → *More info* → *Run anyway*) and Defender may
hold it for a moment. Everything in the release is built from this source
with the deterministic settings in `desktop/TruePhoneCam.csproj`; build it
yourself if you would rather not trust a download (see **Build** below).
The `.exe` is built by `publish.ps1` without ffmpeg bundled, so the
`-full` variant is no longer offered.

## Architecture

```
phone camera ──▶ YUV 4:2:0 ──▶ MediaCodec H.264 ──▶ TCP :8081 ──▶ ffmpeg ──▶ frames
 (Camera2)      (no JPEG!)      (hardware/DSP)      (Annex-B)      (PC app)      │
                                                                            │
                                            ┌───────────────────────────────┤
                                            ▼                               ▼
                                    preview window                  MJPEG relay
                                    (TruePhoneCam)                127.0.0.1:8090
                                                                             │
                                                                             ▼
                                                                    OBS Virtual Camera
                                                                          │
                                                                          ▼
                                                          Zoom / Discord / Meet
```

This follows the same shape as the [Plugcam](https://github.com/Qwinty/plugcam)
reference project (phone-side hardware H.264 → PC-side decode → registered
camera device), with two deliberate differences:

- The phone side is **our own app**, not scrcpy-server, so it works on
  **Android 7.0+** instead of Android 12+.
- The PC side uses **ffmpeg** for decoding (like scrcpy does) and republishes
  via **OBS Virtual Camera** instead of shipping its own DirectShow filter.

### Why H.264 and not JPEG

JPEG was the original approach and it stuttered, for two reasons:

1. The phone's JPEG encoder is slow — it burned CPU per frame, so the camera
   couldn't hit the target frame rate.
2. Every frame was 30–150 KB of raw image data, so the network and the PC's
   JPEG decoder were constantly busy.

Hardware H.264 fixes both: the phone's encoder runs in the DSP, and the same
picture quality fits in ~20 KB. It is the same reason Plugcam and DroidCam
both use H.264.

## Ports

| Port | Protocol | Purpose |
|---|---|---|
| 8081 | TCP | **H.264 video stream** (raw Annex-B elementary stream) |
| 8080 | TCP | HTTP — status page and `/info` JSON (resolution, fps, video port) |

Both are editable in the app.

## Project layout

```
.
├── settings.gradle, build.gradle, gradle.properties
├── app/                                   # Android phone app
│   ├── build.gradle
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/phonecam/webcam/  (package id unchanged)
│       │   ├── MainActivity.kt      # UI, settings, pipeline wiring
│       │   ├── CameraEngine.kt      # Camera2 -> YUV 4:2:0
│       │   ├── H264Encoder.kt       # MediaCodec hardware H.264
│       │   ├── VideoStreamServer.kt # TCP server for the H.264 stream
│       │   └── WebServer.kt         # /info + status page
│       └── res/layout/activity_main.xml
└── desktop/                               # Windows PC app
    ├── TruePhoneCam.csproj
    ├── Program.cs
    ├── MainForm.cs            # UI, preview, pipeline
    ├── H264Decoder.cs         # ffmpeg subprocess -> BGRA frames
    ├── MjpegRelayServer.cs    # local MJPEG for OBS
    └── FfmpegLocator.cs
```

## Build

**Phone** — open the folder in Android Studio and press *Run*, or:

```
gradle :app:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

**PC** — needs the [.NET 8 SDK](https://dotnet.microsoft.com/download) and
**ffmpeg.exe**:

```
cd desktop
dotnet build -c Release
dotnet run   -c Release
```

`ffmpeg.exe` goes next to `TruePhoneCam.exe` (the app also looks on `PATH`
and in the usual install folders). Get a Windows build from
<https://gyan.dev/ffmpeg/builds/> — the *essentials* build is enough.

## Use

1. Start **TruePhoneCam** on the phone, pick resolution / frame rate / bitrate,
   tap **Start**. Note the IP it shows.
2. On the PC, start **TruePhoneCam**, enter the phone's IP, click
   **Connect**. The preview appears within a second.
3. For a real webcam, see `desktop/README.md` for the OBS setup.

Keep the phone in the foreground — Android releases the camera when the app
is backgrounded.

## Notes

- Only the front camera is used. Swap `LENS_FACING_FRONT` → `LENS_FACING_BACK`
  in `CameraEngine.kt` for the rear one.
- The stream is unauthenticated and unencrypted, local network only.
- The phone needs a working H.264 encoder. All Android 7 devices have one; the
  app falls back to I420 (unambiguous) colour layout and only uses NV12 if the
  device's encoder refuses planar.
- `minSdk` 24 (Android 7.0), `compileSdk` 34, Kotlin 1.9, AGP 8.x.
