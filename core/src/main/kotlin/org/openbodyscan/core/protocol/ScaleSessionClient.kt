// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.protocol

import org.openbodyscan.core.wfap.WfapException
import org.openbodyscan.core.wfap.WfapV2Session
import java.time.Instant
import java.time.ZoneId
import java.util.ArrayDeque

interface ScaleBleLink {
    fun write(frames: List<ByteArray>)
    fun read(timeoutMs: Long): ByteArray?
}

data class DeviceVersions(
    val firmwareVersion: String?,
    val hardwareVersion: String?
)

data class UpsertUserResult(
    val created: Boolean,
    val selected: Boolean,
    val status: Int?
)

class ScaleSessionClient(
    private val link: ScaleBleLink,
    attMtu: Int = ScaleCommands.REQUESTED_ATT_MTU,
    private val commandTimeoutMs: Long = 5_000L,
    private val clockUnixSec: () -> Long = { Instant.now().epochSecond },
    private val tzOffsetSec: () -> Int = { ZoneId.systemDefault().rules.getOffset(Instant.now()).totalSeconds },
    private val logger: (String) -> Unit = {}
) {
    val session = WfapV2Session(mtu = attMtu - 3, replayProtection = true)
    private val pendingMessages = ArrayDeque<ScaleMessage>()
    private var timeSynced = false

    fun handshakeAndInit(): ScaleMessage.TimeSync {
        if (!session.handshakeComplete) {
            logger("TX 0xF4 ECDH handshake")
            link.write(session.startHandshake())
            val deadline = System.currentTimeMillis() + commandTimeoutMs
            var staleEncryptedCount = 0
            while (!session.handshakeComplete) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) throw WfapException("Timed out waiting for WFAP v2 0xF4 handshake")
                val raw = link.read(remaining)
                    ?: throw WfapException("Timed out waiting for WFAP v2 0xF4 handshake")
                if (raw.size >= WfapV2Session.FRAME_HEADER_SIZE) {
                    val encType = ((raw[0].toInt() and 0xFF) ushr 4) and 0x03
                    val cmdType = raw[1].toInt() and 0xFF
                    if (encType != WfapV2Session.ENC_NONE) {
                        staleEncryptedCount++
                        logger("Ignoring stale pre-handshake frame (cmd=0x%02X, enc=%d, count=%d)".format(cmdType, encType, staleEncryptedCount))
                        if (staleEncryptedCount >= 3) {
                            throw WfapException(
                                "Scale is already in an active encrypted BLE session (previous link has not dropped yet). Wait ~10s for the scale to sleep and try again."
                            )
                        }
                        continue
                    }
                }
                val events = try {
                    session.feedFrame(raw)
                } catch (exc: WfapException) {
                    if (exc.message?.contains("before handshake", ignoreCase = true) == true) {
                        staleEncryptedCount++
                        logger("Ignoring stale pre-handshake encrypted frame (count=$staleEncryptedCount): ${exc.message}")
                        if (staleEncryptedCount >= 3) {
                            throw WfapException(
                                "Scale is already in an active encrypted BLE session (previous link has not dropped yet). Wait ~10s for the scale to sleep and try again."
                            )
                        }
                        continue
                    }
                    throw exc
                }
                for ((cmdType, _) in events) {
                    if (cmdType == WfapV2Session.CMD_ECDH_HANDSHAKE && session.handshakeComplete) {
                        logger("RX 0xF4 handshake complete")
                        break
                    }
                }
            }
        }
        return syncTime()
    }

    fun syncTime(): ScaleMessage.TimeSync {
        val now = clockUnixSec()
        val req = ScaleCodec.encodeTimeSync(now, osMarker = 1)
        logger("TX 0xA801 time sync ts=$now")
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, req))
        val rsp = waitFor<ScaleMessage.TimeSync>(commandTimeoutMs) { it is ScaleMessage.TimeSync }
        if (rsp.status != 0) {
            throw WfapException("0xA801 time sync returned status=${rsp.status}")
        }
        timeSynced = true
        if (rsp.needTimezone == 1) {
            syncTimezone(now, tzOffsetSec())
        }
        return rsp
    }

    fun syncTimezone(unixTs: Long = clockUnixSec(), offsetSec: Int = tzOffsetSec()): ScaleMessage.Status {
        val req = ScaleCodec.encodeTimeZone(unixTs, offsetSec)
        logger("TX 0xA840 timezone offset=$offsetSec")
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, req))
        return waitFor(commandTimeoutMs) { it is ScaleMessage.Status && it.cmd == ScaleCommands.CMD_TIME_ZONE }
    }

    private fun ensureReady() {
        if (!session.handshakeComplete || !timeSynced) {
            handshakeAndInit()
        }
    }

    fun readDeviceVersions(): DeviceVersions {
        ensureReady()
        logger("TX 0xA81B firmware version")
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_DEVICE_INFO)))
        val fw = waitFor<ScaleMessage.FirmwareVersion>(commandTimeoutMs) { it is ScaleMessage.FirmwareVersion }

        logger("TX 0xA81F hardware version")
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_GET_HARDWARE_VER)))
        val hw = waitFor<ScaleMessage.HardwareVersion>(commandTimeoutMs) { it is ScaleMessage.HardwareVersion }

        return DeviceVersions(firmwareVersion = fw.version, hardwareVersion = hw.version)
    }

    fun readBindState(): ScaleMessage.BindState {
        ensureReady()
        logger("TX 0xA80C bind state")
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_DEV_BIND_STATE)))
        return waitFor(commandTimeoutMs) { it is ScaleMessage.BindState }
    }

    fun getUsers(): List<ScaleUserProfile> {
        ensureReady()
        logger("TX 0xA823 user list")
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_DEVICE_USER_LIST_SCL)))
        val rsp = waitFor<ScaleMessage.UserList>(commandTimeoutMs) { it is ScaleMessage.UserList }
        return rsp.users
    }

    fun setUnit(unit: ScaleUnit): ScaleMessage.Status {
        ensureReady()
        logger("TX 0xA804 set unit=${unit.code}")
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, ScaleCodec.encodeSetUnit(unit)))
        return waitFor(commandTimeoutMs) { it is ScaleMessage.Status && it.cmd == ScaleCommands.CMD_SET_UNIT }
    }

    fun deleteUser(userIdHex: String): ScaleMessage.Status {
        ensureReady()
        logger("TX 0xA80B delete user")
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, ScaleCodec.encodeDeleteUser(userIdHex)))
        return waitFor(commandTimeoutMs) { it is ScaleMessage.Status && it.cmd == ScaleCommands.CMD_DEL_USER }
    }

    fun selectUser(user: ScaleUserProfile): ScaleMessage.Status {
        ensureReady()
        logger("TX 0xA822 select active user")
        val req = ScaleCodec.encodeUserScl(ScaleCommands.CMD_CURRENT_USER_SCL, user)
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, req))
        return waitFor(commandTimeoutMs) { it is ScaleMessage.Status && it.cmd == ScaleCommands.CMD_CURRENT_USER_SCL }
    }

    fun upsertUser(
        user: ScaleUserProfile,
        selectAfter: Boolean = false,
        overwriteImpedances: Boolean = false
    ): UpsertUserResult {
        ensureReady()
        val existingUsers = getUsers()
        val normalizedId = ScaleCodec.bytesToHex(ScaleCodec.normalizeUserId(user.userIdHex))
        val existing = existingUsers.firstOrNull {
            ScaleCodec.bytesToHex(ScaleCodec.normalizeUserId(it.userIdHex)) == normalizedId
        }
        val created = existing == null
        if (created && existingUsers.size >= ScaleCommands.MAX_USERS_ON_SCALE) {
            throw WfapException("Scale user limit reached (${ScaleCommands.MAX_USERS_ON_SCALE} users max)")
        }
        val effectiveImps = if (!overwriteImpedances && existing != null) {
            existing.impedances
        } else {
            user.impedances
        }
        val payloadUser = user.copy(userIdHex = normalizedId, impedances = effectiveImps)
        logger("TX 0xA826 upsert user (created=$created)")
        val req = ScaleCodec.encodeUserScl(ScaleCommands.CMD_UPDATE_USER_SCL, payloadUser)
        link.write(session.encryptMessage(WfapV2Session.CMD_APP_DATA, req))
        val rsp = waitFor<ScaleMessage.Status>(commandTimeoutMs) {
            it is ScaleMessage.Status && it.cmd == ScaleCommands.CMD_UPDATE_USER_SCL
        }
        if (rsp.status != 0) {
            throw WfapException("0xA826 update user failed with status=${rsp.status}")
        }
        if (selectAfter) {
            selectUser(payloadUser)
        }
        return UpsertUserResult(created = created, selected = selectAfter, status = rsp.status)
    }

    /**
     * Triggers stored 0xA825 history push by selecting the active user (0xA822).
     *
     * DURABLE-COMMIT-BEFORE-ACK INVARIANT:
     * Calls [onCommitBatch] synchronously BEFORE sending 0xA825 ACK.
     * When [nonDestructive] is true, ZERO 0xA825 ACKs are sent.
     */
    fun syncHistory(
        user: ScaleUserProfile,
        nonDestructive: Boolean = true,
        durationMs: Long = 10_000L,
        idleTimeoutMs: Long = 1_500L,
        onCommitBatch: (List<HistoryMeasurement>) -> Unit
    ): Int {
        ensureReady()
        selectUser(user)
        var totalRecords = 0
        val overallDeadline = System.currentTimeMillis() + durationMs
        var lastEventAt = System.currentTimeMillis()
        while (true) {
            val now = System.currentTimeMillis()
            val remainingOverall = overallDeadline - now
            val remainingIdle = idleTimeoutMs - (now - lastEventAt)
            if (remainingOverall <= 0 || remainingIdle <= 0) break
            val msg = nextMessage(minOf(remainingOverall, remainingIdle)) ?: break
            if (msg is ScaleMessage.HistoryBatch) {
                lastEventAt = System.currentTimeMillis()
                if (msg.records.isNotEmpty()) {
                    // MUST persist durably BEFORE sending ACK
                    onCommitBatch(msg.records)
                    totalRecords += msg.records.size
                    if (!nonDestructive) {
                        logger("TX 0xA825 history ACK (count=${msg.records.size})")
                        link.write(
                            session.encryptMessage(
                                WfapV2Session.CMD_APP_DATA,
                                ScaleCodec.encodeAck(ScaleCommands.CMD_HISTORY_WEIGHT_DATA_SCL, true)
                            )
                        )
                    } else {
                        logger("Non-destructive mode: skipping 0xA825 ACK")
                    }
                }
            }
        }
        return totalRecords
    }

    /**
     * Streams live 0xA824 measurements until [durationMs] expires or [stopWhen] returns true.
     * When [postCompleteIdleMs] > 0 and a state >= 2 frame arrives without satisfying [stopWhen],
     * waits up to [postCompleteIdleMs] after the last frame for a follow-up BIA frame before exiting.
     * Auto-ACKs 0xA824 ONLY when measurementState >= 2.
     */
    fun listenLive(
        durationMs: Long = 60_000L,
        nonDestructiveHistory: Boolean = true,
        postCompleteIdleMs: Long = 0L,
        onLive: (LiveMeasurement) -> Unit,
        onHistoryCommit: ((List<HistoryMeasurement>) -> Unit)? = null,
        stopWhen: (LiveMeasurement) -> Boolean = { false }
    ) {
        ensureReady()
        val deadline = System.currentTimeMillis() + durationMs
        var seenComplete = false
        var lastFrameAt = System.currentTimeMillis()
        while (true) {
            val now = System.currentTimeMillis()
            val remainingOverall = deadline - now
            val remaining = if (seenComplete && postCompleteIdleMs > 0L) {
                minOf(remainingOverall, postCompleteIdleMs - (now - lastFrameAt))
            } else {
                remainingOverall
            }
            if (remaining <= 0) break
            val msg = nextMessage(remaining) ?: break
            when (msg) {
                is ScaleMessage.Live -> {
                    val m = msg.measurement
                    lastFrameAt = System.currentTimeMillis()
                    val nzImps = m.impedances.count { it > 0.0 }
                    logger(
                        "RX 0xA824 state=${m.measurementState} weightOnly=${m.weightOnlyFlag} " +
                            "hasBia=${m.bodyFatPct > 0.0} nzImps=$nzImps"
                    )
                    onLive(m)
                    if (m.isComplete) {
                        seenComplete = true
                        logger("TX 0xA824 live ACK (state=${m.measurementState})")
                        link.write(
                            session.encryptMessage(
                                WfapV2Session.CMD_APP_DATA,
                                ScaleCodec.encodeAck(ScaleCommands.CMD_CUR_WEIGHT_DATA_SCL, true)
                            )
                        )
                    }
                    if (stopWhen(m)) break
                }

                is ScaleMessage.HistoryBatch -> {
                    if (onHistoryCommit != null && msg.records.isNotEmpty()) {
                        onHistoryCommit(msg.records)
                        if (!nonDestructiveHistory) {
                            logger("TX 0xA825 history ACK (count=${msg.records.size})")
                            link.write(
                                session.encryptMessage(
                                    WfapV2Session.CMD_APP_DATA,
                                    ScaleCodec.encodeAck(ScaleCommands.CMD_HISTORY_WEIGHT_DATA_SCL, true)
                                )
                            )
                        }
                    }
                }

                else -> Unit
            }
        }
    }

    private fun nextMessage(timeoutMs: Long): ScaleMessage? {
        if (pendingMessages.isNotEmpty()) {
            return pendingMessages.removeFirst()
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (pendingMessages.isEmpty()) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            val raw = link.read(remaining) ?: return null
            for ((cmdType, payload) in session.feedFrame(raw)) {
                if (cmdType == WfapV2Session.CMD_APP_DATA && payload.size >= 6) {
                    val decoded = ScaleCodec.decodeTlvMessage(payload)
                    pendingMessages.addLast(decoded)
                }
            }
        }
        return pendingMessages.removeFirst()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : ScaleMessage> waitFor(timeoutMs: Long, predicate: (ScaleMessage) -> Boolean): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        val deferred = ArrayDeque<ScaleMessage>()
        try {
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    throw WfapException("Timed out waiting for scale response")
                }
                val msg = nextMessage(remaining) ?: throw WfapException("Timed out waiting for scale response")
                if (predicate(msg)) {
                    return msg as T
                }
                deferred.addLast(msg)
            }
        } finally {
            while (deferred.isNotEmpty()) {
                pendingMessages.addFirst(deferred.removeLast())
            }
        }
    }
}
