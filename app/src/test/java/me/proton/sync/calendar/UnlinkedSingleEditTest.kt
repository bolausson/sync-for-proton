package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A single edit the download could not link to its series (2.2.10, round 9): its row has no ORIGINAL_ID, so the
 * upload cannot rebuild its RECURRENCE-ID from the row, while its mapping records the line Proton sent
 * (CalendarSyncAdapter.buildFetchedMapping, cached_recurrence_id). Edited on the phone, its update's signed card went
 * without a RECURRENCE-ID, so did its emails (which then named the whole series), and the mapping writes erased the
 * recorded line. The recorded line now stands for the one the row cannot give ([ICalUtils.cachedRecurrenceIdLine]), and
 * where an older version recorded one that does not say it, or none, Proton's own from the read the update is built on
 * (review finding R9CAL-REV-2). And a queued cancellation finds a guest who is back on such an occurrence by the same
 * record (review finding R9CAL-REV-3; [ICalUtils.sameOccurrence]).
 */
class UnlinkedSingleEditTest {

    private val adapter by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines().filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String) = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    // ---- The recorded line as the upload sends it ----

    @Test
    fun `a whole recorded line goes back as recorded, ended as the upload ends its lines`() {
        // As the download records Proton's line (the text it parsed, unfolded and trimmed).
        assertEquals(
            "RECURRENCE-ID;TZID=Europe/Berlin:20261221T100000\r\n",
            ICalUtils.cachedRecurrenceIdLine("RECURRENCE-ID;TZID=Europe/Berlin:20261221T100000")
        )
        // As an upload records the line it sent: with its line end, once.
        assertEquals(
            "RECURRENCE-ID;TZID=Europe/Berlin:20261221T100000\r\n",
            ICalUtils.cachedRecurrenceIdLine("RECURRENCE-ID;TZID=Europe/Berlin:20261221T100000\r\n")
        )
        assertEquals("RECURRENCE-ID;VALUE=DATE:20261221\r\n", ICalUtils.cachedRecurrenceIdLine("RECURRENCE-ID;VALUE=DATE:20261221"))
        assertEquals("RECURRENCE-ID:20261221T090000Z\r\n", ICalUtils.cachedRecurrenceIdLine(" RECURRENCE-ID:20261221T090000Z "))
        // Proton's parameters stay as Proton sent them.
        assertEquals(
            "RECURRENCE-ID;RANGE=THISANDFUTURE;TZID=Europe/Berlin:20261221T100000\r\n",
            ICalUtils.cachedRecurrenceIdLine("RECURRENCE-ID;RANGE=THISANDFUTURE;TZID=Europe/Berlin:20261221T100000")
        )
    }

    @Test
    fun `every line the upload writes reads back the same`() {
        for ((millis, allDay, zone) in listOf(
            Triple(1_790_236_800_000L, true, "Europe/Berlin"),
            Triple(1_790_236_800_000L, false, "UTC"),
            Triple(1_790_236_800_000L, false, "Europe/Berlin"),
            Triple(1_790_236_800_000L, false, "America/Vancouver"),
        )) {
            val line = ICalUtils.recurrenceIdLine(millis, allDay, zone)
            assertEquals(line, ICalUtils.cachedRecurrenceIdLine(line))
        }
    }

    @Test
    fun `an older version's bare value counts only where it says the occurrence by itself`() {
        // ical4j's value, which the download recorded before 1.11.5 (as EventRetimePlanner and RangeTrimPlanner read it).
        assertEquals("RECURRENCE-ID;VALUE=DATE:20261221\r\n", ICalUtils.cachedRecurrenceIdLine("20261221"))
        assertEquals("RECURRENCE-ID:20261221T090000Z\r\n", ICalUtils.cachedRecurrenceIdLine("20261221T090000Z"))
        // A local time without its zone, what every version before 1.11.5 recorded of a timed edit in a zone, names no
        // instant: no line, and the update takes Proton's own (below).
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("20261221T100000"))
    }

    @Test
    fun `two lines name one occurrence by their text, or by the date or the instant they give`() {
        val berlin = "RECURRENCE-ID;TZID=Europe/Berlin:20261221T100000"
        assertTrue(ICalUtils.sameOccurrence(berlin, "$berlin\r\n"))
        // Written in another zone, or in UTC: the same instant. A phone in Europe/Bratislava sends Europe/Prague.
        assertTrue(ICalUtils.sameOccurrence(berlin, "RECURRENCE-ID:20261221T090000Z"))
        assertTrue(ICalUtils.sameOccurrence("RECURRENCE-ID;TZID=Europe/Bratislava:20261221T100000", "RECURRENCE-ID;TZID=Europe/Prague:20261221T100000"))
        assertTrue(ICalUtils.sameOccurrence(berlin, "RECURRENCE-ID;TZID=Europe/London:20261221T090000"))
        assertFalse("another occurrence", ICalUtils.sameOccurrence(berlin, "RECURRENCE-ID;TZID=Europe/Berlin:20261228T100000"))
        assertFalse("the same wall time elsewhere", ICalUtils.sameOccurrence(berlin, "RECURRENCE-ID;TZID=Europe/London:20261221T100000"))
        // An all-day occurrence by its date, never by the instant of its midnight.
        assertTrue(ICalUtils.sameOccurrence("RECURRENCE-ID;VALUE=DATE:20261221", "RECURRENCE-ID;VALUE=DATE:20261221\r\n"))
        assertFalse(ICalUtils.sameOccurrence("RECURRENCE-ID;VALUE=DATE:20261221", "RECURRENCE-ID:20261221T000000Z"))
        // Nothing, or text that names no occurrence, is the same as nothing else.
        for (nothing in listOf(null, "", "  ", "\r\n")) {
            assertFalse(ICalUtils.sameOccurrence(nothing, berlin))
            assertFalse(ICalUtils.sameOccurrence(berlin, nothing))
            assertFalse(ICalUtils.sameOccurrence(nothing, nothing))
        }
        assertFalse(ICalUtils.sameOccurrence("RECURRENCE-ID:20261221T100000", "RECURRENCE-ID;TZID=Europe/Berlin:20261221T100000"))
        assertFalse(ICalUtils.sameOccurrence("RECURRENCE-ID;TZID=Made/Up_Zone:20261221T100000", berlin))
    }

    @Test
    fun `the later of a wall time that occurs twice, as the provider expands a series`() {
        // 25 October 2026, 02:30 in Berlin occurs at 00:30Z and at 01:30Z; the provider's occurrence is the later one.
        assertTrue(ICalUtils.sameOccurrence("RECURRENCE-ID;TZID=Europe/Berlin:20261025T023000", "RECURRENCE-ID:20261025T013000Z"))
        assertFalse(ICalUtils.sameOccurrence("RECURRENCE-ID;TZID=Europe/Berlin:20261025T023000", "RECURRENCE-ID:20261025T003000Z"))
    }

    @Test
    fun `nothing recorded, or text that is no single RECURRENCE-ID value, gives no line`() {
        assertEquals("", ICalUtils.cachedRecurrenceIdLine(null))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine(""))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("  \r\n"))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("RECURRENCE-ID:"))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("RECURRENCE-ID:tomorrow"))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("RECURRENCE-ID;VALUE=DATE:20261131"))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("RECURRENCE-ID:20261221T090000Z,20261228T090000Z"))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("RECURRENCE-IDX:20261221T090000Z"))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("DTSTART:20261221T090000Z"))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("2026122"))
    }

    // ---- Where it is wired ----

    @Test
    fun `the update's parts take the recorded line where the row gives none, and only there`() {
        val parts = body("private fun buildIcalParts(")
        assertTrue(parts, parts.contains(
            "val recurrenceIdStr = if (row.originalId != null && row.originalInstanceTime != null) { " +
                "ICalUtils.recurrenceIdLine(row.originalInstanceTime, row.originalAllDay == 1, timezone) " +
                "} else ICalUtils.cachedRecurrenceIdLine(mapping?.cachedRecurrenceId)"
        ))
        assertTrue(parts, parts.contains("recurrenceIdStr = recurrenceIdStr,"))
        // The mapping is the event's own: an update passes it, a create has none, and a deletion's cancellation passes
        // none either, so it still says nothing for an occurrence the phone cannot name (mailDeletionCancellations).
        val modified = body("private suspend fun uploadModifiedEvent(")
        assertTrue(modified, modified.contains(
            "val parts = buildIcalParts( row, reminders, uploadContext.calendarSettings, extraExdates, extraExdateTz, " +
                "existingMapping, timeEditsOf(row, existingMapping) )"
        ))
        assertTrue(modified, modified.indexOf("val existingMapping = calendarEventSyncDao.getByAndroidId(account.name, androidEventId)") <
            modified.indexOf("val parts = buildIcalParts("))
        val cancellation = body("private fun mailDeletionCancellations(")
        assertTrue(cancellation, cancellation.contains("val parts = buildIcalParts(tomb, emptyList(), null, null, null)"))
        assertTrue(cancellation, cancellation.contains("if (parts.recurrenceIdStr.isEmpty() && mapping.cachedRecurrenceId != null) {"))
    }

    @Test
    fun `the signed card and the update's emails carry the parts' line`() {
        val op = body("private fun buildUpdateSyncOp(")
        assertTrue(op, op.contains("val recurrenceIdStr = parts.recurrenceIdStr"))
        assertTrue(op, op.contains("recurrenceIdLine = recurrenceIdStr,"))
        val invite = body("private fun updateInviteEvent(")
        assertTrue(invite, invite.contains("recurrenceIdLine = parts.recurrenceIdStr.ifEmpty { null },"))
    }

    @Test
    fun `where row and record name no occurrence, the update takes Proton's own line from the read it is built on`() {
        // Review finding R9CAL-REV-2: every version before 1.11.5 recorded a timed edit in a zone as a bare local time, one
        // before 1.6.13 nothing. For exactly these the update reads the event (their mapping lacks the carry-over lines too),
        // had Proton's line in hand and sent the card without one: the edit became an event of the series' UID.
        assertEquals("", ICalUtils.cachedRecurrenceIdLine("20261221T100000"))
        assertEquals("", ICalUtils.cachedRecurrenceIdLine(null))
        assertEquals(
            "RECURRENCE-ID;TZID=Europe/Berlin:20261221T100000\r\n",
            ICalUtils.cachedRecurrenceIdLine("RECURRENCE-ID;TZID=Europe/Berlin:20261221T100000")
        )
        val settle = body("private fun settleRecurrenceId(")
        val has = settle.indexOf("if (parts.recurrenceIdStr.isNotEmpty()) return")
        val takes = settle.indexOf("parts.recurrenceIdStr = ICalUtils.cachedRecurrenceIdLine(serverLine)")
        assertTrue(settle, has >= 0 && takes > has)
        // The read's line, and never the cache where the recorded one cannot be turned back (UpdateCacheTest).
        val baseline = body("private suspend fun resolveUpdateBaseline(")
        assertTrue(baseline, baseline.contains("serverRecurrenceId = existingEvent?.let { extractEventCacheFields(it).recurrenceId }"))
        val fields = body("private fun extractEventCacheFields(")
        assertTrue(fields, fields.contains("val recurrenceId = type2Data.lines().firstOrNull { it.startsWith(\"RECURRENCE-ID\") }"))
        // Before anything is built from the parts: the signed card, the emails (both read the parts, above) and the mapping.
        // After the way an invitation's answer takes, which sends nothing of the event.
        val update = body("private suspend fun uploadUpdateEvent(")
        val settled = update.indexOf("settleRecurrenceId(parts, baseline.serverRecurrenceId, androidEventId)")
        assertTrue(update, settled > update.indexOf("return uploadAttendeeRsvp("))
        for (built in listOf("val guestPlan = planUpdateGuests(", "val updateSyncOp = buildUpdateSyncOp(", "buildUpdatedMapping(", "finishUpdateSuccess(")) {
            assertTrue(built, update.indexOf(built) > settled)
        }
        assertFalse("no copy of the line taken before it is settled", update.contains("parts.recurrenceIdStr"))
        assertFalse(adapter.contains("suspend fun settleRecurrenceId("))
    }

    @Test
    fun `a queued cancellation finds a guest who is back on an unlinked single edit, in this account's own calendars`() {
        // Review finding R9CAL-REV-3: once the queued entry carried the recorded line, the row of an unlinked edit, which has
        // no ORIGINAL_ID to build one from, counted for nobody, and its re-added guest was told it was canceled.
        val guests = body("private fun currentGuestsOfUid(")
        // This account's rows alone: another account's copy of the event on the same phone still lists everybody.
        assertTrue(guests, guests.contains("provider.query( SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), arrayOf("))
        // A linked row by the line the upload writes for it, its zone by the name the upload sends.
        assertTrue(guests, guests.contains(
            "val rowLine = if (c.isNull(1) || c.isNull(2)) null else ICalUtils.recurrenceIdLine( c.getLong(2), c.getInt(3) == 1, " +
                "ICalUtils.normalizeTimezone(c.getString(4) ?: \"UTC\") )"
        ))
        assertTrue(guests, guests.contains(
            "wanted.isEmpty() || ICalUtils.sameOccurrence(rowLine, wanted) || ICalUtils.sameOccurrence(recordedRecurrenceId(account, id), wanted)"
        ))
        val recorded = body("private fun recordedRecurrenceId(")
        assertTrue(recorded, recorded.contains(
            "ICalUtils.cachedRecurrenceIdLine(runBlocking { calendarEventSyncDao.getByAndroidId(account.name, rowId) }?.cachedRecurrenceId)"
        ))
        // Rows or guests that cannot be read say nothing about who is back: the entry waits, no attempt counted.
        assertTrue(guests, guests.contains(") ?: throw IllegalStateException(\"no cursor for the event's rows\")"))
        assertTrue(guests, guests.contains("(readAttendeesOrNull(provider, id) ?: throw IllegalStateException("))
        assertTrue(guests, guests.trimEnd().endsWith("null"))
        val retry = body("private fun retryPendingCancellations(")
        val asked = retry.indexOf("val guestsNow = currentGuestsOfUid(account, provider, entry.uid, entry.recurrenceIdLine) ?: continue")
        assertTrue(retry, asked >= 0 && asked < retry.indexOf("inviteSender.sendCancellations("))
    }

    @Test
    fun `the update's mapping keeps the recorded line when it sent none`() {
        val mapping = body("private fun buildUpdatedMapping(")
        assertTrue(mapping, mapping.contains("cachedRecurrenceId = parts.recurrenceIdStr.takeIf { it.isNotEmpty() } ?: existingMapping.cachedRecurrenceId,"))
        // A create runs only without a mapping (uploadModifiedEvent), so it records the line it sent, the row's own.
        val created = body("private fun buildCreatedMapping(")
        assertTrue(created, created.contains("cachedRecurrenceId = recurrenceIdStr.takeIf { it.isNotEmpty() },"))
        val modified = body("private suspend fun uploadModifiedEvent(")
        assertTrue(modified, modified.contains("if (existingMapping != null && protonEventId != null) { return uploadUpdateEvent("))
        assertFalse(modified, modified.substringAfter("return uploadCreateEvent(").contains("existingMapping"))
    }

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
    }
}
