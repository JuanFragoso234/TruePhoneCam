package com.phonecam.webcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Camera1 capture path — the same architecture as DroidCam's phone app:
 *
 *   Camera (camera1 API) → SurfaceTexture → GL draw → encoder input surface
 *
 * Why camera1 and not camera2: on Android 7 devices whose camera HAL is
 * v1, camera2 runs through the "legacy shim", which inserts an extra GL
 * emulation pass (and its BufferQueues) between the sensor and the app.
 * Using the camera1 API directly skips that layer — one less pipeline
 * stage, one less source of latency.
 *
 * The GL pass is unavoidable with surface-input encoders and is what
 * DroidCam does natively: SurfaceTexture needs a GL consumer, and drawing
 * the OES texture into the encoder's surface hands frames to MediaCodec
 * without any CPU pixels.
 */
class Camera1Engine(
    private val context: Context,
    private val textureView: android.view.TextureView?,
    private val onError: (String) -> Unit
) {

    companion object {
        private const val TAG = "Camera1Engine"
    }

    /** Called with the *actual* negotiated capture size after opening. */
    var onSizeChanged: ((width: Int, height: Int) -> Unit)? = null

    private var targetWidth = 640
    private var targetHeight = 480
    private var targetFps = 30

    private val glThread = HandlerThread("PhoneCamGL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var started = false
    private var camera: Camera? = null
    private var cameraId = 0

    private var captureWidth = 0
    private var captureHeight = 0

    // EGL / GL state, all touched only on glHandler.
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: android.view.Surface? = null

    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var program = 0
    private var aPosLoc = 0
    private var aUvLoc = 0
    private var uStLoc = 0
    private var uFlipLoc = 0
    private var uMirrorLoc = 0
    private var uQuarterLoc = 0
    private var uZoomLoc = 0
    private val stMatrix = FloatArray(16)
    private var glReady = false
    private var previewRunning = false

    /**
     * Digital zoom factor, 1.0 = full sensor field of view. Applied in the
     * shader by sampling a smaller UV window centred on the frame, so it
     * costs nothing extra and is genuinely sharper than cropping afterwards
     * (the encoder receives scaled-up pixels, not padded ones).
     */
    @Volatile
    private var zoomFactor = 1.0f

    /** Upper bound; 5x is past the point the front sensor stays sharp. */
    private val maxZoom = 5.0f

    /** Orientation correction, in multiples of 90 degrees, set at open. */
    private var rotateQuarter = 0
    /** Front cameras deliver vertically flipped buffers in HAL1. */
    private var flipY = false
    /** Sensor orientation of the open camera (0/90/180/270). */
    private var sensorOrientation = 0

    /** EGL surface for the on-phone TextureView preview (optional). */
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewSurfaceWidth = 0
    private var previewSurfaceHeight = 0

    /** 1x1 pbuffer the context parks on while no real surface is attached. */
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private lateinit var vertexBuf: FloatBuffer
    private lateinit var uvBuf: FloatBuffer

    // ---- public API -----------------------------------------------------------

    fun start() {
        if (started) return
        started = true
        glHandler.post {
            setupGl()
            openCamera()
        }
    }

    fun stop() {
        started = false
        glHandler.post {
            previewRunning = false
            surfaceTexture?.setOnFrameAvailableListener(null)
            runCatching {
                camera?.stopPreview()
                camera?.release()
            }.onFailure { Log.e(TAG, "camera release failed", it) }
            camera = null

            releaseEncoderSurface()
            releasePreviewSurface()
            if (surfaceTexture != null) {
                surfaceTexture?.setOnFrameAvailableListener(null)
                surfaceTexture?.release()
                surfaceTexture = null
            }
            if (textureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                textureId = 0
            }
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            glReady = false
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
                eglContext = EGL14.EGL_NO_CONTEXT
            }
        }
    }

    fun setResolution(width: Int, height: Int) {
        if (targetWidth == width && targetHeight == height) return
        targetWidth = width
        targetHeight = height
        if (started) {
            glHandler.post {
                // Detach the listener FIRST: a stale frame callback firing
                // between camera release and re-attach would hit
                // updateTexImage with an abandoned buffer, which kills the
                // SurfaceTexture's consumer side for good on the HAL1 shim.
                previewRunning = false
                surfaceTexture?.setOnFrameAvailableListener(null)
                runCatching { camera?.stopPreview() }
                runCatching { camera?.release() }
                camera = null

                // Fresh BufferQueue for the new camera session.
                destroySurfaceTexture()
                openCamera()
            }
        }
    }

    fun setFps(fps: Int) {
        if (targetFps == fps) return
        targetFps = fps
        if (started) {
            glHandler.post {
                // Re-open the camera so the new fps range applies
                // (openCamera falls back to the closest supported range).
                // Same teardown discipline as setResolution: detach the
                // frame listener first (HAL1 BufferQueue quirk), then
                // release, then re-open with a fresh SurfaceTexture.
                previewRunning = false
                surfaceTexture?.setOnFrameAvailableListener(null)
                runCatching { camera?.stopPreview() }
                runCatching { camera?.release() }
                camera = null

                destroySurfaceTexture()
                openCamera()
            }
        }
    }

    /**
     * Sets the digital zoom (1.0 = full field of view). Takes effect on the
     * next frame — no camera re-open, no session rebuild, no stream restart,
     * so the desktop client never sees a hiccup.
     */
    fun setZoom(factor: Float) {
        zoomFactor = factor.coerceIn(1.0f, maxZoom)
    }

    /** Current zoom factor, clamped to what the engine supports. */
    fun getZoom(): Float = zoomFactor

    /**
     * Hands over the encoder's input surface. Once set, every camera frame is
     * drawn into it (and only then does the preview start, so nothing
     * encodes while nobody is attached).
     */
    fun setVideoSurface(surface: android.view.Surface?) {
        if (surface == null) return
        glHandler.post {
            if (encoderSurface === surface) return@post
            releaseEncoderSurface()
            encoderSurface = surface
            if (!glReady) return@post

            val attrs = intArrayOf(EGL14.EGL_NONE)
            encoderEglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, eglConfig, surface, attrs, 0
            )
            if (encoderEglSurface == EGL14.EGL_NO_SURFACE) {
                Log.e(TAG, "eglCreateWindowSurface failed: ${EGL14.eglGetError()}")
                onError("Could not attach encoder surface")
                return@post
            }
            startPreviewIfNeeded()
        }
    }

    /**
     * Restores the on-phone preview: draws each frame into the TextureView
     * in addition to the encoder surface.
     *
     * The listener is ALWAYS registered: TextureView destroys its
     * SurfaceTexture whenever the view is torn down (screen off, app
     * switcher, activity recreation). Without this, the engine keeps
     * drawing into an abandoned BufferQueue and the preview goes black
     * until the app is restarted.
     */
    fun attachPreview() {
        glHandler.post {
            val tv = textureView ?: return@post
            tv.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    glHandler.post { createPreviewEglSurface(st) }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    // Same SurfaceTexture, new size: the draw loop re-queries
                    // the surface each frame, so nothing to do here.
                }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    Log.w(TAG, "onSurfaceTextureDestroyed (view torn down)")
                    glHandler.post { releasePreviewSurface() }
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
            if (tv.isAvailable) {
                val st = tv.surfaceTexture
                if (st != null) createPreviewEglSurface(st)
            }
        }
    }

    private var pendingPreviewSt: SurfaceTexture? = null
    private var currentPreviewSt: SurfaceTexture? = null

    private fun createPreviewEglSurface(st: SurfaceTexture) {
        if (!glReady) {
            // setupGl() has not run yet. Do NOT drop this: the TextureView
            // will not fire onSurfaceTextureAvailable again, so finishing
            // setupGl must retry with this SurfaceTexture.
            pendingPreviewSt = st
            Log.w(TAG, "GL not ready yet - deferring preview surface creation")
            return
        }
        // If the TextureView handed us a DIFFERENT SurfaceTexture than the
        // one our EGL surface is bound to, rebind (view was recreated).
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && st !== currentPreviewSt) {
            releasePreviewSurface()
        }
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) return
        val attrs = intArrayOf(EGL14.EGL_NONE)
        previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, st, attrs, 0)
        if (previewEglSurface == EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "preview EGL surface failed: ${EGL14.eglGetError()}")
            pendingPreviewSt = st
            return
        }
        currentPreviewSt = st
        val wh = IntArray(2)
        EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_WIDTH, wh, 0)
        EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_HEIGHT, wh, 1)
        previewSurfaceWidth = wh[0]
        previewSurfaceHeight = wh[1]
        Log.i(TAG, "preview EGL surface created ${previewSurfaceWidth}x${previewSurfaceHeight}")
    }

    private fun releasePreviewSurface() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "preview EGL surface released")
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
    }


    // ---- camera -----------------------------------------------------------------

    @SuppressLint("DrawAllocation")
    private fun openCamera() {
        if (!started || !glReady) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.CAMERA
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            onError("Camera permission not granted")
            return
        }

        try {
            val info = Camera.CameraInfo()
            val count = Camera.getNumberOfCameras()
            cameraId = 0
            for (id in 0 until count) {
                Camera.getCameraInfo(id, info)
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                    cameraId = id
                    break
                }
            }

            // (Re)create the consumer BEFORE the camera attaches — on a
            // resolution change the old SurfaceTexture was destroyed.
            if (surfaceTexture == null) createSurfaceTexture()

            @Suppress("DEPRECATION")
            val cam = Camera.open(cameraId)
            camera = cam

            Camera.getCameraInfo(cameraId, info)
            val front = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT

            val params = cam.parameters

            // HAL1 latency: the recording path uses a shorter buffer pipeline
            // than the preview path on most HAL1 implementations, so frames
            // leave the sensor sooner. Harmless when unsupported.
            runCatching { params.setRecordingHint(true) }

            // Size: closest to the target, matching the encoder config.
            val size = pickSize(params.supportedPreviewSizes)
            captureWidth = size.width
            captureHeight = size.height
            surfaceTexture?.setDefaultBufferSize(captureWidth, captureHeight)
            params.setPreviewSize(captureWidth, captureHeight)

            // Fps: prefer a range whose ceiling is the target and whose floor
            // is as high as possible (so indoor AE cannot crawl to 15 fps).
            val ranges = params.supportedPreviewFpsRange
            val best = ranges
                .filter { it[1] <= targetFps * 1000 + 1000 && it[1] >= targetFps * 1000 - 5000 }
                .maxByOrNull { it[0] * 1000 + it[1] }
                ?: ranges.maxByOrNull { it[1] }
            if (best != null) params.setPreviewFpsRange(best[0], best[1])

            cam.parameters = params

            // Orientation correction for the GL pass. The camera1 API delivers
            // buffers in sensor orientation with no compensation, and front
            // cameras on HAL1 deliver them vertically mirrored (which shows
            // as "upside down"). Standard preview-display math: rotate by the
            // sensor orientation relative to the current display rotation,
            // and undo the front-camera mirror.
            updateOrientation(info.orientation, front)

            // Report the negotiated size; the owner creates the encoder and
            // calls setVideoSurface(), which starts the preview.
            onSizeChanged?.invoke(captureWidth, captureHeight)
        } catch (e: Exception) {
            Log.e(TAG, "openCamera failed", e)
            onError("Cannot open camera: ${e.message}")
        }
    }

    private fun startPreviewIfNeeded() {
        val cam = camera ?: return
        val st = surfaceTexture ?: return
        if (previewRunning) return
        try {
            @Suppress("DEPRECATION")
            cam.setPreviewTexture(st)
            cam.startPreview()
            previewRunning = true
            Log.i(TAG, "Preview running: ${captureWidth}x$captureHeight @ $targetFps")
        } catch (e: Exception) {
            Log.e(TAG, "startPreview failed", e)
            onError("Cannot start camera preview: ${e.message}")
        }
    }

    /**
     * Recomputes the orientation correction. Called at open and whenever the
     * display rotates; the uniforms are applied per frame in [onFrame], so
     * updating the fields is enough — no GL rebuild needed.
     */
    fun onDisplayRotationChanged() {
        glHandler.post {
            updateOrientation(sensorOrientation, isFront)
        }
    }

    private var isFront = true

    /**
     * Whether the front camera is shown mirrored.
     *
     * This really does flip the pixels: the shader runs before both the
     * on-phone preview and the encoder surface, so the frame that reaches the
     * PC is already mirrored. A desktop-only flip would change just the local
     * preview window while Discord/Chrome kept receiving the unflipped feed.
     *
     * Front camera only: a back camera is already shown the way a viewer sees
     * it, so mirroring it would make text read backwards.
     */
    @Volatile
    private var mirrorEnabled = false

    fun setMirror(enabled: Boolean) {
        if (mirrorEnabled == enabled) return
        mirrorEnabled = enabled
        // Uniforms are re-read every frame, so this lands on the next one.
        glHandler.post { updateOrientation(sensorOrientation, isFront) }
    }

    private fun currentDisplayRotation(): Int =
        (context as? android.app.Activity)?.windowManager?.defaultDisplay?.rotation ?: 0

    private fun updateOrientation(sensorOri: Int, front: Boolean) {
        sensorOrientation = sensorOri
        isFront = front
        val rotation = currentDisplayRotation()
        val displayDegrees = when (rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
        val displayOrientation =
            if (front) (sensorOri - displayDegrees + 360) % 360
            else (sensorOri + displayDegrees) % 360
        // EMPIRICAL: this sensor's buffers are already upright at portrait
        // (rotation 0); only compensate the physical flip when the device is
        // turned to the opposite landscape direction.
        rotateQuarter = when (displayDegrees) {
            90 -> 0
            270 -> 2
            else -> displayOrientation / 90
        }
        // Orientation only. The user's mirror is a separate uniform (uMirror)
        // because folding both into one flip meant turning the mirror off also
        // removed the front sensor's upside-down correction.
        flipY = front
        Log.d(TAG, "orientation: sensor=$sensorOri rotation=$displayDegrees -> quarter=$rotateQuarter flipY=$flipY")
    }

    private fun pickSize(sizes: List<Camera.Size>): Camera.Size {
        if (sizes.isEmpty()) throw IllegalStateException("camera reported no preview sizes")
        val target = sizes.minByOrNull {
            kotlin.math.abs(it.width - targetWidth) + kotlin.math.abs(it.height - targetHeight)
        }!!
        return target
    }

    // ---- GL -----------------------------------------------------------------------

    private fun setupGl() {
        if (glReady) return

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) { onError("EGL: no display"); return }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            onError("EGL: init failed"); return
        }

        val configAttrs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttrs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
            onError("EGL: no config"); return
        }
        eglConfig = configs[0]

        val ctxAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) { onError("EGL: context failed"); return }

        // GL calls need a current context NOW: park it on a 1x1 pbuffer until
        // the encoder surface attaches (compile/link otherwise fail silently).
        val pbufferAttrs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttrs, 0)
        if (pbufferSurface == EGL14.EGL_NO_SURFACE ||
            !EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            onError("EGL: make current failed"); return
        }

        // Draw quad.
        val bb = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        vertexBuf = bb.asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
        val ub = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        uvBuf = ub.asFloatBuffer().apply {
            put(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
            position(0)
        }

        textureId = IntArray(1).let {
            GLES20.glGenTextures(1, it, 0)
            it[0]
        }
        createSurfaceTexture()

        program = buildProgram()
        if (program == 0) { onError("GL: program build failed"); return }
        aPosLoc = GLES20.glGetAttribLocation(program, "aPos")
        aUvLoc = GLES20.glGetAttribLocation(program, "aUV")
        uStLoc = GLES20.glGetUniformLocation(program, "uST")
        uFlipLoc = GLES20.glGetUniformLocation(program, "uFlip")
        uMirrorLoc = GLES20.glGetUniformLocation(program, "uMirror")
        uQuarterLoc = GLES20.glGetUniformLocation(program, "uQuarter")
        uZoomLoc = GLES20.glGetUniformLocation(program, "uZoom")

        glReady = true

        // A preview attach that arrived before GL was ready was deferred —
        // now the context exists, finish it.
        pendingPreviewSt?.let {
            Log.i(TAG, "creating deferred preview surface")
            createPreviewEglSurface(it)
            pendingPreviewSt = null
        }
    }

    private fun buildProgram(): Int {
        val vs = """
            precision mediump float;
            attribute vec2 aPos;
            attribute vec2 aUV;
            uniform mat4 uST;
            uniform vec2 uFlip;      // 1.0 = flip that axis
            uniform float uMirror;   // 1.0 = mirror horizontally only
            uniform float uQuarter;  // rotation in quarter turns
            uniform float uZoom;     // 1.0 = full frame, >1 = zoomed in
            varying vec2 vUV;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vec2 uv = (uST * vec4(aUV, 0.0, 1.0)).xy;
                vec2 c = uv - 0.5;
                float q = uQuarter;
                // rotate uv in quarter turns around the center
                if (q > 2.5)      { c = vec2(c.y, -c.x); }
                else if (q > 1.5) { c = -c; }
                else if (q > 0.5) { c = vec2(-c.y, c.x); }
                uv = c + 0.5;
                // uFlip undoes the sensor's own inversion (orientation, always
                // applied). uMirror is the user's choice and touches only X, so
                // the picture stays upright when the mirror is turned off.
                uv = mix(uv, 1.0 - uv, uFlip);
                uv = mix(uv, vec2(1.0 - uv.x, uv.y), uMirror);
                // Zoom: sample a smaller window around the centre. sRGB-linear
                // space is irrelevant here because this is a position, not a
                // colour. Dividing by the factor keeps the centre fixed while
                // the edges move outward, i.e. it magnifies the middle.
                uv = 0.5 + (uv - 0.5) / uZoom;
                vUV = uv;
            }
        """.trimIndent()
        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUV;
            uniform samplerExternalOES sTex;
            void main() {
                gl_FragColor = texture2D(sTex, vUV);
            }
        """.trimIndent()

        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        if (v == 0 || f == 0) return 0
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            Log.e(TAG, "program link: ${GLES20.glGetProgramInfoLog(p)}")
            return 0
        }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.e(TAG, "shader compile: ${GLES20.glGetShaderInfoLog(s)}")
            return 0
        }
        return s
    }

    /** Guards the one-shot recovery retry after a failed updateTexImage. */
    private var stRetryPending = false

    /** One camera frame: consume it from the SurfaceTexture, draw, swap. */
    /** Fresh BufferQueue + SurfaceTexture. Called at GL setup and on re-open. */
    private fun createSurfaceTexture() {
        destroySurfaceTexture()
        surfaceTexture = SurfaceTexture(textureId).apply {
            // Camera renders at the negotiated size (updated at openCamera).
            setDefaultBufferSize(targetWidth.coerceAtLeast(1), targetHeight.coerceAtLeast(1))
            setOnFrameAvailableListener({ onFrame() }, glHandler)
        }
    }

    private fun destroySurfaceTexture() {
        surfaceTexture?.setOnFrameAvailableListener(null)
        surfaceTexture?.release()
        surfaceTexture = null
    }

    private fun onFrame() {
        val st = surfaceTexture ?: return
        if (!previewRunning) return   // stale callback during camera teardown
        if (encoderEglSurface == EGL14.EGL_NO_SURFACE &&
            previewEglSurface == EGL14.EGL_NO_SURFACE) return

        try {
            // updateTexImage needs the context that owns the texture current
            // — park on the pbuffer for the consumption step (the draw calls
            // below make their own surfaces current).
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniformMatrix4fv(uStLoc, 1, false, stMatrix, 0)
            GLES20.glUniform2f(uFlipLoc, 0f, if (flipY) 1f else 0f)
            GLES20.glUniform1f(uMirrorLoc, if (mirrorEnabled) 1f else 0f)
            GLES20.glUniform1f(uQuarterLoc, rotateQuarter.toFloat())
            GLES20.glUniform1f(uZoomLoc, zoomFactor)

            // Phone preview first (if attached), then the encoder surface.
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
                // Re-query every frame: the TextureView can be resized
                // (rotation, layout changes) without a new surface.
                val pw = IntArray(2)
                EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_WIDTH, pw, 0)
                EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_HEIGHT, pw, 1)
                previewSurfaceWidth = pw[0]
                previewSurfaceHeight = pw[1]
                GLES20.glViewport(0, 0, previewSurfaceWidth, previewSurfaceHeight)
                drawQuad()
                if (!EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)) {
                    // BufferQueue abandoned (view torn down): stop drawing
                    // into the dead surface; the listener re-creates us.
                    Log.e(TAG, "preview swapBuffers FAILED: 0x${EGL14.eglGetError().toString(16)}")
                    releasePreviewSurface()
                }
            }
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
                GLES20.glViewport(0, 0, captureWidth.coerceAtLeast(1), captureHeight.coerceAtLeast(1))
                drawQuad()
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            }
        } catch (e: Exception) {
            Log.e(TAG, "draw failed", e)
            // HAL1 quirk: the FIRST updateTexImage after a camera re-open can
            // fail, and when it does the frame-available cycle never resumes
            // (frames queue and drop forever). Schedule one retry — consuming
            // again restarts the cycle and the stream recovers.
            if (!stRetryPending) {
                stRetryPending = true
                glHandler.postDelayed({
                    stRetryPending = false
                    onFrame()
                }, 50)
            }
        }
    }

    private fun drawQuad() {
        vertexBuf.position(0)
        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)
        uvBuf.position(0)
        GLES20.glEnableVertexAttribArray(aUvLoc)
        GLES20.glVertexAttribPointer(aUvLoc, 2, GLES20.GL_FLOAT, false, 0, uvBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosLoc)
        GLES20.glDisableVertexAttribArray(aUvLoc)
    }

    private fun releaseEncoderSurface() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(
                eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
        encoderSurface = null
        // The GL context must stay current for updateTexImage to work — park
        // it back on the pbuffer rather than leaving it detached.
        if (pbufferSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
        }
    }
}
