// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui

import android.content.Context
import org.openbodyscan.app.ble.AndroidGattBleLink
import org.openbodyscan.app.ble.BleDiagnosticLog
import org.openbodyscan.app.data.DeviceEntity
import org.openbodyscan.app.data.ScaleRepository
import org.openbodyscan.core.analytics.BodyCompositionReport
import org.openbodyscan.core.analytics.MeasurementRecord
import org.openbodyscan.core.analytics.OpenCleanRoomEngine
import org.openbodyscan.core.analytics.UserAnalyticsProfile
import org.openbodyscan.core.protocol.ScaleSessionClient
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object GuestReportHolder {
    var pendingMeasurement: MeasurementRecord? = null
    var pendingUser: UserAnalyticsProfile? = null
    var pendingReport: BodyCompositionReport? = null

    fun clear() {
        pendingMeasurement = null
        pendingUser = null
        pendingReport = null
    }
}

/**
 * Maintains ONE serialized persistent WFAP v2 BLE session so consecutive actions
 * do not reconnect into Android's lingering ACL link and re-send 0xF4.
 */
class ScaleSessionRunner(
    private val context: Context,
    private val repo: ScaleRepository
) {
    private val lock = ReentrantLock()
    private var activeAddress: String? = null
    private var activeLink: AndroidGattBleLink? = null
    private var activeClient: ScaleSessionClient? = null
    private var activeDevice: DeviceEntity? = null

    @Volatile
    var onConnectionStateChanged: ((Boolean) -> Unit)? = null

    val isConnected: Boolean
        get() = activeLink?.isConnected == true && activeClient?.session?.handshakeComplete == true

    fun <T> withConnectedScale(
        device: DeviceEntity,
        commandTimeoutMs: Long = 8_000L,
        block: (ScaleSessionClient, DeviceEntity) -> T
    ): T = lock.withLock {
        val existingLink = activeLink
        val existingClient = activeClient
        val existingDevice = activeDevice
        if (activeAddress == device.bleAddress &&
            existingLink != null && existingLink.isConnected &&
            existingClient != null && existingClient.session.handshakeComplete &&
            existingDevice != null
        ) {
            try {
                BleDiagnosticLog.log("Reusing active WFAP v2 session")
                return@withLock block(existingClient, device.copy(
                    id = existingDevice.id,
                    firmwareVersion = device.firmwareVersion ?: existingDevice.firmwareVersion,
                    hardwareVersion = device.hardwareVersion ?: existingDevice.hardwareVersion,
                    serialNumber = device.serialNumber ?: existingDevice.serialNumber
                ))
            } catch (exc: Exception) {
                if (!existingLink.isConnected) {
                    BleDiagnosticLog.log("Active BLE link dropped during call; reconnecting once")
                    closeLocked()
                } else {
                    throw exc
                }
            }
        } else if (existingLink != null) {
            closeLocked()
        }

        val link = AndroidGattBleLink(
            context = context,
            address = device.bleAddress,
            onDisconnected = {
                BleDiagnosticLog.log("Scale disconnected remotely")
                if (activeLink?.isConnected != true) {
                    onConnectionStateChanged?.invoke(false)
                }
            }
        )
        try {
            link.connectAndPrepare()
            val client = ScaleSessionClient(
                link = link,
                attMtu = link.negotiatedMtu,
                commandTimeoutMs = commandTimeoutMs,
                logger = { msg -> BleDiagnosticLog.log(msg) }
            )
            // Send 0xF4 handshake and 0xA801 time sync immediately to beat ~5s idle timeout
            client.handshakeAndInit()
            val dis = runCatching { link.readDisInfo() }.getOrNull()
            val updated = repo.upsertDevice(
                device.copy(
                    model = dis?.model ?: device.model,
                    serialNumber = dis?.serial ?: device.serialNumber,
                    firmwareVersion = dis?.firmware ?: device.firmwareVersion,
                    hardwareVersion = dis?.hardware ?: device.hardwareVersion
                )
            )
            activeAddress = device.bleAddress
            activeLink = link
            activeClient = client
            activeDevice = updated
            onConnectionStateChanged?.invoke(true)
            block(client, updated)
        } catch (exc: Exception) {
            runCatching { link.close() }
            activeAddress = null
            activeLink = null
            activeClient = null
            activeDevice = null
            onConnectionStateChanged?.invoke(false)
            throw exc
        }
    }

    fun disconnect() = lock.withLock {
        closeLocked()
    }

    private fun closeLocked() {
        val link = activeLink
        activeAddress = null
        activeLink = null
        activeClient = null
        activeDevice = null
        runCatching { link?.close() }
        onConnectionStateChanged?.invoke(false)
    }
}
