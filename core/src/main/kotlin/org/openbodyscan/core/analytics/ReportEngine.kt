// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.analytics

interface ReportEngine {
    val engineVersion: String

    fun estimateFallbackBia(
        measurement: MeasurementRecord,
        user: UserAnalyticsProfile
    ): MeasurementRecord

    fun buildReport(
        measurement: MeasurementRecord,
        user: UserAnalyticsProfile,
        recentMeasurements: List<MeasurementRecord> = emptyList(),
        units: UnitPreferences = UnitPreferences()
    ): BodyCompositionReport
}
