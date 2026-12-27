// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openbodyscan.app.R
import org.openbodyscan.app.ble.BleDiagnosticLog
import org.openbodyscan.app.health.HealthConnectExporter
import org.openbodyscan.app.ui.views.BodySegmentMiniView
import org.openbodyscan.app.ui.views.RangeBarView
import org.openbodyscan.core.analytics.MetricValue
import org.openbodyscan.core.analytics.UnitConversions
import org.openbodyscan.core.analytics.UnitPreferences
import org.openbodyscan.core.protocol.ScaleUnit
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class HomeFragment : Fragment(), RefreshableScreen {
    private var uiScope: CoroutineScope? = null
    private var latestMeasurementId: String? = null

    private lateinit var cardUnassigned: View
    private lateinit var tvUnassigned: TextView
    private lateinit var tvLatestDate: TextView
    private lateinit var tvHeroWeight: TextView
    private lateinit var tvHeroScore: TextView
    private lateinit var tvHeroSub: TextView
    private lateinit var metricsContainer: LinearLayout
    private lateinit var segMiniView: BodySegmentMiniView
    private lateinit var tvSegmentSummary: TextView

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_home, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        cardUnassigned = view.findViewById(R.id.cardUnassigned)
        tvUnassigned = view.findViewById(R.id.tvUnassigned)
        tvLatestDate = view.findViewById(R.id.tvLatestDate)
        tvHeroWeight = view.findViewById(R.id.tvHeroWeight)
        tvHeroScore = view.findViewById(R.id.tvHeroScore)
        tvHeroSub = view.findViewById(R.id.tvHeroSub)
        metricsContainer = view.findViewById(R.id.metricsContainer)
        segMiniView = view.findViewById(R.id.segMiniView)
        tvSegmentSummary = view.findViewById(R.id.tvSegmentSummary)

        view.findViewById<Button>(R.id.btnFullReport).setOnClickListener { openFullReport() }
        view.findViewById<Button>(R.id.btnSyncHistory).setOnClickListener { syncHistoryFromScale() }
        view.findViewById<Button>(R.id.btnClaimUnassigned).setOnClickListener { showUnassignedDialog() }
        refreshUi()
    }

    override fun refreshUi() {
        val act = activity as? MainActivity ?: return
        if (view == null) return
        val repo = act.repository
        val user = repo.getActiveUser()

        val unassigned = repo.getUnassignedMeasurements()
        if (unassigned.isNotEmpty()) {
            cardUnassigned.visibility = View.VISIBLE
            tvUnassigned.text = "${unassigned.size} unassigned measurement(s) waiting"
        } else {
            cardUnassigned.visibility = View.GONE
        }

        metricsContainer.removeAllViews()
        if (user == null) {
            latestMeasurementId = null
            tvLatestDate.text = "No profile yet — open Settings to add or import users"
            tvHeroWeight.text = "—"
            tvHeroScore.text = "—"
            tvHeroSub.text = "BMI —  •  Body Fat —  •  Body Type —"
            return
        }

        val list = repo.getMeasurementsForUser(user.id)
        val latest = list.firstOrNull()
        if (latest == null) {
            latestMeasurementId = null
            tvLatestDate.text = "No measurements recorded for ${user.nickname}"
            tvHeroWeight.text = "—"
            tvHeroScore.text = "—"
            tvHeroSub.text = "Step on the scale or tap Sync History"
            return
        }

        latestMeasurementId = latest.id
        val report = act.engine.buildReport(
            latest,
            user.toAnalyticsProfile(),
            list,
            UnitPreferences(user.weightUnit, user.heightUnit)
        )
        val dt = Instant.ofEpochSecond(report.measuredAtUnix)
            .atOffset(ZoneOffset.ofTotalSeconds(report.timezoneOffsetSec))
            .format(DateTimeFormatter.ofPattern("MMM dd, yyyy  HH:mm"))
        tvLatestDate.text = dt
        tvHeroWeight.text = UnitConversions.formatWeight(latest.weightKg, user.weightUnit)
        tvHeroScore.text = report.bodyScore.value?.toInt()?.toString() ?: "—"
        tvHeroSub.text = "BMI ${report.bmi.value?.let { "%.1f".format(it) } ?: "—"}  •  " +
            "BF ${report.bodyFatPct.value?.let { "%.1f%%".format(it) } ?: "—"}  •  " +
            (report.bodyType?.label ?: "Weight only")

        addMetricTile("BMI", report.bmi, user.weightUnit)
        addMetricTile("Body Fat %", report.bodyFatPct, user.weightUnit)
        addMetricTile("Muscle Mass", report.muscleMassKg, user.weightUnit)
        addMetricTile("Skeletal Muscle", report.skeletalMuscleKg, user.weightUnit)
        addMetricTile("Body Water %", report.waterPct, user.weightUnit)
        addMetricTile("Visceral Fat", report.visceralFatLevel, user.weightUnit)
        addMetricTile("Subcutaneous Fat %", report.subcutaneousFatPct, user.weightUnit)
        addMetricTile("BMR", report.bmrKcal, user.weightUnit)

        segMiniView.setSegments(report.segmentalMuscle)
        tvSegmentSummary.text = if (report.hasBiaData) {
            "Arms: ${report.armSymmetry.status.label}\nLegs: ${report.legSymmetry.status.label}\n" +
                "SMI: ${report.smi.value?.let { "%.2f kg/m²".format(it) } ?: "—"}"
        } else {
            "Weight-only measurement (no bioimpedance data)."
        }
    }

    private fun addMetricTile(label: String, mv: MetricValue, weightUnit: ScaleUnit) {
        val ctx = requireContext()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 12)
        }
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val tvLabel = TextView(ctx).apply {
            text = "$label (${mv.provenance.label})"
            setTextColor(ctx.getColor(R.color.obs_text_secondary))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valText = when {
            mv.value == null -> "—"
            mv.unit == "kg" -> UnitConversions.formatWeight(mv.value!!, weightUnit)
            mv.unit == "%" -> "%.1f%%".format(mv.value)
            mv.unit == "kcal" -> "${mv.value!!.toInt()} kcal"
            else -> "%.1f".format(mv.value)
        }
        val tvVal = TextView(ctx).apply {
            text = "$valText  •  ${mv.status.label}"
            setTextColor(ctx.getColor(R.color.obs_text_primary))
            textSize = 14f
        }
        top.addView(tvLabel)
        top.addView(tvVal)
        val bar = RangeBarView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 24)
            setMarker(mv.value, mv.range?.min, mv.range?.max)
        }
        row.addView(top)
        row.addView(bar)
        metricsContainer.addView(row)
    }

    private fun openFullReport() {
        val act = activity as? MainActivity ?: return
        val mid = latestMeasurementId
        val uid = act.repository.getActiveUser()?.id
        if (mid == null || uid == null) {
            Toast.makeText(requireContext(), "No measurement to display yet.", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(
            Intent(requireContext(), ReportActivity::class.java)
                .putExtra(ReportActivity.EXTRA_MEASUREMENT_ID, mid)
                .putExtra(ReportActivity.EXTRA_USER_ID, uid)
        )
    }

    private fun syncHistoryFromScale() {
        val act = activity as? MainActivity ?: return
        act.ensureBluetoothReady {
            val device = act.repository.getPrimaryDevice()
            val user = act.repository.getActiveUser()
            if (device == null || user == null) {
                Toast.makeText(requireContext(), "Pair a scale and create a user in Settings first.", Toast.LENGTH_SHORT).show()
                return@ensureBluetoothReady
            }
            act.setBleStatus(getString(R.string.ble_syncing))
            uiScope?.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        var added = 0
                        act.runner.withConnectedScale(device) { client, updatedDevice ->
                            val count = client.syncHistory(
                                user = user.toScaleUserProfile(),
                                nonDestructive = updatedDevice.nonDestructiveHistory,
                                onCommitBatch = { batch ->
                                    added += act.repository.commitHistoryBatch(updatedDevice.id, batch)
                                }
                            )
                            Pair(count, added)
                        }
                    }
                }
                act.setBleStatus(getString(if (act.runner.isConnected) R.string.ble_connected else R.string.ble_disconnected))
                if (!isAdded) return@launch
                result.onSuccess { (total, added) ->
                    if (HealthConnectExporter.isSupported && act.repository.isHealthConnectEnabled()) {
                        val appCtx = requireContext().applicationContext
                        val recent = act.repository.getMeasurementsForUser(user.id).take(100)
                        val model = device.model
                        uiScope?.launch(Dispatchers.IO) {
                            HealthConnectExporter.exportMeasurements(appCtx, recent, model)
                                .onSuccess { n -> BleDiagnosticLog.log("Health Connect exported $n history record(s)") }
                                .onFailure { err -> BleDiagnosticLog.log("Health Connect history export failed: ${err.message}") }
                        }
                    }
                    val msg = if (device.nonDestructiveHistory) {
                        "Synced $total record(s) ($added new).\n\nNon-destructive mode is ON, so records stay on the scale and only the newest queued record is returned. To pull all remaining queued records (saved to SQLite before ACKing), use Settings → Drain & Clear Scale History…."
                    } else {
                        "Synced $total record(s) ($added new)."
                    }
                    AlertDialog.Builder(requireContext())
                        .setTitle("History Sync Complete")
                        .setMessage(msg)
                        .setPositiveButton("OK", null)
                        .show()
                    refreshUi()
                }.onFailure { err ->
                    BleDiagnosticLog.log("History sync error: ${err.message}")
                    AlertDialog.Builder(requireContext())
                        .setTitle("History Sync Failed")
                        .setMessage(err.message ?: "Unknown BLE error")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun showUnassignedDialog() {
        val act = activity as? MainActivity ?: return
        val unassigned = act.repository.getUnassignedMeasurements()
        val users = act.repository.getUsers()
        if (unassigned.isEmpty() || users.isEmpty()) return
        val target = unassigned.first()
        val names = users.map { "Claim for ${it.nickname}" }.toTypedArray()
        val activeUnit = act.repository.getActiveUser()?.weightUnit ?: act.repository.getPreferredWeightUnit()
        AlertDialog.Builder(requireContext())
            .setTitle("Unassigned: ${UnitConversions.formatWeight(target.weightKg, activeUnit)}")
            .setItems(names) { _, which ->
                val picked = users[which]
                runCatching {
                    act.repository.claimMeasurement(target.id, picked, act.engine)
                }.onSuccess { newlyClaimed ->
                    val msg = if (newlyClaimed) {
                        "Claimed for ${picked.nickname}"
                    } else {
                        "Already recorded for ${picked.nickname} (duplicate removed)"
                    }
                    Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    BleDiagnosticLog.log("Claim error: ${err.message}")
                    Toast.makeText(requireContext(), "Could not claim: ${err.message}", Toast.LENGTH_LONG).show()
                }
                refreshUi()
            }
            .setNeutralButton("Discard") { _, _ ->
                act.repository.deleteMeasurement(target.id)
                refreshUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroyView() {
        uiScope?.cancel()
        uiScope = null
        super.onDestroyView()
    }
}
