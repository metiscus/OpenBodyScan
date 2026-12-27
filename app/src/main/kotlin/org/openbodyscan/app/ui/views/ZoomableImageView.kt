// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui.views

import android.content.Context
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {
    private val imgMatrix = Matrix()
    private var scale = 1f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val target = (scale * factor).coerceIn(1f, 4f)
                val applied = target / scale
                scale = target
                imgMatrix.postScale(applied, applied, detector.focusX, detector.focusY)
                imageMatrix = imgMatrix
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                dragging = true
            }
            MotionEvent.ACTION_MOVE -> if (dragging && !scaleDetector.isInProgress) {
                imgMatrix.postTranslate(event.x - lastX, event.y - lastY)
                imageMatrix = imgMatrix
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return true
    }

    fun fitWidth() {
        val d = drawable ?: return
        if (width <= 0 || d.intrinsicWidth <= 0) return
        val s = width.toFloat() / d.intrinsicWidth.toFloat()
        scale = 1f
        imgMatrix.reset()
        imgMatrix.postScale(s, s)
        imageMatrix = imgMatrix
    }
}
