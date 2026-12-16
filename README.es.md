<p align="center">
  <img src="desktop/app.png" alt="Logotipo de TruePhoneCam" width="128" height="128">
</p>

<h1 align="center">TruePhoneCam</h1>

<p align="center">
  <b>Tu teléfono Android como webcam para Windows.</b><br>
  H.264 por hardware desde el teléfono, vista previa en vivo en el PC y<br>
  compatibilidad con OBS Virtual Camera para Zoom, Discord, Meet y Teams.<br>
  Solo en tu red local: sin cuenta, sin nube, sin marca de agua.
</p>

<p align="center">
  <a href="https://github.com/JuanFragoso234/TruePhoneCam/releases/latest"><img alt="Última versión" src="https://img.shields.io/github/v/release/JuanFragoso234/TruePhoneCam?label=versión"></a>
  <img alt="Plataformas" src="https://img.shields.io/badge/plataformas-Windows%20%7C%20Android-1f6feb">
  <img alt="Android" src="https://img.shields.io/badge/Android-7.0%2B-informational">
  <img alt="Hecho con" src="https://img.shields.io/badge/.NET-8-512bd4?logo=dotnet">
  <img alt="Licencia" src="https://img.shields.io/github/license/JuanFragoso234/TruePhoneCam">
</p>

<p align="center">
  <a href="README.md">English</a> · <b>Español</b>
</p>

---

Una app Android (SDK mínimo 24, Android 7.0) que captura la **cámara frontal**,
la codifica a **H.264 por hardware** con MediaCodec y la transmite por la red
local. Una pequeña app de escritorio para Windows decodifica el flujo, muestra
una vista previa y lo republica localmente para que **OBS Virtual Camera** pueda
presentarlo a Zoom, Discord, Meet, Teams, etc. como una webcam de verdad.

## Instalación

Son dos partes: la **app del teléfono** transmite y el **visor de Windows**
recibe. Instala las dos en la misma red Wi-Fi.

### 1. Teléfono (Android 7.0+)

1. Abre **[Releases → última versión](../../releases/latest)** y descarga
   `TruePhoneCam-android-debug.apk` en el teléfono (o pásalo por USB).
2. Toca el APK. Android pedirá permitir la instalación desde esa app (navegador
   o gestor de archivos): **Ajustes → permitir *Instalar apps desconocidas*** y
   después instalar. Play Protect puede avisar de "desarrollador desconocido":
   toca **Más detalles → Instalar de todos modos**. El APK es una compilación
   *debug* (mira [Sobre el APK](#sobre-el-apk)).
3. Abre **TruePhoneCam**, permite el acceso a la **cámara** (solo la frontal),
   elige resolución, FPS y bitrate, y toca **Start**.
4. Anota la **dirección IP** que muestra la app, por ejemplo `192.168.1.42`.

> Deja la app en primer plano. Android libera la cámara cuando la app pasa a
> segundo plano.

### 2. Visor de Windows (Windows 10/11, x64)

1. Descarga `TruePhoneCam-win-x64.zip` de la misma página de Releases y
   descomprímelo donde quieras, por ejemplo `C:\Program Files\TruePhoneCam`.
   Todo lo necesario va dentro; no hay que instalar .NET.
2. Instala **ffmpeg** (hace falta para decodificar el flujo y **no** viene
   incluido):
   - lo más fácil: `winget install Gyan.FFmpeg`, **o**
   - descarga la compilación *essentials* de <https://gyan.dev/ffmpeg/builds/>
     y copia `ffmpeg.exe` junto a `TruePhoneCam.exe`.
   La app también busca ffmpeg en el `PATH`, en `ffmpeg\bin\` y en
   `C:\ffmpeg\bin`. Cuando lo encuentra, abajo a la derecha aparece
   **ffmpeg ready**.
3. Ejecuta `TruePhoneCam.exe`. La primera vez SmartScreen puede mostrar
   "Windows protegió tu PC": pulsa **Más información → Ejecutar de todos modos**
   (la compilación aún no está firmada). El Defender puede tardar un momento en
   analizar la descarga sin firma.
4. Escribe la IP del teléfono y pulsa **Connect**. La vista previa aparece en
   menos de un segundo.

### 3. Úsala en Zoom / Discord / Meet

El visor republica los fotogramas en `http://127.0.0.1:8090/stream`. Para que
eso sea una cámara normal:

1. Instala [OBS Studio](https://obsproject.com/) (la cámara virtual viene
   incluida).
2. En OBS: **Fuentes → + → Media Source** → desactiva *Local File* → en
   *Input URL* pon `http://127.0.0.1:8090/stream` (o pulsa **Copy OBS URL** en
   el visor).
3. Asegúrate de que la fuente esté visible y pulsa **Start Virtual Camera**.
4. En tu app de videollamadas elige la cámara **OBS Virtual Camera**.

> El teléfono debe seguir transmitiendo y el visor debe seguir abierto: OBS
> captura una fuente en vivo, no una grabación.

### Puertos utilizados

| Puerto | Dónde | Para qué |
|---|---|---|
| 8081 | teléfono | flujo de vídeo H.264 (TCP) |
| 8080 | teléfono | página de estado y JSON en `/info` (HTTP) |
| 8090 | PC | relé MJPEG local para OBS (solo `127.0.0.1`) |

### Desinstalación

Windows: cierra el visor (así elimina el registro de su filtro de cámara por
usuario) y borra la carpeta. Teléfono: desinstala **TruePhoneCam** como
cualquier otra app.

## Descargas

Los binarios ya compilados están en la página de
**[Releases](../../releases/latest)**:

| Archivo | Qué es |
|---|---|
| `TruePhoneCam-android-debug.apk` | App del teléfono (Android 7.0+). **Instalación manual**: activa *Instalar apps desconocidas* para tu navegador o gestor de archivos, abre el APK y permite el acceso a la *cámara*. |
| `TruePhoneCam-win-x64.zip` | Visor de Windows (autocontenido, no necesita .NET) + el driver de cámara virtual. **ffmpeg no viene incluido**: instálalo como se explica en [`desktop/README.md`](desktop/README.md). |
| `SHA256SUMS.txt` | SHA-256 de cada archivo, para verificar una descarga en vez de confiar en ella. |

### Sobre el APK

`TruePhoneCam-android-debug.apk` es una **compilación debug**, firmada con una
clave de depuración de Android desechable (`CN=Android Debug`) y no con una
clave de publicación real. Se instala sin problema, pero:

- Play Protect puede avisar de "desarrollador desconocido" o "app no segura".
  Eso es normal en cualquier APK instalado a mano. Toca *Más detalles* →
  *Instalar de todos modos*, o compílalo tú mismo desde `app/` y confía en tu
  propia compilación.
- Por usar la clave de depuración, una compilación futura no podrá
  actualizarlo en el sitio salvo que use la misma clave. Si una actualización
  se niega a instalarse, desinstala la anterior primero.
- **No** es una publicación de Play Store y no aparecerá en ninguna tienda.
  Es a propósito: la app necesita la cámara y solo habla con tu propia red local.

Cuando quieras, compila un APK de publicación firmado (mira **Compilación**
abajo), o verifica la descarga:

```powershell
Get-FileHash .\TruePhoneCam-android-debug.apk -Algorithm SHA256
# compáralo con la línea de TruePhoneCam-android-debug.apk en SHA256SUMS.txt
```

Verifica el visor en Windows PowerShell:

```powershell
Get-FileHash .\TruePhoneCam.exe -Algorithm SHA256
# compáralo con la línea de TruePhoneCam.exe en SHA256SUMS.txt
```

El visor **aún no está firmado**, así que SmartScreen puede avisar la primera
vez ("Windows protegió tu PC" → *Más información* → *Ejecutar de todos modos*)
y Defender puede retenerlo un momento. Todo lo que hay en la versión publicada
se compila de este mismo código con la configuración determinista de
`desktop/TruePhoneCam.csproj`; compílalo tú mismo si prefieres no fiarte de una
descarga (mira **Compilación** abajo). El `.exe` sale de `publish.ps1` sin
ffmpeg incluido, por eso ya no se ofrece la variante `-full`.

## Arquitectura

```
cámara del teléfono ──▶ YUV 4:2:0 ──▶ MediaCodec H.264 ──▶ TCP :8081 ──▶ ffmpeg ──▶ fotogramas
   (Camera2)          (¡sin JPEG!)      (hardware/DSP)      (Annex-B)     (app PC)       │
                                                                                     │
                                            ┌────────────────────────────────────────┤
                                            ▼                                        ▼
                                    ventana de vista previa              relé MJPEG
                                     (TruePhoneCam)                    127.0.0.1:8090
                                                                                 │
                                                                                 ▼
                                                                        OBS Virtual Camera
                                                                              │
                                                                              ▼
                                                                  Zoom / Discord / Meet
```

Sigue la misma forma que el proyecto de referencia
[Plugcam](https://github.com/Qwinty/plugcam) (H.264 por hardware en el teléfono
→ decodificación en el PC → dispositivo de cámara registrado), con dos
diferencias deliberadas:

- El lado del teléfono es **nuestra propia app**, no scrcpy-server, así que
  funciona en **Android 7.0+** en lugar de Android 12+.
- El lado del PC usa **ffmpeg** para decodificar (como hace scrcpy) y republica
  mediante **OBS Virtual Camera** en vez de incluir su propio filtro DirectShow.

### Por qué H.264 y no JPEG

JPEG fue el primer enfoque y daba tirones, por dos motivos:

1. El codificador JPEG del teléfono es lento: gastaba CPU en cada fotograma y la
   cámara no alcanzaba la tasa de fotogramas objetivo.
2. Cada fotograma eran 30–150 KB de imagen sin comprimir, así que la red y el
   decodificador JPEG del PC estaban siempre ocupados.

El H.264 por hardware resuelve las dos cosas: el codificador del teléfono corre
en el DSP y la misma calidad ocupa unos 20 KB. Es la misma razón por la que
Plugcam y DroidCam usan H.264.

## Puertos

| Puerto | Protocolo | Para qué |
|---|---|---|
| 8081 | TCP | **flujo de vídeo H.264** (flujo elemental Annex-B en bruto) |
| 8080 | TCP | HTTP: página de estado y JSON en `/info` (resolución, fps, puerto de vídeo) |

Los dos se pueden cambiar en la app.

## Estructura del proyecto

```
.
├── settings.gradle, build.gradle, gradle.properties
├── app/                                   # app Android del teléfono
│   ├── build.gradle
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/phonecam/webcam/  (el id del paquete no cambia)
│       │   ├── MainActivity.kt      # interfaz, ajustes, pipeline
│       │   ├── CameraEngine.kt      # Camera2 -> YUV 4:2:0
│       │   ├── H264Encoder.kt       # H.264 por hardware con MediaCodec
│       │   ├── VideoStreamServer.kt # servidor TCP del flujo H.264
│       │   └── WebServer.kt         # /info + página de estado
│       └── res/layout/activity_main.xml
└── desktop/                               # app de Windows
    ├── TruePhoneCam.csproj
    ├── Program.cs
    ├── MainForm.cs            # interfaz, vista previa, pipeline
    ├── H264Decoder.cs         # subproceso ffmpeg -> fotogramas BGRA
    ├── MjpegRelayServer.cs    # MJPEG local para OBS
    └── FfmpegLocator.cs
```

## Compilación

**Teléfono**: abre la carpeta en Android Studio y pulsa *Run*, o:

```
gradle :app:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

**PC**: necesitas el [.NET 8 SDK](https://dotnet.microsoft.com/download) y
**ffmpeg.exe**:

```
cd desktop
dotnet build -c Release
dotnet run   -c Release
```

`ffmpeg.exe` va junto a `TruePhoneCam.exe` (la app también lo busca en el
`PATH` y en las carpetas de instalación habituales). Consigue una compilación
de Windows en <https://gyan.dev/ffmpeg/builds/>: la *essentials* es suficiente.

## Uso

1. Abre **TruePhoneCam** en el teléfono, elige resolución, FPS y bitrate, y
   toca **Start**. Anota la IP que muestra.
2. En el PC abre **TruePhoneCam**, escribe la IP del teléfono y pulsa
   **Connect**. La vista previa aparece en menos de un segundo.
3. Para usarla como webcam de verdad, mira `desktop/README.md` para configurar
   OBS.

Mantén el teléfono en primer plano: Android libera la cámara cuando la app pasa
a segundo plano.

## Notas

- Solo se usa la cámara frontal. Cambia `LENS_FACING_FRONT` →
  `LENS_FACING_BACK` en `CameraEngine.kt` para la trasera.
- El flujo no tiene autenticación ni cifrado: solo para red local.
- El teléfono necesita un codificador H.264 que funcione. Todos los dispositivos
  con Android 7 lo tienen; la app usa I420 (sin ambigüedad) como alternativa y
  NV12 solo si el codificador del dispositivo rechaza el formato planar.
- `minSdk` 24 (Android 7.0), `compileSdk` 34, Kotlin 1.9, AGP 8.x.
