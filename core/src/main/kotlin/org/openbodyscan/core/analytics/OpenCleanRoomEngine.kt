// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.analytics

import org.openbodyscan.core.protocol.Sex
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Clean-room open body composition engine ("open-v1.0") implementing SPEC.md §6.
 * Uses only published clinical equations/reference ranges and transparent rubrics.
 */
class OpenCleanRoomEngine : ReportEngine {
    override val engineVersion: String = ENGINE_VERSION

    companion object {
        const val ENGINE_VERSION = "open-v1.0"

        // Display reordering from SPEC.md §6.3
        val IMPEDANCE_DISPLAY_ORDER = listOf(2, 1, 0, 4, 3, 7, 6, 5, 9, 8)
        private val IMPEDANCE_LABELS = listOf(
            "50 kHz Right Arm",
            "50 kHz Left Arm",
            "50 kHz Trunk",
            "50 kHz Right Leg",
            "50 kHz Left Leg",
            "250 kHz Right Arm",
            "250 kHz Left Arm",
            "250 kHz Trunk",
            "250 kHz Right Leg",
            "250 kHz Left Leg"
        )

        private val EXERCISES = listOf(
            "Slow Walking" to 3.5,
            "Brisk Walking" to 5.0,
            "Jogging" to 7.0,
            "Yoga" to 3.0,
            "Cycling" to 6.0,
            "Basketball" to 6.5,
            "Swimming" to 6.0,
            "Stair Climbing" to 4.0,
            "Hiking" to 6.0
        )

        fun round1(value: Double): Double =
            BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).toDouble()

        fun round2(value: Double): Double =
            BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).toDouble()

        fun clamp(value: Double, lo: Double, hi: Double): Double = min(max(value, lo), hi)

        fun reorderImpedances(raw: List<Double>): List<ImpedanceChannel> {
            if (raw.size < 10) return emptyList()
            return IMPEDANCE_DISPLAY_ORDER.mapIndexed { pos, rawIdx ->
                ImpedanceChannel(
                    index = rawIdx,
                    label = IMPEDANCE_LABELS[pos],
                    ohms = round1(raw[rawIdx])
                )
            }
        }
    }

    private data class BodyFatBand(
        val bfMin: Double,
        val bfMax: Double,
        val bfHighMax: Double,
        val idealBf: Double
    )

    private fun bodyFatBand(sex: Sex, age: Int): BodyFatBand = when (sex) {
        Sex.MALE -> when {
            age <= 39 -> BodyFatBand(8.0, 20.0, 25.0, 14.0)
            age <= 59 -> BodyFatBand(11.0, 22.0, 28.0, 16.5)
            else -> BodyFatBand(13.0, 25.0, 30.0, 19.0)
        }
        Sex.FEMALE -> when {
            age <= 39 -> BodyFatBand(21.0, 33.0, 39.0, 27.0)
            age <= 59 -> BodyFatBand(23.0, 34.0, 40.0, 28.5)
            else -> BodyFatBand(24.0, 36.0, 42.0, 30.0)
        }
    }

    private fun resolveAge(measurement: MeasurementRecord, user: UserAnalyticsProfile): Int {
        val bday = user.birthdateIso?.let {
            runCatching { LocalDate.parse(it) }.getOrNull()
        }
        if (bday != null) {
            val offset = ZoneOffset.ofTotalSeconds(measurement.timezoneOffsetSec)
            val mDate = Instant.ofEpochSecond(measurement.measuredAtUnix).atOffset(offset).toLocalDate()
            val years = Period.between(bday, mDate).years
            if (years in 1..120) return years
        }
        return measurement.packetAge.coerceIn(1, 120)
    }

    private fun findValidR50(impedances: List<Double>): Double? {
        if (impedances.size > 4 && impedances[4] in 200.0..1500.0) {
            return impedances[4]
        }
        return impedances.firstOrNull { it in 200.0..1500.0 }
    }

    private fun mifflinBmr(sex: Sex, weightKg: Double, heightCm: Int, age: Int): Double {
        val base = 10.0 * weightKg + 6.25 * heightCm - 5.0 * age
        return if (sex == Sex.MALE) base + 5.0 else base - 161.0
    }

    private fun boneStandard(sex: Sex, weightKg: Double): Double = when (sex) {
        Sex.MALE -> when {
            weightKg < 65.0 -> 2.6
            weightKg <= 95.0 -> 3.1
            else -> 3.6
        }
        Sex.FEMALE -> when {
            weightKg < 50.0 -> 1.9
            weightKg <= 75.0 -> 2.4
            else -> 2.9
        }
    }

    private fun classifyLowNormalHigh(value: Double, min: Double, max: Double): MetricStatus = when {
        value < min -> MetricStatus.LOW
        value <= max -> MetricStatus.NORMAL
        else -> MetricStatus.HIGH
    }

    private fun classifyBmi(bmi: Double): MetricStatus = when {
        bmi < 18.5 -> MetricStatus.LOW
        bmi < 25.0 -> MetricStatus.NORMAL
        bmi < 30.0 -> MetricStatus.HIGH
        else -> MetricStatus.VERY_HIGH
    }

    private fun classifyBodyFat(bf: Double, band: BodyFatBand): MetricStatus = when {
        bf < band.bfMin -> MetricStatus.LOW
        bf <= band.bfMax -> MetricStatus.NORMAL
        bf <= band.bfHighMax -> MetricStatus.HIGH
        else -> MetricStatus.VERY_HIGH
    }

    private fun classifyVisceralFat(level: Int): MetricStatus = when {
        level <= 9 -> MetricStatus.NORMAL
        level <= 14 -> MetricStatus.HIGH
        else -> MetricStatus.VERY_HIGH
    }

    private fun unavailable(unit: String, range: MetricRange? = null): MetricValue =
        MetricValue(null, unit, MetricStatus.UNAVAILABLE, range, Provenance.ESTIMATED_OPEN)

    override fun estimateFallbackBia(
        measurement: MeasurementRecord,
        user: UserAnalyticsProfile
    ): MeasurementRecord {
        if ((measurement.bodyFatPct ?: 0.0) > 0.0 && !measurement.weightOnlyFlag) {
            return measurement
        }
        val r50 = findValidR50(measurement.impedances) ?: return measurement
        val weight = measurement.weightKg
        val heightCm = user.heightCm.coerceIn(50, 250)
        val heightM = heightCm / 100.0
        val sex = user.sex
        val age = resolveAge(measurement, user)
        val band = bodyFatBand(sex, age)
        val idealBmi = if (sex == Sex.MALE) 22.0 else 21.0

        // Sun et al. (2003), Am J Clin Nutr 77:331-340
        val rawFfm = if (sex == Sex.MALE) {
            -10.678 + 0.262 * weight + 0.652 * ((heightCm * heightCm) / r50) + 0.015 * r50
        } else {
            -9.529 + 0.168 * weight + 0.696 * ((heightCm * heightCm) / r50) + 0.016 * r50
        }
        val ffm = clamp(rawFfm, 0.35 * weight, 0.96 * weight)
        val bfPct = clamp(((weight - ffm) / weight) * 100.0, 4.0, 65.0)
        val waterPct = ((0.732 * ffm) / weight) * 100.0
        val boneKg = 0.062 * ffm
        val proteinPct = ((0.206 * ffm) / weight) * 100.0
        val muscleKg = ffm - boneKg
        val smmKg = 0.55 * ffm
        val bmi = weight / (heightM * heightM)
        val bmr = mifflinBmr(sex, weight, heightCm, age).roundToInt()
        val vfal = clamp(
            1.0 + 0.16 * max(0.0, bfPct - if (sex == Sex.MALE) 10.0 else 18.0) +
                0.18 * max(0.0, bmi - 21.0) +
                0.04 * max(0.0, age - 25.0),
            1.0,
            59.0
        ).roundToInt()
        val bodyAge = clamp(
            age + 0.6 * (bmi - idealBmi) + 0.35 * (bfPct - band.idealBf),
            max(12, age - 10).toDouble(),
            min(99, age + 15).toDouble()
        ).roundToInt()

        return measurement.copy(
            weightOnlyFlag = false,
            bmi = round1(bmi),
            bodyFatPct = round1(bfPct),
            leanBodyMassKg = round1(ffm),
            waterPct = round1(waterPct),
            boneMassKg = round1(boneKg),
            proteinPct = round1(proteinPct),
            muscleMassKg = round1(muscleKg),
            skeletalMuscleKg = round1(smmKg),
            bmrKcal = bmr,
            visceralFatLevel = vfal,
            bodyAge = bodyAge,
            provenanceOverride = Provenance.ESTIMATED_OPEN
        )
    }

    override fun buildReport(
        measurement: MeasurementRecord,
        user: UserAnalyticsProfile,
        recentMeasurements: List<MeasurementRecord>,
        units: UnitPreferences
    ): BodyCompositionReport {
        val sex = user.sex
        val heightCm = (if (user.heightCm > 0) user.heightCm else measurement.packetHeightCm).coerceIn(50, 250)
        val heightM = heightCm / 100.0
        val age = resolveAge(measurement, user)
        val weightKg = measurement.weightKg

        val idealBmi = if (sex == Sex.MALE) 22.0 else 21.0
        val weightStd = round1(idealBmi * heightM * heightM)
        val weightMin = round1(18.5 * heightM * heightM)
        val weightMax = round1(24.9 * heightM * heightM)
        val weightRange = MetricRange(weightMin, weightMax, weightStd)

        val bmiVal = round1(
            if ((measurement.bmi ?: 0.0) > 0.0) measurement.bmi!! else weightKg / (heightM * heightM)
        )
        val bmiProv = if ((measurement.bmi ?: 0.0) > 0.0) {
            measurement.provenanceOverride ?: Provenance.SCALE
        } else {
            Provenance.DERIVED_EXACT
        }
        val bmiMetric = MetricValue(bmiVal, "kg/m²", classifyBmi(bmiVal), MetricRange(18.5, 24.9, idealBmi), bmiProv)
        val obesityDegree = round1((weightKg / weightStd) * 100.0)
        val obesityMetric = MetricValue(
            obesityDegree,
            "%",
            classifyLowNormalHigh(obesityDegree, 90.0, 110.0),
            MetricRange(90.0, 110.0, 100.0),
            Provenance.ESTIMATED_OPEN
        )

        val trends = buildSevenDayTrends(measurement, recentMeasurements)
        val exercises = EXERCISES.map { (name, met) ->
            ExerciseEstimate(name, met, round1((weightKg * 30.0 * met * 3.5) / 200.0))
        }
        val impChannels = reorderImpedances(measurement.impedances)

        val coreProv = measurement.provenanceOverride ?: Provenance.SCALE
        val hasBia = (measurement.bodyFatPct ?: 0.0) > 0.0 && !measurement.weightOnlyFlag

        val weightMetric = MetricValue(
            round2(weightKg),
            "kg",
            classifyLowNormalHigh(weightKg, weightMin, weightMax),
            weightRange,
            Provenance.SCALE
        )

        if (!hasBia) {
            return BodyCompositionReport(
                engineVersion = engineVersion,
                userName = user.nickname,
                sex = sex,
                age = age,
                heightCm = heightCm,
                measuredAtUnix = measurement.measuredAtUnix,
                timezoneOffsetSec = measurement.timezoneOffsetSec,
                units = units,
                hasBiaData = false,
                coreProvenance = Provenance.SCALE,
                weightKg = weightMetric,
                weightStandardKg = weightStd,
                fatMassKg = unavailable("kg"),
                boneMassKg = unavailable("kg"),
                proteinMassKg = unavailable("kg"),
                proteinPct = unavailable("%"),
                waterMassKg = unavailable("kg"),
                waterPct = unavailable("%"),
                muscleMassKg = unavailable("kg"),
                muscleMassPct = unavailable("%"),
                skeletalMuscleKg = unavailable("kg"),
                skeletalMusclePct = unavailable("%"),
                targetWeightKg = unavailable("kg"),
                weightControlKg = unavailable("kg"),
                fatMassControlKg = unavailable("kg"),
                muscleMassControlKg = unavailable("kg"),
                bmi = bmiMetric,
                bodyFatPct = unavailable("%"),
                obesityDegreePct = obesityMetric,
                bodyType = null,
                bodyScore = unavailable("pts"),
                visceralFatLevel = unavailable("level"),
                bmrKcal = unavailable("kcal"),
                leanBodyMassKg = unavailable("kg"),
                subcutaneousFatPct = unavailable("%"),
                smi = unavailable("kg/m²"),
                bodyAge = unavailable("yrs"),
                whr = buildWhr(measurement, sex, 0.0, 0, hasBia = false),
                segmentalFat = emptyList(),
                segmentalMuscle = emptyList(),
                armSymmetry = SymmetryResult("Arms", null, BalanceStatus.UNAVAILABLE),
                legSymmetry = SymmetryResult("Legs", null, BalanceStatus.UNAVAILABLE),
                impedanceChannels = impChannels,
                exerciseEstimates = exercises,
                trends = trends
            )
        }

        // Full BIA report
        val band = bodyFatBand(sex, age)
        val bfPct = measurement.bodyFatPct!!
        val waterPctVal = measurement.waterPct ?: 0.0
        val proteinPctVal = measurement.proteinPct ?: 0.0
        val muscleKgVal = measurement.muscleMassKg ?: 0.0
        val boneKgVal = measurement.boneMassKg ?: 0.0
        val lbmKgVal = if ((measurement.leanBodyMassKg ?: 0.0) > 0.0) {
            measurement.leanBodyMassKg!!
        } else {
            weightKg - weightKg * (bfPct / 100.0)
        }
        val vfalVal = measurement.visceralFatLevel ?: 0
        val bmrVal = measurement.bmrKcal ?: mifflinBmr(sex, weightKg, heightCm, age).roundToInt()
        val bodyAgeVal = measurement.bodyAge ?: age

        val (smmKgVal, smmProv) = if ((measurement.skeletalMuscleKg ?: 0.0) > 0.0) {
            measurement.skeletalMuscleKg!! to coreProv
        } else if (measurement.segmentMuscleKg.hasAllPositive) {
            val est = 0.75 * measurement.segmentMuscleKg.appendicularSum + 0.35 * measurement.segmentMuscleKg.trunk
            round1(est) to Provenance.ESTIMATED_OPEN
        } else if (lbmKgVal > 0.0) {
            round1(0.55 * lbmKgVal) to Provenance.ESTIMATED_OPEN
        } else {
            0.0 to Provenance.ESTIMATED_OPEN
        }

        val fatMassVal = round1(weightKg * (bfPct / 100.0))
        val waterMassVal = round1(weightKg * (waterPctVal / 100.0))
        val proteinMassVal = round1(weightKg * (proteinPctVal / 100.0))
        val musclePctVal = round1((muscleKgVal / weightKg) * 100.0)
        val smmPctVal = round1((smmKgVal / weightKg) * 100.0)

        // Ranges
        val fatMassRange = MetricRange(
            round1(weightStd * band.bfMin / 100.0),
            round1(weightStd * band.bfMax / 100.0),
            round1(weightStd * band.idealBf / 100.0)
        )
        val smmStd = round1((if (sex == Sex.MALE) 0.45 else 0.36) * weightStd)
        val smmRange = MetricRange(round1(smmStd * 0.90), round1(smmStd * 1.10), smmStd)
        val muscleRange = if (sex == Sex.MALE) {
            MetricRange(round1(0.72 * weightStd), round1(0.85 * weightStd), round1(0.785 * weightStd))
        } else {
            MetricRange(round1(0.62 * weightStd), round1(0.75 * weightStd), round1(0.685 * weightStd))
        }
        val waterPctRange = if (sex == Sex.MALE) MetricRange(50.0, 65.0) else MetricRange(45.0, 60.0)
        val waterMassRange = MetricRange(
            round1(weightStd * waterPctRange.min / 100.0),
            round1(weightStd * waterPctRange.max / 100.0)
        )
        val proteinPctRange = if (sex == Sex.MALE) MetricRange(16.0, 20.0) else MetricRange(14.0, 18.0)
        val proteinMassRange = MetricRange(
            round1(weightStd * proteinPctRange.min / 100.0),
            round1(weightStd * proteinPctRange.max / 100.0)
        )
        val boneStd = boneStandard(sex, weightKg)
        val boneRange = MetricRange(round1(boneStd * 0.88), round1(boneStd * 1.12), boneStd)
        val bmrStd = mifflinBmr(sex, weightStd, heightCm, age)
        val bmrRange = MetricRange(round1(bmrStd * 0.90), round1(bmrStd * 1.10), round1(bmrStd))
        val subFatRange = if (sex == Sex.MALE) MetricRange(8.6, 16.7) else MetricRange(18.5, 26.7)

        // Subcutaneous fat %
        val viscFrac = if (sex == Sex.MALE) {
            clamp(0.08 + 0.014 * vfalVal, 0.08, 0.35)
        } else {
            clamp(0.06 + 0.012 * vfalVal, 0.06, 0.30)
        }
        val subFatVal = round1(clamp(bfPct * (1.0 - viscFrac), min(2.0, bfPct), bfPct))

        // Control targets
        val idealFatMass = weightStd * (band.idealBf / 100.0)
        val idealFfm = weightStd - idealFatMass
        val fatControl = round1(idealFatMass - fatMassVal)
        val muscleControl = round1(max(0.0, idealFfm - lbmKgVal))
        val targetWeight = round1(lbmKgVal + muscleControl + idealFatMass)
        val weightControl = round1(targetWeight - weightKg)

        // SMI (AWGS / EWGSOP2)
        val smiCutoff = if (sex == Sex.MALE) 7.0 else 5.7
        val smiMetric = if (measurement.segmentMuscleKg.appendicularSum > 0.0) {
            val smiVal = round2(measurement.segmentMuscleKg.appendicularSum / (heightM * heightM))
            MetricValue(
                smiVal,
                "kg/m²",
                if (smiVal < smiCutoff) MetricStatus.LOW else MetricStatus.NORMAL,
                MetricRange(smiCutoff, smiCutoff + 3.0),
                Provenance.DERIVED_EXACT
            )
        } else {
            unavailable("kg/m²", MetricRange(smiCutoff, smiCutoff + 3.0))
        }

        // Segmental evaluations
        val segFatList = buildSegmentalFat(measurement, idealFatMass)
        val segMuscleList = buildSegmentalMuscle(measurement, sex, smmStd)
        val armSym = computeSymmetry("Arms", measurement.segmentMuscleKg.leftArm, measurement.segmentMuscleKg.rightArm)
        val legSym = computeSymmetry("Legs", measurement.segmentMuscleKg.leftLeg, measurement.segmentMuscleKg.rightLeg)

        // Body Type 3x3
        val bfAxis = when {
            bfPct < band.bfMin -> 0
            bfPct <= band.bfMax -> 1
            else -> 2
        }
        val sizeAxis = when {
            bmiVal < 18.5 || smmKgVal < smmRange.min -> 0
            bmiVal >= 25.0 || smmKgVal > smmRange.max -> 2
            else -> 1
        }
        val bodyType = when (sizeAxis to bfAxis) {
            0 to 0 -> BodyType.THIN
            0 to 1 -> BodyType.LEAN
            0 to 2 -> BodyType.HIDDEN_OBESITY
            1 to 0 -> BodyType.THIN_MUSCULAR
            1 to 1 -> BodyType.STANDARD
            1 to 2 -> BodyType.OVERWEIGHT
            2 to 0 -> BodyType.MUSCULAR
            2 to 1 -> BodyType.HIGH_MUSCLE
            else -> BodyType.OBESE
        }

        // Body Score (0-100 rubric, clamped 40..100)
        var score = 100.0
        val bmiDist = when {
            bmiVal < 18.5 -> 18.5 - bmiVal
            bmiVal > 24.9 -> bmiVal - 24.9
            else -> 0.0
        }
        score -= min(20.0, 2.5 * bmiDist)

        val bfDist = when {
            bfPct < band.bfMin -> band.bfMin - bfPct
            bfPct > band.bfMax -> bfPct - band.bfMax
            else -> 0.0
        }
        score -= min(25.0, 2.2 * bfDist)

        if (smmKgVal < smmRange.min) {
            score -= min(25.0, 5.0 * max(0.0, smmRange.min - smmKgVal))
        } else if (smiMetric.value != null && smiMetric.value < smiCutoff) {
            score -= min(25.0, 5.0 * (smiCutoff - smiMetric.value))
        }

        if (vfalVal > 9) {
            score -= min(20.0, 3.0 * (vfalVal - 9))
        }

        val maxImbal = max(armSym.imbalancePct ?: 0.0, legSym.imbalancePct ?: 0.0)
        if (maxImbal > 5.0) {
            score -= min(10.0, 0.8 * (maxImbal - 5.0))
        }

        if (smmKgVal > smmStd && bfPct in band.bfMin..band.bfMax && vfalVal <= 9) {
            score += 3.0
        }
        val bodyScoreInt = clamp(score.roundToInt().toDouble(), 40.0, 100.0).toInt()

        return BodyCompositionReport(
            engineVersion = engineVersion,
            userName = user.nickname,
            sex = sex,
            age = age,
            heightCm = heightCm,
            measuredAtUnix = measurement.measuredAtUnix,
            timezoneOffsetSec = measurement.timezoneOffsetSec,
            units = units,
            hasBiaData = true,
            coreProvenance = coreProv,
            weightKg = weightMetric,
            weightStandardKg = weightStd,
            fatMassKg = MetricValue(fatMassVal, "kg", classifyLowNormalHigh(fatMassVal, fatMassRange.min, fatMassRange.max), fatMassRange, Provenance.DERIVED_EXACT),
            boneMassKg = MetricValue(boneKgVal, "kg", classifyLowNormalHigh(boneKgVal, boneRange.min, boneRange.max), boneRange, coreProv),
            proteinMassKg = MetricValue(proteinMassVal, "kg", classifyLowNormalHigh(proteinMassVal, proteinMassRange.min, proteinMassRange.max), proteinMassRange, Provenance.DERIVED_EXACT),
            proteinPct = MetricValue(proteinPctVal, "%", classifyLowNormalHigh(proteinPctVal, proteinPctRange.min, proteinPctRange.max), proteinPctRange, coreProv),
            waterMassKg = MetricValue(waterMassVal, "kg", classifyLowNormalHigh(waterMassVal, waterMassRange.min, waterMassRange.max), waterMassRange, Provenance.DERIVED_EXACT),
            waterPct = MetricValue(waterPctVal, "%", classifyLowNormalHigh(waterPctVal, waterPctRange.min, waterPctRange.max), waterPctRange, coreProv),
            muscleMassKg = MetricValue(muscleKgVal, "kg", classifyLowNormalHigh(muscleKgVal, muscleRange.min, muscleRange.max), muscleRange, coreProv),
            muscleMassPct = MetricValue(musclePctVal, "%", MetricStatus.NORMAL, null, Provenance.DERIVED_EXACT),
            skeletalMuscleKg = MetricValue(smmKgVal, "kg", classifyLowNormalHigh(smmKgVal, smmRange.min, smmRange.max), smmRange, smmProv),
            skeletalMusclePct = MetricValue(smmPctVal, "%", MetricStatus.NORMAL, null, Provenance.DERIVED_EXACT),
            targetWeightKg = MetricValue(targetWeight, "kg", MetricStatus.NORMAL, null, Provenance.ESTIMATED_OPEN),
            weightControlKg = MetricValue(weightControl, "kg", MetricStatus.NORMAL, null, Provenance.ESTIMATED_OPEN),
            fatMassControlKg = MetricValue(fatControl, "kg", MetricStatus.NORMAL, null, Provenance.ESTIMATED_OPEN),
            muscleMassControlKg = MetricValue(muscleControl, "kg", MetricStatus.NORMAL, null, Provenance.ESTIMATED_OPEN),
            bmi = bmiMetric,
            bodyFatPct = MetricValue(bfPct, "%", classifyBodyFat(bfPct, band), MetricRange(band.bfMin, band.bfMax, band.idealBf), coreProv),
            obesityDegreePct = obesityMetric,
            bodyType = bodyType,
            bodyScore = MetricValue(bodyScoreInt.toDouble(), "pts", if (bodyScoreInt >= 80) MetricStatus.NORMAL else MetricStatus.LOW, MetricRange(80.0, 100.0), Provenance.ESTIMATED_OPEN),
            visceralFatLevel = MetricValue(vfalVal.toDouble(), "level", classifyVisceralFat(vfalVal), MetricRange(1.0, 9.0), coreProv),
            bmrKcal = MetricValue(bmrVal.toDouble(), "kcal", classifyLowNormalHigh(bmrVal.toDouble(), bmrRange.min, bmrRange.max), bmrRange, coreProv),
            leanBodyMassKg = MetricValue(lbmKgVal, "kg", MetricStatus.NORMAL, null, coreProv),
            subcutaneousFatPct = MetricValue(subFatVal, "%", classifyLowNormalHigh(subFatVal, subFatRange.min, subFatRange.max), subFatRange, Provenance.ESTIMATED_OPEN),
            smi = smiMetric,
            bodyAge = MetricValue(bodyAgeVal.toDouble(), "yrs", if (bodyAgeVal <= age) MetricStatus.NORMAL else MetricStatus.HIGH, MetricRange(12.0, age.toDouble()), coreProv),
            whr = buildWhr(measurement, sex, fatMassVal, vfalVal, hasBia = true),
            segmentalFat = segFatList,
            segmentalMuscle = segMuscleList,
            armSymmetry = armSym,
            legSymmetry = legSym,
            impedanceChannels = impChannels,
            exerciseEstimates = exercises,
            trends = trends
        )
    }

    private fun buildWhr(
        measurement: MeasurementRecord,
        sex: Sex,
        fatMassKg: Double,
        vfal: Int,
        hasBia: Boolean
    ): MetricValue {
        val maxNormal = if (sex == Sex.MALE) 0.90 else 0.85
        val range = MetricRange(0.70, maxNormal)
        val waist = measurement.waistCm
        val hip = measurement.hipCm
        if (waist != null && waist > 0.0 && hip != null && hip > 0.0) {
            val exact = round2(waist / hip)
            return MetricValue(
                exact,
                "ratio",
                if (exact <= maxNormal) MetricStatus.NORMAL else MetricStatus.HIGH,
                range,
                Provenance.DERIVED_EXACT
            )
        }
        if (!hasBia) {
            return unavailable("ratio", range)
        }
        val base = if (sex == Sex.MALE) 0.80 else 0.73
        val trunkRatio = measurement.segmentFatKg.trunk / max(fatMassKg, 0.1)
        val est = round2(clamp(base + 0.012 * max(0, vfal - 5) + 0.20 * (trunkRatio - 0.50), 0.65, 1.15))
        return MetricValue(
            est,
            "ratio",
            if (est <= maxNormal) MetricStatus.NORMAL else MetricStatus.HIGH,
            range,
            Provenance.ESTIMATED_OPEN,
            note = "Estimated from trunk fat & visceral fat; enter waist/hip tape measurements for accuracy."
        )
    }

    private fun buildSegmentalFat(measurement: MeasurementRecord, idealFatMass: Double): List<SegmentEvaluation> {
        val s = measurement.segmentFatKg
        if (!s.hasAnyPositive || idealFatMass <= 0.0) return emptyList()
        val entries = listOf(
            Triple("trunk", "Trunk", s.trunk to 0.52),
            Triple("left_arm", "Left Arm", s.leftArm to 0.06),
            Triple("right_arm", "Right Arm", s.rightArm to 0.06),
            Triple("left_leg", "Left Leg", s.leftLeg to 0.18),
            Triple("right_leg", "Right Leg", s.rightLeg to 0.18)
        )
        val range = MetricRange(80.0, 160.0, 100.0)
        return entries.map { (key, label, pair) ->
            val (mass, share) = pair
            val pct = round1((mass / (idealFatMass * share)) * 100.0)
            SegmentEvaluation(
                key = key,
                label = label,
                massKg = mass,
                pctOfStandard = pct,
                status = classifyLowNormalHigh(pct, range.min, range.max),
                normalRangePct = range,
                provenance = Provenance.ESTIMATED_OPEN
            )
        }
    }

    private fun buildSegmentalMuscle(
        measurement: MeasurementRecord,
        sex: Sex,
        smmStd: Double
    ): List<SegmentEvaluation> {
        val s = measurement.segmentMuscleKg
        if (!s.hasAnyPositive || smmStd <= 0.0) return emptyList()
        val armMax = if (sex == Sex.MALE) 120.0 else 115.0
        val entries = if (sex == Sex.MALE) {
            listOf(
                Triple("trunk", "Trunk", Triple(s.trunk, 0.46, MetricRange(90.0, 110.0, 100.0))),
                Triple("left_arm", "Left Arm", Triple(s.leftArm, 0.075, MetricRange(80.0, armMax, 100.0))),
                Triple("right_arm", "Right Arm", Triple(s.rightArm, 0.075, MetricRange(80.0, armMax, 100.0))),
                Triple("left_leg", "Left Leg", Triple(s.leftLeg, 0.195, MetricRange(90.0, 110.0, 100.0))),
                Triple("right_leg", "Right Leg", Triple(s.rightLeg, 0.195, MetricRange(90.0, 110.0, 100.0)))
            )
        } else {
            listOf(
                Triple("trunk", "Trunk", Triple(s.trunk, 0.48, MetricRange(90.0, 110.0, 100.0))),
                Triple("left_arm", "Left Arm", Triple(s.leftArm, 0.065, MetricRange(80.0, armMax, 100.0))),
                Triple("right_arm", "Right Arm", Triple(s.rightArm, 0.065, MetricRange(80.0, armMax, 100.0))),
                Triple("left_leg", "Left Leg", Triple(s.leftLeg, 0.195, MetricRange(90.0, 110.0, 100.0))),
                Triple("right_leg", "Right Leg", Triple(s.rightLeg, 0.195, MetricRange(90.0, 110.0, 100.0)))
            )
        }
        return entries.map { (key, label, triple) ->
            val (mass, share, range) = triple
            val pct = round1((mass / (smmStd * share)) * 100.0)
            SegmentEvaluation(
                key = key,
                label = label,
                massKg = mass,
                pctOfStandard = pct,
                status = classifyLowNormalHigh(pct, range.min, range.max),
                normalRangePct = range,
                provenance = Provenance.ESTIMATED_OPEN
            )
        }
    }

    internal fun computeSymmetry(label: String, leftKg: Double, rightKg: Double): SymmetryResult {
        val sum = leftKg + rightKg
        if (sum <= 0.0) return SymmetryResult(label, null, BalanceStatus.UNAVAILABLE)
        val imbal = round1(abs(leftKg - rightKg) / (sum / 2.0) * 100.0)
        val status = when {
            imbal < 5.0 -> BalanceStatus.BALANCED
            imbal <= 10.0 -> BalanceStatus.SLIGHT_IMBALANCE
            else -> BalanceStatus.IMBALANCED
        }
        return SymmetryResult(label, imbal, status)
    }

    private fun buildSevenDayTrends(
        current: MeasurementRecord,
        recent: List<MeasurementRecord>
    ): SevenDayTrends {
        val all = (recent + current)
            .filter { it.measuredAtUnix <= current.measuredAtUnix }
            .sortedByDescending { it.measuredAtUnix }

        val byDay = LinkedHashMap<String, MutableList<MeasurementRecord>>()
        for (m in all) {
            val offset = ZoneOffset.ofTotalSeconds(m.timezoneOffsetSec)
            val day = Instant.ofEpochSecond(m.measuredAtUnix).atOffset(offset).toLocalDate().toString()
            if (!byDay.containsKey(day) && byDay.size >= 7) break
            byDay.getOrPut(day) { ArrayList() }.add(m)
        }

        val orderedDays = byDay.entries.toList().reversed()
        val weightPts = ArrayList<TrendPoint>()
        val bfPts = ArrayList<TrendPoint>()
        val musclePts = ArrayList<TrendPoint>()

        for ((day, list) in orderedDays) {
            val latest = list.first()
            weightPts.add(TrendPoint(day, latest.measuredAtUnix, latest.weightKg))
            list.firstOrNull { (it.bodyFatPct ?: 0.0) > 0.0 }?.let {
                bfPts.add(TrendPoint(day, it.measuredAtUnix, it.bodyFatPct!!))
            }
            list.firstOrNull { (it.muscleMassKg ?: 0.0) > 0.0 }?.let {
                musclePts.add(TrendPoint(day, it.measuredAtUnix, it.muscleMassKg!!))
            }
        }
        return SevenDayTrends(weightPts, bfPts, musclePts)
    }
}
