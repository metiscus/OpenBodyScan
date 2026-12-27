// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import org.openbodyscan.core.analytics.MetricStatus
import org.openbodyscan.core.analytics.SegmentEvaluation

class BodySegmentMiniView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var segments: Map<String, MetricStatus> = emptyMap()

    fun setSegments(list: List<SegmentEvaluation>) {
        segments = list.associate { it.key to it.status }
        invalidate()
    }

    private fun colorFor(key: String): Int = when (segments[key]) {
        MetricStatus.NORMAL -> Color.parseColor("#059669")
        MetricStatus.LOW -> Color.parseColor("#D97706")
        MetricStatus.HIGH, MetricStatus.VERY_HIGH -> Color.parseColor("#DC2626")
        else -> Color.parseColor("#94A3B8")
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val h = height.toFloat()
        val headR = h * 0.08f
        paint.color = Color.parseColor("#64748B")
        canvas.drawCircle(cx, h * 0.13f, headR, paint)

        // Trunk
        paint.color = colorFor("trunk")
        canvas.drawRoundRect(RectF(cx - h * 0.12f, h * 0.24f, cx + h * 0.12f, h * 0.56f), 12f, 12f, paint)
        // Left arm (viewer's right)
        paint.color = colorFor("left_arm")
        canvas.drawRoundRect(RectF(cx + h * 0.14f, h * 0.26f, cx + h * 0.23f, h * 0.54f), 10f, 10f, paint)
        // Right arm (viewer's left)
        paint.color = colorFor("right_arm")
        canvas.drawRoundRect(RectF(cx - h * 0.23f, h * 0.26f, cx - h * 0.14f, h * 0.54f), 10f, 10f, paint)
        // Left leg (viewer's right)
        paint.color = colorFor("left_leg")
        canvas.drawRoundRect(RectF(cx + h * 0.02f, h * 0.58f, cx + h * 0.12f, h * 0.92f), 10f, 10f, paint)
        // Right leg (viewer's left)
        paint.color = colorFor("right_leg")
        canvas.drawRoundRect(RectF(cx - h * 0.12f, h * 0.58f, cx - h * 0.02f, h * 0.92f), 10f, 10f, paint)
    }
}
