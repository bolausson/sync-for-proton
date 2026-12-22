package me.proton.sync.calendar

import me.proton.sync.crypto.CalendarDecryptor
import net.fortuna.ical4j.data.CalendarBuilder
import net.fortuna.ical4j.model.component.VEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.StringReader
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Every download-side time column, computed with java.time from the raw text (DownloadTimes), never from
 * ical4j's VTIMEZONE arithmetic. Expectations for zones are computed in the test from the JVM's own tzdb,
 * which plays the phone's data. The ON test with Vancouver below also pins the stale phone's -08 for
 * December 2026, so it is skipped on a JVM whose tzdb has 2026d or later (StalePhoneJvm; JetBrains JDK
 * 21.0.10 has 2025b).
 */
class DownloadTimesTest {

    @Before
    fun relaxLikeTheApp() {
        System.setProperty("ical4j.parsing.relaxed", "true")
        System.setProperty("ical4j.unfolding.relaxed", "true")
        System.setProperty("ical4j.compatibility.outlook", "true")
    }

    private fun ics(vararg lines: String) =
        (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "BEGIN:VEVENT", "UID:t") + lines + listOf("END:VEVENT", "END:VCALENDAR"))
            .joinToString("\r\n")

    private fun compute(
        vararg lines: String,
        device: String = "Europe/Berlin",
        rules: ZoneRulesLookup = ZoneRulesLookup.PHONE
    ): EventTimeColumns = DownloadTimes.compute(RawEventTimes.scan(ics(*lines))!!, rules, ZoneId.of(device))

    private fun at(local: String, zone: String): Long =
        LocalDateTime.parse(local, IcalTimeValues.LOCAL_FORMAT).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()

    private fun utc(iso: String) = Instant.parse(iso).toEpochMilli()

    private fun unevaluable(vararg lines: String) {
        try {
            compute(*lines)
            fail("expected Unevaluable for ${lines.toList()}")
        } catch (_: DownloadTimes.Unevaluable) {
        }
    }

    // ---- (a) the raw text, as the sync has it ----

    private fun merged(vararg parts: String) = CalendarDecryptor.mergeParts(parts.toList(), "uid-1")

    private fun part(vararg lines: String) =
        (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Proton AG//WebCalendar 5.0.40//EN", "BEGIN:VEVENT", "UID:uid-1") +
            lines + listOf("END:VEVENT", "END:VCALENDAR")).joinToString("\r\n")

    private fun parsedEvent(ics: String): VEvent =
        CalendarBuilder().build(StringReader(ics)).getComponents<VEvent>("VEVENT").first()

    @Test
    fun `the text the decryptor merges is read whole - folded EXDATE, LF line ends, first DTSTART`() {
        val exdates = (1..12).joinToString(",") { "202611%02dT100000".format(it + 10) }
        val text = merged(
            part("DTSTART;TZID=Europe/Berlin:20261101T100000", "DTEND;TZID=Europe/Berlin:20261101T110000",
                "RRULE:FREQ=DAILY;COUNT=30", "EXDATE;TZID=Europe/Berlin:$exdates", "SEQUENCE:0"),
            part("DTSTART;TZID=America/New_York:20261101T100000", "EXDATE;TZID=Europe/Berlin:$exdates", "SUMMARY:x")
        )
        assertTrue("mergeParts folds the long EXDATE line", text.contains("\r\n "))
        assertFalse("and ends lines with LF", text.contains("\r\nEND:VEVENT"))
        val raw = RawEventTimes.scan(text)!!
        assertEquals("the first DTSTART, as ical4j's getProperty", "Europe/Berlin", raw.dtStart!!.param("TZID"))
        assertEquals(2, raw.exdates.size)
        assertTrue(DownloadTimes.agreesWithIcal4j(raw, parsedEvent(text)))
        val t = DownloadTimes.compute(raw, ZoneRulesLookup.PHONE, ZoneId.of("UTC"))
        assertEquals(exdates, t.exdateColumn)          // de-duplicated across the parts, in order
        assertEquals(12, t.exdateInstants.size)
        assertEquals(at("20261111T100000", "Europe/Berlin"), t.exdateInstants.first())
    }

    @Test
    fun `CRLF text, a quoted TZID and nested blocks - only the event's own properties count`() {
        val text = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0",
            "BEGIN:VTIMEZONE", "TZID:Fake/Zone", "BEGIN:STANDARD", "DTSTART:19700101T000000",
            "TZOFFSETFROM:+0000", "TZOFFSETTO:+0000", "END:STANDARD", "END:VTIMEZONE",
            "BEGIN:VEVENT", "UID:x",
            "BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:-PT15M", "DTSTART:19990101T000000Z", "END:VALARM",
            "DTSTART;TZID=\"America/New_York\":20261115T100000",
            "END:VEVENT", "END:VCALENDAR"
        ).joinToString("\r\n")
        val raw = RawEventTimes.scan(text)!!
        assertEquals("20261115T100000", raw.dtStart!!.value)
        val t = DownloadTimes.compute(raw, ZoneRulesLookup.PHONE, ZoneId.of("UTC"))
        assertEquals(utc("2026-11-15T15:00:00Z"), t.dtStart)
        assertEquals("America/New_York", t.eventTimezone)
    }

    @Test
    fun `the external-calendar fallback text is read like any other`() {
        val text = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:u\r\nDTSTAMP:20261004T000000Z\r\n" +
            "DTSTART:20261115T100000Z\r\nDTEND:20261115T110000Z\r\nSUMMARY:(External event)\r\nEND:VEVENT\r\nEND:VCALENDAR"
        val t = DownloadTimes.compute(RawEventTimes.scan(text)!!, ZoneRulesLookup.PHONE, ZoneId.of("UTC"))
        assertEquals(utc("2026-11-15T10:00:00Z"), t.dtStart)
        assertEquals(utc("2026-11-15T11:00:00Z"), t.dtEnd)
        assertNull(RawEventTimes.scan("BEGIN:VCALENDAR\r\nEND:VCALENDAR"))
    }

    @Test
    fun `agreesWithIcal4j sees what ical4j parsed, property by property`() {
        val text = ics("DTSTART;TZID=Europe/Berlin:20261115T100000", "DURATION:PT1H", "RRULE:FREQ=WEEKLY",
            "EXDATE;TZID=Europe/Berlin:20261122T100000", "EXDATE:20261129T090000Z", "RDATE:20261201T090000Z")
        val raw = RawEventTimes.scan(text)!!
        assertTrue(DownloadTimes.agreesWithIcal4j(raw, parsedEvent(text)))
        // A scan that missed a property (as a mis-unfolded line would) is caught.
        val partial = RawEventTimes(raw.dtStart, null, null, null, null, raw.exdates.take(1), true)
        assertFalse(DownloadTimes.agreesWithIcal4j(partial, parsedEvent(text)))
    }

    // ---- (b) the semantics kept from before ----

    @Test
    fun `all-day is the date's UTC midnight whatever the phone's zone`() {
        for (device in listOf("UTC", "Europe/Berlin", "America/New_York", "Pacific/Midway", "Pacific/Kiritimati")) {
            val t = compute("DTSTART;VALUE=DATE:20260315", device = device)
            assertEquals(device, utc("2026-03-15T00:00:00Z"), t.dtStart)
            assertEquals("UTC", t.eventTimezone)
            assertTrue(t.allDay)
            assertEquals(device, utc("2026-03-16T00:00:00Z"), t.dtEnd)   // no DTEND: one day
            assertEquals("UTC", t.endTimezone)
        }
    }

    @Test
    fun `UTC, TZID plus Z, TZID=UTC and floating`() {
        assertEquals(utc("2026-11-15T10:00:00Z"), compute("DTSTART:20261115T100000Z").dtStart)
        assertEquals("UTC", compute("DTSTART:20261115T100000Z").eventTimezone)
        assertEquals(utc("2026-11-15T10:00:00Z"), compute("DTSTART;TZID=Europe/Berlin:20261115T100000Z").dtStart)
        assertEquals("UTC", compute("DTSTART;TZID=Europe/Berlin:20261115T100000Z").eventTimezone)
        val tzUtc = compute("DTSTART;TZID=UTC:20261115T100000")
        assertEquals(utc("2026-11-15T10:00:00Z"), tzUtc.dtStart)
        assertEquals("UTC", tzUtc.eventTimezone)
        // Floating: the phone's zone at sync time, stored with zone UTC.
        val floating = compute("DTSTART:20261115T100000", device = "America/New_York")
        assertEquals(utc("2026-11-15T15:00:00Z"), floating.dtStart)
        assertEquals("UTC", floating.eventTimezone)
    }

    @Test
    fun `zone names - mozilla prefix, quotes, links, fixed offsets`() {
        val mozilla = compute("DTSTART;TZID=/mozilla.org/20050126_1/Europe/Berlin:20261115T100000")
        assertEquals(utc("2026-11-15T09:00:00Z"), mozilla.dtStart)
        assertEquals("Europe/Berlin", mozilla.eventTimezone)
        assertEquals(at("20260715T100000", "America/Los_Angeles"), compute("DTSTART;TZID=US/Pacific:20260715T100000").dtStart)
        assertEquals(at("20260715T100000", "Asia/Kolkata"), compute("DTSTART;TZID=Asia/Calcutta:20260715T100000").dtStart)
        // Etc/GMT+5 is five hours BEHIND UTC; never collapsed into UTC (ICalUtils.normalizeTimezone would).
        val gmt5 = compute("DTSTART;TZID=Etc/GMT+5:20261115T100000")
        assertEquals(utc("2026-11-15T15:00:00Z"), gmt5.dtStart)
        assertEquals("Etc/GMT+5", gmt5.eventTimezone)
    }

    @Test
    fun `an unknown zone or an unusual value leaves the event to ical4j`() {
        unevaluable("DTSTART;TZID=Mars/Olympus:20261115T100000")
        unevaluable("DTSTART:20261115")                      // 8 digits without VALUE=DATE
        unevaluable("DTSTART;TZID=Europe/Berlin:20261115T100000", "DURATION:one hour")
        unevaluable("DTSTART;TZID=Europe/Berlin:20261115T100000", "EXDATE;TZID=Mars/Olympus:20261122T100000")
    }

    @Test
    fun `no DTEND - DURATION as exact seconds, else nothing for a timed and one day for an all-day event`() {
        val d = compute("DTSTART;TZID=Europe/Berlin:20261115T100000", "DURATION:PT1H30M")
        assertEquals(d.dtStart!! + 5_400_000, d.dtEnd)
        assertEquals("Europe/Berlin", d.endTimezone)
        // P1D across Berlin's clock change is 24 hours, not one calendar day (ical4j adds it to an instant).
        val p1d = compute("DTSTART;TZID=Europe/Berlin:20261024T100000", "DURATION:P1D")
        assertEquals(utc("2026-10-24T08:00:00Z"), p1d.dtStart)
        assertEquals(utc("2026-10-25T08:00:00Z"), p1d.dtEnd)
        val zero = compute("DTSTART;TZID=Europe/Berlin:20261115T100000")
        assertEquals(zero.dtStart, zero.dtEnd)
        assertNull(zero.duration)
    }

    @Test
    fun `a series stores DURATION instead of DTEND, from the instants`() {
        assertEquals("P0S", compute("DTSTART;TZID=Europe/Berlin:20261115T100000", "RRULE:FREQ=DAILY").duration)
        val allDay = compute("DTSTART;VALUE=DATE:20261115", "RRULE:FREQ=YEARLY")
        assertEquals("P86400S", allDay.duration)
        assertNull(allDay.dtEnd)
        assertNull(allDay.endTimezone)
        // Across the fall-back night 01:00 CEST to 04:00 CET is four hours.
        val acrossDst = compute("DTSTART;TZID=Europe/Berlin:20261025T010000", "DTEND;TZID=Europe/Berlin:20261025T040000", "RRULE:FREQ=WEEKLY")
        assertEquals("P14400S", acrossDst.duration)
        assertNull(acrossDst.dtEnd)
    }

    @Test
    fun `a series written as DTSTART plus DURATION stores that DURATION and no DTEND (B-016)`() {
        // Until 2.2.10 the derived end went in as DTEND with no DURATION column, and Android drops the DTEND of a
        // recurring row a sync adapter writes: the occurrences had no length at all.
        val t = compute("DTSTART;TZID=Europe/Berlin:20261115T100000", "DURATION:PT1H", "RRULE:FREQ=WEEKLY")
        assertEquals("P3600S", t.duration)
        assertNull(t.dtEnd)
        assertNull(t.endTimezone)
        assertEquals(at("20261115T100000", "Europe/Berlin"), t.dtStart)
        // P1D across Berlin's clock change stays 24 hours, as for a one-off event.
        assertEquals("P86400S", compute("DTSTART;TZID=Europe/Berlin:20261024T100000", "DURATION:P1D", "RRULE:FREQ=DAILY").duration)
        assertEquals("P5400S", compute("DTSTART:20261115T100000Z", "DURATION:PT1H30M", "RRULE:FREQ=DAILY;COUNT=3").duration)
        // An all-day one: whole days.
        val allDay = compute("DTSTART;VALUE=DATE:20261115", "DURATION:P3D", "RRULE:FREQ=YEARLY")
        assertEquals("P259200S", allDay.duration)
        assertNull(allDay.dtEnd)
        // A one-off event is as it was: DTEND derived from the DURATION, no DURATION column.
        val oneOff = compute("DTSTART;TZID=Europe/Berlin:20261115T100000", "DURATION:PT1H")
        assertNull(oneOff.duration)
        assertEquals(oneOff.dtStart!! + 3_600_000, oneOff.dtEnd)
    }

    @Test
    fun `an RDATE-only series stores DURATION and no DTEND, from DTEND or DURATION alike (B-016)`() {
        val withEnd = compute("DTSTART;TZID=Europe/Berlin:20261115T100000", "DTEND;TZID=Europe/Berlin:20261115T113000",
            "RDATE;TZID=Europe/Berlin:20261201T100000")
        assertFalse(withEnd.standalone)
        assertEquals("P5400S", withEnd.duration)
        assertNull(withEnd.dtEnd)
        assertNull(withEnd.endTimezone)
        assertEquals("P7200S", compute("DTSTART:20261115T100000Z", "DURATION:PT2H", "RDATE:20261201T100000Z").duration)
        assertEquals("P0S", compute("DTSTART:20261115T100000Z", "RDATE:20261201T100000Z").duration)
        assertEquals("P86400S", compute("DTSTART;VALUE=DATE:20261115", "RDATE;VALUE=DATE:20261201").duration)
        assertEquals("P172800S",
            compute("DTSTART;VALUE=DATE:20261115", "DTEND;VALUE=DATE:20261117", "RDATE;VALUE=DATE:20261201").duration)
    }

    @Test
    fun `a series' length is never negative, and an all-day one lasts whole days and at least one (B-016)`() {
        // Android cannot read "P-3600S": the series would have no occurrences at all. Proton's import makes it 0.
        assertEquals("P0S", compute("DTSTART:20261115T100000Z", "DTEND:20261115T090000Z", "RRULE:FREQ=DAILY").duration)
        assertEquals("P0S", compute("DTSTART:20261115T100000Z", "DURATION:-PT1H", "RRULE:FREQ=DAILY").duration)
        // An all-day DTEND on its DTSTART, which Proton web shows as one day.
        assertEquals("P86400S",
            compute("DTSTART;VALUE=DATE:20261115", "DTEND;VALUE=DATE:20261115", "RRULE:FREQ=WEEKLY").duration)
        // A DURATION of a day or less is one day; a part of a day more is rounded up, as Proton web and AOSP both do.
        assertEquals("P86400S", compute("DTSTART;VALUE=DATE:20261115", "DURATION:PT12H", "RRULE:FREQ=WEEKLY").duration)
        assertEquals("P86400S", compute("DTSTART;VALUE=DATE:20261115", "DURATION:P0D", "RRULE:FREQ=WEEKLY").duration)
        assertEquals("P172800S", compute("DTSTART;VALUE=DATE:20261115", "DURATION:P1DT12H", "RRULE:FREQ=WEEKLY").duration)
        // The rule on its own.
        assertEquals(0L, DownloadTimes.seriesSeconds(false, 10_000L, 5_000L, null))
        assertEquals(3600L, DownloadTimes.seriesSeconds(false, 0L, null, 3600L))
        assertEquals(0L, DownloadTimes.seriesSeconds(false, 0L, null, null))
        assertEquals(86_400L, DownloadTimes.seriesSeconds(true, 0L, null, null))
        assertEquals(86_400L, DownloadTimes.seriesSeconds(true, 0L, 0L, null))
        assertEquals(2 * 86_400L, DownloadTimes.seriesSeconds(true, 0L, null, 86_401L))
        // DTEND wins over DURATION, as in ical4j (a text with both never reaches here: ical4j's getEndDate takes DTEND).
        assertEquals(60L, DownloadTimes.seriesSeconds(false, 0L, 60_000L, 3600L))
    }

    @Test
    fun `DTSTART and DTEND in different zones keep their own zones`() {
        val t = compute("DTSTART;TZID=Europe/Berlin:20261115T100000", "DTEND;TZID=America/New_York:20261115T100000")
        assertEquals("Europe/Berlin", t.eventTimezone)
        assertEquals("America/New_York", t.endTimezone)
        assertEquals(utc("2026-11-15T15:00:00Z"), t.dtEnd)
    }

    @Test
    fun `RECURRENCE-ID with a TZID, Z, a date, and RANGE ignored`() {
        val zoned = compute("RECURRENCE-ID;TZID=Europe/Berlin:20261115T100000", "DTSTART;TZID=Europe/Berlin:20261115T120000")
        assertEquals(utc("2026-11-15T09:00:00Z"), zoned.originalInstanceTime)
        assertFalse(zoned.originalAllDay)
        assertEquals("RECURRENCE-ID;TZID=Europe/Berlin:20261115T100000", zoned.recurrenceIdLine)
        assertEquals(utc("2026-11-15T09:00:00Z"),
            compute("RECURRENCE-ID:20261115T090000Z", "DTSTART:20261115T110000Z").originalInstanceTime)
        val date = compute("RECURRENCE-ID;VALUE=DATE:20261115", "DTSTART;VALUE=DATE:20261116")
        assertEquals(utc("2026-11-15T00:00:00Z"), date.originalInstanceTime)
        assertTrue(date.originalAllDay)
        assertEquals(utc("2026-11-15T09:00:00Z"),
            compute("RECURRENCE-ID;RANGE=THISANDFUTURE;TZID=Europe/Berlin:20261115T100000",
                "DTSTART;TZID=Europe/Berlin:20261115T100000", "RRULE:FREQ=WEEKLY").originalInstanceTime)
    }

    @Test
    fun `EXDATE - every line, own zones, UTC kept, de-duplicated, raw text in the column`() {
        val t = compute(
            "DTSTART;TZID=Europe/Berlin:20261115T100000", "RRULE:FREQ=WEEKLY",
            "EXDATE;TZID=Europe/Berlin:20261122T100000,20261129T100000",
            "EXDATE:20261206T090000Z",
            "EXDATE;TZID=Europe/Berlin:20261122T100000"
        )
        assertEquals(listOf(utc("2026-11-22T09:00:00Z"), utc("2026-11-29T09:00:00Z"), utc("2026-12-06T09:00:00Z")), t.exdateInstants)
        assertEquals("20261122T100000,20261129T100000,20261206T090000Z", t.exdateColumn)
        assertEquals("Europe/Berlin", t.exdateRowTimezone)
    }

    @Test
    fun `EXDATE of an all-day series is the date's UTC midnight`() {
        val t = compute("DTSTART;VALUE=DATE:20261115", "RRULE:FREQ=WEEKLY",
            "EXDATE;VALUE=DATE:20261122", "EXDATE;TZID=Europe/Berlin:20261129T000000", "EXDATE:20261206T000000Z")
        // The DATE-TIME given where a date belongs: the date written in it since 2.2.10 (B-016). Until then its UTC date,
        // and Berlin's midnight is the 28th in UTC: the cancelled row hid the 28th, while Proton web and the provider's own
        // EXDATE column (the text read as UTC) exclude the 29th.
        assertEquals(listOf(utc("2026-11-22T00:00:00Z"), utc("2026-11-29T00:00:00Z"), utc("2026-12-06T00:00:00Z")), t.exdateInstants)
        assertEquals("UTC", t.exdateRowTimezone)
        // A floating one: its own date, whatever the phone's zone.
        for (device in listOf("Europe/Berlin", "America/New_York", "Pacific/Kiritimati")) {
            assertEquals(device, listOf(utc("2026-11-29T00:00:00Z")),
                compute("DTSTART;VALUE=DATE:20261115", "RRULE:FREQ=WEEKLY", "EXDATE:20261129T000000", device = device).exdateInstants)
        }
    }

    @Test
    fun `RDATE - every line, each value as the UTC instant the provider reads, de-duplicated (B-016)`() {
        // Until 2.2.10 the first line's own local text, which the provider reads as UTC (an hour off in Berlin's
        // winter), and the second line was dropped. A series of RDATEs alone lists its own start first (the test below).
        val t = compute("DTSTART;TZID=Europe/Berlin:20261115T100000",
            "RDATE;TZID=Europe/Berlin:20261201T100000,20261208T100000", "RDATE:20261215T090000Z",
            "RDATE;TZID=Europe/Berlin:20261208T100000")
        assertEquals("20261115T090000Z,20261201T090000Z,20261208T090000Z,20261215T090000Z", t.rdateColumn)
        assertFalse("RDATE makes a series", t.standalone)
        // Summer time: two hours. A floating value: the phone's zone.
        assertEquals("20260601T080000Z,20260701T080000Z", compute("DTSTART;TZID=Europe/Berlin:20260601T100000",
            "RDATE;TZID=Europe/Berlin:20260701T100000").rdateColumn)
        assertEquals("20260601T140000Z,20260701T140000Z", compute("DTSTART:20260601T100000", "RDATE:20260701T100000",
            device = "America/New_York").rdateColumn)
        // A PERIOD by its start, in its own zone; its length is the series'.
        val period = compute("DTSTART;TZID=Europe/Berlin:20261115T100000",
            "RDATE;VALUE=PERIOD;TZID=Europe/Berlin:20261201T100000/PT1H,20261202T100000/20261202T120000")
        assertEquals("20261115T090000Z,20261201T090000Z,20261202T090000Z", period.rdateColumn)
        assertEquals("20261115T100000Z,20261201T090000Z",
            compute("DTSTART:20261115T100000Z", "RDATE;VALUE=PERIOD:20261201T090000Z/PT1H").rdateColumn)
        // An all-day series: dates, a date-time given where a date belongs read by the date written in it (the test below).
        assertEquals("20261115,20261201,20261208", compute("DTSTART;VALUE=DATE:20261115",
            "RDATE;VALUE=DATE:20261201,20261208", "RDATE;VALUE=DATE:20261201").rdateColumn)
        assertEquals("20261115,20261201", compute("DTSTART;VALUE=DATE:20261115", "RDATE:20261201T230000Z").rdateColumn)
        // In an overlap the later instant, as the provider expands it (New York, 2026-11-01 01:15).
        assertEquals("20261018T051500Z,20261101T061500Z", compute("DTSTART;TZID=America/New_York:20261018T011500",
            "RDATE;TZID=America/New_York:20261101T011500").rdateColumn)
        // With an RRULE, the extra dates alone: the provider adds DTSTART itself.
        assertEquals("20261201T090000Z", compute("DTSTART;TZID=Europe/Berlin:20261115T100000", "RRULE:FREQ=MONTHLY;COUNT=2",
            "RDATE;TZID=Europe/Berlin:20261201T100000").rdateColumn)
        assertNull(compute("DTSTART:20261115T100000Z", "RRULE:FREQ=DAILY").rdateColumn)
        // A value it cannot read leaves the event to ical4j, as an unreadable EXDATE does.
        unevaluable("DTSTART;TZID=Europe/Berlin:20261115T100000", "RDATE;TZID=Mars/Olympus:20261201T100000")
        unevaluable("DTSTART;TZID=Europe/Berlin:20261115T100000", "RDATE:2026-12-01")
    }

    @Test
    fun `a series of RDATEs alone lists its own start first, which the provider adds only for an RRULE (B-016)`() {
        // AOSP's RecurrenceProcessor.expand adds DTSTART while expanding an RRULE only: without it in the column, the
        // phone showed every RDATE but not the first occurrence, the one Proton's own clients show (they read no RDATE).
        val timed = compute("DTSTART:20261115T100000Z", "DTEND:20261115T110000Z", "RDATE:20261201T100000Z,20261208T100000Z")
        assertEquals("20261115T100000Z,20261201T100000Z,20261208T100000Z", timed.rdateColumn)
        assertEquals(utc("2026-11-15T10:00:00Z"), timed.dtStart)
        assertEquals("P3600S", timed.duration)
        // In the zone's own time, the instant the provider reads, as every other value.
        assertEquals("20261115T090000Z,20261201T090000Z",
            compute("DTSTART;TZID=Europe/Berlin:20261115T100000", "RDATE;TZID=Europe/Berlin:20261201T100000").rdateColumn)
        // An RDATE on the start itself is listed once.
        assertEquals("20261115T100000Z,20261201T100000Z",
            compute("DTSTART:20261115T100000Z", "RDATE:20261115T100000Z,20261201T100000Z").rdateColumn)
        // All-day: its date.
        assertEquals("20261115,20261201", compute("DTSTART;VALUE=DATE:20261115", "RDATE;VALUE=DATE:20261201").rdateColumn)
        // An EXDATE on the start keeps it out as before: the provider removes the exclusions after adding the extra dates,
        // and the cancelled row at the start's instant hides it on Samsung.
        val excluded = compute("DTSTART:20261115T100000Z", "RDATE:20261201T100000Z", "EXDATE:20261115T100000Z")
        assertEquals("20261115T100000Z,20261201T100000Z", excluded.rdateColumn)
        assertEquals(listOf(utc("2026-11-15T10:00:00Z")), excluded.exdateInstants)
        // Neither a one-off event nor an RRULE series gets one.
        assertNull(compute("DTSTART:20261115T100000Z").rdateColumn)
        assertNull(compute("DTSTART:20261115T100000Z", "RRULE:FREQ=WEEKLY").rdateColumn)
        assertEquals("20261201T100000Z", compute("DTSTART:20261115T100000Z", "RRULE:FREQ=WEEKLY", "RDATE:20261201T100000Z").rdateColumn)
    }

    @Test
    fun `a date-time given where an all-day series has dates is the date written in it (B-016)`() {
        // Until 2.2.10 the UTC date of its instant, the day before for a local midnight east of UTC; 2.2.9 wrote the RDATE's
        // own text, which the provider read as that date. Proton web excludes by the written date and time too
        // (WebClients createExdateMap), and the provider reads the EXDATE column's text as UTC: the written date.
        val zoned = compute("DTSTART;VALUE=DATE:20261115", "RDATE;TZID=Europe/Berlin:20261201T000000")
        assertEquals("20261115,20261201", zoned.rdateColumn)
        assertEquals("20261115,20261201",
            compute("DTSTART;VALUE=DATE:20261115", "RDATE:20261201T000000", device = "Europe/Berlin").rdateColumn)
        assertEquals("20261115,20261201", compute("DTSTART;VALUE=DATE:20261115", "RDATE;TZID=Asia/Tokyo:20261201T080000").rdateColumn)
        assertEquals("20261115,20261201", compute("DTSTART;VALUE=DATE:20261115", "RDATE;TZID=America/New_York:20261201T230000").rdateColumn)
        // A UTC value: its UTC date, the date written in it.
        assertEquals("20261115,20261201", compute("DTSTART;VALUE=DATE:20261115", "RDATE:20261201T230000Z").rdateColumn)
        // An all-day end given as a date-time: the date written in it.
        val end = compute("DTSTART;VALUE=DATE:20261115", "DTEND;TZID=Europe/Berlin:20261116T000000")
        assertEquals(utc("2026-11-16T00:00:00Z"), end.dtEnd)
        assertEquals("UTC", end.endTimezone)
        assertEquals("P172800S",
            compute("DTSTART;VALUE=DATE:20261115", "DTEND;TZID=Europe/Berlin:20261117T000000", "RRULE:FREQ=WEEKLY").duration)
        // An unknown zone still leaves the event to ical4j, whatever is kept of the value.
        unevaluable("DTSTART;VALUE=DATE:20261115", "RDATE;TZID=Mars/Olympus:20261201T000000")
        unevaluable("DTSTART;VALUE=DATE:20261115", "EXDATE;TZID=Mars/Olympus:20261201T000000", "RRULE:FREQ=WEEKLY")
    }

    @Test
    fun `the ical4j fallback writes the RDATE column as the download does, its start first for RDATEs alone (B-016)`() {
        val previous = java.util.TimeZone.getDefault()
        try {
            for (device in listOf("Europe/Berlin", "America/New_York", "UTC")) {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(device))
                fun column(vararg lines: String): String? {
                    val v = parsedEvent(ics(*lines))
                    return CalendarMapper.ical4jRdateColumn(v, v.startDate?.date !is net.fortuna.ical4j.model.DateTime)
                }
                assertEquals(device, "20261115T100000Z,20261201T100000Z",
                    column("DTSTART:20261115T100000Z", "DTEND:20261115T110000Z", "RDATE:20261201T100000Z"))
                assertEquals(device, "20261201T100000Z",
                    column("DTSTART:20261115T100000Z", "RRULE:FREQ=WEEKLY", "RDATE:20261201T100000Z"))
                assertEquals(device, "20261115,20261201,20261202",
                    column("DTSTART;VALUE=DATE:20261115", "RDATE;VALUE=DATE:20261201", "RDATE;TZID=Europe/Berlin:20261202T000000"))
                assertNull(device, column("DTSTART:20261115T100000Z"))
            }
        } finally {
            java.util.TimeZone.setDefault(previous)
        }
    }

    @Test
    fun `the scan keeps every RDATE line, and ical4j must have seen as many (B-016)`() {
        val text = ics("DTSTART:20261115T100000Z", "RDATE:20261201T100000Z", "RDATE:20261202T100000Z")
        val raw = RawEventTimes.scan(text)!!
        assertEquals(2, raw.rdates.size)
        assertEquals("20261201T100000Z", raw.rdate!!.value)
        assertTrue(raw.isSeries)
        assertTrue(DownloadTimes.agreesWithIcal4j(raw, parsedEvent(text)))
        val oneLine = RawEventTimes(raw.dtStart, null, null, null, raw.rdate, emptyList(), false)
        assertEquals(listOf(raw.rdate), oneLine.rdates)
        assertFalse(DownloadTimes.agreesWithIcal4j(oneLine, parsedEvent(text)))
    }

    @Test
    fun `a series row in a shape the download no longer writes is recognised (B-016)`() {
        val start = utc("2026-11-15T09:00:00Z")
        val day = utc("2026-11-15T00:00:00Z")
        fun outdated(duration: String?, rdate: String?, allDay: Boolean, rrule: Boolean = true) =
            DownloadTimes.seriesShapeOutdated(duration, rdate, allDay, if (allDay) day else start, rrule)
        // No DURATION: the shape every DURATION and RDATE-only series had before 2.2.10.
        assertTrue(outdated(null, null, false))
        assertTrue(outdated("", null, true))
        // Proton's local RDATE text, and ical4j's PERIOD text.
        assertTrue(outdated("P3600S", "20261201T100000", false))
        assertTrue(outdated("P3600S", "20261201T090000Z/PT1H", false))
        assertTrue(outdated("P1D", "20261201T100000", true))
        // A series of RDATEs alone without its own start among them: the provider showed no occurrence there.
        assertTrue(outdated("P3600S", "20261201T090000Z,20261208T090000Z", false, rrule = false))
        assertTrue(outdated("P86400S", "20261201", true, rrule = false))
        // What 2.2.10 writes, and what another app may write with its zone.
        assertFalse(outdated("P3600S", null, false))
        assertFalse(outdated("P3600S", "20261201T090000Z,20261208T090000Z", false))
        assertFalse(outdated("P1D", "20261201,20261208", true))
        assertFalse(outdated("P3600S", "20261115T090000Z,20261201T090000Z", false, rrule = false))
        assertFalse(outdated("P86400S", "20261115,20261201", true, rrule = false))
        assertFalse(outdated("P3600S", "Europe/Berlin;20261201T100000", false))
        assertFalse(outdated("P3600S", "Europe/Berlin;20261201T100000", false, rrule = false))
        // No start to compare: left as it is.
        assertFalse(DownloadTimes.seriesShapeOutdated("P3600S", "20261201T090000Z", false, null, false))
        // And what compute writes is never outdated.
        for (lines in listOf(
            arrayOf("DTSTART;TZID=Europe/Berlin:20261115T100000", "DURATION:PT1H", "RDATE;TZID=Europe/Berlin:20261201T100000"),
            arrayOf("DTSTART;VALUE=DATE:20261115", "RDATE;VALUE=DATE:20261201", "RRULE:FREQ=WEEKLY"),
            arrayOf("DTSTART;VALUE=DATE:20261115", "RDATE;TZID=Europe/Berlin:20261201T000000"),
            arrayOf("DTSTART:20261115T100000Z", "RDATE;VALUE=PERIOD:20261201T090000Z/PT1H"),
            arrayOf("DTSTART;TZID=America/New_York:20261101T011500", "RDATE;TZID=America/New_York:20261108T011500")
        )) {
            val t = compute(*lines)
            val rrule = lines.any { it.startsWith("RRULE") }
            assertFalse(lines.toList().toString(), DownloadTimes.seriesShapeOutdated(t.duration, t.rdateColumn, t.allDay, t.dtStart, rrule))
        }
    }

    @Test
    fun `a master is an RRULE or an RDATE without a RECURRENCE-ID (B-016)`() {
        assertTrue(DownloadTimes.isSeriesMaster("BEGIN:VEVENT\nUID:u\nRRULE:FREQ=WEEKLY\nEND:VEVENT"))
        assertTrue(DownloadTimes.isSeriesMaster("BEGIN:VEVENT\nRDATE:20261201T100000Z\nEND:VEVENT"))
        assertTrue(DownloadTimes.isSeriesMaster("BEGIN:VEVENT\nRDATE;VALUE=DATE:20261201\nEND:VEVENT"))
        assertFalse(DownloadTimes.isSeriesMaster("BEGIN:VEVENT\nRECURRENCE-ID:20261201T100000Z\nRRULE:FREQ=WEEKLY\nEND:VEVENT"))
        assertFalse(DownloadTimes.isSeriesMaster("BEGIN:VEVENT\nRECURRENCE-ID;VALUE=DATE:20261201\nRDATE;VALUE=DATE:20261202\nEND:VEVENT"))
        assertFalse(DownloadTimes.isSeriesMaster("BEGIN:VEVENT\nDTSTART:20261201T100000Z\nEND:VEVENT"))
        assertFalse(DownloadTimes.isSeriesMaster("BEGIN:VEVENT\nX-RDATE-NOTE:1\nEND:VEVENT"))
    }

    // ---- (c) gaps and overlaps no longer depend on the phone's own zone ----

    @Test
    fun `a time in a gap moves forward, the same on every phone`() {
        for (device in listOf("Europe/Berlin", "America/New_York", "Asia/Kolkata")) {
            assertEquals(device, utc("2026-03-29T01:30:00Z"), compute("DTSTART;TZID=Europe/Berlin:20260329T023000", device = device).dtStart)
        }
        // A time in the PHONE's own gap (Berlin's, on 29 March) is not shifted when it names another zone.
        assertEquals(utc("2026-03-29T06:30:00Z"), compute("DTSTART;TZID=America/New_York:20260329T023000", device = "Europe/Berlin").dtStart)
    }

    @Test
    fun `a one-off time in an overlap takes the earlier offset`() {
        assertEquals(utc("2026-10-25T00:30:00Z"), compute("DTSTART;TZID=Europe/Berlin:20261025T023000").dtStart)
        assertEquals(utc("2026-11-01T05:15:00Z"), compute("DTSTART;TZID=America/New_York:20261101T011500").dtStart)
    }

    @Test
    fun `what the provider expands takes the later offset in an overlap, as its GregorianCalendar and ical4j did`() {
        // New York falls back on 2026-11-01: 01:15 occurs at 05:15Z (EDT) and again at 06:15Z (EST). The provider
        // expands the series to 06:15Z and links exceptions only at that millisecond.
        val series = compute(
            "DTSTART;TZID=America/New_York:20261018T011500", "DTEND;TZID=America/New_York:20261018T021500",
            "RRULE:FREQ=WEEKLY", "EXDATE;TZID=America/New_York:20261101T011500"
        )
        assertEquals(listOf(utc("2026-11-01T06:15:00Z")), series.exdateInstants)
        val override = compute(
            "RECURRENCE-ID;TZID=America/New_York:20261101T011500",
            "DTSTART;TZID=America/New_York:20261101T090000", "DTEND;TZID=America/New_York:20261101T100000"
        )
        assertEquals("the occurrence, as the provider expands it", utc("2026-11-01T06:15:00Z"), override.originalInstanceTime)
        assertEquals("its own start, a one-off time", utc("2026-11-01T14:00:00Z"), override.dtStart)
        // A series starting inside the overlap: the instant the provider expands from, and a length that agrees.
        val starting = compute(
            "DTSTART;TZID=America/New_York:20261101T011500", "DTEND;TZID=America/New_York:20261101T021500", "RRULE:FREQ=WEEKLY"
        )
        assertEquals(utc("2026-11-01T06:15:00Z"), starting.dtStart)
        assertEquals("P3600S", starting.duration)
        // Berlin and Sydney the same way.
        assertEquals(listOf(utc("2026-10-25T01:30:00Z")), compute("DTSTART;TZID=Europe/Berlin:20261011T023000",
            "RRULE:FREQ=WEEKLY", "EXDATE;TZID=Europe/Berlin:20261025T023000").exdateInstants)
        assertEquals(utc("2026-04-04T16:30:00Z"), compute("RECURRENCE-ID;TZID=Australia/Sydney:20260405T023000",
            "DTSTART;TZID=Australia/Sydney:20260405T120000").originalInstanceTime)
        // A gap is read the same way in both scopes: forward.
        assertEquals(listOf(utc("2026-03-29T01:30:00Z")), compute("DTSTART;TZID=Europe/Berlin:20260322T023000",
            "RRULE:FREQ=WEEKLY", "EXDATE;TZID=Europe/Berlin:20260329T023000").exdateInstants)
    }

    // ---- (d) the zones ical4j got wrong, now the phone's own rules ----

    @Test
    fun `the zones ical4j misread or knew outdated now follow the phone's rules exactly`() {
        val cases = listOf(
            "Africa/Cairo" to "20270715T100000",
            "Asia/Almaty" to "20250715T100000",
            "Asia/Qostanay" to "20250715T100000",
            "America/Asuncion" to "20260715T100000",
            "America/Scoresbysund" to "20250715T100000",
            "America/Nuuk" to "20250715T100000",
            "Asia/Gaza" to "20250405T100000",
            "Pacific/Fiji" to "20270115T100000",
            "Australia/Darwin" to "20270115T100000",
            "Pacific/Efate" to "20270115T100000",
            "Australia/Lord_Howe" to "20270122T100000",
            "Antarctica/Troll" to "20270715T100000",
            "Antarctica/Casey" to "20270715T100000",
        )
        for ((zone, local) in cases) {
            val t = compute("DTSTART;TZID=$zone:$local", "DTEND;TZID=$zone:$local", "RECURRENCE-ID;TZID=$zone:$local")
            assertEquals("$zone start", at(local, zone), t.dtStart)
            assertEquals("$zone end", at(local, zone), t.dtEnd)
            assertEquals("$zone occurrence", at(local, zone), t.originalInstanceTime)
            assertEquals(zone, t.eventTimezone)
        }
    }

    @Test
    fun `Gaza - the series and its exclusion a week later agree`() {
        val t = compute("DTSTART;TZID=Asia/Gaza:20250405T100000", "RRULE:FREQ=WEEKLY",
            "EXDATE;TZID=Asia/Gaza:20250412T100000")
        assertEquals(at("20250405T100000", "Asia/Gaza"), t.dtStart)
        assertEquals(listOf(at("20250412T100000", "Asia/Gaza")), t.exdateInstants)
    }

    @Test
    fun `the EXDATE column and the cached RECURRENCE-ID are Proton's own text, never re-formatted`() {
        // Where ical4j misread the zone, its re-formatted value was a different time (Lord Howe 20270121T233000
        // for 20270122T100000). The raw text cannot be wrong that way.
        val t = compute("DTSTART;TZID=Australia/Lord_Howe:20270115T100000", "RRULE:FREQ=WEEKLY",
            "EXDATE;TZID=Australia/Lord_Howe:20270122T100000", "RECURRENCE-ID;TZID=Australia/Lord_Howe:20270115T100000")
        assertEquals("20270122T100000", t.exdateColumn)
        assertEquals("RECURRENCE-ID;TZID=Australia/Lord_Howe:20270115T100000", t.recurrenceIdLine)
        // And the upload's EXDATE line, built from that column, round-trips the line Proton sent.
        assertEquals("EXDATE;TZID=Australia/Lord_Howe:20270122T100000",
            "EXDATE;TZID=Australia/Lord_Howe:" + t.exdateColumn)
    }

    // ---- (f) ON mode: online rules for one-off times only ----

    private fun fixture(tzid: String) = javaClass.getResource("/tzurl/${tzid.replace('/', '_')}.ics")!!.readText()

    private fun onlineSnapshot(phoneVersion: String = "2021a") = RuleSnapshot(
        true,
        OnlineTimeZoneRules(fetch = { fixture(it) }, phoneVersion = { phoneVersion }, phoneRules = { ZoneId.of(it).rules })
    )

    @Test
    fun `ON - a one-off event and an override's own times use the online rules, a series the phone's`() {
        StalePhoneJvm.assume()
        val rules = onlineSnapshot()
        // tzurl 2026d: Vancouver stays at -07 from November 2026. The JVM's older tzdb (the stale phone): -08.
        val oneOff = compute("DTSTART;TZID=America/Vancouver:20261201T100000", "DTEND;TZID=America/Vancouver:20261201T110000", rules = rules)
        assertEquals(utc("2026-12-01T17:00:00Z"), oneOff.dtStart)
        assertEquals(utc("2026-12-01T18:00:00Z"), oneOff.dtEnd)
        assertTrue(oneOff.standalone)

        val series = compute("DTSTART;TZID=America/Vancouver:20261201T100000", "DTEND;TZID=America/Vancouver:20261201T110000",
            "RRULE:FREQ=WEEKLY", "EXDATE;TZID=America/Vancouver:20261208T100000", rules = rules)
        assertEquals(at("20261201T100000", "America/Vancouver"), series.dtStart)
        assertEquals(utc("2026-12-01T18:00:00Z"), series.dtStart)
        assertEquals("P3600S", series.duration)
        assertEquals(listOf(at("20261208T100000", "America/Vancouver")), series.exdateInstants)

        val override = compute("RECURRENCE-ID;TZID=America/Vancouver:20261201T100000",
            "DTSTART;TZID=America/Vancouver:20261201T120000", rules = rules)
        assertEquals("the occurrence it replaces: phone rules", utc("2026-12-01T18:00:00Z"), override.originalInstanceTime)
        assertEquals("its own start: online rules", utc("2026-12-01T19:00:00Z"), override.dtStart)
    }

    @Test
    fun `ON on an up-to-date phone - tzurl is not newer, so the phone's rules`() {
        val t = compute("DTSTART;TZID=America/Vancouver:20261201T100000", rules = onlineSnapshot(phoneVersion = "2026e"))
        assertEquals(at("20261201T100000", "America/Vancouver"), t.dtStart)
    }
}
