package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * How long a "Keep mine" answer to a collision prompt lasts (2.2.10, review finding R9CAL-REV-6): as long as the edit it is
 * about waits to go up, and no longer. Its marker (EventConflictGuard.isLocalWins) has the download leave the event alone; up
 * to then only an upload Proton took retired it, so one Proton rejected three times left it behind, and the event's next
 * collision, weeks later, was settled for the phone's version without a question. The rule first, then where the adapter
 * retires it, read from its source. Made-up ids only.
 */
class KeepMineAnswerTest {

    private val adapter by lazy { File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n") }

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines().filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String) = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    @Test
    fun `an answer whose event has no unsent edit any more is settled`() {
        val rowOf = mapOf("waiting" to 1L, "given up" to 2L, "deleted" to 3L)
        // Only row 1 is live and dirty. "wiped" has no mapping: a Remote to Local re-sync took its row.
        assertEquals(
            setOf("given up", "deleted", "wiped"),
            EventConflictGuard.settledLocalWins(setOf("waiting", "given up", "deleted", "wiped"), rowOf, unsent = setOf(1L, 9L))
        )
        assertEquals(emptySet<String>(), EventConflictGuard.settledLocalWins(setOf("waiting"), rowOf, setOf(1L)))
        assertEquals(emptySet<String>(), EventConflictGuard.settledLocalWins(emptySet(), rowOf, setOf(1L)))
    }

    @Test
    fun `every sync settles them first, before its download asks for an answer`() {
        val sweep = body("private suspend fun sweepSettledKeepMine(")
        assertTrue(sweep, sweep.contains("val marked = EventConflictGuard.localWinsIds(context, account.name) if (marked.isEmpty()) return"))
        // As they are, but in the first syncs after a start-over, whose events wait for their mappings (StartOverEventsTest).
        assertTrue(sweep, sweep.contains(
            "val settled = StartOverEvents.settled(context, account.name, " +
                "EventConflictGuard.settledLocalWins(marked, rowOf, unsentRows(provider, rowOf.values.toSet()) ?: return), rowOf.keys)"
        ))
        assertTrue(sweep, sweep.contains("EventConflictGuard.clearLocalWins(context, account.name, settled)"))
        assertTrue("mappings that cannot be read keep every answer", sweep.contains("} catch (e: Exception) { SyncLog.w("))
        val rows = body("private fun unsentRows(")
        assertTrue(rows, rows.contains("\"\${CalendarContract.Events.DIRTY} = 1 AND \${CalendarContract.Events.DELETED} = 0\""))
        assertTrue("rows that cannot be read keep every answer", rows.contains("?: return null"))
        // Before the held questions, whose sweep returns at once with none held; at the start of the run.
        val holds = body("private suspend fun sweepStaleConflictHolds(")
        assertTrue(holds, holds.indexOf("sweepSettledKeepMine(account, provider)") in 0 until holds.indexOf("if (held.isEmpty()) return"))
        val run = body("private suspend fun performCalendarSync(")
        assertTrue(run, run.indexOf("sweepStaleConflictHolds(") in 0 until run.indexOf("syncCalendarEvents("))
        assertFalse("the run's own function does not grow for it", run.contains("KeepMine"))
    }

    @Test
    fun `the guests hear of the version Keep mine puts over Proton's newer one, also when the phone changed only its guests`() {
        // Review finding R13-CAL-4: a meeting at 09:00 with Anna. In Proton web the organiser adds Ben and moves it to 14:00, and
        // web mails both; Ben is added on the phone too before the next sync, which asks (GuestBaseline). "Keep mine": the
        // update puts the phone's 09:00 over Proton's 14:00, its own change being the guest list alone (ownSharedChange: none).
        val anna = "anna@example.test"
        val ben = "ben@example.test"
        fun plan(sharedChanged: Boolean) = planInviteRecipients(
            previous = setOf(anna), current = setOf(anna, ben), own = emptySet(), prevSent = setOf(anna), prevFailed = emptySet(),
            sendInvites = true, sendUpdates = true, sendCancellations = true, sharedChanged = sharedChanged, onServer = setOf(anna, ben),
        )
        // Through that finding: nobody was mailed, and both kept 14:00 in their calendars while Proton said 09:00.
        assertTrue(plan(sharedChanged = false).isEmpty)
        val told = plan(sharedChanged = true)
        assertEquals(setOf(anna, ben), told.updatees)
        assertEquals(emptySet<String>(), told.invitees)
        // Against Proton's copy the time moved, so they are asked again (planGuestStatuses: reset with updatees).
        assertTrue(isBreakingChange(
            "DTSTART;TZID=Europe/Berlin:20261226T140000", "DTEND;TZID=Europe/Berlin:20261226T150000", null,
            "DTSTART;TZID=Europe/Berlin:20261226T090000", "DTEND;TZID=Europe/Berlin:20261226T100000", null
        ))
        // The update that carries out the answer counts as a change of the event's where it shows something else than Proton's
        // copy, whatever the row's own change was.
        val update = body("private fun planUpdateGuests(")
        assertTrue(update, update.contains(
            "sharedChanged = CancelledSingleEdits.exdatesTold( parts.newExdates, exdatesToldApart[androidEventId].orEmpty() + datesTold ) || " +
                "ownSharedChange(provider, androidEventId, row.asRead, baseline, datesTold) || " +
                "(EventConflictGuard.isLocalWins(context, account.name, protonEventId) && undoesProtonsChange( " +
                "serverDtStart, serverDtEnd, serverRrule, currentDtStart, currentDtEnd, currentRrule, " +
                "cleartextCards(existingEvent?.sharedEvents), parts.exdateStr )),"
        ))
    }

    @Test
    fun `a day deleted there or a longer series that Keep mine takes back is told too, and nothing where both say the same`() {
        // Daily at 09:00 in Berlin, as Proton's cleartext part has it and as the phone's update spells the same.
        val start = "DTSTART;TZID=Europe/Berlin:20261221T090000"
        val end = "DTEND;TZID=Europe/Berlin:20261221T100000"
        fun undoes(serverRule: String?, rule: String?, proton: String = "", exdates: String = "", serverStart: String = start, now: Pair<String, String> = start to end) =
            undoesProtonsChange(serverStart, end, serverRule, now.first, now.second, rule, listOf(null, "BEGIN:VEVENT\r\n$serverStart\r\n$proton\r\nEND:VEVENT"), exdates)
        val ten = "FREQ=DAILY;COUNT=10"
        // The review's stories: 24 December deleted in web, which mailed its cancellation; the series made longer there.
        assertTrue(undoes(ten, ten, proton = "EXDATE;TZID=Europe/Berlin:20261224T090000"))
        assertTrue(undoes("FREQ=DAILY;COUNT=20", ten))
        assertTrue(undoes(ten, "FREQ=DAILY;COUNT=20"))
        assertTrue("moved", undoes(null, null, serverStart = "DTSTART;TZID=Europe/Berlin:20261221T140000"))
        // One of two days, the other excluded on both sides, each spelled in its own way; a folded line.
        assertTrue(undoes(ten, ten, "EXDATE;TZID=Europe/Berlin:20261223T090000\r\nEXDATE;TZID=Europe/Berlin:20261224T090\r\n 000", "EXDATE:20261223T080000Z\r\n"))
        // The same on both sides, spelled in another way, or the phone excluding one more: nobody hears of it.
        assertFalse(undoes(ten, ten))
        assertFalse(undoes("FREQ=WEEKLY;UNTIL=20270131T080000Z;BYDAY=MO", "FREQ=WEEKLY;BYDAY=MO;UNTIL=20270131T080000Z"))
        assertFalse(undoes(ten, ten, now = "DTSTART:20261221T080000Z" to "DTEND:20261221T090000Z"))
        assertFalse(undoes(ten, ten, "EXDATE;TZID=Europe/Berlin:20261224T090000", "EXDATE:20261224T080000Z,20261225T080000Z\r\n"))
        assertFalse(undoes(ten, ten, proton = "", exdates = "EXDATE;TZID=Europe/Berlin:20261224T090000\r\n"))
        // An all-day series, by its dates.
        val day = "DTSTART;VALUE=DATE:20261221"
        fun allDay(proton: String, exdates: String) = undoesProtonsChange(day, null, ten, day, null, ten, listOf(proton), exdates)
        assertTrue(allDay("EXDATE;VALUE=DATE:20261224", ""))
        assertFalse(allDay("EXDATE;VALUE=DATE:20261224", "EXDATE;VALUE=DATE:20261224\r\n"))
        assertFalse("as the update writes an all-day exclusion", allDay("EXDATE;VALUE=DATE:20261224", "EXDATE:20261224\r\n"))
        assertFalse("Proton's copy without a readable part", undoesProtonsChange(start, end, ten, start, end, ten, emptyList(), ""))
    }

    @Test
    fun `nobody hears of a Keep mine that leaves the event where Proton has it`() {
        // The same guest added in Proton web, which invited him, and on the phone before the next sync: the prompt, and "Keep
        // mine" sends what Proton has already. Counted as a change, both guests got an update about nothing.
        val line = "DTSTART;TZID=Europe/Berlin:20261226T090000" to "DTEND;TZID=Europe/Berlin:20261226T100000"
        assertFalse(isBreakingChange(line.first, line.second, null, line.first, line.second, null))
        // As the phone's provider spells it back: the same moment.
        assertFalse(isBreakingChange(line.first, line.second, null, "DTSTART:20261226T080000Z", "DTEND:20261226T090000Z", null))
        val told = planInviteRecipients(
            previous = setOf("anna@example.test"), current = setOf("anna@example.test", "ben@example.test"), own = emptySet(),
            prevSent = setOf("anna@example.test"), prevFailed = emptySet(), sendInvites = true, sendUpdates = true, sendCancellations = true,
            sharedChanged = false, onServer = setOf("anna@example.test", "ben@example.test"),
        )
        assertTrue("$told", told.isEmpty)
    }

    @Test
    fun `an upload that ends without Proton taking the edit retires the answer with the edit's mark`() {
        val retire = body("private fun retireKeepMine(")
        assertTrue(retire, retire.contains("val marked = EventConflictGuard.localWinsIds(context, account.name) if (marked.isEmpty()) return"))
        assertTrue(retire, retire.contains("if (protonId in marked) EventConflictGuard.clearLocalWins(context, account.name, protonId)"))
        // Everywhere the app gives an edit up: the third rejection and the guest-list refusal, a calendar Proton lets this
        // account not write, a start out of Proton's range, and an invitation whose answer alone goes.
        for ((signature, times) in listOf(
            "private fun handleUploadOpRejection(" to 2, "private fun retireRefusedUpload(" to 1, "private fun giveUpForItsDate(" to 1,
        )) {
            val text = body(signature)
            val cleared = "clearSentEdit(provider, account, androidEventId, row.asRead)"
            assertEquals(signature, times, Regex(Regex.escape(cleared)).findAll(text).count())
            assertEquals(signature, times, Regex(Regex.escape("retireKeepMine(account, androidEventId)")).findAll(text).count())
            assertTrue(signature, text.indexOf("retireKeepMine(account, androidEventId)") > text.indexOf(cleared))
        }
        // (uploadAttendeeRsvp's own body is indented so that [body] would end inside it.)
        val answer = squash(code(adapter.substringAfter("private suspend fun uploadAttendeeRsvp(").substringBefore("private fun inviteePersonalPush(")))
        assertTrue(answer, answer.contains(
            "if (!rsvpRetryable) { clearSentEdit(provider, account, androidEventId, row.asRead, EventAsRead.Sends.ANSWER) retireKeepMine(account, androidEventId) } " +
                "return if (rsvpRetryable) UploadOutcome.RETRY else UploadOutcome.DONE"
        ))
        // One Proton took retires it as before, and one that waits for the next sync keeps it.
        assertTrue(body("private fun finishUpdateSuccess(").contains("EventConflictGuard.clearLocalWins(context, account.name, protonEventId)"))
        assertFalse(body("private fun reportUploadNotTaken(").contains("retireKeepMine"))
        assertFalse(body("private fun uploadHold(").contains("retireKeepMine"))
    }
}
