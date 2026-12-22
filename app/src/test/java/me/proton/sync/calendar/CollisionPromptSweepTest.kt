package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The calendar's collision prompts go with their event (2.2.10, checked with the contacts' two stuck prompts on the Note
 * 10+): the sweep that takes them down ran at the start of each calendar sync only, so the prompt about an event that very
 * sync removed asked on until the next one. It runs once more when the sync is done. Made-up ids only.
 */
class CollisionPromptSweepTest {

    /** The events held for an answer, sync after sync: [endSweep] whether a sync sweeps when it is done, as it does since 2.2.10. */
    private class Phone(val endSweep: Boolean) {
        val mapped = linkedSetOf("e1", "e2")
        var held = linkedSetOf("e1", "e2")

        private fun sweep() { held = LinkedHashSet(sweepHolds(held, stillMapped = held.intersect(mapped), stillOnPhone = emptySet()).remaining) }

        /** One sync, which removes [gone] from the phone, or sends their deletion: row and mapping go. */
        fun sync(gone: Set<String> = emptySet()) {
            sweep()
            mapped -= gone
            if (endSweep) sweep()
        }
    }

    @Test
    fun `the prompt goes in the sync that removes its event, and the open one's stays`() {
        val phone = Phone(endSweep = true)
        phone.sync(gone = setOf("e1"))
        assertEquals(setOf("e2"), phone.held)
        phone.sync()
        phone.sync()
        assertEquals("still there, still asked about", setOf("e2"), phone.held)

        // Through 2.2.9: up until the next sync, whose start took it down.
        val old = Phone(endSweep = false)
        old.sync(gone = setOf("e1"))
        assertEquals(setOf("e1", "e2"), old.held)
        old.sync()
        assertEquals(setOf("e2"), old.held)
    }

    private val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines()
            .filterNot { it.trim().startsWith("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
    }

    @Test
    fun `each calendar sync sweeps before its download and once more when it is done`() {
        val run = body("private fun doPerformSync(")
        val performed = run.indexOf("performCalendarSync(account, provider, syncResult, triggerType)")
        val swept = run.indexOf("sweepStaleConflictHolds(account, provider)")
        // Inside the run, so a sync that failed on the way leaves it to the next one, and off performCalendarSync, which it
        // would grow (the ART limits).
        assertTrue(run, performed >= 0 && swept > performed && swept < run.indexOf("SyncUtils.savePostSyncResult("))
        val perform = body("private suspend fun performCalendarSync(")
        assertTrue(perform, perform.indexOf("sweepStaleConflictHolds(") in 0 until perform.indexOf("fetchCalendarList("))
        // Its removals, and the uploads that send the phone's deletions, are performCalendarSync's: all before the last sweep.
        for (step in listOf("applyConfirmedRemoteDeletions(", "reconcileDeletedEvents(", "uploadDirtyEvents(", "removeCalendarsGoneFromServer(")) {
            assertTrue(step, perform.contains(step))
        }
    }

    @Test
    fun `Use Proton's about an event deleted on the phone since brings it back instead of deleting it (full review)`() {
        // The answer only stores itself: the row stays deleted, and the next upload would send that.
        val receiver = java.io.File("src/main/java/me/proton/sync/calendar/EventConflictReceiver.kt").readText().replace(Regex("\\s+"), " ")
        val deleted = receiver.indexOf("if (isDeleted(context, accountName, androidEventId)) {")
        assertTrue(receiver, deleted > 0 && receiver.indexOf("return EventConflictGuard.chooseRestore(context, accountName, protonEventId)") in deleted until receiver.indexOf("keepProtons(context, accountName, protonEventId, androidEventId)"))
        // The upload leaves that deletion out, and keeps the hold.
        val rows = body("private suspend fun readDirtyRows(")
        assertTrue(rows, rows.contains("if (!EventConflictGuard.releaseForDeletion(context, account.name, protonId)) continue"))
        // The next run brings it back before its download, and only then does the hold end.
        val sweep = body("private suspend fun sweepStaleConflictHolds(")
        assertTrue(sweep, sweep.indexOf("if (asksAgain) restoreAnswered(account, provider)") in 0 until sweep.indexOf("EventConflictGuard.heldIds("))
        val back = body("private suspend fun restoreAnswered(")
        assertTrue(back, back.contains("if (mapping != null && row != null && !isRowLive(provider, row)) {"))
        // The mapping last: a deleted row without one is taken over by the download, and its deletion goes up.
        val steps = listOf("EventConflictGuard.comingBack(context, account.name, id,", "resetCalendarCursor(", "removeTombstone(", "check(!isRowDeleted(provider, row))", "calendarEventSyncDao.deleteByProtonId(account.name, id)", "EventConflictGuard.restored(").map { back.indexOf(it) }
        assertTrue("$steps", steps.none { it < 0 } && steps == steps.sorted())
        assertTrue(back, back.indexOf("EventConflictGuard.restored(context, account.name, id)") > back.indexOf("resetCalendarCursor("))
        val guard = java.io.File("src/main/java/me/proton/sync/calendar/EventConflictGuard.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(guard.contains("if (protonEventId in restoreIds(c, accountName)) return@synchronized false release(c, accountName, protonEventId) true"))
        assertTrue(guard.contains("if (!isHeld(c, accountName, protonEventId)) return@synchronized false"))
        assertTrue(body("private suspend fun reconcileDeletedEvents(").contains("gone.filter { it.protonEventId !in back }"))
        // Outside a Custom range by its id, until it is here.
        val outside = body("private suspend fun refreshOutsideWindow(")
        assertTrue("also as its calendar's only event", body("private suspend fun fetchEventsDense(").contains("(existingEventMappings.isNotEmpty() || calInfo.id in EventConflictGuard.comingBack(context, account.name).values)"))
        assertTrue(outside, outside.contains("val ids = picked.ids + back") && outside.contains("ids.map { id -> async {"))
        assertTrue(back, back.contains("if (calendarEventSyncDao.getByProtonId(account.name, id) != null) EventConflictGuard.isBack(context, account.name, id)"))
        // Its note ends once it has its mapping, and where Proton no longer has it, before the pass may end early.
        val apply = body("private suspend fun applyFetchedEvents(")
        assertTrue(apply, apply.indexOf("if (existing == null) noteBack(account, event.id)") > apply.indexOf("calendarEventSyncDao.upsert( buildFetchedMapping("))
        assertTrue(outside, outside.indexOf("id !in allTimeIds) EventConflictGuard.isBack(") in 0 until outside.indexOf("existingEventMappings.isEmpty() && back.isEmpty()) return emptyList()"))
        // A run that had read the calendars before the answer saves their old cursors after it.
        val run = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(run.contains("readAnsweredAgain(account) performCalendarSync(account, provider, syncResult, triggerType) // Answered while this run saved the cursors it had read before. readAnsweredAgain(account)"))
        assertTrue(receiver, receiver.contains("EventConflictGuard.noteAnswered(accountName, it.protonCalendarId)"))
        // For a live row the next sync reads it again, whichever that is.
        assertTrue(receiver, receiver.contains("setSyncTag(accountName, listOf(protonEventId), EventRetimePlanner.RETIME_TAG)") && receiver.contains("upsert(it.copy(lastModelEventId = null))"))
    }

    @Test
    fun `a question no longer on screen is asked again, read by its event alone (B-126)`() {
        val held = setOf("shown", "swiped", "gone")
        val again = { canShow: Boolean -> EventConflictGuard.toAskAgain(held, mapped = setOf("shown", "swiped"), canShow) { it == "shown" } }
        // Swiped away or gone with a restart, and the calendar unchanged since: no sync reached the place that asks again.
        assertEquals(setOf("swiped"), again(true))
        // Where Android shows none of the app's prompts, looking again at every sync would bring nothing.
        assertEquals(emptySet<String>(), again(false))
        val sweep = body("private suspend fun sweepStaleConflictHolds(")
        val ask = sweep.indexOf("if (asksAgain) unsentRows(provider, liveRows)?.let { edited -> askAgainForHidden(account, provider, held, claims.filter { it.androidEventId in edited }.map { it.protonEventId }.toSet()) }")
        assertTrue(sweep, ask in 0 until sweep.indexOf("if (sweep.stale.isEmpty()) return"))
        val look = body("private suspend fun askAgainForHidden(")
        assertTrue(look, look.contains("EventConflictGuard.toAskAgain(held, mapped, SyncNotificationHelper.showsPrompts(context)) { SyncNotificationHelper.isEventConflictShowing(context, account.name, it) }"))
        // That event alone, wherever it lies: reading its calendar again never reached one outside the range or gone from Proton,
        // and was done at every sync then (review of B-126).
        assertTrue(look, look.contains("apiClient.getCalendarEvent(account.name, mapping.protonCalendarId, id)"))
        assertTrue(look, look.contains("notifyEventConflict(account, mapping.protonCalendarId, event, row, provider)"))
        assertFalse(look, look.contains("resetCalendarCursor("))
        // Marked to come down again, so "Use Proton's" brings Proton's version outside a Custom range too (re-check of B-126).
        assertTrue(look, look.indexOf("setSyncTag(account.name, listOf(id), EventRetimePlanner.RETIME_TAG)") in 0 until look.indexOf("notifyEventConflict("))
        // Gone from Proton: no version left there to choose, so the question ends and the deletion rules have the event. Else it
        // waited without a word for good. Any other failed answer keeps the question.
        assertTrue(look, look.contains("if (EventDownloadFailures.isGone(response.code(), code)) { EventConflictGuard.release(context, account.name, id)"))
        // Before this run's calendars are compared; the sweep at its end asks for nothing.
        assertTrue(body("private suspend fun performCalendarSync(").contains("sweepStaleConflictHolds( account = account, provider = provider, asksAgain = true )"))
        assertTrue(body("private fun doPerformSync(").contains("sweepStaleConflictHolds(account, provider)"))
    }

    @Test
    fun `it takes a prompt down only on evidence that the event is gone`() {
        val sweep = body("private suspend fun sweepStaleConflictHolds(")
        // The provider could not be read: every hold stays, and so does its prompt.
        assertTrue(sweep, sweep.contains("?: return"))
        assertTrue(sweep, sweep.contains("protonIdsOnPhone(account, provider, unmapped) ?: held"))
        assertTrue(sweep, sweep.contains("SyncNotificationHelper.cancelEventConflict(context, account.name, protonId)"))
    }
}
