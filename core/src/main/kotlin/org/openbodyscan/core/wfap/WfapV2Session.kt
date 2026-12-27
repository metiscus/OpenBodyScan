// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.wfap

import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey

class WfapV2Session(
    var mtu: Int = DEFAULT_GATT_VALUE_MTU,
    private val replayProtection: Boolean = true,
    private val random: SecureRandom = SecureRandom()
) {
    companion object {
        const val ENC_NONE = 0
        const val ENC_V2_AES_128_GCM = 2

        const val CMD_APP_DATA = 0x01
        const val CMD_ECDH_HANDSHAKE = 0xF4

        const val TLV_TAG_ECDH_PUBKEY = 0x00F2
        const val TLV_TAG_SCALE_CMD = 0x0016
        const val TLV_TAG_SCALE_RSP = 0x0122

        const val DEFAULT_GATT_VALUE_MTU = 244
        const val FRAME_HEADER_SIZE = 4
        const val MAX_FRAMES_PER_MSG = 16
        private const val MAX_GCM_COUNTER = 0xFFFFFFFFL
    }

    private data class ReassemblyState(
        var msgSeq: Int = 0xFF,
        var cmdType: Int = 0xFF,
        var encType: Int = 0xFF,
        var totalFrames: Int = 0,
        var nextFrameIdx: Int = 0,
        val buf: ByteArrayOutputStream = ByteArrayOutputStream()
    ) {
        fun reset() {
            msgSeq = 0xFF
            cmdType = 0xFF
            encType = 0xFF
            totalFrames = 0
            nextFrameIdx = 0
            buf.reset()
        }
    }

    var txMsgSeq: Int = 0
        private set
    var txGcmCounter: Long = 0L
        private set
    var rxGcmCounter: Long = 0L
        private set

    private var localKeyPair: KeyPair? = null
    private var localSalt: ByteArray? = null

    var peerSalt: ByteArray? = null
        private set
    var peerPubkey: ByteArray? = null
        private set
    var sessionKey: ByteArray? = null
        private set

    private val rx = ReassemblyState()

    val handshakeComplete: Boolean
        get() = sessionKey != null

    val maxFramePayload: Int
        get() {
            if (mtu <= FRAME_HEADER_SIZE) {
                throw WfapException("GATT value MTU too small for WFAP framing: $mtu")
            }
            return minOf(mtu - FRAME_HEADER_SIZE, 255)
        }

    fun setAttMtu(attMtu: Int) {
        mtu = attMtu - 3
    }

    private fun prepareLocalKeyPair(): Pair<ByteArray, ByteArray> {
        val kp = localKeyPair ?: WfapCrypto.generateP256KeyPair().also { localKeyPair = it }
        val salt = localSalt ?: ByteArray(WfapCrypto.SALT_LEN).also {
            random.nextBytes(it)
            localSalt = it
        }
        val pubBytes = WfapCrypto.encodeUncompressedP256PublicKey(kp.public as ECPublicKey)
        return salt to pubBytes
    }

    fun startHandshake(): List<ByteArray> {
        val (salt, pubBytes) = prepareLocalKeyPair()
        val payload = WfapTlv.encodeEcdhPubkeyTlv(salt, pubBytes)
        return frameMessage(CMD_ECDH_HANDSHAKE, payload, ENC_NONE)
    }

    fun frameMessage(cmdType: Int, payload: ByteArray, encType: Int): List<ByteArray> {
        val maxPayload = maxFramePayload
        val chunks = if (payload.isEmpty()) {
            listOf(ByteArray(0))
        } else {
            val list = ArrayList<ByteArray>()
            var offset = 0
            while (offset < payload.size) {
                val end = minOf(offset + maxPayload, payload.size)
                list.add(payload.copyOfRange(offset, end))
                offset = end
            }
            list
        }
        if (chunks.size > MAX_FRAMES_PER_MSG) {
            throw WfapException("Message requires ${chunks.size} frames (max $MAX_FRAMES_PER_MSG)")
        }
        val msgSeq = txMsgSeq and 0x0F
        txMsgSeq = (txMsgSeq + 1) and 0x0F
        val totalMinusOne = chunks.size - 1
        val byte0 = ((encType and 0x03) shl 4) or msgSeq
        return chunks.mapIndexed { idx, chunk ->
            val frame = ByteArray(FRAME_HEADER_SIZE + chunk.size)
            frame[0] = byte0.toByte()
            frame[1] = (cmdType and 0xFF).toByte()
            frame[2] = ((totalMinusOne shl 4) or (idx and 0x0F)).toByte()
            frame[3] = (chunk.size and 0xFF).toByte()
            System.arraycopy(chunk, 0, frame, FRAME_HEADER_SIZE, chunk.size)
            frame
        }
    }

    fun encryptMessage(cmdType: Int, plaintext: ByteArray): List<ByteArray> {
        val key = sessionKey ?: throw WfapException("WFAP v2 handshake not complete")
        if (plaintext.isEmpty()) {
            return frameMessage(cmdType, ByteArray(0), ENC_V2_AES_128_GCM)
        }
        if (txGcmCounter >= MAX_GCM_COUNTER) {
            throw WfapException("AES-GCM nonce counter exhausted; re-handshake required")
        }
        txGcmCounter += 1L
        val iv = ByteArray(WfapCrypto.GCM_IV_LEN)
        val randPrefix = ByteArray(12)
        random.nextBytes(randPrefix)
        System.arraycopy(randPrefix, 0, iv, 0, 12)
        iv[12] = ((txGcmCounter ushr 24) and 0xFFL).toByte()
        iv[13] = ((txGcmCounter ushr 16) and 0xFFL).toByte()
        iv[14] = ((txGcmCounter ushr 8) and 0xFFL).toByte()
        iv[15] = (txGcmCounter and 0xFFL).toByte()
        if (iv.all { it == 0.toByte() }) {
            iv[0] = 1
        }
        val ctAndTag = WfapCrypto.aes128GcmEncrypt(key, iv, plaintext)
        val wire = ByteArray(ctAndTag.size + iv.size)
        System.arraycopy(ctAndTag, 0, wire, 0, ctAndTag.size)
        System.arraycopy(iv, 0, wire, ctAndTag.size, iv.size)
        return frameMessage(cmdType, wire, ENC_V2_AES_128_GCM)
    }

    fun encryptTlv(value: ByteArray, tag: Int = TLV_TAG_SCALE_CMD): List<ByteArray> {
        return encryptMessage(CMD_APP_DATA, WfapTlv.encodeTlv(tag, value))
    }

    private fun decryptPayload(wirePayload: ByteArray): ByteArray {
        val key = sessionKey ?: throw WfapException("Received encrypted frame before handshake completed")
        val minLen = WfapCrypto.GCM_TAG_LEN + WfapCrypto.GCM_IV_LEN
        if (wirePayload.size < minLen) {
            throw WfapException("Encrypted payload too short: ${wirePayload.size} bytes (min $minLen)")
        }
        val ctLen = wirePayload.size - WfapCrypto.GCM_IV_LEN
        val ctAndTag = wirePayload.copyOfRange(0, ctLen)
        val iv = wirePayload.copyOfRange(ctLen, wirePayload.size)
        val rxSeq = ((iv[12].toLong() and 0xFFL) shl 24) or
            ((iv[13].toLong() and 0xFFL) shl 16) or
            ((iv[14].toLong() and 0xFFL) shl 8) or
            (iv[15].toLong() and 0xFFL)
        if (replayProtection && (rxSeq == 0L || rxSeq <= rxGcmCounter)) {
            throw WfapException("Replay check failed: rx_seq=$rxSeq, last=$rxGcmCounter")
        }
        val plaintext = WfapCrypto.aes128GcmDecrypt(key, iv, ctAndTag)
        if (replayProtection) {
            rxGcmCounter = rxSeq
        }
        return plaintext
    }

    private fun completeMessage(cmdType: Int, encType: Int, payload: ByteArray): Pair<Int, ByteArray> {
        if (cmdType == CMD_ECDH_HANDSHAKE && encType == ENC_NONE) {
            val (pSalt, pPub) = WfapTlv.decodeEcdhPubkeyTlv(payload)
            val (lSalt, _) = prepareLocalKeyPair()
            val kp = localKeyPair ?: throw WfapException("Missing local ECDH keypair")
            val derived = WfapCrypto.deriveSessionKey(kp.private, pPub, lSalt, pSalt)
            peerSalt = pSalt
            peerPubkey = pPub
            sessionKey = derived
            txGcmCounter = 0L
            rxGcmCounter = 0L
            return CMD_ECDH_HANDSHAKE to ByteArray(0)
        }
        if (encType == ENC_V2_AES_128_GCM) {
            return cmdType to decryptPayload(payload)
        }
        if (encType == ENC_NONE) {
            return cmdType to payload
        }
        throw WfapException("Unsupported WFAP encryption type $encType")
    }

    fun feedFrame(raw: ByteArray): List<Pair<Int, ByteArray>> {
        val results = ArrayList<Pair<Int, ByteArray>>()
        var offset = 0
        while (offset < raw.size) {
            if (raw.size - offset < FRAME_HEADER_SIZE) {
                throw WfapException("Truncated WFAP frame header (${raw.size - offset} bytes)")
            }
            val byte0 = raw[offset].toInt() and 0xFF
            val cmdType = raw[offset + 1].toInt() and 0xFF
            val byte2 = raw[offset + 2].toInt() and 0xFF
            val payloadLen = raw[offset + 3].toInt() and 0xFF
            val encType = (byte0 ushr 4) and 0x03
            val msgSeq = byte0 and 0x0F
            val totalFrames = ((byte2 ushr 4) and 0x0F) + 1
            val frameIdx = byte2 and 0x0F
            offset += FRAME_HEADER_SIZE

            if (offset + payloadLen > raw.size) {
                throw WfapException(
                    "WFAP frame length overflow: need $payloadLen, have ${raw.size - offset}"
                )
            }
            if (frameIdx >= totalFrames) {
                throw WfapException("Invalid frame index $frameIdx >= $totalFrames")
            }

            if (rx.msgSeq != msgSeq || rx.cmdType != cmdType || rx.totalFrames != totalFrames) {
                rx.reset()
                if (frameIdx != 0) {
                    throw WfapException(
                        "Out-of-order start frame idx=$frameIdx for cmd=0x%02X".format(cmdType)
                    )
                }
                rx.msgSeq = msgSeq
                rx.cmdType = cmdType
                rx.encType = encType
                rx.totalFrames = totalFrames
                rx.nextFrameIdx = 0
            } else {
                if (rx.encType != encType) {
                    rx.reset()
                    throw WfapException("Encryption type changed mid-message")
                }
                if (frameIdx != rx.nextFrameIdx) {
                    rx.reset()
                    throw WfapException("Unexpected frame idx=$frameIdx, expected ${rx.nextFrameIdx}")
                }
            }

            rx.buf.write(raw, offset, payloadLen)
            offset += payloadLen
            rx.nextFrameIdx = frameIdx + 1

            if (frameIdx == totalFrames - 1) {
                val fullPayload = rx.buf.toByteArray()
                rx.reset()
                results.add(completeMessage(cmdType, encType, fullPayload))
            }
        }
        return results
    }
}
