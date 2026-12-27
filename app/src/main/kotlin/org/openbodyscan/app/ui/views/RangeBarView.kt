// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

class RangeBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var markerFraction: Float? = null

    fun setMarker(value: Double?, min: Double?, max: Double?) {
        markerFraction = if (value != null && min != null && max != null && max > min) {
            val span = max - min
            ((value - (min - span * 0.75)) / (span * 2.5)).toFloat().coerceIn(0.04f, 0.96f)
        } else {
            null
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val barH = h * 0.45f
        val top = (h - barH) / 2f

        paint.color = Color.parseColor("#D97706")
        canvas.drawRect(0f, top, w * 0.30f, top + barH, paint)
        paint.color = Color.parseColor("#059669")
        canvas.drawRect(w * 0.30f, top, w * 0.70f, top + barH, paint)
        paint.color = Color.parseColor("#DC2626")
        canvas.drawRect(w * 0.70f, top, w, top + barH, paint)

        markerFraction?.let { frac ->
            paint.color = Color.parseColor("#0F172A")
            canvas.drawCircle(frac * w, h / 2f, barH * 0.85f, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(frac * w, h / 2f, barH * 0.42f, paint)
        }
    }
}
