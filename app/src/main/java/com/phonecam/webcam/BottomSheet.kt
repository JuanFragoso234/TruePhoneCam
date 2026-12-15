package com.phonecam.webcam

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * A non-modal sheet over the camera feed: a scrim plus a panel, as children
 * of the activity's content root (no Material Components dependency).
 *
 * Why a sheet and not a dialog: the settings need to be *seen next to* the
 * preview they change - the stream keeps running and the frame stays visible
 * behind a light scrim. In return it owes the user what a library sheet
 * gives for free:
 *
 *  - dims the preview; closes on a tap outside it
 *  - closes on hardware back ([OnBackPressedCallback])
 *  - closes when the screen rotates (its placement depends on orientation)
 *  - animates in and out, and stops moving with "reduce motion"
 */
class BottomSheet(private val activity: AppCompatActivity) {

    companion object {
        private val openSheets = mutableListOf<BottomSheet>()

        /** Close every open sheet without animation (rotation, teardown). */
        fun dismissAll() {
            openSheets.toList().forEach { it.dismissNow() }
        }
    }

    /** Called after the sheet has fully closed. */
    var onDismissed: (() -> Unit)? = null

    private val dim = View(activity).apply {
        setBackgroundColor(SCRIM_COLOR)
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        alpha = 0f
        isClickable = true
        setOnClickListener { dismiss() }
    }

    private val panel = FrameLayout(activity).apply {
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
        alpha = 0f
        // Swallow taps on the sheet itself so they never reach the scrim.
        isClickable = true
        setOnClickListener { }
    }

    private var showing = false
    private var dismissing = false
    private var requestedWidth = 0

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = dismiss()
    }

    /**
     * @param content the sheet surface (it carries its own background and
     *   corner treatment); safe-area padding is applied around it here.
     */
    fun setContentView(content: View) {
        panel.removeAllViews()
        val pad = (activity.resources.displayMetrics.density * 12).toInt()
        val holder = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, 0)
            addView(content, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        panel.addView(holder, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /**
     * @param width horizontal size of the landscape side sheet, in px.
     *   Portrait always uses a full-width bottom sheet.
     */
    fun show(width: Int) {
        if (showing) return
        showing = true
        requestedWidth = width
        openSheets.add(this)

        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        root.addView(dim)
        root.addView(panel)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            // androidx.core Insets, not android.graphics: getInsets() returns the
            // compat type, and the two are unrelated classes (not subtypes).
            // layout() takes the same type, so it passes straight through.
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            panel.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            layout(bars)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        layout(null)

        activity.onBackPressedDispatcher.addCallback(backCallback)
        backCallback.isEnabled = true

        val travel = (activity.resources.displayMetrics.density * 24).toInt().toFloat()
        val landscape = isLandscape()
        if (Motion.animationsEnabled(activity)) {
            dim.animate().alpha(SCRIM_ALPHA).setDuration(Motion.PANEL).setInterpolator(Motion.ENTER).start()
            panel.translationX = if (landscape) travel else 0f
            panel.translationY = if (landscape) 0f else travel
            panel.animate()
                .alpha(1f)
                .translationX(0f)
                .translationY(0f)
                .setDuration(Motion.PANEL)
                .setInterpolator(Motion.ENTER)
                .start()
        } else {
            dim.alpha = SCRIM_ALPHA
            panel.alpha = 1f
        }
    }

    private fun isLandscape(): Boolean {
        val m = activity.resources.displayMetrics
        return m.widthPixels > m.heightPixels
    }

    /** Width and docking for the current rotation and system bars. */
    private fun layout(insets: androidx.core.graphics.Insets?) {
        val m = activity.resources.displayMetrics
        val edge = (m.density * 8).toInt()
        val lp = panel.layoutParams as FrameLayout.LayoutParams

        if (isLandscape()) {
            // Side sheet, docked top-right, facing the preview on its left.
            lp.width = requestedWidth.coerceIn((m.density * 260).toInt(), m.widthPixels)
            lp.height = FrameLayout.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.TOP or Gravity.END
            lp.topMargin = (insets?.top ?: 0) + edge
            lp.rightMargin = (insets?.right ?: 0) + edge
            lp.bottomMargin = 0
            lp.leftMargin = 0
        } else {
            // Bottom sheet, full width, a breath above the gesture bar.
            lp.width = FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = FrameLayout.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.BOTTOM
            lp.leftMargin = (insets?.left ?: 0) + edge
            lp.rightMargin = (insets?.right ?: 0) + edge
            lp.bottomMargin = (insets?.bottom ?: 0) + (m.density * 12).toInt()
            lp.topMargin = 0
        }
        panel.layoutParams = lp
    }

    fun dismiss() = hide(animated = true)

    fun dismissNow() = hide(animated = false)

    private fun hide(animated: Boolean) {
        if (dismissing || !showing) return
        dismissing = true
        backCallback.isEnabled = false
        backCallback.remove()

        val end = Runnable {
            tearDown()
            onDismissed?.invoke()
        }
        if (animated && Motion.animationsEnabled(activity)) {
            dim.animate().alpha(0f).setDuration(Motion.NORMAL).start()
            panel.animate()
                .alpha(0f)
                .translationY(16f)
                .setDuration(Motion.NORMAL)
                .setInterpolator(Motion.EXIT_MOVE)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = end.run()
                })
                .start()
        } else {
            end.run()
        }
    }

    private fun tearDown() {
        (dim.parent as? ViewGroup)?.removeView(dim)
        (panel.parent as? ViewGroup)?.removeView(panel)
        ViewCompat.setOnApplyWindowInsetsListener(activity.findViewById(android.R.id.content)) { _, insets -> insets }
        openSheets.remove(this)
        showing = false
        dismissing = false
    }

    private val SCRIM_ALPHA = 0.82f
    private val SCRIM_COLOR = 0xD90A0B0D.toInt()
}
