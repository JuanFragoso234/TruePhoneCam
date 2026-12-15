package com.phonecam.webcam

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.content.Context
import android.provider.Settings
import android.view.View
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator

/**
 * The app's motion vocabulary, in one place.
 *
 * - Entering / settling motion: [ENTER] (custom ease-out - the built-in
 *   curves are too weak, and ease-in delays the first frame the user sees).
 * - On-screen movement / retraction: [EXIT_MOVE].
 * - Only transform and alpha are animated (GPU-composited).
 * - Reduce motion (system animation scale 0) keeps fades, drops movement.
 */
object Motion {

    val ENTER: TimeInterpolator = PathInterpolator(0.23f, 1f, 0.32f, 1f)
    val EXIT_MOVE: TimeInterpolator = PathInterpolator(0.77f, 0f, 0.175f, 1f)
    private val OVERSHOOT: TimeInterpolator = OvershootInterpolator(1.6f)

    const val FAST = 140L
    const val NORMAL = 160L
    const val PANEL = 220L

    fun animationsEnabled(context: Context): Boolean = try {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
    } catch (_: Exception) {
        true
    }

    /**
     * Bring a control in from a smaller scale (never from zero) and a short
     * drop, with a soft overshoot so it lands rather than appears.
     */
    fun enter(
        v: View,
        fromScale: Float = 0.86f,
        distance: Float = 20f,
        duration: Long = PANEL,
        overshoot: Boolean = true
    ) {
        v.animate().cancel()
        v.visibility = View.VISIBLE
        if (!animationsEnabled(v.context)) {
            v.alpha = 0f
            v.animate().alpha(1f).setDuration(NORMAL).start()
            return
        }
        v.alpha = 0f
        v.translationY = distance
        v.scaleX = fromScale
        v.scaleY = fromScale
        v.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(duration)
            .setInterpolator(if (overshoot) OVERSHOOT else ENTER)
            .start()
    }

    /**
     * Retract: shrink towards [pivotX] and fade. Used when the chrome should
     * stop competing with the frame (pinch to zoom, onboarding).
     */
    fun retract(v: View, pivotX: Float = 0.5f, duration: Long = NORMAL) {
        v.animate().cancel()
        if (v.visibility != View.VISIBLE) return
        if (!animationsEnabled(v.context)) {
            v.visibility = View.GONE
            return
        }
        v.pivotX = v.width * pivotX
        v.animate()
            .alpha(0f)
            .scaleX(0.92f)
            .scaleY(0.92f)
            .setDuration(duration)
            .setInterpolator(EXIT_MOVE)
            .setListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    v.animate().setListener(null)
                    if (!cancelled) {
                        v.visibility = View.GONE
                        // Reset transform so the next [enter] starts clean.
                        v.alpha = 1f
                        v.scaleX = 1f
                        v.scaleY = 1f
                        v.pivotX = v.width / 2f
                    }
                }
            })
            .start()
    }

    fun fadeIn(v: View, duration: Long = NORMAL) {
        v.animate().cancel()
        v.visibility = View.VISIBLE
        v.alpha = 0f
        v.animate().alpha(1f).setDuration(duration).start()
    }

    fun fadeOut(v: View, duration: Long = FAST, endVisibility: Int = View.GONE) {
        v.animate().cancel()
        if (v.visibility != View.VISIBLE) return
        v.animate().alpha(0f).setDuration(duration).setListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(animation: Animator) {
                v.animate().setListener(null)
                if (!cancelled) {
                    v.visibility = endVisibility
                    v.alpha = 1f
                }
            }
        }).start()
    }
}
