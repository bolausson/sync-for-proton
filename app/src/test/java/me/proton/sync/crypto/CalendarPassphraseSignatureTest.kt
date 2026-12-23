package me.proton.sync.crypto

import me.proton.sync.api.models.askedFor
import me.proton.sync.crypto.CalendarPassphraseSignature.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-028: the signature of each calendar key passphrase is checked, as Proton's web checks it (2.2.10), and a calendar whose own key
 * fails is not synced (2.2.12). Made-up ids only.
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
                "which takes it for expired; checked again at the next sync; the key is not taken and the calendar not synced",
            CalendarPassphraseSignature.logLine(Verdict.DATED_AHEAD, CALENDAR, 7, CalendarPassphraseSignature.Use.NONE)
        )
    }

    @Test
    fun `the log line names the calendar and the key, and says what becomes of the key`() {
        for (verdict in Verdict.values()) {
            val line = CalendarPassphraseSignature.logLine(verdict, CALENDAR, 12345, CalendarPassphraseSignature.Use.ALL)
            assertTrue(line, line.contains("cal=$CALENDAR") && line.contains("key 12345"))
            assertFalse(line, line.contains("@"))
        }
        for (verdict in listOf(Verdict.UNSIGNED, Verdict.NOT_VERIFIED)) {
            assertTrue(CalendarPassphraseSignature.logLine(verdict, CALENDAR, 1, CalendarPassphraseSignature.Use.NONE).contains("not taken and the calendar not synced"))
            assertTrue(CalendarPassphraseSignature.logLine(verdict, CALENDAR, 1, CalendarPassphraseSignature.Use.READ).contains("only reads"))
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
    fun `only a text in the form of a passphrase passes, whatever else the address key signed`() {
        // The review of the change: the address key signs the clear part of every event and the list of its keys, and Proton knows both with their signatures.
        for (text in listOf("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nEND:VCALENDAR", "[{\"Primary\":1,\"Flags\":3}]", "", "a b", "word", "abcdefghijklmnopq\n", "\u00e4bcdefghijklmnopq")) {
            assertFalse(text, CalendarPassphraseSignature.looksLikeAPassphrase(text))
        }
        for (genuine in listOf("q83vEjRWeJCrze8SNFZ4kKvN7xI0VniQq83vEjRWeJA=", "+/AZaz09AZaz09==", "0123456789abcdef", "a-b_c-d_e-f_g-h_")) {
            assertTrue(genuine, CalendarPassphraseSignature.looksLikeAPassphrase(genuine))
        }
        assertEquals(Verdict.NO_PASSPHRASE, CalendarPassphraseSignature.verdict(SIGNATURE, 2, { true }, aPassphrase = false))
        assertEquals(Verdict.UNSIGNED, CalendarPassphraseSignature.verdict(null, 2, { true }, aPassphrase = false))
        val check = source("crypto/KeyManager.kt").substringAfter("private fun checkPassphraseSignature(").substringBefore("\n    }\n")
        assertTrue(check, check.contains("aPassphrase = CalendarPassphraseSignature.looksLikeAPassphrase(passphrase)"))
    }

    @Test
    fun `a refusal ends when the key verified before is back, and reads the account's keys again`() {
        val unlock = source("crypto/KeyManager.kt").substringAfter("fun unlockCalendarKey(").substringBefore("\n    }\n")
        val known = unlock.indexOf("if (isPrimary) refusedCalendarKeys.remove(slot)\n            return")
        assertTrue(unlock, known in 0 until unlock.indexOf("decrypt(accountName, encryptedPassphrase)"))
        val adapter = source("calendar/CalendarSyncAdapter.kt")
        val skip = adapter.substringAfter("private fun skippedForRefusedKey(").substringBefore("\n    }\n")
        // Address keys read before this run are read again, and the key looked at once more: a share accepted meanwhile may be signed with a new one.
        val read = skip.indexOf("if (!SyncUtils.keysReadSince(account.name, runNotes?.startedMs ?: 0L) && ")
        assertTrue(skip, read in 0 until skip.indexOf("SyncUtils.ensureKeysUnlocked(account, sessionManager::signedInSession, keyManager, apiClient, TAG)"))
        // Not when the keys went meanwhile with a new sign-in, and the refusal with them: nothing of the run would open, and it would call itself done.
        assertTrue(skip, skip.replace(Regex("\\s+"), " ").contains("if (keyManager.hasAddressKeys(account.name)) return false SyncUtils.recordSwallowedFailure("))
        assertTrue(source("SyncUtils.kt").contains("keysIncompleteByAccount[accountName] = true\n        keyManager.clearKeyRing(accountName)"))
        // Nor does a full re-sync empty a calendar that would not come back.
        assertTrue(source("settings/SyncSettingsActivity.kt").contains("getBoolean(SyncPreferences.calendarKeyRefusedKey(account.name), false)) {"))
        // The calendar asked for, not the one a key in the answer names.
        fun key(json: String) = com.google.gson.Gson().fromJson(json, me.proton.sync.api.models.CalendarKey::class.java)
        val whole = key("""{"ID":"k","CalendarID":"another","PrivateKey":"p","PassphraseID":"s","Flags":3}""")
        assertEquals(listOf("asked", "another"), listOf(whole, key("""{"ID":"k","CalendarID":"another"}""")).askedFor("asked").map { it.calendarId })
        assertTrue(adapter.contains("return response.body()?.keys.orEmpty().askedFor(calendarId)"))
        assertTrue(source("backup/CalendarBackupBuilder.kt").contains(".askedFor(calId)"))
        // And once the calendar's own key is verified.
        assertTrue(unlock, unlock.lastIndexOf("if (isPrimary) refusedCalendarKeys.remove(slot)") > unlock.indexOf("throw CalendarPassphraseSignature.Refused(calendarId)"))
        // Once a run, however many calendars are refused, and once more at the next sync.
        assertTrue(skip, skip.contains("runNotes?.mayReadKeysAgain() != false"))
        val notes = me.proton.sync.calendar.CalendarRunNotes()
        assertTrue(notes.mayReadKeysAgain())
        assertFalse(notes.mayReadKeysAgain())
        val end = adapter.substringAfter("private fun noteKeysInDoubt(").substringBefore("\n    }\n")
        assertTrue(end, end.contains("if (notes.keysInDoubt) SyncUtils.invalidateKeyCache(account.name)"))
        // Kept across the app's end; only a clean run that refused none takes it back.
        assertTrue(end, end.contains("if (!notes.keysInDoubt && !clean) return"))
        assertTrue(adapter.contains("noteKeysInDoubt(account, notes, clean = err == null && !syncResult.hasError())"))
        // The packets older versions kept are not always the one the event was read with.
        assertTrue(adapter.contains("calendarEventSyncDao.forgetKeyPackets(account.name)"))
    }

    @Test
    fun `what only the user can put right is shown, and is no failed run for Android`() {
        // The review of the change: a failed run makes Android wait up to an hour with every change of the account's other calendars.
        val notes = me.proton.sync.calendar.CalendarRunNotes()
        assertEquals(null, notes.attention)
        notes.needsAttention("first", "cal")
        notes.needsAttention("second")
        assertEquals("first", notes.attention)
        assertTrue(notes.isSetAside("cal"))
        assertFalse(notes.isSetAside("other"))
        val adapter = source("calendar/CalendarSyncAdapter.kt")
        assertTrue(adapter.contains("if (runNotes?.isSetAside(calInfo.id) == true) continue"))
        assertTrue(adapter.contains("attention = notes.attention,"))
        // Events that wait for the key go up later as the re-sync's, with no emails: its record stays.
        assertTrue(adapter.contains("if (notes.attention == null) resyncPreparedLeft(account, provider, record) else null"))
        val may = adapter.substringAfter("private fun refusalMayPass(").substringBefore("\n    }\n")
        // Tried again only where that helps: a key of the account is missing here, or the phone's clock runs behind.
        assertTrue(may, may.indexOf("needsAttention(") > may.indexOf("Verdict.DATED_AHEAD) {") && may.indexOf("Verdict.DATED_AHEAD) {") > may.indexOf("if (SyncUtils.keysIncomplete(account.name)) {"))
        val saved = source("SyncUtils.kt").substringAfter("internal fun savePostSyncResult(").replace(Regex("\\s+"), " ")
        assertTrue(saved.contains("SyncPreferences.lastSyncErrorMsgKey(syncType, parentAccountName), attention) .apply() SyncNotificationHelper.notifyFailure(context, parentAccountName, syncType, attention)"))
        // The backup says that such a calendar is missing, where it wrote a file without events.
        assertTrue(source("backup/CalendarBackupBuilder.kt").replace(Regex("\\s+"), " ").contains("if (keyRefused(accountName, cal.id)) { SyncLog.w("))
        assertTrue(source("backup/BackupDataExporter.kt").contains("keyManager::calendarKeyRefused, SyncUtils::keysIncomplete, patience)"))
    }

    @Test
    fun `an edit goes up under the key the event was read with`() {
        val adapter = source("calendar/CalendarSyncAdapter.kt")
        assertTrue(adapter.contains("sharedKeyPacket = event.sharedKeyPacket?.let { event.readKeyPacket },"))
        assertFalse(adapter.contains("sharedKeyPacket = event.sharedKeyPacket,"))
        assertEquals(2, Regex("""val sharedKeyPacket = event\.readKeyPacket""").findAll(source("crypto/CalendarDecryptor.kt")).count())
        // As Proton's web chooses: the address's packet before the calendar's.
        fun event(json: String) = com.google.gson.Gson().fromJson(json, me.proton.sync.api.models.CalendarEventDetail::class.java)
        assertEquals("a", event("""{"AddressKeyPacket":"a","SharedKeyPacket":"s"}""").readKeyPacket)
        assertEquals("s", event("""{"SharedKeyPacket":"s"}""").readKeyPacket)
        assertEquals(null, event("{}").readKeyPacket)
    }

    @Test
    fun `a calendar's own key is used only when it is verified, an older one still reads`() {
        fun use(verdict: Verdict, primary: Boolean) = CalendarPassphraseSignature.use(verdict, primary)
        for (primary in listOf(true, false)) assertEquals(CalendarPassphraseSignature.Use.ALL, use(Verdict.VERIFIED, primary))
        for (verdict in Verdict.values().toList() - Verdict.VERIFIED) {
            assertEquals("$verdict", CalendarPassphraseSignature.Use.NONE, use(verdict, primary = true))
            // Refused, it would take the texts of old events off the phone; nothing is encrypted to it.
            assertEquals("$verdict", CalendarPassphraseSignature.Use.READ, use(verdict, primary = false))
        }
    }

    @Test
    fun `a refused calendar is neither read nor written, and the user is told what to do`() {
        val adapter = source("calendar/CalendarSyncAdapter.kt")
        val prepared = adapter.indexOf("if (skippedForRefusedKey(account, calInfo, calKeys, calPassphrases, displayName)) return null")
        assertTrue(prepared in 0 until adapter.indexOf("return CalendarJob(calInfo, androidCalId, calKeys, calPassphrases, isExternalCalendar, displayName)"))
        val context = adapter.substringAfter("private suspend fun prepareCalendarUploadContext(").substringBefore("return CalendarUploadContext(")
        assertTrue(context, context.contains("if (keyManager.calendarKeyRefused(account.name, protonCalendarId)) {"))
        val messages = source("SyncNotificationHelper.kt")
        for (line in listOf("KeyAttention.CALENDAR_KEY)) return R.string.error_calendar_key", "KeyAttention.ADDRESS_KEY)) return R.string.error_address_key")) assertTrue(line, messages.contains(line))
        // Never read as another failure, whatever word of a reason a keyword looks for.
        for (reason in listOf(KeyAttention.CALENDAR_KEY, KeyAttention.ADDRESS_KEY)) for (retries in listOf(true, false)) {
            val shown = me.proton.sync.SyncNotificationHelper.friendlyMessageRes("Something: $reason", retries)
            assertEquals(if (reason == KeyAttention.CALENDAR_KEY) me.proton.sync.R.string.error_calendar_key else me.proton.sync.R.string.error_address_key, shown)
        }
    }

    @Test
    fun `an account says that a calendar waits for a key of its address, and only then`() {
        val (own, unusable) = setOf("own@example.test") to setOf("import@example.test")
        assertTrue(KeyAttention.waits(listOf("import@example.test" to true), own, unusable))
        // Shared with somebody, or with the account's own other address, which writes to it.
        assertTrue(KeyAttention.waits(listOf("friend@example.test" to true, "import@example.test" to true), own, unusable))
        assertFalse(KeyAttention.waits(listOf("own@example.test" to true, "import@example.test" to true), own, unusable))
        // Only to be looked at, or not of such an address.
        assertFalse(KeyAttention.waits(listOf("import@example.test" to false), own, unusable))
        assertFalse(KeyAttention.waits(listOf("friend@example.test" to true), own, unusable))
        assertFalse(KeyAttention.waits(emptyList(), own, unusable))
        // An address counts only when each of its active keys is one the app cannot send with.
        assertTrue(source("crypto/KeyManager.kt").contains(".filterValues { keys -> keys.all { it.id in decryptOnly || notSigned[it.id] == true } }.keys"))
        assertEquals(null, KeyAttention.fixture)
    }

    @Test
    fun `the decrypted passphrase is checked before its key is used`() {
        val keys = source("crypto/KeyManager.kt")
        val unlock = keys.substringAfter("fun unlockCalendarKey(").substringBefore("\n    }\n")
        val decrypt = unlock.indexOf("decrypt(accountName, encryptedPassphrase)")
        val check = unlock.indexOf("checkPassphraseSignature(accountName, calendarId, armoredCalendarKey.hashCode(), passphrase, passphraseSignature, isPrimary)")
        assertTrue("the check is gone", check >= 0)
        assertTrue("the check must follow the decrypt and come before the key goes into the ring",
            check in decrypt until unlock.indexOf("addKeyToGoRing("))
        // Refused before the key goes anywhere, and an older one never becomes the key events are written to.
        val refused = unlock.indexOf("throw CalendarPassphraseSignature.Refused(calendarId)")
        assertTrue(unlock, refused in check until unlock.indexOf("addKeyToGoRing("))
        assertTrue(unlock, unlock.indexOf("if (use == CalendarPassphraseSignature.Use.READ) {") in unlock.indexOf("addKeyToGoRing(") until unlock.indexOf("goCalendarRings.put("))
        // The check itself throws nothing: one that breaks off verified nothing.
        val body = keys.substringAfter("private fun checkPassphraseSignature(").substringBefore("\n    }\n")
        assertFalse(body, body.contains("throw "))
        assertTrue(body, body.contains("CalendarPassphraseSignature.Verdict.NOT_VERIFIED\n        }.let {"))
        // Against every address key of this account that opened, one ring per key: its own only, not those of an account
        // whose name starts with this one's and a colon (2.2.10, AccountKeyNames, KeyRingSignOutTest).
        assertTrue(body, body.contains("val others = otherAccountNames(accountName)\n        val addressRings = goAddressSigningRingsByKey.entries\n" +
            "            .filter { AccountKeyNames.owns(it.key, accountName, AccountKeyNames.Shape.ADDRESS_KEY, others) }.map { it.value }"))
        // The clock read before the check, and the contacts side's rule on the signature's own date (2.2.10).
        val now = body.indexOf("val now = System.currentTimeMillis() / 1000")
        assertTrue(body, now >= 0 && now < body.indexOf("CalendarPassphraseSignature.verdict("))
        assertTrue(body, body.replace(Regex("\\s+"), " ").contains("verifies = { armored -> addressRings.any { it.verifyDetachedArmored(passphrase, armored) } || " +
            "OldTokenSignature.madeByOne(parts.flatten(), passphrase, armored, now) },"))
        assertTrue(body, body.contains("datedAhead = { ContactCardSignature.datedAheadOfClock(SignatureTimes.created(it), now) }"))
    }
}
