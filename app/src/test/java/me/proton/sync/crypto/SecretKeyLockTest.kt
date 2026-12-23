package me.proton.sync.crypto

import me.proton.sync.crypto.SecretKeyLock.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * B-131 (2.2.12): a key that is not locked is nobody's own, though the bridge opens it with any password
 * (native/gopenpgp-bridge/address_token_test.go). Packets put together here, of made-up octets; no real key.
 */
class SecretKeyLockTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun bytes(vararg octets: Int) = ByteArray(octets.size) { octets[it].toByte() }
    private fun filler(count: Int) = ByteArray(count) { (it % 251).toByte() }
    private fun number(bits: Int) = bytes(bits shr 8, bits and 0xFF) + filler((bits + 7) / 8)
    private val made = bytes(0x5F, 0xE2, 0x70, 0x9D)

    private fun packet(tag: Int, body: ByteArray): ByteArray =
        bytes(0xC0 or tag, 0xFF, body.size shr 24, (body.size shr 16) and 0xFF, (body.size shr 8) and 0xFF, body.size and 0xFF) + body

    private val block = "PRIVATE KEY " + "BLOCK" // apart, for the source snapshot's check
    private fun armored(vararg packets: ByteArray, label: String = block): String =
        "-----BEGIN PGP $label-----\nVersion: made up\n\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(packets.fold(ByteArray(0)) { a, b -> a + b }) +
            "\n=AAAA\n-----END PGP $label-----\n"

    /** The public part of a version 4 key per algorithm, after its creation time. */
    private val v4Parts = mapOf(
        1 to number(2048) + number(17),
        16 to number(2047) + number(3) + number(2046),
        17 to number(2048) + number(256) + number(2045) + number(2048),
        18 to bytes(3, 1, 2, 3) + number(263) + bytes(3, 1, 8, 7),
        19 to bytes(3, 1, 2, 3) + number(515),
        22 to bytes(9, 1, 2, 3, 4, 5, 6, 7, 8, 9) + number(263),
        25 to filler(32), 26 to filler(56), 27 to filler(32), 28 to filler(57), 35 to filler(1216),
    )

    private fun v4(algorithm: Int, lock: ByteArray) = bytes(4) + made + bytes(algorithm) + v4Parts.getValue(algorithm) + lock
    private fun v6(algorithm: Int, size: Int, lock: ByteArray) =
        bytes(6) + made + bytes(algorithm, 0, 0, size shr 8, size and 0xFF) + filler(size) + lock

    private val sha1 = bytes(254, 9, 3, 8) + filler(60)
    private val aead = bytes(253, 9, 2, 3, 8) + filler(60)
    private val open = bytes(0) + filler(40)
    private val leftOut = bytes(254, 0, 101, 0) + "GNU".toByteArray() + bytes(1)
    private val sha1V6 = bytes(254, 30, 9, 11, 3, 8) + filler(60)
    private val aeadV6 = bytes(253, 40, 9, 2, 20, 4) + filler(60)

    private val userId = packet(13, "classic".toByteArray())

    @Test
    fun `a key every part of which is locked is taken, whatever its algorithm`() {
        for (algorithm in v4Parts.keys) for (lock in listOf(sha1, aead)) {
            assertEquals("$algorithm", State.LOCKED, SecretKeyLock.state(armored(packet(5, v4(algorithm, lock)), userId, packet(7, v4(18, lock)))))
        }
        // Version 6, the post-quantum user key among them, says how long its public part is.
        for (lock in listOf(sha1V6, aeadV6)) {
            assertEquals(State.LOCKED, SecretKeyLock.state(armored(packet(5, v6(30, 1984, lock)), packet(7, v6(35, 1216, lock)))))
        }
    }

    @Test
    fun `a key of which any part lies open is not`() {
        for (algorithm in v4Parts.keys) {
            assertEquals("$algorithm", State.OPEN, SecretKeyLock.state(armored(packet(5, v4(algorithm, open)), userId)))
        }
        // Somebody's own open key with the account's own locked subkey under it: the mailbox password "opens" it.
        assertEquals(State.OPEN, SecretKeyLock.state(armored(packet(5, v4(22, open)), userId, packet(7, v4(18, sha1)))))
        assertEquals(State.OPEN, SecretKeyLock.state(armored(packet(5, v4(22, sha1)), userId, packet(7, v4(18, open)))))
        assertEquals(State.OPEN, SecretKeyLock.state(armored(packet(5, v6(30, 1984, open)), packet(7, v6(35, 1216, aeadV6)))))
    }

    @Test
    fun `a part without its secret passes for an address key only`() {
        val key = armored(packet(5, v4(22, leftOut)), userId, packet(7, v4(18, sha1)))
        assertEquals(State.PRIMARY_LEFT_OUT, SecretKeyLock.state(key))
        assertTrue(SecretKeyLock.require(key, mayLeaveOut = true).decryptsOnly)
        val subkeyOnly = armored(packet(5, v4(22, sha1)), userId, packet(7, v4(18, leftOut)))
        assertFalse(SecretKeyLock.require(subkeyOnly, mayLeaveOut = true).decryptsOnly)
        refused { SecretKeyLock.require(subkeyOnly, mayLeaveOut = false) }
        refused { SecretKeyLock.require(key, mayLeaveOut = false) }
        // An open part counts for more than one left out.
        val open = armored(packet(5, v4(22, leftOut)), packet(7, v4(18, open)))
        refused { SecretKeyLock.require(open, mayLeaveOut = true) }
    }

    @Test
    fun `what cannot be read to its end is not taken`() {
        val whole = packet(5, v4(22, sha1))
        assertEquals(State.LOCKED, SecretKeyLock.state(armored(whole)))
        // A part after something this cannot read could lie open.
        assertEquals(State.UNREADABLE, SecretKeyLock.state(armored(whole, bytes(0xC7, 0xE5, 1, 2, 3))))
        assertEquals(State.UNREADABLE, SecretKeyLock.state(armored(whole.copyOf(whole.size - 1))))
        assertEquals(State.UNREADABLE, SecretKeyLock.state(armored(packet(5, bytes(4) + made + bytes(99) + filler(80)))))
        assertEquals(State.UNREADABLE, SecretKeyLock.state(armored(packet(5, v4(22, bytes(9, 1, 1, 1, 1))))))
        assertEquals(State.UNREADABLE, SecretKeyLock.state(armored(packet(5, bytes(4) + made + bytes(22)))))
        assertEquals(State.UNREADABLE, SecretKeyLock.state(armored(packet(5, bytes(6) + made + bytes(30, 0xFF, 0xFF, 0xFF, 0xFF) + filler(80)))))
        assertEquals(State.UNREADABLE, SecretKeyLock.state(armored(packet(6, v4(22, ByteArray(0))), label = "PUBLIC KEY BLOCK")))
        for (text in listOf("", "no key", "text before it\n" + armored(whole))) assertEquals(State.UNREADABLE, SecretKeyLock.state(text))
        refused { SecretKeyLock.require("no key", mayLeaveOut = true) }
    }

    private fun refused(block: () -> SecretKeyLock.Key) {
        try { block() } catch (e: SecretKeyLock.NotLocked) { return }
        fail("the key was taken")
    }

    @Test
    fun `the bridge gets what was read here, and its key must be that one`() {
        val primary = v4(22, sha1)
        val subkey = v4(18, sha1)
        val text = armored(packet(5, primary), userId, packet(7, subkey))
        val key = SecretKeyLock.require("  $text\n" + armored(packet(5, v4(27, open))), mayLeaveOut = false)
        // Written anew: one block, nothing before or after it, the same packets
        assertEquals(1, Regex("-----BEGIN").findAll(key.text).count())
        assertTrue(PgpPackets.dearmored(key.text)!!.contentEquals(packet(5, primary) + userId + packet(7, subkey)))

        fun public(vararg packets: ByteArray) = armored(*packets, label = "PUBLIC KEY BLOCK")
        val primaryPart = packet(6, bytes(4) + made + bytes(22) + v4Parts.getValue(22))
        val subkeyPart = packet(14, bytes(4) + made + bytes(18) + v4Parts.getValue(18))
        val other = bytes(4) + made + bytes(27) + filler(32)
        assertTrue(key.isWhole(public(primaryPart, userId, subkeyPart)))
        // go-crypto passes over a subkey it does not know.
        assertTrue(key.isWhole(public(primaryPart, userId)))
        // Never another key, one with a part more, or a subkey taken for the key
        assertFalse(key.isWhole(public(packet(6, other), userId, subkeyPart)))
        assertFalse(key.isWhole(public(primaryPart, userId, packet(14, other))))
        assertFalse(key.isWhole(public(packet(6, bytes(4) + made + bytes(18) + v4Parts.getValue(18)), userId)))
        assertFalse(key.isWhole(public(primaryPart, userId, primaryPart)))
        assertFalse(key.isWhole(""))
    }

    @Test
    fun `every private key is read here before the bridge opens it, and compared after`() {
        val keys = source("crypto/KeyManager.kt")
        fun body(signature: String) = keys.substringAfter(signature).substringBefore("\n    }\n")
        // One place opens private keys, and it opens only what SecretKeyLock let through.
        assertEquals(1, Regex("Bridge\\.newKeyRing\\(").findAll(keys).count())
        assertTrue(body("private fun openedAsRead(key: SecretKeyLock.Key").contains("bridge.Bridge.newKeyRing(key.text, passphrase)"))
        assertTrue(body("private fun openedAsRead(key: SecretKeyLock.Key").contains("if (key.isWhole(ring.armoredPublicKey())) return ring"))
        val add = body("private fun addKeyToGoRing(")
        assertEquals(1, Regex("\\.addKey\\(").findAll(keys).count())
        assertTrue(add.contains("SecretKeyLock.require(armoredKey, mayLeaveOut = kind == \"address\")"))
        assertTrue(add.indexOf("openedAsRead(key, passphrase)") in 0 until add.indexOf("existing.addKey(key.text, passphrase)"))
        // A part may be left out in an address key alone: in no user key and no calendar key.
        for (function in listOf("fun unlockUserKeyWithMailboxPassword(", "fun useUserKeyForWrites(", "private fun addCardCheckKey(", "fun unlockCalendarKey(")) {
            assertTrue(function, body(function).contains("mayLeaveOut = false)"))
            assertFalse(function, body(function).contains("mayLeaveOut = true"))
        }
    }

    @Test
    fun `an address key with somebody's first part decrypts and does nothing else`() {
        val keys = source("crypto/KeyManager.kt")
        val unlock = keys.substringAfter("fun unlockAddressKeysWithMailboxPassword(").substringBefore("\n    }\n")
        val only = unlock.indexOf("if (key.decryptsOnly) {")
        assertTrue(only >= 0 && unlock.indexOf("continue", only) > only)
        // It leaves before anything it could be signed with, encrypted to or counted by is placed, and is nobody's preferred key.
        for (placed in listOf("goAddressSigningRingsAdded.add(", "goAddressRings[slot] = ", "goAddressEncryptionRings[slot] = ", "goAddressEmails.getOrPut(")) {
            assertTrue(placed, unlock.indexOf(placed) > unlock.indexOf("continue", only))
        }
        assertTrue(unlock.contains("active = key.active == 1 && SecretKeyLock.state(key.privateKey) != SecretKeyLock.State.PRIMARY_LEFT_OUT"))
    }
}
