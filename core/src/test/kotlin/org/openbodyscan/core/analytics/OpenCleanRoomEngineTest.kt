// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbodyscan.core.protocol.ScaleUnit
import org.openbodyscan.core.protocol.SegmentValues
import org.openbodyscan.core.protocol.Sex

class OpenCleanRoomEngineTest {
    private val engine = OpenCleanRoomEngine()

    private fun sampleUser(sex: Sex = Sex.MALE, birth: String = "1990-01-01", heightCm: Int = 180) =
        UserAnalyticsProfile("u1", "Test", sex, birth, heightCm)

    private fun fullMeasurement(
        unixTime: Long = 1735250000L,
        weightKg: Double = 75.4,
        bf: Double = 18.5,
        waist: Double? = null,
        hip: Double? = null
    ) = MeasurementRecord(
        id = "m-$unixTime",
        userId = "u1",
        measuredAtUnix = unixTime,
        timezoneOffsetSec = 0,
        weightKg = weightKg,
        impedances = listOf(500.0, 501.0, 502.0, 503.0, 504.0, 505.0, 506.0, 507.0, 508.0, 509.0),
        bmi = 23.3,
        bodyFatPct = bf,
        muscleMassKg = 55.0,
        boneMassKg = 3.2,
        waterPct = 58.0,
        proteinPct = 18.0,
        leanBodyMassKg = 61.5,
        visceralFatLevel = 8,
        bmrKcal = 1650,
        bodyAge = 33,
        skeletalMuscleKg = 32.5,
        segmentFatKg = SegmentValues(7.2, 0.8, 0.8, 2.5, 2.6),
        segmentMuscleKg = SegmentValues(15.0, 2.4, 2.5, 6.2, 6.4),
        waistCm = waist,
        hipCm = hip
    )

    @Test
    fun fullReportIsDeterministicAndHasExpectedProvenance() {
        val m = fullMeasurement()
        val u = sampleUser()
        val r1 = engine.buildReport(m, u)
        val r2 = engine.buildReport(m, u)
        assertEquals(r1, r2)
        assertTrue(r1.hasBiaData)
        assertEquals(Provenance.SCALE, r1.weightKg.provenance)
        assertEquals(Provenance.SCALE, r1.bodyFatPct.provenance)
        assertEquals(Provenance.DERIVED_EXACT, r1.fatMassKg.provenance)
        assertEquals(Provenance.ESTIMATED_OPEN, r1.subcutaneousFatPct.provenance)
        assertEquals(Provenance.ESTIMATED_OPEN, r1.bodyScore.provenance)
        assertEquals(Provenance.ESTIMATED_OPEN, r1.whr.provenance)
        assertNotNull(r1.bodyType)
        assertEquals(9, r1.exerciseEstimates.size)
        assertEquals(5, r1.segmentalFat.size)
        assertEquals(5, r1.segmentalMuscle.size)
        assertTrue(r1.bodyScore.value!! in 40.0..100.0)
        assertEquals(BalanceStatus.BALANCED, r1.armSymmetry.status)
        assertEquals(BalanceStatus.BALANCED, r1.legSymmetry.status)

        // Manual tape WHR switches provenance to DERIVED_EXACT
        val rManual = engine.buildReport(fullMeasurement(waist = 84.0, hip = 96.0), u)
        assertEquals(Provenance.DERIVED_EXACT, rManual.whr.provenance)
        assertEquals(0.88, rManual.whr.value!!, 0.01)
    }

    @Test
    fun weightOnlyReadingOmitsBiaWithoutBogusValues() {
        val wo = MeasurementRecord(
            id = "wo1",
            userId = "u1",
            measuredAtUnix = 1735250000L,
            weightKg = 72.0,
            impedances = List(10) { 0.0 },
            bodyFatPct = 0.0,
            weightOnlyFlag = true
        )
        val report = engine.buildReport(wo, sampleUser())
        assertFalse(report.hasBiaData)
        assertNotNull(report.weightKg.value)
        assertNotNull(report.bmi.value)
        assertNull(report.bodyFatPct.value)
        assertNull(report.bodyScore.value)
        assertNull(report.bodyType)
        assertTrue(report.segmentalFat.isEmpty())
        assertTrue(report.segmentalMuscle.isEmpty())
        assertEquals(BalanceStatus.UNAVAILABLE, report.armSymmetry.status)
    }

    @Test
    fun fallbackBiaRunsOnlyWithValidR50() {
        val u = sampleUser(sex = Sex.FEMALE, birth = "1995-06-15", heightCm = 165)
        val noImp = MeasurementRecord("n1", "u1", 1735250000L, weightKg = 62.0, impedances = List(10) { 0.0 }, bodyFatPct = 0.0)
        assertEquals(noImp, engine.estimateFallbackBia(noImp, u))

        val withImp = noImp.copy(impedances = listOf(0.0, 0.0, 0.0, 0.0, 520.0, 0.0, 0.0, 0.0, 0.0, 0.0))
        val est = engine.estimateFallbackBia(withImp, u)
        assertEquals(Provenance.ESTIMATED_OPEN, est.provenanceOverride)
        assertTrue((est.bodyFatPct ?: 0.0) in 4.0..65.0)
        assertTrue((est.leanBodyMassKg ?: 0.0) > 20.0)
        assertTrue((est.bmrKcal ?: 0) > 800)
    }

    @Test
    fun impedanceOrderSymmetryUnitsAndSexAgeBoundaries() {
        val raw = listOf(0.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0)
        val reordered = OpenCleanRoomEngine.reorderImpedances(raw).map { it.ohms }
        assertEquals(listOf(2.0, 1.0, 0.0, 4.0, 3.0, 7.0, 6.0, 5.0, 9.0, 8.0), reordered)

        assertEquals(BalanceStatus.BALANCED, engine.computeSymmetry("Arms", 2.5, 2.55).status)
        assertEquals(BalanceStatus.SLIGHT_IMBALANCE, engine.computeSymmetry("Arms", 2.5, 2.7).status)
        assertEquals(BalanceStatus.IMBALANCED, engine.computeSymmetry("Arms", 2.0, 2.5).status)

        assertEquals("75.4 kg", UnitConversions.formatWeight(75.4, ScaleUnit.KG))
        assertEquals(166.23, UnitConversions.kgToLb(75.4), 0.02)
        assertEquals(180.0, UnitConversions.inToCm(UnitConversions.cmToIn(180.0)), 0.001)

        // Check sex × age bands (<=39, 40-59, >=60)
        val mYoung = engine.buildReport(fullMeasurement(), sampleUser(Sex.MALE, "1995-01-01"))
        val mMid = engine.buildReport(fullMeasurement(), sampleUser(Sex.MALE, "1975-01-01"))
        val mOld = engine.buildReport(fullMeasurement(), sampleUser(Sex.MALE, "1955-01-01"))
        assertEquals(8.0, mYoung.bodyFatPct.range!!.min, 0.01)
        assertEquals(11.0, mMid.bodyFatPct.range!!.min, 0.01)
        assertEquals(13.0, mOld.bodyFatPct.range!!.min, 0.01)

        val fYoung = engine.buildReport(fullMeasurement(), sampleUser(Sex.FEMALE, "1995-01-01"))
        assertEquals(21.0, fYoung.bodyFatPct.range!!.min, 0.01)
    }

    @Test
    fun sevenDayTrendAggregationAndExports() {
        val base = 1735250000L
        val day = 86_400L
        val records = (0..9).map { d -> fullMeasurement(unixTime = base - d * day, weightKg = 75.0 + d * 0.1) }
        val report = engine.buildReport(records.first(), sampleUser(), records)
        assertEquals(7, report.trends.weightKg.size)
        assertEquals(7, report.trends.bodyFatPct.size)
        assertEquals(7, report.trends.muscleMassKg.size)

        val csv = ExportFormatter.formatCsv(records.take(2))
        assertTrue(csv.startsWith(ExportFormatter.CSV_HEADER))
        assertEquals(3, csv.trim().lines().size)

        val jsonl = ExportFormatter.formatJsonl(records.take(2))
        assertEquals(2, jsonl.trim().lines().size)
        assertTrue(jsonl.contains("\"engine_version\":\"open-v1.0\""))
    }
}
