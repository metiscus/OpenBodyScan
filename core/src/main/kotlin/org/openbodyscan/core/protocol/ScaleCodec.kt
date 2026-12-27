// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.protocol

import org.openbodyscan.core.wfap.WfapException
import org.openbodyscan.core.wfap.WfapTlv
import org.openbodyscan.core.wfap.WfapV2Session
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

object ScaleCodec {
    const val USER_SCL_FIXED_RX = 51 // 16 + 2 + 5 + 20 + 1 + 2 + 2 + 1 + 1 + 1
    const val USER_SCL_FIXED_TX = 53 // cmd(2) + 51
    const val LIVE_PREFIX_LEN = 24   // 1 + 1 + 16 + 6
    const val HIST_PREFIX_LEN = 25   // 4 + 16 + 5
    const val BODY_LEN = 61          // 2 + 20 + 2 + 2 + 1 + 6 + 1 + 2 + 1 + 4 + 20

    private fun wrap(value: ByteArray): ByteArray =
        WfapTlv.encodeTlv(WfapV2Session.TLV_TAG_SCALE_CMD, value)

    fun normalizeUserId(userIdHex: String): ByteArray {
        val clean = userIdHex.replace("-", "").replace(":", "").trim()
        val raw = if (clean.isEmpty()) ByteArray(0) else hexToBytes(clean)
        require(raw.size <= 16) { "user_id exceeds 16 bytes: ${raw.size}" }
        val out = ByteArray(16)
        System.arraycopy(raw, 0, out, 0, raw.size)
        return out
    }

    fun bytesToHex(bytes: ByteArray): String {
        val chars = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = chars[v ushr 4]
            out[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(out)
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").trim()
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character at index ${i * 2}" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun roundWireWeight(weightKg: Double): Int {
        val raw = weightKg * 100.0
        var w = floor(raw).toInt()
        if (raw - w > 0.6) w += 1
        return w.coerceIn(0, 0xFFFF)
    }

    fun encodeTimeSync(unixTs: Long, osMarker: Int = 1): ByteArray {
        val buf = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(ScaleCommands.CMD_TIME.toShort())
        buf.putInt((unixTs and 0xFFFFFFFFL).toInt())
        buf.put((osMarker and 0xFF).toByte())
        return wrap(buf.array())
    }

    fun encodeTimeZone(unixTs: Long, tzOffsetSec: Int): ByteArray {
        val encodedOffset = if (tzOffsetSec < 0) {
            (0x80000000L or abs(tzOffsetSec.toLong())) and 0xFFFFFFFFL
        } else {
            tzOffsetSec.toLong() and 0xFFFFFFFFL
        }
        val buf = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(ScaleCommands.CMD_TIME_ZONE.toShort())
        buf.putInt((unixTs and 0xFFFFFFFFL).toInt())
        buf.putInt(encodedOffset.toInt())
        return wrap(buf.array())
    }

    fun encodeSimpleCmd(cmd: Int): ByteArray {
        val buf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort((cmd and 0xFFFF).toShort())
        return wrap(buf.array())
    }

    fun encodeSetUnit(unit: ScaleUnit): ByteArray {
        val buf = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(ScaleCommands.CMD_SET_UNIT.toShort())
        buf.put(unit.setUnitWire.toByte())
        return wrap(buf.array())
    }

    fun encodeDeleteUser(userIdHex: String): ByteArray {
        val buf = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(ScaleCommands.CMD_DEL_USER.toShort())
        buf.put(normalizeUserId(userIdHex))
        return wrap(buf.array())
    }

    fun encodeUserScl(cmd: Int, user: ScaleUserProfile): ByteArray {
        require(cmd == ScaleCommands.CMD_UPDATE_USER_SCL || cmd == ScaleCommands.CMD_CURRENT_USER_SCL) {
            "Unsupported user command 0x%04X".format(cmd)
        }
        val nickBytes = truncateUtf8(user.nick, ScaleCommands.MAX_NICK_BYTES)
        val buf = ByteBuffer.allocate(USER_SCL_FIXED_TX + nickBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort((cmd and 0xFFFF).toShort())
        buf.put(normalizeUserId(user.userIdHex))
        buf.putShort(roundWireWeight(user.weightKg).toShort())
        buf.put(user.sex.wireValue.toByte())
        buf.put((user.age and 0xFF).toByte())
        buf.put((user.heightCm and 0xFF).toByte())
        buf.put((user.athleteFlag and 0xFF).toByte())
        buf.put((user.weightOnlyFlag and 0xFF).toByte())
        for (i in 0 until 10) {
            val imp = if (i < user.impedances.size) user.impedances[i] else 0.0
            val enc = (imp * 10.0).roundToInt().coerceIn(0, 0xFFFF)
            buf.putShort(enc.toShort())
        }
        buf.put(1.toByte()) // target_type
        buf.putShort((user.targetCurrentKg * 100.0).roundToInt().coerceIn(0, 0xFFFF).toShort())
        buf.putShort((user.targetValueKg * 100.0).roundToInt().coerceIn(0, 0xFFFF).toShort())
        buf.put(1.toByte()) // icon_type
        buf.put((user.icon and 0xFF).toByte())
        buf.put(nickBytes.size.toByte())
        buf.put(nickBytes)
        return wrap(buf.array())
    }

    fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return raw
        var end = maxBytes
        while (end > 0 && (raw[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return raw.copyOfRange(0, end)
    }

    fun encodeAck(cmd: Int, ok: Boolean = true): ByteArray {
        val buf = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort((cmd and 0xFFFF).toShort())
        buf.put((if (ok) 0x00 else 0x01).toByte())
        return wrap(buf.array())
    }

    private fun ByteBuffer.getU8(): Int = get().toInt() and 0xFF
    private fun ByteBuffer.getU16(): Int = short.toInt() and 0xFFFF

    private fun decodeUserListScl(body: ByteArray): List<ScaleUserProfile> {
        if (body.isEmpty()) return emptyList()
        val buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.getU8()
        val users = ArrayList<ScaleUserProfile>(count)
        for (i in 0 until count) {
            if (buf.remaining() < USER_SCL_FIXED_RX) {
                throw WfapException("Truncated A823 user list record at index $i")
            }
            val uid = ByteArray(16)
            buf.get(uid)
            val weightKg = buf.getU16() / 100.0
            val sex = Sex.fromWire(buf.getU8())
            val age = buf.getU8()
            val heightCm = buf.getU8()
            val athlete = buf.getU8()
            val weightOnly = buf.getU8()
            val imps = List(10) { buf.getU16() / 10.0 }
            val targetType = buf.getU8()
            val targetCurKg = buf.getU16() / 100.0
            val targetValKg = buf.getU16() / 100.0
            val iconType = buf.getU8()
            val icon = buf.getU8()
            val nickLen = buf.getU8()
            if (buf.remaining() < nickLen) {
                throw WfapException("Truncated A823 nickname at index $i")
            }
            val slotAdvance = maxOf(nickLen, ScaleCommands.NICK_SLOT_LEN_RX)
            val nickBytes = ByteArray(nickLen)
            buf.get(nickBytes)
            val skip = slotAdvance - nickLen
            if (skip > 0 && buf.remaining() >= skip) {
                buf.position(buf.position() + skip)
            } else if (skip > 0) {
                buf.position(buf.limit())
            }
            users.add(
                ScaleUserProfile(
                    userIdHex = bytesToHex(uid),
                    weightKg = weightKg,
                    sex = sex,
                    age = age,
                    heightCm = heightCm,
                    athleteFlag = athlete,
                    weightOnlyFlag = weightOnly,
                    impedances = imps,
                    targetType = targetType,
                    targetCurrentKg = targetCurKg,
                    targetValueKg = targetValKg,
                    iconType = iconType,
                    icon = icon,
                    nick = String(nickBytes, Charsets.UTF_8)
                )
            )
        }
        return users
    }

    private data class MeasurementBody(
        val weightKg: Double,
        val impedances: List<Double>,
        val bodyFatPct: Double,
        val muscleMassKg: Double,
        val boneMassKg: Double,
        val waterPct: Double,
        val proteinPct: Double,
        val leanBodyMassKg: Double,
        val visceralFatLevel: Int,
        val bmrKcal: Int,
        val bodyAge: Int,
        val bmi: Double,
        val skeletalMuscleKg: Double,
        val segmentFatKg: SegmentValues,
        val segmentMuscleKg: SegmentValues
    )

    private fun readBody(buf: ByteBuffer): MeasurementBody {
        val weightKg = buf.getU16() / 100.0
        val imps = List(10) { buf.getU16() / 10.0 }
        val bodyFatPct = buf.getU16() / 10.0
        val muscleMassKg = buf.getU16() / 10.0
        val boneMassKg = buf.getU8() / 10.0
        val waterPct = buf.getU16() / 10.0
        val proteinPct = buf.getU16() / 10.0
        val leanBodyMassKg = buf.getU16() / 10.0
        val visceralFatLevel = buf.getU8()
        val bmrKcal = buf.getU16()
        val bodyAge = buf.getU8()
        val bmi = buf.getU16() / 10.0
        val skeletalMuscleKg = buf.getU16() / 10.0
        val segFat = SegmentValues(
            trunk = buf.getU16() / 10.0,
            leftArm = buf.getU16() / 10.0,
            rightArm = buf.getU16() / 10.0,
            leftLeg = buf.getU16() / 10.0,
            rightLeg = buf.getU16() / 10.0
        )
        val segMuscle = SegmentValues(
            trunk = buf.getU16() / 10.0,
            leftArm = buf.getU16() / 10.0,
            rightArm = buf.getU16() / 10.0,
            leftLeg = buf.getU16() / 10.0,
            rightLeg = buf.getU16() / 10.0
        )
        return MeasurementBody(
            weightKg = weightKg,
            impedances = imps,
            bodyFatPct = bodyFatPct,
            muscleMassKg = muscleMassKg,
            boneMassKg = boneMassKg,
            waterPct = waterPct,
            proteinPct = proteinPct,
            leanBodyMassKg = leanBodyMassKg,
            visceralFatLevel = visceralFatLevel,
            bmrKcal = bmrKcal,
            bodyAge = bodyAge,
            bmi = bmi,
            skeletalMuscleKg = skeletalMuscleKg,
            segmentFatKg = segFat,
            segmentMuscleKg = segMuscle
        )
    }

    fun decodeTlvMessage(tlvBytes: ByteArray): ScaleMessage {
        if (tlvBytes.size < 6) {
            throw WfapException("Truncated scale TLV (${tlvBytes.size} bytes)")
        }
        val buf = ByteBuffer.wrap(tlvBytes).order(ByteOrder.LITTLE_ENDIAN)
        val tag = buf.getU16()
        val length = buf.getU16()
        if ((tag != WfapV2Session.TLV_TAG_SCALE_CMD && tag != WfapV2Session.TLV_TAG_SCALE_RSP) ||
            length != tlvBytes.size - 4
        ) {
            throw WfapException(
                "Expected single tag-0x0016/0x0122 TLV, got tag=0x%04X len=%d (actual=%d)"
                    .format(tag, length, tlvBytes.size - 4)
            )
        }
        val cmd = buf.getU16()
        val body = tlvBytes.copyOfRange(6, tlvBytes.size)
        val rawHex = bytesToHex(tlvBytes)

        return when (cmd) {
            ScaleCommands.CMD_CUR_WEIGHT_DATA_SCL -> {
                if (body.size != LIVE_PREFIX_LEN + BODY_LEN) {
                    throw WfapException("Invalid A824 live record length: ${body.size}")
                }
                val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                val battery = b.getU8()
                val unitWire = b.getU8()
                val uid = ByteArray(16)
                b.get(uid)
                val sex = Sex.fromWire(b.getU8())
                val age = b.getU8()
                val heightCm = b.getU8()
                val athlete = b.getU8()
                val weightOnly = b.getU8()
                val state = b.getU8()
                val m = readBody(b)
                ScaleMessage.Live(
                    cmd = cmd,
                    measurement = LiveMeasurement(
                        batteryPct = battery,
                        displayUnitWire = unitWire,
                        displayUnit = ScaleUnit.fromMeasurementWire(unitWire),
                        userIdHex = bytesToHex(uid),
                        sex = sex,
                        age = age,
                        heightCm = heightCm,
                        athleteFlag = athlete,
                        weightOnlyFlag = weightOnly,
                        measurementState = state,
                        weightKg = m.weightKg,
                        impedances = m.impedances,
                        bodyFatPct = m.bodyFatPct,
                        muscleMassKg = m.muscleMassKg,
                        boneMassKg = m.boneMassKg,
                        waterPct = m.waterPct,
                        proteinPct = m.proteinPct,
                        leanBodyMassKg = m.leanBodyMassKg,
                        visceralFatLevel = m.visceralFatLevel,
                        bmrKcal = m.bmrKcal,
                        bodyAge = m.bodyAge,
                        bmi = m.bmi,
                        skeletalMuscleKg = m.skeletalMuscleKg,
                        segmentFatKg = m.segmentFatKg,
                        segmentMuscleKg = m.segmentMuscleKg,
                        rawTlvHex = rawHex
                    )
                )
            }

            ScaleCommands.CMD_HISTORY_WEIGHT_DATA_SCL -> {
                if (body.isEmpty()) {
                    throw WfapException("Missing history count in A825")
                }
                val count = body[0].toInt() and 0xFF
                val stride = HIST_PREFIX_LEN + BODY_LEN
                if (body.size != 1 + count * stride) {
                    throw WfapException("Invalid A825 history length: ${body.size} for count=$count")
                }
                val b = ByteBuffer.wrap(body, 1, body.size - 1).order(ByteOrder.LITTLE_ENDIAN)
                val records = ArrayList<HistoryMeasurement>(count)
                for (i in 0 until count) {
                    val unixTime = b.int.toLong()
                    val uid = ByteArray(16)
                    b.get(uid)
                    val sex = Sex.fromWire(b.getU8())
                    val age = b.getU8()
                    val heightCm = b.getU8()
                    val athlete = b.getU8()
                    val weightOnly = b.getU8()
                    val m = readBody(b)
                    records.add(
                        HistoryMeasurement(
                            unixTime = unixTime,
                            userIdHex = bytesToHex(uid),
                            sex = sex,
                            age = age,
                            heightCm = heightCm,
                            athleteFlag = athlete,
                            weightOnlyFlag = weightOnly,
                            weightKg = m.weightKg,
                            impedances = m.impedances,
                            bodyFatPct = m.bodyFatPct,
                            muscleMassKg = m.muscleMassKg,
                            boneMassKg = m.boneMassKg,
                            waterPct = m.waterPct,
                            proteinPct = m.proteinPct,
                            leanBodyMassKg = m.leanBodyMassKg,
                            visceralFatLevel = m.visceralFatLevel,
                            bmrKcal = m.bmrKcal,
                            bodyAge = m.bodyAge,
                            bmi = m.bmi,
                            skeletalMuscleKg = m.skeletalMuscleKg,
                            segmentFatKg = m.segmentFatKg,
                            segmentMuscleKg = m.segmentMuscleKg,
                            rawTlvHex = rawHex
                        )
                    )
                }
                ScaleMessage.HistoryBatch(cmd = cmd, records = records)
            }

            ScaleCommands.CMD_TIME -> ScaleMessage.TimeSync(
                cmd = cmd,
                status = if (body.isNotEmpty()) body[0].toInt() and 0xFF else null,
                deviceType = if (body.size >= 2) body[1].toInt() and 0xFF else null,
                algorithmVersion = if (body.size >= 3) body[2].toInt() and 0xFF else null,
                needTimezone = if (body.size >= 4) body[3].toInt() and 0xFF else null
            )

            ScaleCommands.CMD_DEVICE_INFO -> {
                val ver = if (body.size >= 3) {
                    "${body[0].toInt() and 0xFF}.${body[1].toInt() and 0xFF}.${body[2].toInt() and 0xFF}"
                } else {
                    bytesToHex(body)
                }
                ScaleMessage.FirmwareVersion(cmd = cmd, version = ver)
            }

            ScaleCommands.CMD_GET_HARDWARE_VER -> {
                val ver = if (body.size >= 3) {
                    "${body[0].toInt() and 0xFF}.${body[1].toInt() and 0xFF}.${body[2].toInt() and 0xFF}"
                } else {
                    bytesToHex(body)
                }
                ScaleMessage.HardwareVersion(cmd = cmd, version = ver)
            }

            ScaleCommands.CMD_DEV_BIND_STATE -> ScaleMessage.BindState(
                cmd = cmd,
                status = if (body.isNotEmpty()) body[0].toInt() and 0xFF else null,
                color = if (body.size >= 2) body[1].toInt() and 0xFF else null
            )

            ScaleCommands.CMD_DEVICE_USER_LIST_SCL -> ScaleMessage.UserList(
                cmd = cmd,
                users = decodeUserListScl(body)
            )

            in ScaleCommands.COMMON_STATUS_CMDS -> ScaleMessage.Status(
                cmd = cmd,
                status = if (body.isNotEmpty()) body[0].toInt() and 0xFF else null
            )

            else -> ScaleMessage.Unknown(cmd = cmd, rawBody = body)
        }
    }
}
