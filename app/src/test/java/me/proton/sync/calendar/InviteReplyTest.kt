package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The answer to an invitation, mailed to an organiser outside Proton (2.2.13, B-137): Google Calendar never heard of a "Yes" given on the phone. */
class InviteReplyTest {

    private val crlf = "\r\n"

    /** The parts Proton stores in clear of an invitation Google Calendar sent, as Proton Mail put it into the calendar. */
    private fun cards(vararg more: String) = listOf(
        (listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Google Inc//Google Calendar 70.9054//EN", "BEGIN:VEVENT", "UID:abc123@example.test", "DTSTAMP:20261223T224308Z",
            "DTSTART;TZID=Europe/Berlin:20270112T100000", "DTEND;TZID=Europe/Berlin:20270112T103000", "SEQUENCE:3", "ORGANIZER;CN=Anna Sample:mailto:anna@example.test"
        ) + more + listOf("END:VEVENT", "END:VCALENDAR")).joinToString(crlf), null
    )

    private fun lines(ics: String) = ics.replace("$crlf ", "").split(crlf)

    @Test
    fun `the calendar file says what Proton web's says`() {
        val ics = InviteReply.buildIcs(cards(), "Planning; part 1", "Room 2, floor 3", "bo@example.test", PROTON_STATUS_TENTATIVE, 1_798_067_696)!!
        val all = lines(ics)
        assertTrue(all.containsAll(listOf(
            "METHOD:REPLY", "UID:abc123@example.test", "DTSTART;TZID=Europe/Berlin:20270112T100000", "DTEND;TZID=Europe/Berlin:20270112T103000", "SEQUENCE:3",
            "ORGANIZER;CN=Anna Sample:mailto:anna@example.test", "DTSTAMP:20261223T231456Z", "ATTENDEE;PARTSTAT=TENTATIVE:mailto:bo@example.test",
            "SUMMARY:Planning\\; part 1", "LOCATION:Room 2\\, floor 3"
        )))
        // Each of them once, the zone defined before the event, and nothing of the user's own.
        for (once in listOf("UID:", "DTSTART;TZID", "SEQUENCE:", "ORGANIZER", "ATTENDEE", "DTSTAMP:", "BEGIN:VEVENT")) assertEquals(once, 1, all.count { it.startsWith(once) })
        assertTrue(ics.indexOf("TZID:Europe/Berlin") in 0 until ics.indexOf("BEGIN:VEVENT"))
        for (never in listOf("DESCRIPTION", "X-PM", "VALARM", "STATUS", "RSVP")) assertFalse(never, ics.contains(never))
        assertTrue(ics.startsWith("BEGIN:VCALENDAR$crlf") && ics.endsWith("END:VCALENDAR$crlf"))
        assertTrue(ics.split(crlf).all { it.toByteArray().size <= 75 })
    }

    @Test
    fun `a series is answered with its rule, one date of it by its RECURRENCE-ID alone`() {
        val series = lines(InviteReply.buildIcs(cards("RRULE:FREQ=WEEKLY;BYDAY=TU", "EXDATE;TZID=Europe/Berlin:20270119T100000"), "Weekly", null, "bo@example.test", PROTON_STATUS_ACCEPTED, 1)!!)
        assertTrue("RRULE:FREQ=WEEKLY;BYDAY=TU" in series && "EXDATE;TZID=Europe/Berlin:20270119T100000" in series)
        val date = lines(InviteReply.buildIcs(cards("RECURRENCE-ID;TZID=Europe/Berlin:20270119T100000", "RRULE:FREQ=WEEKLY"), "Weekly", null, "bo@example.test", PROTON_STATUS_DECLINED, 1)!!)
        assertTrue("RECURRENCE-ID;TZID=Europe/Berlin:20270119T100000" in date && "ATTENDEE;PARTSTAT=DECLINED:mailto:bo@example.test" in date)
        assertFalse(date.any { it.startsWith("RRULE") && it.contains("WEEKLY") })
        // A folded line and an all-day event.
        val allDay = listOf("BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:x@exam\r\n ple.test\r\nDTSTART;VALUE=DATE:20270112\r\nORGANIZER:mailto:anna@example.test\r\nEND:VEVENT\r\nEND:VCALENDAR")
        val day = lines(InviteReply.buildIcs(allDay, "", null, "bo@example.test", PROTON_STATUS_ACCEPTED, 1)!!)
        assertTrue("UID:x@example.test" in day && "DTSTART;VALUE=DATE:20270112" in day && "SEQUENCE:0" in day && day.none { it.startsWith("BEGIN:VTIMEZONE") })
    }

    @Test
    fun `nothing is written for no answer, or where the event is not known`() {
        assertNull(InviteReply.buildIcs(cards(), "x", null, "bo@example.test", PROTON_STATUS_NEEDS_ACTION, 1))
        assertNull(InviteReply.buildIcs(listOf(null, "garbage"), "x", null, "bo@example.test", PROTON_STATUS_ACCEPTED, 1))
        assertNull(InviteReply.organizerOf(listOf("BEGIN:VEVENT\r\nUID:x\r\nEND:VEVENT")))
        InviteReply.organizerOf(cards())!!.let { assertEquals("anna@example.test" to "Anna Sample", it.address to it.name) }
        assertNull(InviteReply.organizerOf(listOf("BEGIN:VEVENT\r\nORGANIZER;CN=\"anna@example.test\":MAILTO:anna@example.test\r\nEND:VEVENT"))!!.name)
    }

    @Test
    fun `only an answer given on this phone is mailed`() {
        assertTrue(InviteReply.wasGivenHere(given = true, answerAlone = false))
        assertFalse(InviteReply.wasGivenHere(given = false, answerAlone = true))
        assertTrue(InviteReply.wasGivenHere(given = null, answerAlone = true))
        assertFalse(InviteReply.wasGivenHere(given = null, answerAlone = false))
    }

    @Test
    fun `the words are Proton web's, and the sender is the own address that was invited`() {
        assertEquals("bo@example.test tentatively accepted your invitation to Planning", InviteReply.body("bo@example.test", PROTON_STATUS_TENTATIVE, " Planning "))
        assertEquals("bo@example.test accepted your invitation", InviteReply.body("bo@example.test", PROTON_STATUS_ACCEPTED, ""))
        assertEquals("bo@example.test declined your invitation to Planning", InviteReply.body("bo@example.test", PROTON_STATUS_DECLINED, "Planning"))
        val own = linkedSetOf("a.b_c-d+x@proton.me", "bo@example.test")
        assertEquals("bo@example.test", InviteReply.senderOf("BO@example.test", own))
        assertEquals("a.b_c-d+x@proton.me", InviteReply.senderOf("abcd@proton.me", own))
        assertNull(InviteReply.senderOf("anna@example.test", own))
    }

    private fun reply(key: String = "a", taken: Boolean = true, attempts: Int = 0, next: Long = 0, answeredAt: Long = 100, status: Int = PROTON_STATUS_ACCEPTED) = PendingReply(
        uid = key, recurrenceIdLine = null, eventId = "ev-$key", calendarId = "cal", status = status, answeredAt = answeredAt, to = "anna@example.test", toName = null,
        from = "bo@example.test", title = "Planning", subject = "Re: x", body = "y", ics = "z", taken = taken, createdAt = 1_000, attempts = attempts, nextAttemptAt = next
    )

    @Test
    fun `the newest answer replaces a waiting one, and none goes before Proton has it`() {
        val queue = InviteReply.with(listOf(reply(answeredAt = 100), reply("b")), reply(answeredAt = 200, status = PROTON_STATUS_DECLINED))
        assertEquals(listOf("b" to 100L, "a" to 200L), queue.map { it.uid to it.answeredAt })
        assertEquals(emptyList<PendingReply>(), InviteReply.due(listOf(reply(taken = false)), 5_000))
        assertEquals(listOf("a"), InviteReply.due(listOf(reply("b", next = 9_000), reply()), 5_000).map { it.uid })
    }

    @Test
    fun `an answer whose request was lost is mailed only where Proton has that very one`() {
        val waiting = reply(taken = false)
        assertEquals(true, InviteReply.afterLostAnswer(waiting, PROTON_STATUS_ACCEPTED, 100)?.taken)
        assertNull(InviteReply.afterLostAnswer(waiting, PROTON_STATUS_ACCEPTED, 101))
        assertNull(InviteReply.afterLostAnswer(waiting, PROTON_STATUS_DECLINED, 100))
        assertNull(InviteReply.afterLostAnswer(waiting, null, null))
    }

    @Test
    fun `a failed email is tried again later, and not for ever`() {
        var entry: PendingReply? = reply()
        var tries = 0
        while (entry != null) { entry = InviteReply.afterFailure(entry, 2_000); tries++ }
        assertEquals(PendingCancellations.MAX_ATTEMPTS, tries)
        assertTrue(InviteReply.afterFailure(reply(), 2_000)!!.nextAttemptAt > 2_000)
        assertNull(InviteReply.afterFailure(reply(), 1_000 + PendingCancellations.MAX_AGE_MS))
    }

    @Test
    fun `the store reads what it wrote, drops what is damaged, and prints no address`() {
        val queue = listOf(reply(), reply("b", taken = false))
        assertEquals(queue, InviteReply.decode(InviteReply.encode(queue)))
        assertEquals(emptyList<PendingReply>(), InviteReply.decode("[{\"uid\":\"a\"}, null]"))
        assertEquals(emptyList<PendingReply>(), InviteReply.decode("{"))
        for (secret in listOf("anna@", "bo@", "Planning")) assertFalse(reply().toString().contains(secret))
    }

    @Test
    fun `a deleted invitation that is over declines nothing`() {
        val day = 86_400_000L
        val now = 1_798_000_000_000L
        // DTSTART, DTEND, DURATION and ALL_DAY of a row, the other shared values left empty.
        fun row(start: Long, end: Long?) = MutableList<String?>(EventConflictGuard.SHARED_COLUMNS.size) { null }.also {
            it[EventConflictGuard.COLUMN_DTSTART] = start.toString(); it[EventConflictGuard.COLUMN_DTEND] = end?.toString(); it[EventConflictGuard.COLUMN_ALL_DAY] = "0"
        }
        assertTrue(InviteReply.isOver(row(now - 2 * day, now - 2 * day + 1), null, now))
        assertFalse(InviteReply.isOver(row(now + day, now + day + 1), null, now))
        assertTrue(InviteReply.isOver(null, null, now))
        val began = row(now - 100 * day, null)
        assertFalse(InviteReply.isOver(began, "FREQ=WEEKLY", now))
        assertFalse(InviteReply.isOver(began, "FREQ=WEEKLY;UNTIL=20991231T000000Z", now))
        assertTrue(InviteReply.isOver(began, "FREQ=WEEKLY;UNTIL=20201231T000000Z", now))
        assertTrue(InviteReply.isOver(began, "FREQ=WEEKLY;COUNT=3", now))
        assertFalse(InviteReply.isOver(began, "RRULE:FREQ=WEEKLY;COUNT=20", now))
    }

    private fun squash(text: String) = text.replace(Regex("//[^\n]*"), "").replace(Regex("\\s+"), " ")

    @Test
    fun `the answer goes to Proton first, a full re-sync mails nobody, and the switch is on unless turned off`() {
        val adapter = squash(File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText())
        val upload = adapter.substringAfter("private suspend fun uploadAttendeeRsvp(").substringBefore("private fun prepareReply(")
        val prepared = upload.indexOf("val replies = !noEmails && stored != null && prepareReply(")
        val put = upload.indexOf("apiClient.updateAttendeeStatus(")
        val taken = upload.indexOf("if (replies) updateReplies(account, protonEventId) { it.copy(taken = true) }")
        assertTrue(upload, prepared in 0 until put && put < taken)
        assertTrue(adapter.contains("noEmails = suppressAttendeeEmails, syncResult = syncResult"))
        val to = adapter.substringAfter("private fun replyTo(").substringBefore("private fun updateReplies(")
        assertTrue(to, to.contains("if (event.isProtonProtonInvite == 1 || !ownsCalendar(account, calInfo) || CancelledSingleEdits.cancelledOnProton("))
        val deletion = adapter.substringAfter("private suspend fun uploadDeletedRow(").substringBefore("private suspend fun bringNewerCopy(")
        assertTrue(deletion, deletion.indexOf("if (!declineBeforeDeletion(") in 0 until deletion.indexOf("apiClient.syncCalendarEvents("))
        val decline = adapter.substringAfter("private suspend fun declineBeforeDeletion(").substringBefore("private fun ownAnswerText(")
        assertTrue(decline, decline.contains("if (quiet || mapping.cachedIsOrganizer != 0 || isSingleEdit(row, mapping) || !ownsCalendar(account, uploadContext.calInfo)) return true"))
        assertTrue(me.proton.sync.SyncPreferences.DEFAULT_SEND_CALENDAR_REPLIES)
        val sender = squash(File("src/main/java/me/proton/sync/calendar/CalendarInviteSender.kt").readText())
        assertTrue(sender.contains("if (!isReply) UnsureEmailStore.update(prefs, accountName) { it + note }"))
        assertNotNull(sender)
    }

    /** The emails' review of 2.2.13: replies that never went, or went twice, after a failure in between. */
    @Test
    fun `a reply is noted before it goes, and a draft is off the record before it is deleted`() {
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        val send = adapter.substringAfter("private fun sendReplies(").substringBefore("private suspend fun declineBeforeDeletion(")
        assertTrue(send, send.indexOf("settle(reply.copy(draftId = null))") in 0 until send.indexOf("CalendarInviteSender.deleteDraft("))
        assertTrue(send, send.contains("sender.sendReply(reply.copy(draftId = null)) { id -> settle(reply.copy(draftId = id,"))
        assertTrue(send, send.contains("if (asked == UnsureEmails.Answer.NONE) return@runBlocking CalendarInviteSender.ReplyResult(false, reply.draftId)"))
        assertTrue(send, send.contains("ContactUploadRefusals.isTransient(event.code(),"))
        val sender = java.io.File("src/main/java/me/proton/sync/calendar/CalendarInviteSender.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(sender.indexOf("else noteDraft(draftId)") in 0 until sender.indexOf("apiClient.sendDraft("))
        val decline = adapter.substringAfter("private suspend fun declineBeforeDeletion(").substringBefore("private fun queueDecline(")
        assertTrue(decline, decline.contains("if (it.status == PROTON_STATUS_DECLINED) it.copy(deleted = true) else it"))
        assertTrue(decline, decline.contains("entries.filter { DeletedSeries.resetsAnswer(cancelled, it.status) }") && decline.contains("for (mine in accepted) {"))
        val emails = adapter.substringAfter("private fun sendUpdateInviteEmails(").substringBefore("// UploadOutcome lives in")
        assertTrue(emails, emails.contains("if (datesSettled) remove(datesKey)") && emails.contains("val datesSettled = (newFailed intersect recipients.updatees).isEmpty() && UnsureEmailStore.read(") && emails.contains("GuestExclusions.instantsOf(calledOff.joinToString("))
    }

    /** Both own addresses invited, both accepted, the event deleted: the organiser hears of each. */
    @Test
    fun `two own addresses each decline a deleted invitation`() {
        val first = reply(answeredAt = 300, status = PROTON_STATUS_DECLINED).copy(deleted = true)
        val second = first.copy(from = "jane@example.test", taken = false)
        assertEquals(listOf("bo@example.test", "jane@example.test"), InviteReply.with(listOf(first), second).map { it.from })
        assertEquals("the same address again", 1, InviteReply.with(listOf(first), first.copy(answeredAt = 400)).size)
        assertEquals("an answer before it", 1, InviteReply.with(listOf(reply()), second).size)
    }

    @Test
    fun `an answer that never got to Proton is not kept for ever`() {
        val week = PendingCancellations.MAX_AGE_MS
        val queue = listOf(reply("a", taken = false), reply("b"))
        assertEquals(listOf("a", "b"), InviteReply.current(queue, 1_000 + week - 1).map { it.uid })
        assertEquals("one Proton has goes by its own tries", listOf("b"), InviteReply.current(queue, 1_000 + week).map { it.uid })
    }
}
