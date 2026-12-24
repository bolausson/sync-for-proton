package me.proton.sync.calendar

import me.proton.sync.calendar.EventAsRead.Guest
import me.proton.sync.calendar.EventAsRead.Part
import me.proton.sync.calendar.EventAsRead.Sends
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An event edited on the phone while its upload ran keeps that edit (EventAsRead, 2.2.10, round 11). Through round 10 what the
 * mapping recorded, and what the row was compared with before its DIRTY flag went, was read once Proton had answered: an
 * edit saved before that was in both, so its flag went, it never reached Proton, and Proton's next change of the event
 * replaced it. The tests replay an upload with an edit saved at each of its moments, and the next sync after it. Made-up
 * values and addresses only.
 */
class EventAsReadTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val ME = "me@example.com"
        const val ANNA = "anna@example.org"
        const val BEN = "ben@example.org"
        val OWN = setOf(ME)
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    /** A one-off event's shared columns, in EventConflictGuard.SHARED_COLUMNS' order. */
    private fun oneOff(title: String = "Made-up title", start: Long = 1_766_300_400_000, exdate: String? = null): List<String?> =
        listOf(title, null, "Made-up room", "$start", "${start + 3_600_000}", null, "0", null, null, exdate, "Europe/Berlin", "1", "0")

    /** A weekly series' shared columns. */
    private fun series(exdate: String? = null, dtEnd: String? = null): List<String?> =
        listOf("Made-up series", null, null, "1766300400000", dtEnd, "P3600S", "0", "FREQ=WEEKLY", null, exdate, "Europe/Berlin", "1", "0")

    private fun guest(email: String, status: Int = 3, name: String? = "Made-up name", type: Int = 1, relationship: Int = 1) =
        Guest(email, name, type, relationship, status)

    /** The phone's side of one event: its rows and its DIRTY flag, as the provider keeps them. */
    private class Phone(var shared: List<String?>, var guests: List<Guest>, var personal: PersonalBaseline.State) {
        var dirty = true
        fun read() = EventAsRead(shared, guests, personal)
        /** The user's own edit: any app's write marks the event. */
        fun edit(change: Phone.() -> Unit) { change(); dirty = true }
        fun settle(read: EventAsRead, sends: Sends = Sends.EVENT) =
            read.settle(sends, OWN, now = { read() }, clear = { dirty = false }, markDirty = { dirty = true })
    }

    private fun phone() = Phone(oneOff(), listOf(guest(ANNA), guest(BEN)), PersonalBaseline.State("1:15", null))

    // ---- An upload, with an edit saved at each of its moments --------------------------------------------------------------

    @Test
    fun `an edit saved at any moment of the upload stays pending, and the record is what went up`() {
        val edits = mapOf<Part, Phone.() -> Unit>(
            Part.DETAILS to { shared = oneOff(title = "Made-up title, edited") },
            Part.GUESTS to { guests = guests + guest("carla@example.org") },
            Part.PERSONAL to { personal = PersonalBaseline.State("1:60", null) }
        )
        // Before Proton's copy and the guests' keys were read, before the answer, while the emails went out: all of them are
        // after the one read of the event, and through round 10 the first two were taken for the version that went up.
        for ((part, change) in edits) for (moment in listOf("built", "answered", "mailed")) {
            val phone = phone()
            val sent = phone.read()
            if (moment == "built") phone.edit(change)
            // Sent, and answered: the mapping records what went up, whatever the phone holds by now.
            if (moment == "answered") phone.edit(change)
            val recorded = sent.fingerprint
            val recordedGuests = sent.guestFingerprint(OWN)
            if (moment == "mailed") phone.edit(change)
            assertEquals("$part $moment", setOf(part), phone.settle(sent))
            assertTrue("$part $moment", phone.dirty)
            assertEquals("$part $moment", EventConflictGuard.fingerprintOf(oneOff()), recorded)
            // The next sync finds the edit: the event is not the recorded one.
            val now = phone.read()
            when (part) {
                Part.DETAILS -> assertNotEquals(recorded, now.fingerprint)
                Part.GUESTS -> assertNotEquals(recordedGuests, now.guestFingerprint(OWN))
                else -> assertNotEquals(sent.personal, now.personal)
            }
        }
    }

    @Test
    fun `the next sync asks when Proton changed the event too, where it wrote Proton's version over the edit`() {
        val phone = phone()
        val sent = phone.read()
        phone.edit { shared = oneOff(title = "Made-up title, edited") }
        val mapping = sent.fingerprint
        phone.settle(sent)
        // Proton changes the event meanwhile: both sides differ from the record, so the user is asked.
        assertTrue(phone.dirty)
        assertEquals(EventConflictGuard.Resolution.CONFLICT, EventConflictGuard.classify(mapping, phone.read().fingerprint))
        // As round 10 recorded it, from the row once Proton had answered: an event with no change of its own, written over.
        val before = EventConflictGuard.fingerprintOf(phone.shared)
        assertEquals(EventConflictGuard.Resolution.PERSONAL_ONLY, EventConflictGuard.classify(before, phone.read().fingerprint))
    }

    @Test
    fun `an event left alone is settled, whatever the upload itself wrote into it`() {
        val phone = phone()
        val sent = phone.read()
        // The guests' answers as Proton has them (mirrorGuestStatusesLocally): no edit, in any order of the rows.
        phone.guests = listOf(guest(BEN, status = 2), guest(ANNA, status = 1))
        assertEquals(emptySet<Part>(), phone.settle(sent))
        assertFalse(phone.dirty)
        // Null and an empty string, and a trailing blank, are the same text to the guard.
        assertEquals(emptySet<Part>(), sent.changedSince(EventAsRead(oneOff(title = "Made-up title ").toMutableList().also { it[1] = "" }), Sends.EVENT, OWN))
    }

    @Test
    fun `a save between the look and the clearing gets its flag back`() {
        val phone = phone()
        val sent = phone.read()
        var looks = 0
        val changed = sent.settle(
            Sends.EVENT, OWN, now = { looks++; phone.read() },
            // The provider applies the user's save first, then this app's DIRTY = 0, which takes the save's flag.
            clear = { phone.edit { shared = oneOff(title = "Made-up title, edited") }; phone.dirty = false },
            markDirty = { phone.dirty = true }
        )
        assertEquals(setOf(Part.DETAILS), changed)
        assertTrue(phone.dirty)
        assertEquals(2, looks)
        // An edit found at the first look is never cleared at all.
        val seen = phone.read()
        phone.edit { personal = PersonalBaseline.State("", null) }
        assertEquals(setOf(Part.PERSONAL), seen.settle(Sends.EVENT, OWN, { phone.read() }, clear = { throw AssertionError("cleared") }, markDirty = {}))
    }

    @Test
    fun `an event that cannot be read is settled, and a part that cannot is not compared`() {
        val phone = phone()
        val sent = phone.read()
        // Left pending it would go up at every sync, its guests mailed each time.
        assertEquals(emptySet<Part>(), sent.settle(Sends.EVENT, OWN, now = { null }, clear = { phone.dirty = false }, markDirty = { phone.dirty = true }))
        assertFalse(phone.dirty)
        assertEquals(emptySet<Part>(), sent.changedSince(EventAsRead(oneOff()), Sends.EVENT, OWN))
        // A settle without an upload read the shared columns alone (a cancelled single edit).
        assertEquals(emptySet<Part>(), EventAsRead(oneOff()).changedSince(phone.read(), Sends.EVENT, OWN))
        assertNull(EventAsRead(oneOff()).guestFingerprint(OWN))
    }

    // ---- What counts as a change ------------------------------------------------------------------------------------------

    @Test
    fun `each guest's address, name, kind and role is the user's, their answer Proton's, the own answer the user's`() {
        val rows = listOf(guest(ME, status = 3, relationship = 2), guest(ANNA), guest(BEN))
        val sent = EventAsRead(oneOff(), rows)
        fun changed(now: List<Guest>, sends: Sends = Sends.EVENT) = sent.changedSince(EventAsRead(oneOff(), now), sends, OWN)
        assertEquals(emptySet<Part>(), changed(rows.reversed()))
        assertEquals(emptySet<Part>(), changed(listOf(rows[0], guest(" Anna@Example.org "), rows[2])))
        assertEquals(setOf(Part.GUESTS), changed(rows.drop(1)))
        assertEquals(setOf(Part.GUESTS), changed(rows + guest("carla@example.org")))
        assertEquals(setOf(Part.GUESTS), changed(listOf(rows[0], guest(ANNA, name = "Another made-up name"), rows[2])))
        assertEquals(setOf(Part.GUESTS), changed(listOf(rows[0], guest(ANNA, type = 2), rows[2])))
        assertEquals(setOf(Part.GUESTS), changed(listOf(guest(ME, status = 1, relationship = 2), rows[1], rows[2])))
    }

    @Test
    fun `an invitation's answer is compared alone, with this member's own part`() {
        val rows = listOf(guest(ME, status = 1), guest(ANNA, relationship = 2))
        val sent = EventAsRead(oneOff(), rows, PersonalBaseline.State("1:15", "#5252CC"))
        fun changed(now: EventAsRead) = sent.changedSince(now, Sends.ANSWER, OWN)
        // Declined while "accepted" went up: that answer goes with the next sync.
        assertEquals(setOf(Part.ANSWER), changed(EventAsRead(oneOff(), listOf(guest(ME, status = 2), rows[1]), sent.personal)))
        assertEquals(setOf(Part.PERSONAL), changed(EventAsRead(oneOff(), rows, PersonalBaseline.State("1:30", "#5252CC"))))
        // Nothing else of an invitation ever goes up, so nothing else keeps it pending for ever.
        assertEquals(emptySet<Part>(), changed(EventAsRead(oneOff(title = "Edited"), rows + guest(BEN), sent.personal)))
        // The provider's own second row for this account's address, with the same answer (CalendarProvider2).
        assertEquals(emptySet<Part>(), changed(EventAsRead(oneOff(), rows + guest(ME, status = 1), sent.personal)))
    }

    @Test
    fun `the column a sync adapter's write empties is no change, any other time is`() {
        // The provider's clean-up drops DTEND of a series and DURATION of any other row (scrubEventData).
        val saved = EventAsRead(series(dtEnd = "1766304000000"))
        assertEquals(emptySet<Part>(), saved.changedSince(EventAsRead(series(dtEnd = null)), Sends.EVENT, OWN))
        assertEquals(setOf(Part.DETAILS), saved.changedSince(EventAsRead(series(dtEnd = "1766307600000")), Sends.EVENT, OWN))
        val single = oneOff().toMutableList().also { it[EventConflictGuard.COLUMN_DURATION] = "P3600S" }
        assertEquals(emptySet<Part>(), EventAsRead(single).changedSince(EventAsRead(oneOff()), Sends.EVENT, OWN))
        // The other way round it is one: a series' length gone, a one-off event's end gone.
        val noLength = series().toMutableList().also { it[EventConflictGuard.COLUMN_DURATION] = null }
        assertEquals(setOf(Part.DETAILS), EventAsRead(series()).changedSince(EventAsRead(noLength), Sends.EVENT, OWN))
        val noEnd = oneOff().toMutableList().also { it[EventConflictGuard.COLUMN_DTEND] = null }
        assertEquals(setOf(Part.DETAILS), EventAsRead(oneOff()).changedSince(EventAsRead(noEnd), Sends.EVENT, OWN))
    }

    @Test
    fun `a series' cancelled dates are recorded as they went up, never the edit saved meanwhile`() {
        val phone = Phone(series(exdate = "20261222T100000"), emptyList(), PersonalBaseline.State("", null))
        val sent = phone.read()
        phone.edit { shared = series(exdate = "20261222T100000").toMutableList().also { it[0] = "Made-up series, edited" } }
        // The upload writes the dates into the row once Proton took them (writeParentExdates), beside the edit.
        val written = CancelledExdates.merged(phone.shared[EventConflictGuard.COLUMN_EXDATE], listOf("20261229T100000", "20261222T100000"))
        assertEquals(linkedSetOf("20261222T100000", "20261229T100000"), written)
        phone.shared = phone.shared.toMutableList().also { it[EventConflictGuard.COLUMN_EXDATE] = written.joinToString(",") }
        val recorded = sent.withExdates(listOf("20261229T100000", "20261222T100000"))
        assertEquals("20261222T100000,20261229T100000", recorded.shared[EventConflictGuard.COLUMN_EXDATE])
        assertEquals(
            EventConflictGuard.fingerprintOf(series(exdate = "20261222T100000,20261229T100000")), recorded.fingerprint
        )
        assertNotEquals(recorded.fingerprint, phone.read().fingerprint)
        // Without an edit the row is the record, so the next change of a reminder alone mails nobody.
        assertEquals(
            recorded.fingerprint,
            EventAsRead(series(exdate = CancelledExdates.merged("20261222T100000", listOf("20261229T100000")).joinToString(","))).fingerprint
        )
        assertEquals(linkedSetOf("20261229T100000"), CancelledExdates.merged(null, listOf("20261229T100000")))
        assertEquals(emptySet<String>(), CancelledExdates.merged("", emptyList()))
    }

    /**
     * A new series made on the phone with one occurrence deleted before its first upload (review finding R13-CAL-2): the
     * create sends it with that date (CalendarSyncAdapter.uploadCancelledOccurrenceParent), its mapping records the row as
     * read (buildCreatedMapping), and the date is written into the row once Proton took it (writeParentExdates). [noted]:
     * the create notes what it sent, as an update does (CalendarRunNotes.sent), so the write-back records that with the date
     * (withExdates). The phone's event and what its mapping records, after that run.
     */
    private fun newSeriesSent(noted: Boolean, dates: List<String>): Pair<Phone, String> {
        val phone = Phone(series(), listOf(guest(BEN)), PersonalBaseline.State("1:15", null))
        val notes = CalendarRunNotes()
        val sent = phone.read()
        var recorded = sent.fingerprint
        if (noted) notes.sent(7L, sent)
        assertEquals(emptySet<Part>(), phone.settle(sent))
        phone.shared = phone.shared.toMutableList().also {
            it[EventConflictGuard.COLUMN_EXDATE] = CancelledExdates.merged(it[EventConflictGuard.COLUMN_EXDATE], dates).joinToString(",")
        }
        notes.takeSent(7L)?.withExdates(dates)?.let { recorded = it.fingerprint }
        return phone to recorded
    }

    @Test
    fun `a new series created with a deleted occurrence is recorded with that date, so a reminder edit later is no change`() {
        val dates = listOf("20261229T100000")
        val (phone, recorded) = newSeriesSent(noted = true, dates)
        assertFalse(phone.dirty)
        // The row as Proton has it is the record: nothing of it waits, nothing is mailed (planUpdateGuests: ownSharedChange).
        assertEquals(recorded, phone.read().fingerprint)
        phone.edit { personal = PersonalBaseline.State("1:25", null) }
        assertEquals(EventConflictGuard.Resolution.PERSONAL_ONLY, EventConflictGuard.classify(recorded, phone.read().fingerprint))
        // Through round 12 the create noted nothing: the record lacked the date until the series went up or came down again,
        // so the reminder mailed the guests an update about nothing, and a change in Proton web meanwhile raised a question
        // about a change the user never made (and the re-time pass and "Remove older events" took the series for one changed).
        val (before, stale) = newSeriesSent(noted = false, dates)
        assertNotEquals(stale, before.read().fingerprint)
        before.edit { personal = PersonalBaseline.State("1:25", null) }
        assertEquals(EventConflictGuard.Resolution.CONFLICT, EventConflictGuard.classify(stale, before.read().fingerprint))
    }

    @Test
    fun `the create notes what it sent with its deleted dates, as the update does`() {
        val create = body("private suspend fun uploadCreateEvent(")
        val mapped = create.indexOf("calendarEventSyncDao.upsert( buildCreatedMapping(")
        val idBack = create.indexOf(
            "writeSyncIdBack( provider = provider, account = account, androidEventId = androidEventId, newEventId = createdProtonEventId )"
        )
        val noted = create.indexOf("noteCreatedSeries(androidEventId, row, parts)")
        assertTrue(create, mapped >= 0 && idBack > mapped && noted > idBack)
        assertTrue(create, noted < create.indexOf("clearSentEdit(provider, account, androidEventId, row.asRead)"))
        assertTrue(body("private fun noteCreatedSeries(").contains("if (parts.hasExtraExdates) runNotes?.sent(androidEventId, row.asRead)"))
        assertFalse("off the create's suspend function", adapter.contains("suspend fun noteCreatedSeries("))
        assertTrue(body("private fun finishUpdateSuccess(").contains("if (parts.hasExtraExdates) runNotes?.sent(androidEventId, row.asRead)"))
    }

    @Test
    fun `a guest's row never shows its address or name in a log line`() {
        val text = guest(ANNA).toString()
        assertFalse(text, text.contains("anna") || text.contains("Made-up"))
        assertTrue(text, text.contains("status=3"))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the upload takes everything it sends from one read of the event`() {
        val read = body("private fun readEventRow(")
        assertTrue(read, read.contains("var shared = EventConflictGuard.SHARED_COLUMNS.map { cursor.getString(cursor.getColumnIndexOrThrow(it)) }"))
        assertTrue(read, read.contains("asRead = EventAsRead(shared)"))
        val upload = body("private suspend fun uploadModifiedEvent(")
        val row = upload.indexOf("val row = readEventRow(provider, androidEventId) ?: return UploadOutcome.DONE")
        val reminders = upload.indexOf("val reminders = readReminders(provider, androidEventId) ?: return UploadOutcome.RETRY")
        val guests = upload.indexOf(
            "val attendees = readAttendeesToSend(provider, androidEventId, row, reminders) ?: return UploadOutcome.RETRY"
        )
        assertTrue(upload, row >= 0 && reminders > row && guests > reminders)
        val whole = body("private fun readAttendeesToSend(")
        assertTrue(whole, whole.contains(
            "row.asRead = EventAsRead(row.asRead.shared, rows, PersonalBaseline.state(reminders, row.eventColor)) " +
                "runNotes?.sending(androidEventId, row.asRead) return attendeesOf(androidEventId, rows)"
        ))
        // What the guests are mailed about: the row that went up, its guests and its parts, and whether that row changed.
        assertTrue(body("private fun finishUpdateSuccess(").contains(
            "sendUpdateInviteEmails( account, androidEventId, protonEventId, row, parts, organizerInfo, attendees, "
        ))
        assertTrue(body("private fun planUpdateGuests(").contains("ownSharedChange(provider, androidEventId, row.asRead, baseline, datesTold)"))
        assertTrue(body("private fun timeEditsOf(").contains("SyncedTimes.edits(row.asRead.shared, mapping.sharedFingerprint, mapping.cachedTimes)"))
    }

    @Test
    fun `the mapping records what went up, never the row as it is by then`() {
        for (signature in listOf("private fun buildUpdatedMapping(", "private fun buildCreatedMapping(")) {
            val text = body(signature)
            assertTrue(text, text.contains("sharedFingerprint = read.fingerprint, cachedTimes = read.times,"))
            assertFalse("$signature reads the phone again", text.contains("provider"))
        }
        assertTrue(body("private suspend fun uploadUpdateEvent(").contains("read = row.asRead,"))
        assertTrue(body("private suspend fun uploadCreateEvent(").contains("read = row.asRead,"))
        val parent = body("private suspend fun uploadCancelledOccurrenceParent(")
        assertTrue(parent, parent.contains("val sent = runNotes?.takeSent(parentId)?.withExdates(exdates)"))
        assertTrue(parent, parent.contains("parentMapping.copy(sharedFingerprint = sent.fingerprint, cachedTimes = sent.times)"))
        assertFalse(parent, parent.contains("rowBaseline("))
    }

    @Test
    fun `the flag goes through the comparison alone, once everything of the upload is done`() {
        // One clearing of a live row's flag in the adapter, in clearSentEdit; the other is the cancelled row's own.
        assertEquals(1, Regex(Regex.escape("SyncUtils.clearCalendarEventDirtyFlag(")).findAll(code(adapter)).count())
        val clear = body("private fun clearSentEdit(")
        assertTrue(clear, clear.contains(
            "val changed = read.settle( sends, guestOwnAddresses(account.name), now = { eventNow(provider, rowId, read) }, " +
                "clear = { SyncUtils.clearCalendarEventDirtyFlag(provider, account, rowId, TAG) }, " +
                "markDirty = { SyncUtils.markCalendarEventDirty(provider, account, rowId, TAG) } )"
        ))
        assertTrue(clear, clear.contains("if (changed.isEmpty()) { runNotes?.settled(rowId) return true } runNotes?.edited(rowId) SyncLog.i("))
        assertTrue(clear, clear.trimEnd().endsWith("return false"))
        assertFalse("suspend, so the upload's functions would grow", adapter.contains("suspend fun clearSentEdit("))
        val update = body("private fun finishUpdateSuccess(")
        assertTrue(update, update.indexOf("sendUpdateInviteEmails(") in
            0 until update.indexOf("clearSentEdit(provider, account, androidEventId, row.asRead)"))
        val create = body("private suspend fun uploadCreateEvent(")
        assertTrue(create, create.indexOf("sendCreateInvites(") in
            0 until create.indexOf("clearSentEdit(provider, account, androidEventId, row.asRead)"))
        // The answer: read with the event, and the only thing of the event compared.
        val answer = squash(code(adapter.substringAfter("private suspend fun uploadAttendeeRsvp(").substringBefore("private fun inviteePersonalPush(")))
        assertTrue(answer, answer.contains("resolveOwnRsvp( rows = row.asRead.guests.orEmpty(), allMyEmails = allMyEmails, calMemberEmail = calMemberEmail, recorded = PersonalBaseline.recordedAnswer(known.personalBaseline) )"))
        assertTrue(answer, answer.contains("clearSentEdit(provider, account, androidEventId, row.asRead, EventAsRead.Sends.ANSWER)"))
        // Given up at the third refusal, an event the user changed meanwhile is not: no notice, its attempts anew.
        assertTrue(body("private fun handleUploadOpRejection(").contains(
            "if (settled) RejectedEventNotices.addUpload(account.name, rejectedEventTitle(row.title) to reason)"
        ))
        // The paths that settle an event without an upload.
        assertTrue(body("private fun planCancelledEdit(").contains("clearSentEdit(provider, account, row.androidEventId, EventAsRead(shared))"))
        assertTrue(body("private fun giveUpForItsDate(").contains("clearSentEdit(provider, account, androidEventId, row.asRead)"))
    }

    @Test
    fun `a cancelled row's flag goes only while it is still cancelled`() {
        val clear = body("private fun clearCancelledRow(")
        assertTrue(clear, clear.contains(
            "\"\${CalendarContract.Events._ID} = ? AND \${CalendarContract.Events.STATUS} = ?\", " +
                "arrayOf(rowId.toString(), CalendarContract.Events.STATUS_CANCELED.toString())"
        ))
        val settle = body("private fun settleCancelledOccurrence(")
        assertTrue(settle, settle.contains("CancelledRowAction.CLEAR_DIRTY -> clearCancelledRow(provider, account, rowId)"))
    }

    /** A guest deletes one date of a meeting while their answer to it goes up: the phone hid it, their Proton calendar kept it (B-126, 2.2.14). */
    @Test
    fun `a date deleted while its answer goes up is a change made since`() {
        val at = EventConflictGuard.SHARED_COLUMNS.indexOf(android.provider.CalendarContract.Events.STATUS)
        fun read(status: Int?) = EventAsRead(EventConflictGuard.SHARED_COLUMNS.indices.map { if (it == at) status?.toString() else null })
        val cancelled = android.provider.CalendarContract.Events.STATUS_CANCELED
        assertFalse(read(1).changedSince(read(cancelled), Sends.ANSWER, OWN).isEmpty())
        assertTrue("cancelled before that too", read(cancelled).changedSince(read(cancelled), Sends.ANSWER, OWN).isEmpty())
        assertTrue("any other status is no matter of the answer's", read(0).changedSince(read(1), Sends.ANSWER, OWN).isEmpty())
    }
}
