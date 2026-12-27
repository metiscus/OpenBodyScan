// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.wfap

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object WfapCrypto {
    const val SALT_LEN = 16
    const val GCM_IV_LEN = 16
    const val GCM_TAG_LEN = 16
    const val GCM_TAG_BITS = 128
    const val KEY_LEN = 16
    private const val COORD_LEN = 32
    private const val UNCOMPRESSED_PUBKEY_LEN = 65
    private val HKDF_INFO = "enc".toByteArray(Charsets.US_ASCII)

    // NIST P-256 (secp256r1) curve parameters for explicit point validation
    private val P256_P = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16)
    private val P256_A = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFC", 16)
    private val P256_B = BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16)

    private val p256Params: ECParameterSpec by lazy {
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        params.getParameterSpec(ECParameterSpec::class.java)
    }

    fun generateP256KeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    internal fun normalize32(value: BigInteger): ByteArray {
        require(value.signum() >= 0) { "Expected non-negative coordinate" }
        val raw = value.toByteArray()
        if (raw.size == COORD_LEN) return raw
        if (raw.size == COORD_LEN + 1 && raw[0] == 0.toByte()) {
            return raw.copyOfRange(1, raw.size)
        }
        if (raw.size < COORD_LEN) {
            val out = ByteArray(COORD_LEN)
            System.arraycopy(raw, 0, out, COORD_LEN - raw.size, raw.size)
            return out
        }
        throw WfapException("EC coordinate exceeds 32 bytes: ${raw.size}")
    }

    private fun normalizeSecret32(raw: ByteArray): ByteArray {
        if (raw.size == COORD_LEN) return raw
        if (raw.size == COORD_LEN + 1 && raw[0] == 0.toByte()) {
            return raw.copyOfRange(1, raw.size)
        }
        if (raw.size < COORD_LEN) {
            val out = ByteArray(COORD_LEN)
            System.arraycopy(raw, 0, out, COORD_LEN - raw.size, raw.size)
            return out
        }
        throw WfapException("ECDH shared secret unexpected length: ${raw.size}")
    }

    fun encodeUncompressedP256PublicKey(pub: ECPublicKey): ByteArray {
        val x = normalize32(pub.w.affineX)
        val y = normalize32(pub.w.affineY)
        val out = ByteArray(UNCOMPRESSED_PUBKEY_LEN)
        out[0] = 0x04
        System.arraycopy(x, 0, out, 1, COORD_LEN)
        System.arraycopy(y, 0, out, 1 + COORD_LEN, COORD_LEN)
        return out
    }

    fun parseUncompressedP256PublicKey(bytes: ByteArray): ECPublicKey {
        if (bytes.size != UNCOMPRESSED_PUBKEY_LEN || bytes[0] != 0x04.toByte()) {
            throw WfapException(
                "Expected 65-byte uncompressed P-256 public key, got ${bytes.size} bytes"
            )
        }
        val x = BigInteger(1, bytes.copyOfRange(1, 1 + COORD_LEN))
        val y = BigInteger(1, bytes.copyOfRange(1 + COORD_LEN, UNCOMPRESSED_PUBKEY_LEN))
        if (x >= P256_P || y >= P256_P) {
            throw WfapException("P-256 public key coordinate out of field range")
        }
        val lhs = y.modPow(BigInteger.TWO, P256_P)
        val rhs = x.modPow(BigInteger.valueOf(3), P256_P)
            .add(P256_A.multiply(x))
            .add(P256_B)
            .mod(P256_P)
        if (lhs != rhs) {
            throw WfapException("Invalid P-256 public key point (not on curve)")
        }
        return try {
            val spec = ECPublicKeySpec(ECPoint(x, y), p256Params)
            KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
        } catch (exc: Exception) {
            throw WfapException("Failed to construct P-256 public key: ${exc.message}", exc)
        }
    }

    fun hkdfSha256(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 0..(255 * 32)) { "Invalid HKDF output length: $length" }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val out = ByteArray(length)
        var prev = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(prev)
            mac.update(info)
            mac.update(counter.toByte())
            prev = mac.doFinal()
            val copyLen = minOf(prev.size, length - pos)
            System.arraycopy(prev, 0, out, pos, copyLen)
            pos += copyLen
            counter++
        }
        return out
    }

    private fun hmacSha256(key: ByteArray, msg: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(msg)
    }

    fun deriveSessionKey(
        localPrivKey: PrivateKey,
        peerPubBytes: ByteArray,
        localSalt: ByteArray,
        peerSalt: ByteArray
    ): ByteArray {
        if (localSalt.size != SALT_LEN || peerSalt.size != SALT_LEN) {
            throw WfapException("Both salts must be $SALT_LEN bytes")
        }
        val peerPub = parseUncompressedP256PublicKey(peerPubBytes)
        val sharedSecret = try {
            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(localPrivKey)
            ka.doPhase(peerPub, true)
            normalizeSecret32(ka.generateSecret())
        } catch (exc: WfapException) {
            throw exc
        } catch (exc: Exception) {
            throw WfapException("ECDH key agreement failed: ${exc.message}", exc)
        }
        val combinedSalt = ByteArray(SALT_LEN) { i -> (localSalt[i].toInt() xor peerSalt[i].toInt()).toByte() }
        return hkdfSha256(combinedSalt, sharedSecret, HKDF_INFO, KEY_LEN)
    }

    fun aes128GcmEncrypt(key16: ByteArray, iv16: ByteArray, plaintext: ByteArray): ByteArray {
        require(key16.size == KEY_LEN) { "AES-128 key must be 16 bytes" }
        require(iv16.size == GCM_IV_LEN) { "WFAP v2 GCM IV must be 16 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv16))
        return cipher.doFinal(plaintext)
    }

    fun aes128GcmDecrypt(key16: ByteArray, iv16: ByteArray, ctAndTag: ByteArray): ByteArray {
        require(key16.size == KEY_LEN) { "AES-128 key must be 16 bytes" }
        require(iv16.size == GCM_IV_LEN) { "WFAP v2 GCM IV must be 16 bytes" }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key16, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv16))
            cipher.doFinal(ctAndTag)
        } catch (exc: Exception) {
            throw WfapException("AES-128-GCM decryption failed: ${exc.message}", exc)
        }
    }
}
