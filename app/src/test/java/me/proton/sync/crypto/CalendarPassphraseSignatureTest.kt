package me.proton.sync.crypto

import me.proton.sync.crypto.CalendarPassphraseSignature.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-028 (2.2.10): the signature of each calendar key passphrase is checked, as Proton's web checks it, and for now only
 * logged. Made-up ids only.
 */
class CalendarPassphraseSignatureTest {

    private companion object {
        const val CALENDAR = "calTestId0123456789=="
        const val SIGNATURE = "-----BEGIN PGP SIGNATURE-----\n\nmadeup\n-----END PGP SIGNATURE-----"
    }

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    @Test
    fun `the verdict follows the signature and the address keys there are to check it with`() {
        var asked = 0
        val yes: (String) -> Boolean = { asked++; true }
        val no: (String) -> Boolean = { asked++; false }
        assertEquals(Verdict.VERIFIED, CalendarPassphraseSignature.verdict(SIGNATURE, 2, yes))
        assertEquals(Verdict.NOT_VERIFIED, CalendarPassphraseSignature.verdict(SIGNATURE, 2, no))
        assertEquals(2, asked)
        // Without a signature or a key nothing is asked.
        assertEquals(Verdict.UNSIGNED, CalendarPassphraseSignature.verdict(null, 2, yes))
        assertEquals(Verdict.UNSIGNED, CalendarPassphraseSignature.verdict("  ", 2, yes))
        assertEquals(Verdict.NO_ADDRESS_KEY, CalendarPassphraseSignature.verdict(SIGNATURE, 0, yes))
        assertEquals(2, asked)
    }

    @Test
    fun `a signature no key verifies while it is dated after this phone's clock is no verdict`() {
        // From the contacts review (2.2.10): go-crypto takes a signature made after the phone's clock for expired, where
        // Proton's web checks with the server's clock; a calendar made or shared moments before read as not verified.
        var dateAsked = 0
        val ahead: (String) -> Boolean = { dateAsked++; true }
        assertEquals(Verdict.DATED_AHEAD, CalendarPassphraseSignature.verdict(SIGNATURE, 2, { false }, ahead))
        assertEquals(Verdict.NOT_VERIFIED, CalendarPassphraseSignature.verdict(SIGNATURE, 2, { false }, { false }))
        assertEquals(1, dateAsked)
        // Asked only when no key verified it, and never without a signature or a key.
        assertEquals(Verdict.VERIFIED, CalendarPassphraseSignature.verdict(SIGNATURE, 2, { true }, ahead))
        assertEquals(Verdict.UNSIGNED, CalendarPassphraseSignature.verdict(null, 2, { false }, ahead))
        assertEquals(Verdict.NO_ADDRESS_KEY, CalendarPassphraseSignature.verdict(SIGNATURE, 0, { false }, ahead))
        assertEquals(1, dateAsked)
        assertEquals(
            "Calendar key passphrase of cal=$CALENDAR (key 7) was not checked: its signature is dated after this phone's clock, " +
                "which takes it for expired; checked again when the app next unlocks the key after that date",
            CalendarPassphraseSignature.logLine(Verdict.DATED_AHEAD, CALENDAR, 7)
        )
    }

    @Test
    fun `the log line names the calendar and the key, and says a failed check is not refused yet`() {
        for (verdict in Verdict.values()) {
            val line = CalendarPassphraseSignature.logLine(verdict, CALENDAR, 12345)
            assertTrue(line, line.contains("cal=$CALENDAR") && line.contains("key 12345"))
            assertFalse(line, line.contains("@"))
        }
        for (verdict in listOf(Verdict.UNSIGNED, Verdict.NOT_VERIFIED)) {
            assertTrue(CalendarPassphraseSignature.logLine(verdict, CALENDAR, 1).contains("used all the same"))
        }
    }

    @Test
    fun `both unlocks hand the member passphrase's signature over`() {
        assertTrue(source("crypto/CalendarDecryptor.kt").contains(
            "encryptedPassphrase = memberPassphrase.passphrase,\n" +
                "                        passphraseSignature = memberPassphrase.signature,"
        ))
        assertTrue(source("calendar/CalendarSyncAdapter.kt").contains(
            "encryptedPassphrase = mp.passphrase,\n                        passphraseSignature = mp.signature,"
        ))
    }

    @Test
    fun `the decrypted passphrase is checked before its key is used, and a failed check never stops the unlock`() {
        val keys = source("crypto/KeyManager.kt")
        val unlock = keys.substringAfter("fun unlockCalendarKey(").substringBefore("\n    }\n")
        val decrypt = unlock.indexOf("decrypt(accountName, encryptedPassphrase)")
        val check = unlock.indexOf("checkPassphraseSignature(accountName, calendarId, armoredCalendarKey.hashCode(), passphrase, passphraseSignature)")
        assertTrue("the check is gone", check >= 0)
        assertTrue("the check must follow the decrypt and come before the key goes into the ring",
            check in decrypt until unlock.indexOf("addKeyToGoRing("))
        // Logged only (B-028: refusing is a later decision): the check returns nothing and throws nothing.
        val body = keys.substringAfter("private fun checkPassphraseSignature(").substringBefore("\n    }\n")
        assertFalse(body, body.contains("throw "))
        assertTrue(body, body.startsWith("accountName: String, calendarId: String, keyRef: Int, passphrase: String, signature: String?) {"))
        // Against every address key of this account that opened, one ring per key: its own only, not those of an account
        // whose name starts with this one's and a colon (2.2.10, AccountKeyNames, KeyRingSignOutTest).
        assertTrue(body, body.contains("val others = otherAccountNames(accountName)\n        val addressRings = goAddressSigningRingsByKey.entries\n" +
            "            .filter { AccountKeyNames.owns(it.key, accountName, AccountKeyNames.Shape.ADDRESS_KEY, others) }.map { it.value }"))
        // The clock read before the check, and the contacts side's rule on the signature's own date (2.2.10).
        val now = body.indexOf("val now = System.currentTimeMillis() / 1000")
        assertTrue(body, now >= 0 && now < body.indexOf("CalendarPassphraseSignature.verdict("))
        assertTrue(body, body.contains("verifies = { armored -> addressRings.any { it.verifyDetachedArmored(passphrase, armored) } },"))
        assertTrue(body, body.contains("datedAhead = { ContactCardSignature.datedAheadOfClock(SignatureTimes.created(it), now) }"))
    }
}
