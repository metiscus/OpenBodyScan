// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import org.openbodyscan.app.R
import org.openbodyscan.app.report.ReportShareHelper
import org.openbodyscan.app.ui.views.TrendChartView
import org.openbodyscan.core.analytics.ExportFormatter
import org.openbodyscan.core.analytics.MeasurementRecord
import org.openbodyscan.core.analytics.UnitConversions
import org.openbodyscan.core.protocol.ScaleUnit
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class TrendsFragment : Fragment(), RefreshableScreen {
    private var rangeDays: Int? = 7
    private var selectedMetricIdx = 0
    private var lastSpinnerUnit: ScaleUnit? = null

    private lateinit var spinnerMetric: Spinner
    private lateinit var trendChart: TrendChartView
    private lateinit var tvGoal: TextView
    private lateinit var historyListContainer: LinearLayout

    private fun metricLabels(unit: ScaleUnit): List<String> {
        val wLabel = if (unit == ScaleUnit.KG) "kg" else "lb"
        return listOf(
            "Weight ($wLabel)",
            "Body Fat %",
            "Muscle Mass ($wLabel)",
            "Skeletal Muscle ($wLabel)",
            "Visceral Fat",
            "BMI"
        )
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_trends, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        spinnerMetric = view.findViewById(R.id.spinnerMetric)
        trendChart = view.findViewById(R.id.trendChart)
        tvGoal = view.findViewById(R.id.tvGoal)
        historyListContainer = view.findViewById(R.id.historyListContainer)

        view.findViewById<Button>(R.id.btnRange7d).setOnClickListener { rangeDays = 7; refreshUi() }
        view.findViewById<Button>(R.id.btnRange30d).setOnClickListener { rangeDays = 30; refreshUi() }
        view.findViewById<Button>(R.id.btnRange90d).setOnClickListener { rangeDays = 90; refreshUi() }
        view.findViewById<Button>(R.id.btnRange1y).setOnClickListener { rangeDays = 365; refreshUi() }
        view.findViewById<Button>(R.id.btnRangeAll).setOnClickListener { rangeDays = null; refreshUi() }

        val initUnit = (activity as? MainActivity)?.repository?.getPreferredWeightUnit() ?: ScaleUnit.KG
        lastSpinnerUnit = initUnit
        spinnerMetric.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, metricLabels(initUnit))
        spinnerMetric.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                selectedMetricIdx = pos
                refreshUi()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        view.findViewById<Button>(R.id.btnSetGoal).setOnClickListener { showGoalDialog() }
        view.findViewById<Button>(R.id.btnExportCsv).setOnClickListener { exportData(asCsv = true) }
        view.findViewById<Button>(R.id.btnExportJsonl).setOnClickListener { exportData(asCsv = false) }
        refreshUi()
    }

    override fun refreshUi() {
        val act = activity as? MainActivity ?: return
        if (view == null) return
        val user = act.repository.getActiveUser()
        historyListContainer.removeAllViews()
        if (user == null) {
            trendChart.setData(emptyList())
            tvGoal.text = "No active user"
            return
        }

        if (lastSpinnerUnit != user.weightUnit) {
            lastSpinnerUnit = user.weightUnit
            spinnerMetric.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, metricLabels(user.weightUnit))
            spinnerMetric.setSelection(selectedMetricIdx)
        }
        val toDisplayMass: (Double) -> Double = { kg ->
            if (user.weightUnit == ScaleUnit.KG) kg else UnitConversions.kgToLb(kg)
        }

        val all = act.repository.getMeasurementsForUser(user.id)
        val cutoff = rangeDays?.let { Instant.now().epochSecond - it * 86_400L }
        val filtered = all.filter { cutoff == null || it.measuredAtUnix >= cutoff }.reversed()

        val chartData = filtered.mapNotNull { m ->
            val v = when (selectedMetricIdx) {
                0 -> toDisplayMass(m.weightKg)
                1 -> m.bodyFatPct?.takeIf { it > 0.0 }
                2 -> m.muscleMassKg?.takeIf { it > 0.0 }?.let(toDisplayMass)
                3 -> m.skeletalMuscleKg?.takeIf { it > 0.0 }?.let(toDisplayMass)
                4 -> m.visceralFatLevel?.takeIf { it > 0 }?.toDouble()
                else -> m.bmi?.takeIf { it > 0.0 }
            } ?: return@mapNotNull null
            val day = Instant.ofEpochSecond(m.measuredAtUnix)
                .atOffset(ZoneOffset.ofTotalSeconds(m.timezoneOffsetSec))
                .format(DateTimeFormatter.ofPattern("MM-dd"))
            day to v
        }
        trendChart.setData(chartData)

        val goal = act.repository.getActiveGoal(user.id)
        tvGoal.text = if (goal != null) {
            "Weight goal: ${UnitConversions.formatWeight(goal.targetValue, user.weightUnit)}"
        } else {
            "No weight goal set"
        }

        for (m in all) {
            val row = layoutInflater.inflate(R.layout.item_history, historyListContainer, false)
            val dt = Instant.ofEpochSecond(m.measuredAtUnix)
                .atOffset(ZoneOffset.ofTotalSeconds(m.timezoneOffsetSec))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            row.findViewById<TextView>(R.id.tvHistWeight).text = UnitConversions.formatWeight(m.weightKg, user.weightUnit)
            row.findViewById<TextView>(R.id.tvHistSub).text =
                "$dt  •  BF ${m.bodyFatPct?.takeIf { it > 0.0 }?.let { "%.1f%%".format(it) } ?: "—"}"
            row.setOnClickListener {
                startActivity(
                    Intent(requireContext(), ReportActivity::class.java)
                        .putExtra(ReportActivity.EXTRA_MEASUREMENT_ID, m.id)
                        .putExtra(ReportActivity.EXTRA_USER_ID, user.id)
                )
            }
            row.findViewById<Button>(R.id.btnHistDelete).setOnClickListener {
                act.repository.deleteMeasurement(m.id)
                refreshUi()
            }
            historyListContainer.addView(row)
        }
    }

    private fun showGoalDialog() {
        val act = activity as? MainActivity ?: return
        val user = act.repository.getActiveUser() ?: return
        val useLb = user.weightUnit != ScaleUnit.KG
        val unitLabel = if (useLb) "lb" else "kg"
        val input = EditText(requireContext()).apply {
            hint = "Target weight ($unitLabel)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            user.goalWeightKg?.let { kg ->
                val shown = if (useLb) UnitConversions.kgToLb(kg) else kg
                setText("%.1f".format(shown))
            }
        }
        AlertDialog.Builder(requireContext())
            .setTitle("Set Weight Goal ($unitLabel)")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val raw = input.text.toString().toDoubleOrNull() ?: return@setPositiveButton
                val targetKg = if (useLb) UnitConversions.lbToKg(raw) else raw
                if (targetKg in 10.0..300.0) {
                    act.repository.setWeightGoal(user.id, user.lastWeightKg ?: targetKg, targetKg)
                    refreshUi()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportData(asCsv: Boolean) {
        val act = activity as? MainActivity ?: return
        val user = act.repository.getActiveUser() ?: return
        val records: List<MeasurementRecord> = act.repository.getMeasurementsForUser(user.id)
        if (records.isEmpty()) {
            Toast.makeText(requireContext(), "No measurements to export.", Toast.LENGTH_SHORT).show()
            return
        }
        if (asCsv) {
            ReportShareHelper.shareTextFile(
                requireContext(),
                "openbodyscan_export.csv",
                ExportFormatter.formatCsv(records),
                "text/csv",
                "Export CSV"
            )
        } else {
            ReportShareHelper.shareTextFile(
                requireContext(),
                "openbodyscan_export.jsonl",
                ExportFormatter.formatJsonl(records),
                "application/x-ndjson",
                "Export JSONL"
            )
        }
    }
}
