// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.protocol

data class AdvertisementMatch(
    val matchedByName: Boolean,
    val matchedByManufacturerData: Boolean,
    val wfapV2Capable: Boolean
) {
    val isSupportedScale: Boolean get() = matchedByName || matchedByManufacturerData
}

object ScaleAdvertisementParser {
    fun evaluate(localName: String?, manufacturerData: Map<Int, ByteArray>): AdvertisementMatch {
        val nameMatch = localName != null && localName.trim().startsWith(ScaleCommands.TARGET_LOCAL_NAME, ignoreCase = true)
        val mfg = manufacturerData[ScaleCommands.MANUFACTURER_ID]
        val mfgMatch = mfg != null && mfg.size >= 2 &&
            (mfg[0].toInt() and 0xFF) == 0x07 &&
            (mfg[1].toInt() and 0xFF) == 0x07
        val v2Capable = mfg != null && mfg.size >= 11 &&
            ((mfg[8].toInt() and 0x40) != 0) &&
            ((mfg[10].toInt() and 0x08) != 0) &&
            ((mfg[10].toInt() and 0x04) == 0)
        return AdvertisementMatch(
            matchedByName = nameMatch,
            matchedByManufacturerData = mfgMatch,
            wfapV2Capable = v2Capable
        )
    }
}
