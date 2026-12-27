// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.protocol

object ScaleCommands {
    const val CMD_TIME = 0xA801
    const val CMD_SET_UNIT = 0xA804
    const val CMD_DEL_USER = 0xA80B
    const val CMD_DEV_BIND_STATE = 0xA80C
    const val CMD_DEVICE_INFO = 0xA81B
    const val CMD_GET_HARDWARE_VER = 0xA81F
    const val CMD_CURRENT_USER_SCL = 0xA822
    const val CMD_DEVICE_USER_LIST_SCL = 0xA823
    const val CMD_CUR_WEIGHT_DATA_SCL = 0xA824
    const val CMD_HISTORY_WEIGHT_DATA_SCL = 0xA825
    const val CMD_UPDATE_USER_SCL = 0xA826
    const val CMD_TIME_ZONE = 0xA840

    const val MAX_USERS_ON_SCALE = 8
    const val MAX_NICK_BYTES = 15
    const val NICK_SLOT_LEN_RX = 15

    const val SERVICE_UUID = "0000fd7b-0000-1000-8000-00805f9b34fb"
    const val DATA_CHAR_UUID = "00000001-0000-1000-8000-00805f9b34fb"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    const val DIS_SERVICE_UUID = "0000180a-0000-1000-8000-00805f9b34fb"
    const val DIS_MODEL_UUID = "00002a24-0000-1000-8000-00805f9b34fb"
    const val DIS_SERIAL_UUID = "00002a25-0000-1000-8000-00805f9b34fb"
    const val DIS_FIRMWARE_UUID = "00002a26-0000-1000-8000-00805f9b34fb"
    const val DIS_HARDWARE_UUID = "00002a27-0000-1000-8000-00805f9b34fb"
    const val DIS_SOFTWARE_UUID = "00002a28-0000-1000-8000-00805f9b34fb"
    const val DIS_MANUFACTURER_UUID = "00002a29-0000-1000-8000-00805f9b34fb"

    const val MANUFACTURER_ID = 0x0870
    const val TARGET_LOCAL_NAME = "WL_SCLBO"
    const val REQUESTED_ATT_MTU = 247

    val COMMON_STATUS_CMDS = setOf(
        CMD_SET_UNIT,
        CMD_DEL_USER,
        CMD_CURRENT_USER_SCL,
        CMD_UPDATE_USER_SCL,
        CMD_TIME_ZONE
    )
}

enum class ScaleUnit(val code: String, val setUnitWire: Int, val measurementWire: Int) {
    KG("kg", 0, 1),
    LB("lb", 1, 2),
    ST("st", 2, 3);

    companion object {
        fun fromCode(code: String): ScaleUnit =
            values().firstOrNull { it.code.equals(code.trim(), ignoreCase = true) }
                ?: throw IllegalArgumentException("Unsupported unit: $code")

        fun fromMeasurementWire(value: Int): ScaleUnit? =
            values().firstOrNull { it.measurementWire == value }
    }
}

enum class Sex(val code: String, val wireValue: Int) {
    FEMALE("female", 0),
    MALE("male", 1);

    companion object {
        fun fromWire(value: Int): Sex = if (value >= 1) MALE else FEMALE
        fun fromCode(code: String): Sex = when (code.trim().lowercase()) {
            "male", "m" -> MALE
            "female", "f" -> FEMALE
            else -> throw IllegalArgumentException("Unsupported sex: $code")
        }
    }
}
