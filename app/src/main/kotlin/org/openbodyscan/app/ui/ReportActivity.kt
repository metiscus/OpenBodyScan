// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui

import android.os.Bundle
import android.widget.Button
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.openbodyscan.app.R
import org.openbodyscan.app.data.ScaleRepository
import org.openbodyscan.app.report.ReportCanvasRenderer
import org.openbodyscan.app.report.ReportShareHelper
import org.openbodyscan.app.ui.views.ZoomableImageView
import org.openbodyscan.core.analytics.BodyCompositionReport
import org.openbodyscan.core.analytics.OpenCleanRoomEngine
import org.openbodyscan.core.analytics.UnitPreferences
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class ReportActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_MEASUREMENT_ID = "measurement_id"
        const val EXTRA_USER_ID = "user_id"
        const val EXTRA_IS_GUEST = "is_guest"
    }

    private lateinit var ivReport: ZoomableImageView
    private lateinit var repository: ScaleRepository
    private val engine = OpenCleanRoomEngine()
    private var currentReport: BodyCompositionReport? = null
    private var measurementId: String? = null
    private var userId: String? = null
    private var isGuest: Boolean = false

    private val savePdfLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        val report = currentReport ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        runCatching {
            val out = contentResolver.openOutputStream(uri)
                ?: error("Could not open destination file")
            out.use { ReportCanvasRenderer.writePdf(report, it) }
        }.onSuccess {
            Toast.makeText(this, "PDF saved", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(this, "Failed to save PDF: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_report)

        ivReport = findViewById(R.id.ivReport)
        repository = ScaleRepository(this)
        measurementId = intent.getStringExtra(EXTRA_MEASUREMENT_ID)
        userId = intent.getStringExtra(EXTRA_USER_ID)
        isGuest = intent.getBooleanExtra(EXTRA_IS_GUEST, false)

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnSavePdf).setOnClickListener {
            val report = currentReport ?: return@setOnClickListener
            val dateStr = Instant.ofEpochSecond(report.measuredAtUnix)
                .atOffset(ZoneOffset.ofTotalSeconds(report.timezoneOffsetSec))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
            savePdfLauncher.launch("OpenBodyScan_$dateStr.pdf")
        }
        findViewById<Button>(R.id.btnSharePdf).setOnClickListener {
            currentReport?.let { ReportShareHelper.sharePdf(this, it) }
        }

        renderCurrentReport()
    }

    private fun renderCurrentReport() {
        val report = if (isGuest) {
            GuestReportHolder.pendingReport
        } else {
            val mid = measurementId ?: return
            val uid = userId ?: return
            val m = repository.getMeasurementById(mid) ?: return
            val u = repository.getUser(uid) ?: return
            val recent = repository.getMeasurementsForUser(uid)
            engine.buildReport(m, u.toAnalyticsProfile(), recent, UnitPreferences(u.weightUnit, u.heightUnit))
        } ?: run {
            Toast.makeText(this, "Report data unavailable", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        currentReport = report
        val bmp = ReportCanvasRenderer.renderBitmap(report)
        ivReport.setImageBitmap(bmp)
        ivReport.post { ivReport.fitWidth() }
    }
}
