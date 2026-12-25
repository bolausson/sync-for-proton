package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * B-051 (2.3.2): an excluded date is the occurrence it names, not its text. "20261224T090000Z" and "20261224T100000" are the
 * same occurrence of a series in Berlin; each place that collects, merges or compares excluded dates goes by [SeriesExdates].
 */
class SeriesExdatesTest {
    private val berlin = SeriesExdates("Europe/Berlin", false)
    private val days = SeriesExdates("UTC", true)
    private val utc = SeriesExdates("UTC", false)
    private val unknown = SeriesExdates("Made/Up_Zone", false)
    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()

    private fun series(exdate: String?) = MutableList<String?>(EventConflictGuard.SHARED_COLUMNS.size) { null }.also {
        it[EventConflictGuard.COLUMN_ALL_DAY] = "0"
        it[EventConflictGuard.COLUMN_EVENT_TIMEZONE] = "Europe/Berlin"
        it[EventConflictGuard.COLUMN_EXDATE] = exdate
    }

    // ---- What counts as new ----

    @Test
    fun `a date the column holds in UTC is not new, so it mails nobody and goes into the column no second time`() {
        val column = "20261224T090000Z"
        assertEquals(emptyList<String>(), berlin.missing(column, listOf("20261224T100000")))
        assertEquals(listOf("20261231T100000"), berlin.missing(column, listOf("20261224T100000", "20261231T100000", "20261231T090000Z")))
        assertEquals(column, EventAsRead(series(column)).withExdates(listOf("20261224T100000")).shared[EventConflictGuard.COLUMN_EXDATE])
        assertEquals("20261224T090000Z,20261231T100000", berlin.with(column, listOf("20261224T100000", "20261231T100000")))
    }

    @Test
    fun `the write-back adds only what the column lacks, and says when there is nothing to write`() {
        assertEquals("20261208T100000,20261215T100000", berlin.with("20261208T100000", listOf("20261215T100000")))
        assertEquals("20261215T100000", berlin.with(null, listOf("20261215T100000", "20261215T100000", " ")))
        val untouched = "20261208T100000, 20261215T100000"
        assertSame(untouched, berlin.with(untouched, listOf("20261215T100000")))
        assertNull(berlin.with("", emptyList()))
        assertNull(berlin.with(null, emptyList()))
    }

    @Test
    fun `a stale exclusion's date leaves the column a copy missing a part does not write (review finding CAL-DL-3)`() {
        val gone = listOf(berlin.value(at("2026-12-15T09:00:00Z")))
        assertEquals("20261222T100000", berlin.without("20261215T100000,20261222T100000", gone))
        assertEquals("20261222T100000", berlin.without("20261215T090000Z,20261222T100000", gone))
        val untouched = "20261222T100000, 20261229T100000"
        assertSame(untouched, berlin.without(untouched, gone))
        assertNull(berlin.without("20261215T100000", gone))
        assertNull(berlin.without(null, gone))
        assertEquals("20261216", days.without("20261215,20261216", listOf(days.value(at("2026-12-15T00:00:00Z")))))
        // The text the download writes for it in a zone java.time does not know (the UTC form) goes as well.
        assertEquals("20261222T100000", unknown.without("20261215T090000Z,20261222T100000", listOf(unknown.value(at("2026-12-15T09:00:00Z")))))
    }

    // ---- The form of the series ----

    @Test
    fun `an occurrence is written in the form of its series`() {
        assertEquals("20261005T090000", berlin.value(at("2026-10-05T07:00:00Z")))
        assertEquals("20261207T090000", berlin.value(at("2026-12-07T08:00:00Z")))
        assertEquals("20261005T070000Z", utc.value(at("2026-10-05T07:00:00Z")))
        assertEquals("20261005", days.value(at("2026-10-05T00:00:00Z")))
        // A zone java.time does not know: UTC, where it threw and the series never went up.
        assertEquals("20261005T070000Z", unknown.value(at("2026-10-05T07:00:00Z")))
    }

    /** Proton web's parser throws on "EXDATE:20261224", and with it on the whole series (2.2.13, B-137). */
    @Test
    fun `the deleted days of an all-day series are written as dates, whatever form they come in`() {
        assertEquals("", days.line(emptyList()))
        assertEquals("EXDATE;VALUE=DATE:20261224,20261231\r\n", days.line(listOf("20261231", "20261224")))
        assertEquals("EXDATE;VALUE=DATE:20261224\r\n", days.line(listOf("20261224", "20261224T000000Z")))
        // A series that was timed when the day was deleted: with a time among them Proton refused every update of it.
        assertEquals("EXDATE;VALUE=DATE:20261224,20261231\r\n", days.line(listOf("20261224T100000", "20261231")))
    }

    @Test
    fun `a date goes up once, in the series' own zone`() {
        assertEquals("EXDATE;TZID=Europe/Berlin:20261224T090000\r\n", berlin.line(listOf("20261224T090000")))
        assertEquals(
            "EXDATE;TZID=Europe/Berlin:20261224T090000,20270701T090000\r\n",
            berlin.line(listOf("20261224T080000Z", "20270701T070000Z", "20261224T090000"))
        )
        assertEquals("EXDATE:20261224T090000Z\r\n", utc.line(listOf("20261224T090000", "20261224T090000Z")))
    }

    @Test
    fun `a lone date left in a series that is timed now names no occurrence of it and stays out of the line`() {
        assertEquals("", berlin.line(listOf("20261224")))
        assertEquals("EXDATE;TZID=Europe/Berlin:20261224T010000,20261231T100000\r\n",
            berlin.line(listOf("20261224", berlin.value(at("2026-12-24T00:00:00Z")), "20261231T100000")))
    }

    @Test
    fun `nothing drops out for want of a zone`() {
        // Read as UTC, the local time would pass for the other one.
        assertEquals(listOf("20261224T090000", "20261224T090000Z"), unknown.missing(null, listOf("20261224T090000", "20261224T090000Z")))
        assertEquals("EXDATE;TZID=Made/Up_Zone:20261224T090000,20261224T090000Z\r\n", unknown.line(listOf("20261224T090000Z", "20261224T090000")))
        // Nor a value that is no date: Proton judges it, as before.
        assertEquals(listOf("nonsense"), berlin.missing(null, listOf("nonsense", "nonsense")))
    }

    @Test
    fun `in the hour a clock change repeats or skips, the wall time names the occurrence`() {
        // 02:30 occurs twice on 2026-10-25, at 00:30Z and 01:30Z; a series has one occurrence there.
        assertEquals(emptyList<String>(), berlin.missing("20261025T003000Z", listOf("20261025T023000")))
        assertEquals("EXDATE;TZID=Europe/Berlin:20261025T023000\r\n", berlin.line(listOf("20261025T003000Z", "20261025T013000Z")))
        // 02:30 does not occur on 2026-03-29: the phone has the occurrence at 03:30. Proton's own text stands.
        assertEquals("EXDATE;TZID=Europe/Berlin:20260329T023000\r\n", berlin.line(listOf("20260329T023000", berlin.value(at("2026-03-29T01:30:00Z")))))
    }

    // ---- What the download writes ----

    private fun download(vararg lines: String) = DownloadTimes.compute(
        RawEventTimes.scan((listOf("BEGIN:VEVENT", "UID:t") + lines + "END:VEVENT").joinToString("\r\n"))!!,
        ZoneRulesLookup.PHONE, java.time.ZoneId.of("Europe/Berlin")
    )

    @Test
    fun `Proton's copy gives the column each occurrence once, in Proton's text`() {
        val start = arrayOf("DTSTART;TZID=Europe/Berlin:20261203T100000", "DTEND;TZID=Europe/Berlin:20261203T110000", "RRULE:FREQ=WEEKLY")
        assertEquals("20261224T100000", download(*start, "EXDATE;TZID=Europe/Berlin:20261224T100000", "EXDATE:20261224T090000Z").exdateColumn)
        assertEquals("20261224T090000Z", download(*start, "EXDATE:20261224T090000Z", "EXDATE;TZID=Europe/Berlin:20261224T100000").exdateColumn)
    }

    @Test
    fun `a date in another zone than its series' is kept as the time it names, not as a local time of the series`() {
        // The column has no place for the TZID: its text alone said 04:00 in Berlin, and the next edit sent that.
        val t = download(
            "DTSTART;TZID=Europe/Berlin:20261203T100000", "DTEND;TZID=Europe/Berlin:20261203T110000", "RRULE:FREQ=WEEKLY",
            "EXDATE;TZID=America/New_York:20261224T040000"
        )
        assertEquals(listOf(at("2026-12-24T09:00:00Z")), t.exdateInstants)
        assertEquals("20261224T090000Z", t.exdateColumn)
        assertEquals("EXDATE;TZID=Europe/Berlin:20261224T100000\r\n", berlin.line(GuestExclusions.values(t.exdateColumn)))
    }

    // ---- Lines ----

    @Test
    fun `the dates of two copies are compared by their occurrences`() {
        val proton = SeriesExdates.occurrencesOf(listOf("EXDATE:20261224T090000Z", "SUMMARY:x", "EXDATE;VALUE=DATE:20261231"))
        assertEquals(proton, SeriesExdates.occurrencesOf(listOf("EXDATE;TZID=Europe/Berlin:20261224T100000", "EXDATE;VALUE=DATE:20261231")))
    }

    @Test
    fun `a guest's deletion adds no date the series' card holds in UTC`() {
        val card = "BEGIN:VEVENT\r\nDTSTART;TZID=Europe/Berlin:20261203T100000\r\nEXDATE:20261224T090000Z\r\nEND:VEVENT"
        val sent = GuestExclusions.attendeeCard("PRODID:x", "u", card, null, at("2026-12-24T09:00:00Z"), "20261219T120000Z")!!
        assertEquals(1, Regex("EXDATE").findAll(sent).count())
        assertTrue(sent, GuestExclusions.attendeeCard("PRODID:x", "u", card, null, at("2026-12-31T09:00:00Z"), "20261219T120000Z")!!
            .contains("EXDATE;TZID=Europe/Berlin:20261231T100000\r\n"))
    }

    /** No place of the app compares or merges excluded dates by their text any more. */
    @Test
    fun `the upload, its write-back and its emails ask for the occurrence`() {
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        for (use in listOf(
            "val exdateStr = seriesExdates.line(GuestExclusions.values(held) + extraExdates.orEmpty())",
            "val newExdates = seriesExdates.missing(held, extraExdates.orEmpty())",
            "withDates(row, exdates)?.also {", "{ row -> withDates(row, added) }",
        )) assertTrue(use, adapter.contains(use))
        assertTrue(!Regex("exdate[a-zA-Z]*[?!.]*\\.split\\(", RegexOption.IGNORE_CASE).containsMatchIn(adapter))
    }
}
