// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.analytics

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

object ExportFormatter {
    const val CSV_HEADER =
        "iso_time,user_id,weight_kg,weight_lb,bmi,body_fat_pct,muscle_mass_kg,bone_mass_kg," +
            "water_pct,protein_pct,lean_body_mass_kg,visceral_fat_level,bmr_kcal,body_age," +
            "skeletal_muscle_kg,trunk_fat_kg,left_arm_fat_kg,right_arm_fat_kg,left_leg_fat_kg,right_leg_fat_kg," +
            "trunk_muscle_kg,left_arm_muscle_kg,right_arm_muscle_kg,left_leg_muscle_kg,right_leg_muscle_kg," +
            "waist_cm,hip_cm,impedances_ohm"

    fun isoTime(unixSec: Long, offsetSec: Int): String =
        Instant.ofEpochSecond(unixSec)
            .atOffset(ZoneOffset.ofTotalSeconds(offsetSec))
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    fun formatCsv(records: List<MeasurementRecord>): String {
        val sb = StringBuilder()
        sb.appendLine(CSV_HEADER)
        for (r in records) {
            val cols = listOf(
                isoTime(r.measuredAtUnix, r.timezoneOffsetSec),
                r.userId ?: "",
                fmt(r.weightKg),
                fmt(UnitConversions.kgToLb(r.weightKg)),
                fmt(r.bmi),
                fmt(r.bodyFatPct),
                fmt(r.muscleMassKg),
                fmt(r.boneMassKg),
                fmt(r.waterPct),
                fmt(r.proteinPct),
                fmt(r.leanBodyMassKg),
                r.visceralFatLevel?.toString() ?: "",
                r.bmrKcal?.toString() ?: "",
                r.bodyAge?.toString() ?: "",
                fmt(r.skeletalMuscleKg),
                fmt(r.segmentFatKg.trunk),
                fmt(r.segmentFatKg.leftArm),
                fmt(r.segmentFatKg.rightArm),
                fmt(r.segmentFatKg.leftLeg),
                fmt(r.segmentFatKg.rightLeg),
                fmt(r.segmentMuscleKg.trunk),
                fmt(r.segmentMuscleKg.leftArm),
                fmt(r.segmentMuscleKg.rightArm),
                fmt(r.segmentMuscleKg.leftLeg),
                fmt(r.segmentMuscleKg.rightLeg),
                fmt(r.waistCm),
                fmt(r.hipCm),
                "\"${r.impedances.joinToString(";") { "%.1f".format(it) }}\""
            )
            sb.appendLine(cols.joinToString(","))
        }
        return sb.toString()
    }

    fun formatJsonl(records: List<MeasurementRecord>, engineVersion: String = OpenCleanRoomEngine.ENGINE_VERSION): String {
        return records.joinToString("\n") { r ->
            buildString {
                append("{")
                append("\"iso_time\":\"").append(esc(isoTime(r.measuredAtUnix, r.timezoneOffsetSec))).append("\",")
                append("\"measured_at_unix\":").append(r.measuredAtUnix).append(",")
                append("\"user_id\":").append(strOrNull(r.userId)).append(",")
                append("\"weight_kg\":").append(r.weightKg).append(",")
                append("\"weight_lb\":").append(OpenCleanRoomEngine.round2(UnitConversions.kgToLb(r.weightKg))).append(",")
                append("\"bmi\":").append(numOrNull(r.bmi)).append(",")
                append("\"body_fat_pct\":").append(numOrNull(r.bodyFatPct)).append(",")
                append("\"muscle_mass_kg\":").append(numOrNull(r.muscleMassKg)).append(",")
                append("\"bone_mass_kg\":").append(numOrNull(r.boneMassKg)).append(",")
                append("\"water_pct\":").append(numOrNull(r.waterPct)).append(",")
                append("\"protein_pct\":").append(numOrNull(r.proteinPct)).append(",")
                append("\"lean_body_mass_kg\":").append(numOrNull(r.leanBodyMassKg)).append(",")
                append("\"visceral_fat_level\":").append(r.visceralFatLevel ?: "null").append(",")
                append("\"bmr_kcal\":").append(r.bmrKcal ?: "null").append(",")
                append("\"body_age\":").append(r.bodyAge ?: "null").append(",")
                append("\"skeletal_muscle_kg\":").append(numOrNull(r.skeletalMuscleKg)).append(",")
                append("\"impedances\":[").append(r.impedances.joinToString(",") { it.toString() }).append("],")
                append("\"segment_fat_kg\":[")
                    .append("${r.segmentFatKg.trunk},${r.segmentFatKg.leftArm},${r.segmentFatKg.rightArm},${r.segmentFatKg.leftLeg},${r.segmentFatKg.rightLeg}")
                    .append("],")
                append("\"segment_muscle_kg\":[")
                    .append("${r.segmentMuscleKg.trunk},${r.segmentMuscleKg.leftArm},${r.segmentMuscleKg.rightArm},${r.segmentMuscleKg.leftLeg},${r.segmentMuscleKg.rightLeg}")
                    .append("],")
                append("\"waist_cm\":").append(numOrNull(r.waistCm)).append(",")
                append("\"hip_cm\":").append(numOrNull(r.hipCm)).append(",")
                append("\"engine_version\":\"").append(esc(engineVersion)).append("\"")
                append("}")
            }
        } + if (records.isNotEmpty()) "\n" else ""
    }

    private fun fmt(v: Double?): String = if (v == null) "" else "%.2f".format(v)
    private fun numOrNull(v: Double?): String = v?.toString() ?: "null"
    private fun strOrNull(v: String?): String = if (v == null) "null" else "\"${esc(v)}\""
    private fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
}
