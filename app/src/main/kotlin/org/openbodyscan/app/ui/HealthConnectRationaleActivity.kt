// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui

import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Privacy rationale displayed by Android 14+ Health Connect when users tap
 * the privacy policy link on the permission request screen.
 */
class HealthConnectRationaleActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AlertDialog.Builder(this)
            .setTitle("Health Connect & Privacy")
            .setMessage(
                "OpenBodyScan operates 100% offline with zero internet permission, " +
                    "no account, and no cloud telemetry.\n\n" +
                    "When you opt in to Health Connect export in Settings, OpenBodyScan " +
                    "only writes the active user's scale measurements (weight, body fat %, " +
                    "lean body mass, bone mass, body water mass, and BMR) locally to your " +
                    "phone's on-device Health Connect store so other apps you authorize can read them.\n\n" +
                    "OpenBodyScan never reads data from Health Connect and never sends health " +
                    "data over any network."
            )
            .setPositiveButton("Close") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }
}
