package me.proton.sync.calendar

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.backup.BackupSettings
import me.proton.sync.contacts.ContactDeletionFailures
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * An event created or edited on this phone whose upload did not reach Proton for a reason of the event's own
 * (EventUploadRefusals, 2.2.10). A create or an update Proton refused over HTTP (any status but the read-only calendar's
 * 400 with 2011 or 2026, and but one about the connection or the session) failed every sync for as long as it lasted, with
 * no limit; a refused read of the event an update is built on failed it with no reason at all; an update or a create
 * whose content would not encrypt cleared the dirty flag, so the user's change never reached Proton. Each now gets a
 * refused deletion's treatment (EventDeletionFailures, 2.2.0): the row stays pending, its first three failures fail their
 * sync, and from the third a lasting notice names the event with Proton's own error. Made-up accounts and ids only; no
 * event's content anywhere.
 */
class EventUploadRefusalsTest {

    private val account = "upload-refusals-a@example.test"

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"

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

    private fun count(text: String, what: String): Int = Regex(Regex.escape(what)).findAll(text).count()

    /** One sync's failure of the upload of [rowId] (reportUploadFailure's steps): whether the run fails. */
    private fun refuse(prefs: FakePrefs, rowId: Long, line: String? = "Refused (HTTP 422, Proton code 2001)"): Boolean =
        EventUploadRefusals.failsRun(EventUploadRefusals.recordRefusal(prefs, account, rowId, line))

    /** The end of an upload (settleEventUploadRefusals' steps) for [rows]: the verdict, and what the notice names after. */
    private fun settle(prefs: FakePrefs, rows: List<DirtyRow>, shown: Boolean): Pair<ContactDeletionFailures.Notice, Set<Long>> {
        val pending = EventUploadRefusals.pendingOf(rows)
        EventUploadRefusals.retain(prefs, account) { it in pending }
        val now = EventUploadRefusals.refusedForGood(prefs, account)
        val notice = EventUploadRefusals.notice(EventUploadRefusals.noticedIds(prefs, account), now) { shown }
        EventUploadRefusals.rememberNoticed(prefs, account, now)
        return notice to now
    }

    private fun row(id: Long, deleted: Boolean = false, originalId: Long? = null) =
        DirtyRow(androidEventId = id, androidCalId = 1, deleted = if (deleted) 1 else 0, originalId = originalId)

    // ---- Which answers count ----------------------------------------------------------------------------------------

    @Test
    fun `an answer about the connection or the session is no refusal, a human verification included`() {
        for (status in PASSING) assertFalse("$status", EventUploadRefusals.isRefusal(status, null))
        assertFalse(EventUploadRefusals.isRefusal(422, 9001))
        for (status in REFUSING) assertTrue("$status", EventUploadRefusals.isRefusal(status, 2001))
        // The read-only calendar's 400 is one too; the caller gives it up before it counts (retireRefusedUpload).
        assertTrue(EventUploadRefusals.isRefusal(400, 2011))
    }

    @Test
    fun `the reason keeps Proton's status, which picks the rejected-request text`() {
        val reason = uploadSwallowedFailure("update an event on Proton", 422, "{\"Code\":2001,\"Error\":\"Invalid input\"}")
        assertEquals("Could not update an event on Proton: HTTP 422 (Code 2001: Invalid input)", reason)
        for ((text, expected) in listOf(
            reason to R.string.error_request_rejected,
            uploadSwallowedFailure("read an event edited on this phone from Proton", 404, "no body") to R.string.error_request_rejected,
            uploadSwallowedFailure("save an event to Proton", 409, "no body") to R.string.error_request_rejected,
            "Could not prepare an event created on this phone for Proton" to R.string.error_unexpected,
        )) {
            val name = "upload-reason-${text.hashCode()}@example.test"
            SyncUtils.recordSwallowedFailure("calendar", name, text)
            assertEquals(text, expected, SyncNotificationHelper.friendlyMessageRes(SyncUtils.consumeSwallowedFailure("calendar", name)!!, true))
        }
        assertEquals("Invalid input (HTTP 422, Proton code 2001)", EventUploadRefusals.noticeReason(422, 2001, "Invalid input"))
        assertEquals("HTTP 409", EventUploadRefusals.noticeReason(409, null, null))
    }

    // ---- When a run fails, and the notice ---------------------------------------------------------------------------

    @Test
    fun `a refused upload fails its first three syncs, then the lasting notice names it until it reaches Proton`() {
        assertEquals(EventDeletionFailures.MAX_REPORTED_REFUSALS, EventUploadRefusals.MAX_REPORTED_REFUSALS)
        val prefs = FakePrefs()
        val rows = listOf(row(31))
        repeat(2) {
            assertTrue(refuse(prefs, 31))
            assertEquals(ContactDeletionFailures.Notice.CANCEL to emptySet<Long>(), settle(prefs, rows, shown = false))
        }
        assertTrue(refuse(prefs, 31))
        assertEquals(ContactDeletionFailures.Notice.POST to setOf(31L), settle(prefs, rows, shown = false))
        assertFalse(refuse(prefs, 31))
        assertEquals(ContactDeletionFailures.Notice.KEEP to setOf(31L), settle(prefs, rows, shown = true))
        assertEquals(mapOf(31L to "Refused (HTTP 422, Proton code 2001)"), EventUploadRefusals.reasonsOf(prefs, account))
        // It reaches Proton (clearUploadRejectionCounter): the next settling withdraws the notice.
        EventUploadRefusals.forget(prefs, account, 31)
        assertEquals(ContactDeletionFailures.Notice.CANCEL to emptySet<Long>(), settle(prefs, rows, shown = true))
        assertFalse(prefs.contains(SyncPreferences.eventUploadStrikesKey(account)))
        assertFalse(prefs.contains(SyncPreferences.eventUploadReasonsKey(account)))
        assertFalse(prefs.contains(SyncPreferences.eventUploadNoticedKey(account)))
    }

    @Test
    fun `a row still waiting keeps its count, a parent of a pending occurrence too, a gone or deleted one loses it`() {
        // A cancelled occurrence goes up as its parent's update, while the parent row itself may be clean.
        assertEquals(setOf(5L, 4L, 7L), EventUploadRefusals.pendingOf(listOf(row(5, originalId = 4), row(6, deleted = true), row(7))))
        val prefs = FakePrefs()
        repeat(3) { refuse(prefs, 4); refuse(prefs, 6); refuse(prefs, 9) }
        val (_, now) = settle(prefs, listOf(row(5, originalId = 4), row(6, deleted = true)), shown = false)
        // 6 is a deletion now (EventDeletionFailures' own), 9 is no longer dirty: both go.
        assertEquals(setOf(4L), now)
        assertEquals(mapOf(4L to 3), EventUploadRefusals.strikesOf(prefs, account))
    }

    @Test
    fun `a path that takes the calendar data off the phone keeps only the counts of rows still on it`() {
        // Review finding R2-CNP-4 of the round-2 merge (RemoteDeletionGuard.forgetHolds): the mapped rows those paths
        // remove lose their counts, the new events made on the phone, which they spare, keep theirs; what the notice named
        // goes, so the next upload posts it again for what is left. Kept, the notice named events no longer on the phone.
        val prefs = FakePrefs()
        repeat(3) { refuse(prefs, 4); refuse(prefs, 8) }
        refuse(prefs, 9)
        EventUploadRefusals.rememberNoticed(prefs, account, setOf(4L, 8L))
        val other = "upload-refusals-b@example.test"
        EventUploadRefusals.recordRefusal(prefs, other, 4, "line")
        EventUploadRefusals.rememberNoticed(prefs, other, setOf(4L))
        // 8 and 9 are new events still on the phone; 4 was Proton's, and is gone.
        EventUploadRefusals.keepOnPhone(prefs, account, setOf(8L, 9L, 77L))
        assertEquals(mapOf(8L to 3, 9L to 1), EventUploadRefusals.strikesOf(prefs, account))
        assertEquals(setOf(8L, 9L), EventUploadRefusals.reasonsOf(prefs, account).keys)
        assertFalse(prefs.contains(SyncPreferences.eventUploadNoticedKey(account)))
        // The next upload names 8 again: nothing named, one refused for good.
        assertEquals(
            ContactDeletionFailures.Notice.POST,
            EventUploadRefusals.notice(EventUploadRefusals.noticedIds(prefs, account), EventUploadRefusals.refusedForGood(prefs, account)) { false }
        )
        // Which rows are on the phone could not be read: every count goes (such an event counts its three again).
        EventUploadRefusals.keepOnPhone(prefs, account, null)
        assertEquals(emptyMap<Long, Int>(), EventUploadRefusals.strikesOf(prefs, account))
        assertFalse(prefs.contains(SyncPreferences.eventUploadStrikesKey(account)))
        assertFalse(prefs.contains(SyncPreferences.eventUploadReasonsKey(account)))
        // Another account's stay.
        assertEquals(mapOf(4L to 1), EventUploadRefusals.strikesOf(prefs, other))
        assertEquals(setOf(4L), EventUploadRefusals.noticedIds(prefs, other))
    }

    @Test
    fun `the uploads run in parallel, and no count is lost`() {
        val prefs = FakePrefs()
        val pool = Executors.newFixedThreadPool(3)
        val start = CountDownLatch(1)
        val ids = listOf(1L, 2L, 3L)
        repeat(30) { i -> pool.execute { start.await(); EventUploadRefusals.recordRefusal(prefs, account, ids[i % 3], "line $i") } }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertEquals(mapOf(1L to 10, 2L to 10, 3L to 10), EventUploadRefusals.strikesOf(prefs, account))
    }

    @Test
    fun `the keys belong to their account, go with a removal, move with a rename, and never reach a backup`() {
        for ((key, prefix) in listOf(
            SyncPreferences.eventUploadStrikesKey(account) to "event_upload_strikes_",
            SyncPreferences.eventUploadReasonsKey(account) to "event_upload_reasons_",
            SyncPreferences.eventUploadNoticedKey(account) to "event_upload_noticed_",
        )) {
            assertEquals(prefix + account, key)
            assertTrue(prefix, SyncPreferences.ACCOUNT_SCOPED_PREFIXES.contains(prefix))
            assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
            assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
            assertEquals(prefix + "renamed", SyncPreferences.renamedAccountKey(key, account, "renamed"))
            assertFalse(key, BackupSettings.isExportable(key))
        }
        val prefs = FakePrefs()
        EventUploadRefusals.rememberNoticed(prefs, account, setOf(9L, 7L))
        assertEquals("7,9", prefs.getString(SyncPreferences.eventUploadNoticedKey(account), null))
        EventUploadRefusals.forgetNoticed(prefs, account)
        assertEquals(emptySet<Long>(), EventUploadRefusals.noticedIds(prefs, account))
    }

    // ---- Where it is wired ------------------------------------------------------------------------------------------

    @Test
    fun `a refused update or create counts a strike after the read-only give-up, and keeps the row pending`() {
        val update = squash(code(body("private fun handleUpdateHttpFailure(")))
        assertTrue(update, update.contains(
            "if (!retireRefusedUpload(provider, account, updateResponse.code(), errorBody, androidEventId, row, syncResult, \"Update\")) { " +
                "reportUploadNotTaken(account, syncResult, androidEventId, updateResponse.code(), errorBody, \"update an event on Proton\", protonEventId) " +
                "return UploadOutcome.RETRY }"
        ))
        val create = squash(code(body("private suspend fun uploadCreateEvent(")))
        assertTrue(create, create.contains(
            "if (originalId != null) \"Occurrence edit\" else \"Create\" )) { " +
                "reportUploadNotTaken(account, syncResult, androidEventId, response.code(), errorBody, \"save an event to Proton\", null) " +
                "return UploadOutcome.RETRY }"
        ))
        val taken = squash(code(body("private fun reportUploadNotTaken(")))
        assertTrue(taken, taken.contains(
            "if (!EventUploadRefusals.isRefusal(httpCode, error?.first)) { synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } " +
                "SyncUtils.recordSwallowedFailure(\"calendar\", account.name, reason) return }"
        ))
        assertTrue(taken, taken.trimEnd().endsWith(
            "reportUploadFailure(account, syncResult, androidEventId, reason, EventUploadRefusals.noticeReason(httpCode, error?.first, error?.second))"
        ))
        val failure = squash(code(body("private fun reportUploadFailure(")))
        assertTrue(failure, failure.contains(
            "if (EventUploadRefusals.failsRun(refusals)) { synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } " +
                "SyncUtils.recordSwallowedFailure(\"calendar\", account.name, reason, cause) } else { " +
                "synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }"
        ))
        for (name in listOf("reportUploadNotTaken", "reportUploadFailure", "forgetEventUploadRefusals", "settleEventUploadRefusals", "updateReadFailed", "seriesUid")) {
            assertTrue(name, adapter.contains("private fun $name("))
            assertFalse(name, squash(code(body("private fun $name("))).contains("clearCalendarEventDirtyFlag"))
        }
    }

    @Test
    fun `a refused read of the event to update counts too, with its status as the reason`() {
        val baseline = squash(code(body("private suspend fun resolveUpdateBaseline(")))
        assertTrue(baseline, baseline.contains(
            "if (!eventDetailResponse.isSuccessful) { updateReadFailed(account, syncResult, androidEventId, protonEventId, eventDetailResponse) return null }"
        ))
        assertFalse(baseline, baseline.contains("numIoExceptions++"))
        val read = squash(code(body("private fun updateReadFailed(")))
        assertTrue(read, read.contains(
            "reportUploadNotTaken( account, syncResult, androidEventId, response.code(), errorBody, \"read an event edited on this phone from Proton\", protonEventId )"
        ))
    }

    // ---- An event Proton deleted that the deletion rules keep on the phone (review finding RV-CAL-GONE-EDIT) -----------

    @Test
    fun `not found is an event Proton deleted, read as a download reads it, and as an operation's own code`() {
        // The update's GET or PUT: 404, or 422 with Code 2501 (EventDownloadFailures.isGone); an operation rejected inside
        // a 200 (no HTTP status): Code 2501.
        assertTrue(EventUploadRefusals.isGone(404, null))
        assertTrue(EventUploadRefusals.isGone(422, 2501))
        assertTrue(EventUploadRefusals.isGone(null, 2501))
        assertFalse("a 400 with 2501 is not how a GET says it", EventUploadRefusals.isGone(400, 2501))
        assertFalse(EventUploadRefusals.isGone(422, 2001))
        assertFalse(EventUploadRefusals.isGone(null, 2001))
        assertFalse(EventUploadRefusals.isGone(null, null))
        assertFalse("a human verification is the session's", EventUploadRefusals.isGone(422, 9001))
        for (code in REFUSING.filter { it != 404 } + PASSING) assertFalse("$code", EventUploadRefusals.isGone(code, null))
        // isRefusal still reads them as refusals: the adapter asks isGone first, and only for an event the rules keep.
        assertTrue(EventUploadRefusals.isRefusal(422, 2501))
        assertTrue(EventUploadRefusals.isRefusal(404, null))
    }

    @Test
    fun `the events the deletion rules keep on the phone are the question's, the kept and the confirmed ones`() {
        val prefs = FakePrefs()
        val t = me.proton.sync.RemoteDeletionGuard.TYPE_CALENDAR
        me.proton.sync.RemoteDeletionGuard.addPending(prefs, t, account, setOf("kept-a", "kept-b"))
        me.proton.sync.RemoteDeletionGuard.keep(prefs, t, account)
        me.proton.sync.RemoteDeletionGuard.addPending(prefs, t, account, setOf("confirmed-c"))
        me.proton.sync.RemoteDeletionGuard.approve(prefs, t, account)
        me.proton.sync.RemoteDeletionGuard.addPending(prefs, t, account, setOf("asked-d"))
        assertEquals(setOf("kept-a", "kept-b", "confirmed-c", "asked-d"), me.proton.sync.RemoteDeletionGuard.unappliedIds(prefs, t, account))
        // Per type and per account.
        assertEquals(emptySet<String>(), me.proton.sync.RemoteDeletionGuard.unappliedIds(prefs, me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS, account))
        assertEquals(emptySet<String>(), me.proton.sync.RemoteDeletionGuard.unappliedIds(prefs, t, "upload-refusals-b@example.test"))
    }

    @Test
    fun `an edit of an event Proton deleted that the deletion rules keep is skipped, with no strike and no rejection`() {
        // Through the first 2.2.10 round each such answer counted a strike: every sync failed while the question about a
        // large deletion waited, and the notice named an event Proton no longer has, also after Keep on phone.
        val skip = squash(code(body("private fun skipEditOfDeletedEvent(")))
        val gone = skip.indexOf("if (!EventUploadRefusals.isGone(httpCode, protonCode)) return false")
        val held = skip.indexOf(
            "if (protonEventId !in RemoteDeletionGuard.unappliedIds(context, RemoteDeletionGuard.TYPE_CALENDAR, account.name)) return false"
        )
        assertTrue(skip, gone >= 0 && held > gone)
        assertTrue(skip, skip.contains(
            "clearUploadRejectionCounter(account.name, androidEventId) synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ } return true"
        ))
        for (never in listOf("numIoExceptions", "recordRefusal", "recordSwallowedFailure", "reportUploadFailure", "clearCalendarEventDirtyFlag", "RejectedEventNotices")) {
            assertFalse(never, skip.contains(never))
        }
        // Asked first wherever an update's answer counts: the read it is built on and the update's own HTTP failure (through
        // reportUploadNotTaken, which only an update hands the Proton id), and an operation rejected inside a 200, which is
        // neither counted nor given up.
        val taken = squash(code(body("private fun reportUploadNotTaken(")))
        val asked = taken.indexOf(
            "if (protonEventId != null && skipEditOfDeletedEvent(account, syncResult, androidEventId, protonEventId, httpCode, error?.first)) return"
        )
        assertTrue(taken, asked >= 0 && asked < taken.indexOf("if (!EventUploadRefusals.isRefusal(httpCode, error?.first)) {"))
        val op = squash(code(body("private fun settleUpdateOpResponse(")))
        val opAsked = op.indexOf("if (skipEditOfDeletedEvent(account, syncResult, androidEventId, protonEventId, null, op.code)) return UploadOutcome.RETRY")
        assertTrue(op, opAsked >= 0 && opAsked < op.indexOf("val gaveUp = handleUploadOpRejection("))
        // A create has no Proton event to be gone: its answer counts as before.
        val create = squash(code(body("private suspend fun uploadCreateEvent(")))
        assertTrue(create, create.contains("reportUploadNotTaken(account, syncResult, androidEventId, response.code(), errorBody, \"save an event to Proton\", null) "))
        assertTrue(adapter.contains("private fun skipEditOfDeletedEvent("))
        assertFalse(adapter.contains("suspend fun skipEditOfDeletedEvent("))
        // The count it drops: the HTTP refusals and the operation's strikes alike.
        assertTrue(squash(code(body("private fun clearUploadRejectionCounter("))).contains("if (prefs.contains(retryKey)) prefs.edit().remove(retryKey).apply()"))
    }

    @Test
    fun `an upload that cannot be prepared stays pending and counts, where it cleared the dirty flag`() {
        // Each a failure on the phone, counted once the run's uploads are done (B-017's rule, the next tests).
        val update = squash(code(body("private suspend fun uploadUpdateEvent(")))
        assertTrue(update, update.contains(
            "SyncUtils.invalidateKeyCache(account.name) reportLocalUploadFailure( account, syncResult, androidEventId, " +
                "\"Could not open the key for an event that was edited on this phone, so the change has not been sent yet\", null ) " +
                "return UploadOutcome.RETRY }"
        ))
        assertTrue(update, update.contains("carryOver = baseline.carryOver ) ?: return UploadOutcome.RETRY"))
        assertFalse(update, update.contains("?: return UploadOutcome.GAVE_UP"))
        val op = squash(code(body("private fun buildUpdateSyncOp(")))
        assertTrue(op, op.contains(
            "reportLocalUploadFailure(account, syncResult, androidEventId, \"Could not prepare an event edited on this phone for Proton\", e) return null"
        ))
        assertFalse(op, op.contains("clearCalendarEventDirtyFlag"))
        val payload = squash(code(body("private fun buildCreatePayload(")))
        assertEquals(payload, 2, count(payload,
            "reportLocalUploadFailure(account, syncResult, androidEventId, \"Could not prepare an event created on this phone for Proton\", e) return null"
        ))
        assertFalse(payload, payload.contains("clearCalendarEventDirtyFlag"))
        val create = squash(code(body("private suspend fun uploadCreateEvent(")))
        assertTrue(create, create.contains("inherited = occurrenceParent.carryOver ) ?: return UploadOutcome.RETRY"))
        // Only a refusal and the run's one failure on the phone count at once, since round 11's review deleted occurrences of a
        // series whose newest version the phone cannot take (UpdateCache.NewerCopy.STUCK), and since round 12's a new event
        // whose create had no answer, before the upload run (reportLocalUploadFailure, the next tests).
        assertEquals(5, count(code(adapter), "reportUploadFailure("))
    }

    @Test
    fun `an upload that threw counts unless the network was why, and a cancelled sync counts nothing`() {
        val row = squash(code(body("private suspend fun uploadModifiedRow(")))
        val cancelled = row.indexOf("} catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {")
        assertTrue(row, cancelled > 0)
        assertTrue(row, row.contains(
            "SyncLog.e(TAG, \"Failed to upload modified event \${row.androidEventId}\", e) " +
                "uploadThrew(account, syncResult, row.androidEventId, \"Could not upload an event to Proton: \${e.message}\", e) }"
        ))
        // The connection or the device fails every run, counting nothing (an I/O error or a provider that died too, as the
        // new contacts' own branch reads it); anything else is a failure on the phone, counted by B-017's rule.
        val threw = squash(code(body("private fun uploadThrew(")))
        assertTrue(threw, threw.contains(
            "if (me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(e)) { synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } " +
                "SyncUtils.recordSwallowedFailure(\"calendar\", account.name, reason, e) } else { " +
                "reportLocalUploadFailure(account, syncResult, androidEventId, reason, e) }"
        ))
        assertTrue(me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(java.net.SocketTimeoutException("timeout")))
        assertTrue(me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(java.io.EOFException("short answer")))
        assertFalse(me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(IllegalStateException("odd")))
    }

    // ---- The review of 2.2.10's refused uploads ---------------------------------------------------------------------

    @Test
    fun `failures on the phone count a strike only when one upload of the run failed so`() {
        val one = EventUploadRefusals.LocalFailures()
        one.add(EventUploadRefusals.LocalFailure(31, "Could not prepare an event created on this phone for Proton", null))
        // The same row twice in one run is one failure, its first.
        one.add(EventUploadRefusals.LocalFailure(31, "later", null))
        assertEquals(listOf(31L), one.all().map { it.androidEventId })
        assertEquals("Could not prepare an event created on this phone for Proton", one.all().single().reason)
        assertTrue(EventUploadRefusals.countsStrike(one.all()))
        val two = EventUploadRefusals.LocalFailures()
        two.add(EventUploadRefusals.LocalFailure(31, "a", null))
        two.add(EventUploadRefusals.LocalFailure(32, "b", IllegalStateException("odd")))
        assertFalse(EventUploadRefusals.countsStrike(two.all()))
        assertFalse(EventUploadRefusals.countsStrike(emptyList()))
        // Reported from the parallel uploads: none is lost.
        val many = EventUploadRefusals.LocalFailures()
        val pool = Executors.newFixedThreadPool(3)
        val start = CountDownLatch(1)
        repeat(30) { i -> pool.execute { start.await(); many.add(EventUploadRefusals.LocalFailure(i.toLong(), "r$i", null)) } }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertEquals((0L until 30L).toSet(), many.all().map { it.androidEventId }.toSet())
    }

    @Test
    fun `the run's failures on the phone are collected while it uploads and counted before the notice is settled`() {
        val upload = squash(code(body("private suspend fun uploadDirtyRows(")))
        val armed = upload.indexOf("localUploadFailures[account.name] = EventUploadRefusals.LocalFailures()")
        assertTrue(upload, armed > upload.indexOf("val calendarContexts = prepareUploadContexts(") && armed < upload.indexOf("coroutineScope { batch.map { row ->"))
        val settled = upload.indexOf("settleLocalUploadFailures(account, syncResult)")
        assertTrue(upload, settled > upload.indexOf("}.awaitAll() }") && settled < upload.indexOf("settleEventUploadRefusals(account.name, provider, dirtyRows)"))
        val local = squash(code(body("private fun reportLocalUploadFailure(")))
        // Before the upload run, for a new event whose create had no answer (linkSentCreates, SentCreateTest), it counts at once:
        // uncounted, one that can never be read failed every sync for ever (review finding R12-REV-4). What an upload that was
        // cancelled left is dropped as the run starts, or such a failure would be put to it and lost.
        assertTrue(local, local.contains(
            "val run = localUploadFailures[account.name] if (run != null) { run.add(EventUploadRefusals.LocalFailure(androidEventId, reason, cause)) return } " +
                "reportUploadFailure(account, syncResult, androidEventId, reason, noticeReason = null, cause = cause)"
        ))
        val start = squash(code(body("private fun doPerformSync(")))
        assertTrue(start, start.indexOf("localUploadFailures.remove(account.name)") in 0 until start.indexOf("performCalendarSync(account, provider, syncResult, triggerType)"))
        val settle = squash(code(body("private fun settleLocalUploadFailures(")))
        assertTrue(settle, settle.contains("val failures = localUploadFailures.remove(account.name)?.all().orEmpty()"))
        assertTrue(settle, settle.contains(
            "if (EventUploadRefusals.countsStrike(failures)) { val only = failures.single() " +
                "reportUploadFailure(account, syncResult, only.androidEventId, only.reason, null, only.cause) return }"
        ))
        val several = settle.substringAfter("return }")
        assertTrue(several, several.contains("synchronized(syncResult.stats) { syncResult.stats.numIoExceptions += failures.size }"))
        assertTrue(several, several.contains("SyncUtils.recordSwallowedFailure(\"calendar\", account.name, failures.first().reason, failures.first().cause)"))
        assertFalse(several, several.contains("recordRefusal(") || several.contains("reportUploadFailure("))
        for (name in listOf("uploadThrew", "reportLocalUploadFailure", "settleLocalUploadFailures", "rsvpNotTaken", "attendeeIcsUnder")) {
            assertTrue(name, adapter.contains("private fun $name("))
            assertFalse(name, squash(code(body("private fun $name("))).contains("clearCalendarEventDirtyFlag"))
        }
    }

    @Test
    fun `a deleted occurrence's parent counts like the parent's own upload, and a cancelled sync counts nothing`() {
        val parent = squash(code(body("private suspend fun uploadCancelledOccurrenceParent(")))
        assertTrue(parent, parent.contains(
            "} catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { " +
                "SyncLog.e(TAG, \"Failed to upload the EXDATE update of parent \$parentId\", e) " +
                "uploadThrew(account, syncResult, parentId, \"Could not send a deleted occurrence to Proton: \${e.message}\", e) UploadOutcome.RETRY"
        ))
        assertFalse(parent, parent.contains("numIoExceptions++"))
        // Its count stays while a cancelled row of it waits, though the parent row may be clean.
        assertEquals(setOf(5L, 4L), EventUploadRefusals.pendingOf(listOf(row(5, originalId = 4))))
    }

    @Test
    fun `an event with deleted occurrences goes up once per run, whichever row asks first`() {
        // The event's own row (uploadOwnRow, off uploadModifiedRow): with deleted occurrences, the parent's upload, shared
        // with them by outcome. The outcome is read first, under the lock, before the full re-sync's check and the set
        // (review finding R2-M1 of the round-2 merge): read after the set, it was missed once that occurrence had been
        // shown again (a refusal for good), and the series went up a second time in one run.
        val own = squash(code(body("private suspend fun uploadOwnRow(")))
        assertTrue(own, own.contains(
            "parentExdateLocks.computeIfAbsent(row.androidEventId) { Mutex() }.withLock { parentExdateOutcomes[row.androidEventId]?.also {"
        ))
        assertTrue(own, own.contains(
            "} ?: noEmails()?.let { quiet -> " +
                "val ownExdates = collectCancelledExdates(provider, account, row.androidEventId) " +
                "if (goesUpAlone(provider, row.androidEventId, ownExdates)) { dropDatesOfOldForm(provider, account, row.androidEventId, quiet) uploadModifiedEvent("
        ))
        // As itself only with an empty set and no cancelled occurrence of it waiting (2.2.10, the review of the merge of
        // B-119 with the guest's deletions): the set leaves Proton's own single edits out, and one of those that asked after
        // the event's own upload, which kept no outcome, sent the series a second time in one run. Unreadable counts as one
        // waiting, the way that keeps the outcome.
        val alone = squash(code(adapter.substringAfter("private fun goesUpAlone(").substringBefore("\n    /**")))
        assertTrue(alone, alone.contains("exdates.isEmpty() && !hasPendingCancellations(provider, id)"))
        val pending = squash(code(body("private fun hasPendingCancellations(")))
        assertTrue(pending, pending.contains(
            "\"\${CalendarContract.Events.ORIGINAL_ID} = ? AND \${CalendarContract.Events.STATUS} = ? AND \" + " +
                "\"\${CalendarContract.Events.DIRTY} = 1 AND \${CalendarContract.Events.DELETED} = 0\", " +
                "arrayOf(id.toString(), CalendarContract.Events.STATUS_CANCELED.toString()), null"
        ))
        assertTrue(pending, pending.contains(")?.use { it.count > 0 } ?: true } catch (e: Exception) { true"))
        assertFalse(adapter.contains("suspend fun goesUpAlone(") || adapter.contains("suspend fun hasPendingCancellations("))
        assertTrue(own, own.contains(
            "} else { uploadCancelledOccurrenceParent( account, provider, row.androidEventId, row.androidCalId, syncResult, uploadContext, quiet " +
                ").also { parentExdateOutcomes[row.androidEventId] = it } }"
        ))
        // The outcome before the check, as a deleted occurrence's row reads it (below).
        assertTrue(own, own.indexOf("parentExdateOutcomes[row.androidEventId]?.also {") < own.indexOf("noEmails()"))
        // A deleted occurrence's row reads the same map under the same lock.
        val row = squash(code(body("private suspend fun uploadModifiedRow(")))
        assertTrue(row, row.contains(
            "parentExdateLocks.computeIfAbsent(parentId) { Mutex() }.withLock { parentExdateOutcomes[parentId]?.also {"
        ))
        assertTrue(row, row.contains(
            "try { uploadOwnRow(account, provider, row, uploadContext, parentExdateLocks, parentExdateOutcomes, noEmails, syncResult) }"
        ))
        // The set goes back to the row only when it adds an exclusion, and the fingerprint follows only then; the write carries
        // the row's whole expansion set (EventExpansion, 2.2.10).
        val parent = squash(code(body("private suspend fun uploadCancelledOccurrenceParent(")))
        val written = parent.indexOf("if (writeParentExdates(provider, account, parentId, exdates)) {")
        assertTrue(parent, written >= 0 && parent.indexOf("calendarEventSyncDao.upsert(") > written)
        assertFalse(parent, parent.contains("provider.update("))
        val back = squash(code(body("private fun writeParentExdates(")))
        assertTrue(back, back.contains("withDates(row, exdates)?.also {"))
        val adds = squash(code(body("private fun withDates(")))
        assertTrue(adds, adds.contains("return if (dates.missing(column, exdates).isEmpty()) null else mapOf(CalendarContract.Events.EXDATE to dates.with(column, exdates))"))
        assertTrue(back, back.contains("val written = EventExpansion.update(provider, account, parentId) { row ->"))
    }

    @Test
    fun `an invitation's answer waits through a 401 and a human verification, and the run says so`() {
        val rsvp = squash(code(body("private fun rsvpNotTaken(")))
        assertTrue(rsvp, rsvp.contains(
            "val retryable = me.proton.sync.contacts.ContactUploadRefusals.isTransient(httpCode, ProtonApiError.parse(errorBody)?.first)"
        ))
        assertTrue(rsvp, rsvp.contains(
            "if (retryable) { synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } SyncUtils.recordSwallowedFailure( " +
                "\"calendar\", account.name, uploadSwallowedFailure(\"send an answer to an invitation to Proton\", httpCode, errorBody) ) }"
        ))
        // Through 2.2.9 a 401 and a 9001 gave the answer up at once; now they wait like a 429, 408 or 5xx.
        for (status in listOf(401, 408, 429, 500, 503)) assertTrue("$status", me.proton.sync.contacts.ContactUploadRefusals.isTransient(status, null))
        assertTrue(me.proton.sync.contacts.ContactUploadRefusals.isTransient(422, 9001))
        // Any other 4xx is still given up at once (the owner's decision).
        for (status in listOf(400, 403, 404, 409, 422)) assertFalse("$status", me.proton.sync.contacts.ContactUploadRefusals.isTransient(status, 2001))
        val answer = squash(code(body("private suspend fun uploadAttendeeRsvp(")))
        assertTrue(answer, answer.contains("rsvpRetryable = rsvpNotTaken(account, syncResult, statusResp.code(), err)"))
        assertTrue(answer, answer.contains(
            "} catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { rsvpRetryable = true"
        ))
        assertTrue(answer, answer.contains(
            "uploadThrew(account, syncResult, androidEventId, \"Could not send an answer to an invitation to Proton: \${e.message}\", e)"
        ))
        val reason = uploadSwallowedFailure("send an answer to an invitation to Proton", 422, "{\"Code\":9001,\"Error\":\"Human verification required\"}")
        assertEquals("Could not send an answer to an invitation to Proton: HTTP 422 (Code 9001: Human verification required)", reason)
    }

    @Test
    fun `a sent upload or a give-up forgets the count, and the notice is settled after every upload of the run`() {
        val clear = squash(code(body("private fun clearUploadRejectionCounter(")))
        assertTrue(clear, clear.trimEnd().endsWith("forgetEventUploadRefusals(accountName, androidEventId)"))
        // Sent (the update's accepted operation, the create's), and an edit of an event Proton deleted that the deletion
        // rules keep on the phone (skipEditOfDeletedEvent), which drops the counts with no strike. And one given up for the date
        // it starts on (giveUpForItsDate, ProtonDatesTest). Since 2.2.13 also one date of an invited series, which stays on the phone (keepGuestsDate).
        assertEquals(5, count(adapter, "clearUploadRejectionCounter(account.name, androidEventId)"))
        assertTrue(body("private fun giveUpForItsDate(").contains("clearUploadRejectionCounter(account.name, androidEventId)"))
        // The give-ups that clear the dirty flag: the operation's third rejection, the guest-list refusal, a read-only calendar.
        val rejection = squash(code(body("private fun handleUploadOpRejection(")))
        assertEquals(rejection, 2, count(rejection,
            "clearSentEdit(provider, account, androidEventId, row.asRead) forgetEventUploadRefusals(account.name, androidEventId)"
        ))
        val retire = squash(code(body("private fun retireRefusedUpload(")))
        assertTrue(retire, retire.contains(
            "clearSentEdit(provider, account, androidEventId, row.asRead) forgetEventUploadRefusals(account.name, androidEventId)"
        ))
        val upload = squash(code(body("private suspend fun uploadDirtyRows(")))
        val settled = upload.indexOf(
            "pruneEventDeletionRefusals(account.name, dirtyRows) noticeRefusedEventDeletions(account.name, provider) " +
                "settleEventUploadRefusals(account.name, provider, dirtyRows)"
        )
        assertTrue(upload, settled > upload.indexOf("}.awaitAll() }"))
        assertEquals(upload, 1, count(upload, "settleEventUploadRefusals("))
        val settle = squash(code(body("private fun settleEventUploadRefusals(")))
        assertTrue(settle, settle.contains(
            "val pending = EventUploadRefusals.pendingOf(dirtyRows) EventUploadRefusals.retain(prefs, accountName) { it in pending }"
        ))
        assertTrue(settle, settle.contains(
            "now.sorted().map { rejectedEventTitle(localEventTitle(provider, it)) to lines[it] }.distinct()"
        ))
        assertTrue(settle, settle.trimEnd().endsWith("EventUploadRefusals.rememberNoticed(prefs, accountName, now)"))
        assertFalse(settle, settle.contains("SyncLog"))
        // Its own notification, gated like the others; a rename posts it again, a removed account's goes.
        val helper = File("src/main/java/me/proton/sync/SyncNotificationHelper.kt").readText().replace("\r\n", "\n")
        val post = squash(code(body("fun notifyEventUploadsRefused(", helper)))
        assertTrue(post, post.contains("val nId = (\"events_upload_refused_\$accountName\").hashCode()"))
        assertTrue(post, post.contains("SyncPreferences.notifySyncFailureKey(\"calendar\", accountName)"))
        assertTrue(post, post.contains(".setContentTitle(context.getString(R.string.notification_events_upload_refused_title))"))
        assertTrue(post, post.contains("if (reason == null) \"\\u2022 \$title\" else context.getString(R.string.notification_events_rejected_line, title, reason)"))
        val app = File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText().replace("\r\n", "\n")
        assertTrue(app.contains("me.proton.sync.calendar.EventUploadRefusals.forgetNoticed(prefsForHolds, oldParent.name)"))
        assertTrue(app.substringAfter("for (name in stale) {").contains("SyncNotificationHelper.cancelEventUploadsRefused(this, name)"))
    }

    @Test
    fun `the texts say the change stays on the phone and is tried again, with no dash`() {
        val xml = File("src/main/res/values/strings.xml").readText()
        assertTrue(xml.contains("<string name=\"notification_events_upload_refused_title\">Some event changes could not be saved to Proton</string>"))
        val summary = Regex("<string name=\"notification_events_upload_refused_summary\">(.*?)</string>").find(xml)!!.groupValues[1]
        assertTrue(summary, summary.contains("%1\$s") && summary.contains("created or changed") && summary.contains("tries again at every sync"))
        assertFalse(summary, summary.contains("\u2014") || summary.contains("\u2013"))
        for (key in listOf("notification_events_upload_refused_title", "notification_events_upload_refused_summary")) {
            val at = xml.indexOf("<string name=\"$key\">")
            assertTrue(key, xml.substring(0, at).trimEnd().endsWith("-->"))
        }
    }
}
