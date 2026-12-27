// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.wfap

object WfapTlv {
    const val HEADER_SIZE = 4
    const val SALT_LEN = 16
    const val TAG_ECDH_PUBKEY = 0x00F2

    fun encodeTlv(tag: Int, value: ByteArray): ByteArray {
        require(tag in 0..0xFFFF) { "Invalid TLV tag: $tag" }
        require(value.size <= 0xFFFF) { "TLV value too large: ${value.size}" }
        val out = ByteArray(HEADER_SIZE + value.size)
        out[0] = (tag and 0xFF).toByte()
        out[1] = ((tag ushr 8) and 0xFF).toByte()
        out[2] = (value.size and 0xFF).toByte()
        out[3] = ((value.size ushr 8) and 0xFF).toByte()
        System.arraycopy(value, 0, out, HEADER_SIZE, value.size)
        return out
    }

    fun decodeTlvs(data: ByteArray): List<Pair<Int, ByteArray>> {
        val result = ArrayList<Pair<Int, ByteArray>>()
        var offset = 0
        while (offset < data.size) {
            if (offset + HEADER_SIZE > data.size) {
                throw WfapException("Truncated TLV header at offset $offset")
            }
            val tag = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            val len = (data[offset + 2].toInt() and 0xFF) or ((data[offset + 3].toInt() and 0xFF) shl 8)
            offset += HEADER_SIZE
            val end = offset + len
            if (end > data.size) {
                throw WfapException("Truncated TLV value for tag 0x%04X at offset %d".format(tag, offset))
            }
            result.add(tag to data.copyOfRange(offset, end))
            offset = end
        }
        return result
    }

    fun encodeEcdhPubkeyTlv(salt: ByteArray, pubkeySec1: ByteArray): ByteArray {
        require(salt.size == SALT_LEN) { "Salt must be $SALT_LEN bytes, got ${salt.size}" }
        val combined = ByteArray(salt.size + pubkeySec1.size)
        System.arraycopy(salt, 0, combined, 0, salt.size)
        System.arraycopy(pubkeySec1, 0, combined, salt.size, pubkeySec1.size)
        return encodeTlv(TAG_ECDH_PUBKEY, combined)
    }

    fun decodeEcdhPubkeyTlv(payload: ByteArray): Pair<ByteArray, ByteArray> {
        if (payload.size < HEADER_SIZE) {
            throw WfapException("ECDH payload shorter than TLV header")
        }
        val tag = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
        val len = (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
        if (tag != TAG_ECDH_PUBKEY) {
            throw WfapException("Unexpected handshake TLV tag 0x%04X, expected 0x00F2".format(tag))
        }
        if (len < SALT_LEN + 1) {
            throw WfapException("Handshake TLV length $len too short")
        }
        if (HEADER_SIZE + len > payload.size) {
            throw WfapException("Handshake TLV extends past payload")
        }
        val salt = payload.copyOfRange(HEADER_SIZE, HEADER_SIZE + SALT_LEN)
        val pubkey = payload.copyOfRange(HEADER_SIZE + SALT_LEN, HEADER_SIZE + len)
        return salt to pubkey
    }
}
