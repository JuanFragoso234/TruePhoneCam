package com.phonecam.webcam

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat

/**
 * Camera2 front-camera capture that streams **straight into the H.264
 * encoder's input surface** — the same zero-copy path DroidCam uses.
 *
 * There is no ImageReader and no YUV conversion: the camera's frames go from
 * the sensor, through the ISP, into the hardware encoder without ever
 * touching the CPU. The encoder surface is handed over via [setVideoSurface]
 * once the encoder has been created for the negotiated capture size.
 */
class CameraEngine(
    private val context: Context,
    private val textureView: TextureView,
    private val onError: (String) -> Unit
) {

    companion object {
        private const val TAG = "CameraEngine"
    }

    /** Called with the *actual* negotiated capture size after (re)opening. */
    var onSizeChanged: ((width: Int, height: Int) -> Unit)? = null

    var previewSize: Size = Size(640, 480)
        private set

    // ---- user-tunable settings ------------------------------------------------
    private var targetWidth = 640
    private var targetHeight = 480
    private var targetFps = 30

    // ---- camera plumbing -------------------------------------------------------
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var fpsRange: Range<Int>? = null
    private var afMode = CaptureRequest.CONTROL_AF_MODE_AUTO

    /** The encoder's input surface; capture only starts once this is set. */
    @Volatile
    private var videoSurface: Surface? = null

    private val cameraThread = HandlerThread("PhoneCamCamera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)

    private var textureAvailable = false
    private var started = false

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
            textureAvailable = true
            if (started) openCamera()
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            textureAvailable = false
            return true
        }
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    fun start() {
        if (started) return
        started = true
        textureView.surfaceTextureListener = surfaceTextureListener
        if (textureView.isAvailable) {
            textureAvailable = true
            openCamera()
        }
    }

    fun stop() {
        started = false
        runCatching {
            captureSession?.close()
            cameraDevice?.close()
            previewSurface?.release()
        }.onFailure { Log.e(TAG, "Error closing camera", it) }
        captureSession = null
        cameraDevice = null
        previewSurface = null
        cameraThread.quitSafely()
    }

    // ---- public controls -------------------------------------------------------

    /**
     * Hands the encoder's input surface over. Capture (re)starts as soon as
     * both a preview and a video surface exist.
     */
    fun setVideoSurface(surface: Surface?) {
        val replaced = synchronized(this) {
            val old = videoSurface
            videoSurface = surface
            old != null && old != surface
        }
        if (surface != null) {
            cameraHandler.post {
                when {
                    // Camera not open yet: just remember the surface — the
                    // pending openCamera -> onSizeChanged flow will pick it up
                    // in startCapture(). Re-opening here would loop.
                    cameraDevice == null -> { }
                    replaced || captureSession == null -> {
                        // New surface (new encoder) — rebuild the session around it.
                        restartCaptureSession()
                    }
                    else -> updateRepeatingRequest()
                }
            }
        }
    }

    /** Resolution change requires reopening the camera with new output sizes. */
    fun setResolution(width: Int, height: Int) {
        if (targetWidth == width && targetHeight == height) return
        targetWidth = width
        targetHeight = height
        restartCamera()
    }

    /** FPS is applied by rebuilding the repeating capture request. */
    fun setFps(fps: Int) {
        if (targetFps == fps) return
        targetFps = fps
        refreshFpsRange()
        updateRepeatingRequest()
    }

    // ---- internals -------------------------------------------------------------

    private fun restartCamera() {
        cameraHandler.post {
            runCatching {
                captureSession?.close()
                cameraDevice?.close()
                previewSurface?.release()
            }
            captureSession = null
            cameraDevice = null
            previewSurface = null
            openCamera()
        }
    }

    /** Tears down and rebuilds just the capture session (new video surface). */
    private fun restartCaptureSession() {
        cameraHandler.post {
            runCatching { captureSession?.close() }
            captureSession = null
            startCapture()
        }
    }

    private fun openCamera() {
        if (!started || !textureAvailable) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onError("Camera permission not granted")
            return
        }
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: run {
            onError("CameraManager unavailable")
            return
        }

        val cameraIds = try {
            cameraManager.cameraIdList
        } catch (e: CameraAccessException) {
            onError("Cannot list cameras: ${e.message}")
            return
        }
        if (cameraIds.isEmpty()) {
            onError("No cameras available")
            return
        }

        // Prefer the front-facing camera; fall back to whatever exists.
        val cameraId = cameraIds.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: cameraIds[0]

        val characteristics = cameraManager.getCameraCharacteristics(cameraId)

        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        // Surface (encoder) targets accept the same sizes as SurfaceTexture.
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
        previewSize = pickSize(sizes)

        fpsRange = pickFpsRange(characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))
        afMode = pickAfMode(characteristics)

        // Let the owner create the encoder for the real dimensions before
        // frames flow. It calls setVideoSurface(), which triggers startCapture().
        onSizeChanged?.invoke(previewSize.width, previewSize.height)

        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startCapture()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    onError("Camera error code: $error")
                }
            }, cameraHandler)
        } catch (e: CameraAccessException) {
            onError("Cannot open camera: ${e.message}")
        } catch (e: SecurityException) {
            onError("Camera permission denied")
        } catch (e: Exception) {
            onError("Unexpected camera error: ${e.message}")
        }
    }

    private fun startCapture() {
        val device = cameraDevice ?: return
        val video = videoSurface ?: return   // capture waits for the encoder
        val texture = textureView.surfaceTexture ?: return

        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(texture)
        previewSurface?.release()
        previewSurface = surface

        try {
            device.createCaptureSession(
                listOf(surface, video),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            session.setRepeatingRequest(buildRequest(device, surface, video), null, cameraHandler)
                        } catch (e: CameraAccessException) {
                            onError("Capture request failed: ${e.message}")
                        }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError("Capture session configuration failed")
                    }
                },
                cameraHandler
            )
        } catch (e: CameraAccessException) {
            onError("Cannot create capture session: ${e.message}")
        }
    }

    private fun buildRequest(device: CameraDevice, surface: Surface, video: Surface): CaptureRequest {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        builder.addTarget(surface)
        builder.addTarget(video)
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        fpsRange?.let {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
        }
        return builder.build()
    }

    private fun updateRepeatingRequest() {
        cameraHandler.post {
            val device = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val video = videoSurface ?: return@post
            val surface = previewSurface ?: return@post
            try {
                session.setRepeatingRequest(buildRequest(device, surface, video), null, cameraHandler)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update capture request", e)
            }
        }
    }

    private fun refreshFpsRange() {
        val device = cameraDevice ?: return
        val characteristics = (context.getSystemService(Context.CAMERA_SERVICE) as CameraManager)
            .getCameraCharacteristics(device.id)
        fpsRange = pickFpsRange(characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))
    }

    /**
     * Pick the FPS range that covers [targetFps] and has the highest ceiling.
     * If no range covers it, fall back to the fastest available.
     */
    private fun pickFpsRange(ranges: Array<Range<Int>>?): Range<Int>? {
        if (ranges.isNullOrEmpty()) return null
        // Work in List<Range<Int>> space: Kotlin's Array<T> is NOT Iterable<T>,
        // so a List / Array if-else falls back to Any and the compiler can't
        // resolve maxByOrNull on it.
        val list = ranges.toList()
        val covering = list.filter { it.lower <= targetFps && it.upper >= targetFps }
        val pool: List<Range<Int>> = if (covering.isNotEmpty()) covering else list
        // Highest ceiling first; among equal ceilings prefer the highest floor
        // (a [24,30] range keeps the stream faster indoors than [15,30]).
        // An exact [F,F] pin is deliberately NOT chosen: many old sensors
        // list one but only sustain it in bright light, dropping well below
        // the loose range elsewhere.
        return pool.maxByOrNull { it.upper * 1000 + it.lower }
    }

    private fun pickAfMode(characteristics: CameraCharacteristics): Int {
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        return if (modes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true) {
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        } else {
            CaptureRequest.CONTROL_AF_MODE_AUTO
        }
    }

    /**
     * Honour the requested resolution when the camera supports it exactly.
     * Otherwise pick the smallest size that is still >= the request (so we
     * don't silently downscale quality), or the largest below it.
     */
    private fun pickSize(sizes: Array<Size>): Size {
        if (sizes.isEmpty()) return Size(targetWidth, targetHeight)
        val list = sizes.toList()
        list.firstOrNull { it.width == targetWidth && it.height == targetHeight }?.let { return it }
        list.firstOrNull { it.width == targetHeight && it.height == targetWidth }?.let { return it }

        val bigger = list.filter { it.width >= targetWidth && it.height >= targetHeight }
        if (bigger.isNotEmpty()) {
            return bigger.minByOrNull { it.width.toLong() * it.height }!!
        }
        val smaller = list.filter { it.width <= targetWidth && it.height <= targetHeight }
        if (smaller.isNotEmpty()) {
            return smaller.maxByOrNull { it.width.toLong() * it.height }!!
        }
        return list.minByOrNull {
            kotlin.math.abs(it.width - targetWidth) + kotlin.math.abs(it.height - targetHeight)
        }!!
    }
}
