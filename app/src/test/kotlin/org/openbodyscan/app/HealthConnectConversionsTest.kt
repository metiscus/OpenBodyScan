// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app

import org.junit.Assert.assertEquals
import org.junit.Test
import org.openbodyscan.app.health.HealthConnectConversions

class HealthConnectConversionsTest {
    @Test
    fun convertsMassWaterAndBmrAccurately() {
        assertEquals(75400.0, HealthConnectConversions.kgToGrams(75.4), 0.001)
        assertEquals(43732.0, HealthConnectConversions.waterMassGrams(75.4, 58.0), 0.01)
        assertEquals(79.90, HealthConnectConversions.bmrKcalPerDayToWatts(1650), 0.01)
    }

    @Test
    fun buildsDeterministicClientRecordId() {
        assertEquals(
            "obs:weight:u123:1735250000",
            HealthConnectConversions.clientRecordId("weight", "u123", 1735250000L)
        )
        assertEquals(
            "obs:body_fat:anon:1735250000",
            HealthConnectConversions.clientRecordId("body_fat", null, 1735250000L)
        )
    }
}
