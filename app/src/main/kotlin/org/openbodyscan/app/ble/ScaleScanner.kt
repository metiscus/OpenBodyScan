// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import org.openbodyscan.core.protocol.ScaleAdvertisementParser
import org.openbodyscan.core.protocol.ScaleCommands

data class ScannedScale(
    val address: String,
    val name: String,
    val rssi: Int,
    val wfapV2Capable: Boolean
)

class ScaleScanner(private val context: Context) {
    private var activeCallback: ScanCallback? = null

    @SuppressLint("MissingPermission")
    fun startScan(
        onDeviceFound: (ScannedScale) -> Unit,
        onError: (String) -> Unit
    ) {
        stopScan()
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onError("Bluetooth adapter is disabled or unavailable")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            onError("BLE scanner unavailable")
            return
        }
        val seen = LinkedHashMap<String, ScannedScale>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord ?: return
                val mfgMap = HashMap<Int, ByteArray>()
                val sparse = record.manufacturerSpecificData
                if (sparse != null) {
                    for (i in 0 until sparse.size()) {
                        mfgMap[sparse.keyAt(i)] = sparse.valueAt(i)
                    }
                }
                val localName = record.deviceName ?: result.device.name
                val match = ScaleAdvertisementParser.evaluate(localName, mfgMap)
                if (!match.isSupportedScale) return
                val address = result.device.address ?: return
                val scale = ScannedScale(
                    address = address,
                    name = localName?.takeIf { it.isNotBlank() } ?: ScaleCommands.TARGET_LOCAL_NAME,
                    rssi = result.rssi,
                    wfapV2Capable = match.wfapV2Capable
                )
                seen[address] = scale
                onDeviceFound(scale)
            }

            override fun onScanFailed(errorCode: Int) {
                BleDiagnosticLog.log("BLE scan failed: code=$errorCode")
                onError("BLE scan failed (code $errorCode)")
            }
        }
        activeCallback = callback
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        BleDiagnosticLog.log("Starting BLE scan for ${ScaleCommands.TARGET_LOCAL_NAME}")
        scanner.startScan(null, settings, callback)
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        val cb = activeCallback ?: return
        activeCallback = null
        runCatching {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            manager?.adapter?.bluetoothLeScanner?.stopScan(cb)
        }
        BleDiagnosticLog.log("Stopped BLE scan")
    }
}
