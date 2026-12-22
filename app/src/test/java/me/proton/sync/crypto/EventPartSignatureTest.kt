package me.proton.sync.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * Calendar event part signatures are checked and a result that needs a look is logged (EventPartSignature, 2.2.10, the
 * event side of B-028). Before, CalendarDecryptor verified types 2 and 3 and threw the result away. Logged by ids only, at
 * most once an hour per calendar and kind, and nothing is refused. Made-up addresses only: at example.test, and the Proton
 * forms the public source snapshot's allowlist holds for canonicalisation tests (tools/source-snapshot/config.json); the
 * first round's proton.me addresses here stopped that snapshot (B-120 review F2).
 */
class EventPartSignatureTest {

    private val own = EventPartSignature.ownForms(listOf("me@example.test", "a.b_c-d+x@proton.me"))

    @Test
    fun `a part is this account's when its author is one of its addresses, as written or as Proton canonicalises it`() {
        assertEquals(EventPartSignature.Author.OWN, EventPartSignature.author("me@example.test", own))
        assertEquals(EventPartSignature.Author.OWN, EventPartSignature.author(" ME@Example.test ", own))
        // Proton's own domains drop dots, hyphens, underscores and the plus alias, as web looks authors up: on this
        // account's side (its address with them is the author without them) and on the author's side.
        assertEquals(EventPartSignature.Author.OWN, EventPartSignature.author("abcd@proton.me", own))
        assertEquals(
            EventPartSignature.Author.OWN,
            EventPartSignature.author("a.b_c-d+x@proton.me", EventPartSignature.ownForms(listOf("abcd@proton.me")))
        )
        assertEquals(EventPartSignature.Author.OTHER, EventPartSignature.author("organiser@example.test", own))
        assertEquals(EventPartSignature.Author.UNKNOWN, EventPartSignature.author(null, own))
        assertEquals(EventPartSignature.Author.UNKNOWN, EventPartSignature.author("no address", own))
        // Before the account's addresses are known nothing is this account's.
        assertEquals(EventPartSignature.Author.OTHER, EventPartSignature.author("me@example.test", emptySet()))
    }

    @Test
    fun `the verdicts, and the legacy form is tried only for this account's own part that failed`() {
        var legacyTried = 0
        fun verdict(signature: String?, author: EventPartSignature.Author, ok: Boolean?, legacyOk: Boolean?, legacyForm: Boolean = true) =
            EventPartSignature.verdict(signature, author, legacyForm, { ok }, { legacyTried++; legacyOk })

        assertEquals(EventPartSignature.Verdict.VERIFIED, verdict("sig", EventPartSignature.Author.OTHER, ok = true, legacyOk = false))
        assertEquals(EventPartSignature.Verdict.UNSIGNED, verdict(null, EventPartSignature.Author.OWN, ok = true, legacyOk = true))
        assertEquals(EventPartSignature.Verdict.UNSIGNED, verdict(" ", EventPartSignature.Author.OTHER, ok = true, legacyOk = true))
        // Someone else's part: this phone has no key of its author, which is no mismatch.
        assertEquals(EventPartSignature.Verdict.NOT_CHECKED, verdict("sig", EventPartSignature.Author.OTHER, ok = false, legacyOk = true))
        assertEquals(EventPartSignature.Verdict.NOT_CHECKED, verdict("sig", EventPartSignature.Author.UNKNOWN, ok = false, legacyOk = true))
        assertEquals(0, legacyTried)
        assertEquals(
            EventPartSignature.Verdict.VERIFIED_LEGACY, verdict("sig", EventPartSignature.Author.OWN, ok = false, legacyOk = true)
        )
        assertEquals(1, legacyTried)
        assertEquals(EventPartSignature.Verdict.NOT_VERIFIED, verdict("sig", EventPartSignature.Author.OWN, ok = false, legacyOk = false))
        // A text without the legacy form is never checked in it.
        assertEquals(
            EventPartSignature.Verdict.NOT_VERIFIED,
            verdict("sig", EventPartSignature.Author.OWN, ok = false, legacyOk = true, legacyForm = false)
        )
        assertEquals(2, legacyTried)
        // No key of the account open on this phone (none loaded, or a sign-out closed them during the check): nothing was
        // checked, for anyone's part (B-120 review F7). Before, a missing ring read as verified and a closed one as a
        // mismatch of this account's own part.
        for (author in EventPartSignature.Author.values()) {
            assertEquals(EventPartSignature.Verdict.NO_KEYS, verdict("sig", author, ok = null, legacyOk = true))
        }
        assertEquals(2, legacyTried)
        assertEquals(EventPartSignature.Verdict.NO_KEYS, verdict("sig", EventPartSignature.Author.OWN, ok = false, legacyOk = null))
        assertEquals(3, legacyTried)
        assertEquals(EventPartSignature.Verdict.UNSIGNED, verdict(null, EventPartSignature.Author.OWN, ok = null, legacyOk = null))
        assertTrue(EventPartSignature.warns(EventPartSignature.Verdict.NOT_VERIFIED))
        assertTrue(EventPartSignature.warns(EventPartSignature.Verdict.UNSIGNED))
        assertFalse(EventPartSignature.warns(EventPartSignature.Verdict.NOT_CHECKED))
        assertFalse(EventPartSignature.warns(EventPartSignature.Verdict.NO_KEYS))
        assertFalse(EventPartSignature.warns(EventPartSignature.Verdict.VERIFIED_LEGACY))
    }

    @Test
    fun `this account's own part that fails while its signature is dated after this phone's clock is no verdict`() {
        // From the contacts review (2.2.10): go-crypto checks at the phone's clock and takes a signature made after it for
        // expired, whoever made it, where Proton's web checks with the server's clock. A phone that runs behind logged a
        // part signed moments before as one no key of the account verifies (or, through a null, as NO_KEYS).
        var legacyTried = 0
        var dateAsked = 0
        fun verdict(author: EventPartSignature.Author, ok: Boolean?, ahead: Boolean, legacyForm: Boolean = true) =
            EventPartSignature.verdict("sig", author, legacyForm, { ok }, { legacyTried++; false }, { dateAsked++; ahead })

        assertEquals(EventPartSignature.Verdict.DATED_AHEAD, verdict(EventPartSignature.Author.OWN, ok = false, ahead = true))
        assertEquals(EventPartSignature.Verdict.DATED_AHEAD, verdict(EventPartSignature.Author.OWN, ok = false, ahead = true, legacyForm = false))
        // The legacy form is not tried: the clock fails it the same way.
        assertEquals(0, legacyTried)
        assertEquals(2, dateAsked)
        // Not dated ahead: a failure as before.
        assertEquals(EventPartSignature.Verdict.NOT_VERIFIED, verdict(EventPartSignature.Author.OWN, ok = false, ahead = false))
        assertEquals(1, legacyTried)
        // Someone else's part was never checkable here, whatever its date; a verified one or one with no key to check it
        // with is as before. None of them asks for the date.
        dateAsked = 0
        assertEquals(EventPartSignature.Verdict.NOT_CHECKED, verdict(EventPartSignature.Author.OTHER, ok = false, ahead = true))
        assertEquals(EventPartSignature.Verdict.NOT_CHECKED, verdict(EventPartSignature.Author.UNKNOWN, ok = false, ahead = true))
        assertEquals(EventPartSignature.Verdict.VERIFIED, verdict(EventPartSignature.Author.OWN, ok = true, ahead = true))
        assertEquals(EventPartSignature.Verdict.NO_KEYS, verdict(EventPartSignature.Author.OWN, ok = null, ahead = true))
        assertEquals(0, dateAsked)
        // Without a date rule given, as before.
        assertEquals(
            EventPartSignature.Verdict.NOT_VERIFIED,
            EventPartSignature.verdict("sig", EventPartSignature.Author.OWN, false, { false }, { false })
        )
        // A check not made: a debug line of its own, neither NO_KEYS' nor a failure's.
        assertFalse(EventPartSignature.warns(EventPartSignature.Verdict.DATED_AHEAD))
        assertEquals(
            "Event part of event=evt123 (type 3, cal=cal456) was not checked: its signature is dated after this phone's clock, " +
                "which takes it for expired; its next read after that date checks it",
            EventPartSignature.logLine(EventPartSignature.Verdict.DATED_AHEAD, "evt123", 3, "cal456", 0)
        )
    }

    /** An armored detached v4 signature made at [created] (Unix seconds) as GopenPGP lays one out; a made-up signature value. */
    private fun signedAt(created: Long): String {
        fun u16(n: Int) = byteArrayOf((n shr 8).toByte(), n.toByte())
        fun u32(n: Long) = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
        val hashed = byteArrayOf(5, 0x82.toByte()) + u32(created)
        val body = byteArrayOf(4, 1, 22, 10) + u16(hashed.size) + hashed + u16(0) + byteArrayOf(0x12, 0x34) + ByteArray(66) { 7 }
        val packet = byteArrayOf(0xC2.toByte(), body.size.toByte()) + body
        return "-----BEGIN PGP SIGNATURE-----\n\n" + Base64.getEncoder().encodeToString(packet) + "\n=AAAA\n-----END PGP SIGNATURE-----"
    }

    @Test
    fun `the date is the signature's own, read as the contacts side reads it, two days ahead at most`() {
        val now = 1_767_225_600L
        // The rule the decryptor and the passphrase check pass, with the clock read before the check.
        fun ahead(signature: String) = ContactCardSignature.datedAheadOfClock(SignatureTimes.created(signature), now)
        fun verdict(created: Long) = EventPartSignature.verdict(
            signedAt(created), EventPartSignature.Author.OWN, false, { false }, { false }, { ahead(it) }
        )
        assertEquals(EventPartSignature.Verdict.DATED_AHEAD, verdict(now + 90))
        assertEquals(EventPartSignature.Verdict.DATED_AHEAD, verdict(now + ContactCardSignature.CLOCK_AHEAD_LIMIT_S))
        // Further ahead no clock explains it: a failure as any other. Made before the clock: a failure too.
        assertEquals(EventPartSignature.Verdict.NOT_VERIFIED, verdict(now + ContactCardSignature.CLOCK_AHEAD_LIMIT_S + 1))
        assertEquals(EventPartSignature.Verdict.NOT_VERIFIED, verdict(now))
        assertEquals(EventPartSignature.Verdict.NOT_VERIFIED, verdict(now - 90))
        // A signature whose date does not read is no reason to wait.
        assertEquals(
            EventPartSignature.Verdict.NOT_VERIFIED,
            EventPartSignature.verdict("not armored", EventPartSignature.Author.OWN, false, { false }, { false }, { ahead(it) })
        )
    }

    @Test
    fun `the legacy form is what older clients signed, found as Proton's web finds it`() {
        val cr = "\r"
        val lf = "\n"
        val crlf = cr + lf
        // Proton's web: a space before CRLF, or a line feed without its carriage return.
        assertTrue(EventPartSignature.needsLegacy("BEGIN:VCALENDAR${lf}END:VCALENDAR"))
        assertTrue(EventPartSignature.needsLegacy("SUMMARY:x ${crlf}END:VEVENT"))
        assertFalse(EventPartSignature.needsLegacy("BEGIN:VCALENDAR${crlf}SUMMARY:x${crlf}END:VCALENDAR$crlf"))
        // OpenPGP.js removeTrailingSpaces (spaces, tabs and carriage returns at each line's end), its lines then joined
        // by CRLF as its text canonicalisation does; a carriage return inside a line stays.
        assertEquals(
            "BEGIN:VEVENT${crlf}SUMMARY:a${cr}b${crlf}DESCRIPTION:x${crlf}END:VEVENT",
            EventPartSignature.legacyText("BEGIN:VEVENT \t${lf}SUMMARY:a${cr}b ${crlf}DESCRIPTION:x${lf}END:VEVENT")
        )
        assertEquals("A${crlf}${crlf}B", EventPartSignature.legacyText("A ${lf} ${lf}B"))
    }

    @Test
    fun `the log lines name ids and part types only, and say what happened`() {
        val warning = EventPartSignature.logLine(EventPartSignature.Verdict.NOT_VERIFIED, "evt123", 3, "cal456", 0)
        assertEquals(
            "Event part of event=evt123 (type 3, cal=cal456) was written by an address of this account, and no key of the " +
                "account verifies its signature; used all the same (B-028: logged, not refused)",
            warning
        )
        val held = EventPartSignature.logLine(EventPartSignature.Verdict.UNSIGNED, "evt123", 2, "cal456", 7)
        assertTrue(held, held.endsWith("(7 more like it in this calendar since the last such line)"))
        // Proton's web does not open such an event (decryptAndVerifyCalendarEvent throws), which the line says (F5).
        assertEquals(
            "Event part of event=evt123 (type 2, cal=cal456) came without a signature, which Proton's web refuses; " +
                "used all the same (B-028: logged, not refused)",
            EventPartSignature.logLine(EventPartSignature.Verdict.UNSIGNED, "evt123", 2, "cal456", 0)
        )
        assertEquals(
            "Event part of event=evt123 (type 2, cal=cal456) was not checked: no key of this account is open on this phone",
            EventPartSignature.logLine(EventPartSignature.Verdict.NO_KEYS, "evt123", 2, "cal456", 0)
        )
        for (verdict in EventPartSignature.Verdict.values()) {
            val line = EventPartSignature.logLine(verdict, "evt", 2, "cal", 0)
            assertFalse(line, line.contains("@"))
            assertTrue(line, line.startsWith("Event part of event=evt (type 2, cal=cal)"))
        }
        assertEquals("acct|cal|NOT_VERIFIED", EventPartSignature.logKey("acct", "cal", EventPartSignature.Verdict.NOT_VERIFIED))
    }

    @Test
    fun `at most one line an hour per calendar and kind, with the count of those held back`() {
        val throttle = EventPartSignature.LogThrottle(intervalMillis = 1_000L)
        assertEquals(0, throttle.admit("a", now = 10_000L))
        assertNull(throttle.admit("a", now = 10_001L))
        assertNull(throttle.admit("a", now = 10_999L))
        // Another calendar or kind has its own line.
        assertEquals(0, throttle.admit("b", now = 10_500L))
        // Once the interval has passed, the next line goes with the number held back since the last one.
        assertEquals(2, throttle.admit("a", now = 11_000L))
        assertNull(throttle.admit("a", now = 11_500L))
        assertEquals(1, throttle.admit("a", now = 12_000L))
        // A clock that went back never holds lines back for good.
        assertEquals(0, throttle.admit("a", now = 5_000L))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the decryptor checks both signed part types and logs the outcome instead of throwing it away`() {
        val source = File("src/main/java/me/proton/sync/crypto/CalendarDecryptor.kt").readText().replace("\r\n", "\n")
        val code = source.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString(" ").replace(Regex("\\s+"), " ")
        // No result discarded any more.
        assertFalse(code, code.contains("keyManager.verifySignature(accountName, part.data, part.signature)"))
        assertFalse(code, code.contains("keyManager.verifySignature(accountName, decrypted, part.signature)"))
        assertTrue(code, code.contains("2 -> { checkSignature(accountName, part, part.data, origin) part.data }"))
        assertTrue(code, code.contains("?: return null checkSignature(accountName, part, decrypted, origin) decrypted"))
        val check = code.substringAfter("private fun checkSignature(").substringBefore("private fun tryDecryptBinary(")
        assertTrue(check, check.contains("val author = EventPartSignature.author(part.author, origin.ownForms)"))
        // KeyManager.checkSignature tells a check not made (null) from a failed one (B-120 review F7).
        assertTrue(check, check.contains("verifies = { keyManager.checkSignature(accountName, text, it) },"))
        assertTrue(check, check.contains(
            "verifiesLegacy = { keyManager.checkSignature(accountName, EventPartSignature.legacyText(text), it) },"
        ))
        // The clock read before the checks, and the contacts side's rule on the signature's own date (2.2.10).
        val now = check.indexOf("val now = System.currentTimeMillis() / 1000")
        assertTrue(check, now >= 0 && now < check.indexOf("val verdict = EventPartSignature.verdict("))
        assertTrue(check, check.contains("datedAhead = { ContactCardSignature.datedAheadOfClock(SignatureTimes.created(it), now) }"))
        assertFalse(code, code.contains("verifySignature("))
        assertTrue(check, check.contains("signatureLog.admit( EventPartSignature.logKey(accountName, origin.calendarId, verdict),"))
        assertTrue(check, check.contains("if (EventPartSignature.warns(verdict)) SyncLog.w(TAG, line) else SyncLog.d(TAG, line)"))
        // Nothing is refused: the check returns nothing and catches whatever it meets.
        assertTrue(check, check.contains("} catch (e: Throwable) {"))
        assertTrue(code, code.contains("private val signatureLog = EventPartSignature.LogThrottle(60 * 60 * 1000L)"))
        // Every part of an event, the update's re-read of the shared parts included, knows its event and calendar.
        assertEquals(4, Regex("decryptEventPartWithMultipleKeys\\(accountName, part, \\w+, allCalendarKeys, origin\\)").findAll(code).count())
        assertTrue(code, code.contains("decryptEventPartWithMultipleKeys(accountName, part, sharedKeyPacket, 0, origin)"))
    }

    @Test
    fun `the account ring check answers null when no key is open, never true, and verifySignature is gone (F7)`() {
        val keys = File("src/main/java/me/proton/sync/crypto/KeyManager.kt").readText().replace("\r\n", "\n")
        // verifySignature answered true without a ring and false for a ring a sign-out closed meanwhile.
        assertFalse(keys, keys.contains("fun verifySignature("))
        assertFalse(keys, keys.contains("?: return true"))
        val body = keys.substringAfter("fun checkSignature(accountName: String, data: String, armoredSignature: String): Boolean? {")
            .substringBefore("\n    }\n")
        assertTrue(body, body.contains("val ring = goKeyRings[accountName] ?: return null"))
        assertTrue(body, body.contains("if (ring.verifyDetachedArmored(data, armoredSignature)) return true"))
        assertTrue(body, body.contains("return if (ring.countKeys() > 0) false else null"))
        // Nothing else of the app calls it but the event part check.
        val callers = File("src/main/java/me/proton/sync").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
            .filter { it.readText().contains("keyManager.checkSignature(") || it.readText().contains("km.checkSignature(") }
            .map { it.name }.toList()
        assertEquals(listOf("CalendarDecryptor.kt"), callers)
    }

    @Test
    fun `the notes say a calendar key others hold passes the account ring check (B-120 review F8)`() {
        val kdoc = File("src/main/java/me/proton/sync/crypto/EventPartSignature.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(kdoc, kdoc.contains("every subscriber of a holiday calendar"))
        assertTrue(kdoc, kdoc.contains("a refusal built on it would have to check against the address keys alone"))
    }

    @Test
    fun `the notes the later refuse-or-not decision is made from say what Proton's web refuses (F5)`() {
        // WebClients crypto/decrypt.ts decryptAndVerifyCalendarEvent throws for a type 2 or 3 part without a signature; only
        // a signature that does not verify is shown without refusing. The first 2.2.10 round said web refused nothing.
        val kdoc = File("src/main/java/me/proton/sync/crypto/EventPartSignature.kt").readText().replace("\r\n", "\n")
        assertFalse(kdoc, kdoc.contains("It shows the outcome and refuses nothing."))
        assertTrue(kdoc, kdoc.contains("A signed part\n * without a signature it refuses"))
        // The documents are not part of the public source, whose build runs these tests from app/ alone (DocsDashesTest):
        // without this the snapshot's build failed here (2.2.10, found with B-120).
        val manifestFile = File("../docs/PROTON_CALENDAR_MANIFEST.md")
        Assume.assumeTrue("no docs folder in this source tree", manifestFile.isFile)
        val manifest = manifestFile.readText().replace(Regex("\\s+"), " ")
        val section = manifest.substringAfter("**Event part signatures (2.2.10, the event side of B-028).**").substringBefore("### 11b-bis.")
        assertTrue(section, section.contains("\"Signed card is missing signature\", \"Encrypted and signed card is missing signature\""))
        assertFalse(section, section.contains("refuses nothing. Up to 2.2.9"))
    }
}
