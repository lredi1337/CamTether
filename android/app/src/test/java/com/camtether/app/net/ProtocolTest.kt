package com.camtether.app.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Совместимость с программой на ПК: те же входные данные, что в самопроверке на ПК (pc/CamTether.SelfTest,
 * раздел «Совместимость с телефоном»), должны давать те же байты. Расхождение — телефон и ПК не договорятся.
 */
class ProtocolTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private val dh = ByteArray(32) { (it + 1).toByte() }
    private val epk = ByteArray(65) { (it * 3).toByte() }
    private val nc = ByteArray(32) { (200 - it).toByte() }
    private val th = Handshake.transcript("{\"t\":\"hello\"}".toByteArray(), "{\"t\":\"challenge\"}".toByteArray(), epk, nc)

    @Test fun commitAndTranscript() {
        assertEquals("40d86cee9187aed24d298d5818b6a17cb4949748284ff508758de1747ac8f6f3", hex(Handshake.commit(epk, nc)))
        assertEquals("e54c7397dca0de2b581a2f8a397ebb04ee5baabd6b73a2e7c7324f0077f8a708", hex(th))
    }

    @Test fun deriveMatchesPc() {
        val pair = Handshake.derive(dh, Handshake.MODE_PAIR, "0123456789abcdef01234567", th)
        assertEquals("57571d3d4baf76e37160b7f305350a2cfdb9e42eebc5f7f21d5a978151d54778", hex(pair.c2s))
        assertEquals("fe5742b9132f284926becae942353b03ca30a9bef083016dd69fa446c710bd17", hex(pair.s2c))
        assertEquals("d38eb1e35821432a4a153b6eeefc2b148a6b100261064edd97050222580c06a8", hex(pair.proof))
        assertEquals("169 439", pair.sas)
        val new = Handshake.derive(dh, Handshake.MODE_NEW, null, th)
        assertEquals("d0f82757c3ce0a613afa40a408e9de23d806b4c4b320376e767d3678d10b0277", hex(new.c2s))
        assertEquals("c6b0762c03be529e9b66c4a938f5e1c9499f55763edf243443d6eb0f6717163c", hex(new.s2c))
        assertEquals("a085bae838cc1a7aee316f0546da9ff6af35e63a240efbc1bad86aaf74a16238", hex(new.proof))
        assertEquals("573 647", new.sas)
    }

    @Test fun frameCipherMatchesPcAndRejectsTampering() {
        val key = ByteArray(32) { it.toByte() }
        val frame = FrameCipher(key).seal(Proto.FRAME_JSON, "{}".toByteArray())
        assertEquals("0300130fc7c8a340651d21f25bd3293f78bc73c549ea", hex(frame))
        val rx = FrameCipher(key)
        val opened = rx.open(frame.copyOfRange(0, 3), frame.copyOfRange(3, frame.size), frame.size - 3)!!
        assertEquals(Proto.FRAME_JSON, opened.first)
        assertArrayEquals("{}".toByteArray(), opened.second)
        val bad = frame.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() }
        assertNull(FrameCipher(key).open(bad.copyOfRange(0, 3), bad.copyOfRange(3, bad.size), bad.size - 3))
    }

    @Test fun localNet() {
        for (ok in listOf("192.168.1.5", "10.0.0.1", "172.16.0.1", "172.31.255.254", "169.254.10.20"))
            assertTrue(ok, LocalNet.isLocalIpv4(ok))
        for (bad in listOf("8.8.8.8", "172.32.0.1", "172.15.0.1", "100.64.0.1", "127.0.0.1", "evil.com",
                "192.168.1.5.evil.com", "192.168.1", "192.168.01.5", "192.168.1.256", "", "1e100.net", "::1", "0x0a.0.0.1"))
            assertFalse(bad, LocalNet.isLocalIpv4(bad))
    }
}
