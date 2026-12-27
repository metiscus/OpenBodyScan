// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.health

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.HealthPermissions
import android.health.connect.InsertRecordsResponse
import android.health.connect.datatypes.BasalMetabolicRateRecord
import android.health.connect.datatypes.BodyFatRecord
import android.health.connect.datatypes.BodyWaterMassRecord
import android.health.connect.datatypes.BoneMassRecord
import android.health.connect.datatypes.DataOrigin
import android.health.connect.datatypes.Device
import android.health.connect.datatypes.LeanBodyMassRecord
import android.health.connect.datatypes.Metadata
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.WeightRecord
import android.health.connect.datatypes.units.Mass
import android.health.connect.datatypes.units.Percentage
import android.health.connect.datatypes.units.Power
import android.os.Build
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import org.openbodyscan.core.analytics.MeasurementRecord
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

object HealthConnectConversions {
    private const val KCAL_TO_JOULES = 4184.0
    private const val SECONDS_PER_DAY = 86_400.0

    fun kgToGrams(kg: Double): Double = kg * 1000.0

    fun waterMassGrams(weightKg: Double, waterPct: Double): Double =
        weightKg * (waterPct / 100.0) * 1000.0

    fun bmrKcalPerDayToWatts(bmrKcal: Int): Double =
        (bmrKcal * KCAL_TO_JOULES) / SECONDS_PER_DAY

    fun clientRecordId(typeKey: String, userId: String?, measuredAtUnix: Long): String {
        val uid = userId?.takeIf { it.isNotBlank() } ?: "anon"
        return "obs:$typeKey:$uid:$measuredAtUnix"
    }
}

object HealthConnectExporter {
    private const val CHUNK_SIZE = 100

    val isSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    val writePermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Api34Impl.writePermissions
        } else {
            emptyArray()
        }

    fun grantedPermissions(context: Context): Set<String> =
        writePermissions.filterTo(LinkedHashSet()) { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }

    fun hasAnyWritePermission(context: Context): Boolean =
        grantedPermissions(context).isNotEmpty()

    fun buildManagePermissionsIntent(context: Context): Intent? {
        if (!isSupported) return null
        return Api34Impl.buildManagePermissionsIntent(context)
    }

    fun exportMeasurements(
        context: Context,
        measurements: List<MeasurementRecord>,
        deviceModel: String = "WL_SCLBO"
    ): Result<Int> {
        if (!isSupported) {
            return Result.failure(UnsupportedOperationException("Health Connect requires Android 14+"))
        }
        if (measurements.isEmpty()) return Result.success(0)
        return runCatching {
            Api34Impl.exportMeasurements(context, measurements, deviceModel)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private object Api34Impl {
        val writePermissions = arrayOf(
            HealthPermissions.WRITE_WEIGHT,
            HealthPermissions.WRITE_BODY_FAT,
            HealthPermissions.WRITE_LEAN_BODY_MASS,
            HealthPermissions.WRITE_BONE_MASS,
            HealthPermissions.WRITE_BODY_WATER_MASS,
            HealthPermissions.WRITE_BASAL_METABOLIC_RATE
        )

        fun buildManagePermissionsIntent(context: Context): Intent =
            Intent(HealthConnectManager.ACTION_MANAGE_HEALTH_PERMISSIONS).apply {
                putExtra(Intent.EXTRA_PACKAGE_NAME, context.packageName)
            }

        private fun buildMetadata(
            packageName: String,
            device: Device,
            typeKey: String,
            m: MeasurementRecord
        ): Metadata = Metadata.Builder()
            .setDataOrigin(DataOrigin.Builder().setPackageName(packageName).build())
            .setDevice(device)
            .setRecordingMethod(Metadata.RECORDING_METHOD_AUTOMATICALLY_RECORDED)
            .setClientRecordId(HealthConnectConversions.clientRecordId(typeKey, m.userId, m.measuredAtUnix))
            .setClientRecordVersion(1L)
            .build()

        fun exportMeasurements(
            context: Context,
            measurements: List<MeasurementRecord>,
            deviceModel: String
        ): Int {
            val manager = context.getSystemService(HealthConnectManager::class.java)
                ?: error("HealthConnectManager unavailable")
            val granted = writePermissions.filterTo(HashSet()) { perm ->
                ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
            }
            if (granted.isEmpty()) {
                error("No Health Connect write permissions granted")
            }

            val device = Device.Builder()
                .setModel(deviceModel)
                .setType(Device.DEVICE_TYPE_SCALE)
                .build()
            val pkg = context.packageName
            val records = ArrayList<Record>()

            for (m in measurements) {
                val time = Instant.ofEpochSecond(m.measuredAtUnix)
                val zone = ZoneOffset.ofTotalSeconds(m.timezoneOffsetSec)

                if (HealthPermissions.WRITE_WEIGHT in granted && m.weightKg > 0.0) {
                    records.add(
                        WeightRecord.Builder(
                            buildMetadata(pkg, device, "weight", m),
                            time,
                            Mass.fromGrams(HealthConnectConversions.kgToGrams(m.weightKg))
                        ).setZoneOffset(zone).build()
                    )
                }

                val bf = m.bodyFatPct ?: 0.0
                if (HealthPermissions.WRITE_BODY_FAT in granted && bf in 1.0..100.0) {
                    records.add(
                        BodyFatRecord.Builder(
                            buildMetadata(pkg, device, "body_fat", m),
                            time,
                            Percentage.fromValue(bf)
                        ).setZoneOffset(zone).build()
                    )
                }

                val lbm = m.leanBodyMassKg ?: 0.0
                if (HealthPermissions.WRITE_LEAN_BODY_MASS in granted && lbm > 0.0) {
                    records.add(
                        LeanBodyMassRecord.Builder(
                            buildMetadata(pkg, device, "lbm", m),
                            time,
                            Mass.fromGrams(HealthConnectConversions.kgToGrams(lbm))
                        ).setZoneOffset(zone).build()
                    )
                }

                val bone = m.boneMassKg ?: 0.0
                if (HealthPermissions.WRITE_BONE_MASS in granted && bone > 0.0) {
                    records.add(
                        BoneMassRecord.Builder(
                            buildMetadata(pkg, device, "bone", m),
                            time,
                            Mass.fromGrams(HealthConnectConversions.kgToGrams(bone))
                        ).setZoneOffset(zone).build()
                    )
                }

                val waterPct = m.waterPct ?: 0.0
                if (HealthPermissions.WRITE_BODY_WATER_MASS in granted && waterPct in 1.0..100.0 && m.weightKg > 0.0) {
                    records.add(
                        BodyWaterMassRecord.Builder(
                            buildMetadata(pkg, device, "water", m),
                            time,
                            Mass.fromGrams(HealthConnectConversions.waterMassGrams(m.weightKg, waterPct))
                        ).setZoneOffset(zone).build()
                    )
                }

                val bmr = m.bmrKcal ?: 0
                if (HealthPermissions.WRITE_BASAL_METABOLIC_RATE in granted && bmr > 0) {
                    records.add(
                        BasalMetabolicRateRecord.Builder(
                            buildMetadata(pkg, device, "bmr", m),
                            time,
                            Power.fromWatts(HealthConnectConversions.bmrKcalPerDayToWatts(bmr))
                        ).setZoneOffset(zone).build()
                    )
                }
            }

            if (records.isEmpty()) return 0

            var insertedTotal = 0
            for (chunk in records.chunked(CHUNK_SIZE)) {
                val future = CompletableFuture<InsertRecordsResponse>()
                manager.insertRecords(
                    chunk,
                    { r -> r.run() },
                    object : OutcomeReceiver<InsertRecordsResponse, HealthConnectException> {
                        override fun onResult(result: InsertRecordsResponse) {
                            future.complete(result)
                        }

                        override fun onError(error: HealthConnectException) {
                            future.completeExceptionally(error)
                        }
                    }
                )
                future.get(10_000L, TimeUnit.MILLISECONDS)
                insertedTotal += chunk.size
            }
            return insertedTotal
        }
    }
}
