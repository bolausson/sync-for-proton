package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Whom the cancellation of an event deleted on the phone goes to, and what time it names (2.2.10, review finding
 * R9CAL-REV-1): the guests and the times Proton has for it, which its guests have in their calendars, when Proton web
 * changed the event between the last sync and the deletion. The deleted row keeps its own times (the download writes none
 * into it, or the provider would show the event again), and a guest list this app keeps itself lacks a guest added on
 * Proton web. Made-up addresses only.
 */
class DeletedEventCancellationTest {

    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun at(zone: String, year: Int, month: Int, dayOfMonth: Int, hours: Int, minutes: Int = 0): Long =
        LocalDateTime.of(year, month, dayOfMonth, hours, minutes).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()

    private fun midnight(year: Int, month: Int, dayOfMonth: Int): Long =
        LocalDateTime.of(year, month, dayOfMonth, 0, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

    /** The deleted row: 21 December 2026, 10:00 to 11:00 in Berlin. */
    private val row = DeletedEventTimes(
        startMillis = at("Europe/Berlin", 2026, 12, 21, 10), endMillis = at("Europe/Berlin", 2026, 12, 21, 11),
        allDay = false, timezone = "Europe/Berlin", rruleLine = ""
    )

    // ---- The times -----------------------------------------------------------------------------------------------------

    @Test
    fun `an event Proton has as the row has it keeps the row's times`() {
        assertEquals(row, DeletedEventTimes.of("DTSTART;TZID=Europe/Berlin:20261221T100000", "DTEND;TZID=Europe/Berlin:20261221T110000", null, row))
        assertEquals(row, DeletedEventTimes.of("DTSTART;TZID=Europe/Berlin:20261221T100000", "DTEND;TZID=Europe/Berlin:20261221T110000", " ", row))
    }

    @Test
    fun `a meeting moved on Proton is cancelled at the time its guests have, not at the deleted row's`() {
        val moved = DeletedEventTimes.of("DTSTART;TZID=Europe/Berlin:20261222T140000", "DTEND;TZID=Europe/Berlin:20261222T153000", null, row)
        assertEquals(at("Europe/Berlin", 2026, 12, 22, 14), moved.startMillis)
        assertEquals(at("Europe/Berlin", 2026, 12, 22, 15, 30), moved.endMillis)
        assertEquals("Europe/Berlin", moved.timezone)
        // The email names it: the subject is all a guest sees of it in a list.
        fun mail(times: DeletedEventTimes) = deletedEventCancellation(
            uid = "made-up-uid", summary = "Planning", location = null, dtStart = times.startMillis, effectiveDtEnd = times.endMillis,
            allDay = times.allDay, timezone = times.timezone, rruleLine = times.rruleLine, recurrenceIdLine = null,
            organizer = "me@example.test", organizerName = null, storedSequence = 2, userAddresses = setOf("me@example.test"),
            recipients = listOf("guest@example.test")
        )
        val subject = CalendarInviteSender.buildSubject(mail(moved), "CANCEL", isUpdate = false, includeTitleInSubject = false)
        assertEquals("Cancellation of an event starting on Tuesday 22 December 2026 at 14:00 (GMT+1)", subject)
        assertTrue(CalendarInviteSender.buildSubject(mail(row), "CANCEL", isUpdate = false, includeTitleInSubject = false).contains("21 December 2026 at 10:00"))
        val ics = CalendarInviteSender.buildIcs(mail(moved), "CANCEL")
        assertTrue(ics, ics.contains("DTSTART;TZID=Europe/Berlin:20261222T140000\r\n") && ics.contains("DTEND;TZID=Europe/Berlin:20261222T153000\r\n"))
        assertTrue("above the SEQUENCE of the guests' copy", ics.contains("SEQUENCE:3\r\n"))
    }

    @Test
    fun `an event made all-day, moved to another zone or to UTC on Proton is cancelled as it is there`() {
        val allDay = DeletedEventTimes.of("DTSTART;VALUE=DATE:20261224", "DTEND;VALUE=DATE:20261227", null, row)
        assertEquals(DeletedEventTimes(midnight(2026, 12, 24), midnight(2026, 12, 27), true, "UTC", ""), allDay)
        // A single day: Proton's clients leave a DTEND of the next day out.
        assertEquals(midnight(2026, 12, 25), DeletedEventTimes.of("DTSTART;VALUE=DATE:20261224", null, null, row).endMillis)
        val newYork = DeletedEventTimes.of("DTSTART;TZID=America/New_York:20261221T100000", "DTEND;TZID=America/New_York:20261221T110000", null, row)
        assertEquals("America/New_York", newYork.timezone)
        assertEquals(at("America/New_York", 2026, 12, 21, 10), newYork.startMillis)
        val utc = DeletedEventTimes.of("DTSTART:20261221T120000Z", "DTEND:20261221T123000Z", null, row)
        assertEquals("UTC", utc.timezone)
        assertEquals(at("UTC", 2026, 12, 21, 12), utc.startMillis)
        // The name the upload writes for a zone Proton does not take as it is.
        assertEquals("Europe/Prague", DeletedEventTimes.of("DTSTART;TZID=Europe/Bratislava:20261221T100000", null, null, row).timezone)
    }

    @Test
    fun `an event moved on the phone and deleted before a sync is cancelled at Proton's time`() {
        // The row holds the user's own unsent move, which no guest ever saw.
        val unsent = row.copy(startMillis = row.startMillis + 3 * hour, endMillis = row.endMillis + 3 * hour)
        assertEquals(row, DeletedEventTimes.of("DTSTART;TZID=Europe/Berlin:20261221T100000", "DTEND;TZID=Europe/Berlin:20261221T110000", null, unsent))
    }

    @Test
    fun `a series carries Proton's rule, and none once it no longer repeats there`() {
        val weekly = row.copy(rruleLine = "RRULE:FREQ=WEEKLY\r\n")
        val start = "DTSTART;TZID=Europe/Berlin:20261221T100000"
        val end = "DTEND;TZID=Europe/Berlin:20261221T110000"
        assertEquals(weekly, DeletedEventTimes.of(start, end, "FREQ=WEEKLY", weekly))
        assertEquals("RRULE:FREQ=WEEKLY;INTERVAL=2\r\n", DeletedEventTimes.of(start, end, "FREQ=WEEKLY;INTERVAL=2", weekly).rruleLine)
        assertEquals("", DeletedEventTimes.of(start, end, null, weekly).rruleLine)
        assertEquals("cut to Proton's limits, as the row's is", "RRULE:FREQ=DAILY;COUNT=499\r\n", DeletedEventTimes.of(start, end, "FREQ=DAILY;COUNT=600", weekly).rruleLine)
    }

    @Test
    fun `lines without an end say none, but for an event whose length the row alone holds`() {
        // Proton's clients write no DTEND for an event without a length; one imported with a DURATION has none either.
        val start = "DTSTART;TZID=Europe/Berlin:20261221T100000"
        assertEquals("not moved: the row's length", row, DeletedEventTimes.of(start, null, null, row))
        val moved = DeletedEventTimes.of("DTSTART;TZID=Europe/Berlin:20261222T100000", null, null, row)
        assertEquals("moved on Proton, whose clients would have written its end", moved.startMillis, moved.endMillis)
    }

    @Test
    fun `where the mapping does not say, the row's own times stand`() {
        val end = "DTEND;TZID=Europe/Berlin:20261221T110000"
        for (start in listOf(
            null, "", "DTSTART;TZID=Made/Up_Zone:20261221T100000", "DTSTART:tomorrow", "DTSTART;VALUE=DATE:20261131",
            // A time without a zone, as a VTIMEZONE's rules have it: Proton keeps none for an event of its own.
            "DTSTART:20261222T100000",
            "DTEND;TZID=Europe/Berlin:20261222T100000",
        )) assertEquals("$start", row, DeletedEventTimes.of(start, end, "FREQ=DAILY", row))
    }

    // ---- The length, where Proton's copy has no DTEND (review finding R9FIX-REV-1) -------------------------------------

    /** The cancellation of the deleted event at [times], as mailDeletionCancellations makes it. */
    private fun cancellation(times: DeletedEventTimes) = deletedEventCancellation(
        uid = "made-up-uid", summary = "Planning", location = null, dtStart = times.startMillis, effectiveDtEnd = times.endMillis,
        allDay = times.allDay, timezone = times.timezone, rruleLine = times.rruleLine, recurrenceIdLine = null,
        organizer = "me@example.test", organizerName = null, storedSequence = 2, userAddresses = setOf("me@example.test"),
        recipients = listOf("guest@example.test")
    )

    private fun subject(times: DeletedEventTimes) =
        CalendarInviteSender.buildSubject(cancellation(times), "CANCEL", isUpdate = false, includeTitleInSubject = false)

    /**
     * What the download records of Proton's copy with the time properties [lines] for a row deleted on the phone, which takes
     * none of them (CalendarMapper.timesAsWritten).
     */
    private fun downloaded(vararg lines: String): String = SyncedTimes.of(
        DownloadTimes.compute(
            RawEventTimes.scan((listOf("BEGIN:VCALENDAR", "BEGIN:VEVENT") + lines + listOf("END:VEVENT", "END:VCALENDAR")).joinToString("\r\n"))!!,
            ZoneRulesLookup.PHONE, ZoneId.of("Europe/Berlin")
        )
    )

    /** What an upload of the row records of it: its own columns (EventAsRead.times). */
    private fun uploaded(times: DeletedEventTimes, duration: String? = null): String = SyncedTimes.encode(
        listOf(
            "Planning", null, null, "${times.startMillis}", if (duration == null) "${times.endMillis}" else null, duration,
            if (times.allDay) "1" else "0", null, null, null, times.timezone, "1", "0"
        )
    )

    @Test
    fun `an event Proton web shortened after the last sync is cancelled at the length it has there`() {
        // 24 and 25 December, all day, synced; cut to the 24th on Proton web, which then writes no DTEND, and deleted on the
        // phone before the next sync, whose download leaves the deleted row's own times.
        val twoDays = DeletedEventTimes(midnight(2026, 12, 24), midnight(2026, 12, 26), true, "UTC", "")
        val start = "DTSTART;VALUE=DATE:20261224"
        val oneDay = DeletedEventTimes.of(start, null, null, twoDays, downloaded(start))
        assertEquals(DeletedEventTimes(midnight(2026, 12, 24), midnight(2026, 12, 25), true, "UTC", ""), oneDay)
        assertEquals("Cancellation of an event on Thursday 24 December 2026", subject(oneDay))
        val text = CalendarInviteSender.buildPlainTextBody(cancellation(oneDay), "CANCEL")
        assertTrue(text, text.contains("Thursday 24 December 2026 (all day)") && !text.contains("25 December"))
        val ics = CalendarInviteSender.buildIcs(cancellation(oneDay), "CANCEL")
        // The end alone: DTSTAMP is the day the test runs, which was 26 December 2026 once.
        assertTrue(ics, ics.contains("DTSTART;VALUE=DATE:20261224\r\n") && !ics.contains("DATE:20261226"))
        // By the deleted row, whose record a download of a live one would have replaced, it was cancelled as two days.
        assertEquals("Cancellation of an event starting on Thursday 24 December 2026", subject(DeletedEventTimes.of(start, null, null, twoDays)))
        // A meeting made one without a length, which has no DTEND there either.
        val noLength = "DTSTART;TZID=Europe/Berlin:20261221T100000"
        assertEquals(row.copy(endMillis = row.startMillis), DeletedEventTimes.of(noLength, null, null, row, downloaded(noLength)))
    }

    @Test
    fun `an imported event keeps the length its DURATION gives, moved or not, whatever the phone made of its end`() {
        val start = "DTSTART;TZID=Europe/Berlin:20261221T100000"
        val record = downloaded(start, "DURATION:PT45M")
        val threeQuarters = row.copy(endMillis = row.startMillis + 45 * 60_000L)
        assertEquals(threeQuarters, DeletedEventTimes.of(start, null, null, row, record))
        // Moved on Proton to the next day: Proton's clients keep the line, and the record of that download the length.
        val later = "DTSTART;TZID=Europe/Berlin:20261222T100000"
        val moved = DeletedEventTimes.of(later, null, null, row, downloaded(later, "DURATION:PT45M"))
        assertEquals(at("Europe/Berlin", 2026, 12, 22, 10, 45), moved.endMillis)
        // A series: the download keeps its length as DURATION, from a DTEND as from a DURATION.
        val weekly = row.copy(rruleLine = "RRULE:FREQ=WEEKLY\r\n")
        val series = downloaded(start, "DURATION:PT45M", "RRULE:FREQ=WEEKLY")
        assertEquals("1|${row.startMillis}||P2700S|Europe/Berlin", series)
        assertEquals(weekly.copy(endMillis = threeQuarters.endMillis), DeletedEventTimes.of(start, null, "FREQ=WEEKLY", weekly, series))
    }

    @Test
    fun `an end changed on the phone and never sent is not the one the guests are told`() {
        // One day, uploaded: the upload writes no DTEND for it. Made three days on the phone, then deleted before a sync.
        val oneDay = DeletedEventTimes(midnight(2026, 12, 24), midnight(2026, 12, 25), true, "UTC", "")
        val longer = oneDay.copy(endMillis = midnight(2026, 12, 27))
        assertEquals(oneDay, DeletedEventTimes.of("DTSTART;VALUE=DATE:20261224", null, null, longer, uploaded(oneDay)))
        // A meeting without a length, made an hour long.
        val point = row.copy(endMillis = row.startMillis)
        assertEquals(point, DeletedEventTimes.of("DTSTART;TZID=Europe/Berlin:20261221T100000", null, null, row, uploaded(point)))
        // With a DTEND line that line stands, whatever the record says.
        val lines = DeletedEventTimes.of(
            "DTSTART;TZID=Europe/Berlin:20261221T100000", "DTEND;TZID=Europe/Berlin:20261221T110000", null, longer, uploaded(point)
        )
        assertEquals(row, lines)
        // A record that says no length (a row a clean-up left without one) leaves it to the row, as no record does.
        for (record in listOf(null, "", "1|${row.startMillis}|||Europe/Berlin", "2|1|2||UTC", "1||5||UTC")) {
            assertEquals("$record", row, DeletedEventTimes.of("DTSTART;TZID=Europe/Berlin:20261221T100000", null, null, row, record))
        }
    }

    @Test
    fun `a start this phone cannot read is the one the last sync recorded, not the deleted row's`() {
        // Moved on Proton web into a zone this phone does not know: ical4j's instant went into the record, the row kept its own.
        val synced = DeletedEventTimes(at("UTC", 2026, 12, 22, 13), at("UTC", 2026, 12, 22, 14), false, "UTC", "")
        val unknown = "DTSTART;TZID=Made/Up_Zone:20261222T140000"
        assertEquals(synced, DeletedEventTimes.of(unknown, "DTEND;TZID=Made/Up_Zone:20261222T150000", null, row, uploaded(synced)))
        assertEquals("the rule is Proton's too", "RRULE:FREQ=DAILY\r\n", DeletedEventTimes.of(unknown, null, "FREQ=DAILY", row, uploaded(synced)).rruleLine)
        // A mapping without the lines, but with the record: an event moved on the phone and deleted before a sync.
        val unsent = row.copy(startMillis = row.startMillis + 3 * hour, endMillis = row.endMillis + 3 * hour)
        assertEquals(row, DeletedEventTimes.of(null, null, null, unsent, uploaded(row)))
        assertEquals(row, DeletedEventTimes.of("DTSTART;TZID=Made/Up_Zone:20261221T100000", null, null, unsent, uploaded(row)))
    }

    // ---- The guests ----------------------------------------------------------------------------------------------------

    private val a = "a@example.test"
    private val b = "b@example.test"
    private val own = setOf("me@example.test")

    @Test
    fun `a guest added on Proton web before the deletion went up hears of it, whoever keeps the record`() {
        val rows = listOf(a, "B@example.test ", "me@example.test")
        // The download wrote Proton's guests into the deleted row and recorded them: they are the ones last synced.
        val baseline = GuestBaseline.of(rows, own)
        assertTrue(GuestBaseline.asSynced(baseline, GuestBaseline.of(rows, own)))
        assertEquals(setOf(a, b, "me@example.test"), deletedEventGuests(recorded = setOf(a), onRow = rows, asSynced = true))
        // The first guest ever: nobody was recorded.
        assertEquals(setOf(b), deletedEventGuests(recorded = emptySet(), onRow = listOf(b), asSynced = true))
        // And one Proton web took off the event was told there: the recorded list still had them. The last guest too, whether
        // or not the row keeps the organiser's own line, which no email goes to.
        assertEquals(setOf(b), deletedEventGuests(recorded = setOf(a, b), onRow = listOf(b), asSynced = true))
        for (left in listOf(emptyList(), listOf("me@example.test"))) {
            assertTrue(GuestBaseline.asSynced(GuestBaseline.of(emptyList(), own), GuestBaseline.of(left, own)))
            assertEquals(emptySet<String>(), deletedEventGuests(recorded = setOf(a), onRow = left, asSynced = true) - own)
        }
    }

    @Test
    fun `guests changed on the phone and not sent leave it to the recorded ones, who were invited`() {
        val baseline = GuestBaseline.of(listOf(a), own)
        // B was added on the phone, never invited; the event was deleted before a sync.
        assertFalse(GuestBaseline.asSynced(baseline, GuestBaseline.of(listOf(a, b), own)))
        assertEquals(setOf(a), deletedEventGuests(recorded = setOf(a), onRow = listOf(a, b), asSynced = false))
        // A was taken off on the phone, which reached nobody: A still has the meeting.
        assertFalse(GuestBaseline.asSynced(baseline, GuestBaseline.of(emptyList(), own)))
        assertEquals(setOf(a), deletedEventGuests(recorded = setOf(a), onRow = emptyList(), asSynced = false))
        // An event last synced before 2.2.10 has no baseline: decided by the record, as before.
        assertFalse(GuestBaseline.asSynced(null, GuestBaseline.of(listOf(a), own)))
    }

    @Test
    fun `without a record the row's guests, and a row that lost its guests never empties a record`() {
        assertEquals(setOf(a, b), deletedEventGuests(recorded = null, onRow = listOf(a, b), asSynced = false))
        assertEquals(setOf(a, b), deletedEventGuests(recorded = null, onRow = listOf(a, b), asSynced = true))
        assertEquals(emptySet<String>(), deletedEventGuests(recorded = null, onRow = emptyList(), asSynced = true))
        // Attendee rows gone from the phone, or unreadable, are no longer the ones the last sync left: the record stands.
        val lost = GuestBaseline.asSynced(GuestBaseline.of(listOf(a), own), GuestBaseline.of(emptyList(), own))
        assertFalse(lost)
        assertEquals(setOf(a), deletedEventGuests(recorded = setOf(a), onRow = emptyList(), asSynced = lost))
        // Rows without an address are no guests an email reaches.
        assertEquals(setOf(a), deletedEventGuests(recorded = null, onRow = listOf(a, "Room 1", ""), asSynced = true))
    }
}
