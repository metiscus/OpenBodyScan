// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbodyscan.core.wfap.WfapTlv
import org.openbodyscan.core.wfap.WfapV2Session
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ScaleCodecTest {
    @Test
    fun matchesSpecTimeSyncTimezoneUnitAndVersionVectors() {
        // A801 time sync request & responses
        val tReq = ScaleCodec.encodeTimeSync(1700000000L, osMarker = 1)
        assertEquals("1600070001a800f1536501", ScaleCodec.bytesToHex(tReq))

        val tRsp = ScaleCodec.decodeTlvMessage(ScaleCodec.hexToBytes("2201030001a800")) as ScaleMessage.TimeSync
        assertEquals(ScaleCommands.CMD_TIME, tRsp.cmd)
        assertEquals(0, tRsp.status)

        val tRspMeta = ScaleCodec.decodeTlvMessage(ScaleCodec.hexToBytes("1600060001a800070301")) as ScaleMessage.TimeSync
        assertEquals(0, tRspMeta.status)
        assertEquals(7, tRspMeta.deviceType)
        assertEquals(3, tRspMeta.algorithmVersion)
        assertEquals(1, tRspMeta.needTimezone)

        // A840 negative timezone offset (-18000 EST -> 0x80004650)
        val tzReq = ScaleCodec.encodeTimeZone(1735250000L, -18000)
        assertEquals("16000a0040a850d06d6750460080", ScaleCodec.bytesToHex(tzReq))

        // A804 display units
        assertEquals("1600030004a800", ScaleCodec.bytesToHex(ScaleCodec.encodeSetUnit(ScaleUnit.KG)))
        assertEquals("1600030004a801", ScaleCodec.bytesToHex(ScaleCodec.encodeSetUnit(ScaleUnit.LB)))
        assertEquals("1600030004a802", ScaleCodec.bytesToHex(ScaleCodec.encodeSetUnit(ScaleUnit.ST)))

        // A81B firmware / A81F hardware / A80C bind state
        val fw = ScaleCodec.decodeTlvMessage(ScaleCodec.hexToBytes("160005001ba8020009")) as ScaleMessage.FirmwareVersion
        assertEquals("2.0.9", fw.version)
        val hw = ScaleCodec.decodeTlvMessage(ScaleCodec.hexToBytes("160005001fa8010203")) as ScaleMessage.HardwareVersion
        assertEquals("1.2.3", hw.version)
        val bs = ScaleCodec.decodeTlvMessage(ScaleCodec.hexToBytes("160004000ca80102")) as ScaleMessage.BindState
        assertEquals(1, bs.status)
        assertEquals(2, bs.color)

        // A80B delete user
        val delReq = ScaleCodec.encodeDeleteUser("00112233445566778899aabbccddeeff")
        assertEquals("160012000ba800112233445566778899aabbccddeeff", ScaleCodec.bytesToHex(delReq))
    }

    @Test
    fun matchesSpecUserUpdateAndListVectors() {
        val user = ScaleUserProfile(
            userIdHex = "00112233445566778899aabbccddeeff",
            weightKg = 75.4,
            sex = Sex.MALE,
            age = 35,
            heightCm = 180,
            athleteFlag = 0,
            weightOnlyFlag = 0,
            impedances = List(10) { 500.5 },
            targetCurrentKg = 75.4,
            targetValueKg = 70.0,
            icon = 3,
            nick = "Alice"
        )
        val req = ScaleCodec.encodeUserScl(ScaleCommands.CMD_UPDATE_USER_SCL, user)
        assertEquals(62, req.size)
        assertEquals(
            "16003a0026a800112233445566778899aabbccddeeff741d0123b40000" +
                "8d138d138d138d138d138d138d138d138d138d1301741d581b010305416c696365",
            ScaleCodec.bytesToHex(req)
        )

        // Convert to A823 list response (prepend count=1, drop cmd, pad nick to 15B)
        val bodyWithoutCmdAndNick = req.copyOfRange(6, req.size - 5)
        val paddedNick = "Alice".toByteArray(Charsets.UTF_8).copyOf(15)
        val listPayload = ByteBuffer.allocate(3 + bodyWithoutCmdAndNick.size + paddedNick.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(ScaleCommands.CMD_DEVICE_USER_LIST_SCL.toShort())
            .put(1.toByte())
            .put(bodyWithoutCmdAndNick)
            .put(paddedNick)
            .array()
        val decoded = ScaleCodec.decodeTlvMessage(
            WfapTlv.encodeTlv(WfapV2Session.TLV_TAG_SCALE_RSP, listPayload)
        ) as ScaleMessage.UserList
        assertEquals(1, decoded.users.size)
        val u = decoded.users[0]
        assertEquals("00112233445566778899aabbccddeeff", u.userIdHex)
        assertEquals(75.4, u.weightKg, 0.001)
        assertEquals(Sex.MALE, u.sex)
        assertEquals("Alice", u.nick)
        assertEquals(500.5, u.impedances[0], 0.001)
    }

    @Test
    fun matchesSpecLiveAndHistoryMeasurementVectors() {
        // Live-captured tag-0x0122 unassigned sample (17.8 kg, battery 100%)
        val sampleHex =
            "2201570024a8640000000000000000000000000000000000000000000000f406" +
                "0000000000000000000000000000000000000000000000000000000000000000" +
                "0000002b0100000000000000000000000000000000000000000000"
        val sample = ScaleCodec.decodeTlvMessage(ScaleCodec.hexToBytes(sampleHex)) as ScaleMessage.Live
        assertEquals(100, sample.measurement.batteryPct)
        assertEquals(0, sample.measurement.displayUnitWire)
        assertEquals(17.8, sample.measurement.weightKg, 0.001)
        assertEquals(0.0, sample.measurement.bodyFatPct, 0.001)

        // Full synthetic A824 live measurement
        val liveHex =
            "1600570024a858020102030405060708090a0b0c0d0e0f100123b4000002741d" +
                "881392139c13a613b013ba13c413ce13d813e213b9002602204402b400670208" +
                "720621e900c20167021f0020005f00600026021d001e0058005900"
        val live = (ScaleCodec.decodeTlvMessage(ScaleCodec.hexToBytes(liveHex)) as ScaleMessage.Live).measurement
        assertEquals(88, live.batteryPct)
        assertEquals(ScaleUnit.LB, live.displayUnit)
        assertEquals(75.40, live.weightKg, 0.001)
        assertEquals(500.0, live.impedances[0], 0.001)
        assertEquals(509.0, live.impedances[9], 0.001)
        assertEquals(18.5, live.bodyFatPct, 0.001)
        assertEquals(55.0, live.muscleMassKg, 0.001)
        assertEquals(3.2, live.boneMassKg, 0.001)
        assertEquals(58.0, live.waterPct, 0.001)
        assertEquals(18.0, live.proteinPct, 0.001)
        assertEquals(61.5, live.leanBodyMassKg, 0.001)
        assertEquals(8, live.visceralFatLevel)
        assertEquals(1650, live.bmrKcal)
        assertEquals(33, live.bodyAge)
        assertEquals(23.3, live.bmi, 0.001)
        assertEquals(45.0, live.skeletalMuscleKg, 0.001)
        assertEquals(61.5, live.segmentFatKg.trunk, 0.001)
        assertEquals(3.1, live.segmentFatKg.leftArm, 0.001)
        assertEquals(9.6, live.segmentFatKg.rightLeg, 0.001)
        assertEquals(55.0, live.segmentMuscleKg.trunk, 0.001)
        assertEquals(8.9, live.segmentMuscleKg.rightLeg, 0.001)

        // Full synthetic A825 history measurement
        val histHex =
            "1600590025a80150d06d670102030405060708090a0b0c0d0e0f100123b40000" +
                "741d881392139c13a613b013ba13c413ce13d813e213b9002602204402b40067" +
                "0208720621e900c20167021f0020005f00600026021d001e0058005900"
        val batch = ScaleCodec.decodeTlvMessage(ScaleCodec.hexToBytes(histHex)) as ScaleMessage.HistoryBatch
        assertEquals(1, batch.records.size)
        val h = batch.records[0]
        assertEquals(1735250000L, h.unixTime)
        assertEquals(75.40, h.weightKg, 0.001)
        assertEquals(18.5, h.bodyFatPct, 0.001)
        assertEquals(8.8, h.segmentMuscleKg.leftLeg, 0.001)
    }

    @Test
    fun advertisementParserMatchesNameAndManufacturerData() {
        val byName = ScaleAdvertisementParser.evaluate("WL_SCLBO", emptyMap())
        assertTrue(byName.isSupportedScale)
        assertFalse(byName.wfapV2Capable)

        val mfg = byteArrayOf(0x07, 0x07, 1, 2, 3, 4, 5, 6, 0x41, 0x01, 0x08)
        val byMfg = ScaleAdvertisementParser.evaluate(null, mapOf(ScaleCommands.MANUFACTURER_ID to mfg))
        assertTrue(byMfg.isSupportedScale)
        assertTrue(byMfg.wfapV2Capable)

        val wrong = ScaleAdvertisementParser.evaluate("OTHER", mapOf(0x004C to byteArrayOf(0x01, 0x02)))
        assertFalse(wrong.isSupportedScale)
    }
}
