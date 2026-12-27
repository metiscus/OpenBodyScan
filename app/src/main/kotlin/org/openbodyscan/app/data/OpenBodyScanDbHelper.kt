// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class OpenBodyScanDbHelper(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "openbodyscan.db"
        const val DB_VERSION = 1
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE devices (
                id                      TEXT PRIMARY KEY,
                ble_address             TEXT NOT NULL UNIQUE,
                name                    TEXT NOT NULL,
                model                   TEXT NOT NULL,
                serial_number           TEXT,
                firmware_version        TEXT,
                hardware_version        TEXT,
                display_unit            TEXT NOT NULL DEFAULT 'kg' CHECK (display_unit IN ('kg','lb','st')),
                non_destructive_history INTEGER NOT NULL DEFAULT 1,
                last_seen_at            INTEGER,
                created_at              INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE users (
                id                  TEXT PRIMARY KEY,
                device_id           TEXT REFERENCES devices(id) ON DELETE SET NULL,
                nickname            TEXT NOT NULL,
                sex                 TEXT NOT NULL CHECK (sex IN ('male','female')),
                birthdate           TEXT NOT NULL,
                height_cm           INTEGER NOT NULL CHECK (height_cm BETWEEN 50 AND 250),
                athlete_flag        INTEGER NOT NULL DEFAULT 0 CHECK (athlete_flag IN (0,1)),
                weight_only_flag    INTEGER NOT NULL DEFAULT 0 CHECK (weight_only_flag IN (0,1)),
                icon_id             INTEGER NOT NULL DEFAULT 0 CHECK (icon_id BETWEEN 0 AND 255),
                goal_weight_kg      REAL,
                last_weight_kg      REAL,
                last_impedances_json TEXT,
                height_unit         TEXT NOT NULL DEFAULT 'cm' CHECK (height_unit IN ('cm','in')),
                weight_unit         TEXT NOT NULL DEFAULT 'kg' CHECK (weight_unit IN ('kg','lb','st')),
                is_active           INTEGER NOT NULL DEFAULT 0,
                synced_to_scale_at  INTEGER,
                created_at          INTEGER NOT NULL,
                updated_at          INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE measurements (
                id                      TEXT PRIMARY KEY,
                device_id               TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
                user_id                 TEXT REFERENCES users(id) ON DELETE SET NULL,
                source_cmd              TEXT NOT NULL CHECK (source_cmd IN ('live','history','manual')),
                measured_at_unix        INTEGER NOT NULL,
                timezone_offset_sec     INTEGER NOT NULL DEFAULT 0,
                battery_pct             INTEGER,
                is_guest                INTEGER NOT NULL DEFAULT 0,
                is_claimed              INTEGER NOT NULL DEFAULT 1,
                weight_kg               REAL NOT NULL,
                impedances_json         TEXT NOT NULL,
                bmi                     REAL,
                body_fat_pct            REAL,
                muscle_mass_kg          REAL,
                bone_mass_kg            REAL,
                water_pct               REAL,
                protein_pct             REAL,
                lean_body_mass_kg       REAL,
                visceral_fat_level      INTEGER,
                bmr_kcal                INTEGER,
                body_age                INTEGER,
                skeletal_muscle_kg      REAL,
                trunk_fat_kg            REAL,
                left_arm_fat_kg         REAL,
                right_arm_fat_kg        REAL,
                left_leg_fat_kg         REAL,
                right_leg_fat_kg        REAL,
                trunk_muscle_kg         REAL,
                left_arm_muscle_kg      REAL,
                right_arm_muscle_kg     REAL,
                left_leg_muscle_kg      REAL,
                right_leg_muscle_kg     REAL,
                waist_cm                REAL,
                hip_cm                  REAL,
                raw_tlv_hex             TEXT,
                engine_version          TEXT,
                created_at              INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE UNIQUE INDEX idx_measurements_dedup
                ON measurements(device_id, COALESCE(user_id, ''), measured_at_unix, weight_kg)
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX idx_measurements_user_time
                ON measurements(user_id, measured_at_unix DESC)
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE goals (
                id              TEXT PRIMARY KEY,
                user_id         TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                metric_type     TEXT NOT NULL CHECK (metric_type IN ('weight','body_fat_pct','muscle_mass_kg','skeletal_muscle_kg')),
                start_value     REAL NOT NULL,
                target_value    REAL NOT NULL,
                start_at_unix   INTEGER NOT NULL,
                target_date_iso TEXT,
                status          TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','achieved','archived'))
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE app_settings (
                key         TEXT PRIMARY KEY,
                value_json  TEXT NOT NULL,
                updated_at  INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Schema v1
    }
}
