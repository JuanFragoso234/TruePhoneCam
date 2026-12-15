package com.phonecam.webcam

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import kotlin.math.abs

/**
 * Camera-first UI.
 *
 * The preview is the product, so the screen ships with as little chrome as
 * possible, and this class owns exactly when that chrome exists:
 *
 *  - **Onboarding** (nothing streaming yet, edge to edge): status pill,
 *    settings, bottom bar - plus a one-line hint pointing at the first step.
 *  - **Live**: only the status pill, the settings button and the bottom bar.
 *    The zoom slider is folded away behind the bar's zoom button.
 *  - **Peek**: while fingers are down for a pinch, all chrome retracts
 *    (scales toward its anchor and fades). It returns ~2.5 s after the pinch
 *    settles.
 *
 * The streaming pipeline (camera, encoder, servers, zoom) is unchanged; this
 * file only redraws its state.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var preview: PreviewView

    private lateinit var statusPill: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var settingsBtn: ImageButton
    private lateinit var bottomBar: LinearLayout
    private lateinit var actionWrap: FrameLayout
    private lateinit var startButton: TextView
    private lateinit var stopButton: LinearLayout
    private lateinit var infoBtn: ImageButton
    private lateinit var infoBadge: View
    private lateinit var zoomGroup: LinearLayout
    private lateinit var zoomPill: TextView
    private lateinit var zoomSeek: SeekBar
    private lateinit var notice: TextView
    private lateinit var hint: LinearLayout

    private var cameraEngine: Camera1Engine? = null

    @Volatile
    private var encoder: H264Encoder? = null

    @Volatile
    private var webServer: WebServer? = null

    @Volatile
    private var videoServer: VideoStreamServer? = null

    @Volatile
    private var streaming = false

    /** Actual capture dimensions, needed to (re)create the encoder. */
    private var captureWidth = 640
    private var captureHeight = 480

    /** True once the camera has handed us frames (there is something to show). */
    @Volatile
    private var cameraLive = false

    // ---- settings (persisted) -------------------------------------------------
    private val prefs: SharedPreferences by lazy {
        getSharedPreferences("phonecam", MODE_PRIVATE)
    }
    private var resIndex = 1      // 640x480
    private var fpsIndex = 2      // 30
    private var bitrateIndex = 2  // 1.5 Mbps
    private var infoPort = 8080
    private var videoPort = 8081
    private var zoom = 1.0f

    /**
     * Front-camera mirror. Applied in the GL pass, so it reaches the PC too.
     * Default off: the phone used to hard-code the front flip, which made the
     * stream mirrored with no way to turn it off.
     */
    private var mirror = false

    @Volatile
    private var currentFps = 30

    @Volatile
    private var currentBitrate = 1_500_000

    private val resolutionLabels = listOf("320 × 240", "640 × 480", "1280 × 720", "1920 × 1080 (Highest)")
    private val resolutionValues = listOf(320 to 240, 640 to 480, 1280 to 720, 1920 to 1080)
    private val fpsLabels = listOf("15 fps", "24 fps", "30 fps", "60 fps")
    private val fpsValues = listOf(15, 24, 30, 60)
    private val bitrateLabels = listOf("400 Kbps", "800 Kbps", "1.5 Mbps", "3 Mbps", "6 Mbps")
    private val bitrateValues = listOf(400_000, 800_000, 1_500_000, 3_000_000, 6_000_000)

    private val encoderLock = Any()

    // ---- view-layer state -----------------------------------------------------

    /** Re-polls the connection state for the status pill. */
    private val statusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val statusTicker = object : Runnable {
        override fun run() {
            updateStatus()
            statusHandler.postDelayed(this, 1000)
        }
    }

    /** The onboarding hint has been shown and dismissed. */
    private var onboardingDismissed = false
    private var settingsOpen = false

    /** Bottom bar is out (as opposed to retracted for a pinch). */
    private var chromeVisible = true
    private val pinchEnd = Runnable { showChrome() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        loadSettings()
        setContentView(R.layout.activity_main)

        preview = findViewById(R.id.preview)
        statusPill = findViewById(R.id.statusPill)
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        settingsBtn = findViewById(R.id.settingsBtn)
        bottomBar = findViewById(R.id.bottomBar)
        actionWrap = findViewById(R.id.actionWrap)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        infoBtn = findViewById(R.id.infoBtn)
        infoBadge = findViewById(R.id.infoBadge)
        zoomGroup = findViewById(R.id.zoomGroup)
        zoomPill = findViewById(R.id.zoomPill)
        zoomSeek = findViewById(R.id.zoomSeek)
        notice = findViewById(R.id.notice)
        hint = findViewById(R.id.hint)

        setupEdgeToEdge()
        setupControls()
        setupZoomSlider()
        notice.setOnClickListener { hideNotice() }

        hint.alpha = 0f
        updateStatus()
        updateZoomUi()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        } else {
            initCamera()
        }

        statusHandler.postDelayed(statusTicker, 600)
        // Give the user a moment to register what they are looking at, then
        // offer the one next step.
        statusHandler.postDelayed({ applyChrome() }, 600)
    }

    // ---- window / layout ---------------------------------------------------------

    /**
     * Edge to edge: the feed runs under the status and navigation bars. Insets
     * are folded into the chrome margins so nothing hides under a notch or
     * gesture bar, without painting a hard band over the image.
     */
    private fun setupEdgeToEdge() {
        // The feed draws under the bars; the bars themselves are hidden while
        // the app has focus (see hideSystemBars) and can be swiped in.
        WindowCompat.setDecorFitsSystemWindows(window, true)
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val base = resources.getDimensionPixelSize(R.dimen.hud_margin)
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val bars: Insets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            statusPill.updateMargins(left = base + bars.left, top = base + bars.top)
            settingsBtn.updateMargins(right = base + bars.right, top = base + bars.top)
            bottomBar.updateMargins(left = base + bars.left, right = base + bars.right, bottom = base + bars.bottom)
            notice.updateMargins(bottom = base + bars.bottom + dp(72))
            hint.updateMargins(bottom = base + bars.bottom + dp(72))
            insets
        }
    }

    /** Sets only the given margins, keeping the others. */
    private fun View.updateMargins(left: Int? = null, top: Int? = null, right: Int? = null, bottom: Int? = null) {
        val lp = layoutParams as ViewGroup.MarginLayoutParams
        val next = intArrayOf(left ?: lp.leftMargin, top ?: lp.topMargin, right ?: lp.rightMargin, bottom ?: lp.bottomMargin)
        if (next.contentEquals(intArrayOf(lp.leftMargin, lp.topMargin, lp.rightMargin, lp.bottomMargin))) return
        lp.leftMargin = next[0]
        lp.topMargin = next[1]
        lp.rightMargin = next[2]
        lp.bottomMargin = next[3]
        requestLayout()
    }

    private fun setupControls() {
        startButton.setOnClickListener { onStartStopClicked() }
        stopButton.setOnClickListener { onStartStopClicked() }
        settingsBtn.setOnClickListener { openSettings() }
        infoBtn.setOnClickListener { showConnectionDialog() }
        statusPill.setOnClickListener { showConnectionDialog() }
        // Tapping the readout is a quick way back to 1x.
        zoomPill.setOnClickListener { resetZoom() }
        hint.setOnClickListener { dismissOnboarding() }

        // The bar collapses while the user has fingers on the glass so the
        // pinch gesture owns the whole frame. Release brings it back.
        preview.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    statusHandler.removeCallbacks(pinchEnd)
                    if (chromeVisible) hideChromeForGesture()
                }
                android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                    statusHandler.removeCallbacks(pinchEnd)
                }
                android.view.MotionEvent.ACTION_POINTER_UP,
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    statusHandler.removeCallbacks(pinchEnd)
                    statusHandler.postDelayed(pinchEnd, GESTURE_RETURN_MS)
                }
            }
            pinch.onTouchEvent(event)
            true
        }
    }

    // ---- chrome -----------------------------------------------------------------

    /**
     * Applies the current state to the chrome: the action button, the
     * onboarding hint, the info badge. Cheap when nothing changed - safe to
     * call from the 1 s status tick.
     */
    private fun applyChrome() {
        if (settingsOpen) return
        updateActionButton()

        val kind = statusKind()
        // The hint and the notice occupy the same slot above the bar, so they
        // must never be visible together: a notice outranks a teachable tip.
        val showHint = !onboardingDismissed && chromeVisible && kind != StatusKind.LIVE &&
            notice.visibility != View.VISIBLE
        if (showHint) {
            if (hint.visibility != View.VISIBLE) {
                Motion.fadeIn(hint)
                statusHandler.removeCallbacks(onboardingTimer)
                statusHandler.postDelayed(onboardingTimer, ONBOARDING_MS)
            }
        } else if (hint.visibility == View.VISIBLE) {
            Motion.fadeOut(hint)
        }

        // Badge: streaming, but no PC has attached yet - point at "info".
        val showBadge = kind == StatusKind.WAITING && !onboardingDismissed
        if (showBadge && infoBadge.visibility != View.VISIBLE) {
            Motion.fadeIn(infoBadge, Motion.FAST)
        } else if (!showBadge && infoBadge.visibility == View.VISIBLE) {
            Motion.fadeOut(infoBadge, Motion.FAST)
        }
    }

    private val onboardingTimer = Runnable {
        if (!streaming) {
            onboardingDismissed = true
            Motion.fadeOut(hint)
            applyChrome()
        }
    }

    private fun dismissOnboarding() {
        statusHandler.removeCallbacks(onboardingTimer)
        if (onboardingDismissed) return
        onboardingDismissed = true
        if (hint.visibility == View.VISIBLE) Motion.fadeOut(hint)
        infoBadge.visibility = View.GONE
    }

    /** Single source of truth for the focal control: Start <-> Stop. */
    private fun updateActionButton() {
        startButton.visibility = if (streaming) View.GONE else View.VISIBLE
        stopButton.visibility = if (streaming) View.VISIBLE else View.GONE
    }

    /** Retracts all chrome for the duration of a gesture. */
    private fun hideChromeForGesture() {
        if (!chromeVisible || settingsOpen) return
        chromeVisible = false
        // Top-left retracts towards its corner, bottom bar towards its centre.
        Motion.retract(statusPill, pivotX = 0f)
        Motion.retract(settingsBtn, pivotX = 1f)
        Motion.retract(bottomBar, pivotX = 0.5f)
        if (notice.visibility == View.VISIBLE) hideNotice()
        if (hint.visibility == View.VISIBLE) {
            // It already did its job if the user got this far.
            dismissOnboarding()
        }
    }

    private fun showChrome() {
        if (chromeVisible) return
        chromeVisible = true
        Motion.enter(statusPill, fromScale = 0.92f, distance = -6f, overshoot = false)
        Motion.enter(settingsBtn, fromScale = 0.88f, distance = -6f, overshoot = false)
        Motion.enter(bottomBar, fromScale = 0.98f, distance = dp(12).toFloat())
        statusHandler.removeCallbacks(onboardingTimer)
        applyChrome()
    }

    // ---- status ----------------------------------------------------------------

    private enum class StatusKind {
        /** Not serving anyone. */
        OFF,
        /** Serving, but no PC connected. */
        WAITING,
        /** A PC is attached and pulling frames. */
        LIVE,
        /** Serving, but the phone stopped delivering frames. */
        CAMERA_ERROR
    }

    private fun statusKind(): StatusKind = when {
        !streaming -> StatusKind.OFF
        !cameraLive -> StatusKind.CAMERA_ERROR
        videoServer?.clientConnected == true -> StatusKind.LIVE
        else -> StatusKind.WAITING
    }

    /**
     * One word and one dot per state:
     *   Off          grey  - nothing is being served
     *   Waiting      grey  - serving, no PC has connected yet
     *   Live         green - a PC is watching
     *   Camera error red   - serving, but the camera is not delivering
     */
    private fun updateStatus() {
        val (label, dot) = when (statusKind()) {
            StatusKind.LIVE -> R.string.status_live to R.color.live_dot
            StatusKind.WAITING -> R.string.status_waiting to R.color.idle_dot
            StatusKind.CAMERA_ERROR -> R.string.status_camera_error to R.color.alert_dot
            StatusKind.OFF -> R.string.status_off to R.color.idle_dot
        }
        val text = getString(label)
        if (statusText.text != text) statusText.text = text
        statusDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, dot))
        applyChrome()
    }

    // ---- settings sheet -----------------------------------------------------------

    /**
     * Settings as a side sheet (landscape) / bottom sheet (portrait). The
     * preview and the stream keep running while the user tunes it, and one
     * tap outside or Back puts it away.
     */
    private fun openSettings() {
        if (settingsOpen) return
        settingsOpen = true
        statusHandler.removeCallbacks(pinchEnd)
        if (notice.visibility == View.VISIBLE) hideNotice()

        val content = layoutInflater.inflate(R.layout.sheet_settings, null)
        val sheet = BottomSheet(this)
        sheet.setContentView(content)
        sheet.onDismissed = { settingsOpen = false }

        val bitrateValue = content.findViewById<TextView>(R.id.bitrateValue)
        val portsValue = content.findViewById<TextView>(R.id.portsValue)
        val connectionValue = content.findViewById<TextView>(R.id.connectionValue)
        val mirrorValue = content.findViewById<TextView>(R.id.mirrorValue)

        fun refresh() {
            renderSegments(content, R.id.resSegments, resolutionLabels.map { it.substringBefore(" ") }, resIndex) { i ->
                resIndex = i
                val (w, h) = resolutionValues[i]
                cameraEngine?.setResolution(w, h)
                saveSettings()
                refresh()
            }
            renderSegments(content, R.id.fpsSegments, fpsValues.map { it.toString() }, fpsIndex) { i ->
                if (i != fpsIndex) {
                    fpsIndex = i
                    currentFps = fpsValues[i]
                    runtimeFps = null   // user chose again - drop the override
                    // Re-open the camera with the new fps range; the
                    // onSizeChanged callback refreshes the encoder.
                    cameraEngine?.setFps(currentFps)
                    restartEncoder()
                    saveSettings()
                    refresh()
                }
            }
            bitrateValue.text = bitrateLabels[bitrateIndex]
            portsValue.text = getString(R.string.ports_summary, infoPort, videoPort)
            connectionValue.text = wifiIp() ?: "—"
            mirrorValue.text = getString(if (mirror) R.string.value_on else R.string.value_off)
        }
        refresh()

        // Tap toggles: one decision, no submenu, and the change is visible in
        // the preview immediately because the flip happens in the GL pass.
        content.findViewById<View>(R.id.rowMirror).setOnClickListener {
            mirror = !mirror
            cameraEngine?.setMirror(mirror)
            saveSettings()
            refresh()
        }

        content.findViewById<View>(R.id.rowBitrate).setOnClickListener {
            showPresetMenu(it, bitrateLabels, bitrateIndex) { i ->
                if (i != bitrateIndex) {
                    bitrateIndex = i
                    currentBitrate = bitrateValues[i]
                    restartEncoder()
                    saveSettings()
                    refresh()
                }
            }
        }
        content.findViewById<View>(R.id.rowPorts).setOnClickListener {
            showPortsDialog { refresh() }
        }
        content.findViewById<View>(R.id.rowConnection).setOnClickListener {
            sheet.dismiss()
            showConnectionDialog()
        }

        sheet.show((resources.displayMetrics.widthPixels * 0.44f).toInt())
    }

    /**
     * Fills a segmented control. Labels are short ("1080p", "30"); the
     * selected one is accent-filled, the rest are quiet text on an inset
     * track. Rebuilt on every refresh so selection is always truthful.
     */
    private fun renderSegments(
        parent: View,
        containerId: Int,
        labels: List<String>,
        checked: Int,
        onPick: (Int) -> Unit
    ) {
        val row = parent.findViewById<LinearLayout>(containerId)
        row.removeAllViews()
        labels.forEachIndexed { i, label ->
            val tv = layoutInflater.inflate(R.layout.widget_segment_label, row, false) as TextView
            tv.text = label
            tv.isSelected = i == checked
            // Colour comes from @color/segment_label_text, keyed off the same
            // selected state as the pill behind it.
            tv.contentDescription = label
            tv.setOnClickListener { onPick(i) }
            row.addView(tv)
        }
    }

    /**
     * Preset picker as a properly anchored popup on the app's dark material,
     * with a tick on the current option.
     */
    private fun showPresetMenu(anchor: View, labels: List<String>, checked: Int, onPick: (Int) -> Unit) {
        val popup = PopupMenu(this, anchor)
        labels.forEachIndexed { i, label ->
            val item = popup.menu.add(0, i, i, label)
            item.icon = ContextCompat.getDrawable(
                this,
                if (i == checked) R.drawable.ic_check else R.drawable.ic_check_placeholder
            )
        }
        popup.setOnMenuItemClickListener { item ->
            onPick(item.itemId)
            true
        }
        popup.show()
    }

    // ---- zoom -------------------------------------------------------------------

    /**
     * Binds the inline on-screen slider (0..ZOOM_STEPS maps linearly to 1x..5x)
     * and the pinch gesture to the same [applyZoom] path, so both stay in sync:
     * pinching moves the thumb, dragging the thumb matches the preview.
     */
    private fun setupZoomSlider() {
        zoomSeek.progress = zoomToProgress(zoom)
        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) applyZoom(progressToZoom(p))
            }
            override fun onStartTrackingTouch(bar: SeekBar) { }
            override fun onStopTrackingTouch(bar: SeekBar) {
                // Persist once the drag ends, not on every pixel of movement.
                saveSettings()
            }
        })
    }

    private fun zoomToProgress(factor: Float): Int =
        Math.round((factor - MIN_ZOOM) / (MAX_ZOOM - MIN_ZOOM) * ZOOM_STEPS)
            .coerceIn(0, ZOOM_STEPS)

    private fun progressToZoom(progress: Int): Float =
        MIN_ZOOM + (progress.toFloat() / ZOOM_STEPS) * (MAX_ZOOM - MIN_ZOOM)

    /**
     * Pinch on the preview to zoom. The scale is applied to the GL pass that
     * already runs for every frame, so the desktop client sees the zoom
     * instantly with no reconnect and no extra latency.
     */
    /**
     * Pinch on the preview to zoom. The scale is applied to the GL pass that
     * already runs for every frame, so the desktop client sees the zoom
     * instantly with no reconnect and no extra latency.
     *
     * Built lazily, never in a field initializer: ScaleGestureDetector reads
     * ViewConfiguration from getResources(), and during field initialization
     * the Activity has no base context yet, so the constructor NPEs inside
     * ContextThemeWrapper and the process dies before onCreate.
     */
    private val pinch: android.view.ScaleGestureDetector by lazy {
        android.view.ScaleGestureDetector(
            this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    // Multiply by the incremental factor so the gesture feels
                    // continuous rather than snapping to the detector's span.
                    applyZoom(zoom * detector.scaleFactor)
                    return true
                }
            }
        )
    }

    /** Clamps, applies to the engine and refreshes slider + readout. */
    private fun applyZoom(factor: Float) {
        val clamped = factor.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (clamped == zoom) return
        zoom = clamped
        cameraEngine?.setZoom(zoom)
        // Keep the thumb in step (pinch lands here too); guard against the
        // listener re-entering applyZoom.
        val p = zoomToProgress(zoom)
        if (zoomSeek.progress != p) zoomSeek.progress = p
        updateZoomUi()
    }

    private fun resetZoom() {
        applyZoom(MIN_ZOOM)
        saveSettings()
    }

    /**
     * The slider always shows its own value, so there is no hidden mode to
     * discover. The readout is accent-coloured only while the shot is actually
     * zoomed; at 1.0x it stays quiet, because "no zoom" is the normal state.
     */
    private fun updateZoomUi() {
        val zoomed = abs(zoom - MIN_ZOOM) > 0.01f
        zoomPill.text = String.format(java.util.Locale.US, "%.1f×", zoom)
        zoomPill.setTextColor(
            ContextCompat.getColor(this, if (zoomed) R.color.accent else R.color.text_secondary)
        )
    }

    // ---- dialogs ----------------------------------------------------------------

    /**
     * The one thing a user needs on the PC is a string typed across the room,
     * so the address is the display element: monospace, large, selectable,
     * with an explicit Copy.
     */
    private fun showConnectionDialog() {
        dismissOnboarding()
        val ip = wifiIp()
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.connection_title)
            .setView(R.layout.dialog_connection)
            .setPositiveButton(R.string.action_copy, null)
            .setNegativeButton(R.string.cd_close, null)
            .create()
        dialog.setOnShowListener {
            // findViewById is nullable in Kotlin; these three ids are
            // guaranteed by dialog_connection.xml, so they are asserted once
            // here instead of at every use below.
            val ipView = dialog.findViewById<TextView>(R.id.connectionIp)!!
            val portsView = dialog.findViewById<TextView>(R.id.connectionPorts)!!
            val stepsView = dialog.findViewById<TextView>(R.id.connectionSteps)!!
            val copy = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            if (ip == null) {
                dialog.setTitle(R.string.connection_title)
                ipView.text = getString(R.string.connection_no_network)
                ipView.textSize = 15f
                ipView.setTypeface(android.graphics.Typeface.SANS_SERIF)
                ipView.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                portsView.visibility = View.GONE
                stepsView.visibility = View.GONE
                copy?.visibility = View.GONE
            } else {
                ipView.text = ip
                portsView.text = getString(R.string.connection_ports_value, infoPort, videoPort)
                if (!streaming) {
                    stepsView.text = getString(R.string.connection_idle).plus("\n\n")
                        .plus(getString(R.string.connection_steps))
                }
                copy?.setOnClickListener {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("TruePhoneCam address", ip))
                    Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog.show()
    }

    private fun showPortsDialog(onSaved: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val infoInput = portField(R.string.ports_hint, infoPort)
        val videoInput = portField(R.string.ports_video_hint, videoPort)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        row.addView(infoInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(videoInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(12)
        })
        box.addView(row)

        AlertDialog.Builder(this)
            .setTitle(R.string.ports_title)
            .setView(box)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val i = infoInput.text.toString().toIntOrNull() ?: -1
                val v = videoInput.text.toString().toIntOrNull() ?: -1
                if (i in 1..65535 && v in 1..65535) {
                    val changed = i != infoPort || v != videoPort
                    infoPort = i
                    videoPort = v
                    saveSettings()
                    if (changed) restartServersIfStreaming()
                    onSaved()
                } else {
                    Toast.makeText(this, R.string.ports_invalid, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun portField(hintRes: Int, value: Int): EditText = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        hint = getString(hintRes)
        setText(value.toString())
        setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        setHintTextColor(ContextCompat.getColor(context, R.color.text_muted))
        textSize = 16f
        setBackgroundResource(R.drawable.bg_field)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        isSingleLine = true
    }

    // ---- settings ----------------------------------------------------------------

    private fun loadSettings() {
        // v2 key: default is the highest resolution (the camera falls back to
        // the best supported size at open).
        resIndex = prefs.getInt("resIndex.v2", resolutionValues.size - 1).coerceIn(0, resolutionValues.size - 1)
        fpsIndex = prefs.getInt("fpsIndex", 2).coerceIn(0, fpsValues.size - 1)
        bitrateIndex = prefs.getInt("bitrateIndex", 2).coerceIn(0, bitrateValues.size - 1)
        infoPort = prefs.getInt("infoPort", 8080)
        videoPort = prefs.getInt("videoPort", 8081)
        zoom = prefs.getFloat("zoom", 1.0f).coerceIn(MIN_ZOOM, MAX_ZOOM)
        mirror = prefs.getBoolean("mirror", false)
        currentFps = fpsValues[fpsIndex]
        currentBitrate = bitrateValues[bitrateIndex]
    }

    /**
     * Above 720p the base bitrate tier would look blocky, so scale it up with
     * the pixel count (capped at 8 Mbps). Never scales below the picked tier.
     */
    private fun effectiveBitrate(): Int {
        val area = captureWidth * captureHeight
        val base = 1280 * 720
        if (area <= base) return currentBitrate
        return minOf(8_000_000, (currentBitrate.toLong() * area / base).toInt())
    }

    /**
     * Runtime fps override. Null = follow the user's fps setting. Set by the
     * encoder-overload fallback (never persisted - the user's menu choice
     * stays untouched) and cleared when they pick a fps again.
     */
    @Volatile
    private var runtimeFps: Int? = null

    /**
     * The hardware encoder cannot sustain the current config (its input
     * queue fills up = seconds of lag + dropped frames, on any transport).
     * Step down one rung at a time: 60 -> 30 fps first, then the resolution
     * to 720p. The user's saved settings are not modified.
     */
    private fun handleEncoderOverload() {
        runOnUiThread {
            val activeFps = runtimeFps ?: currentFps
            when {
                activeFps > 30 -> {
                    runtimeFps = 30
                    // Plain language first, numbers second: the user needs to
                    // know the stream still works, not the frame budget math.
                    showNotice(getString(R.string.notice_fps_dropped, activeFps, 30))
                    cameraEngine?.setFps(30)   // camera re-open restarts the encoder
                }
                captureHeight > 720 || captureWidth > 1280 -> {
                    showNotice(
                        getString(R.string.notice_res_dropped, captureWidth, captureHeight, 1280, 720)
                    )
                    cameraEngine?.setResolution(1280, 720)
                }
                else -> {
                    // Already at the floor; nothing left to step down to.
                }
            }
        }
    }

    // ---- notices ------------------------------------------------------------------

    private var noticeHide: Runnable? = null

    /**
     * Shows a transient message above the bar.
     *
     * Toast is deliberately avoided here: the system draws it above the bottom
     * edge, which put "Encoder too slow..." on top of the Start button at the
     * exact moment the user was about to tap it.
     */
    private fun showNotice(text: String) {
        noticeHide?.let { notice.removeCallbacks(it) }
        notice.text = text
        if (notice.visibility != View.VISIBLE) {
            notice.visibility = View.VISIBLE
            Motion.enter(notice, fromScale = 0.96f, distance = dp(8).toFloat())
        }
        val hide = Runnable { hideNotice() }
        noticeHide = hide
        // Long enough to read two short lines without lingering as furniture.
        notice.postDelayed(hide, 4500L)
        // Yield the slot above the bar to the notice while it is up.
        if (hint.visibility == View.VISIBLE) Motion.fadeOut(hint)
    }

    private fun hideNotice() {
        noticeHide?.let { notice.removeCallbacks(it) }
        noticeHide = null
        Motion.retract(notice)   // sets visibility itself once the exit lands
        // Re-evaluate chrome so the onboarding hint can reclaim the slot.
        applyChrome()
    }

    private fun saveSettings() {
        prefs.edit()
            .putInt("resIndex.v2", resIndex)
            .putInt("fpsIndex", fpsIndex)
            .putInt("bitrateIndex", bitrateIndex)
            .putInt("infoPort", infoPort)
            .putInt("videoPort", videoPort)
            .putFloat("zoom", zoom)
            .putBoolean("mirror", mirror)
            .apply()
    }

    // ---- camera / encoder --------------------------------------------------------

    private fun initCamera() {
        cameraEngine = Camera1Engine(
            context = this,
            textureView = preview,
            onError = { msg ->
                runOnUiThread {
                    // The pill is reserved for state; the toast carries the words.
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    updateStatus()
                }
            }
        ).also { engine ->
            engine.attachPreview()
            engine.onSizeChanged = { w, h ->
                captureWidth = w
                captureHeight = h
                cameraLive = true
                runOnUiThread { preview.setFrameSize(w, h) }
                // Create the encoder for the negotiated size, then hand its
                // input surface to the camera - capture starts from there.
                // MediaCodec init is heavy: it must NEVER run on the UI
                // thread, or the app freezes (ANR).
                restartEncoder()
            }
            val (w, h) = resolutionValues[resIndex]
            engine.setResolution(w, h)
            engine.setFps(currentFps)
            engine.setZoom(zoom)
            engine.setMirror(mirror)
            engine.start()
        }
    }

    /** Background thread for heavy MediaCodec work - never the UI thread. */
    private val encoderThread = android.os.HandlerThread("PhoneCamEncoder").apply { start() }
    private val encoderHandler = android.os.Handler(encoderThread.looper)

    /**
     * (Re)creates the hardware H.264 encoder for the current capture size,
     * frame rate and bitrate. Always runs on [encoderHandler], never on the
     * UI thread.
     */
    private fun restartEncoder() {
        if (captureWidth <= 0 || captureHeight <= 0) return

        encoderHandler.post {
            synchronized(encoderLock) {
                val old = encoder

                val enc = H264Encoder(
                    width = captureWidth,
                    height = captureHeight,
                    frameRate = runtimeFps ?: currentFps,
                    bitRate = effectiveBitrate(),
                    onConfig = { cfg ->
                        // The encoder keeps the config too; hand it straight to the
                        // server if one is already running.
                        videoServer?.setConfig(cfg)
                    },
                    onFrame = { au -> videoServer?.offerFrame(au) },
                    onOverloaded = { handleEncoderOverload() }
                )

                if (!enc.start()) {
                    runOnUiThread {
                        Toast.makeText(this, R.string.encoder_failed, Toast.LENGTH_LONG).show()
                    }
                    return@post
                }
                encoder = enc

                // Hand the new surface to the camera first; only retire the
                // old encoder once the capture session has moved away from it.
                cameraEngine?.setVideoSurface(enc.inputSurface)
                encoderHandler.postDelayed({ old?.stop() }, 300)
            }
        }
    }

    // ---- streaming ----------------------------------------------------------------

    private fun onStartStopClicked() {
        if (streaming) stopServers() else startServers()
        updateStatus()
    }

    private fun startServers() {
        if (encoder == null) {
            Toast.makeText(this, R.string.encoder_not_ready, Toast.LENGTH_SHORT).show()
            return
        }

        val video = VideoStreamServer(videoPort) { encoder?.requestKeyFrame() }
        if (!video.start()) {
            Toast.makeText(this, getString(R.string.video_port_failed, videoPort), Toast.LENGTH_LONG).show()
            return
        }
        videoServer = video

        // Hand over the SPS/PPS the encoder already produced, otherwise the
        // client would have to wait for the next keyframe preamble. If the
        // codec has not reported one yet the encoder will send it itself.
        encoder?.config?.let { video.setConfig(it) }
        // A fresh client cannot decode until an IDR; ask for one now.
        encoder?.requestKeyFrame()

        webServer = WebServer(
            port = infoPort,
            infoProvider = {
                WebServer.ServerInfo(
                    state = "streaming",
                    width = captureWidth,
                    height = captureHeight,
                    fps = currentFps,
                    videoPort = videoPort,
                    connectedClients = videoServer?.let { if (it.clientConnected) 1 else 0 } ?: 0,
                    mirror = mirror
                )
            },
            // The desktop "Mirror" switch drives the phone's real flip, so the
            // two can no longer disagree: this is the same state the phone's
            // own settings row edits.
            mirrorControl = { on ->
                runOnUiThread {
                    mirror = on
                    cameraEngine?.setMirror(on)
                    saveSettings()
                }
                on
            },
            mirrorState = { mirror }
        ).also { it.start() }

        streaming = true
        updateActionButton()
        // Starting ends onboarding: the "waiting" hint becomes the "waiting"
        // status pill, and the connection card points at the IP.
        statusHandler.postDelayed({ if (streaming) dismissOnboarding() }, ONBOARDING_AFTER_START_MS)
    }

    private fun stopServers() {
        webServer?.stop()
        webServer = null
        videoServer?.stop()
        videoServer = null
        streaming = false
        updateActionButton()
    }

    /** Re-open the servers on the new ports without touching the camera. */
    private fun restartServersIfStreaming() {
        if (!streaming) return
        webServer?.stop()
        webServer = null
        videoServer?.stop()
        videoServer = null
        startServers()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                initCamera()
            } else {
                Toast.makeText(this, R.string.camera_permission_required, Toast.LENGTH_LONG).show()
                updateStatus()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Landscape <-> landscape flip: re-apply the camera orientation
        // correction for the new display rotation.
        cameraEngine?.onDisplayRotationChanged()
        // The sheet's placement depends on orientation; let the user reopen it.
        BottomSheet.dismissAll()
    }

    /** Immersive, but a swipe from the edge still reveals the system bars. */
    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onDestroy() {
        super.onDestroy()
        statusHandler.removeCallbacksAndMessages(null)
        stopServers()
        encoder?.stop()
        cameraEngine?.stop()
    }

    /**
     * The phone's LAN address: prefer wlan/eth/hotspot interfaces (cellular
     * rmnet interfaces are useless to the PC), fall back to any active IPv4.
     * Returns null when no usable network is up.
     */
    private fun wifiIp(): String? {
        try {
            val fallback = mutableListOf<Inet4Address>()
            for (intf in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (intf.isLoopback || !intf.isUp) continue
                val name = intf.name.lowercase()
                val preferred = name.startsWith("wlan") || name.startsWith("swlan") ||
                    name.startsWith("ap") || name.startsWith("eth")
                for (addr in Collections.list(intf.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isAnyLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (preferred) return ip
                        fallback.add(addr)
                    }
                }
            }
            return fallback.firstOrNull()?.hostAddress
        } catch (_: Exception) {
            return null
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_CAMERA = 1
        private const val MIN_ZOOM = 1.0f
        private const val MAX_ZOOM = 5.0f
        /** Slider resolution: 100 steps over 1x..5x = 0.04x per tick. */
        private const val ZOOM_STEPS = 100

        /** Chrome comes back this long after the pinch settles. */
        private const val GESTURE_RETURN_MS = 2500L
        /** The onboarding hint retires itself if nobody starts streaming. */
        private const val ONBOARDING_MS = 9000L
        /** ...and right after Start, where it has done its job. */
        private const val ONBOARDING_AFTER_START_MS = 2000L
        /** The zoom slider tucks itself away after this much idleness. */
        }
}
