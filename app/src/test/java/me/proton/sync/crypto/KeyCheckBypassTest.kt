package me.proton.sync.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

/**
 * B-131 (2.2.12), the ways round the first version of the check that its review found: texts this app and go-crypto read
 * differently, keys whose first part is anybody's, and other texts the user key signed, served as a token. That the bridge
 * really does what each case says is pinned in native/gopenpgp-bridge/secret_key_reading_test.go. Made-up octets only.
 */
class KeyCheckBypassTest {

    private fun bytes(vararg octets: Int) = ByteArray(octets.size) { octets[it].toByte() }
    private fun filler(count: Int) = ByteArray(count) { (it % 251).toByte() }
    private fun packet(tag: Int, body: ByteArray) = bytes(0xC0 or tag, 0xFF, 0, 0, body.size shr 8, body.size and 0xFF) + body

    private val block = "PRIVATE KEY " + "BLOCK" // apart, for the source snapshot's check
    private val begin = "-----BEGIN PGP $block-----"
    private val end = "-----END PGP $block-----"
    private fun data(vararg packets: ByteArray) =
        Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(packets.fold(ByteArray(0)) { a, b -> a + b })
    private fun armored(vararg packets: ByteArray) = "$begin\n\n${data(*packets)}\n$end\n"

    private val sha1 = bytes(254, 9, 3, 8) + filler(60)
    private val open = bytes(0) + filler(40)
    private val leftOut = bytes(254, 0, 101, 0) + "GNU".toByteArray() + bytes(1)
    private fun v4(algorithm: Int, lock: ByteArray) = bytes(4, 0x5F, 0xE2, 0x70, 0x9D, algorithm) + filler(32) + lock
    private fun v6(count: Int, rest: ByteArray) = bytes(6, 0x5F, 0xE2, 0x70, 0x9D, 27, 0, 0, count shr 8, count and 0xFF) + filler(32) + rest

    private val locked = packet(5, v4(27, sha1))
    private val lockedSubkey = packet(7, v4(25, sha1))
    private val userId = packet(13, "classic".toByteArray())
    private val ofSomebodyElse = packet(5, v4(27, open)) + userId

    private fun state(text: String) = SecretKeyLock.state(text).name

    @Test
    fun `an armored text go-crypto reads another key from is not read at all`() {
        assertEquals("LOCKED", state(armored(locked, userId, lockedSubkey)))
        val second = "$begin\n\n${data(ofSomebodyElse)}\n$end\n"
        // Without the empty line before the data go-crypto passes over the block and reads the next one.
        assertEquals("UNREADABLE", state("$begin\n${data(locked)}\n$end\n$second"))
        // So it does when the first line is longer than what it reads at once, or a header has no colon.
        assertEquals("UNREADABLE", state("$begin${" ".repeat(120)}\n\n${data(locked)}\n$end\n$second"))
        assertEquals("UNREADABLE", state("$begin\nno header\n\n${data(locked)}\n$end\n$second"))
        // A carriage return on its own ends a line for some readers, not for go-crypto.
        assertEquals("UNREADABLE", state("$begin\nComment: x\r\r${data(locked).replace('\n', '\r')}\r$end\r\n\n${data(ofSomebodyElse)}\n$end\n"))
        // Written as OpenPGP.js writes one, it is read.
        val usual = "$begin\nVersion: ProtonMail\nComment: https://protonmail.com\n\n${data(locked, userId, lockedSubkey)}\n=AAAA\n$end\n"
        for (text in listOf(usual, usual.replace("\n", "\r\n"), usual.trimEnd())) assertEquals("LOCKED", state(text))
    }

    @Test
    fun `a version 6 key that gives the wrong length for its public part is not read`() {
        assertEquals("LOCKED", state(armored(packet(5, v6(32, bytes(254, 30, 9, 11, 3, 8) + filler(60))))))
        // go-crypto does not look at the length: the key lies open, and what stands at the wrong place looks like a lock.
        val hidden = bytes(0) + filler(9) + bytes(254, 30, 9, 11, 3, 8) + filler(30)
        assertEquals("OPEN", state(armored(packet(5, v6(32, hidden)))))
        assertEquals("UNREADABLE", state(armored(packet(5, v6(42, hidden)))))
    }

    @Test
    fun `nothing is let through that go-crypto goes on reading inside of`() {
        // It reads three octets of a marker packet and takes the rest for the next packets: left out of the text it gets, with what every
        // reader passes over (trust, padding, private use) and a subkey of a kind the app does not know, with its signature. A key with
        // one of a later kind stays usable (second round of the review).
        val alone = SecretKeyLock.require(armored(locked, userId, lockedSubkey), mayLeaveOut = false).text
        val laterKind = packet(7, v4(99, open))
        for (more in listOf(packet(10, "PGP".toByteArray() + ofSomebodyElse), packet(12, filler(20)), packet(21, filler(20)), packet(40, filler(20)), laterKind + packet(2, filler(30)))) {
            assertEquals(alone, SecretKeyLock.require(armored(locked, userId, more, lockedSubkey), mayLeaveOut = false).text)
        }
        // And it stops at the mark of a secret that is left out.
        assertEquals("UNREADABLE", state(armored(packet(5, v4(27, leftOut + ofSomebodyElse)), userId)))
        // Two keys in one block, or anything else that does not belong there
        assertEquals("UNREADABLE", state(armored(locked, ofSomebodyElse)))
        for (tag in listOf(1, 11, 39)) assertEquals("$tag", "UNREADABLE", state(armored(locked, packet(tag, filler(20)))))
    }

    @Test
    fun `a public part among the private ones never reaches the bridge, which crashes on it`() {
        assertEquals("UNREADABLE", state(armored(locked, userId, packet(14, v4(25, ByteArray(0))))))
        assertEquals("UNREADABLE", state(armored(locked, userId, packet(6, v4(27, ByteArray(0))))))
    }

    @Test
    fun `a key whose first part has no secret is told from one whose subkey has none`() {
        assertEquals("PRIMARY_LEFT_OUT", state(armored(packet(5, v4(27, leftOut)), userId, lockedSubkey, packet(7, v4(25, leftOut)))))
        assertEquals("SUBKEY_LEFT_OUT", state(armored(locked, userId, packet(7, v4(25, leftOut)))))
        assertEquals("OPEN", state(armored(packet(5, v4(27, leftOut)), userId, packet(7, v4(25, open)))))
    }

    private fun taken(passphrase: String): Boolean = try {
        passphrase == AddressKeyToken.passphrase("token", "signature", "mailbox", { passphrase }, { _, _ -> AddressKeyToken.Verdict.VERIFIED })
    } catch (e: AddressKeyToken.Refused) {
        false
    }

    @Test
    fun `another text the user key signed is no token`() {
        // Proton keeps both with a good signature of the user key: a contact's signed card, and the recovery secret.
        val refused = listOf(
            "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Sample Person\r\nEND:VCARD",
            Base64.getEncoder().encodeToString(filler(32)),
            "", "short", "a".repeat(64) + " ", "a".repeat(40) + "\n" + "a".repeat(40), "a".repeat(31), "ä".repeat(64),
            "a".repeat(63), "a".repeat(65), "g".repeat(64), "a+/_-9".repeat(8)
        )
        for (text in refused) if (taken(text)) fail("taken: $text")
        // What Proton's web and the Android code of its apps make, and the only form that code takes back
        for (text in listOf("00112233445566778899aabbccddeeff".repeat(2), "00112233445566778899AABBCCDDEEFF".repeat(2))) {
            if (!taken(text)) fail("refused: $text")
        }
    }
}
