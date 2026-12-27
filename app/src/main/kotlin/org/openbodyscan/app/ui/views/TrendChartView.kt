// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

class TrendChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        strokeWidth = 2f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F766E")
        strokeWidth = 5f
        style = Paint.Style.STROKE
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F766E")
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#475569")
        textSize = 28f
    }

    private var points: List<Pair<String, Double>> = emptyList()

    fun setData(data: List<Pair<String, Double>>) {
        points = data
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val padL = 78f
        val padR = 28f
        val padT = 28f
        val padB = 42f
        val w = width - padL - padR
        val h = height - padT - padB
        if (points.isEmpty()) {
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("No data in selected range", width / 2f, height / 2f, textPaint)
            textPaint.textAlign = Paint.Align.LEFT
            return
        }

        val minV = points.minOf { it.second }
        val maxV = points.maxOf { it.second }
        val span = max(0.5, maxV - minV)

        // Gridlines + min/max labels
        canvas.drawLine(padL, padT, padL + w, padT, axisPaint)
        canvas.drawLine(padL, padT + h, padL + w, padT + h, axisPaint)
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("%.1f".format(maxV), padL - 10f, padT + 10f, textPaint)
        canvas.drawText("%.1f".format(minV), padL - 10f, padT + h, textPaint)
        textPaint.textAlign = Paint.Align.LEFT

        if (points.size == 1) {
            canvas.drawCircle(padL + w / 2f, padT + h / 2f, 8f, dotPaint)
            return
        }

        val step = w / (points.size - 1)
        for (i in 0 until points.size - 1) {
            val x1 = padL + i * step
            val x2 = padL + (i + 1) * step
            val y1 = padT + h - ((points[i].second - minV) / span).toFloat() * h
            val y2 = padT + h - ((points[i + 1].second - minV) / span).toFloat() * h
            canvas.drawLine(x1, y1, x2, y2, linePaint)
            canvas.drawCircle(x1, y1, 6f, dotPaint)
        }
        val lastX = padL + (points.size - 1) * step
        val lastY = padT + h - ((points.last().second - minV) / span).toFloat() * h
        canvas.drawCircle(lastX, lastY, 6f, dotPaint)

        textPaint.textSize = 24f
        canvas.drawText(points.first().first, padL, height - 10f, textPaint)
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(points.last().first, padL + w, height - 10f, textPaint)
        textPaint.textAlign = Paint.Align.LEFT
    }
}
