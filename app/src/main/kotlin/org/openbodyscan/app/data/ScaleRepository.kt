// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.openbodyscan.core.analytics.HeightUnit
import org.openbodyscan.core.analytics.MeasurementRecord
import org.openbodyscan.core.analytics.OpenCleanRoomEngine
import org.openbodyscan.core.analytics.UserAnalyticsProfile
import org.openbodyscan.core.protocol.HistoryMeasurement
import org.openbodyscan.core.protocol.LiveMeasurement
import org.openbodyscan.core.protocol.ScaleUnit
import org.openbodyscan.core.protocol.ScaleUserProfile
import org.openbodyscan.core.protocol.SegmentValues
import org.openbodyscan.core.protocol.Sex
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

data class DeviceEntity(
    val id: String,
    val bleAddress: String,
    val name: String,
    val model: String,
    val serialNumber: String? = null,
    val firmwareVersion: String? = null,
    val hardwareVersion: String? = null,
    val displayUnit: ScaleUnit = ScaleUnit.KG,
    val nonDestructiveHistory: Boolean = true,
    val lastSeenAt: Long? = null
)

data class UserEntity(
    val id: String,
    val deviceId: String?,
    val nickname: String,
    val sex: Sex,
    val birthdate: String,
    val heightCm: Int,
    val athleteFlag: Boolean = false,
    val weightOnlyFlag: Boolean = false,
    val iconId: Int = 0,
    val goalWeightKg: Double? = null,
    val lastWeightKg: Double? = null,
    val lastImpedances: List<Double> = List(10) { 0.0 },
    val heightUnit: HeightUnit = HeightUnit.CM,
    val weightUnit: ScaleUnit = ScaleUnit.KG,
    val isActive: Boolean = false,
    val syncedToScaleAt: Long? = null
) {
    fun toAnalyticsProfile() = UserAnalyticsProfile(
        id = id,
        nickname = nickname,
        sex = sex,
        birthdateIso = birthdate,
        heightCm = heightCm,
        athleteFlag = athleteFlag
    )

    fun toScaleUserProfile(): ScaleUserProfile {
        val age = runCatching {
            Period.between(LocalDate.parse(birthdate), LocalDate.now()).years
        }.getOrDefault(30).coerceIn(1, 120)
        return ScaleUserProfile(
            userIdHex = id,
            weightKg = lastWeightKg ?: 70.0,
            sex = sex,
            age = age,
            heightCm = heightCm,
            athleteFlag = if (athleteFlag) 1 else 0,
            weightOnlyFlag = if (weightOnlyFlag) 1 else 0,
            impedances = lastImpedances,
            targetCurrentKg = lastWeightKg ?: 70.0,
            targetValueKg = goalWeightKg ?: 0.0,
            icon = iconId,
            nick = nickname
        )
    }
}

data class GoalEntity(
    val id: String,
    val userId: String,
    val metricType: String,
    val startValue: Double,
    val targetValue: Double,
    val startAtUnix: Long,
    val targetDateIso: String? = null,
    val status: String = "active"
)

class ScaleRepository(context: Context) {
    private val dbHelper = OpenBodyScanDbHelper(context.applicationContext)
    private val rng = SecureRandom()

    fun generateUserIdHex(): String {
        val bytes = ByteArray(16)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun nowSec(): Long = Instant.now().epochSecond
    private fun currentOffsetSec(): Int = ZoneId.systemDefault().rules.getOffset(Instant.now()).totalSeconds

    // ---- Devices ----

    fun upsertDevice(device: DeviceEntity): DeviceEntity {
        val db = dbHelper.writableDatabase
        val now = nowSec()
        val cv = ContentValues().apply {
            put("id", device.id)
            put("ble_address", device.bleAddress)
            put("name", device.name)
            put("model", device.model)
            put("serial_number", device.serialNumber)
            put("firmware_version", device.firmwareVersion)
            put("hardware_version", device.hardwareVersion)
            put("display_unit", device.displayUnit.code)
            put("non_destructive_history", if (device.nonDestructiveHistory) 1 else 0)
            put("last_seen_at", device.lastSeenAt ?: now)
            put("created_at", now)
        }
        val existing = getDeviceByAddress(device.bleAddress)
        if (existing == null) {
            db.insert("devices", null, cv)
            return device.copy(lastSeenAt = device.lastSeenAt ?: now)
        } else {
            cv.remove("id")
            cv.remove("created_at")
            db.update("devices", cv, "id = ?", arrayOf(existing.id))
            return device.copy(id = existing.id, lastSeenAt = device.lastSeenAt ?: now)
        }
    }

    fun getPrimaryDevice(): DeviceEntity? =
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM devices ORDER BY last_seen_at DESC LIMIT 1",
            null
        ).use { c -> if (c.moveToFirst()) c.toDevice() else null }

    fun getDeviceByAddress(address: String): DeviceEntity? =
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM devices WHERE ble_address = ? LIMIT 1",
            arrayOf(address)
        ).use { c -> if (c.moveToFirst()) c.toDevice() else null }

    fun setNonDestructiveHistory(deviceId: String, enabled: Boolean) {
        val cv = ContentValues().apply { put("non_destructive_history", if (enabled) 1 else 0) }
        dbHelper.writableDatabase.update("devices", cv, "id = ?", arrayOf(deviceId))
    }

    fun setDeviceDisplayUnit(deviceId: String, unit: ScaleUnit) {
        val cv = ContentValues().apply { put("display_unit", unit.code) }
        dbHelper.writableDatabase.update("devices", cv, "id = ?", arrayOf(deviceId))
    }

    // ---- Users ----

    fun getUsers(): List<UserEntity> {
        val out = ArrayList<UserEntity>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM users ORDER BY is_active DESC, created_at ASC",
            null
        ).use { c ->
            while (c.moveToNext()) out.add(c.toUser())
        }
        return out
    }

    fun getActiveUser(): UserEntity? =
        getUsers().firstOrNull { it.isActive } ?: getUsers().firstOrNull()

    fun getUser(userId: String): UserEntity? =
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM users WHERE id = ? LIMIT 1",
            arrayOf(userId)
        ).use { c -> if (c.moveToFirst()) c.toUser() else null }

    fun upsertUser(user: UserEntity) {
        val db = dbHelper.writableDatabase
        val now = nowSec()
        val cv = ContentValues().apply {
            put("id", user.id.lowercase())
            put("device_id", user.deviceId)
            put("nickname", user.nickname)
            put("sex", user.sex.code)
            put("birthdate", user.birthdate)
            put("height_cm", user.heightCm)
            put("athlete_flag", if (user.athleteFlag) 1 else 0)
            put("weight_only_flag", if (user.weightOnlyFlag) 1 else 0)
            put("icon_id", user.iconId)
            put("goal_weight_kg", user.goalWeightKg)
            put("last_weight_kg", user.lastWeightKg)
            put("last_impedances_json", doublesToJson(user.lastImpedances))
            put("height_unit", user.heightUnit.code)
            put("weight_unit", user.weightUnit.code)
            put("is_active", if (user.isActive) 1 else 0)
            put("synced_to_scale_at", user.syncedToScaleAt)
            put("updated_at", now)
        }
        if (getUser(user.id.lowercase()) == null) {
            cv.put("created_at", now)
            db.insert("users", null, cv)
        } else {
            db.update("users", cv, "id = ?", arrayOf(user.id.lowercase()))
        }
        if (user.isActive) setActiveUser(user.id.lowercase())
    }

    fun setActiveUser(userId: String) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val clear = ContentValues().apply { put("is_active", 0) }
            db.update("users", clear, null, null)
            val set = ContentValues().apply { put("is_active", 1) }
            db.update("users", set, "id = ?", arrayOf(userId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteUser(userId: String) {
        dbHelper.writableDatabase.delete("users", "id = ?", arrayOf(userId))
    }

    fun importScaleUsers(deviceId: String, scaleUsers: List<ScaleUserProfile>) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val currentActive = getActiveUser()?.id
            scaleUsers.forEachIndexed { idx, su ->
                val existing = getUser(su.userIdHex)
                val birthYear = (LocalDate.now().year - su.age.coerceIn(1, 120)).coerceIn(1900, LocalDate.now().year)
                val merged = UserEntity(
                    id = su.userIdHex.lowercase(),
                    deviceId = deviceId,
                    nickname = su.nick.ifBlank { "User ${idx + 1}" },
                    sex = su.sex,
                    birthdate = existing?.birthdate ?: "$birthYear-01-01",
                    heightCm = su.heightCm.coerceIn(50, 250),
                    athleteFlag = su.athleteFlag != 0,
                    weightOnlyFlag = su.weightOnlyFlag != 0,
                    iconId = su.icon,
                    goalWeightKg = if (su.targetValueKg > 0.0) su.targetValueKg else existing?.goalWeightKg,
                    lastWeightKg = if (su.weightKg > 0.0) su.weightKg else existing?.lastWeightKg,
                    lastImpedances = if (su.impedances.any { it > 0.0 }) su.impedances else existing?.lastImpedances ?: List(10) { 0.0 },
                    heightUnit = existing?.heightUnit ?: getPreferredHeightUnit(),
                    weightUnit = existing?.weightUnit ?: getPreferredWeightUnit(),
                    isActive = if (currentActive != null) currentActive == su.userIdHex.lowercase() else idx == 0,
                    syncedToScaleAt = nowSec()
                )
                upsertUser(merged)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- Measurements ----

    /**
     * Durably commits a batch of 0xA825 history measurements in ONE SQLite transaction.
     * Deduplication is enforced by idx_measurements_dedup.
     */
    fun commitHistoryBatch(deviceId: String, records: List<HistoryMeasurement>): Int {
        if (records.isEmpty()) return 0
        val knownUsers = getUsers().map { it.id }.toSet()
        val db = dbHelper.writableDatabase
        var inserted = 0
        val tz = currentOffsetSec()
        val now = nowSec()
        db.beginTransaction()
        try {
            for (r in records) {
                val uid = r.userIdHex.lowercase()
                val matched = uid in knownUsers
                val cv = ContentValues().apply {
                    put("id", UUID.randomUUID().toString())
                    put("device_id", deviceId)
                    put("user_id", if (matched) uid else null)
                    put("source_cmd", "history")
                    put("measured_at_unix", r.unixTime)
                    put("timezone_offset_sec", tz)
                    put("is_guest", 0)
                    put("is_claimed", if (matched) 1 else 0)
                    put("weight_kg", r.weightKg)
                    put("impedances_json", doublesToJson(r.impedances))
                    put("bmi", r.bmi)
                    put("body_fat_pct", r.bodyFatPct)
                    put("muscle_mass_kg", r.muscleMassKg)
                    put("bone_mass_kg", r.boneMassKg)
                    put("water_pct", r.waterPct)
                    put("protein_pct", r.proteinPct)
                    put("lean_body_mass_kg", r.leanBodyMassKg)
                    put("visceral_fat_level", r.visceralFatLevel)
                    put("bmr_kcal", r.bmrKcal)
                    put("body_age", r.bodyAge)
                    put("skeletal_muscle_kg", r.skeletalMuscleKg)
                    put("trunk_fat_kg", r.segmentFatKg.trunk)
                    put("left_arm_fat_kg", r.segmentFatKg.leftArm)
                    put("right_arm_fat_kg", r.segmentFatKg.rightArm)
                    put("left_leg_fat_kg", r.segmentFatKg.leftLeg)
                    put("right_leg_fat_kg", r.segmentFatKg.rightLeg)
                    put("trunk_muscle_kg", r.segmentMuscleKg.trunk)
                    put("left_arm_muscle_kg", r.segmentMuscleKg.leftArm)
                    put("right_arm_muscle_kg", r.segmentMuscleKg.rightArm)
                    put("left_leg_muscle_kg", r.segmentMuscleKg.leftLeg)
                    put("right_leg_muscle_kg", r.segmentMuscleKg.rightLeg)
                    put("raw_tlv_hex", r.rawTlvHex)
                    put("engine_version", OpenCleanRoomEngine.ENGINE_VERSION)
                    put("created_at", now)
                }
                val rowId = db.insertWithOnConflict("measurements", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId != -1L) inserted++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return inserted
    }

    fun saveLiveMeasurement(
        deviceId: String,
        m: LiveMeasurement,
        targetUserId: String?,
        isGuest: Boolean
    ): MeasurementRecord {
        val id = UUID.randomUUID().toString()
        val now = nowSec()
        val tz = currentOffsetSec()
        val effectiveUserId = if (isGuest) null else targetUserId?.lowercase()
        val cv = ContentValues().apply {
            put("id", id)
            put("device_id", deviceId)
            put("user_id", effectiveUserId)
            put("source_cmd", "live")
            put("measured_at_unix", now)
            put("timezone_offset_sec", tz)
            put("battery_pct", m.batteryPct)
            put("is_guest", if (isGuest) 1 else 0)
            put("is_claimed", if (effectiveUserId != null) 1 else 0)
            put("weight_kg", m.weightKg)
            put("impedances_json", doublesToJson(m.impedances))
            put("bmi", m.bmi)
            put("body_fat_pct", m.bodyFatPct)
            put("muscle_mass_kg", m.muscleMassKg)
            put("bone_mass_kg", m.boneMassKg)
            put("water_pct", m.waterPct)
            put("protein_pct", m.proteinPct)
            put("lean_body_mass_kg", m.leanBodyMassKg)
            put("visceral_fat_level", m.visceralFatLevel)
            put("bmr_kcal", m.bmrKcal)
            put("body_age", m.bodyAge)
            put("skeletal_muscle_kg", m.skeletalMuscleKg)
            put("trunk_fat_kg", m.segmentFatKg.trunk)
            put("left_arm_fat_kg", m.segmentFatKg.leftArm)
            put("right_arm_fat_kg", m.segmentFatKg.rightArm)
            put("left_leg_fat_kg", m.segmentFatKg.leftLeg)
            put("right_leg_fat_kg", m.segmentFatKg.rightLeg)
            put("trunk_muscle_kg", m.segmentMuscleKg.trunk)
            put("left_arm_muscle_kg", m.segmentMuscleKg.leftArm)
            put("right_arm_muscle_kg", m.segmentMuscleKg.rightArm)
            put("left_leg_muscle_kg", m.segmentMuscleKg.leftLeg)
            put("right_leg_muscle_kg", m.segmentMuscleKg.rightLeg)
            put("raw_tlv_hex", m.rawTlvHex)
            put("engine_version", OpenCleanRoomEngine.ENGINE_VERSION)
            put("created_at", now)
        }
        if (!isGuest) {
            dbHelper.writableDatabase.insertWithOnConflict("measurements", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            if (effectiveUserId != null) {
                val ucv = ContentValues().apply {
                    put("last_weight_kg", m.weightKg)
                    if (m.impedances.any { it > 0.0 }) {
                        put("last_impedances_json", doublesToJson(m.impedances))
                    }
                    put("updated_at", now)
                }
                dbHelper.writableDatabase.update("users", ucv, "id = ?", arrayOf(effectiveUserId))
            }
        }
        return MeasurementRecord(
            id = id,
            userId = effectiveUserId,
            measuredAtUnix = now,
            timezoneOffsetSec = tz,
            packetSex = m.sex,
            packetAge = m.age,
            packetHeightCm = m.heightCm,
            weightOnlyFlag = m.weightOnlyFlag != 0,
            weightKg = m.weightKg,
            impedances = m.impedances,
            bmi = m.bmi,
            bodyFatPct = m.bodyFatPct,
            muscleMassKg = m.muscleMassKg,
            boneMassKg = m.boneMassKg,
            waterPct = m.waterPct,
            proteinPct = m.proteinPct,
            leanBodyMassKg = m.leanBodyMassKg,
            visceralFatLevel = m.visceralFatLevel,
            bmrKcal = m.bmrKcal,
            bodyAge = m.bodyAge,
            skeletalMuscleKg = m.skeletalMuscleKg,
            segmentFatKg = m.segmentFatKg,
            segmentMuscleKg = m.segmentMuscleKg
        )
    }

    fun getMeasurementsForUser(userId: String): List<MeasurementRecord> {
        val out = ArrayList<MeasurementRecord>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM measurements WHERE user_id = ? AND is_guest = 0 ORDER BY measured_at_unix DESC",
            arrayOf(userId)
        ).use { c ->
            while (c.moveToNext()) out.add(c.toMeasurement())
        }
        return out
    }

    fun getMeasurementById(id: String): MeasurementRecord? =
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM measurements WHERE id = ? LIMIT 1",
            arrayOf(id)
        ).use { c -> if (c.moveToFirst()) c.toMeasurement() else null }

    fun getUnassignedMeasurements(): List<MeasurementRecord> {
        val out = ArrayList<MeasurementRecord>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM measurements WHERE (user_id IS NULL OR is_claimed = 0) AND is_guest = 0 ORDER BY measured_at_unix DESC",
            null
        ).use { c ->
            while (c.moveToNext()) out.add(c.toMeasurement())
        }
        return out
    }

    fun claimMeasurement(measurementId: String, user: UserEntity, engine: OpenCleanRoomEngine): Boolean {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val meta = db.rawQuery(
                "SELECT device_id, measured_at_unix, weight_kg FROM measurements WHERE id = ? LIMIT 1",
                arrayOf(measurementId)
            ).use { c ->
                if (!c.moveToFirst()) null else Triple(c.getString(0), c.getLong(1), c.getDouble(2))
            } ?: return false

            val (deviceId, measuredAt, weightKg) = meta
            val duplicateExists = db.rawQuery(
                "SELECT 1 FROM measurements WHERE id != ? AND device_id = ? AND user_id = ? AND measured_at_unix = ? AND weight_kg = ? LIMIT 1",
                arrayOf(measurementId, deviceId, user.id, measuredAt.toString(), weightKg.toString())
            ).use { c -> c.moveToFirst() }

            if (duplicateExists) {
                db.delete("measurements", "id = ?", arrayOf(measurementId))
                db.setTransactionSuccessful()
                return false
            }

            val m = getMeasurementById(measurementId) ?: return false
            val calc = engine.estimateFallbackBia(m, user.toAnalyticsProfile())
            val cv = ContentValues().apply {
                put("user_id", user.id)
                put("is_claimed", 1)
                put("bmi", calc.bmi)
                put("body_fat_pct", calc.bodyFatPct)
                put("muscle_mass_kg", calc.muscleMassKg)
                put("bone_mass_kg", calc.boneMassKg)
                put("water_pct", calc.waterPct)
                put("protein_pct", calc.proteinPct)
                put("lean_body_mass_kg", calc.leanBodyMassKg)
                put("visceral_fat_level", calc.visceralFatLevel)
                put("bmr_kcal", calc.bmrKcal)
                put("body_age", calc.bodyAge)
                put("skeletal_muscle_kg", calc.skeletalMuscleKg)
            }
            db.update("measurements", cv, "id = ?", arrayOf(measurementId))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun updateTapeMeasurements(measurementId: String, waistCm: Double?, hipCm: Double?) {
        val cv = ContentValues().apply {
            put("waist_cm", waistCm)
            put("hip_cm", hipCm)
        }
        dbHelper.writableDatabase.update("measurements", cv, "id = ?", arrayOf(measurementId))
    }

    fun deleteMeasurement(measurementId: String) {
        dbHelper.writableDatabase.delete("measurements", "id = ?", arrayOf(measurementId))
    }

    // ---- Goals ----

    fun getActiveGoal(userId: String, metricType: String = "weight"): GoalEntity? =
        dbHelper.readableDatabase.rawQuery(
            "SELECT * FROM goals WHERE user_id = ? AND metric_type = ? AND status = 'active' ORDER BY start_at_unix DESC LIMIT 1",
            arrayOf(userId, metricType)
        ).use { c -> if (c.moveToFirst()) c.toGoal() else null }

    fun setWeightGoal(userId: String, currentKg: Double, targetKg: Double) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val archive = ContentValues().apply { put("status", "archived") }
            db.update("goals", archive, "user_id = ? AND metric_type = 'weight' AND status = 'active'", arrayOf(userId))
            val cv = ContentValues().apply {
                put("id", UUID.randomUUID().toString())
                put("user_id", userId)
                put("metric_type", "weight")
                put("start_value", currentKg)
                put("target_value", targetKg)
                put("start_at_unix", nowSec())
                put("status", "active")
            }
            db.insert("goals", null, cv)
            val ucv = ContentValues().apply { put("goal_weight_kg", targetKg); put("updated_at", nowSec()) }
            db.update("users", ucv, "id = ?", arrayOf(userId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- App Settings ----

    private fun isImperialLocale(): Boolean =
        Locale.getDefault().country.uppercase(Locale.US) in setOf("US", "LR", "MM")

    fun getPreferredWeightUnit(): ScaleUnit {
        val saved = dbHelper.readableDatabase.rawQuery(
            "SELECT value_json FROM app_settings WHERE key = ? LIMIT 1",
            arrayOf("weight_unit")
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
        return saved?.let { runCatching { ScaleUnit.fromCode(it) }.getOrNull() }
            ?: if (isImperialLocale()) ScaleUnit.LB else ScaleUnit.KG
    }

    fun setPreferredWeightUnit(unit: ScaleUnit) {
        val db = dbHelper.writableDatabase
        val now = nowSec()
        db.beginTransaction()
        try {
            val scv = ContentValues().apply {
                put("key", "weight_unit")
                put("value_json", unit.code)
                put("updated_at", now)
            }
            db.insertWithOnConflict("app_settings", null, scv, SQLiteDatabase.CONFLICT_REPLACE)
            val dcv = ContentValues().apply { put("display_unit", unit.code) }
            db.update("devices", dcv, null, null)
            val ucv = ContentValues().apply { put("weight_unit", unit.code); put("updated_at", now) }
            db.update("users", ucv, null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getPreferredHeightUnit(): HeightUnit {
        val saved = dbHelper.readableDatabase.rawQuery(
            "SELECT value_json FROM app_settings WHERE key = ? LIMIT 1",
            arrayOf("height_unit")
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
        return saved?.let { HeightUnit.fromCode(it) }
            ?: if (isImperialLocale()) HeightUnit.IN else HeightUnit.CM
    }

    fun setPreferredHeightUnit(unit: HeightUnit) {
        val db = dbHelper.writableDatabase
        val now = nowSec()
        db.beginTransaction()
        try {
            val scv = ContentValues().apply {
                put("key", "height_unit")
                put("value_json", unit.code)
                put("updated_at", now)
            }
            db.insertWithOnConflict("app_settings", null, scv, SQLiteDatabase.CONFLICT_REPLACE)
            val ucv = ContentValues().apply { put("height_unit", unit.code); put("updated_at", now) }
            db.update("users", ucv, null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun isHealthConnectEnabled(): Boolean =
        dbHelper.readableDatabase.rawQuery(
            "SELECT value_json FROM app_settings WHERE key = ? LIMIT 1",
            arrayOf("health_connect_enabled")
        ).use { c -> if (c.moveToFirst()) c.getString(0) == "true" else false }

    fun setHealthConnectEnabled(enabled: Boolean) {
        val cv = ContentValues().apply {
            put("key", "health_connect_enabled")
            put("value_json", if (enabled) "true" else "false")
            put("updated_at", nowSec())
        }
        dbHelper.writableDatabase.insertWithOnConflict("app_settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ---- Backup & Restore ----

    fun exportBackupJson(): String {
        val root = JSONObject()
        root.put("schema_version", 1)
        root.put("exported_at", nowSec())
        root.put("devices", dumpTable("devices"))
        root.put("users", dumpTable("users"))
        root.put("measurements", dumpTable("measurements"))
        root.put("goals", dumpTable("goals"))
        return root.toString(2)
    }

    fun restoreBackupJson(json: String): Int {
        val root = JSONObject(json)
        val db = dbHelper.writableDatabase
        var restored = 0
        db.beginTransaction()
        try {
            restored += restoreTable(db, "devices", root.optJSONArray("devices"))
            restored += restoreTable(db, "users", root.optJSONArray("users"))
            restored += restoreTable(db, "measurements", root.optJSONArray("measurements"))
            restored += restoreTable(db, "goals", root.optJSONArray("goals"))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return restored
    }

    private fun dumpTable(table: String): JSONArray {
        val arr = JSONArray()
        dbHelper.readableDatabase.rawQuery("SELECT * FROM $table", null).use { c ->
            while (c.moveToNext()) {
                val obj = JSONObject()
                for (i in 0 until c.columnCount) {
                    val name = c.getColumnName(i)
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> obj.put(name, JSONObject.NULL)
                        Cursor.FIELD_TYPE_INTEGER -> obj.put(name, c.getLong(i))
                        Cursor.FIELD_TYPE_FLOAT -> obj.put(name, c.getDouble(i))
                        Cursor.FIELD_TYPE_STRING -> obj.put(name, c.getString(i))
                    }
                }
                arr.put(obj)
            }
        }
        return arr
    }

    private fun restoreTable(db: SQLiteDatabase, table: String, arr: JSONArray?): Int {
        if (arr == null) return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val cv = ContentValues()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (obj.isNull(k)) {
                    cv.putNull(k)
                } else {
                    when (val v = obj.get(k)) {
                        is Int -> cv.put(k, v)
                        is Long -> cv.put(k, v)
                        is Double -> cv.put(k, v)
                        is Boolean -> cv.put(k, if (v) 1 else 0)
                        else -> cv.put(k, v.toString())
                    }
                }
            }
            if (db.insertWithOnConflict(table, null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
                count++
            }
        }
        return count
    }

    private fun doublesToJson(values: List<Double>): String =
        JSONArray(values).toString()

    private fun jsonToDoubles(raw: String?): List<Double> {
        if (raw.isNullOrBlank()) return List(10) { 0.0 }
        return runCatching {
            val arr = JSONArray(raw)
            List(10) { i -> if (i < arr.length()) arr.optDouble(i, 0.0) else 0.0 }
        }.getOrDefault(List(10) { 0.0 })
    }

    private fun Cursor.strOrNull(col: String): String? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getString(idx)
    }

    private fun Cursor.dblOrNull(col: String): Double? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getDouble(idx)
    }

    private fun Cursor.intOrNull(col: String): Int? {
        val idx = getColumnIndexOrThrow(col)
        return if (isNull(idx)) null else getInt(idx)
    }

    private fun Cursor.toDevice() = DeviceEntity(
        id = getString(getColumnIndexOrThrow("id")),
        bleAddress = getString(getColumnIndexOrThrow("ble_address")),
        name = getString(getColumnIndexOrThrow("name")),
        model = getString(getColumnIndexOrThrow("model")),
        serialNumber = strOrNull("serial_number"),
        firmwareVersion = strOrNull("firmware_version"),
        hardwareVersion = strOrNull("hardware_version"),
        displayUnit = ScaleUnit.fromCode(getString(getColumnIndexOrThrow("display_unit"))),
        nonDestructiveHistory = getInt(getColumnIndexOrThrow("non_destructive_history")) != 0,
        lastSeenAt = if (isNull(getColumnIndexOrThrow("last_seen_at"))) null else getLong(getColumnIndexOrThrow("last_seen_at"))
    )

    private fun Cursor.toUser() = UserEntity(
        id = getString(getColumnIndexOrThrow("id")),
        deviceId = strOrNull("device_id"),
        nickname = getString(getColumnIndexOrThrow("nickname")),
        sex = Sex.fromCode(getString(getColumnIndexOrThrow("sex"))),
        birthdate = getString(getColumnIndexOrThrow("birthdate")),
        heightCm = getInt(getColumnIndexOrThrow("height_cm")),
        athleteFlag = getInt(getColumnIndexOrThrow("athlete_flag")) != 0,
        weightOnlyFlag = getInt(getColumnIndexOrThrow("weight_only_flag")) != 0,
        iconId = getInt(getColumnIndexOrThrow("icon_id")),
        goalWeightKg = dblOrNull("goal_weight_kg"),
        lastWeightKg = dblOrNull("last_weight_kg"),
        lastImpedances = jsonToDoubles(strOrNull("last_impedances_json")),
        heightUnit = HeightUnit.fromCode(getString(getColumnIndexOrThrow("height_unit"))),
        weightUnit = ScaleUnit.fromCode(getString(getColumnIndexOrThrow("weight_unit"))),
        isActive = getInt(getColumnIndexOrThrow("is_active")) != 0,
        syncedToScaleAt = if (isNull(getColumnIndexOrThrow("synced_to_scale_at"))) null else getLong(getColumnIndexOrThrow("synced_to_scale_at"))
    )

    private fun Cursor.toMeasurement() = MeasurementRecord(
        id = getString(getColumnIndexOrThrow("id")),
        userId = strOrNull("user_id"),
        measuredAtUnix = getLong(getColumnIndexOrThrow("measured_at_unix")),
        timezoneOffsetSec = getInt(getColumnIndexOrThrow("timezone_offset_sec")),
        weightKg = getDouble(getColumnIndexOrThrow("weight_kg")),
        impedances = jsonToDoubles(strOrNull("impedances_json")),
        bmi = dblOrNull("bmi"),
        bodyFatPct = dblOrNull("body_fat_pct"),
        muscleMassKg = dblOrNull("muscle_mass_kg"),
        boneMassKg = dblOrNull("bone_mass_kg"),
        waterPct = dblOrNull("water_pct"),
        proteinPct = dblOrNull("protein_pct"),
        leanBodyMassKg = dblOrNull("lean_body_mass_kg"),
        visceralFatLevel = intOrNull("visceral_fat_level"),
        bmrKcal = intOrNull("bmr_kcal"),
        bodyAge = intOrNull("body_age"),
        skeletalMuscleKg = dblOrNull("skeletal_muscle_kg"),
        segmentFatKg = SegmentValues(
            trunk = dblOrNull("trunk_fat_kg") ?: 0.0,
            leftArm = dblOrNull("left_arm_fat_kg") ?: 0.0,
            rightArm = dblOrNull("right_arm_fat_kg") ?: 0.0,
            leftLeg = dblOrNull("left_leg_fat_kg") ?: 0.0,
            rightLeg = dblOrNull("right_leg_fat_kg") ?: 0.0
        ),
        segmentMuscleKg = SegmentValues(
            trunk = dblOrNull("trunk_muscle_kg") ?: 0.0,
            leftArm = dblOrNull("left_arm_muscle_kg") ?: 0.0,
            rightArm = dblOrNull("right_arm_muscle_kg") ?: 0.0,
            leftLeg = dblOrNull("left_leg_muscle_kg") ?: 0.0,
            rightLeg = dblOrNull("right_leg_muscle_kg") ?: 0.0
        ),
        waistCm = dblOrNull("waist_cm"),
        hipCm = dblOrNull("hip_cm")
    )

    private fun Cursor.toGoal() = GoalEntity(
        id = getString(getColumnIndexOrThrow("id")),
        userId = getString(getColumnIndexOrThrow("user_id")),
        metricType = getString(getColumnIndexOrThrow("metric_type")),
        startValue = getDouble(getColumnIndexOrThrow("start_value")),
        targetValue = getDouble(getColumnIndexOrThrow("target_value")),
        startAtUnix = getLong(getColumnIndexOrThrow("start_at_unix")),
        targetDateIso = strOrNull("target_date_iso"),
        status = getString(getColumnIndexOrThrow("status"))
    )
}
