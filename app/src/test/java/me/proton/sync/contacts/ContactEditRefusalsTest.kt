package me.proton.sync.contacts

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.backup.BackupSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An edit of a contact Proton has that did not reach Proton for a reason of the contact's own (ContactEditRefusals,
 * 2.2.10): a refused update (any 4xx but 401, 408, 429 and a human verification) was sent again at every sync for ever
 * while every sync reported success, with a log line only; an error the phone did not expect cleared the dirty flag, and
 * the edit never reached Proton. It now gets a refused deletion's treatment (ContactDeletionFailures, 2.2.0): it stays
 * pending, its first three failures fail their sync with the reason, and from the third a lasting notice names the
 * contact with Proton's own error. The phone keeps the user's version throughout. Made-up accounts and ids only; no
 * contact's content anywhere.
 */
class ContactEditRefusalsTest {

    private val account = "edit-refusals-a@example.test"

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt"

        /** Answers about the connection or the session, and refusals of the edit itself. */
        val PASSING = listOf(401, 408, 429, 500, 502, 503, 504)
        val REFUSING = listOf(400, 403, 404, 409, 413, 422)
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    /** The text of the function that starts with [signature], up to its closing brace at four spaces. */
    private fun body(signature: String, text: String = adapter): String {
        assertTrue("$signature not found", text.contains(signature))
        return text.substringAfter(signature).substringBefore("\n    }\n")
    }

    /** One sync's refusal of the edit of [rawId] (reportEditNotSent's steps): whether the run fails. */
    private fun refuse(prefs: FakePrefs, rawId: Long, line: String? = "Refused (HTTP 422, Proton code 2001)"): Boolean =
        ContactEditRefusals.failsRun(ContactEditRefusals.recordRefusal(prefs, account, rawId, line))

    /** The end of an upload (settleEditRefusals' steps): the prune to [pending], the verdict, what the notice names after. */
    private fun settle(prefs: FakePrefs, pending: Set<Long>, shown: Boolean): Pair<ContactDeletionFailures.Notice, Set<Long>> {
        ContactEditRefusals.retain(prefs, account) { it in pending }
        val now = ContactEditRefusals.refusedForGood(prefs, account)
        val notice = ContactEditRefusals.notice(ContactEditRefusals.noticedIds(prefs, account), now) { shown }
        ContactEditRefusals.rememberNoticed(prefs, account, now)
        return notice to now
    }

    // ---- Which answers count ----------------------------------------------------------------------------------------

    @Test
    fun `an answer about the connection or the session is no refusal, a human verification included`() {
        for (status in PASSING) {
            assertFalse("$status", ContactEditRefusals.isRefusal(status, null))
            assertFalse("$status", ContactEditRefusals.isRefusal(status, 2001))
        }
        // Proton asks every request of the account for a verification until it is done: nothing about this contact
        // (through 2.2.9 it counted as the contact's refusal).
        assertFalse(ContactEditRefusals.isRefusal(422, 9001))
        assertTrue(ContactUploadRefusals.isTransient(422, 9001))
        assertFalse(ContactUploadRefusals.isTransientHttp(422))
        for (status in REFUSING) {
            assertTrue("$status", ContactEditRefusals.isRefusal(status, null))
            assertTrue("$status", ContactEditRefusals.isRefusal(status, 2001))
        }
        // 9001 is the session's only with its 422.
        assertTrue(ContactEditRefusals.isRefusal(400, 9001))
    }

    @Test
    fun `the reason carries Proton's status, which picks the rejected-request text, and names nothing of the contact`() {
        assertEquals("Proton did not save a contact edited on this phone: HTTP 422", ContactEditRefusals.reason(422))
        assertEquals("A contact edited on this phone could not be sent to Proton", ContactEditRefusals.reason(null))
        for ((status, text) in listOf(422 to R.string.error_request_rejected, 404 to R.string.error_request_rejected,
            400 to R.string.error_request_rejected, 403 to R.string.error_session_expired)) {
            val name = "edit-reason-$status@example.test"
            SyncUtils.recordSwallowedFailure("contacts", name, ContactEditRefusals.reason(status))
            assertEquals("$status", text, SyncNotificationHelper.friendlyMessageRes(SyncUtils.consumeSwallowedFailure("contacts", name)!!, true))
        }
        // One the phone could not prepare shows the unexpected-error text.
        assertEquals(R.string.error_unexpected, SyncNotificationHelper.friendlyMessageRes(ContactEditRefusals.reason(null), true))
    }

    @Test
    fun `the notice's line is Proton's own error, cleaned, then the status and the Code`() {
        assertEquals("Invalid value (HTTP 422, Proton code 2001)", ContactEditRefusals.noticeReason(422, 2001, "Invalid value"))
        assertEquals("HTTP 404", ContactEditRefusals.noticeReason(404, null, null))
        assertEquals("HTTP 422, Proton code 2001", ContactEditRefusals.noticeReason(422, 2001, "  "))
        // One line, no markup, no address (ProtonApiError.clean).
        assertEquals(
            "Bad <address> in card (HTTP 422, Proton code 2001)",
            ContactEditRefusals.noticeReason(422, 2001, "<b>Bad</b>\nfriend@example.test in card")
        )
    }

    // ---- When a run fails -------------------------------------------------------------------------------------------

    @Test
    fun `a refused edit fails its first three syncs, then only the lasting notice tells of it`() {
        assertEquals(3, ContactEditRefusals.MAX_REPORTED_REFUSALS)
        assertEquals(ContactDeletionFailures.MAX_REPORTED_REFUSALS, ContactEditRefusals.MAX_REPORTED_REFUSALS)
        assertFalse(ContactEditRefusals.failsRun(0))
        for (n in 1..3) assertTrue("$n", ContactEditRefusals.failsRun(n))
        for (n in listOf(4, 5, 100)) assertFalse("$n", ContactEditRefusals.failsRun(n))
        val prefs = FakePrefs()
        assertEquals(listOf(true, true, true, false, false), List(5) { refuse(prefs, 12) })
        assertEquals(mapOf(12L to 5), ContactEditRefusals.strikesOf(prefs, account))
        assertEquals(setOf(12L), ContactEditRefusals.refusedForGood(prefs, account))
    }

    @Test
    fun `the counts are per contact and per account, and the latest line is kept`() {
        val prefs = FakePrefs()
        refuse(prefs, 12, "first")
        refuse(prefs, 12, "second")
        refuse(prefs, 40, null)
        ContactEditRefusals.recordRefusal(prefs, "other@example.test", 12, "other")
        assertEquals(mapOf(12L to 2, 40L to 1), ContactEditRefusals.strikesOf(prefs, account))
        assertEquals(mapOf(12L to "second"), ContactEditRefusals.reasonsOf(prefs, account))
        assertEquals(mapOf(12L to 1), ContactEditRefusals.strikesOf(prefs, "other@example.test"))
        // A failure with no line takes the older one away: the notice never shows a reason of another failure.
        refuse(prefs, 12, null)
        assertEquals(emptyMap<Long, String>(), ContactEditRefusals.reasonsOf(prefs, account))
        assertFalse(prefs.contains(SyncPreferences.contactEditReasonsKey(account)))
        // A line may hold colons.
        refuse(prefs, 40, "Code: 2001: bad")
        assertEquals(mapOf(40L to "Code: 2001: bad"), ContactEditRefusals.reasonsOf(prefs, account))
    }

    @Test
    fun `an edit that reached Proton forgets its failures, and one no longer pending is pruned`() {
        val prefs = FakePrefs()
        repeat(3) { refuse(prefs, 12) }
        refuse(prefs, 40)
        ContactEditRefusals.forget(prefs, account, 12)
        assertEquals(mapOf(40L to 1), ContactEditRefusals.strikesOf(prefs, account))
        assertEquals(setOf(40L), ContactEditRefusals.reasonsOf(prefs, account).keys)
        // Nothing to drop: nothing is written.
        val before = HashMap(prefs.values)
        ContactEditRefusals.retain(prefs, account) { true }
        assertEquals(before, prefs.values)
        ContactEditRefusals.retain(prefs, account) { it != 40L }
        assertFalse(prefs.contains(SyncPreferences.contactEditStrikesKey(account)))
        assertFalse(prefs.contains(SyncPreferences.contactEditReasonsKey(account)))
        // After a cleared count a new refusal starts over: its first fails the run again.
        assertTrue(refuse(prefs, 40))
    }

    // ---- The lasting notice from the third failure on ---------------------------------------------------------------

    @Test
    fun `the notice comes with the third failure, stays while the edit is pending, and goes once it reached Proton`() {
        val prefs = FakePrefs()
        val pending = setOf(12L)
        repeat(2) {
            assertTrue(refuse(prefs, 12))
            assertEquals(ContactDeletionFailures.Notice.CANCEL to emptySet<Long>(), settle(prefs, pending, shown = false))
        }
        assertTrue(refuse(prefs, 12))
        assertEquals(ContactDeletionFailures.Notice.POST to setOf(12L), settle(prefs, pending, shown = false))
        // Later refusals fail no sync, and the notice is not posted again: shown or dismissed, it is left as it is.
        assertFalse(refuse(prefs, 12))
        assertEquals(ContactDeletionFailures.Notice.KEEP to setOf(12L), settle(prefs, pending, shown = true))
        assertEquals(ContactDeletionFailures.Notice.KEEP to setOf(12L), settle(prefs, pending, shown = false))
        // A second contact joins: posted with both.
        repeat(3) { refuse(prefs, 40) }
        assertEquals(ContactDeletionFailures.Notice.POST to setOf(12L, 40L), settle(prefs, setOf(12L, 40L), shown = false))
        // One reaches Proton: brought up to date while shown.
        ContactEditRefusals.forget(prefs, account, 40)
        assertEquals(ContactDeletionFailures.Notice.POST to setOf(12L), settle(prefs, pending, shown = true))
        // The last one is no longer pending (Proton's version taken in a two-sided edit, or deleted): withdrawn.
        assertEquals(ContactDeletionFailures.Notice.CANCEL to emptySet<Long>(), settle(prefs, emptySet(), shown = true))
        assertFalse(prefs.contains(SyncPreferences.contactEditNoticedKey(account)))
    }

    @Test
    fun `what the notice named is kept by an upload that stopped before it was settled`() {
        val prefs = FakePrefs()
        repeat(3) { refuse(prefs, 12) }
        // The upload of the third refusal stopped before its end: nothing named yet, so the next one posts it.
        repeat(1) { refuse(prefs, 12) }
        assertEquals(ContactDeletionFailures.Notice.POST to setOf(12L), settle(prefs, setOf(12L), shown = false))
        ContactEditRefusals.forgetNoticed(prefs, account)
        assertEquals(emptySet<Long>(), ContactEditRefusals.noticedIds(prefs, account))
        assertEquals(ContactDeletionFailures.Notice.POST to setOf(12L), settle(prefs, setOf(12L), shown = false))
        assertEquals("12", prefs.getString(SyncPreferences.contactEditNoticedKey(account), null))
    }

    @Test
    fun `the keys belong to their account, go with a removal, move with a rename, and never reach a backup`() {
        val keys = listOf(
            SyncPreferences.contactEditStrikesKey(account) to "contact_edit_strikes_",
            SyncPreferences.contactEditReasonsKey(account) to "contact_edit_reasons_",
            SyncPreferences.contactEditNoticedKey(account) to "contact_edit_noticed_",
            SyncPreferences.contactEditUnansweredKey(account) to "contact_edit_unanswered_",
        )
        for ((key, prefix) in keys) {
            assertEquals(prefix + account, key)
            assertTrue(prefix, SyncPreferences.ACCOUNT_SCOPED_PREFIXES.contains(prefix))
            assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
            assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
            assertEquals(emptyMap<String, String>(), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf(account)))
            assertEquals(prefix + "renamed", SyncPreferences.renamedAccountKey(key, account, "renamed"))
            assertFalse(key, BackupSettings.isExportable(key))
        }
    }

    // ---- A server error Proton goes on giving (2.2.12) ----------------------------------------------------------------

    private val hour = ContactReadFailures.SPACING_MS

    /** One upload at [now] whose edits [codes] met these server errors, of [sent] in all: whether it fails, and the notice. */
    private fun upload(prefs: FakePrefs, codes: Map<Long, Int>, now: Long, sent: Int = codes.size): Pair<Int?, Pair<ContactDeletionFailures.Notice, Set<Long>>> {
        val errors = codes.mapValues { (_, code) -> ContactEditRefusals.ServerError(code, "Proton's copy could not be read (HTTP $code)", "HTTP $code") }
        val failing = ContactEditRefusals.settleServerErrors(prefs, account, errors, ContactReadFailures.Asked(sent, 100), now)
        return failing?.httpCode to settle(prefs, codes.keys, shown = true)
    }

    @Test
    fun `an edit of a contact Proton cannot give fails the first syncs only, then the notice names it until it goes up`() {
        val prefs = FakePrefs()
        val one = mapOf(12L to 500)
        val none = ContactDeletionFailures.Notice.CANCEL to emptySet<Long>()
        assertEquals(500 to none, upload(prefs, one, hour * 10))
        // Android's own retry, minutes later.
        assertEquals(500 to none, upload(prefs, one, hour * 10 + 60_000))
        assertEquals(1, ContactEditRefusals.strikesOf(prefs, account)[12L])
        assertEquals(500 to none, upload(prefs, one, hour * 11))
        assertEquals(null to (ContactDeletionFailures.Notice.POST to setOf(12L)), upload(prefs, one, hour * 12))
        assertEquals(mapOf(12L to "HTTP 500"), ContactEditRefusals.reasonsOf(prefs, account))
        assertEquals(null to (ContactDeletionFailures.Notice.KEEP to setOf(12L)), upload(prefs, one, hour * 13))
        // Proton answers again, and the edit goes up: every trace goes (editReachedProton).
        ContactEditRefusals.forget(prefs, account, 12L)
        assertEquals(none, settle(prefs, emptySet(), shown = true))
        assertTrue("${prefs.values}", prefs.values.isEmpty())
    }

    @Test
    fun `several edits at once count as several contacts of a download do`() {
        val prefs = FakePrefs()
        val two = mapOf(12L to 500, 13L to 503)
        repeat(24) { assertEquals(500, upload(prefs, two, hour * (10 + it)).first) }
        assertNull(upload(prefs, two, hour * 34).first)
        val many = (1L..30L).associateWith { 503 }
        val other = FakePrefs()
        repeat(100) { assertEquals(503, upload(other, many, hour * (10 + it)).first) }
        assertEquals(emptyMap<Long, Int>(), ContactEditRefusals.strikesOf(other, account))
    }

    @Test
    fun `a server error to the read of Proton's copy or to the update is settled once the loop is done, and the edit stays`() {
        val hold = squash(code(body("private fun holdEditOfUnreadableCopy(")))
        val read = hold.indexOf("if (e.httpCode != null && ContactReadFailures.isServerError(e.httpCode)) { tally.serverErrors[rawContactId] = ")
        assertTrue(hold, read >= 0 && read < hold.indexOf("if (e.transient) {"))
        val update = squash(code(body("private fun settleUpdateFailure(")))
        val sent = update.indexOf("if (ContactReadFailures.isServerError(code)) {")
        assertTrue(update, sent >= 0 && sent < update.indexOf("if (!ContactEditRefusals.isRefusal(code, protonCode)) {"))
        assertTrue(update, update.contains("tally.serverErrors[rawContactId] = ContactEditRefusals.ServerError("))
        val settle = squash(code(body("private fun settleServerErrors(")))
        assertTrue(settle, settle.trimEnd().endsWith(
            "if (failing == null) return syncResult.stats.numIoExceptions++ SyncUtils.recordSwallowedFailure(\"contacts\", parentAccountName, failing.reason, failing.cause)"
        ))
        assertFalse(settle, settle.contains("clearContactDirtyFlag"))
    }

    // ---- Where it is wired ------------------------------------------------------------------------------------------

    @Test
    fun `a refused update counts a strike, an answer about the session fails the run as before, and a sent one forgets`() {
        val modified = squash(code(body("private suspend fun uploadModifiedContact(")))
        assertTrue(modified, modified.contains(
            "} else { settleUpdateFailure(parentAccountName, syncResult, rawContactId, mapping.protonContactId, response, tally) }"
        ))
        // The success path: the flag goes (unless the contact was edited meanwhile, LegacyPhoneCopiesTest), then the failures.
        val cleared = modified.indexOf("settleUpload(provider, account, rawContactId, tally.phone) editReachedProton(parentAccountName, rawContactId, mapping.protonContactId)")
        assertTrue(modified, cleared >= 0 && cleared < modified.indexOf("settleUpdateFailure("))
        assertFalse(modified, modified.contains("isTransientHttp("))
        val settle = squash(code(body("private fun settleUpdateFailure(")))
        assertTrue(settle, settle.contains("val error = me.proton.sync.api.ProtonApiError.parse(errorBody) val protonCode = error?.first"))
        assertTrue(settle, settle.contains(
            "if (!ContactEditRefusals.isRefusal(code, protonCode)) { SyncLog.w(TAG, \"Could not update contact \$protonContactId on Proton (\$detail); " +
                "it stays pending for the next sync\") syncResult.stats.numIoExceptions++ if (code != 401) { " +
                "SyncUtils.recordSwallowedFailure(\"contacts\", parentAccountName, \"Could not send an edited contact to Proton: HTTP \$code\") } return }"
        ))
        assertTrue(settle, settle.trimEnd().endsWith(
            "reportEditNotSent(parentAccountName, syncResult, rawContactId, code, ContactEditRefusals.noticeReason(code, protonCode, error?.second))"
        ))
        // Never Proton's Error in the log: a refused card write can quote the card.
        assertFalse(settle, Regex("SyncLog\\.[a-z]\\([^)]*error\\?\\.second").containsMatchIn(settle))
        assertFalse(settle, settle.contains("clearContactDirtyFlag"))
        assertTrue(squash(code(body("private fun editReachedProton("))).contains("ContactEditRefusals.forget("))
    }

    @Test
    fun `the run fails on the first three failures only, and nothing clears the edit's dirty flag`() {
        val report = squash(code(body("private fun reportEditNotSent(")))
        assertTrue(report, report.contains(
            "val refusals = ContactEditRefusals.recordRefusal(prefs, parentAccountName, rawContactId, noticeReason) " +
                "if (ContactEditRefusals.failsRun(refusals)) { syncResult.stats.numIoExceptions++ " +
                "SyncUtils.recordSwallowedFailure(\"contacts\", parentAccountName, ContactEditRefusals.reason(httpCode), cause) } " +
                "else { syncResult.stats.numSkippedEntries++"
        ))
        assertEquals(report, 1, Regex(Regex.escape("numIoExceptions++")).findAll(report).count())
        for (name in listOf(
            "reportEditNotSent", "settleUpdateFailure", "editReachedProton", "holdEditOfUnreadableCopy", "settleEditRefusals", "serverCardRefused",
            // The review's (2.2.10): off the upload's suspend function as well.
            "serverCopyUnreadable", "settleUnexpectedEdits", "holdUnencryptable", "contactUploadThrew",
            // The round-2 review's (R2-CNP-3): an edit of a contact Proton no longer has.
            "skipEditOfDeletedContact"
        )) {
            assertTrue(name, adapter.contains("private fun $name("))
            assertFalse(name, adapter.contains("suspend fun $name("))
            assertFalse(name, squash(code(body("private fun $name("))).contains("clearContactDirtyFlag"))
        }
    }

    @Test
    fun `a refused read of Proton's copy, an unwritable card and an error the phone did not expect count the same`() {
        val loop = squash(code(body("private suspend fun uploadDirtyContacts(")))
        assertTrue(loop, loop.contains(
            "} catch (e: ServerCardUnavailable) { holdEditOfUnreadableCopy(e, parentAccountName, syncResult, rawContactId, tally) }"
        ))
        val hold = squash(code(body("private fun holdEditOfUnreadableCopy(")))
        assertTrue(hold, hold.contains(
            "if (e.transient) { syncResult.stats.numIoExceptions++ if (e.httpCode != 401) { " +
                "SyncUtils.recordSwallowedFailure(\"contacts\", parentAccountName, e.message, e) } } else { reportEditNotSent("
        ))
        assertTrue(hold, hold.contains("e.httpCode?.let { ContactEditRefusals.noticeReason(it, e.protonCode, e.protonError) } ?: localEditReason()"))
        val refused = squash(code(body("private fun serverCardRefused(")))
        assertTrue(refused, refused.contains("transient = ContactUploadRefusals.isTransient(code, error?.first),"))
        assertTrue(squash(code(body("private fun listedCopy("))).contains(
            "val detail = response.body()?.contact ?: throw serverCardRefused(protonContactId, response)"
        ))
        // A card that will not write: a new contact counts as before, an edit now too.
        assertTrue(loop, loop.contains(
            "} else if (deleted == 0) { reportEditNotSent(parentAccountName, syncResult, rawContactId, null, localEditReason()) }"
        ))
        // An error the phone did not expect keeps the edit pending: through 2.2.9 the dirty flag was cleared here. It is
        // counted once the loop is done, by B-017's rule (settleUnexpectedEdits), after the passing ones went their way;
        // the loop's catch settles it off the suspend function (contactUploadThrew).
        assertTrue(loop, loop.contains(
            "} catch (e: Exception) { contactUploadThrew(e, account, parentAccountName, provider, syncResult, rawContactId, deleted, " +
                "mapping != null, refusedCreates, tally) }"
        ))
        val threw = squash(code(body("private fun contactUploadThrew(")))
        val last = threw.substringAfter("} else if (ContactUploadRefusals.isPassingThrow(e)) {")
        assertTrue(threw, last.length < threw.length)
        assertTrue(last, last.contains(
            "} else { SyncLog.e(TAG, \"Failed to send the edit of contact \$rawContactId; it stays pending\", e) " +
                "tally.unexpectedEdits += rawContactId to e }"
        ))
        assertFalse(loop, loop.contains("clearing dirty flag"))
        assertFalse(threw, threw.contains("clearing dirty flag") || threw.contains("clearContactDirtyFlag"))
        // Settled after the loop and the new contacts' notice, ahead of the deletions' own steps; the edits that failed
        // unexpectedly are counted first, so the notice settled next names one that was counted.
        val settled = loop.indexOf(
            "notifyRefusedCreates(parentAccountName, provider, refusedCreates) " +
                "settleUnexpectedEdits(parentAccountName, syncResult, tally.unexpectedEdits) " +
                "settleServerErrors(parentAccountName, syncResult, tally) " +
                "settleEditRefusals(parentAccountName, provider, dirtyContacts)"
        )
        assertTrue(loop, settled > 0 && settled < loop.indexOf("deleteUnmappedTombstones(account, provider, orphanedDeletedIds)"))
        assertEquals(loop, 1, Regex(Regex.escape("settleEditRefusals(")).findAll(loop).count())
        assertEquals(loop, 1, Regex(Regex.escape("settleUnexpectedEdits(")).findAll(loop).count())
    }

    // ---- The review of 2.2.10's refused edits: what else holds an edit, and how it counts ---------------------------

    @Test
    fun `what the read of Proton's copy threw decides, the connection fails the run and a card that never decrypts counts`() {
        // The connection or the device: the loop's own branch fails the run with its cause (it was skipped as "keys
        // unusable", and the run reported success).
        assertEquals(ContactEditRefusals.UnreadableCopy.PASSING, ContactEditRefusals.unreadableCopy(java.net.SocketTimeoutException("Read timed out"), false))
        assertEquals(ContactEditRefusals.UnreadableCopy.PASSING, ContactEditRefusals.unreadableCopy(java.net.UnknownHostException("made-up.example.test"), true))
        assertEquals(ContactEditRefusals.UnreadableCopy.PASSING, ContactEditRefusals.unreadableCopy(java.io.IOException("stream closed"), false))
        assertEquals(
            ContactEditRefusals.UnreadableCopy.PASSING,
            ContactEditRefusals.unreadableCopy(IllegalStateException("wrapped", java.net.ConnectException("refused")), false)
        )
        // A card that did not decrypt: a missing key is the account's (the download's rule), every key loaded the contact's.
        val undecryptable = me.proton.sync.crypto.ContactDecryptionFailed("A contact card could not be decrypted: no key", IllegalStateException("no key"))
        assertEquals(ContactEditRefusals.UnreadableCopy.KEY_MISSING, ContactEditRefusals.unreadableCopy(undecryptable, keysIncomplete = true))
        assertEquals(ContactEditRefusals.UnreadableCopy.UNDECRYPTABLE, ContactEditRefusals.unreadableCopy(undecryptable, keysIncomplete = false))
        // Anything else is an error the phone did not expect.
        assertEquals(ContactEditRefusals.UnreadableCopy.UNEXPECTED, ContactEditRefusals.unreadableCopy(IllegalStateException("odd"), false))
        assertEquals(ContactEditRefusals.UnreadableCopy.UNEXPECTED, ContactEditRefusals.unreadableCopy(NullPointerException(), true))

        val read = squash(code(body("private suspend fun preserveServerOnlyProperties(")))
        assertTrue(read, read.contains("} catch (e: Exception) { throw serverCopyUnreadable(accountName, protonContactId, e) }"))
        assertFalse(read, read.contains("EncryptionUnavailable"))
        val unreadable = squash(code(body("private fun serverCopyUnreadable(")))
        assertTrue(unreadable, unreadable.contains("when (ContactEditRefusals.unreadableCopy(e, SyncUtils.keysIncomplete(accountName))) {"))
        assertTrue(unreadable, unreadable.contains("ContactEditRefusals.UnreadableCopy.PASSING -> e"))
        // A missing key: the run fails with the decryption text, and the keys are read again by the next sync.
        val missing = unreadable.substringAfter("ContactEditRefusals.UnreadableCopy.KEY_MISSING -> {").substringBefore("ContactEditRefusals.UnreadableCopy.UNDECRYPTABLE")
        assertTrue(missing, missing.contains("SyncUtils.invalidateKeyCache(accountName)"))
        assertTrue(missing, missing.contains("\${me.proton.sync.DecryptionFailures.MARKER}"))
        assertTrue(missing, missing.contains("transient = true"))
        assertTrue(unreadable, unreadable.substringAfter("ContactEditRefusals.UnreadableCopy.UNDECRYPTABLE ->").contains("transient = false"))
        // Wrapped, so the loop never takes it for a card that will not write (IllegalArgumentException's own branch).
        assertTrue(unreadable, unreadable.contains(
            "ContactEditRefusals.UnreadableCopy.UNEXPECTED -> IllegalStateException(\"Proton's copy of contact \$protonContactId could not be read (\${e.javaClass.simpleName})\", e)"
        ))
        val missingText = "Proton's copy of contact c-1 ${me.proton.sync.DecryptionFailures.MARKER} while a key of the account is missing"
        assertEquals(R.string.error_items_undecryptable, SyncNotificationHelper.friendlyMessageRes(missingText, true))
    }

    @Test
    fun `an unexpected failure counts only when it is the only edit of its upload that failed so`() {
        assertTrue(ContactUploadRefusals.countsLocalFailures(1))
        for (n in listOf(0, 2, 3, 40)) assertFalse("$n", ContactUploadRefusals.countsLocalFailures(n))
        val settle = squash(code(body("private fun settleUnexpectedEdits(")))
        assertTrue(settle, settle.contains("val byContact = failed.distinctBy { it.first }"))
        assertTrue(settle, settle.contains(
            "if (ContactUploadRefusals.countsLocalFailures(byContact.size)) { val (rawContactId, e) = byContact.single() " +
                "reportEditNotSent(parentAccountName, syncResult, rawContactId, null, localEditReason(), e) return }"
        ))
        // Two or more: the run fails, nothing is counted toward the notice.
        val several = settle.substringAfter("return }")
        assertTrue(several, several.contains("syncResult.stats.numIoExceptions += byContact.size"))
        assertTrue(several, several.contains(
            "SyncUtils.recordSwallowedFailure(\"contacts\", parentAccountName, ContactEditRefusals.reason(null), byContact.first().second)"
        ))
        assertFalse(several, several.contains("reportEditNotSent(") || several.contains("recordRefusal("))
        assertFalse(settle, settle.contains("clearContactDirtyFlag"))
    }

    @Test
    fun `keys that cannot sign or encrypt fail the run for a new contact and count by the same rule for an edit`() {
        val loop = squash(code(body("private suspend fun uploadDirtyContacts(")))
        assertTrue(loop, loop.contains(
            "} catch (e: ContactDecryptor.EncryptionUnavailable) { holdUnencryptable(e, parentAccountName, syncResult, rawContactId, mapping != null, tally) }"
        ))
        val hold = squash(code(body("private fun holdUnencryptable(")))
        assertTrue(hold, hold.contains(
            "if (mapped) { tally.unexpectedEdits += rawContactId to e } else { syncResult.stats.numIoExceptions++ " +
                "SyncUtils.recordSwallowedFailure(\"contacts\", parentAccountName, \"Could not send a new contact to Proton\", e) }"
        ))
        // Kept in the upload's tally, not in a local of its suspend function (the ART limits).
        assertFalse(loop, loop.contains("val unexpectedEdits"))
        assertTrue(adapter.contains("val unexpectedEdits = ArrayList<Pair<Long, Exception>>()"))
        // Never a strike of a new contact (three give it up), never the flag cleared.
        assertFalse(hold, hold.contains("recordCreateRefusal(") || hold.contains("clearContactDirtyFlag"))
    }

    @Test
    fun `the connection or the device fails the run for an edit and a new contact alike, with no strike`() {
        assertTrue(ContactUploadRefusals.isPassingThrow(java.net.SocketTimeoutException("timeout")))
        assertTrue(ContactUploadRefusals.isPassingThrow(java.io.FileNotFoundException("made-up file")))
        assertTrue(ContactUploadRefusals.isPassingThrow(RuntimeException("wrapped", java.net.UnknownHostException("made-up.example.test"))))
        assertFalse(ContactUploadRefusals.isPassingThrow(IllegalStateException("odd")))
        assertFalse(ContactUploadRefusals.isPassingThrow(IllegalArgumentException("bad card")))
        assertTrue(File("src/main/java/me/proton/sync/contacts/ContactUploadRefusals.kt").readText().contains(
            "me.proton.sync.NetworkCause.of(e) != null || e is java.io.IOException || e is android.os.RemoteException"
        ))
        val threw = squash(code(body("private fun contactUploadThrew(")))
        val passing = threw.substringAfter("} else if (ContactUploadRefusals.isPassingThrow(e)) {").substringBefore("} else if (!mapped) {")
        assertTrue(threw, passing.length < threw.length)
        assertTrue(passing, passing.contains("syncResult.stats.numIoExceptions++"))
        assertTrue(passing, passing.contains(
            "if (mapped) \"Could not send an edited contact to Proton\" else \"Could not send a new contact to Proton\", e )"
        ))
        assertFalse(passing, passing.contains("recordCreateRefusal(") || passing.contains("reportEditNotSent(") || passing.contains("unexpectedEdits"))
        // The deletion's branch comes first, as before: it has its own rule (reportDeletionNotSent).
        val deletion = threw.indexOf("if (deleted == 1) { SyncLog.e(TAG, \"Failed to send the deletion of contact")
        assertTrue(threw, deletion in 0 until threw.indexOf("} else if (ContactUploadRefusals.isPassingThrow(e)) {"))
        val loop = squash(code(body("private suspend fun uploadDirtyContacts(")))
        assertFalse(loop + threw, (loop + threw).contains("e is android.os.RemoteException || e is java.io.IOException"))
    }

    @Test
    fun `a human verification is the session's for a batch of new contacts and a group's new name too`() {
        val flush = squash(code(body("private suspend fun flushBatchCreate(")))
        assertTrue(flush, flush.contains("if (ContactUploadRefusals.isTransient(code, protonCode)) {"))
        assertFalse(flush, flush.contains("isTransientHttp("))
        // Such a batch fails the run, so the verification is asked for; it is not sent one contact at a time.
        val transient = flush.substringAfter("if (ContactUploadRefusals.isTransient(code, protonCode)) {").substringBefore("if (creates.size > 1) {")
        assertTrue(transient, transient.contains("syncResult.stats.numIoExceptions++"))
        assertTrue(transient, transient.trimEnd().endsWith("return }"))
        val renames = squash(code(body("private suspend fun sendGroupRenames(")))
        assertTrue(renames, renames.contains("it.code() to me.proton.sync.api.protonErrorCode(it.errorBody()?.string())"))
        assertTrue(renames, renames.contains("if (!sent && ContactUploadRefusals.isTransient(code, answer.second)) {"))
        assertTrue(ContactUploadRefusals.isTransient(422, 9001))
        assertFalse(ContactUploadRefusals.isTransient(422, 2001))
    }

    @Test
    fun `the notice is settled from the pending edits, names each contact with its line, and keeps what it named last`() {
        val settle = squash(code(body("private fun settleEditRefusals(")))
        assertTrue(settle, settle.contains(
            "for (dc in dirtyContacts) if (dc.deleted == 0) pending.add(dc.rawContactId) ContactEditRefusals.retain(prefs, parentAccountName) { it in pending }"
        ))
        assertTrue(settle, settle.contains(
            "val notice = ContactEditRefusals.notice(ContactEditRefusals.noticedIds(prefs, parentAccountName), now) { " +
                "SyncNotificationHelper.isContactEditsRefusedShown(context, parentAccountName) }"
        ))
        assertTrue(settle, settle.contains("now.sorted().map { displayNameOf(provider, it) to lines[it] }"))
        assertTrue(settle, settle.trimEnd().endsWith("ContactEditRefusals.rememberNoticed(prefs, parentAccountName, now)"))
        assertFalse(settle, settle.contains("SyncLog"))
        // Built like the refused deletions' notice, under its own id and texts.
        val helper = File("src/main/java/me/proton/sync/SyncNotificationHelper.kt").readText().replace("\r\n", "\n")
        val post = squash(code(body("fun notifyContactEditsRefused(", helper)))
        assertTrue(post, post.contains("notificationKey = \"contacts_edit_refused_\$accountName\","))
        assertTrue(post, post.contains("title = context.getString(R.string.notification_contacts_edit_refused_title),"))
        assertTrue(post, post.contains("summary = context.getString(R.string.notification_contacts_edit_refused_summary, accountName),"))
        // A rename takes it down and posts it again under the new name; a removed account's goes.
        val app = File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText().replace("\r\n", "\n")
        assertTrue(app.contains("me.proton.sync.contacts.ContactEditRefusals.forgetNoticed(prefsForHolds, oldParent.name)"))
        assertTrue(app.substringAfter("for (name in stale) {").contains("SyncNotificationHelper.cancelContactEditsRefused(this, name)"))
    }

    // ---- A contact Proton no longer has (review finding R2-CNP-3 of the round-2 merge) -------------------------------

    @Test
    fun `not found is a contact Proton deleted, and no refusal of the edit`() {
        // The read of Proton's copy, or the update, of a contact deleted on Proton: 404, or Code 2501 (Proton's "does not
        // exist"). Through the first 2.2.10 round each counted a strike: while the question about a large deletion waited,
        // every sync failed, and the notice said Proton still had the earlier version.
        assertTrue(ContactEditRefusals.isGone(404, null))
        assertTrue(ContactEditRefusals.isGone(422, 2501))
        assertTrue(ContactEditRefusals.isGone(400, 2501))
        assertTrue(ContactEditRefusals.isGone(404, 2001))
        for (code in REFUSING.filter { it != 404 } + PASSING) {
            assertFalse("$code", ContactEditRefusals.isGone(code, null))
            assertFalse("$code", ContactEditRefusals.isGone(code, 2001))
        }
        assertFalse("a human verification is the session's", ContactEditRefusals.isGone(422, 9001))
        assertEquals(2501, ContactEditRefusals.CODE_DOES_NOT_EXIST)
        // isRefusal still reads them as refusals: the callers ask isGone first.
        assertTrue(ContactEditRefusals.isRefusal(422, 2501))
        assertTrue(ContactEditRefusals.isRefusal(404, null))
    }

    @Test
    fun `an edit of a contact Proton no longer has is skipped with no strike, and its count goes`() {
        val prefs = FakePrefs()
        // A count met before Proton deleted it (refused three times): named in the notice.
        repeat(3) { refuse(prefs, 12L) }
        assertEquals(setOf(12L), ContactEditRefusals.refusedForGood(prefs, account))
        // skipEditOfDeletedContact's own step: the count goes, so the next settle takes it out of the notice.
        ContactEditRefusals.forget(prefs, account, 12L)
        assertEquals(emptyMap<Long, Int>(), ContactEditRefusals.strikesOf(prefs, account))
        assertEquals(emptyMap<Long, String>(), ContactEditRefusals.reasonsOf(prefs, account))
        // Wired: both answers are asked first, a skip counts nothing but a skipped entry, and the flag stays.
        val update = squash(code(body("private fun settleUpdateFailure(")))
        val gone = update.indexOf(
            "if (ContactEditRefusals.isGone(code, protonCode)) { skipEditOfDeletedContact(parentAccountName, syncResult, rawContactId, " +
                "\"Proton no longer has contact \$protonContactId (\$detail)\") return }"
        )
        assertTrue(update, gone >= 0 && gone < update.indexOf("if (!ContactEditRefusals.isRefusal(code, protonCode)) {"))
        val hold = squash(code(body("private fun holdEditOfUnreadableCopy(")))
        // Ahead of every other branch, that of a copy changed on Proton while the run worked included (ContactsRunNotesTest).
        assertTrue(hold, hold.contains(
            "if (e.gone) { skipEditOfDeletedContact(parentAccountName, syncResult, rawContactId, e.message) return } if (e.newer) {"
        ))
        assertTrue(hold, hold.indexOf("if (e.newer) {") < hold.indexOf("SyncLog.w(TAG, \"Holding contact \$rawContactId for a later sync: \${e.message}\")"))
        val refused = squash(code(body("private fun serverCardRefused(")))
        assertTrue(refused, refused.contains("gone = !response.isSuccessful && ContactEditRefusals.isGone(code, error?.first)"))
        val skip = squash(code(body("private fun skipEditOfDeletedContact(")))
        assertTrue(skip, skip.contains(
            "ContactEditRefusals.forget(androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName, rawContactId) " +
                "syncResult.stats.numSkippedEntries++"
        ))
        for (never in listOf("numIoExceptions", "recordRefusal", "recordSwallowedFailure", "reportEditNotSent", "clearContactDirtyFlag")) {
            assertFalse(never, skip.contains(never))
        }
    }

    @Test
    fun `a path that takes the contacts off the phone drops every count and noticed id of its account`() {
        // Review finding R2-CNP-4 of the round-2 merge (RemoteDeletionGuard.forgetHolds): every edit counted is one of a
        // contact Proton has, which those paths remove; kept, the notice named contacts no longer on the phone.
        val prefs = FakePrefs()
        repeat(3) { refuse(prefs, 12L) }
        refuse(prefs, 13L)
        ContactEditRefusals.rememberNoticed(prefs, account, setOf(12L))
        val other = "edit-refusals-b@example.test"
        ContactEditRefusals.recordRefusal(prefs, other, 12L, "line")
        ContactEditRefusals.rememberNoticed(prefs, other, setOf(12L))
        ContactEditRefusals.forgetAll(prefs, account)
        for (key in listOf(
            SyncPreferences.contactEditStrikesKey(account), SyncPreferences.contactEditReasonsKey(account),
            SyncPreferences.contactEditNoticedKey(account),
        )) assertFalse(key, prefs.values.containsKey(key))
        assertEquals(mapOf(12L to 1), ContactEditRefusals.strikesOf(prefs, other))
        assertEquals(setOf(12L), ContactEditRefusals.noticedIds(prefs, other))
    }

    @Test
    fun `the texts say the change stays on the phone and is tried again, with no dash`() {
        val xml = File("src/main/res/values/strings.xml").readText()
        assertTrue(xml.contains("<string name=\"notification_contacts_edit_refused_title\">Some contact changes could not be saved to Proton</string>"))
        val summary = Regex("<string name=\"notification_contacts_edit_refused_summary\">(.*?)</string>").find(xml)!!.groupValues[1]
        assertTrue(summary, summary.contains("%1\$s") && summary.contains("still have the earlier version") && summary.contains("tries again at every sync"))
        assertFalse(summary, summary.contains("\u2014") || summary.contains("\u2013"))
        // The translator note sits right above each string.
        for (key in listOf("notification_contacts_edit_refused_title", "notification_contacts_edit_refused_summary")) {
            val at = xml.indexOf("<string name=\"$key\">")
            assertTrue(key, xml.substring(0, at).trimEnd().endsWith("-->"))
        }
        assertNull(Regex("<string name=\"notification_contacts_edit_refused_title\">[^<]*\u2014").find(xml))
    }
}
