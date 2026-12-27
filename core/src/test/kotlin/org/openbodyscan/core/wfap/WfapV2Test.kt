// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.core.wfap

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openbodyscan.core.protocol.ScaleCodec
import org.openbodyscan.core.protocol.ScaleCommands
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WfapV2Test {
    private fun completeHandshake(mtu: Int = 244, replayProtection: Boolean = true): Pair<WfapV2Session, WfapV2Session> {
        val client = WfapV2Session(mtu = mtu, replayProtection = replayProtection)
        val peer = WfapV2Session(mtu = mtu, replayProtection = replayProtection)

        val cFrames = client.startHandshake()
        assertEquals(1, cFrames.size)
        assertEquals(89, cFrames[0].size)
        assertEquals("00f40055f2005100", ScaleCodec.bytesToHex(cFrames[0].copyOfRange(0, 8)))

        val pFrames = peer.startHandshake()
        assertEquals(1, pFrames.size)
        assertEquals(89, pFrames[0].size)

        val cEvents = peer.feedFrame(cFrames[0])
        assertEquals(1, cEvents.size)
        assertEquals(WfapV2Session.CMD_ECDH_HANDSHAKE, cEvents[0].first)

        val pEvents = client.feedFrame(pFrames[0])
        assertEquals(1, pEvents.size)
        assertEquals(WfapV2Session.CMD_ECDH_HANDSHAKE, pEvents[0].first)

        assertTrue(client.handshakeComplete && peer.handshakeComplete)
        assertEquals(16, client.sessionKey!!.size)
        assertArrayEquals(client.sessionKey, peer.sessionKey)
        return client to peer
    }

    @Test
    fun hkdfSha256MatchesRfc5869Vector1() {
        val ikm = ByteArray(22) { 0x0B }
        val salt = ScaleCodec.hexToBytes("000102030405060708090a0b0c")
        val info = ScaleCodec.hexToBytes("f0f1f2f3f4f5f6f7f8f9")
        val expected = ScaleCodec.hexToBytes(
            "3cb25f25faacd57a90434f64d0362f2a" +
                "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                "34007208d5b887185865"
        )
        assertArrayEquals(expected, WfapCrypto.hkdfSha256(salt, ikm, info, 42))
    }

    @Test
    fun handshakeAndAes128Gcm16ByteIvRoundtrip() {
        val (client, peer) = completeHandshake()
        val msg = ScaleCodec.encodeTimeSync(1700000000L, osMarker = 1)
        val frames = client.encryptMessage(WfapV2Session.CMD_APP_DATA, msg)
        assertEquals(1, frames.size)
        // First encrypted message after seq=0 handshake must use byte0=0x21
        assertEquals(0x21, frames[0][0].toInt() and 0xFF)
        assertEquals(WfapV2Session.CMD_APP_DATA, frames[0][1].toInt() and 0xFF)
        assertEquals(msg.size + 32, frames[0][3].toInt() and 0xFF)
        val ctr = ByteBuffer.wrap(frames[0], frames[0].size - 4, 4).order(ByteOrder.BIG_ENDIAN).int
        assertEquals(1, ctr)

        val out = peer.feedFrame(frames[0])
        assertEquals(1, out.size)
        assertEquals(WfapV2Session.CMD_APP_DATA, out[0].first)
        assertArrayEquals(msg, out[0].second)
        val tlvs = WfapTlv.decodeTlvs(out[0].second)
        assertEquals(1, tlvs.size)
        assertEquals(0x0016, tlvs[0].first)
        assertEquals("01a800f1536501", ScaleCodec.bytesToHex(tlvs[0].second))

        // Reverse direction
        val req = ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_DEVICE_USER_LIST_SCL)
        val pFrames = peer.encryptMessage(WfapV2Session.CMD_APP_DATA, req)
        val cOut = client.feedFrame(pFrames[0])
        assertArrayEquals(req, cOut[0].second)
    }

    @Test
    fun multiframeFragmentationAndConcatenatedIndication() {
        val (client, peer) = completeHandshake(mtu = 244)
        client.mtu = 64 // max payload 60 per frame
        peer.mtu = 64
        val bigPlain = WfapTlv.encodeTlv(0x0016, ByteArray(336) { (it and 0xFF).toByte() })
        val frames = client.encryptMessage(WfapV2Session.CMD_APP_DATA, bigPlain)
        assertTrue("Expected >3 frames, got ${frames.size}", frames.size > 3)

        val events = ArrayList<Pair<Int, ByteArray>>()
        frames.forEachIndexed { idx, fr ->
            assertEquals(idx, fr[2].toInt() and 0x0F)
            assertEquals(frames.size, ((fr[2].toInt() and 0xFF) ushr 4) + 1)
            events.addAll(peer.feedFrame(fr))
        }
        assertEquals(1, events.size)
        assertArrayEquals(bigPlain, events[0].second)

        // Two concatenated complete frames in one BLE indication
        val m1 = ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_DEVICE_INFO)
        val m2 = ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_GET_HARDWARE_VER)
        val f1 = client.encryptMessage(WfapV2Session.CMD_APP_DATA, m1)[0]
        val f2 = client.encryptMessage(WfapV2Session.CMD_APP_DATA, m2)[0]
        val concat = peer.feedFrame(f1 + f2)
        assertEquals(2, concat.size)
        assertArrayEquals(m1, concat[0].second)
        assertArrayEquals(m2, concat[1].second)
    }

    @Test
    fun rejectsReplayZeroSeqTamperAndInvalidPoint() {
        val (client, peer) = completeHandshake()
        val f1 = client.encryptMessage(WfapV2Session.CMD_APP_DATA, ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_GET_HARDWARE_VER))[0]
        val f2 = client.encryptMessage(WfapV2Session.CMD_APP_DATA, ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_DEVICE_INFO))[0]

        // Accept f2 first -> rx_ctr=2
        assertEquals(1, peer.feedFrame(f2).size)

        // Replay f2 or older f1 must fail
        expectWfapError { peer.feedFrame(f2) }
        expectWfapError { peer.feedFrame(f1) }

        // Flip ciphertext byte -> GCM tag failure
        val f3 = client.encryptMessage(WfapV2Session.CMD_APP_DATA, ScaleCodec.encodeSimpleCmd(ScaleCommands.CMD_DEV_BIND_STATE))[0].clone()
        f3[5] = (f3[5].toInt() xor 0x01).toByte()
        expectWfapError { peer.feedFrame(f3) }

        // Invalid P-256 public key (not on curve)
        val badPub = ByteArray(65) { 0x01 }
        badPub[0] = 0x04
        expectWfapError { WfapCrypto.parseUncompressedP256PublicKey(badPub) }

        // Out-of-order start frame
        val badStart = byteArrayOf(0x21, 0x01, 0x11, 0x00)
        expectWfapError { peer.feedFrame(badStart) }
    }

    private fun expectWfapError(block: () -> Unit) {
        try {
            block()
            fail("Expected WfapException")
        } catch (_: WfapException) {
            // expected
        }
    }
}
