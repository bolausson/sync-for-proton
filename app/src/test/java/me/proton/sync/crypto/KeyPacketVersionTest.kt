package me.proton.sync.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-113 (2.2.10): which key packets give an AEAD session key. A v6 key packet names no cipher, so its key is written
 * under as SEIPDv2 (KeyManager.EventSessionKey); every other one keeps the v3 path. Headers are built by hand from
 * RFC 9580 section 4.2; the bridge's own Go tests (session_v6_test.go) check real packets of both versions.
 */
class KeyPacketVersionTest {

    private fun packet(vararg octets: Int) = ByteArray(octets.size) { octets[it].toByte() }

    @Test
    fun `a new-format key packet gives its version with every length form`() {
        // One-octet length: the version is the third octet.
        assertEquals(3, KeyPacketVersion.of(packet(0xC1, 0x5E, 3, 0x11, 0x22)))
        assertEquals(6, KeyPacketVersion.of(packet(0xC1, 0x5E, 6, 0x11, 0x22)))
        // Two-octet length (an ML-KEM key packet is about 1,175 octets): the version is the fourth.
        assertEquals(3, KeyPacketVersion.of(packet(0xC1, 0xC3, 0xD7, 3, 0x23)))
        assertEquals(6, KeyPacketVersion.of(packet(0xC1, 0xC3, 0xD7, 6, 0x23)))
        // Five-octet length: the seventh.
        assertEquals(6, KeyPacketVersion.of(packet(0xC1, 0xFF, 0, 0, 0x04, 0x97, 6, 0x23)))
    }

    @Test
    fun `an old-format key packet gives its version too`() {
        assertEquals(3, KeyPacketVersion.of(packet(0x84, 0x5E, 3, 0x11)))
        assertEquals(3, KeyPacketVersion.of(packet(0x85, 0x01, 0x0C, 3, 0x11)))
        assertEquals(6, KeyPacketVersion.of(packet(0x86, 0, 0, 0x04, 0x97, 6, 0x11)))
        // An indeterminate length is never a key packet's.
        assertNull(KeyPacketVersion.of(packet(0x87, 3, 0x11)))
    }

    @Test
    fun `anything that is not a whole key packet header gives no version`() {
        assertNull(KeyPacketVersion.of(ByteArray(0)))
        assertNull(KeyPacketVersion.of(packet(0xC1)))
        // A data packet (tag 18, SEIPD) is not a key packet, whatever its version octet says.
        assertNull(KeyPacketVersion.of(packet(0xD2, 0x40, 2, 9)))
        // No packet at all: the top bit is clear.
        assertNull(KeyPacketVersion.of(packet(0x41, 0x5E, 3)))
        // A partial body length.
        assertNull(KeyPacketVersion.of(packet(0xC1, 0xE5, 6)))
        // Cut before the version octet.
        assertNull(KeyPacketVersion.of(packet(0xC1, 0xFF, 0, 0, 0x04, 0x97)))
        assertNull(KeyPacketVersion.of(packet(0xC1, 0xC3, 0xD7)))
    }

    @Test
    fun `only an AES-256 key of a v6 key packet is written under`() {
        assertTrue(KeyPacketVersion.aeadKeyUsable(32))
        assertFalse(KeyPacketVersion.aeadKeyUsable(16))
        assertFalse(KeyPacketVersion.aeadKeyUsable(24))
        assertFalse(KeyPacketVersion.aeadKeyUsable(0))
    }
}
