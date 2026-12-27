// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.report

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import org.openbodyscan.core.analytics.BodyCompositionReport
import org.openbodyscan.core.analytics.BodyType
import org.openbodyscan.core.analytics.MetricStatus
import org.openbodyscan.core.analytics.MetricValue
import org.openbodyscan.core.analytics.Provenance
import org.openbodyscan.core.analytics.SegmentEvaluation
import org.openbodyscan.core.analytics.UnitConversions
import org.openbodyscan.core.protocol.ScaleUnit
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.max
import kotlin.math.min

/**
 * Renders a complete, high-DPI full-page Body Composition Report (PNG Bitmap or PDF)
 * covering all 9 sections in SPEC.md §7.5 with explicit provenance legend.
 */
object ReportCanvasRenderer {
    private const val PAGE_W = 1080
    private const val PAGE_H = 2340
    private const val MARGIN = 44f
    private const val CONTENT_W = PAGE_W - MARGIN * 2f

    private val TEAL = Color.parseColor("#0F766E")
    private val TEAL_LIGHT = Color.parseColor("#CCFBF1")
    private val BG = Color.parseColor("#FFFFFF")
    private val CARD_BG = Color.parseColor("#F8FAFC")
    private val BORDER = Color.parseColor("#CBD5E1")
    private val INK = Color.parseColor("#0F172A")
    private val MUTED = Color.parseColor("#475569")
    private val LOW_COLOR = Color.parseColor("#D97706")
    private val NORMAL_COLOR = Color.parseColor("#059669")
    private val HIGH_COLOR = Color.parseColor("#DC2626")

    fun renderBitmap(report: BodyCompositionReport): Bitmap {
        val bitmap = Bitmap.createBitmap(PAGE_W, PAGE_H, Bitmap.Config.ARGB_8888)
        drawReport(Canvas(bitmap), report)
        return bitmap
    }

    fun writePdf(report: BodyCompositionReport, out: OutputStream) {
        val doc = PdfDocument()
        val pageInfo = PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, 1).create()
        val page = doc.startPage(pageInfo)
        drawReport(page.canvas, report)
        doc.finishPage(page)
        doc.writeTo(out)
        doc.close()
    }

    private fun statusColor(status: MetricStatus): Int = when (status) {
        MetricStatus.LOW -> LOW_COLOR
        MetricStatus.NORMAL -> NORMAL_COLOR
        MetricStatus.HIGH, MetricStatus.VERY_HIGH -> HIGH_COLOR
        MetricStatus.UNAVAILABLE -> MUTED
    }

    private fun provTag(p: Provenance): String = when (p) {
        Provenance.SCALE -> "[S]"
        Provenance.DERIVED_EXACT -> "[D]"
        Provenance.ESTIMATED_OPEN -> "[O]"
    }

    private fun drawReport(canvas: Canvas, r: BodyCompositionReport) {
        canvas.drawColor(BG)
        val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK }
        val pMuted = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MUTED }
        val pFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val pStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = BORDER
        }

        var y: Float

        // 1. Header Banner
        pFill.color = TEAL
        canvas.drawRect(0f, 0f, PAGE_W.toFloat(), 176f, pFill)
        pText.color = Color.WHITE
        pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        pText.textSize = 40f
        canvas.drawText("Body Composition Report", MARGIN, 62f, pText)

        pText.typeface = Typeface.DEFAULT
        pText.textSize = 24f
        val dateStr = Instant.ofEpochSecond(r.measuredAtUnix)
            .atOffset(ZoneOffset.ofTotalSeconds(r.timezoneOffsetSec))
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        canvas.drawText(
            "${r.userName}  •  ${r.sex.code.replaceFirstChar { it.uppercase() }}  •  ${r.age} yrs  •  " +
                "${UnitConversions.formatHeight(r.heightCm, r.units.heightUnit)}",
            MARGIN,
            106f,
            pText
        )
        pText.textSize = 20f
        pText.color = TEAL_LIGHT
        canvas.drawText("Measured: $dateStr  •  OpenBodyScan (${r.engineVersion})", MARGIN, 142f, pText)

        // Score badge
        val badgeRect = RectF(PAGE_W - MARGIN - 180f, 34f, PAGE_W - MARGIN, 144f)
        pFill.color = Color.WHITE
        canvas.drawRoundRect(badgeRect, 18f, 18f, pFill)
        pMuted.textSize = 18f
        pMuted.textAlign = Paint.Align.CENTER
        canvas.drawText("BODY SCORE", badgeRect.centerX(), badgeRect.top + 32f, pMuted)
        pText.color = TEAL
        pText.textAlign = Paint.Align.CENTER
        pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        pText.textSize = 48f
        val scoreStr = r.bodyScore.value?.toInt()?.toString() ?: "—"
        canvas.drawText(scoreStr, badgeRect.centerX(), badgeRect.top + 88f, pText)
        pText.textAlign = Paint.Align.LEFT
        pMuted.textAlign = Paint.Align.LEFT

        y = 206f

        if (!r.hasBiaData) {
            val banner = RectF(MARGIN, 192f, PAGE_W - MARGIN, 268f)
            pFill.color = Color.parseColor("#FEF3C7")
            canvas.drawRoundRect(banner, 12f, 12f, pFill)
            val warnStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = LOW_COLOR
            }
            canvas.drawRoundRect(banner, 12f, 12f, warnStroke)
            pText.color = Color.parseColor("#92400E")
            pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            pText.textSize = 20f
            canvas.drawText(
                "Weight-Only Measurement — No bioimpedance (BIA) data returned by the scale.",
                MARGIN + 20f,
                224f,
                pText
            )
            pText.typeface = Typeface.DEFAULT
            pText.textSize = 17f
            canvas.drawText(
                "Stand barefoot and hold the handle steadily for full body composition.",
                MARGIN + 20f,
                252f,
                pText
            )
            y = 290f
        }

        // 2. Body Composition Analysis
        y = drawSectionTitle(canvas, "1. Body Composition Analysis", y, pText, pFill)
        val compRows = listOf(
            "Weight" to r.weightKg,
            "Fat Mass" to r.fatMassKg,
            "Muscle Mass" to r.muscleMassKg,
            "Skeletal Muscle" to r.skeletalMuscleKg,
            "Body Water Mass" to r.waterMassKg,
            "Protein Mass" to r.proteinMassKg,
            "Bone Mass" to r.boneMassKg
        )
        for ((label, mv) in compRows) {
            y = drawMetricRow(canvas, label, mv, r, y, pText, pMuted, pFill)
        }

        // 3. Weight Control Targets
        y += 16f
        y = drawSectionTitle(canvas, "2. Weight, Fat & Muscle Control", y, pText, pFill)
        val ctrlRect = RectF(MARGIN, y, PAGE_W - MARGIN, y + 98f)
        pFill.color = CARD_BG
        canvas.drawRoundRect(ctrlRect, 12f, 12f, pFill)
        canvas.drawRoundRect(ctrlRect, 12f, 12f, pStroke)
        val ctrlItems = listOf(
            "Target Weight" to formatMetric(r.targetWeightKg, r, signed = false),
            "Weight Control" to formatMetric(r.weightControlKg, r, signed = true),
            "Fat Control" to formatMetric(r.fatMassControlKg, r, signed = true),
            "Muscle Control" to formatMetric(r.muscleMassControlKg, r, signed = true)
        )
        val colW = CONTENT_W / 4f
        ctrlItems.forEachIndexed { idx, (lbl, valStr) ->
            val cx = MARGIN + colW * idx + colW / 2f
            pMuted.textAlign = Paint.Align.CENTER
            pMuted.textSize = 18f
            canvas.drawText(lbl, cx, y + 36f, pMuted)
            pText.color = INK
            pText.textAlign = Paint.Align.CENTER
            pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            pText.textSize = 24f
            canvas.drawText(valStr, cx, y + 72f, pText)
        }
        pMuted.textAlign = Paint.Align.LEFT
        pText.textAlign = Paint.Align.LEFT
        y += 120f

        // 4. Obesity & Metabolic Evaluation + Body Type 3x3
        y = drawSectionTitle(canvas, "3. Obesity, Metabolic & Body Type", y, pText, pFill)
        val gridItems = listOf(
            "BMI" to r.bmi,
            "Body Fat %" to r.bodyFatPct,
            "Obesity Deg." to r.obesityDegreePct,
            "Visceral Fat" to r.visceralFatLevel,
            "BMR" to r.bmrKcal,
            "LBM (FFM)" to r.leanBodyMassKg,
            "Subcut. Fat %" to r.subcutaneousFatPct,
            "SMI" to r.smi,
            "Body Age" to r.bodyAge,
            "Body Water %" to r.waterPct
        )
        val leftW = CONTENT_W * 0.60f
        var gy = y
        for (i in gridItems.indices step 2) {
            val pair = gridItems[i]
            drawMiniCell(canvas, MARGIN, gy, leftW / 2f - 6f, pair.first, pair.second, r, pText, pMuted, pFill, pStroke)
            if (i + 1 < gridItems.size) {
                val pair2 = gridItems[i + 1]
                drawMiniCell(canvas, MARGIN + leftW / 2f + 6f, gy, leftW / 2f - 6f, pair2.first, pair2.second, r, pText, pMuted, pFill, pStroke)
            }
            gy += 74f
        }
        // Body Type 3x3 grid on right
        drawBodyTypeGrid(canvas, MARGIN + leftW + 24f, y, CONTENT_W - leftW - 24f, 362f, r.bodyType, pText, pMuted, pFill, pStroke)
        y = gy + 16f

        // 5. Segmental Fat & Muscle Maps
        y = drawSectionTitle(canvas, "4. Segmental Fat & Muscle Analysis", y, pText, pFill)
        val halfW = (CONTENT_W - 20f) / 2f
        drawSegmentCard(canvas, MARGIN, y, halfW, "Segmental Fat", r.segmentalFat, r, pText, pMuted, pFill, pStroke)
        drawSegmentCard(canvas, MARGIN + halfW + 20f, y, halfW, "Segmental Muscle", r.segmentalMuscle, r, pText, pMuted, pFill, pStroke)
        y += 280f
        pMuted.textSize = 20f
        canvas.drawText(
            "Symmetry  •  Arms: ${r.armSymmetry.status.label}" +
                (r.armSymmetry.imbalancePct?.let { " (%.1f%%)".format(it) } ?: "") +
                "   |   Legs: ${r.legSymmetry.status.label}" +
                (r.legSymmetry.imbalancePct?.let { " (%.1f%%)".format(it) } ?: ""),
            MARGIN,
            y + 22f,
            pMuted
        )
        y += 46f

        // 6. 10-Channel Bioimpedance
        y = drawSectionTitle(canvas, "5. 10-Channel Bioimpedance (Ω)", y, pText, pFill)
        if (r.impedanceChannels.size == 10) {
            val cellW = CONTENT_W / 5f
            for (idx in 0 until 10) {
                val col = idx % 5
                val row = idx / 5
                val cx = MARGIN + col * cellW
                val cy = y + row * 68f
                val ch = r.impedanceChannels[idx]
                pFill.color = CARD_BG
                val box = RectF(cx + 3f, cy, cx + cellW - 3f, cy + 58f)
                canvas.drawRoundRect(box, 8f, 8f, pFill)
                canvas.drawRoundRect(box, 8f, 8f, pStroke)
                pMuted.textSize = 14f
                pMuted.textAlign = Paint.Align.CENTER
                canvas.drawText(ch.label.replace(" kHz ", "k "), box.centerX(), cy + 20f, pMuted)
                pText.color = INK
                pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                pText.textSize = 20f
                canvas.drawText("%.1f Ω".format(ch.ohms), box.centerX(), cy + 46f, pText)
            }
            pMuted.textAlign = Paint.Align.LEFT
            pText.textAlign = Paint.Align.LEFT
        } else {
            pMuted.textSize = 20f
            canvas.drawText("No bioimpedance readings available.", MARGIN, y + 32f, pMuted)
        }
        y += 156f

        // 7. 30-Minute Exercise Burn
        y = drawSectionTitle(canvas, "6. 30-Minute Exercise Calorie Estimates (ACSM) [O]", y, pText, pFill)
        val exW = CONTENT_W / 3f
        r.exerciseEstimates.forEachIndexed { idx, ex ->
            val col = idx % 3
            val row = idx / 3
            val bx = MARGIN + col * exW
            val by = y + row * 62f
            val box = RectF(bx + 4f, by, bx + exW - 4f, by + 52f)
            pFill.color = CARD_BG
            canvas.drawRoundRect(box, 8f, 8f, pFill)
            pText.typeface = Typeface.DEFAULT
            pText.color = INK
            pText.textSize = 19f
            canvas.drawText(ex.name, box.left + 12f, by + 33f, pText)
            pText.color = TEAL
            pText.textAlign = Paint.Align.RIGHT
            pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            canvas.drawText("${ex.kcal30Min.toInt()} kcal", box.right - 12f, by + 33f, pText)
            pText.textAlign = Paint.Align.LEFT
        }
        y += 206f

        // 8. 7-Day Trend Mini-Charts
        y = drawSectionTitle(canvas, "7. 7-Day Trends", y, pText, pFill)
        val tw = (CONTENT_W - 24f) / 3f
        val useLb = r.units.weightUnit != ScaleUnit.KG
        val wUnit = if (useLb) "lb" else "kg"
        val wSeries = r.trends.weightKg.map { if (useLb) UnitConversions.kgToLb(it.value) else it.value }
        val mSeries = r.trends.muscleMassKg.map { if (useLb) UnitConversions.kgToLb(it.value) else it.value }
        drawMiniTrend(canvas, MARGIN, y, tw, 128f, "Weight ($wUnit)", wSeries, TEAL, pText, pMuted, pFill, pStroke)
        drawMiniTrend(canvas, MARGIN + tw + 12f, y, tw, 128f, "Body Fat %", r.trends.bodyFatPct.map { it.value }, LOW_COLOR, pText, pMuted, pFill, pStroke)
        drawMiniTrend(canvas, MARGIN + (tw + 12f) * 2f, y, tw, 128f, "Muscle ($wUnit)", mSeries, NORMAL_COLOR, pText, pMuted, pFill, pStroke)
        y += 156f

        // 9. Provenance Legend Footer
        pStroke.color = BORDER
        canvas.drawLine(MARGIN, y, PAGE_W - MARGIN, y, pStroke)
        pMuted.textSize = 18f
        canvas.drawText(
            "Provenance:  [S] Scale-measured   •   [D] Exact derived   •   [O] Open clean-room estimate (${r.engineVersion})",
            MARGIN,
            y + 34f,
            pMuted
        )
        canvas.drawText(
            "Generated offline by OpenBodyScan (AGPL-3.0-or-later). Not medical advice. No cloud sync or vendor affiliation.",
            MARGIN,
            y + 62f,
            pMuted
        )
    }

    private fun drawSectionTitle(canvas: Canvas, title: String, y: Float, pText: Paint, pFill: Paint): Float {
        pFill.color = TEAL
        canvas.drawRect(MARGIN, y + 6f, MARGIN + 8f, y + 32f, pFill)
        pText.color = INK
        pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        pText.textSize = 26f
        canvas.drawText(title, MARGIN + 20f, y + 29f, pText)
        return y + 48f
    }

    private fun drawMetricRow(
        canvas: Canvas,
        label: String,
        mv: MetricValue,
        r: BodyCompositionReport,
        y: Float,
        pText: Paint,
        pMuted: Paint,
        pFill: Paint
    ): Float {
        pText.color = INK
        pText.typeface = Typeface.DEFAULT
        pText.textSize = 22f
        canvas.drawText("$label ${provTag(mv.provenance)}", MARGIN, y + 28f, pText)

        pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        pText.textAlign = Paint.Align.RIGHT
        pText.color = if (mv.value == null) MUTED else INK
        canvas.drawText(formatMetric(mv, r, signed = false), MARGIN + 390f, y + 28f, pText)
        pText.textAlign = Paint.Align.LEFT

        // Range bar
        val barLeft = MARGIN + 414f
        val barRight = PAGE_W - MARGIN - 130f
        val barW = barRight - barLeft
        val barY = y + 14f
        val barH = 14f

        pFill.color = LOW_COLOR
        canvas.drawRect(barLeft, barY, barLeft + barW * 0.30f, barY + barH, pFill)
        pFill.color = NORMAL_COLOR
        canvas.drawRect(barLeft + barW * 0.30f, barY, barLeft + barW * 0.70f, barY + barH, pFill)
        pFill.color = HIGH_COLOR
        canvas.drawRect(barLeft + barW * 0.70f, barY, barRight, barY + barH, pFill)

        val range = mv.range
        if (mv.value != null && range != null && range.max > range.min) {
            val span = range.max - range.min
            val frac = ((mv.value!! - (range.min - span * 0.75)) / (span * 2.5)).toFloat().coerceIn(0.02f, 0.98f)
            val mx = barLeft + frac * barW
            pFill.color = INK
            canvas.drawCircle(mx, barY + barH / 2f, 9f, pFill)
        }

        pMuted.color = statusColor(mv.status)
        pMuted.textSize = 18f
        pMuted.textAlign = Paint.Align.RIGHT
        canvas.drawText(mv.status.label, PAGE_W - MARGIN, y + 27f, pMuted)
        pMuted.color = MUTED
        pMuted.textAlign = Paint.Align.LEFT

        return y + 48f
    }

    private fun drawMiniCell(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        label: String,
        mv: MetricValue,
        r: BodyCompositionReport,
        pText: Paint,
        pMuted: Paint,
        pFill: Paint,
        pStroke: Paint
    ) {
        val box = RectF(x, y, x + w, y + 64f)
        pFill.color = CARD_BG
        canvas.drawRoundRect(box, 10f, 10f, pFill)
        canvas.drawRoundRect(box, 10f, 10f, pStroke)
        pMuted.textSize = 16f
        canvas.drawText("$label ${provTag(mv.provenance)}", x + 12f, y + 24f, pMuted)
        pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        pText.textSize = 22f
        pText.color = INK
        canvas.drawText(formatMetric(mv, r, signed = false), x + 12f, y + 52f, pText)
        pMuted.textSize = 15f
        pMuted.color = statusColor(mv.status)
        pMuted.textAlign = Paint.Align.RIGHT
        canvas.drawText(mv.status.label, box.right - 12f, y + 52f, pMuted)
        pMuted.color = MUTED
        pMuted.textAlign = Paint.Align.LEFT
    }

    private fun drawBodyTypeGrid(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        active: BodyType?,
        pText: Paint,
        pMuted: Paint,
        pFill: Paint,
        pStroke: Paint
    ) {
        val box = RectF(x, y, x + w, y + h)
        pFill.color = CARD_BG
        canvas.drawRoundRect(box, 12f, 12f, pFill)
        canvas.drawRoundRect(box, 12f, 12f, pStroke)
        pText.color = INK
        pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        pText.textSize = 20f
        pText.textAlign = Paint.Align.CENTER
        canvas.drawText("Body Type (3×3) [O]", box.centerX(), y + 32f, pText)

        val gridLabels = arrayOf(
            BodyType.MUSCULAR, BodyType.HIGH_MUSCLE, BodyType.OBESE,
            BodyType.THIN_MUSCULAR, BodyType.STANDARD, BodyType.OVERWEIGHT,
            BodyType.THIN, BodyType.LEAN, BodyType.HIDDEN_OBESITY
        )
        val pad = 16f
        val top = y + 48f
        val cw = (w - pad * 2) / 3f
        val ch = (h - 68f) / 3f
        gridLabels.forEachIndexed { idx, bt ->
            val col = idx % 3
            val row = idx / 3
            val cell = RectF(x + pad + col * cw + 3f, top + row * ch + 3f, x + pad + (col + 1) * cw - 3f, top + (row + 1) * ch - 3f)
            val isSel = bt == active
            pFill.color = if (isSel) TEAL else Color.WHITE
            canvas.drawRoundRect(cell, 8f, 8f, pFill)
            canvas.drawRoundRect(cell, 8f, 8f, pStroke)
            pMuted.textSize = 14f
            pMuted.color = if (isSel) Color.WHITE else MUTED
            pMuted.textAlign = Paint.Align.CENTER
            val parts = bt.label.split(" ", "-")
            if (parts.size == 1) {
                canvas.drawText(parts[0], cell.centerX(), cell.centerY() + 5f, pMuted)
            } else {
                canvas.drawText(parts[0], cell.centerX(), cell.centerY() - 4f, pMuted)
                canvas.drawText(parts.drop(1).joinToString(" "), cell.centerX(), cell.centerY() + 14f, pMuted)
            }
        }
        pMuted.color = MUTED
        pMuted.textAlign = Paint.Align.LEFT
        pText.textAlign = Paint.Align.LEFT
    }

    private fun drawSegmentCard(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        title: String,
        segments: List<SegmentEvaluation>,
        r: BodyCompositionReport,
        pText: Paint,
        pMuted: Paint,
        pFill: Paint,
        pStroke: Paint
    ) {
        val box = RectF(x, y, x + w, y + 266f)
        pFill.color = CARD_BG
        canvas.drawRoundRect(box, 12f, 12f, pFill)
        canvas.drawRoundRect(box, 12f, 12f, pStroke)
        pText.color = INK
        pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        pText.textSize = 20f
        canvas.drawText("$title [O]", x + 16f, y + 32f, pText)
        if (segments.isEmpty()) {
            pMuted.textSize = 18f
            canvas.drawText("No segmental data", x + 16f, y + 72f, pMuted)
            return
        }
        var sy = y + 66f
        for (seg in segments) {
            pText.typeface = Typeface.DEFAULT
            pText.textSize = 19f
            pText.color = INK
            canvas.drawText(seg.label, x + 16f, sy, pText)
            pText.textAlign = Paint.Align.RIGHT
            canvas.drawText(
                "${UnitConversions.formatWeight(seg.massKg, r.units.weightUnit)}  (${seg.pctOfStandard.toInt()}%)",
                box.right - 108f,
                sy,
                pText
            )
            pMuted.textSize = 16f
            pMuted.color = statusColor(seg.status)
            pMuted.textAlign = Paint.Align.RIGHT
            canvas.drawText(seg.status.label, box.right - 14f, sy, pMuted)
            pMuted.color = MUTED
            pMuted.textAlign = Paint.Align.LEFT
            pText.textAlign = Paint.Align.LEFT
            sy += 40f
        }
    }

    private fun drawMiniTrend(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        title: String,
        values: List<Double>,
        lineColor: Int,
        pText: Paint,
        pMuted: Paint,
        pFill: Paint,
        pStroke: Paint
    ) {
        val box = RectF(x, y, x + w, y + h)
        pFill.color = CARD_BG
        canvas.drawRoundRect(box, 10f, 10f, pFill)
        canvas.drawRoundRect(box, 10f, 10f, pStroke)
        pText.color = INK
        pText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        pText.textSize = 18f
        canvas.drawText(title, x + 12f, y + 26f, pText)
        if (values.size < 2) {
            pMuted.textSize = 16f
            canvas.drawText(if (values.size == 1) "%.1f".format(values[0]) else "—", x + 12f, y + 72f, pMuted)
            return
        }
        val lo = values.minOrNull() ?: 0.0
        val hi = values.maxOrNull() ?: 1.0
        val span = max(0.5, hi - lo)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = lineColor
            strokeWidth = 4f
            style = Paint.Style.STROKE
        }
        val pl = x + 16f
        val pr = x + w - 16f
        val pt = y + 46f
        val pb = y + h - 22f
        val step = (pr - pl) / (values.size - 1)
        for (i in 0 until values.size - 1) {
            val x1 = pl + i * step
            val x2 = pl + (i + 1) * step
            val y1 = pb - ((values[i] - lo) / span).toFloat() * (pb - pt)
            val y2 = pb - ((values[i + 1] - lo) / span).toFloat() * (pb - pt)
            canvas.drawLine(x1, y1, x2, y2, linePaint)
        }
    }

    private fun formatMetric(mv: MetricValue, r: BodyCompositionReport, signed: Boolean): String {
        val v = mv.value ?: return "—"
        return when (mv.unit) {
            "kg" -> UnitConversions.formatWeight(v, r.units.weightUnit, signed)
            "%" -> "%.1f%%".format(v)
            "kcal" -> "${v.toInt()} kcal"
            "level", "pts", "yrs" -> v.toInt().toString()
            "ratio", "kg/m²" -> "%.2f".format(v)
            else -> "%.1f".format(v)
        }
    }
}
