# TruePhoneCam — phone front camera as a PC webcam

An Android app (min SDK 24, Android 7.0) that captures the **front camera**,
encodes it to **H.264 in hardware** with MediaCodec, and streams it over the
local network. A small Windows desktop app decodes the stream, shows a preview,
and republishes it locally so **OBS Virtual Camera** can present it to Zoom,
Discord, Meet, Teams, etc. as a real webcam.

## Download

Prebuilt binaries are attached to the **[Releases](../../releases/latest)** page:

| Asset | What it is |
|---|---|
| `TruePhoneCam-win-x64.zip` | Windows viewer (self-contained, no .NET install needed) + the virtual-camera driver. **ffmpeg is not bundled** — install it as described in [`desktop/README.md`](desktop/README.md). |
| `TruePhoneCam-win-x64-full.zip` | Same, with an official `ffmpeg.exe` (gyan.dev build) included for convenience. |
| `SHA256SUMS.txt` | SHA-256 of every file, so you can verify a download instead of trusting it. |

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
