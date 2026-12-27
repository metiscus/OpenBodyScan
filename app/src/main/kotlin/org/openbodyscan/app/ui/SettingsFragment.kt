// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openbodyscan.app.R
import org.openbodyscan.app.ble.BleDiagnosticLog
import org.openbodyscan.app.ble.ScaleScanner
import org.openbodyscan.app.ble.ScannedScale
import org.openbodyscan.app.data.DeviceEntity
import org.openbodyscan.app.data.UserEntity
import org.openbodyscan.app.health.HealthConnectExporter
import org.openbodyscan.app.report.ReportShareHelper
import org.openbodyscan.core.analytics.HeightUnit
import org.openbodyscan.core.analytics.UnitConversions
import org.openbodyscan.core.protocol.ScaleCommands
import org.openbodyscan.core.protocol.ScaleUnit
import org.openbodyscan.core.protocol.Sex
import java.util.UUID
import kotlin.math.roundToInt

class SettingsFragment : Fragment(), RefreshableScreen {
    private var uiScope: CoroutineScope? = null
    private var scanner: ScaleScanner? = null

    private lateinit var tvDeviceInfo: TextView
    private lateinit var switchNonDestructive: SwitchMaterial
    private lateinit var usersContainer: LinearLayout
    private lateinit var tvDiagLog: TextView
    private lateinit var btnUnitKg: Button
    private lateinit var btnUnitLb: Button
    private lateinit var btnUnitSt: Button
    private lateinit var btnHeightCm: Button
    private lateinit var btnHeightIn: Button
    private lateinit var cardHealthConnect: View
    private lateinit var switchHealthConnect: SwitchMaterial
    private var updatingHcSwitch = false

    private val healthConnectPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val act = activity as? MainActivity ?: return@registerForActivityResult
        if (HealthConnectExporter.hasAnyWritePermission(requireContext())) {
            act.repository.setHealthConnectEnabled(true)
            Toast.makeText(requireContext(), "Health Connect sync enabled.", Toast.LENGTH_SHORT).show()
        } else {
            act.repository.setHealthConnectEnabled(false)
            Toast.makeText(
                requireContext(),
                "No Health Connect write permissions granted. Tap Permissions to manage access.",
                Toast.LENGTH_LONG
            ).show()
        }
        refreshUi()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_settings, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scanner = ScaleScanner(requireContext())

        tvDeviceInfo = view.findViewById(R.id.tvDeviceInfo)
        switchNonDestructive = view.findViewById(R.id.switchNonDestructive)
        usersContainer = view.findViewById(R.id.usersContainer)
        tvDiagLog = view.findViewById(R.id.tvDiagLog)
        btnUnitKg = view.findViewById(R.id.btnUnitKg)
        btnUnitLb = view.findViewById(R.id.btnUnitLb)
        btnUnitSt = view.findViewById(R.id.btnUnitSt)
        btnHeightCm = view.findViewById(R.id.btnHeightCm)
        btnHeightIn = view.findViewById(R.id.btnHeightIn)
        cardHealthConnect = view.findViewById(R.id.cardHealthConnect)
        switchHealthConnect = view.findViewById(R.id.switchHealthConnect)

        if (!HealthConnectExporter.isSupported) {
            cardHealthConnect.visibility = View.GONE
        } else {
            switchHealthConnect.setOnCheckedChangeListener { _, checked ->
                if (updatingHcSwitch) return@setOnCheckedChangeListener
                val act = activity as? MainActivity ?: return@setOnCheckedChangeListener
                if (!checked) {
                    act.repository.setHealthConnectEnabled(false)
                } else if (HealthConnectExporter.hasAnyWritePermission(requireContext())) {
                    act.repository.setHealthConnectEnabled(true)
                } else {
                    healthConnectPermLauncher.launch(HealthConnectExporter.writePermissions)
                }
            }
            view.findViewById<Button>(R.id.btnHcBackfill).setOnClickListener { backfillHealthConnect() }
            view.findViewById<Button>(R.id.btnHcManage).setOnClickListener {
                val intent = HealthConnectExporter.buildManagePermissionsIntent(requireContext()) ?: return@setOnClickListener
                runCatching { startActivity(intent) }.onFailure { err ->
                    Toast.makeText(requireContext(), "Unable to open Health Connect: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        view.findViewById<Button>(R.id.btnScanPair).setOnClickListener { startScanDialog() }
        view.findViewById<Button>(R.id.btnSyncClock).setOnClickListener { syncClock() }
        btnUnitKg.setOnClickListener { changeUnit(ScaleUnit.KG) }
        btnUnitLb.setOnClickListener { changeUnit(ScaleUnit.LB) }
        btnUnitSt.setOnClickListener { changeUnit(ScaleUnit.ST) }
        btnHeightCm.setOnClickListener { changeHeightUnit(HeightUnit.CM) }
        btnHeightIn.setOnClickListener { changeHeightUnit(HeightUnit.IN) }
        switchNonDestructive.setOnCheckedChangeListener { _, checked ->
            val act = activity as? MainActivity ?: return@setOnCheckedChangeListener
            val dev = act.repository.getPrimaryDevice() ?: return@setOnCheckedChangeListener
            act.repository.setNonDestructiveHistory(dev.id, checked)
        }
        view.findViewById<Button>(R.id.btnDrainHistory).setOnClickListener { confirmDrainHistory() }
        view.findViewById<Button>(R.id.btnAddUser).setOnClickListener { showAddUserDialog() }
        view.findViewById<Button>(R.id.btnImportUsers).setOnClickListener { importUsersFromScale() }
        view.findViewById<Button>(R.id.btnBackupExport).setOnClickListener {
            val act = activity as? MainActivity ?: return@setOnClickListener
            ReportShareHelper.shareTextFile(
                requireContext(),
                "openbodyscan_backup.json",
                act.repository.exportBackupJson(),
                "application/json",
                "Export Backup JSON"
            )
        }
        view.findViewById<Button>(R.id.btnShareDiag).setOnClickListener {
            ReportShareHelper.shareTextFile(
                requireContext(),
                "openbodyscan_diag_redacted.txt",
                BleDiagnosticLog.dump(redacted = true),
                "text/plain",
                "Share Redacted BLE Diagnostic Log"
            )
        }
        refreshUi()
    }

    override fun refreshUi() {
        val act = activity as? MainActivity ?: return
        if (view == null) return
        val device = act.repository.getPrimaryDevice()
        val weightPref = act.repository.getPreferredWeightUnit()
        val heightPref = act.repository.getPreferredHeightUnit()
        tvDeviceInfo.text = if (device != null) {
            "${device.name} (${device.model})\nFW: ${device.firmwareVersion ?: "—"}  •  HW: ${device.hardwareVersion ?: "—"}\n" +
                "Serial: ${device.serialNumber ?: "—"}  •  Unit: ${weightPref.code} / ${if (heightPref == HeightUnit.IN) "ft/in" else "cm"}"
        } else {
            "No scale paired yet.\nUnits: ${weightPref.code} / ${if (heightPref == HeightUnit.IN) "ft/in" else "cm"}"
        }
        highlightUnitButton(btnUnitKg, weightPref == ScaleUnit.KG)
        highlightUnitButton(btnUnitLb, weightPref == ScaleUnit.LB)
        highlightUnitButton(btnUnitSt, weightPref == ScaleUnit.ST)
        highlightUnitButton(btnHeightCm, heightPref == HeightUnit.CM)
        highlightUnitButton(btnHeightIn, heightPref == HeightUnit.IN)
        switchNonDestructive.isChecked = device?.nonDestructiveHistory ?: true
        if (HealthConnectExporter.isSupported) {
            updatingHcSwitch = true
            switchHealthConnect.isChecked = act.repository.isHealthConnectEnabled() &&
                HealthConnectExporter.hasAnyWritePermission(requireContext())
            updatingHcSwitch = false
        }

        usersContainer.removeAllViews()
        val users = act.repository.getUsers()
        if (users.isEmpty()) {
            usersContainer.addView(TextView(requireContext()).apply {
                text = "No profiles yet. Tap Add User or Read Scale."
                setTextColor(requireContext().getColor(R.color.obs_text_secondary))
            })
        } else {
            for (u in users) {
                val row = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 6, 0, 6)
                }
                val tv = TextView(requireContext()).apply {
                    text = "${u.nickname}${if (u.isActive) " (Active)" else ""}  •  ${u.sex.code}  •  ${UnitConversions.formatHeight(u.heightCm, u.heightUnit)}"
                    setTextColor(requireContext().getColor(R.color.obs_text_primary))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val btnDel = Button(requireContext(), null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                    text = "Delete"
                    setOnClickListener { deleteUser(u) }
                }
                row.addView(tv)
                row.addView(btnDel)
                usersContainer.addView(row)
            }
        }
        tvDiagLog.text = BleDiagnosticLog.dump(redacted = true).ifBlank { "(Diagnostic log empty)" }
    }

    private fun startScanDialog() {
        val act = activity as? MainActivity ?: return
        act.ensureBluetoothReady {
            if (!isAdded) return@ensureBluetoothReady
            openScanDialog(act)
        }
    }

    private fun openScanDialog(act: MainActivity) {
        val found = mutableListOf<ScannedScale>()
        val labels = mutableListOf<String>()
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("Scanning for WL_SCLBO…")
            .setMessage("Wake the scale by tapping it with your foot.")
            .setNegativeButton("Stop") { _, _ ->
                scanner?.stopScan()
                act.setBleStatus(getString(R.string.ble_disconnected))
                refreshUi()
            }
            .create()
        dialog.show()
        act.setBleStatus(getString(R.string.ble_scanning))

        scanner?.startScan(
            onDeviceFound = { scale ->
                if (found.none { it.address == scale.address }) {
                    BleDiagnosticLog.log("Found ${scale.name} (${scale.address}) rssi=${scale.rssi} v2=${scale.wfapV2Capable}")
                    found.add(scale)
                    labels.add("${scale.name}  (RSSI ${scale.rssi}${if (scale.wfapV2Capable) ", v2" else ""})")
                    activity?.runOnUiThread {
                        if (isAdded) {
                            dialog.dismiss()
                            scanner?.stopScan()
                            refreshUi()
                            showPairChoiceDialog(found, labels)
                        }
                    }
                }
            },
            onError = { msg ->
                BleDiagnosticLog.log("Scan error: $msg")
                activity?.runOnUiThread {
                    act.setBleStatus(getString(R.string.ble_disconnected))
                    if (isAdded) {
                        dialog.dismiss()
                        refreshUi()
                        Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    private fun showPairChoiceDialog(found: List<ScannedScale>, labels: List<String>) {
        val act = activity as? MainActivity ?: return
        AlertDialog.Builder(requireContext())
            .setTitle("Select Scale to Pair")
            .setItems(labels.toTypedArray()) { _, which ->
                val picked = found[which]
                val dev = act.repository.upsertDevice(
                    DeviceEntity(
                        id = UUID.randomUUID().toString(),
                        bleAddress = picked.address,
                        name = picked.name,
                        model = picked.name
                    )
                )
                connectAndReadMetadata(dev)
            }
            .setNegativeButton("Cancel") { _, _ ->
                act.setBleStatus(getString(R.string.ble_disconnected))
            }
            .show()
    }

    private fun connectAndReadMetadata(device: DeviceEntity) {
        val act = activity as? MainActivity ?: return
        act.setBleStatus(getString(R.string.ble_syncing))
        uiScope?.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    act.runner.withConnectedScale(device) { client, updated ->
                        val versions = client.readDeviceVersions()
                        val saved = act.repository.upsertDevice(
                            updated.copy(
                                firmwareVersion = versions.firmwareVersion ?: updated.firmwareVersion,
                                hardwareVersion = versions.hardwareVersion ?: updated.hardwareVersion
                            )
                        )
                        val users = client.getUsers()
                        if (users.isNotEmpty()) {
                            act.repository.importScaleUsers(saved.id, users)
                        }
                        val activeUser = act.repository.getActiveUser()
                        var syncedAdded = 0
                        if (activeUser != null) {
                            runCatching {
                                client.syncHistory(
                                    user = activeUser.toScaleUserProfile(),
                                    nonDestructive = true,
                                    onCommitBatch = { batch ->
                                        syncedAdded += act.repository.commitHistoryBatch(saved.id, batch)
                                    }
                                )
                            }.onFailure { err ->
                                BleDiagnosticLog.log("Initial history sync skipped: ${err.message}")
                            }
                        }
                        Pair(users.size, syncedAdded)
                    }
                }
            }
            act.setBleStatus(getString(if (act.runner.isConnected) R.string.ble_connected else R.string.ble_disconnected))
            if (!isAdded) return@launch
            result.onSuccess { (count, added) ->
                val suffix = if (added > 0) " Pulled $added new history record(s)." else ""
                Toast.makeText(requireContext(), "Paired! Imported $count profile(s).$suffix", Toast.LENGTH_LONG).show()
                act.notifyActiveFragment()
            }.onFailure { err ->
                BleDiagnosticLog.log("Pair error: ${err.message}")
                Toast.makeText(requireContext(), "Pairing failed: ${err.message}", Toast.LENGTH_LONG).show()
                refreshUi()
            }
        }
    }

    private fun syncClock() {
        val act = activity as? MainActivity ?: return
        val device = act.repository.getPrimaryDevice() ?: return
        act.ensureBluetoothReady {
            uiScope?.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        act.runner.withConnectedScale(device) { client, _ ->
                            client.syncTime()
                        }
                    }
                }
                if (!isAdded) return@launch
                res.onSuccess {
                    Toast.makeText(requireContext(), "Clock & timezone synced.", Toast.LENGTH_SHORT).show()
                    refreshUi()
                }.onFailure {
                    BleDiagnosticLog.log("Clock sync error: ${it.message}")
                    Toast.makeText(requireContext(), "Clock sync failed: ${it.message}", Toast.LENGTH_LONG).show()
                    refreshUi()
                }
            }
        }
    }

    private fun highlightUnitButton(btn: Button, active: Boolean) {
        val ctx = requireContext()
        if (active) {
            btn.backgroundTintList = ColorStateList.valueOf(ctx.getColor(R.color.obs_primary))
            btn.setTextColor(ctx.getColor(R.color.obs_on_primary))
        } else {
            btn.backgroundTintList = ColorStateList.valueOf(ctx.getColor(android.R.color.transparent))
            btn.setTextColor(ctx.getColor(R.color.obs_primary))
        }
    }

    private fun changeHeightUnit(unit: HeightUnit) {
        val act = activity as? MainActivity ?: return
        act.repository.setPreferredHeightUnit(unit)
        Toast.makeText(
            requireContext(),
            "Height unit set to ${if (unit == HeightUnit.IN) "ft / in" else "cm"}.",
            Toast.LENGTH_SHORT
        ).show()
        refreshUi()
    }

    private fun changeUnit(unit: ScaleUnit) {
        val act = activity as? MainActivity ?: return
        // Apply immediately across app & all users, even while scale is asleep
        act.repository.setPreferredWeightUnit(unit)
        refreshUi()
        val device = act.repository.getPrimaryDevice()
        if (device == null) {
            Toast.makeText(requireContext(), "App unit set to ${unit.code}.", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(requireContext(), "App unit set to ${unit.code} (syncing scale…)", Toast.LENGTH_SHORT).show()
        act.ensureBluetoothReady {
            uiScope?.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        act.runner.withConnectedScale(device) { client, updated ->
                            client.setUnit(unit)
                            act.repository.setDeviceDisplayUnit(updated.id, unit)
                        }
                    }
                }
                if (!isAdded) return@launch
                res.onSuccess {
                    Toast.makeText(requireContext(), "App unit set to ${unit.code} (scale synced).", Toast.LENGTH_SHORT).show()
                    refreshUi()
                }.onFailure {
                    BleDiagnosticLog.log("Unit sync to scale deferred: ${it.message}")
                    Toast.makeText(requireContext(), "App unit set to ${unit.code} (sync to scale when awake).", Toast.LENGTH_LONG).show()
                    refreshUi()
                }
            }
        }
    }

    private fun confirmDrainHistory() {
        val act = activity as? MainActivity ?: return
        val device = act.repository.getPrimaryDevice() ?: return
        val user = act.repository.getActiveUser() ?: return
        AlertDialog.Builder(requireContext())
            .setTitle("Drain & Clear Scale History?")
            .setMessage("This saves each 0xA825 batch to SQLite FIRST, then sends an ACK allowing the scale to clear it.")
            .setPositiveButton("Drain") { _, _ ->
                act.ensureBluetoothReady {
                    uiScope?.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                act.runner.withConnectedScale(device) { client, updated ->
                                    client.syncHistory(
                                        user = user.toScaleUserProfile(),
                                        nonDestructive = false,
                                        onCommitBatch = { batch -> act.repository.commitHistoryBatch(updated.id, batch) }
                                    )
                                }
                            }
                        }
                        if (!isAdded) return@launch
                        res.onSuccess { n ->
                            Toast.makeText(requireContext(), "Drained $n record(s).", Toast.LENGTH_LONG).show()
                        }.onFailure {
                            BleDiagnosticLog.log("Drain error: ${it.message}")
                            Toast.makeText(requireContext(), "Drain failed: ${it.message}", Toast.LENGTH_LONG).show()
                        }
                        refreshUi()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun importUsersFromScale() {
        val act = activity as? MainActivity ?: return
        val device = act.repository.getPrimaryDevice() ?: return
        act.ensureBluetoothReady {
            uiScope?.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        act.runner.withConnectedScale(device) { client, updated ->
                            val users = client.getUsers()
                            act.repository.importScaleUsers(updated.id, users)
                            users.size
                        }
                    }
                }
                if (!isAdded) return@launch
                res.onSuccess { n ->
                    Toast.makeText(requireContext(), "Read $n profile(s) from scale.", Toast.LENGTH_SHORT).show()
                    act.notifyActiveFragment()
                }.onFailure {
                    BleDiagnosticLog.log("Import users error: ${it.message}")
                    Toast.makeText(requireContext(), "Failed: ${it.message}", Toast.LENGTH_LONG).show()
                    refreshUi()
                }
            }
        }
    }

    private fun showAddUserDialog() {
        val act = activity as? MainActivity ?: return
        if (act.repository.getUsers().size >= ScaleCommands.MAX_USERS_ON_SCALE) {
            Toast.makeText(requireContext(), "Maximum 8 users reached.", Toast.LENGTH_SHORT).show()
            return
        }
        val ctx = requireContext()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 20, 48, 8)
        }
        val etNick = EditText(ctx).apply { hint = "Nickname (1-15 bytes)" }
        val rgSex = RadioGroup(ctx).apply { orientation = RadioGroup.HORIZONTAL }
        val rbMale = RadioButton(ctx).apply { text = "Male"; id = View.generateViewId(); isChecked = true }
        val rbFemale = RadioButton(ctx).apply { text = "Female"; id = View.generateViewId() }
        rgSex.addView(rbMale); rgSex.addView(rbFemale)
        val etBirth = EditText(ctx).apply { hint = "Birthdate (YYYY-MM-DD)"; setText("1990-01-01") }
        val heightPref = act.repository.getPreferredHeightUnit()
        val weightPref = act.repository.getPreferredWeightUnit()
        val useLb = weightPref != ScaleUnit.KG
        val etHeight = EditText(ctx).apply {
            hint = if (heightPref == HeightUnit.IN) "Height (in, e.g. 70)" else "Height (cm)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val etWeight = EditText(ctx).apply {
            hint = if (useLb) "Weight (lb)" else "Weight (kg)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        container.addView(etNick); container.addView(rgSex); container.addView(etBirth); container.addView(etHeight); container.addView(etWeight)

        AlertDialog.Builder(ctx)
            .setTitle("Create User Profile")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val nick = etNick.text.toString().trim()
                if (nick.isEmpty() || nick.toByteArray(Charsets.UTF_8).size > ScaleCommands.MAX_NICK_BYTES) {
                    Toast.makeText(ctx, "Nickname must be 1..15 UTF-8 bytes.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val rawHeight = etHeight.text.toString().toDoubleOrNull()
                val height = if (rawHeight != null) {
                    val cm = if (heightPref == HeightUnit.IN) UnitConversions.inToCm(rawHeight) else rawHeight
                    cm.roundToInt().coerceIn(50, 250)
                } else 170
                val rawWeight = etWeight.text.toString().toDoubleOrNull()
                val weight = if (rawWeight != null) {
                    val kg = if (useLb) UnitConversions.lbToKg(rawWeight) else rawWeight
                    kg.coerceIn(10.0, 300.0)
                } else 70.0
                val dev = act.repository.getPrimaryDevice()
                val newUser = UserEntity(
                    id = act.repository.generateUserIdHex(),
                    deviceId = dev?.id,
                    nickname = nick,
                    sex = if (rbMale.isChecked) Sex.MALE else Sex.FEMALE,
                    birthdate = etBirth.text.toString().trim().ifEmpty { "1990-01-01" },
                    heightCm = height,
                    lastWeightKg = weight,
                    heightUnit = heightPref,
                    weightUnit = weightPref,
                    isActive = act.repository.getUsers().isEmpty()
                )
                act.repository.upsertUser(newUser)
                act.notifyActiveFragment()
                if (dev != null) {
                    act.ensureBluetoothReady {
                        uiScope?.launch {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    act.runner.withConnectedScale(dev) { client, _ ->
                                        client.upsertUser(newUser.toScaleUserProfile(), selectAfter = newUser.isActive)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteUser(user: UserEntity) {
        val act = activity as? MainActivity ?: return
        AlertDialog.Builder(requireContext())
            .setTitle("Delete ${user.nickname}?")
            .setMessage("Removes the profile locally and from the scale if connected.")
            .setPositiveButton("Delete") { _, _ ->
                act.repository.deleteUser(user.id)
                act.notifyActiveFragment()
                val dev = act.repository.getPrimaryDevice()
                if (dev != null) {
                    act.ensureBluetoothReady {
                        uiScope?.launch {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    act.runner.withConnectedScale(dev) { client, _ ->
                                        client.deleteUser(user.id)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun backfillHealthConnect() {
        val act = activity as? MainActivity ?: return
        if (!HealthConnectExporter.isSupported) return
        if (!HealthConnectExporter.hasAnyWritePermission(requireContext())) {
            healthConnectPermLauncher.launch(HealthConnectExporter.writePermissions)
            return
        }
        val user = act.repository.getActiveUser()
        if (user == null) {
            Toast.makeText(requireContext(), "Create or select a user profile first.", Toast.LENGTH_SHORT).show()
            return
        }
        val records = act.repository.getMeasurementsForUser(user.id)
        if (records.isEmpty()) {
            Toast.makeText(requireContext(), "No measurements to sync yet.", Toast.LENGTH_SHORT).show()
            return
        }
        val model = act.repository.getPrimaryDevice()?.model ?: "WL_SCLBO"
        uiScope?.launch {
            val res = withContext(Dispatchers.IO) {
                HealthConnectExporter.exportMeasurements(requireContext(), records, model)
            }
            if (!isAdded) return@launch
            res.onSuccess { count ->
                BleDiagnosticLog.log("Health Connect backfill exported $count record(s)")
                Toast.makeText(requireContext(), "Exported $count record(s) to Health Connect.", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                BleDiagnosticLog.log("Health Connect backfill error: ${err.message}")
                Toast.makeText(requireContext(), "Health Connect export failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
            refreshUi()
        }
    }

    override fun onDestroyView() {
        scanner?.stopScan()
        uiScope?.cancel()
        uiScope = null
        super.onDestroyView()
    }
}
