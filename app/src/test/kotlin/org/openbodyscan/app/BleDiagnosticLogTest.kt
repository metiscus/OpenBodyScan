// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleDiagnosticLogTest {
    @Test
    fun redactsMacUserIdAndWeights() {
        val raw = "Connected to AA:BB:CC:DD:EE:FF user=00112233445566778899aabbccddeeff weight=75.4 kg"
        val clean = BleDiagnosticLog.redact(raw)
        assertFalse(clean.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(clean.contains("00112233445566778899aabbccddeeff"))
        assertFalse(clean.contains("75.4 kg"))
        assertTrue(clean.contains("[MAC_REDACTED]"))
        assertTrue(clean.contains("[UID_REDACTED]"))
        assertTrue(clean.contains("[WEIGHT_REDACTED]"))
    }
}
