// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ble

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

object BleDiagnosticLog {
    private const val TAG = "OpenBodyScan"
    private const val MAX_ENTRIES = 250
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val macRegex = Regex("""(?i)\b([0-9a-f]{2}:){5}[0-9a-f]{2}\b""")
    private val uidRegex = Regex("""(?i)\b[0-9a-f]{32}\b""")
    private val weightRegex = Regex("""(?i)\b\d{2,3}\.\d{1,2}\s*(kg|lb)\b""")

    @Synchronized
    fun log(message: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        if (entries.size >= MAX_ENTRIES) entries.removeFirst()
        entries.addLast("[$ts] $message")
        runCatching { Log.d(TAG, redact(message)) }
    }

    @Synchronized
    fun dump(redacted: Boolean = true): String {
        val raw = entries.joinToString("\n")
        return if (redacted) redact(raw) else raw
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    fun redact(text: String): String = text
        .replace(macRegex, "[MAC_REDACTED]")
        .replace(uidRegex, "[UID_REDACTED]")
        .replace(weightRegex, "[WEIGHT_REDACTED]")
}
