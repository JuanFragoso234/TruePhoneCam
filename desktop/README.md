# TruePhoneCam (Windows)

Native Windows app for the Android **TruePhoneCam** streamer. It decodes the
phone's H.264 stream with ffmpeg, shows a low-latency preview, and republishes
the frames locally as MJPEG so **OBS Virtual Camera** can present them to
Zoom / Discord / Meet as a real webcam.

## 1. Get ffmpeg

The app shells out to `ffmpeg.exe` to decode H.264 (the same approach scrcpy
uses). It looks for the binary in this order:

1. Next to `TruePhoneCam.exe` ← **put it here**
2. `ffmpeg\bin\ffmpeg.exe` next to the executable
3. On your `PATH`
4. `C:\ffmpeg\bin\ffmpeg.exe`, `C:\Program Files\ffmpeg\bin\ffmpeg.exe`, the
   WinGet links folder

Download a Windows build from <https://gyan.dev/ffmpeg/builds/> (the
*essentials* build is fine), then drop `ffmpeg.exe` next to the app. The
bottom-right of the app shows **ffmpeg ready** once it is found.

## 2. Build and run

```
cd desktop
dotnet build -c Release
dotnet run   -c Release
```

## 2b. Publish a release (.exe)

```
cd desktop
.\publish.ps1
```

Produces `dist\TruePhoneCam-win-x64\` and a matching `.zip` containing the
self-contained viewer (no .NET install needed on the target machine), the
virtual-camera driver, and `SHA256SUMS.txt`.

ffmpeg is **not** bundled, on purpose: it is a ~110 MB unsigned third-party
binary, and an executable that arrives inside such a folder is a classic
antivirus false positive. The user installs ffmpeg themselves (step 1).

> Script execution is disabled on some machines. Equivalent command:
> `dotnet publish TruePhoneCam.csproj -c Release -r win-x64 --self-contained -p:DebugType=none`
> then copy `pcdriver\x64\PhoneCamVC.dll` into `driver\x64\` next to the exe.

## 2c. About antivirus false positives

The build already avoids the usual triggers:

- **No bundled third-party binaries** (ffmpeg stays external).
- **Full version resource** — company, product, description and version are
  embedded, so the file is not an anonymous blob.
- **Deterministic builds** — the same source produces the same bytes, so an
  app that "changes on every download" cannot look repacked.
- **No elevated privileges** — the manifest requests `asInvoker`; nothing
  installs silently. The camera driver is registered per-user (HKCU) and is
  removed when the app closes.

That said, **no unsigned application can guarantee it is never flagged**:
Defender's cloud verdicts change over time, and SmartScreen warns on any
unsigned download. The only durable fixes are:

1. **Code-sign the build** (an OV/EV certificate) and Authenticode-sign the exe
   and driver DLL. EV certificates get SmartScreen reputation immediately.
2. **Submit the file to Microsoft** for analysis once it is signed:
   <https://www.microsoft.com/en-us/wdsi/filesubmission>
3. If you distribute it, publish `SHA256SUMS.txt` (already generated) and the
   source, so anyone can verify a build rather than trust a download.

## 3. Connect

1. Start **TruePhoneCam** on the phone and tap **Start**.
2. Enter the phone's IP in the viewer and click **Connect**.
   The viewer asks the phone for its resolution over `/info`, then opens the
   H.264 TCP stream.
3. The preview appears. The **FPS** counter shows the achieved rate.

Useful knobs: **Mirror** flips the image (front cameras are mirrored), and
**Snapshot** saves the current frame.

## 4. Make it a real webcam (OBS Virtual Camera)

The viewer republishes the decoded frames on `127.0.0.1:8090` as MJPEG. OBS
turns that into a system camera.

1. Install [OBS Studio](https://obsproject.com/) if you don't have it.
2. In OBS: **Sources → + → Media Source**
   - uncheck **Local File**
   - set **Input URL** to `http://127.0.0.1:8090/stream`
     (the viewer's **Copy OBS URL** button puts this on your clipboard)
   - click **OK**
3. Make sure the Media Source is **visible** in your scene.
4. In OBS's **Controls** panel click **Start Virtual Camera**.
5. In Zoom / Discord / Meet, choose the camera **OBS Virtual Camera**.

> The phone must stay streaming and the viewer must stay running — OBS is
> capturing a live source, not a recording.

### Alternative: Browser Source

If OBS's Media Source refuses the URL, use **Sources → + → Browser** with the
URL `http://127.0.0.1:8090/` instead, set the size to match (e.g. 640×480),
and untick **Shutdown source when not visible**.

## How it works

```
phone :8081 (Annex-B H.264) ──TCP──▶ TruePhoneCam
                                        │
                                   ffmpeg -f h264 -i pipe:0
                                        -vf scale=W:H -f rawvideo -pix_fmt bgra pipe:1
                                        │
                                        ▼
                                   raw BGRA frames
                                        │
                    ┌───────────────────┴───────────────────┐
                    ▼                                       ▼
             preview window                   MJPEG relay 127.0.0.1:8090
                                                                │
                                                                ▼
                                                        OBS Virtual Camera
```

The explicit `-vf scale=W:H` (W/H come from the phone's `/info`) guarantees
the frame size the app reads is always correct, whatever the phone sends.

## Tuning tips

| Symptom | Fix |
|---|---|
| "ffmpeg missing" | Put `ffmpeg.exe` next to `TruePhoneCam.exe` |
| "Error: The remote name could not be resolved" | Wrong IP; the phone shows it on screen |
| Black window, "ffmpeg closed its output" | The phone's H.264 encoder failed to start — check Logcat for `H264Encoder` |
| Green or magenta picture | The encoder's colour format was misdetected — try a different bitrate/resolution to force a re-init, and report it |
| Low FPS | Lower the resolution or bitrate on the phone |
| Video lags behind | Lower bitrate (800 Kbps is usually plenty on Wi-Fi) |
| OBS shows no image | The Media Source must be **visible** in the scene, and **Start Virtual Camera** must be pressed |

## Files

```
desktop/
├── TruePhoneCam.csproj    # .NET 8 WinForms project
├── app.manifest             # DPI awareness + Win7+ compat
├── Program.cs               # entry point
├── MainForm.cs              # UI, preview, FrameBuffer
├── H264Decoder.cs           # ffmpeg subprocess -> BGRA frames
├── MjpegRelayServer.cs      # local MJPEG server for OBS
└── FfmpegLocator.cs         # finds ffmpeg.exe
```
