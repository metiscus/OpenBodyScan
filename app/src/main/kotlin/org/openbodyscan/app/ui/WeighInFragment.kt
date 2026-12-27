// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openbodyscan.app.R
import org.openbodyscan.app.ble.BleDiagnosticLog
import org.openbodyscan.app.health.HealthConnectExporter
import org.openbodyscan.core.analytics.HeightUnit
import org.openbodyscan.core.analytics.MeasurementRecord
import org.openbodyscan.core.analytics.UnitConversions
import org.openbodyscan.core.analytics.UnitPreferences
import org.openbodyscan.core.analytics.UserAnalyticsProfile
import org.openbodyscan.core.protocol.ScaleUnit
import org.openbodyscan.core.protocol.Sex
import java.time.LocalDate
import kotlin.math.roundToInt

class WeighInFragment : Fragment() {
    private var uiScope: CoroutineScope? = null
    private var activeJob: Job? = null

    private lateinit var tvWeighStatus: TextView
    private lateinit var tvLiveWeight: TextView
    private lateinit var progressWeigh: ProgressBar
    private lateinit var btnStartWeigh: Button
    private lateinit var btnGuestWeigh: Button
    private lateinit var btnStopWeigh: Button

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_weigh_in, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        tvWeighStatus = view.findViewById(R.id.tvWeighStatus)
        tvLiveWeight = view.findViewById(R.id.tvLiveWeight)
        progressWeigh = view.findViewById(R.id.progressWeigh)
        btnStartWeigh = view.findViewById(R.id.btnStartWeigh)
        btnGuestWeigh = view.findViewById(R.id.btnGuestWeigh)
        btnStopWeigh = view.findViewById(R.id.btnStopWeigh)

        btnStartWeigh.setOnClickListener { startLive(isGuest = false, guestProfile = null) }
        btnGuestWeigh.setOnClickListener { showGuestDialog() }
        btnStopWeigh.setOnClickListener {
            activeJob?.cancel()
            activeJob = null
            setIdleUi("Cancelled")
        }
    }

    private fun showGuestDialog() {
        val ctx = requireContext()
        val act = activity as? MainActivity ?: return
        val heightPref = act.repository.getPreferredHeightUnit()
        val layout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val rgSex = RadioGroup(ctx).apply { orientation = RadioGroup.HORIZONTAL }
        val rbMale = RadioButton(ctx).apply { text = "Male"; id = View.generateViewId(); isChecked = true }
        val rbFemale = RadioButton(ctx).apply { text = "Female"; id = View.generateViewId() }
        rgSex.addView(rbMale); rgSex.addView(rbFemale)
        val etAge = EditText(ctx).apply { hint = "Age (years)"; inputType = InputType.TYPE_CLASS_NUMBER }
        val etHeight = EditText(ctx).apply {
            hint = if (heightPref == HeightUnit.IN) "Height (in, e.g. 70)" else "Height (cm)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        layout.addView(rgSex); layout.addView(etAge); layout.addView(etHeight)

        AlertDialog.Builder(ctx)
            .setTitle("Guest Profile (Not Saved)")
            .setView(layout)
            .setPositiveButton("Start") { _, _ ->
                val sex = if (rbMale.isChecked) Sex.MALE else Sex.FEMALE
                val age = etAge.text.toString().toIntOrNull()?.coerceIn(10, 99) ?: 30
                val rawH = etHeight.text.toString().toDoubleOrNull()
                val heightCm = if (rawH != null) {
                    (if (heightPref == HeightUnit.IN) UnitConversions.inToCm(rawH) else rawH)
                        .roundToInt().coerceIn(100, 220)
                } else 170
                val birthYear = LocalDate.now().year - age
                val profile = UserAnalyticsProfile("guest", "Guest", sex, "$birthYear-01-01", heightCm)
                startLive(isGuest = true, guestProfile = profile)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startLive(isGuest: Boolean, guestProfile: UserAnalyticsProfile?) {
        val act = activity as? MainActivity ?: return
        act.ensureBluetoothReady {
            runLiveWeighIn(act, isGuest, guestProfile)
        }
    }

    private fun runLiveWeighIn(act: MainActivity, isGuest: Boolean, guestProfile: UserAnalyticsProfile?) {
        val device = act.repository.getPrimaryDevice()
        if (device == null) {
            Toast.makeText(requireContext(), "Pair a WL_SCLBO scale in Settings first.", Toast.LENGTH_SHORT).show()
            return
        }
        val activeUser = act.repository.getActiveUser()
        if (!isGuest && activeUser == null) {
            Toast.makeText(requireContext(), "Create or import a user profile first.", Toast.LENGTH_SHORT).show()
            return
        }

        val displayUnit = activeUser?.weightUnit ?: device.displayUnit
        btnStartWeigh.isEnabled = false
        btnGuestWeigh.isEnabled = false
        btnStopWeigh.visibility = View.VISIBLE
        progressWeigh.visibility = View.VISIBLE
        tvWeighStatus.text = "Connecting to ${device.name}…"
        act.setBleStatus(getString(R.string.ble_connected))

        activeJob = uiScope?.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    act.runner.withConnectedScale(device, commandTimeoutMs = 10_000L) { client, updatedDevice ->
                        if (!isGuest && activeUser != null) {
                            client.selectUser(activeUser.toScaleUserProfile())
                        }
                        var bestLive: org.openbodyscan.core.protocol.LiveMeasurement? = null
                        client.listenLive(
                            durationMs = 60_000L,
                            nonDestructiveHistory = updatedDevice.nonDestructiveHistory,
                            postCompleteIdleMs = 8_000L,
                            onLive = { live ->
                                val hasBia = live.bodyFatPct > 0.0
                                activity?.runOnUiThread {
                                    if (isAdded) {
                                        tvLiveWeight.text = UnitConversions.formatWeight(live.weightKg, displayUnit)
                                        tvWeighStatus.text = when {
                                            live.isComplete && hasBia -> "Full body composition complete!"
                                            live.isComplete && live.weightOnlyFlag != 0 -> "Weight-only measurement complete!"
                                            live.isComplete -> "Weight locked — measuring body composition… keep holding handle"
                                            live.measurementState == 1 -> "Analyzing body composition… hold handle steadily"
                                            else -> "Stabilizing weight…"
                                        }
                                    }
                                }
                                if (live.isComplete) {
                                    val prev = bestLive
                                    if (prev == null || hasBia || prev.bodyFatPct <= 0.0) {
                                        bestLive = live
                                    }
                                }
                            },
                            onHistoryCommit = { batch ->
                                act.repository.commitHistoryBatch(updatedDevice.id, batch)
                            },
                            stopWhen = { it.isComplete && (it.bodyFatPct > 0.0 || it.weightOnlyFlag != 0) }
                        )
                        bestLive?.let { finalLive ->
                            act.repository.saveLiveMeasurement(
                                deviceId = updatedDevice.id,
                                m = finalLive,
                                targetUserId = if (isGuest) null else activeUser?.id,
                                isGuest = isGuest
                            )
                        }
                    }
                }
            }
            act.setBleStatus(getString(if (act.runner.isConnected) R.string.ble_connected else R.string.ble_disconnected))
            if (!isAdded) return@launch
            setIdleUi("Ready to weigh in")
            result.onSuccess { rec ->
                if (rec != null) {
                    view?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    if (isGuest && guestProfile != null) {
                        val rep = act.engine.buildReport(
                            rec,
                            guestProfile,
                            emptyList(),
                            UnitPreferences(act.repository.getPreferredWeightUnit(), act.repository.getPreferredHeightUnit())
                        )
                        GuestReportHolder.pendingReport = rep
                        startActivity(
                            Intent(requireContext(), ReportActivity::class.java)
                                .putExtra(ReportActivity.EXTRA_IS_GUEST, true)
                        )
                    } else if (activeUser != null) {
                        if (HealthConnectExporter.isSupported && act.repository.isHealthConnectEnabled()) {
                            val appCtx = requireContext().applicationContext
                            val model = device.model
                            uiScope?.launch(Dispatchers.IO) {
                                HealthConnectExporter.exportMeasurements(appCtx, listOf(rec), model)
                                    .onSuccess { n -> BleDiagnosticLog.log("Health Connect exported $n live record(s)") }
                                    .onFailure { err -> BleDiagnosticLog.log("Health Connect live export failed: ${err.message}") }
                            }
                        }
                        startActivity(
                            Intent(requireContext(), ReportActivity::class.java)
                                .putExtra(ReportActivity.EXTRA_MEASUREMENT_ID, rec.id)
                                .putExtra(ReportActivity.EXTRA_USER_ID, activeUser.id)
                        )
                    }
                } else {
                    Toast.makeText(requireContext(), "No completed measurement received.", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                BleDiagnosticLog.log("Live weigh-in error: ${err.message}")
                Toast.makeText(requireContext(), "Weigh-in failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setIdleUi(status: String) {
        if (view == null) return
        btnStartWeigh.isEnabled = true
        btnGuestWeigh.isEnabled = true
        btnStopWeigh.visibility = View.GONE
        progressWeigh.visibility = View.INVISIBLE
        tvWeighStatus.text = status
    }

    override fun onDestroyView() {
        activeJob?.cancel()
        uiScope?.cancel()
        uiScope = null
        super.onDestroyView()
    }
}
