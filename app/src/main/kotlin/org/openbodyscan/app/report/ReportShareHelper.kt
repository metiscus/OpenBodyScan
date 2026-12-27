// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.report

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import org.openbodyscan.core.analytics.BodyCompositionReport
import java.io.File
import java.io.FileOutputStream

object ReportShareHelper {
    private const val AUTHORITY = "org.openbodyscan.app.fileprovider"

    private fun exportDir(context: Context): File =
        File(context.cacheDir, "exports").apply { mkdirs() }

    fun sharePng(context: Context, report: BodyCompositionReport) {
        val file = File(exportDir(context), "openbodyscan_report_${report.measuredAtUnix}.png")
        val bmp = ReportCanvasRenderer.renderBitmap(report)
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
        shareFile(context, file, "image/png", "Share Body Composition Report (PNG)")
    }

    fun sharePdf(context: Context, report: BodyCompositionReport) {
        val file = File(exportDir(context), "openbodyscan_report_${report.measuredAtUnix}.pdf")
        FileOutputStream(file).use { out ->
            ReportCanvasRenderer.writePdf(report, out)
        }
        shareFile(context, file, "application/pdf", "Share Body Composition Report (PDF)")
    }

    fun shareTextFile(context: Context, fileName: String, content: String, mimeType: String, title: String) {
        val file = File(exportDir(context), fileName)
        file.writeText(content, Charsets.UTF_8)
        shareFile(context, file, mimeType, title)
    }

    private fun shareFile(context: Context, file: File, mimeType: String, title: String) {
        val uri = FileProvider.getUriForFile(context, AUTHORITY, file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, title))
    }
}
