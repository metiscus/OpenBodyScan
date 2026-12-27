// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.protocol

data class SegmentValues(
    val trunk: Double,
    val leftArm: Double,
    val rightArm: Double,
    val leftLeg: Double,
    val rightLeg: Double
) {
    val hasAnyPositive: Boolean
        get() = trunk > 0.0 || leftArm > 0.0 || rightArm > 0.0 || leftLeg > 0.0 || rightLeg > 0.0

    val hasAllPositive: Boolean
        get() = trunk > 0.0 && leftArm > 0.0 && rightArm > 0.0 && leftLeg > 0.0 && rightLeg > 0.0

    val appendicularSum: Double
        get() = leftArm + rightArm + leftLeg + rightLeg

    companion object {
        val ZERO = SegmentValues(0.0, 0.0, 0.0, 0.0, 0.0)
    }
}

data class ScaleUserProfile(
    val userIdHex: String,
    val weightKg: Double,
    val sex: Sex,
    val age: Int,
    val heightCm: Int,
    val athleteFlag: Int = 0,
    val weightOnlyFlag: Int = 0,
    val impedances: List<Double> = List(10) { 0.0 },
    val targetType: Int = 1,
    val targetCurrentKg: Double = weightKg,
    val targetValueKg: Double = 0.0,
    val iconType: Int = 1,
    val icon: Int = 0,
    val nick: String = "User"
)

data class LiveMeasurement(
    val batteryPct: Int,
    val displayUnitWire: Int,
    val displayUnit: ScaleUnit?,
    val userIdHex: String,
    val sex: Sex,
    val age: Int,
    val heightCm: Int,
    val athleteFlag: Int,
    val weightOnlyFlag: Int,
    val measurementState: Int,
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
    val segmentMuscleKg: SegmentValues,
    val rawTlvHex: String = ""
) {
    val isComplete: Boolean get() = measurementState >= 2
}

data class HistoryMeasurement(
    val unixTime: Long,
    val userIdHex: String,
    val sex: Sex,
    val age: Int,
    val heightCm: Int,
    val athleteFlag: Int,
    val weightOnlyFlag: Int,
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
    val segmentMuscleKg: SegmentValues,
    val rawTlvHex: String = ""
)

sealed interface ScaleMessage {
    val cmd: Int

    data class TimeSync(
        override val cmd: Int = ScaleCommands.CMD_TIME,
        val status: Int?,
        val deviceType: Int? = null,
        val algorithmVersion: Int? = null,
        val needTimezone: Int? = null
    ) : ScaleMessage

    data class FirmwareVersion(
        override val cmd: Int = ScaleCommands.CMD_DEVICE_INFO,
        val version: String
    ) : ScaleMessage

    data class HardwareVersion(
        override val cmd: Int = ScaleCommands.CMD_GET_HARDWARE_VER,
        val version: String
    ) : ScaleMessage

    data class BindState(
        override val cmd: Int = ScaleCommands.CMD_DEV_BIND_STATE,
        val status: Int?,
        val color: Int?
    ) : ScaleMessage

    data class UserList(
        override val cmd: Int = ScaleCommands.CMD_DEVICE_USER_LIST_SCL,
        val users: List<ScaleUserProfile>
    ) : ScaleMessage

    data class Live(
        override val cmd: Int = ScaleCommands.CMD_CUR_WEIGHT_DATA_SCL,
        val measurement: LiveMeasurement
    ) : ScaleMessage

    data class HistoryBatch(
        override val cmd: Int = ScaleCommands.CMD_HISTORY_WEIGHT_DATA_SCL,
        val records: List<HistoryMeasurement>
    ) : ScaleMessage

    data class Status(
        override val cmd: Int,
        val status: Int?
    ) : ScaleMessage

    data class Unknown(
        override val cmd: Int,
        val rawBody: ByteArray
    ) : ScaleMessage
}
