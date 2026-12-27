// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.analytics

import org.openbodyscan.core.protocol.ScaleUnit
import org.openbodyscan.core.protocol.SegmentValues
import org.openbodyscan.core.protocol.Sex

enum class Provenance(val code: String, val label: String) {
    SCALE("scale", "Scale"),
    DERIVED_EXACT("derived_exact", "Derived"),
    ESTIMATED_OPEN("estimated_open", "Open Estimate")
}

enum class MetricStatus(val code: String, val label: String) {
    LOW("low", "Low"),
    NORMAL("normal", "Normal"),
    HIGH("high", "High"),
    VERY_HIGH("very_high", "Very High"),
    UNAVAILABLE("unavailable", "—")
}

enum class HeightUnit(val code: String) {
    CM("cm"),
    IN("in");

    companion object {
        fun fromCode(code: String): HeightUnit =
            if (code.equals("in", ignoreCase = true)) IN else CM
    }
}

data class UnitPreferences(
    val weightUnit: ScaleUnit = ScaleUnit.KG,
    val heightUnit: HeightUnit = HeightUnit.CM
)

data class MetricRange(
    val min: Double,
    val max: Double,
    val standard: Double? = null
)

data class MetricValue(
    val value: Double?,
    val unit: String,
    val status: MetricStatus,
    val range: MetricRange?,
    val provenance: Provenance,
    val note: String? = null
)

data class UserAnalyticsProfile(
    val id: String,
    val nickname: String,
    val sex: Sex,
    val birthdateIso: String?, // YYYY-MM-DD
    val heightCm: Int,
    val athleteFlag: Boolean = false
)

data class MeasurementRecord(
    val id: String,
    val userId: String?,
    val measuredAtUnix: Long,
    val timezoneOffsetSec: Int = 0,
    val packetSex: Sex = Sex.MALE,
    val packetAge: Int = 30,
    val packetHeightCm: Int = 170,
    val weightOnlyFlag: Boolean = false,
    val weightKg: Double,
    val impedances: List<Double> = List(10) { 0.0 },
    val bmi: Double? = null,
    val bodyFatPct: Double? = null,
    val muscleMassKg: Double? = null,
    val boneMassKg: Double? = null,
    val waterPct: Double? = null,
    val proteinPct: Double? = null,
    val leanBodyMassKg: Double? = null,
    val visceralFatLevel: Int? = null,
    val bmrKcal: Int? = null,
    val bodyAge: Int? = null,
    val skeletalMuscleKg: Double? = null,
    val segmentFatKg: SegmentValues = SegmentValues.ZERO,
    val segmentMuscleKg: SegmentValues = SegmentValues.ZERO,
    val waistCm: Double? = null,
    val hipCm: Double? = null,
    val provenanceOverride: Provenance? = null
)

enum class BodyType(val code: Int, val label: String) {
    THIN(1, "Thin"),
    LEAN(2, "Lean"),
    HIDDEN_OBESITY(3, "Hidden Obesity"),
    THIN_MUSCULAR(4, "Thin-Muscular"),
    STANDARD(5, "Standard"),
    OVERWEIGHT(6, "Overweight"),
    MUSCULAR(7, "Muscular"),
    HIGH_MUSCLE(8, "High-Muscle"),
    OBESE(9, "Obese")
}

enum class BalanceStatus(val label: String) {
    BALANCED("Balanced"),
    SLIGHT_IMBALANCE("Slight Imbalance"),
    IMBALANCED("Imbalanced"),
    UNAVAILABLE("—")
}

data class SegmentEvaluation(
    val key: String,
    val label: String,
    val massKg: Double,
    val pctOfStandard: Double,
    val status: MetricStatus,
    val normalRangePct: MetricRange,
    val provenance: Provenance
)

data class SymmetryResult(
    val label: String,
    val imbalancePct: Double?,
    val status: BalanceStatus
)

data class ExerciseEstimate(
    val name: String,
    val met: Double,
    val kcal30Min: Double
)

data class TrendPoint(
    val dayIso: String,
    val unixTime: Long,
    val value: Double
)

data class SevenDayTrends(
    val weightKg: List<TrendPoint>,
    val bodyFatPct: List<TrendPoint>,
    val muscleMassKg: List<TrendPoint>
)

data class ImpedanceChannel(
    val index: Int,
    val label: String,
    val ohms: Double
)

data class BodyCompositionReport(
    val engineVersion: String,
    val userName: String,
    val sex: Sex,
    val age: Int,
    val heightCm: Int,
    val measuredAtUnix: Long,
    val timezoneOffsetSec: Int,
    val units: UnitPreferences,
    val hasBiaData: Boolean,
    val coreProvenance: Provenance,
    // Primary composition
    val weightKg: MetricValue,
    val weightStandardKg: Double,
    val fatMassKg: MetricValue,
    val boneMassKg: MetricValue,
    val proteinMassKg: MetricValue,
    val proteinPct: MetricValue,
    val waterMassKg: MetricValue,
    val waterPct: MetricValue,
    val muscleMassKg: MetricValue,
    val muscleMassPct: MetricValue,
    val skeletalMuscleKg: MetricValue,
    val skeletalMusclePct: MetricValue,
    // Control targets
    val targetWeightKg: MetricValue,
    val weightControlKg: MetricValue,
    val fatMassControlKg: MetricValue,
    val muscleMassControlKg: MetricValue,
    // Obesity & metabolic evaluation
    val bmi: MetricValue,
    val bodyFatPct: MetricValue,
    val obesityDegreePct: MetricValue,
    val bodyType: BodyType?,
    val bodyScore: MetricValue,
    val visceralFatLevel: MetricValue,
    val bmrKcal: MetricValue,
    val leanBodyMassKg: MetricValue,
    val subcutaneousFatPct: MetricValue,
    val smi: MetricValue,
    val bodyAge: MetricValue,
    val whr: MetricValue,
    // Segmental & symmetry
    val segmentalFat: List<SegmentEvaluation>,
    val segmentalMuscle: List<SegmentEvaluation>,
    val armSymmetry: SymmetryResult,
    val legSymmetry: SymmetryResult,
    // Diagnostics & lifestyle
    val impedanceChannels: List<ImpedanceChannel>,
    val exerciseEstimates: List<ExerciseEstimate>,
    val trends: SevenDayTrends
)

object UnitConversions {
    const val KG_TO_LB = 2.20462262185
    const val LB_PER_ST = 14.0
    const val IN_TO_CM = 2.54

    fun kgToLb(kg: Double): Double = kg * KG_TO_LB
    fun lbToKg(lb: Double): Double = lb / KG_TO_LB
    fun cmToIn(cm: Double): Double = cm / IN_TO_CM
    fun inToCm(inches: Double): Double = inches * IN_TO_CM

    fun formatWeight(kg: Double, unit: ScaleUnit, signed: Boolean = false): String {
        val sign = if (signed && kg > 0.0) "+" else ""
        return when (unit) {
            ScaleUnit.KG -> "%s%.1f kg".format(sign, kg)
            ScaleUnit.LB -> "%s%.1f lb".format(sign, kgToLb(kg))
            ScaleUnit.ST -> {
                val absLb = kotlin.math.abs(kgToLb(kg))
                val st = (absLb / LB_PER_ST).toInt()
                val remLb = absLb - st * LB_PER_ST
                val neg = if (kg < 0.0) "-" else sign
                "%s%d st %.1f lb".format(neg, st, remLb)
            }
        }
    }

    fun formatHeight(cm: Int, unit: HeightUnit): String = when (unit) {
        HeightUnit.CM -> "$cm cm"
        HeightUnit.IN -> {
            val totalIn = kotlin.math.round(cmToIn(cm.toDouble())).toInt()
            val ft = totalIn / 12
            val inches = totalIn % 12
            "$ft'$inches\""
        }
    }
}
