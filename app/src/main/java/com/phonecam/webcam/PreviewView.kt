package com.phonecam.webcam

import android.content.Context
import android.util.AttributeSet
import android.view.TextureView

/**
 * TextureView that letterboxes the camera feed (aspect-fit, centered)
 * instead of stretching it to whatever the window shape is.
 * Call [setFrameSize] whenever the negotiated capture size changes.
 */
class PreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextureView(context, attrs) {

    private var frameWidth = 0
    private var frameHeight = 0

    fun setFrameSize(w: Int, h: Int) {
        if (w == frameWidth && h == frameHeight) return
        frameWidth = w
        frameHeight = h
        post { requestLayout() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (frameWidth <= 0 || frameHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val maxH = MeasureSpec.getSize(heightMeasureSpec)
        if (maxW == 0 || maxH == 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        val aspect = frameWidth.toFloat() / frameHeight.toFloat()
        var w = maxW
        var h = (w / aspect).toInt()
        if (h > maxH) {
            h = maxH
            w = (h * aspect).toInt()
        }
        setMeasuredDimension(w, h)
    }
}
