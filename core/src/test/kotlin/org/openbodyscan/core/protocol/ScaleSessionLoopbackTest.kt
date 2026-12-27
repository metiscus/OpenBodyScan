// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openbodyscan.core.wfap.WfapException
import org.openbodyscan.core.wfap.WfapTlv
import org.openbodyscan.core.wfap.WfapV2Session
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

private class MockScaleLink(
    private val handler: (ByteArray, MockScaleLink) -> List<ByteArray>
) : ScaleBleLink {
    val peer = WfapV2Session(mtu = 244)
    val rxQueue = ArrayDeque<ByteArray>()
    val seenCmds = ArrayList<Int>()
    val sentTlvs = ArrayList<ByteArray>()

    override fun write(frames: List<ByteArray>) {
        for (frame in frames) {
            for ((cmdType, payload) in peer.feedFrame(frame)) {
                if (cmdType == WfapV2Session.CMD_ECDH_HANDSHAKE) {
                    rxQueue.addAll(peer.startHandshake())
                } else if (cmdType == WfapV2Session.CMD_APP_DATA) {
                    val cmd = ByteBuffer.wrap(payload, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                    seenCmds.add(cmd)
                    sentTlvs.add(payload)
                    for (rspTlv in handler(payload, this)) {
                        rxQueue.addAll(peer.encryptMessage(WfapV2Session.CMD_APP_DATA, rspTlv))
                    }
                }
            }
        }
    }

    override fun read(timeoutMs: Long): ByteArray? = if (rxQueue.isEmpty()) null else rxQueue.removeFirst()
}

class ScaleSessionLoopbackTest {
    private fun makeUserListTlv(users: List<ScaleUserProfile>): ByteArray {
        val parts = ArrayList<ByteArray>()
        val header = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(ScaleCommands.CMD_DEVICE_USER_LIST_SCL.toShort())
            .put(users.size.toByte())
            .array()
        parts.add(header)
        for (u in users) {
            val req = ScaleCodec.encodeUserScl(ScaleCommands.CMD_UPDATE_USER_SCL, u)
            val nickLen = ScaleCodec.truncateUtf8(u.nick, ScaleCommands.MAX_NICK_BYTES).size
            val fixed = req.copyOfRange(6, req.size - nickLen)
            val nickPadded = ScaleCodec.truncateUtf8(u.nick, ScaleCommands.MAX_NICK_BYTES).copyOf(15)
            parts.add(fixed)
            parts.add(nickPadded)
        }
        val total = parts.sumOf { it.size }
        val buf = ByteArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, buf, pos, p.size)
            pos += p.size
        }
        return WfapTlv.encodeTlv(WfapV2Session.TLV_TAG_SCALE_RSP, buf)
    }

    private fun statusTlv(cmd: Int, status: Int = 0): ByteArray {
        val b = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(cmd.toShort())
            .put(status.toByte())
            .array()
        return WfapTlv.encodeTlv(WfapV2Session.TLV_TAG_SCALE_RSP, b)
    }

    private fun historyTlv(unixTs: Long, uidHex: String): ByteArray {
        val b = ByteBuffer.allocate(89).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(ScaleCommands.CMD_HISTORY_WEIGHT_DATA_SCL.toShort())
        b.put(1.toByte())
        b.putInt(unixTs.toInt())
        b.put(ScaleCodec.normalizeUserId(uidHex))
        b.put(1); b.put(35); b.put(180.toByte()); b.put(0); b.put(0)
        b.putShort(7000) // 70.00 kg
        repeat(31) {
            if (it == 12 || it == 16 || it == 18) b.put(0) else b.putShort(0)
        }
        return WfapTlv.encodeTlv(WfapV2Session.TLV_TAG_SCALE_RSP, b.array())
    }

    @Test
    fun enforcesTimeSyncFirstPreservesImpedancesAnd8UserCap() {
        val savedImps = List(10) { 500.0 + it }
        val users = mutableListOf(
            ScaleUserProfile(
                userIdHex = "11".repeat(16),
                weightKg = 75.0,
                sex = Sex.MALE,
                age = 30,
                heightCm = 178,
                impedances = savedImps,
                nick = "One"
            )
        )
        val link = MockScaleLink { tlv, _ ->
            val cmd = ByteBuffer.wrap(tlv, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            when (cmd) {
                ScaleCommands.CMD_TIME -> listOf(statusTlv(cmd))
                ScaleCommands.CMD_DEVICE_USER_LIST_SCL -> listOf(makeUserListTlv(users))
                ScaleCommands.CMD_UPDATE_USER_SCL, ScaleCommands.CMD_CURRENT_USER_SCL -> listOf(statusTlv(cmd))
                else -> emptyList()
            }
        }
        val client = ScaleSessionClient(link, commandTimeoutMs = 1_000L)
        val updated = users[0].copy(weightKg = 76.5, impedances = List(10) { 0.0 })
        val res = client.upsertUser(updated, selectAfter = true)
        assertFalse(res.created)
        assertTrue(res.selected)

        // First command MUST be 0xA801
        assertEquals(ScaleCommands.CMD_TIME, link.seenCmds.first())

        // Verify impedances were preserved inside the transmitted 0xA826 packet
        val idx = link.seenCmds.indexOf(ScaleCommands.CMD_UPDATE_USER_SCL)
        val a826 = link.sentTlvs[idx]
        val buf = ByteBuffer.wrap(a826, 4 + 25, 20).order(ByteOrder.LITTLE_ENDIAN)
        val transmittedImps = List(10) { (buf.short.toInt() and 0xFFFF) / 10.0 }
        assertEquals(savedImps, transmittedImps)

        // 8 existing users -> adding a 9th must fail cleanly
        users.clear()
        for (i in 0 until 8) {
            users.add(
                ScaleUserProfile(
                    userIdHex = "%02x".format(i).repeat(16),
                    weightKg = 70.0,
                    sex = Sex.FEMALE,
                    age = 28,
                    heightCm = 165,
                    nick = "U$i"
                )
            )
        }
        try {
            client.upsertUser(
                ScaleUserProfile("99".repeat(16), 70.0, Sex.MALE, 30, 170, nick = "Nine")
            )
            fail("Expected WfapException for 9th user")
        } catch (_: WfapException) {
            // expected
        }
    }

    @Test
    fun commitsHistoryBeforeAckAndSkipsAckInNonDestructiveMode() {
        val uid = "aa".repeat(16)
        val user = ScaleUserProfile(uid, 70.0, Sex.MALE, 30, 175, nick = "Test")
        val events = mutableListOf<String>()

        // Destructive mode: commit MUST happen before 0xA825 ACK
        val link1 = MockScaleLink { tlv, _ ->
            val cmd = ByteBuffer.wrap(tlv, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            when (cmd) {
                ScaleCommands.CMD_TIME -> listOf(statusTlv(cmd))
                ScaleCommands.CMD_CURRENT_USER_SCL -> listOf(statusTlv(cmd), historyTlv(1735250000L, uid))
                ScaleCommands.CMD_HISTORY_WEIGHT_DATA_SCL -> {
                    events.add("ack_sent")
                    emptyList()
                }
                else -> emptyList()
            }
        }
        val c1 = ScaleSessionClient(link1, commandTimeoutMs = 1_000L)
        val count1 = c1.syncHistory(user, nonDestructive = false, durationMs = 1_000L, idleTimeoutMs = 200L) { batch ->
            assertEquals(1, batch.size)
            events.add("db_committed")
        }
        assertEquals(1, count1)
        assertEquals(listOf("db_committed", "ack_sent"), events)

        // Non-destructive mode: ZERO 0xA825 ACKs sent
        val events2 = mutableListOf<String>()
        val link2 = MockScaleLink { tlv, _ ->
            val cmd = ByteBuffer.wrap(tlv, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            when (cmd) {
                ScaleCommands.CMD_TIME -> listOf(statusTlv(cmd))
                ScaleCommands.CMD_CURRENT_USER_SCL -> listOf(statusTlv(cmd), historyTlv(1735250000L, uid))
                ScaleCommands.CMD_HISTORY_WEIGHT_DATA_SCL -> {
                    events2.add("ack_should_not_happen")
                    emptyList()
                }
                else -> emptyList()
            }
        }
        val c2 = ScaleSessionClient(link2, commandTimeoutMs = 1_000L)
        val count2 = c2.syncHistory(user, nonDestructive = true, durationMs = 1_000L, idleTimeoutMs = 200L) { batch ->
            assertEquals(1, batch.size)
            events2.add("db_committed")
        }
        assertEquals(1, count2)
        assertEquals(listOf("db_committed"), events2)
    }

    @Test
    fun acksLiveOnlyWhenStateAtLeast2() {
        val acks = mutableListOf<Int>()
        val liveState1 = ScaleCodec.hexToBytes(
            "2201570024a86401" + "11".repeat(16) + "0123b4000001741d" + "00".repeat(59)
        )
        val liveState2 = ScaleCodec.hexToBytes(
            "2201570024a86401" + "11".repeat(16) + "0123b4000002741d" + "00".repeat(59)
        )
        val link = MockScaleLink { tlv, _ ->
            val cmd = ByteBuffer.wrap(tlv, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            when (cmd) {
                ScaleCommands.CMD_TIME -> listOf(statusTlv(cmd), liveState1, liveState2)
                ScaleCommands.CMD_CUR_WEIGHT_DATA_SCL -> {
                    acks.add(cmd)
                    emptyList()
                }
                else -> emptyList()
            }
        }
        val receivedStates = mutableListOf<Int>()
        val client = ScaleSessionClient(link, commandTimeoutMs = 1_000L)
        client.listenLive(
            durationMs = 1_000L,
            onLive = { receivedStates.add(it.measurementState) },
            stopWhen = { it.isComplete }
        )
        assertEquals(listOf(1, 2), receivedStates)
        assertEquals(listOf(ScaleCommands.CMD_CUR_WEIGHT_DATA_SCL), acks)
    }

    @Test
    fun ignoresStalePreHandshakeEncryptedFrame() {
        val staleEncryptedFrame = byteArrayOf(0x22, 0x01, 0x00, 0x04, 0x01, 0x02, 0x03, 0x04)
        val link = MockScaleLink { tlv, self ->
            val cmd = ByteBuffer.wrap(tlv, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            when (cmd) {
                ScaleCommands.CMD_TIME -> listOf(statusTlv(cmd))
                else -> emptyList()
            }
        }
        // Queue a stale encrypted frame before the scale replies with its 0xF4 handshake
        link.rxQueue.addFirst(staleEncryptedFrame)
        val logs = mutableListOf<String>()
        val client = ScaleSessionClient(link, commandTimeoutMs = 1_000L, logger = { logs.add(it) })
        val rsp = client.handshakeAndInit()
        assertEquals(0, rsp.status)
        assertTrue(client.session.handshakeComplete)
        assertTrue(logs.any { it.contains("Ignoring stale pre-handshake frame") })
        assertEquals(ScaleCommands.CMD_TIME, link.seenCmds.first())
    }

    @Test
    fun failsFastWhenPersistentEncryptedSessionIgnoresHandshake() {
        val staleEncryptedFrame = byteArrayOf(0x22, 0x01, 0x00, 0x04, 0x01, 0x02, 0x03, 0x04)
        val link = MockScaleLink { _, _ -> emptyList() }
        // Queue 3 stale encrypted frames before anything else
        repeat(3) { link.rxQueue.addFirst(staleEncryptedFrame) }
        val client = ScaleSessionClient(link, commandTimeoutMs = 5_000L)
        try {
            client.handshakeAndInit()
            fail("Expected WfapException after 3 stale encrypted frames")
        } catch (exc: WfapException) {
            assertTrue(exc.message?.contains("active encrypted BLE session") == true)
        }
    }
}
