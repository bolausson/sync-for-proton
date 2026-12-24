package me.proton.sync.calendar

import android.provider.CalendarContract
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A download over a row with an unsent personal edit (EventConflictGuard PERSONAL_ONLY) keeps the edit itself, not only
 * the dirty flag (PendingPersonalPart, B-113, 2.2.10). Before, the mapper replaced the reminder rows, wrote Proton's colour
 * and rewrote the user's own answer, so the upload sent Proton's values back and the edit was lost on both sides. Made-up
 * addresses at example.test only.
 */
class PendingPersonalPartTest {

    /** The answer both sides last had tells which of the two is the newer one (2.2.13, B-126). */
    @Test
    fun `an answer goes up only where it was given on the phone, and for the times the event has now`() {
        val yes = CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED
        val no = CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED
        val open = CalendarContract.Attendees.ATTENDEE_STATUS_INVITED
        val moved = PendingPersonalPart.Change.TIMES
        fun keeps(recorded: Int, phone: Int, proton: Int, change: PendingPersonalPart.Change, alone: Boolean) = PersonalBaseline.withAnswer(
            PersonalBaseline.encode(PersonalBaseline.State("1:15", null), inherits = false), PersonalBaseline.answerText(listOf(recorded))
        ).let { PendingPersonalPart.keepsAnswer(proton, change, alone, PersonalBaseline.answerGiven(it, PersonalBaseline.answerText(listOf(phone))), PersonalBaseline.recordedAnswer(it)) }
        // "No" long since on both sides, "Yes" to the new time in Proton Mail; on the phone only a colour was taken off, which looks like an answer alone.
        assertFalse(keeps(recorded = no, phone = no, proton = yes, change = moved, alone = true))
        // "No" to the old time given offline, "Yes" to the new one in Proton Mail.
        assertFalse(keeps(recorded = open, phone = no, proton = yes, change = moved, alone = true))
        // Changed on the phone, Proton still has the answer of then: the organiser's app did not ask again.
        assertTrue(keeps(recorded = yes, phone = no, proton = yes, change = moved, alone = false))
        // Asked again: never an answer to the old time.
        assertFalse(keeps(recorded = open, phone = yes, proton = open, change = moved, alone = true))
        // A first "Yes" while the organiser took a day off the series or let it go on longer, a reminder changed in the same go.
        for (change in listOf(PendingPersonalPart.Change.FEWER, PendingPersonalPart.Change.LONGER)) {
            assertTrue(keeps(recorded = open, phone = yes, proton = open, change = change, alone = false))
            assertFalse(keeps(recorded = no, phone = no, proton = yes, change = change, alone = true))
        }
    }

    @Test
    fun `a series with one meeting left that goes on longer has other times, one that loses a weekday has fewer`() {
        val start = "DTSTART;TZID=Europe/Berlin:20270104T090000"
        val end = "DTEND;TZID=Europe/Berlin:20270104T100000"
        fun change(then: String?, now: String?) = PendingPersonalPart.changeOf(start, end, then, start, end, now)
        assertEquals(PendingPersonalPart.Change.TIMES, change("RRULE:FREQ=WEEKLY;COUNT=1", "RRULE:FREQ=WEEKLY;COUNT=5"))
        assertEquals(PendingPersonalPart.Change.TIMES, change("RRULE:FREQ=WEEKLY;UNTIL=20270108T080000Z", "RRULE:FREQ=WEEKLY"))
        assertEquals(PendingPersonalPart.Change.LONGER, change("RRULE:FREQ=WEEKLY;COUNT=2", "RRULE:FREQ=WEEKLY;COUNT=5"))
        assertEquals(PendingPersonalPart.Change.FEWER, change("RRULE:FREQ=WEEKLY;BYDAY=MO,WE", "RRULE:FREQ=WEEKLY;BYDAY=MO"))
        assertEquals(PendingPersonalPart.Change.FEWER, change("RRULE:FREQ=WEEKLY", "RRULE:FREQ=WEEKLY;INTERVAL=2"))
        assertEquals(PendingPersonalPart.Change.TIMES, change("RRULE:FREQ=WEEKLY;BYDAY=MO,WE", "RRULE:FREQ=WEEKLY;BYDAY=MO,TH"))
        assertEquals(PendingPersonalPart.Change.TIMES, change("RRULE:FREQ=WEEKLY", null))
        assertEquals(PendingPersonalPart.Change.NONE, change("RRULE:FREQ=WEEKLY", "RRULE:FREQ=WEEKLY;COUNT=5"))
    }

    @Test
    fun `an invitation to another spelling of the own address is the user's own`() {
        val own = setOf("abcd@proton.me", "carol@proton.me", "me@example.test")
        for (written in listOf("a.b_c-d+x@proton.me", "ABCD@proton.me", "ME@example.test ")) assertTrue(written, PendingPersonalPart.isOwn(written, own))
        for (other in listOf("carol@pm.me", "m.e@example.test", "alice@proton.me", "", null)) assertFalse("$other", PendingPersonalPart.isOwn(other, own))
    }

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val MAPPER = "src/main/java/me/proton/sync/calendar/CalendarMapper.kt"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }
    private val mapper: String by lazy { File(MAPPER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(source: String, signature: String): String {
        assertTrue("$signature not found", source.contains(signature))
        return source.substringAfter(signature).substringBefore("\n    }\n")
    }

    @Test
    fun `a pending personal edit keeps the reminder rows and the colour, an ordinary download writes Proton's`() {
        assertTrue(PendingPersonalPart.keepsReminderRows(preserveDirty = true))
        assertFalse(PendingPersonalPart.keepsReminderRows(preserveDirty = false))
        assertFalse(PendingPersonalPart.writesColor(preserveDirty = true))
        assertTrue(PendingPersonalPart.writesColor(preserveDirty = false))
    }

    @Test
    fun `this account's own rows are its addresses, its member's address and the account's name, as the upload reads them`() {
        val own = PendingPersonalPart.ownEmails(
            setOf("me@example.test", "Alias@Example.test "), "Member@example.test", "Me@Example.test"
        )
        assertEquals(setOf("me@example.test", "alias@example.test", "member@example.test"), own)
        assertTrue(PendingPersonalPart.isOwn(" ALIAS@example.test", own))
        assertFalse(PendingPersonalPart.isOwn("guest@example.test", own))
        assertFalse(PendingPersonalPart.isOwn(null, own))
        // The same set the upload reads this account's answer from (ownAddresses: the addresses and the account's name).
        assertTrue(ownAddresses(setOf("me@example.test"), "Me@Example.test").all { it in own })
    }

    @Test
    fun `an answer to the old time is not kept for the new one (review findings K3-1 and CAL-C-1)`() {
        val open = CalendarContract.Attendees.ATTENDEE_STATUS_INVITED
        val yes = CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED
        val times = PendingPersonalPart.Change.TIMES
        val longer = PendingPersonalPart.Change.LONGER
        // The guest had accepted; the organiser moved the meeting, and Proton took the answer back. Before the next sync the guest
        // changed only a reminder on the phone: the row's old "Yes" was kept, and went to the organiser for the new time.
        assertFalse(PendingPersonalPart.keepsAnswer(open, times, answerAlone = false))
        // The same, but the guest has answered the new time in Proton Mail by then: the phone's old "No" went over that "Yes".
        assertFalse(PendingPersonalPart.keepsAnswer(yes, times, answerAlone = false))
        assertFalse(PendingPersonalPart.keepsAnswer(yes, longer, answerAlone = false))
        assertFalse(PendingPersonalPart.keepsAnswer(null, times, answerAlone = false))
        // Only the answer was given on the phone, for the old time, and Proton has none: the guest is asked again.
        assertFalse(PendingPersonalPart.keepsAnswer(open, times, answerAlone = true))
        // Or the organiser's client did not ask again: the phone's is this guest's latest word, and goes up.
        assertTrue(PendingPersonalPart.keepsAnswer(yes, times, answerAlone = true))
        // The series only goes on longer: the first answer, given on the phone, is for the times the guest saw.
        assertTrue(PendingPersonalPart.keepsAnswer(open, longer, answerAlone = true))
        // Neither times nor rule changed: the phone's goes up as given, whatever else is pending.
        for (answer in listOf(open, yes, null)) for (alone in listOf(true, false)) {
            assertTrue(PendingPersonalPart.keepsAnswer(answer, PendingPersonalPart.Change.NONE, alone))
        }
    }

    @Test
    fun `an answer to a single meeting is no answer to the series the organiser made of it (second check, CAL-D-1)`() {
        val open = CalendarContract.Attendees.ATTENDEE_STATUS_INVITED
        val start = "DTSTART;TZID=Europe/Berlin:20270301T100000"
        val end = "DTEND;TZID=Europe/Berlin:20270301T110000"
        fun change(then: String?, now: String?) = PendingPersonalPart.changeOf(start, end, then, start, end, now)
        /** The guest's first "Yes", given on the phone before it synced the change; Proton asks everybody again. */
        fun goesUp(then: String?, now: String?) = PendingPersonalPart.keepsAnswer(open, change(then, now), answerAlone = true)
        // The organiser forgot to set it to repeat, or made a weekly meeting a daily one, or added a day: "Yes" went out for all of it.
        assertFalse(goesUp(null, "RRULE:FREQ=WEEKLY"))
        assertFalse(goesUp("RRULE:FREQ=WEEKLY", "RRULE:FREQ=DAILY"))
        assertFalse(goesUp("RRULE:FREQ=WEEKLY;BYDAY=MO", "RRULE:FREQ=WEEKLY;BYDAY=MO,WE"))
        assertFalse(goesUp("RRULE:FREQ=WEEKLY", null))
        // The series only goes on longer: the answer is for the times the guest saw, and goes up.
        assertTrue(goesUp("RRULE:FREQ=WEEKLY;COUNT=5", "RRULE:FREQ=WEEKLY;COUNT=10"))
        assertTrue(goesUp("RRULE:FREQ=WEEKLY;UNTIL=20270330T080000Z", "RRULE:FREQ=WEEKLY;UNTIL=20270629T080000Z"))
        assertTrue(goesUp("RRULE:FREQ=WEEKLY;COUNT=5", "RRULE:FREQ=WEEKLY"))
        // Nothing its guests answer for: the same rule spelled in another order, an earlier end.
        assertEquals(PendingPersonalPart.Change.NONE, change("RRULE:FREQ=WEEKLY;UNTIL=20270330T080000Z;BYDAY=MO", "RRULE:FREQ=WEEKLY;BYDAY=MO;UNTIL=20270330T080000Z"))
        assertEquals(PendingPersonalPart.Change.NONE, change("RRULE:FREQ=WEEKLY;COUNT=10", "RRULE:FREQ=WEEKLY;COUNT=5"))
        assertEquals(PendingPersonalPart.Change.NONE, change(null, null))
        // Moved, whatever the rule; times not known are not moved.
        val later = "DTSTART;TZID=Europe/Berlin:20270302T100000"
        val laterEnd = "DTEND;TZID=Europe/Berlin:20270302T110000"
        assertEquals(PendingPersonalPart.Change.TIMES, PendingPersonalPart.changeOf(start, end, null, later, laterEnd, null))
        assertEquals(PendingPersonalPart.Change.NONE, PendingPersonalPart.changeOf(null, null, null, later, laterEnd, "RRULE:FREQ=DAILY"))
    }

    @Test
    fun `the delete keeps this account's own rows and takes everyone else's, a row without an address included`() {
        val (selection, args) = PendingPersonalPart.othersSelection(
            "event_id", "attendeeEmail", 42L, setOf("me@example.test"), setOf("Me@Example.test")
        )
        assertEquals(
            "event_id = ? AND (attendeeEmail IS NULL OR (LOWER(attendeeEmail) NOT IN (?) AND attendeeEmail NOT IN (?,?)))",
            selection
        )
        assertArrayEquals(arrayOf("42", "me@example.test", "me@example.test", "Me@Example.test"), args)
        // Without a pending edit nothing is own: every row goes, as a download always did.
        val (all, allArgs) = PendingPersonalPart.othersSelection("event_id", "attendeeEmail", 42L, emptySet())
        assertEquals("event_id = ?", all)
        assertArrayEquals(arrayOf("42"), allArgs)
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the mapper leaves the reminder rows of an update alone over a pending edit, both the delete and the insert`() {
        val ops = squash(code(body(mapper, "internal fun mapToAndroidOps(")))
        val update = ops.substringAfter("if (existingEventId != null) {").substringBefore("} else { // Insert new event")
            .substringBefore("} else { val values = buildEventValues(")
        assertTrue(update, update.contains("val keepReminders = PendingPersonalPart.keepsReminderRows(preserveDirty)"))
        assertTrue(update, update.contains(
            // Nor into a row deleted on this phone, whose reminders went with the deletion (round 9).
            "val reminderDataTrustworthy = !rowDeleted && !keepReminders && (protonNotifications.isNullOrEmpty() || reminderOps.isNotEmpty())"
        ))
        // The delete and the insert of the reminder rows both sit behind it.
        assertEquals(update, 2, Regex(Regex.escape("if (reminderDataTrustworthy) {")).findAll(update).count())
        // A new event is written with Proton's reminders, as always: it has no pending edit.
        assertTrue(ops, ops.contains(
            "ops.add( ContentProviderOperation.newInsert(eventsUri) .withValues(values) .build() ) " +
                "addReminderOps(ops, vEvent, account, backReference = 0, protonNotifications = protonNotifications)"
        ))
        assertFalse(mapper.contains("keepReminderRows"))
    }

    @Test
    fun `the mapper replaces everyone's attendee rows but this account's own over a pending edit`() {
        val ops = squash(code(body(mapper, "internal fun mapToAndroidOps(")))
        assertTrue(ops, ops.contains(
            "val keptOwn = if (keepAnswer) { PendingPersonalPart.ownEmails(userAddressEmails, calendarMemberEmail, account.name) } else emptySet()"
        ))
        assertTrue(ops, ops.contains("val keepAnswer = (preserveDirty || rowDeleted) && keepsAnswer(selfStatus)"
        ))
        assertTrue(ops, ops.contains(
            "val (selection, selectionArgs) = PendingPersonalPart.othersSelection( CalendarContract.Attendees.EVENT_ID, " +
                "CalendarContract.Attendees.ATTENDEE_EMAIL, existingEventId, keptOwn,"
        ))
        assertTrue(ops, ops.contains("ContentProviderOperation.newDelete(attendeesUri) .withSelection(selection, selectionArgs)"))
        assertTrue(ops, ops.contains(
            "addAttendeeOps(ops, mappedAttendees.filterNot { PendingPersonalPart.isOwn(it.email, keptOwn) }, account, eventId = existingEventId)"
        ))
        // A guest list that did not decrypt is still left as it is, whole.
        assertEquals(ops, 2, Regex(Regex.escape("if (attendeeDataTrustworthy) {")).findAll(ops).count())
    }

    @Test
    fun `the mapper writes no colour over a pending edit, and the download hands it the pending edit`() {
        val values = squash(code(body(mapper, "private fun buildEventValues(")))
        assertTrue(values, values.contains(
            "if (!colorSource.isNullOrBlank() && PendingPersonalPart.writesColor(preserveDirty)) {"
        ))
        val ops = squash(code(body(mapper, "internal fun mapToAndroidOps(")))
        assertTrue(ops, ops.contains("hasAttendees, selfStatus, protonEventColor, attendeeDataTrustworthy, preserveDirty, times)"))
        val write = squash(code(body(adapter, "private fun writeFetchedEventRows(")))
        assertTrue(write, write.contains("preserveDirty = preserveLocalDirty,"))
        // With what became of the row's answer: what the event changed since the last sync, by the lines its mapping keeps (not
        // known is not moved), and whether the pending edit is that answer alone, by the record of reminders and colour.
        assertTrue(write, write.contains(
            "keepsAnswer = if ((preserveLocalDirty || deletedRow) && existing != null && effectiveExistingId != null) { " +
                "val kept = answerKept(provider, account, effectiveExistingId, existing, event); { protonsAnswer -> kept(protonsAnswer).also { answerReplaced = !it } } } else { _ -> true },"
        ))
        val since = squash(code(body(adapter, "private fun changeSince(")))
        assertTrue(since, since.contains(
            "return PendingPersonalPart.changeOf( existing.cachedDtStartLine, existing.cachedDtEndLine, existing.cachedRrule, " +
                "now.dtStartLine, now.dtEndLine, now.rrule )"
        ))
        // Two of the name since 2.2.13: the one that reads the row, and the one it and the upload decide with.
        val kept = squash(code(adapter.substringAfter("private fun answerKept(").substringBefore("private fun ownAnswerRows(")))
        assertTrue(kept, kept.contains(
            "val alone = state != null && record != null && " +
                "!PersonalBaseline.remindersEdited(record, state) && !PersonalBaseline.colorEdited(record, state)"
        ))
        // Set where the collision guard finds a personal-only edit, the only way preserveDirty is ever true.
        val apply = squash(code(body(adapter, "private suspend fun applyFetchedEvents(")))
        assertTrue(apply, apply.contains("if (collision == LocalCollision.PRESERVE_LOCAL_DIRTY) preserveLocalDirty = true"))
        val collision = squash(code(body(adapter, "private fun classifyLocalCollision(")))
        assertTrue(collision, collision.contains(
            "EventConflictGuard.Resolution.PERSONAL_ONLY -> { return LocalCollision.PRESERVE_LOCAL_DIRTY }"
        ))
    }
}
