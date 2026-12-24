package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.FullResyncRules
import me.proton.sync.calendar.CancelledSingleEdits.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * Proton's own single edits whose row a calendar app cancelled (CancelledSingleEdits, 2.2.10, the review of B-119). AOSP's
 * Calendar and Etar delete an edited occurrence by setting STATUS_CANCELED on its own row, which keeps its _SYNC_ID and its
 * mapping: through 2.2.9 only its date went up as an EXDATE (Proton's clients show a single edit whatever the EXDATEs say),
 * and since B-119 nothing, so Proton and every other device kept showing it. Now the series' update carries its date and
 * then the edit is deleted on Proton, as Proton web deletes such an occurrence; one as Proton has it is settled with
 * nothing sent. Made-up ids only.
 */
class CancelledSingleEditsTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val BASE = "baseline-fingerprint"
        const val CHANGED = "changed-fingerprint"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    /** The code of the member function that starts with [signature], up to its closing brace at four spaces, on one line. */
    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    /** The code of the member function that starts with [signature], up to the next member's KDoc: for an expression body. */
    private fun block(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    /**")))
    }

    // ---- The rule ----

    @Test
    fun `a single edit this account organises that the phone cancelled is deleted, one as Proton has it is settled`() {
        // Cancelled on this phone (AOSP's deleteExceptionEvent changed its STATUS, so its shared fingerprint moved).
        assertEquals(Action.DELETE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, BASE, organizer = 1))
        // Proton's own cancelled single edit, as the download wrote it, marked dirty by a provider echo or a full re-sync:
        // nothing to send, and no update of its series for it either, whoever organises it.
        for (organizer in listOf(1, 0, null)) {
            assertEquals("$organizer", Action.SETTLE, CancelledSingleEdits.action(true, "proton-edit", BASE, BASE, organizer))
        }
        // A mapped row whose _SYNC_ID is gone goes the same way: a single edit made on this phone whose id was not written
        // back, or one whose deletion an earlier run began (its _SYNC_ID cleared for its series' update).
        assertEquals(Action.DELETE, CancelledSingleEdits.action(true, null, CHANGED, BASE, organizer = 1))
        assertEquals(Action.DELETE, CancelledSingleEdits.action(true, "  ", CHANGED, BASE, organizer = 1))
    }

    @Test
    fun `what is not known, an invitation's edit and the phone's own dates go on as before`() {
        // No event of Proton's: a date cancelled on this phone, or a placeholder of one of Proton's EXDATEs.
        assertEquals(Action.AS_BEFORE, CancelledSingleEdits.action(false, null, CHANGED, null, null))
        assertEquals(Action.AS_BEFORE, CancelledSingleEdits.action(false, " ", CHANGED, null, null))
        // An invitation's single edit is the guests' rule's (GuestExclusions), an organiser still not known decides nothing.
        assertEquals(Action.AS_BEFORE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, BASE, organizer = 0))
        assertEquals(Action.AS_BEFORE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, BASE, organizer = null))
        // No baseline recorded and Proton's copy not read (needsProtonCopy says to read it first): nothing is decided yet.
        assertEquals(Action.WAIT, CancelledSingleEdits.action(true, "proton-edit", CHANGED, null, organizer = 1))
        // A Proton id without a mapping: nothing to decide on, and nothing is sent for it.
        assertEquals(Action.SETTLE, CancelledSingleEdits.action(false, "proton-edit", CHANGED, null, organizer = null))
        // The row could not be read now: it waits.
        assertEquals(Action.WAIT, CancelledSingleEdits.action(true, "proton-edit", null, BASE, organizer = 1))
    }

    @Test
    fun `what a mapping does not record is read from Proton's copy first, and decides`() {
        // A mapping from before IsOrganizer was cached, or from before the baseline was recorded (last written before
        // 1.6.25): Proton's copy is read once, unless the row is as last synced (settled whoever organises it).
        assertTrue(CancelledSingleEdits.needsProtonCopy(CHANGED, BASE, organizer = null))
        assertTrue(CancelledSingleEdits.needsProtonCopy(CHANGED, null, organizer = null))
        assertTrue(CancelledSingleEdits.needsProtonCopy(CHANGED, null, organizer = 1))
        assertFalse(CancelledSingleEdits.needsProtonCopy(BASE, BASE, organizer = null))
        assertFalse(CancelledSingleEdits.needsProtonCopy(CHANGED, BASE, organizer = 1))
        // An invitation's goes the guests' way, which reads Proton's copy itself where its baseline is not known.
        assertFalse(CancelledSingleEdits.needsProtonCopy(CHANGED, null, organizer = 0))
        assertFalse(CancelledSingleEdits.needsProtonCopy(CHANGED, BASE, organizer = 0))
        // A row that cannot be read waits anyway.
        assertFalse(CancelledSingleEdits.needsProtonCopy(null, null, organizer = null))
        // Without a baseline Proton's copy tells: cancelled there too, Proton's own; not cancelled there, cancelled on the phone.
        assertEquals(Action.SETTLE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, null, organizer = 1, cancelledOnProton = true))
        assertEquals(Action.DELETE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, null, organizer = 1, cancelledOnProton = false))
        assertEquals(Action.DELETE, CancelledSingleEdits.action(true, null, CHANGED, null, organizer = 1, cancelledOnProton = false))
        // An IsOrganizer learned from the copy: an invitation's goes the guests' way, whatever its status.
        assertEquals(Action.AS_BEFORE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, null, organizer = 0, cancelledOnProton = false))
        // A baseline known: the copy changes nothing.
        assertEquals(Action.DELETE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, BASE, organizer = 1, cancelledOnProton = true))
        assertEquals(Action.SETTLE, CancelledSingleEdits.action(true, "proton-edit", BASE, BASE, organizer = 1, cancelledOnProton = false))
    }

    @Test
    fun `one whose series is gone from the phone goes as the event it is by itself, whoever organises it`() {
        // An edited occurrence of a series deleted up to round 11, and one an invitation keeps when its series is deleted
        // (DeletedSeries): it asked for the update of a series that was not there, which counted as done, so it was settled with
        // nothing sent and stayed on Proton.
        for (organizer in listOf(1, 0)) {
            assertEquals("$organizer", Action.DELETE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, BASE, organizer, seriesGone = true))
            assertEquals("$organizer", Action.DELETE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, null, organizer, cancelledOnProton = false, seriesGone = true))
            // As Proton has it, or cancelled there too: nothing to send.
            assertEquals("$organizer", Action.SETTLE, CancelledSingleEdits.action(true, "proton-edit", BASE, BASE, organizer, seriesGone = true))
            assertEquals("$organizer", Action.SETTLE, CancelledSingleEdits.action(true, "proton-edit", CHANGED, null, organizer, cancelledOnProton = true, seriesGone = true))
            // Without a baseline Proton's copy tells, an invitation's too, as no guests' rule reads it any more.
            assertTrue("$organizer", CancelledSingleEdits.needsProtonCopy(CHANGED, null, organizer, seriesGone = true))
            assertFalse("$organizer", CancelledSingleEdits.needsProtonCopy(CHANGED, BASE, organizer, seriesGone = true))
        }
        assertTrue("who organises it says whether its guests are told", CancelledSingleEdits.needsProtonCopy(CHANGED, BASE, null, seriesGone = true))
        assertEquals("no event of Proton's", Action.AS_BEFORE, CancelledSingleEdits.action(false, null, CHANGED, null, null, seriesGone = true))
        assertEquals(
            "Local event 41 is a single edit of Proton's cancelled on this phone, its series gone from it, deleting the edit made-up-edit on Proton",
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = false, repaired = false, passed = false, quiet = false, seriesGone = true)
        )

        val planned = body("private fun planCancelledEdit(")
        assertTrue(planned, planned.contains("val alone = mapping != null && seriesGone(account, provider, row)"))
        // Gone: no row, not even a deleted one, and no mapping, which a series whose row the provider lost still has.
        val gone = body("private fun seriesGone(")
        assertTrue(gone, gone.contains("val seriesRow = row.originalId ?: return false"))
        assertTrue(gone, gone.contains("calendarEventSyncDao.getByAndroidId(account.name, seriesRow) ?: row.originalSyncId?.takeIf { it.isNotBlank() }?.let { calendarEventSyncDao.getByProtonId(account.name, it) }"))
        assertTrue(gone, gone.contains("return mapped == null && existingEventRowIds(provider, account, setOf(seriesRow))?.isEmpty() == true"))
        // No update of a series before it, and none waited for.
        assertTrue(body("private fun singleEditDeletesNow(").contains(
            "if (alone) return if (uploadContext == null) CancelledSingleEdits.Action.WAIT else CancelledSingleEdits.Action.DELETE"
        ))
        assertTrue(block("private fun seriesUpdateGoes(").contains("!ready.first().seriesGone && ("))
    }

    @Test
    fun `Proton's copy is cancelled when a cleartext card says STATUS CANCELLED`() {
        val cr = "\r\n"
        val calendarCard = "BEGIN:VCALENDAR${cr}VERSION:2.0${cr}BEGIN:VEVENT${cr}UID:made-up-uid@example.test${cr}" +
            "DTSTAMP:20261201T090000Z${cr}STATUS:CANCELLED${cr}TRANSP:OPAQUE${cr}END:VEVENT${cr}END:VCALENDAR"
        val sharedCard = "BEGIN:VCALENDAR${cr}VERSION:2.0${cr}BEGIN:VEVENT${cr}UID:made-up-uid@example.test${cr}" +
            "DTSTART;TZID=Europe/Berlin:20261208T100000${cr}RECURRENCE-ID;TZID=Europe/Berlin:20261208T100000${cr}END:VEVENT${cr}END:VCALENDAR"
        assertTrue(CancelledSingleEdits.cancelledOnProton(listOf(sharedCard, calendarCard)))
        assertTrue(CancelledSingleEdits.cancelledOnProton(listOf(calendarCard.replace("STATUS:CANCELLED", "status;X-MADE-UP=1:cancelled"))))
        // Folded, as a card may come.
        assertTrue(CancelledSingleEdits.cancelledOnProton(listOf(calendarCard.replace("STATUS:CANCELLED", "STATUS:CAN${cr} CELLED"))))
        assertFalse(CancelledSingleEdits.cancelledOnProton(listOf(sharedCard, calendarCard.replace("STATUS:CANCELLED", "STATUS:CONFIRMED"))))
        // No STATUS anywhere is CONFIRMED, and no card at all says nothing is cancelled.
        assertFalse(CancelledSingleEdits.cancelledOnProton(listOf(sharedCard)))
        assertFalse(CancelledSingleEdits.cancelledOnProton(listOf(null)))
        assertFalse(CancelledSingleEdits.cancelledOnProton(emptyList()))
        // Only the STATUS property: a word in a description is none.
        assertFalse(CancelledSingleEdits.cancelledOnProton(listOf(sharedCard.replace("END:VEVENT", "X-MADE-UP:STATUS:CANCELLED${cr}END:VEVENT"))))
    }

    @Test
    fun `a deletion goes now only while its series' update can go up in this run`() {
        assertEquals(Action.DELETE, CancelledSingleEdits.deleteNow(true, true, false, false, false))
        // The calendar's upload context was not prepared this run: every upload of it waits.
        assertEquals(Action.WAIT, CancelledSingleEdits.deleteNow(false, true, false, false, false))
        // Who organises the series could not be read from Proton (its mapping records none): it waits.
        assertEquals(Action.WAIT, CancelledSingleEdits.deleteNow(true, null, false, false, false))
        // A series without a mapping would be created by its update; a guest's series is the guests' rule's.
        assertEquals(Action.AS_BEFORE, CancelledSingleEdits.deleteNow(true, false, false, false, false))
        // Its update waits: a collision prompt, the one-time repair's download, default reminders not read.
        assertEquals(Action.WAIT, CancelledSingleEdits.deleteNow(true, true, true, false, false))
        assertEquals(Action.WAIT, CancelledSingleEdits.deleteNow(true, true, false, true, false))
        assertEquals(Action.WAIT, CancelledSingleEdits.deleteNow(true, true, false, false, true))
    }

    @Test
    fun `the series' update goes up unless every date is in its EXDATE column already`() {
        val column = "20261201T100000,20261208T100000"
        assertFalse(CancelledSingleEdits.seriesUpdateNeeded(listOf("20261208T100000"), column))
        assertFalse(CancelledSingleEdits.seriesUpdateNeeded(listOf("20261201T100000", "20261208T100000"), " 20261201T100000 , 20261208T100000"))
        assertTrue(CancelledSingleEdits.seriesUpdateNeeded(listOf("20261208T100000", "20261215T100000"), column))
        assertTrue(CancelledSingleEdits.seriesUpdateNeeded(listOf("20261215T100000"), null))
        assertTrue(CancelledSingleEdits.seriesUpdateNeeded(listOf("20261215T100000"), ""))
        // A date that could not be read never counts as sent.
        assertTrue(CancelledSingleEdits.seriesUpdateNeeded(listOf(null), column))
    }

    @Test
    fun `a series' update mails its guests of a new EXDATE only when that occurrence gets no cancellation of its own`() {
        // The single edit's guests get its CANCEL with its deletion: the series' update for its date mails nobody, as
        // Proton web sends it (getDeleteRecurringEventActions, SINGLE).
        assertFalse(CancelledSingleEdits.exdatesTold(listOf("20261208T100000"), setOf("20261208T100000")))
        assertFalse(CancelledSingleEdits.exdatesTold(listOf("20261208T100000", "20261215T100000"), setOf("20261208T100000", "20261215T100000")))
        // A plain occurrence deleted in the same run has no cancellation of its own: its date is told by the update, as before.
        assertTrue(CancelledSingleEdits.exdatesTold(listOf("20261208T100000", "20261222T100000"), setOf("20261208T100000")))
        assertTrue(CancelledSingleEdits.exdatesTold(listOf("20261222T100000"), null))
        assertTrue(CancelledSingleEdits.exdatesTold(listOf("20261222T100000"), emptySet()))
        // No new date: nothing to tell for it (the caller still compares the row with its baseline).
        assertFalse(CancelledSingleEdits.exdatesTold(emptyList(), null))
        assertFalse(CancelledSingleEdits.exdatesTold(emptyList(), setOf("20261208T100000")))
    }

    @Test
    fun `the series' update for cancelled single edits tells nobody of their dates when their own cancellations go`() {
        // The dates whose occurrence gets its own cancellation, kept only for the time of the series' update.
        val edits = body("private suspend fun updateSeriesOfEdits(")
        assertTrue(edits, edits.contains(
            "uploadSeriesOfEdits(account, provider, parentId, ready.first(), quiet, exdatesToldApartOf(account, ready, seen, quiet), syncResult) " +
                ".also { parentExdateOutcomes[parentId] = it }"
        ))
        val series = body("private suspend fun uploadSeriesOfEdits(")
        val set = series.indexOf("if (toldApart.isNotEmpty()) exdatesToldApart[parentId] = toldApart")
        val up = series.indexOf(
            "try { return uploadCancelledOccurrenceParent(account, provider, parentId, first.row.androidCalId, syncResult, first.context, quiet) }"
        )
        val gone = series.indexOf("finally { exdatesToldApart.remove(parentId) }")
        assertTrue(series, set >= 0 && up > set && gone > up)
        // Only the edits whose deletion mails their guests, by the rule the deletion's own cancellation follows, and those
        // the one-time repair handed over, past or still to come (the update tells nobody of those: a future one's guests
        // get its cancellation alone, the owner's decision of 2026-12-19); none for a full re-sync's series.
        val told = body("private fun exdatesToldApartOf(")
        assertTrue(told, told.contains("if (quiet) return emptySet()"))
        assertTrue(told, told.contains(
            "seen[i].exdate?.takeIf { ready[i].repaired || deletionCancellationGoes(account, ready[i].mapping, ready[i].context.calInfo) }"
        ))
        val goes = body("private fun deletionCancellationGoes(")
        assertTrue(goes, goes.contains("if (!prefs.getBoolean(SyncPreferences.sendCalendarCancellationsKey(account.name), false)) return false"))
        assertTrue(goes, goes.contains("if (mapping.cachedIsOrganizer != 1 || !ownsCalendar(account, calInfo)) {"))
        assertTrue(body("private fun sendDeletionCancellations(").contains("if (!deletionCancellationGoes(account, mapping, calInfo)) return"))
        // The guests' plan reads them: the update's new EXDATEs (those the row's column lacks), less those told apart, and
        // the row's own change (ownSharedChange, below).
        val plan = body("private fun planUpdateGuests(")
        assertTrue(plan, plan.contains(
            "sharedChanged = CancelledSingleEdits.exdatesTold( parts.newExdates, exdatesToldApart[androidEventId].orEmpty() + datesTold ) || seriesChanged,"
        ))
        assertTrue(plan, plan.contains("val seriesChanged = ownSharedChange(provider, androidEventId, row.asRead, baseline, datesTold) || "))
        assertFalse(plan, plan.contains("parts.hasExtraExdates"))
        val parts = body("private fun buildIcalParts(")
        assertTrue(parts, parts.contains(
            "val newExdates = extraExdates.orEmpty().filter { ex -> row.exdate.isNullOrEmpty() || row.exdate.split(\",\").none { it.trim() == ex } }"
        ))
        assertTrue(parts, parts.contains("hasExtraExdates = newExdates.isNotEmpty(), newExdates = newExdates,"))
        // The map is set and dropped only around that update, by series row, and read only by the guests' plan and the
        // row's own change; since 2.2.13 also for the dates the update's email names, whether it goes for them alone, and which of them are owed an email.
        val all = squash(code(adapter))
        assertEquals(all.split("exdatesToldApart[").size - 1, 6)
        assertEquals(all.split("exdatesToldApart.remove(").size - 1, 1)
        assertTrue(body("private fun ownSharedChange(").contains("val apart = exdatesToldApart[id]"))
        assertFalse(adapter.contains("suspend fun exdatesToldApartOf(") || adapter.contains("suspend fun deletionCancellationGoes("))
        assertFalse(adapter.contains("suspend fun ownSharedChange("))
    }

    @Test
    fun `the run's line gives counts only`() {
        assertNull(CancelledSingleEdits.summary(0, 0, 0))
        assertEquals(
            "Cancelled single edits of Proton's: 1 deleted on Proton with their dates excluded from their series, " +
                "2 settled as Proton has them, 3 waiting for a later sync or put back as Proton has them",
            CancelledSingleEdits.summary(1, 2, 3)
        )
    }

    // ---- Where it is wired ----

    @Test
    fun `the upload deals with them before any other upload of the run, from the rows the plan let through`() {
        val upload = body("private suspend fun uploadDirtyRows(")
        val read = upload.indexOf("val dirtyRows = readDirtyRows(")
        val contexts = upload.indexOf("val calendarContexts = prepareUploadContexts(")
        val first = upload.indexOf(
            "val rows = sendCancelledSingleEdits( account, provider, dirtyRows, calendarContexts, parentExdateOutcomes, " +
                "{ r -> resyncNoEmails(account, provider, resync, resyncRows, r, syncResult) }, syncResult )"
        )
        val each = upload.indexOf("coroutineScope { batch.map { row ->")
        assertTrue(upload, read >= 0 && contexts > read && first > contexts && each > first)
        assertTrue(upload, upload.contains("val totalRows = rows.size"))
        // The deletion counts are kept from the rows the run read, the single edits left pending among them.
        assertTrue(upload, upload.contains("pruneEventDeletionRefusals(account.name, dirtyRows)"))

        val send = body("private suspend fun sendCancelledSingleEdits(")
        // The run's record of Proton's copies opened first, then the rows the one-time repair handed over that still wait.
        val opened = send.indexOf("protonCopiesOfRun[account.name] = java.util.concurrent.ConcurrentHashMap()")
        val repaired = send.indexOf("val repaired = repairedRowsWaiting(account, provider)")
        // Without the edits of a series deleted on the phone too, which go with it (DeletedSeriesTest).
        val left = send.indexOf("val rows = leaveEditsToSeries(account, provider, dirtyRows)")
        // Every exception row, live or deleted, judged off the suspend function.
        val exceptions = send.indexOf("val exceptions = rows.filter { it.originalId != null }")
        val planned = send.indexOf("val plan = planCancelledSingleEdits(account, provider, exceptions, calendarContexts, repaired, syncResult)")
        assertTrue(send, opened >= 0 && repaired > opened && left > repaired && exceptions > left && planned > exceptions)
        assertTrue(send, send.contains("return if (plan.out.isEmpty()) rows else rows.filter { it.androidEventId !in plan.out }"))
        val plan = body("private fun planCancelledSingleEdits(")
        // Their records read first; unreadable, every exception row waits (the reason recorded in singleEditMappings).
        assertTrue(plan, plan.contains(
            "val mappings = singleEditMappings(account, exceptions, syncResult) if (mappings == null) { exceptions.mapTo(plan.out) { it.androidEventId } return plan }"
        ))
        val records = block("private fun singleEditMappings(")
        assertTrue(records, records.contains("runBlocking { calendarEventSyncDao.getByAndroidIds(account.name, chunk) }"))
        assertTrue(records, records.contains("SyncUtils.recordSwallowedFailure(\"calendar\", account.name, "))
        assertTrue(plan, plan.contains("val live = standing.filter { it.androidEventId in mappings || !it.syncId.isNullOrBlank() }"))
        // Unreadable rows: every live exception of Proton's waits, none is settled with nothing sent.
        assertTrue(plan, plan.contains("if (cancelled == null) standing.mapTo(plan.out) { it.androidEventId }"))
        // Each row's action and the mapping it goes on with, decided off the suspend function, one row's throw its own.
        assertTrue(plan, plan.contains(
            "planRow(account, row, plan, syncResult) { planCancelledEdit(account, provider, row, mappings[row.androidEventId], shared, " +
                "calendarContexts[row.androidCalId], repaired, plan, syncResult) }"
        ))
        val cancelledEdit = body("private fun planCancelledEdit(")
        assertTrue(cancelledEdit, cancelledEdit.contains(
            "val (action, known) = cancelledSingleEditAction(account, row, mapping, shared, uploadContext, syncResult, alone)"
        ))
        // The fingerprint is the collision guard's, against the baseline the mapping recorded; what the mapping does not
        // record is read from Proton's copy first (2.2.10), and a copy not read makes the row wait.
        val decide = body("private fun cancelledSingleEditAction(")
        val needs = decide.indexOf(
            "if (mapping != null && uploadContext != null && " +
                "CancelledSingleEdits.needsProtonCopy(fingerprint, mapping.sharedFingerprint, mapping.cachedIsOrganizer, alone)) {"
        )
        val copied = decide.indexOf("val copy = readProtonCopy(account, mapping, row.androidEventId, syncResult)")
        val wait = decide.indexOf("known = copy.mapping ?: return CancelledSingleEdits.Action.WAIT to mapping")
        val acted = decide.indexOf(
            "val action = CancelledSingleEdits.action( mapping != null, row.syncId, fingerprint, known?.sharedFingerprint, " +
                "known?.cachedIsOrganizer, cancelledOnProton, alone )"
        )
        assertTrue(decide, decide.contains("val fingerprint = EventConflictGuard.fingerprintOf(shared)"))
        assertTrue(decide, needs >= 0 && copied > needs && wait > copied && acted > wait)
        // One whose deletion went without an answer goes once more at once (R11-REV-4): its copy may be gone from Proton, which
        // for a mapping without a baseline would have read as "wait" at every sync, while the deletion pass leaves it to here.
        val again = decide.indexOf(
            "if (mapping != null && SentUpdate.isDeletion(mapping.updateSent)) " +
                "return singleEditDeletesNow(account, uploadContext, row, syncResult, alone) to mapping"
        )
        assertTrue(decide, again in 0 until needs)
        assertTrue(decide, decide.contains("return singleEditDeletesNow(account, uploadContext, row, syncResult, alone) to known"))
        // Settled ones clear DIRTY and leave the run, as do waiting ones and the ones deleted here.
        assertTrue(cancelledEdit, cancelledEdit.contains(
            // As judged, so an edit saved since stays pending (round 11); a mapped row's Proton id back first, as below
            // (review finding R13-UI-1): clean without it, the row read as a placeholder.
            "CancelledSingleEdits.Action.SETTLE -> { if (known != null && row.syncId.isNullOrBlank()) " +
                "writeSyncIdBack(provider, account, row.androidEventId, known.protonEventId) " +
                "clearSentEdit(provider, account, row.androidEventId, EventAsRead(shared)) plan.out.add(row.androidEventId) plan.settled++ }"
        ))
        assertTrue(cancelledEdit, cancelledEdit.contains("CancelledSingleEdits.Action.WAIT -> plan.out.add(row.androidEventId)"))
        // As before, a mapped row's Proton id put back first, so the set and the settle take it as Proton's own again.
        assertTrue(cancelledEdit, cancelledEdit.contains(
            "CancelledSingleEdits.Action.AS_BEFORE -> if (known != null && row.syncId.isNullOrBlank()) " +
                "writeSyncIdBack(provider, account, row.androidEventId, known.protonEventId)"
        ))
        assertTrue(cancelledEdit, cancelledEdit.contains(
            "plan.edits.add(singleEditDeletion(provider, row, known, uploadContext, tombstone = false, repaired, shared, alone))"
        ))

        // Only live cancelled rows are judged, read with the collision guard's columns.
        val read2 = block("private fun cancelledSharedValues(")
        assertTrue(read2, read2.contains(".filter { !it.deleted && it.status == CalendarContract.Events.STATUS_CANCELED }"))
        assertTrue(read2, read2.contains("SyncUtils.recordSwallowedFailure("))
        val now = block("private fun singleEditDeletesNow(")
        // The series' IsOrganizer read from Proton where its mapping records none; not read, the edit waits.
        assertTrue(now, now.contains("val seriesRowId = row.originalId var series = seriesRowId?.let { runBlocking { calendarEventSyncDao.getByAndroidId(account.name, it) } }"))
        assertTrue(now, now.contains(
            "if (series != null && series.cachedIsOrganizer == null && uploadContext != null) { " +
                "series = readProtonCopy(account, series, seriesRowId!!, syncResult).mapping ?: return CancelledSingleEdits.Action.WAIT }"
        ))
        assertTrue(now, now.contains("val seriesOrganized = if (series == null) false else series.cachedIsOrganizer?.let { it == 1 }"))
        assertTrue(now, now.contains("val seriesHeld = series != null && EventConflictGuard.isHeld(context, account.name, series.protonEventId)"))
        assertTrue(now, now.contains("context = uploadContext != null, seriesOrganized = seriesOrganized, seriesHeld = seriesHeld,"))
        // A wait for the answer to the series' collision prompt keeps no open Local to Remote full re-sync's record
        // (review finding F1 of round 7; FullResyncWiringTest pins heldForAnswer itself).
        assertTrue(now, now.contains(
            "if (CancelledSingleEdits.waitsForAnswer(uploadContext != null, seriesOrganized, seriesHeld)) { " +
                "heldForAnswer(account) { listOf(row.androidEventId) } }"
        ))
        assertTrue(now, now.contains("RepairHold.waitsForDownload( series.lastModified,"))
        assertTrue(now, now.contains("DefaultReminders.holdsUpload(uploadContext.settingsRead)"))
        // Waiting for the default reminders fails the run once per calendar, as uploadHold does for any other upload.
        assertTrue(now, now.contains(
            "if (remindersUnread && uploadContext != null && uploadContext.settingsHoldCounted.compareAndSet(false, true)) { " +
                "val settings = uploadContext.settingsRead synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } " +
                "SyncUtils.recordSwallowedFailure(\"calendar\", account.name, DefaultReminders.uploadHeldReason(settings.httpCode), settings.cause) }"
        ))
        // Kept off the suspend functions, for the ART limits.
        for (name in listOf(
            "cancelledSharedValues(", "singleEditDeletesNow(", "clearSingleEditSyncId(", "cancelledSingleEditAction(", "readProtonCopy(",
            "withKnownOrganizer(", "deletedRowMapping(", "deletionMayMail(", "cleartextCards(", "planCancelledSingleEdits(",
            "planCancelledEdit(", "singleEditMappings(", "singleEditThrew(", "singleEditsThrew(", "repairedRowsWaiting(", "singleEditDeletion(",
            "deletedSingleEditAction(", "deletedEditOccurrence(", "cancelledRowAt(", "fetchProtonCopy(", "seriesUpdateGoes(",
            "runCancelledEditRepair(", "seriesGone(", "leaveEditsToSeries(", "editsGoingWith(", "markEditsDeleted(", "isOrganizersOwnEdit("
        )) {
            assertFalse(name, adapter.contains("suspend fun $name"))
        }
    }

    @Test
    fun `the series' update goes before each edit's deletion, and a refusal for good puts the edits back`() {
        val edits = body("private suspend fun deleteCancelledSingleEdits(")
        val series = edits.indexOf("updateSeriesOfEdits(account, provider, parentId, ofSeries, parentExdateOutcomes, noEmails, syncResult) ?: continue")
        val byEdit = edits.indexOf("if (settleEditBySeries(account, provider, edit, parentId, outcome, noEmails, syncResult)) deleted++")
        assertTrue(edits, series >= 0 && byEdit > series)
        val update = body("private suspend fun updateSeriesOfEdits(")
        val ready = update.indexOf("val (ready, quiet) = readyForSeriesUpdate(provider, account, ofSeries, noEmails) ?: return null")
        val seen = update.indexOf("val seen = ready.map { cancelledRowExdates(provider, it.row.androidEventId, parentId) }")
        val needed = update.indexOf("val outcome = if (!seriesUpdateGoes(provider, parentId, ready, seen)) { UploadOutcome.DONE }")
        val sent = update.indexOf(
            "uploadSeriesOfEdits(account, provider, parentId, ready.first(), quiet, exdatesToldApartOf(account, ready, seen, quiet), syncResult) " +
                ".also { parentExdateOutcomes[parentId] = it }"
        )
        assertTrue(update, ready >= 0 && seen > ready && needed > seen && sent > needed)
        // A date not yet in the series' column, or a deleted edit's row with a series row that waits for its own upload
        // (the calendar app wrote the date into its column): the series goes first.
        val goes = block("private fun seriesUpdateGoes(")
        assertTrue(goes, goes.contains(
            "CancelledSingleEdits.seriesUpdateNeeded(seen.map { it.exdate }, seen.first().parentExdateColumn) || " +
                "(ready.any { it.tombstone } && isRowDirty(provider, parentId))"
        ))
        // Only once the update was taken; a refusal for good puts the edits back as Proton has them, their rows kept until
        // the next download writes Proton's copy over them (a deleted row's as any refused deletion); else they wait.
        val bySeries = block("private suspend fun settleEditBySeries(")
        assertTrue(bySeries, bySeries.contains(
            "UploadOutcome.DONE -> { val ownQuiet = noEmails(edit.row) " +
                "val own = ownQuiet == false && edit.seriesGone && isOrganizersOwnEdit(account, provider, edit.row, edit.mapping) " +
                "ownQuiet != null && deleteCancelledSingleEdit(account, provider, edit, ownQuiet || own || edit.quiet, syncResult) }"
        ))
        assertTrue(bySeries, bySeries.contains(
            "UploadOutcome.GAVE_UP -> { restoreRefused( account, provider, edit.mapping, edit.row.androidEventId, deleteRefusalReason(), syncResult, " +
                "keepRow = !edit.tombstone, seriesRefused = true ) false }"
        ))
        // One that waits has its Proton id again, as one whose step threw has it: a start-over finds its row by it.
        assertTrue(bySeries, bySeries.contains(
            "UploadOutcome.RETRY -> { if (!edit.tombstone) writeSyncIdBack(provider, account, edit.row.androidEventId, edit.mapping.protonEventId) SyncLog.i(TAG,"
        ))
        // The rows' ids cleared first (a deleted row's left), then the full re-sync's question asked of the series as it now
        // is: of a live cancelled edit, which reads the series' rows, else of the series' own row (review finding F2 of round
        // 7: a tombstone's question read the tombstone alone); unreadable, the ids go back, so no upload of the run sends a
        // date without its deletion, and the edits wait.
        val prepare = body("private fun readyForSeriesUpdate(")
        val cleared = prepare.indexOf("val ready = ofSeries.filter { it.tombstone || clearSingleEditSyncId(provider, account, it.row.androidEventId) }")
        val asker = prepare.indexOf("val asker = CancelledSingleEdits.updateAsker(ready.map { it.row to it.tombstone }) ?: return null")
        val ask = prepare.indexOf("val quiet = noEmails(asker)")
        assertTrue(prepare, asker > cleared && ask > asker)
        assertFalse(prepare, prepare.contains("noEmails(first.row)"))
        val back = prepare.indexOf(
            "if (quiet == null) { for (edit in ready) if (!edit.tombstone) writeSyncIdBack(provider, account, edit.row.androidEventId, " +
                "edit.mapping.protonEventId) return null }"
        )
        assertTrue(prepare, cleared >= 0 && ask > cleared && back > ask)
        assertFalse(adapter.contains("suspend fun readyForSeriesUpdate("))

        // The row's _SYNC_ID goes as the sync adapter, the row stays dirty, its mapping as it is.
        val clear = block("private fun clearSingleEditSyncId(")
        assertTrue(clear, clear.contains("SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), rowId"))
        assertTrue(clear, clear.contains("putNull(CalendarContract.Events._SYNC_ID) put(CalendarContract.Events.DIRTY, 1)"))
        assertFalse(clear, clear.contains("calendarEventSyncDao"))

        // The edit's deletion is the deleted row's, settled the same way, keeping the row.
        val one = body("private suspend fun deleteCancelledSingleEdit(")
        assertTrue(one, one.contains("events = listOf(CalendarEventSyncOperation(id = mapping.protonEventId, deletionReason = 0))"))
        assertTrue(one, one.contains("memberId = edit.context.memberId,"))
        assertTrue(one, one.contains(
            "return settleDeleteResponse( account, provider, edit.row.androidEventId, mapping, edit.context.calInfo, response, quiet, syncResult, " +
                "keepRow = !edit.tombstone )"
        ))
        // Its line as the deletion goes, quiet as settleEditBySeries decided it (review finding R6-2), before the request.
        assertTrue(one, one.indexOf("logSingleEditDeletion(edit, quiet)") in 0 until one.indexOf("apiClient.syncCalendarEvents("))
        assertTrue(body("private fun logSingleEditDeletion(").contains(
            "SyncLog.i( TAG, CancelledSingleEdits.deletionLine( edit.row.androidEventId, edit.mapping.protonEventId, edit.tombstone, " +
                "edit.repaired, edit.quiet, quiet, edit.seriesGone ) )"
        ))
        assertTrue(one, one.contains("} catch (e: kotlinx.coroutines.CancellationException) { throw e }"))
        val settle = body("private suspend fun settleDeleteResponse(")
        assertTrue(settle, settle.contains(
            "calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId) " +
                "if (keepRow) clearCancelledRow(provider, account, androidEventId) " +
                "else removeTombstone(provider, account, androidEventId) " +
                "synchronized(syncResult.stats) { syncResult.stats.numDeletes++ } return keepRow"
        ))
        // Refused for good (per operation, the third rejection, or a read-only calendar over HTTP), the edit's row stays
        // until the next download writes Proton's copy over it (restoreCancelledEdit), its DIRTY cleared; a tombstone goes
        // as before (restoreRefusedDelete).
        assertEquals(settle, 3, settle.split("restoreRefused(account, provider, mapping, androidEventId, ").size - 1)
        assertEquals(settle, 3, settle.split(", syncResult, keepRow)").size - 1)
        assertFalse(settle, settle.contains("restoreRefusedDelete("))
        val restore = body("private suspend fun restoreRefused(")
        assertTrue(restore, restore.contains("if (!keepRow) return restoreRefusedDelete(account, provider, mapping, androidEventId, reason, syncResult)"))
        val kept = restore.indexOf("restoreCancelledEdit(account, provider, mapping, androidEventId, reason, syncResult, seriesRefused)")
        // Its Proton id back before its DIRTY goes (review finding F1 of the merge of B-119): left without one, the clean,
        // cancelled, unmarked row was a download placeholder by every test, which the series' next download purged.
        val id = restore.indexOf("writeSyncIdBack(provider, account, androidEventId, mapping.protonEventId)")
        val forgot = restore.indexOf("forgetEventDeletionRefusals(account.name, androidEventId)")
        // And shown again: a copy of Proton's without a STATUS, as this app's own edits are, left it hidden for good.
        val clean = restore.indexOf("clearCancelledRow(provider, account, androidEventId, shown = true)")
        assertTrue(body("private fun clearCancelledRow(").contains(
            "put(CalendarContract.Events.DIRTY, 0) if (shown) put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CONFIRMED)"
        ))
        assertTrue(restore, kept > 0 && id > kept && forgot > id && clean > forgot)
        assertFalse(restore, restore.contains("removeTombstone"))
        // The purge it would otherwise have met: a clean cancelled row of the series without a _SYNC_ID (and since review
        // finding R13-UI-1 never one a mapping names).
        val purge = block("private fun purgeExdatePlaceholders(")
        assertTrue(purge, purge.contains("PlaceholderPurge.selection(androidCalId, masterProtonId, keepOwn, tracked)"))
        val (selection, _) = PlaceholderPurge.selection(1L, "made-up-series", keepOwn = false, tracked = emptySet())
        assertTrue(selection, selection.contains("${CalendarContract.Events.DIRTY} = 0") && selection.contains("${CalendarContract.Events._SYNC_ID} IS NULL"))
        // Its log names what Proton refused: the series' update (the edit's deletion never went) or the deletion.
        val restored = body("private fun restoreCancelledEdit(")
        assertTrue(restored, restored.contains(
            "if (seriesRefused) \"Proton keeps single edit \${mapping.protonEventId} (row \$rowId): it refused the update of its series"
        ))
        // A tombstone's deletion is as it was: uploadDeletedRow keeps the default.
        val deleted = body("private suspend fun uploadDeletedRow(")
        assertTrue(deleted, deleted.contains("settleDeleteResponse( account, provider, row.androidEventId, mapping, deleteCalInfo, response, quiet, syncResult )"))
    }

    @Test
    fun `Proton's copy is read once for what the mapping lacks, its IsOrganizer kept, and a failed read waits`() {
        // Once per run and row (review findings F3 and F6 of the merge of B-119): a second caller of the run, as the guests'
        // way after the step of the cancelled single edits, takes what the first read, its failure counted once.
        val once = body("private fun readProtonCopy(")
        val cached = once.indexOf("run?.get(rowId to lastingWaits)?.let { return it.over(mapping) }")
        val fetched = once.indexOf("return fetchProtonCopy(account, mapping, rowId, syncResult, lastingWaits).also { run?.put(rowId to lastingWaits, it) }")
        assertTrue(once, once.contains("val run = protonCopiesOfRun[account.name]") && cached >= 0 && fetched > cached)
        val over = adapter.substringAfter("fun over(current: CalendarEventSyncEntity): ProtonCopy =").substringBefore("\n    }")
        assertTrue(over, squash(over).contains(
            "if (mapping == null) this else ProtonCopy( current.copy( cachedIsOrganizer = current.cachedIsOrganizer ?: mapping.cachedIsOrganizer, " +
                "cachedRecurrenceId = current.cachedRecurrenceId ?: mapping.cachedRecurrenceId ), cancelled, gone, lasting )"
        ))
        // Opened afresh by each upload, before anything of the run reads a copy.
        assertEquals(1, squash(code(adapter)).split("protonCopiesOfRun[account.name] = ").size - 1)
        val read = block("private fun fetchProtonCopy(")
        assertTrue(read, read.contains("apiClient.getCalendarEvent(account.name, mapping.protonCalendarId, mapping.protonEventId)"))
        // Gone from Proton: the deletion pass decides, nothing counted. Any other failure counts as an upload's, but for a
        // deleted row's read, which goes without it when the failure is the event's own (review finding F4 of that merge).
        val gone = read.indexOf("if (!response.isSuccessful && RepairHold.eventGone(response.code(), errorBody)) {")
        val goneAnswer = read.indexOf("ProtonCopy(null, gone = true)")
        val lasting = read.indexOf("} else if (!lastingWaits && EventUploadRefusals.isRefusal(response.code(), ProtonApiError.parse(errorBody)?.first)) {")
        val lastingAnswer = read.indexOf("ProtonCopy(null, lasting = true)")
        val counted = read.indexOf("reportUploadNotTaken(account, syncResult, rowId, response.code(), errorBody, \"read an event from Proton\", null)")
        assertTrue(read, gone >= 0 && goneAnswer > gone && lasting > goneAnswer && lastingAnswer > lasting && counted > lastingAnswer)
        assertTrue(read, read.contains("} catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {"))
        assertTrue(read, read.contains(
            "if (!lastingWaits && !me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(e)) { SyncLog.w(TAG,"
        ))
        assertTrue(read, read.contains("uploadThrew(account, syncResult, rowId, \"Could not read an event from Proton: \${e.message}\", e) ProtonCopy(null)"))
        // Cancelled there or not, from the cleartext cards; IsOrganizer and, since the review of round 7 (finding F3), the
        // RECURRENCE-ID line cached only where none was, as the download caches them (extractEventCacheFields).
        assertTrue(read, read.contains("} else { protonCopyOf(account, mapping, rowId, event) }"))
        val copied = body("private fun protonCopyOf(")
        assertTrue(copied, copied.contains("CancelledSingleEdits.cancelledOnProton(cleartextCards(event.sharedEvents) + cleartextCards(event.calendarEvents))"))
        assertTrue(copied, copied.contains(
            "if (mapping.cachedIsOrganizer == null) { runBlocking { calendarEventSyncDao.setIsOrganizer(account.name, mapping.protonEventId, event.isOrganizer) } }"
        ))
        assertTrue(copied, copied.contains(
            "val learned = if (mapping.cachedRecurrenceId != null) null else extractEventCacheFields(event).recurrenceId?.takeIf { it.isNotBlank() } " +
                "if (learned != null) runBlocking { calendarEventSyncDao.setRecurrenceId(account.name, mapping.protonEventId, learned) }"
        ))
        assertTrue(copied, copied.contains(
            "mapping.copy(cachedIsOrganizer = mapping.cachedIsOrganizer ?: event.isOrganizer, cachedRecurrenceId = mapping.cachedRecurrenceId ?: learned), " +
                "cancelled = cancelled"
        ))
        assertTrue(block("private fun cleartextCards(").contains("parts.orEmpty().filter { it.type == 0 || it.type == 2 }.map { it.data }"))
        val dao = squash(File("src/main/java/me/proton/sync/db/daos/SyncDaos.kt").readText())
        assertTrue(dao, dao.contains(
            "@Query(\"UPDATE calendar_event_sync SET cached_is_organizer = :isOrganizer WHERE account_name = :accountName AND " +
                "proton_event_id = :protonId AND cached_is_organizer IS NULL\") suspend fun setIsOrganizer(accountName: String, protonId: String, isOrganizer: Int): Int"
        ))
        assertTrue(dao, dao.contains(
            "@Query(\"UPDATE calendar_event_sync SET cached_recurrence_id = :recurrenceId WHERE account_name = :accountName AND " +
                "proton_event_id = :protonId AND cached_recurrence_id IS NULL\") suspend fun setRecurrenceId(accountName: String, protonId: String, recurrenceId: String): Int"
        ))
        // The series of deleted dates: its IsOrganizer known first (a guest's goes the guests' way); not read, they wait.
        val parent = body("private suspend fun uploadCancelledOccurrenceParent(")
        assertTrue(parent, parent.contains("val mappingBefore = withKnownOrganizer(account, parentId, syncResult)"))
        assertTrue(parent, parent.indexOf("val guest = GuestExclusions.isGuestCopy(mappingBefore?.cachedIsOrganizer)") > parent.indexOf("withKnownOrganizer("))
        val known = body("private fun withKnownOrganizer(")
        assertTrue(known, known.contains("val mapping = runBlocking { calendarEventSyncDao.getByAndroidId(account.name, rowId) }"))
        assertTrue(known, known.contains("if (mapping == null || mapping.cachedIsOrganizer != null) return mapping"))
        assertTrue(known, known.contains("return readProtonCopy(account, mapping, rowId, syncResult).mapping ?: mapping"))
        val gate = body("private fun beforeParentUpload(")
        assertTrue(gate, gate.indexOf("if (mapping.cachedIsOrganizer == null) return UploadOutcome.RETRY") in 0 until gate.indexOf("GuestExclusions.isGuestCopy("))
        // A deleted single edit, or a deleted event whose deletion may mail its guests: its IsOrganizer known first (an
        // invitation's single edit goes as Proton web deletes it; the cancellation goes only for this account's own event);
        // not read, it waits; gone from Proton, the plain deletion finds it gone.
        val deleted = body("private suspend fun uploadDeletedRow(")
        val learned = deleted.indexOf(
            "val read = deletedRowMapping(account, provider, stored, row, suppressAttendeeEmails, syncResult) ?: return"
        )
        assertTrue(deleted, learned >= 0 && learned < deleted.indexOf("GuestExclusions.isGuestSingleEdit(mapping.cachedIsOrganizer, isSingleEdit(row, mapping))"))
        val edit = body("private fun deletedRowMapping(")
        // Read only where the record says too little (GuestExclusions.deletionReadsCopy, its rule tested in
        // GuestExclusionsTest): a single edit by its row first (review finding F3 of round 7: an old mapping records no
        // RECURRENCE-ID either), and whether the deletion may mail asked only where that decides.
        val rule = edit.indexOf(
            "val readsCopy = GuestExclusions.deletionReadsCopy( mapping.cachedIsOrganizer, isSingleEdit(row, mapping), " +
                "!mapping.cachedRecurrenceId.isNullOrBlank(), mapping.sharedFingerprint != null ) " +
                "{ deletionMayMail(account, provider, mapping, row.androidEventId, suppressAttendeeEmails) || " +
                "(mapping.cachedIsOrganizer == null && editsGoingWith(account, provider, row.androidEventId, mapping, organizer = 1).isNotEmpty()) }"
        )
        val none = edit.indexOf("if (!readsCopy) return mapping")
        val copyRead = edit.indexOf("val copy = readProtonCopy(account, mapping, row.androidEventId, syncResult, lastingWaits = false)")
        assertTrue(edit, rule >= 0 && none > rule && copyRead > none)
        assertTrue(block("private fun isSingleEdit(").contains("GuestExclusions.isSingleEdit(row.originalId, row.originalSyncId, mapping.cachedRecurrenceId)"))
        assertTrue(edit, edit.contains("return copy.mapping ?: mapping.takeIf { copy.gone || copy.lasting }"))
        val mail = body("private fun deletionMayMail(")
        assertTrue(mail, mail.contains("if (suppressAttendeeEmails) return false"))
        assertTrue(mail, mail.contains("if (!prefs.getBoolean(SyncPreferences.sendCalendarCancellationsKey(account.name), false)) return false"))
        assertTrue(mail, mail.contains(
            "return !prefs.getStringSet(SyncPreferences.eventAttendeesKey(mapping.protonEventId), null).isNullOrEmpty() || readAttendees(provider, rowId).isNotEmpty()"
        ))
    }

    @Test
    fun `the legacy fixture makes a mapping an old one for a phone check, and nothing else`() {
        val fixture = squash(code(File("src/main/java/me/proton/sync/calendar/EventCacheDebug.kt").readText()))
        // A mapping from before 1.3.83 records no RECURRENCE-ID either (added in 1.6.13): organizer and both clear it, and
        // recurrence makes one from between those versions, IsOrganizer kept (review finding F3 of round 7: no mode cleared
        // it, so the phone checks of an old single edit's mapping took the new mappings' way).
        assertTrue(fixture, fixture.contains(
            "eventDao.upsert( mapping.copy( cachedIsOrganizer = if (organizer) null else mapping.cachedIsOrganizer, " +
                "cachedRecurrenceId = if (recurrence) null else mapping.cachedRecurrenceId, " +
                "sharedFingerprint = if (baseline) null else mapping.sharedFingerprint, " +
                // And what an update carries over, which no mapping from before 2.2.10 has (round 9, with review finding
                // R9CAL-REV-2): with it the fixture's update used the cache where a real old mapping's reads the event. Nor
                // has one the guests and this member's part as last synced (review finding R11FIX-REV-1).
                "cachedSignedExtras = null, cachedEncryptedExtras = null, guestFingerprint = null, personalBaseline = null ) )"
        ))
        assertTrue(fixture, fixture.contains(
            "val organizer = mode != \"baseline\" && mode != \"recurrence\" val baseline = mode != \"organizer\" val recurrence = mode != \"baseline\""
        ))
        // cancelled (2.2.10, CancelledEditRepair): a single edit's row cancelled as 2.2.9 left one, the record untouched.
        val cancelledMode = fixture.indexOf("if (mode == \"cancelled\") return cancelledFixture(context, account, eventId, mapping.sharedFingerprint != null)")
        assertTrue(fixture, cancelledMode >= 0 && cancelledMode < fixture.indexOf("val organizer = mode != \"baseline\""))
        // event-cache says whether the RECURRENCE-ID and the baseline are recorded, never their values.
        assertTrue(fixture, fixture.contains("\" recurrenceId=\${if (mapping.cachedRecurrenceId.isNullOrBlank()) \"none\" else \"recorded\"}\" +"))
        assertTrue(fixture, fixture.contains("\" baseline=\${if (mapping.sharedFingerprint == null) \"none\" else \"recorded\"}\" +"))
        assertTrue(fixture, fixture.contains(
            "put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CANCELED) put(CalendarContract.Events.DIRTY, 0)"
        ))
        assertTrue(fixture, fixture.contains("me.proton.sync.SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)"))
        assertTrue(fixture, fixture.contains(".remove(SyncPreferences.cancelledEditRepairKey(account.name))"))
        val settings = squash(File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText())
        assertTrue(settings, settings.contains("\"event_cache\", \"event_cache_proton\", \"repair_fixture\", \"legacy_fixture\" -> {"))
        assertTrue(settings, settings.contains("\"legacy_fixture\" -> EventCacheDebug.legacyFixture(applicationContext, account, dao, eventId, mode)"))
        // The activity's command reference names every mode (review finding R7U-2 of round 7: it still read as before the
        // recurrence mode).
        assertTrue(settings, settings.contains("legacy_fixture (event_id, mode = organizer | baseline | recurrence | both | cancelled) |"))
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val scriptFile = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", scriptFile.exists())
        val script = scriptFile.readText()
        assertTrue(script.contains("  event-cache|repair-fixture|legacy-fixture)"))
        assertTrue(script.contains("case \"\$4\" in organizer|baseline|recurrence|both|cancelled) mode=\"\$4\" ;; *) usage ;; esac"))
        assertTrue(script.contains("legacy-fixture <account> <android_event_id> [organizer|baseline|recurrence|both|cancelled]"))
    }

    @Test
    fun `a single edit found gone from Proton while its deletion was under way keeps its row as a cancelled date`() {
        // The answer to the edit's deletion lost on the way: the next download finds it gone. Its row stays (only its mapping
        // goes), so the occurrence stays hidden also where the provider ignores the series' EXDATE column (Samsung's). Since
        // round 11 only for a deletion that mails nobody; any other is the upload's, which tells the guests (SentUpdateTest).
        val vanished = body("private suspend fun deleteVanishedEvents(")
        val kept = vanished.indexOf("val kept = singleEditDeletionBegun(provider, evId)")
        val removed = vanished.indexOf("val removed = if (kept) 0 else deleteEventRow(provider, account, evId, androidCalId)")
        val unmapped = vanished.indexOf("calendarEventSyncDao.deleteByProtonId(account.name, protonId) if (removed > 0)")
        val skipped = vanished.indexOf("if (kept) { SyncLog.i(TAG,")
        val purged = vanished.indexOf("purgeAfterDelete(provider, account, androidCalId, protonId)")
        assertTrue(vanished, kept >= 0 && removed > kept && unmapped > removed && skipped > unmapped && purged > skipped)
        // Only such a row: live, cancelled, an exception, dirty, its _SYNC_ID gone.
        val begun = block("private fun singleEditDeletionBegun(")
        assertTrue(begun, begun.contains(
            "c.moveToFirst() && c.getString(0).isNullOrBlank() && !c.isNull(1) && !c.isNull(2) && " +
                "c.getInt(2) == CalendarContract.Events.STATUS_CANCELED && c.getInt(3) == 0 && c.getInt(4) != 0"
        ))
        assertTrue(begun, begun.contains("CalendarContract.Events._SYNC_ID, CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events.STATUS,"))
        assertTrue(begun, begun.contains("CalendarContract.Events.DELETED, CalendarContract.Events.DIRTY"))
        assertFalse(adapter.contains("suspend fun singleEditDeletionBegun("))
        // The same in the removal of deletions the user confirmed.
        val confirmed = body("private suspend fun applyConfirmedRemoteDeletions(")
        assertTrue(confirmed, confirmed.contains(
            "if (!singleEditDeletionBegun(provider, evId) && deleteEventRow(provider, account, evId, androidCalId) > 0) deleted++ " +
                "calendarEventSyncDao.deleteByProtonId(account.name, protonId)"
        ))
    }

    @Test
    fun `a cancelled row counts for nobody when a queued cancellation asks who is a guest again`() {
        // A single edit deleted on Proton keeps its cancelled row on the phone, with its guest rows.
        val guests = body("private fun currentGuestsOfUid(")
        assertTrue(guests, guests.contains(
            "\"\${CalendarContract.Events.UID_2445} = ? AND \${CalendarContract.Events.DELETED} = 0 AND \" + " +
                "\"(\${CalendarContract.Events.STATUS} IS NULL OR \${CalendarContract.Events.STATUS} != ?)\", " +
                "arrayOf(uid, CalendarContract.Events.STATUS_CANCELED.toString()), null"
        ))
        assertEquals(2, CalendarContract.Events.STATUS_CANCELED)
    }

    // ---- The review of the merge of B-119 (2.2.10): a deleted single edit's row, the series' own change, isolation ----

    /** A series row's shared values (EventConflictGuard.SHARED_COLUMNS), made-up, with its EXDATE column [exdate]. */
    private fun seriesValues(exdate: String?, allDay: String = "0", zone: String = "Europe/Berlin"): List<String?> =
        listOf("Made-up title", null, null, "1796544000000", null, "PT1H", allDay, "FREQ=WEEKLY", null, exdate, zone, "1", "0")

    @Test
    fun `a series' own change leaves out the dates told apart that its column holds`() {
        val before = seriesValues("20261201T100000")
        val baseline = EventConflictGuard.fingerprintOf(before)
        // A calendar app deleted the 8 Dec single edit's row and wrote its date into the column: nothing else changed.
        val after = seriesValues("20261201T100000,20261208T100000")
        assertFalse(CancelledSingleEdits.ownChange(after, baseline, setOf("20261208T100000"), "Europe/Berlin"))
        // The same start written in UTC by the app: told by its start.
        assertFalse(CancelledSingleEdits.ownChange(seriesValues("20261201T100000,20261208T090000Z"), baseline, setOf("20261208T100000"), "Europe/Berlin"))
        // Another change of the series too, or another date the app wrote: a change of its own.
        assertTrue(CancelledSingleEdits.ownChange(after.toMutableList().also { it[0] = "Made-up new title" }, baseline, setOf("20261208T100000"), "Europe/Berlin"))
        assertTrue(CancelledSingleEdits.ownChange(seriesValues("20261201T100000,20261208T100000,20261215T100000"), baseline, setOf("20261208T100000"), "Europe/Berlin"))
        // Nothing told apart: the row against its baseline, as for any update.
        assertTrue(CancelledSingleEdits.ownChange(after, baseline, emptySet(), "Europe/Berlin"))
        assertFalse(CancelledSingleEdits.ownChange(before, baseline, emptySet(), "Europe/Berlin"))
        assertFalse(CancelledSingleEdits.ownChange(before, baseline, setOf("20261208T100000"), "Europe/Berlin"))
        // A column that held nothing before (null and empty read the same).
        val none = EventConflictGuard.fingerprintOf(seriesValues(null))
        assertFalse(CancelledSingleEdits.ownChange(seriesValues("20261208T100000"), none, setOf("20261208T100000"), "Europe/Berlin"))
        // An all-day series: dates.
        val allDay = EventConflictGuard.fingerprintOf(seriesValues("20261201", "1", "UTC"))
        assertFalse(CancelledSingleEdits.ownChange(seriesValues("20261201,20261208", "1", "UTC"), allDay, setOf("20261208"), "UTC"))
        // The values kept as written, in their order; a column that holds none of them as it is.
        assertEquals(
            " 20261201T100000, 20261215T100000",
            CancelledSingleEdits.withoutDates(seriesValues(" 20261201T100000, 20261208T100000, 20261215T100000"), setOf("20261208T100000"), "Europe/Berlin")[EventConflictGuard.COLUMN_EXDATE]
        )
        assertEquals(before, CancelledSingleEdits.withoutDates(before, setOf("20261208T100000"), "Europe/Berlin"))
        assertEquals(seriesValues(null), CancelledSingleEdits.withoutDates(seriesValues(null), setOf("20261208T100000"), "Europe/Berlin"))
    }

    @Test
    fun `a series' update for dates told apart has no change of its own while its row waits for no upload`() {
        // Review finding F5 of the merge of B-119: a clean row has no change of its own, whatever its baseline (none for a
        // mapping last written before 1.6.25); a dirty one is compared without the dates told apart (finding F2).
        val own = body("private fun ownSharedChange(")
        val plain = own.indexOf(
            "val apart = exdatesToldApart[id] if (apart == null && datesTold.isEmpty()) return guestsSeeAChange(read.shared, baseline)"
        )
        val clean = own.indexOf("if (apart != null && !isRowDirty(provider, id)) return false")
        val unknown = own.indexOf("if (baseline == null) return true")
        // The row as the update sends it, never as it is by now (round 11): an edit saved since goes up, and is mailed, next.
        val told = own.indexOf("return CancelledSingleEdits.ownChange(read.shared, baseline, apart.orEmpty() + datesTold, zone)")
        assertTrue(own, plain >= 0 && clean > plain && unknown > clean && told > unknown)
        assertTrue(own, own.contains("val zone = ICalUtils.normalizeTimezone(read.shared.getOrNull(EventConflictGuard.COLUMN_EVENT_TIMEZONE) ?: \"UTC\")"))
        assertFalse(own, own.contains("readSharedValues(") || own.contains("fingerprintLocalRow("))
    }

    @Test
    fun `a deleted single edit's occurrence is told by what its series shows on the phone`() {
        assertEquals(CancelledSingleEdits.Occurrence.EXCLUDED, CancelledSingleEdits.occurrenceOf(true, true) { error("not asked") })
        assertEquals(CancelledSingleEdits.Occurrence.EXCLUDED, CancelledSingleEdits.occurrenceOf(true, false) { true })
        assertEquals(CancelledSingleEdits.Occurrence.BACK, CancelledSingleEdits.occurrenceOf(true, false) { false })
        assertEquals(CancelledSingleEdits.Occurrence.UNKNOWN, CancelledSingleEdits.occurrenceOf(true, false) { null })
        // Its series deleted too: whose occurrence it is cannot be told (the series' own cancellation goes as before).
        assertEquals(CancelledSingleEdits.Occurrence.UNKNOWN, CancelledSingleEdits.occurrenceOf(false, true) { true })
        assertEquals(CancelledSingleEdits.Occurrence.UNKNOWN, CancelledSingleEdits.occurrenceOf(false, false) { false })
    }

    @Test
    fun `a deleted single edit whose occurrence stays hidden goes as a cancelled one, the series' update first`() {
        val plan = body("private fun planCancelledSingleEdits(")
        assertTrue(plan, plan.contains("for (row in exceptions) { if (row.deleted != 1) continue val mapping = mappings[row.androidEventId] ?: continue"))
        assertTrue(plan, plan.contains("val (action, known) = deletedSingleEditAction(account, provider, row, mapping, uploadContext, syncResult)"))
        assertTrue(plan, plan.contains("if (action == CancelledSingleEdits.Action.WAIT) plan.out.add(row.androidEventId)"))
        assertTrue(plan, plan.contains(
            "plan.edits.add(singleEditDeletion(provider, row, known, uploadContext, tombstone = true, repaired, shared = null))"
        ))
        val action = body("private fun deletedSingleEditAction(")
        // Only this account's own (an invitation's is the guests' rule's), only while its occurrence stays hidden; what
        // its record lacks read from Proton (a failure of the event's own: it goes on as before), then the series' gates.
        // A single edit by its row (review finding F3 of round 7): a mapping last written before 1.6.13 records no
        // RECURRENCE-ID, and such an edit's deletion went beside its series' update.
        val guest = action.indexOf("if (uploadContext == null || row.originalId == null || mapping.cachedIsOrganizer == 0) return asBefore")
        assertFalse(action, action.contains("cachedRecurrenceId"))
        val hidden = action.indexOf("if (deletedEditOccurrence(provider, row.androidEventId) != CancelledSingleEdits.Occurrence.EXCLUDED) return asBefore")
        val read = action.indexOf("val copy = readProtonCopy(account, mapping, row.androidEventId, syncResult, lastingWaits = false)")
        val notRead = action.indexOf(
            "copy.mapping ?: return (if (copy.gone || copy.lasting) CancelledSingleEdits.Action.AS_BEFORE else CancelledSingleEdits.Action.WAIT) to mapping"
        )
        val organiser = action.indexOf("if (known.cachedIsOrganizer != 1) return CancelledSingleEdits.Action.AS_BEFORE to known")
        val now = action.indexOf("return singleEditDeletesNow(account, uploadContext, row, syncResult) to known")
        assertTrue(action, guest >= 0 && hidden > guest && read > hidden && notRead > read && organiser > notRead && now > organiser)
        val occurrence = body("private fun deletedEditOccurrence(")
        assertTrue(occurrence, occurrence.contains("seriesLive = !series.deleted,"))
        assertTrue(occurrence, occurrence.contains("inColumn = occurrence.instance in GuestExclusions.instantsOf(series.column, series.zone, series.allDay),"))
        assertTrue(occurrence, occurrence.contains("hiddenByRow = { cancelledRowAt(provider, seriesId, occurrence.instance, rowId) }"))
        val row = block("private fun cancelledRowAt(")
        assertTrue(row, row.contains(
            "arrayOf(seriesId.toString(), instance.toString(), CalendarContract.Events.STATUS_CANCELED.toString(), except.toString())"
        ))
        // Its emails follow what the phone shows: no cancellation of an occurrence that is back; a cancelled row's is deleted.
        val mail = body("private fun sendDeletionCancellations(")
        // Asked of every deleted row (review finding F3 of round 7): a row that is no exception reads UNKNOWN.
        assertTrue(mail, mail.contains("if (!rowKept && deletedEditOccurrence(provider, androidEventId) == CancelledSingleEdits.Occurrence.BACK) {"))
        assertFalse(mail, mail.contains("cachedRecurrenceId"))
        val settle = body("private suspend fun settleDeleteResponse(")
        assertTrue(settle, settle.contains(
            "if (!suppressAttendeeEmails) { calendarEventSyncDao.setUpdateSent(account.name, mapping.protonEventId, SentUpdate.TOLD) " +
                "sendDeletionCancellations(account, provider, androidEventId, mapping, calInfo, keepRow) }"
        ))
        assertEquals(
            "Local event 41 is a single edit of Proton's deleted on this phone with its occurrence excluded there, its series up to date " +
                "on Proton, deleting the edit made-up-edit on Proton",
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = true, repaired = false, passed = false, quiet = false)
        )
        // The one-time repair's rows (the owner's decision of 2026-12-19, "Email future ones"): a past occurrence quietly,
        // one still to come with its cancellation, as any other.
        assertEquals(
            "Local event 41 is a single edit of Proton's cancelled on this phone: its date went up with its series' update, deleting " +
                "the edit made-up-edit on Proton (cancelled before 2.2.10, its occurrence past: nobody is emailed)",
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = false, repaired = true, passed = true, quiet = true)
        )
        assertEquals(
            "Local event 41 is a single edit of Proton's cancelled on this phone: its date went up with its series' update, deleting " +
                "the edit made-up-edit on Proton (cancelled before 2.2.10, its occurrence still to come: its guests get its " +
                "cancellation where cancellations are sent, and no update of the series)",
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = false, repaired = true, passed = false, quiet = false)
        )
        // One still to come that a Local to Remote full re-sync sends goes quietly (settleEditBySeries: ownQuiet), and its
        // line says so (review finding R6-2: it said its guests get its cancellation, while nobody was mailed).
        assertEquals(
            "Local event 41 is a single edit of Proton's cancelled on this phone: its date went up with its series' update, deleting " +
                "the edit made-up-edit on Proton (cancelled before 2.2.10, a full re-sync's: nobody is emailed)",
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = false, repaired = true, passed = false, quiet = true)
        )
        // A past one is past, a full re-sync's or not.
        assertEquals(
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = false, repaired = true, passed = true, quiet = true),
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = false, repaired = true, passed = true, quiet = false)
        )
        assertEquals(
            "Local event 41 is a single edit of Proton's cancelled on this phone: its date went up with its series' update, deleting " +
                "the edit made-up-edit on Proton",
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = false, repaired = false, passed = false, quiet = false)
        )
        // A row the repair did not hand over says nothing of emails, a full re-sync's or not (as before the repair).
        assertEquals(
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = false, repaired = false, passed = false, quiet = false),
            CancelledSingleEdits.deletionLine(41, "made-up-edit", tombstone = false, repaired = false, passed = false, quiet = true)
        )
    }

    @Test
    fun `one series' step or one edit's that throws leaves the others going, its rows waiting`() {
        // Review finding F2 of the merge of B-119: the step ran before the parallel uploads with no catch of its own.
        val edits = body("private suspend fun deleteCancelledSingleEdits(")
        assertTrue(edits, edits.contains(
            "} catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { " +
                "singleEditsThrew(account, provider, ofSeries, parentExdateOutcomes[parentId], e, syncResult) continue }"
        ))
        assertTrue(edits, edits.contains(
            "} catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { " +
                "singleEditsThrew(account, provider, listOf(edit), outcome, e, syncResult) }"
        ))
        // A cancelled row's Proton id back unless its series' update went; each row counted.
        val threw = body("private fun singleEditsThrew(")
        assertTrue(threw, threw.contains(
            "if (outcome != UploadOutcome.DONE && !edit.tombstone) writeSyncIdBack(provider, account, edit.row.androidEventId, edit.mapping.protonEventId)"
        ))
        assertTrue(threw, threw.contains("singleEditThrew(account, syncResult, edit.row, e)"))
        val one = body("private fun singleEditThrew(")
        assertTrue(one, one.contains(
            "if (row.deleted != 1 || me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(e)) { " +
                "uploadThrew(account, syncResult, row.androidEventId, \"Could not send a deleted occurrence to Proton: \${e.message}\", e) } " +
                "else { synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ } }"
        ))
        // Each row's judgement its own, in the step before them.
        val each = body("private inline fun planRow(")
        assertTrue(each, each.contains(
            "try { step() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { " +
                "plan.out.add(row.androidEventId) singleEditThrew(account, syncResult, row, e) }"
        ))
        assertEquals(2, squash(code(adapter)).split("planRow(account, row, plan, syncResult) {").size - 1)
        // A cancellation that cannot be built never ends a deletion's settle.
        val mail = body("private fun sendDeletionCancellations(")
        assertTrue(mail, mail.contains(
            "try { mailDeletionCancellations(account, provider, androidEventId, mapping, calInfo) } " +
                "catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { SyncLog.w(TAG,"
        ))
    }

    @Test
    fun `a single edit waits for its series' collision prompt only where nothing else stops the series' update`() {
        // Review finding F1 of round 7: such a wait keeps no open Local to Remote full re-sync's record
        // (CalendarSyncAdapter.heldForAnswer), as the series' own row, which readDirtyRows holds back, keeps none.
        assertTrue(CancelledSingleEdits.waitsForAnswer(context = true, seriesOrganized = true, seriesHeld = true))
        assertFalse("not held", CancelledSingleEdits.waitsForAnswer(true, true, false))
        assertFalse("no calendar context: no answer of the user's", CancelledSingleEdits.waitsForAnswer(false, true, true))
        assertFalse("IsOrganizer not read", CancelledSingleEdits.waitsForAnswer(true, null, true))
        assertFalse("a guest's series goes the guests' way", CancelledSingleEdits.waitsForAnswer(true, false, true))
        // Every such one waits (deleteNow), whatever else it waits for.
        for (reset in listOf(false, true)) for (reminders in listOf(false, true)) {
            assertEquals(Action.WAIT, CancelledSingleEdits.deleteNow(true, true, seriesHeld = true, seriesReset = reset, remindersUnread = reminders))
        }
    }

    @Test
    fun `the series' update for its deleted edits asks the full re-sync's question of a row that covers it`() {
        // Review finding F2 of round 7: asked of a tombstone, the question read that row alone (a deletion goes up on its own,
        // FullResyncRules.seriesOf), while the update carries the series' row: a series changed after the press went up with
        // no emails beside a deleted edit still as prepared.
        val series = 1L
        val tombA = DirtyRow(androidEventId = 21, androidCalId = 7, deleted = 1, syncId = "made-up-edit-a", originalId = series)
        val tombB = DirtyRow(androidEventId = 22, androidCalId = 7, deleted = 1, syncId = "made-up-edit-b", originalId = series)
        val cancelled = DirtyRow(androidEventId = 23, androidCalId = 7, deleted = 0, originalId = series)
        assertEquals(
            "a live cancelled edit, whose question reads the series' rows", cancelled,
            CancelledSingleEdits.updateAsker(listOf(tombA to true, cancelled to false, tombB to true))
        )
        assertEquals(
            "every edit a tombstone: the series' own row", DirtyRow(androidEventId = series, androidCalId = 7, deleted = 0),
            CancelledSingleEdits.updateAsker(listOf(tombA to true, tombB to true))
        )
        assertNull(CancelledSingleEdits.updateAsker(emptyList()))
        // The series' own row is a series to the question: its update reads its row and its cancelled occurrences.
        assertEquals(series, FullResyncRules.seriesOf(series, null, cancelled = false, deleted = false))
        // The scenario: a Local to Remote record open, the edit's row deleted before the press with its date written into
        // the series' column (both stamped so), the series' title changed after it. The start of the upload decides the
        // tombstone alone (a deletion goes on its own), never the series.
        val decided = FullResyncRules.resyncUploads(
            listOf(
                FullResyncRules.UploadRow(series, null, cancelled = false, deleted = false, asResync = false),
                FullResyncRules.UploadRow(21, series, cancelled = false, deleted = true, asResync = true),
            )
        )
        assertEquals(setOf(21L), decided)
        // resyncNoEmails answers no for a row the start did not decide: the series' update goes with its emails ...
        val asker = CancelledSingleEdits.updateAsker(listOf(tombA to true))!!
        assertFalse(asker.androidEventId in decided)
        // ... while the edit's own deletion still goes as the re-sync's: settleEditBySeries asks its own row.
        assertTrue(tombA.androidEventId in decided)
        // A tombstone's question reads no other row: the series' change could never reach it.
        assertEquals(null, FullResyncRules.seriesOf(21, series, cancelled = false, deleted = true))
        // The question itself: its id and its series, nothing else of the row (resyncNoEmails, FullResyncCalendar.stillResync).
        val noEmails = squash(code(adapter.substringAfter("private fun resyncNoEmails(").substringBefore("\n    }\n")))
        assertTrue(noEmails, noEmails.contains("if (record == null || !record.localToRemote || row.androidEventId !in decided) return false"))
        val still = squash(code(File("src/main/java/me/proton/sync/calendar/FullResyncCalendar.kt").readText()
            .substringAfter("fun stillResync(").substringBefore("\n    }\n")))
        assertTrue(still, still.contains("val own = ResyncFingerprint.readStatesOf(q, listOf(row.androidEventId)).firstOrNull() ?: return false"))
        assertTrue(still, still.contains("own.id, row.originalId, cancelled = row.originalId != null && own.status == CalendarContract.Events.STATUS_CANCELED,"))
        assertFalse(still, Regex("row\\.(?!androidEventId|originalId)").containsMatchIn(still))
    }

    @Test
    fun `a deleted row that is no exception tells no occurrence, so every deletion may ask`() {
        // Review finding F3 of round 7: sendDeletionCancellations asks deletedEditOccurrence of every tombstone now, not only
        // of a mapping recording a RECURRENCE-ID: a row without ORIGINAL_INSTANCE_TIME or ORIGINAL_ID reads UNKNOWN, and its
        // cancellation goes as before.
        val read = block("private fun readOccurrence(")
        assertTrue(read, read.contains("if (!c.moveToFirst() || c.isNull(0)) null"))
        assertTrue(read, read.contains("if (c.isNull(2)) null else c.getLong(2)"))
        val occurrence = body("private fun deletedEditOccurrence(")
        assertTrue(occurrence, occurrence.contains("val occurrence = readOccurrence(provider, rowId) ?: return CancelledSingleEdits.Occurrence.UNKNOWN"))
        assertTrue(occurrence, occurrence.contains("val seriesId = occurrence.seriesRowId ?: return CancelledSingleEdits.Occurrence.UNKNOWN"))
        // A guest's cancelled single edit is a pending exception row: no RECURRENCE-ID asked of its mapping either.
        val edit = body("private fun guestEditCancelled(")
        assertFalse(edit, edit.contains("cachedRecurrenceId"))
    }

    /** Changed, then deleted while the sync that sends the change is running: the phone hid it, Proton and the guests kept it (B-126, 2.2.14). */
    @Test
    fun `an occurrence deleted while the sync runs waits for the next one`() {
        // Asked before anything is sent or settled for the row, against the rows of this run alone.
        val row = body("private suspend fun uploadModifiedRow(")
        val asked = row.indexOf("if (cancelledSinceStart(account, row)) return")
        assertTrue(row, asked > row.indexOf("CalendarContract.Events.STATUS_CANCELED) {") && asked < row.indexOf("uploadCancelledOccurrenceParent(") && asked < row.indexOf("settleCancelledOccurrence("))
        assertTrue(body("private fun planCancelledSingleEdits(").contains("cancelledAtStart[account.name] = cancelled?.keys.orEmpty()"))
        val send = body("private suspend fun sendCancelledSingleEdits(")
        assertTrue(send, send.indexOf("cancelledAtStart[account.name] = emptySet()") in 0 until send.indexOf("planCancelledSingleEdits("))
        val since = body("private fun cancelledSinceStart(")
        assertTrue(since, since.contains("if (row.androidEventId in cancelledAtStart[account.name].orEmpty()) return false") && since.contains("runNotes?.edited(row.androidEventId)"))
        // Plain occurrences are looked at with the others, and one whose state cannot be read waits.
        val plan = body("private fun planCancelledSingleEdits(")
        assertTrue(plan, plan.contains("cancelledSharedValues(account, provider, standing.map { it.androidEventId }, syncResult)") && plan.contains("if (cancelled == null) standing.mapTo(plan.out)"))
        // Deleted between that question and the upload's own read of the event.
        val upload = body("private suspend fun uploadModifiedEvent(")
        val late = upload.indexOf("if (row.originalId != null && row.eventStatus == CalendarContract.Events.STATUS_CANCELED) { runNotes?.edited(androidEventId) return UploadOutcome.RETRY }")
        assertTrue(upload, late in 0 until upload.indexOf("ProtonDates.hasStart("))
    }
}
