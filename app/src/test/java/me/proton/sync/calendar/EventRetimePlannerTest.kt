package me.proton.sync.calendar

import me.proton.sync.calendar.EventRetimePlanner.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The re-time pass's decisions, pure. "Stored" times play what an older version (ical4j's arithmetic) left
 * in the provider; "expected" is what the download writes now. The phone's rules are the JVM's. The pass only
 * ever tags: a dirty row is re-applied once its upload has gone, which sends Proton's own text for every time the
 * user did not touch (UploadTimesTest).
 */
class EventRetimePlannerTest {

    private fun at(local: String, zone: String) =
        LocalDateTime.parse(local, IcalTimeValues.LOCAL_FORMAT).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()

    private val hour = 3_600_000L

    private fun mapping(
        id: String,
        row: Long,
        start: String? = "DTSTART;TZID=Africa/Cairo:20270715T100000",
        end: String? = "DTEND;TZID=Africa/Cairo:20270715T110000",
        uid: String = "uid-$id",
        recurrenceId: String? = null,
        baseline: String? = "fp",
        calendar: String = "cal"
    ) = EventRetimePlanner.Mapping(id, calendar, row, start, end, uid, recurrenceId, baseline)

    private fun row(
        id: Long,
        start: Long?,
        end: Long? = start?.plus(hour),
        duration: String? = null,
        allDay: Boolean = false,
        rrule: String? = null,
        originalSyncId: String? = null,
        originalInstanceTime: Long? = null,
        dirty: Boolean = false,
        deleted: Boolean = false,
        fingerprint: String = "fp"
    ) = EventRetimePlanner.Row(
        id, start, end, duration, allDay, rrule, null, originalSyncId, originalInstanceTime, dirty, deleted,
        listOf("t", null, null, start?.toString(), end?.toString(), duration, if (allDay) "1" else "0", rrule, null, null, "Africa/Cairo", "1", "0"),
        fingerprint
    )

    private fun plan(
        mappings: List<EventRetimePlanner.Mapping>,
        rows: List<EventRetimePlanner.Row>,
        placeholders: Map<String, List<Long>> = emptyMap(),
        held: Set<String> = emptySet(),
        available: Boolean = true
    ) = EventRetimePlanner.plan(mappings, rows.associateBy { it.id }, placeholders, held, ZoneRulesLookup.PHONE,
        available = { _, _, _ -> available }).associateBy { it.mapping.protonEventId }

    private val cairo = at("20270715T100000", "Africa/Cairo")

    @Test
    fun `a row the download would write identically is left alone`() {
        val d = plan(listOf(mapping("a", 1)), listOf(row(1, cairo)))["a"]!!
        assertEquals(Verdict.CONSISTENT, d.verdict)
        assertEquals("Africa/Cairo", d.zone)
    }

    @Test
    fun `a clean row stored with other rules is marked for download, with its delta`() {
        // ical4j's bundled 2022g kept Egypt without summer time: an hour late.
        val d = plan(listOf(mapping("a", 1)), listOf(row(1, cairo + hour)))["a"]!!
        assertEquals(Verdict.TAG, d.verdict)
        assertEquals(60L, d.deltaMinutes)
        assertTrue(d.reason.contains("start"))
    }

    @Test
    fun `a different end alone is a difference too`() {
        val d = plan(listOf(mapping("a", 1)), listOf(row(1, cairo, end = cairo + 2 * hour)))["a"]!!
        assertEquals(Verdict.TAG, d.verdict)
        assertEquals("end", d.reason)
    }

    @Test
    fun `rows that cannot be evaluated are never touched`() {
        val ds = plan(
            listOf(
                mapping("noLine", 1, start = null),
                mapping("unknownZone", 2, start = "DTSTART;TZID=Mars/Olympus:20270715T100000"),
                mapping("garbled", 3, start = "DTSTART;TZID=Africa/Cairo:2027-07-15")
            ),
            listOf(row(1, 0L), row(2, 0L), row(3, 0L))
        )
        for (id in listOf("noLine", "unknownZone", "garbled")) assertEquals(id, Verdict.UNEVALUABLE, ds[id]!!.verdict)
    }

    @Test
    fun `all-day, UTC and floating rows need no zone rules`() {
        val ds = plan(
            listOf(
                mapping("allDay", 1, start = "DTSTART;VALUE=DATE:20270715", end = null),
                mapping("utc", 2, start = "DTSTART:20270715T100000Z", end = null),
                mapping("tzUtc", 3, start = "DTSTART;TZID=UTC:20270715T100000", end = null),
                mapping("floating", 4, start = "DTSTART:20270715T100000", end = null),
                mapping("allDayRow", 5)
            ),
            listOf(row(1, 0L, allDay = true), row(2, 1L), row(3, 2L), row(4, 3L), row(5, 4L, allDay = true))
        )
        for (id in listOf("allDay", "utc", "tzUtc", "floating", "allDayRow")) assertEquals(id, Verdict.RULE_FREE, ds[id]!!.verdict)
    }

    @Test
    fun `gone, held and kept-mine events are left alone`() {
        val ds = plan(
            listOf(mapping("gone", 1), mapping("deleted", 2), mapping("held", 3)),
            listOf(row(2, cairo + hour, deleted = true), row(3, cairo + hour, dirty = true, fingerprint = "other")),
            held = setOf("held")
        )
        assertEquals(Verdict.GONE, ds["gone"]!!.verdict)
        assertEquals(Verdict.GONE, ds["deleted"]!!.verdict)
        assertEquals(Verdict.HELD, ds["held"]!!.verdict)
    }

    @Test
    fun `a clean row that differs from the last agreed state is not reverted by a download`() {
        val d = plan(listOf(mapping("a", 1)), listOf(row(1, cairo + hour, fingerprint = "edited")))["a"]!!
        assertEquals(Verdict.LEAVE_LOCAL_CHANGE, d.verdict)
        // No baseline at all is no evidence of a local change: marked.
        assertEquals(Verdict.TAG, plan(listOf(mapping("b", 2, baseline = null)), listOf(row(2, cairo + hour)))["b"]!!.verdict)
    }

    @Test
    fun `a dirty row is only marked, whatever its change - the pass writes nothing to the phone`() {
        // Its upload sends Proton's own text for the untouched times (UploadTimes), then the download re-applies it.
        val ds = plan(
            listOf(mapping("personal", 1), mapping("edited", 2), mapping("noBaseline", 3, baseline = null)),
            listOf(
                row(1, cairo + hour, dirty = true),
                row(2, cairo + hour, dirty = true, fingerprint = "edited"),
                row(3, cairo + hour, dirty = true)
            )
        )
        for (id in listOf("personal", "edited", "noBaseline")) {
            assertEquals(id, Verdict.TAG_DIRTY, ds[id]!!.verdict)
            assertTrue(id, ds[id]!!.tags)
        }
    }

    @Test
    fun `a series compares its duration, and pulls in its overrides when flagged`() {
        val series = mapping("series", 1, start = "DTSTART;TZID=Africa/Cairo:20270715T100000",
            end = "DTEND;TZID=Africa/Cairo:20270715T113000", uid = "u")
        val override = mapping("override", 2, start = "DTSTART;TZID=Africa/Cairo:20270722T120000", end = null, uid = "u",
            recurrenceId = "RECURRENCE-ID;TZID=Africa/Cairo:20270722T100000")
        val unrelated = mapping("unrelated", 3)
        val ds = plan(
            listOf(series, override, unrelated),
            listOf(
                row(1, cairo + hour, end = null, duration = "P5400S", rrule = "FREQ=WEEKLY"),
                row(2, at("20270722T120000", "Africa/Cairo"), end = at("20270722T120000", "Africa/Cairo"),
                    originalSyncId = "series", originalInstanceTime = at("20270722T100000", "Africa/Cairo")),
                row(3, cairo)
            )
        )
        assertEquals(Verdict.TAG, ds["series"]!!.verdict)
        assertEquals("override of a series being re-timed", ds["override"]!!.reason)
        assertEquals(Verdict.TAG, ds["override"]!!.verdict)
        assertEquals(Verdict.CONSISTENT, ds["unrelated"]!!.verdict)
        // The duration alone.
        val d = plan(listOf(series), listOf(row(1, cairo, end = null, duration = "P3600S", rrule = "FREQ=WEEKLY")))["series"]!!
        assertEquals(Verdict.TAG, d.verdict)
        assertEquals("duration", d.reason)
    }

    /** A series row with an RDATE column (the helper above writes none), of RDATEs alone unless [rrule] is given. */
    private fun rdateRow(id: Long, start: Long, duration: String?, rdate: String?, allDay: Boolean = false, dirty: Boolean = false,
                         fingerprint: String = "fp", rrule: String? = null) = EventRetimePlanner.Row(
        id, start, null, duration, allDay, rrule, rdate, null, null, dirty, false,
        listOf("t", null, null, start.toString(), null, duration, if (allDay) "1" else "0", rrule, rdate, null, "Africa/Cairo", "1", "0"),
        fingerprint
    )

    @Test
    fun `a series in a shape the download no longer writes is downloaded again, cached lines or not (B-016)`() {
        // Subscribed calendars, where DURATION and RDATE series come from, cache no lines: judged from the row alone.
        val subscribed = mapping("sub", 1, start = null, end = null)
        val noDuration = plan(listOf(subscribed), listOf(row(1, cairo, end = null, duration = null, rrule = "FREQ=WEEKLY")))["sub"]!!
        assertEquals(Verdict.TAG, noDuration.verdict)
        assertEquals("series shape", noDuration.reason)
        // Proton's local RDATE text, which the provider read as UTC.
        val localRdate = plan(listOf(subscribed), listOf(rdateRow(1, cairo, "P3600S", "20270801T100000")))["sub"]!!
        assertEquals(Verdict.TAG, localRdate.verdict)
        assertEquals("series shape", localRdate.reason)
        // An RDATE-only series stored without a DURATION; an unsent edit waits for its upload, one the upload gave up on
        // is kept.
        assertEquals(Verdict.TAG, plan(listOf(subscribed), listOf(rdateRow(1, cairo, null, "20270801T070000Z")))["sub"]!!.verdict)
        assertEquals(Verdict.TAG_DIRTY,
            plan(listOf(subscribed), listOf(rdateRow(1, cairo, null, "20270801T070000Z", dirty = true)))["sub"]!!.verdict)
        assertEquals(Verdict.LEAVE_LOCAL_CHANGE,
            plan(listOf(subscribed), listOf(rdateRow(1, cairo, null, "20270801T070000Z", fingerprint = "edited")))["sub"]!!.verdict)
        // What 2.2.10 writes is left alone: a DURATION and UTC instants, or dates for an all-day series, and a series of
        // RDATEs alone its own start first.
        assertEquals(Verdict.UNEVALUABLE,
            plan(listOf(subscribed), listOf(rdateRow(1, cairo, "P3600S", "20270715T070000Z,20270801T070000Z")))["sub"]!!.verdict)
        assertEquals(Verdict.UNEVALUABLE,
            plan(listOf(subscribed), listOf(rdateRow(1, cairo, "P1D", "20270715,20270801", allDay = true)))["sub"]!!.verdict)
        assertEquals(Verdict.UNEVALUABLE,
            plan(listOf(subscribed), listOf(rdateRow(1, cairo, "P3600S", "20270801T070000Z", rrule = "FREQ=WEEKLY")))["sub"]!!.verdict)
        // Of RDATEs alone without its start among them: the provider showed no occurrence at the start.
        val noStart = plan(listOf(subscribed), listOf(rdateRow(1, cairo, "P3600S", "20270801T070000Z")))["sub"]!!
        assertEquals(Verdict.TAG, noStart.verdict)
        assertEquals("series shape", noStart.reason)
        // A one-off row never: it carries DTEND, not DURATION.
        assertEquals(Verdict.CONSISTENT, plan(listOf(mapping("a", 1)), listOf(row(1, cairo)))["a"]!!.verdict)
        // And a flagged series still pulls in its overrides.
        val series = mapping("series", 1, start = null, end = null, uid = "u")
        val override = mapping("override", 2, start = null, end = null, uid = "u", recurrenceId = "RECURRENCE-ID;TZID=Africa/Cairo:20270722T100000")
        val ds = plan(
            listOf(series, override),
            listOf(row(1, cairo, end = null, duration = null, rrule = "FREQ=WEEKLY"),
                row(2, at("20270722T120000", "Africa/Cairo"), originalSyncId = "series", originalInstanceTime = at("20270722T100000", "Africa/Cairo")))
        )
        assertEquals(Verdict.TAG, ds["series"]!!.verdict)
        assertEquals(Verdict.TAG, ds["override"]!!.verdict)
        // The check's log line names them.
        assertTrue(EventRetimePlanner.summary(ds.values.toList()).contains("series shape 1"))
        assertFalse(EventRetimePlanner.summary(listOf(plan(listOf(mapping("a", 1)), listOf(row(1, cairo)))["a"]!!)).contains("series shape"))
    }

    @Test
    fun `the algorithm version is v2, so every phone checks its stored series once for the old shapes (B-016)`() {
        assertEquals("v2", TimeZoneRuleSource.ALGORITHM_VERSION)
        // A phone checked under v1 runs the pass again.
        assertTrue(RetimeState.shouldRun("v1|off|2025b", "v2|off|2025b", "p1"))
    }

    @Test
    fun `a series whose DTEND is before its DTSTART is stored with no length, and that is what the download writes (B-016)`() {
        val series = mapping("s", 1, end = "DTEND;TZID=Africa/Cairo:20270715T090000")
        assertEquals(Verdict.CONSISTENT, plan(listOf(series), listOf(row(1, cairo, end = null, duration = "P0S", rrule = "FREQ=WEEKLY")))["s"]!!.verdict)
    }

    @Test
    fun `an override's occurrence - Proton's whole line is checked, an older bare local value means downloading it again`() {
        val series = mapping("series", 1, end = null, uid = "u")
        val seriesRow = row(1, cairo, end = null, duration = "P0S", rrule = "FREQ=WEEKLY")
        val occurrence = at("20270722T100000", "Africa/Cairo")
        fun overrideWith(cached: String, storedOccurrence: Long, dirty: Boolean = false) = plan(
            listOf(series, mapping("o", 2, start = "DTSTART;TZID=Africa/Cairo:20270722T120000", end = null, uid = "u", recurrenceId = cached)),
            listOf(seriesRow, row(2, at("20270722T120000", "Africa/Cairo"), end = at("20270722T120000", "Africa/Cairo"),
                originalSyncId = "series", originalInstanceTime = storedOccurrence, dirty = dirty))
        )["o"]!!
        assertEquals(Verdict.CONSISTENT, overrideWith("RECURRENCE-ID;TZID=Africa/Cairo:20270722T100000", occurrence).verdict)
        val wrong = overrideWith("RECURRENCE-ID;TZID=Africa/Cairo:20270722T100000", occurrence + hour)
        assertEquals(Verdict.TAG, wrong.verdict)
        assertEquals("occurrence", wrong.reason)
        // A bare local value is ical4j's own text from before 1.11.5, which in the zones it misread (Vancouver
        // after October 2026, Lord Howe) is the misread instant again: it can neither confirm nor correct the
        // occurrence, so the override is downloaded once more, which stores Proton's line.
        for (stored in listOf(occurrence, occurrence + hour)) {
            val legacy = overrideWith("20270722T100000", stored)
            assertEquals(Verdict.TAG, legacy.verdict)
            assertEquals("legacy occurrence", legacy.reason)
        }
        assertEquals(Verdict.TAG_DIRTY, overrideWith("20270722T100000", occurrence, dirty = true).verdict)
        // A bare UTC value or date is exact, and still checked.
        assertEquals(Verdict.CONSISTENT, overrideWith("20270722T070000Z", occurrence).verdict)
        assertEquals("occurrence", overrideWith("20270722T070000Z", occurrence + hour).reason)
    }

    @Test
    fun `an override whose own start needs no rules still has its occurrence checked`() {
        val series = mapping("series", 1, end = null, uid = "u")
        val seriesRow = row(1, cairo, end = null, duration = "P0S", rrule = "FREQ=WEEKLY")
        val occurrence = at("20270722T100000", "Africa/Cairo")
        fun utcOverride(storedOccurrence: Long) = plan(
            listOf(series, mapping("o", 2, start = "DTSTART:20270722T090000Z", end = null, uid = "u",
                recurrenceId = "RECURRENCE-ID;TZID=Africa/Cairo:20270722T100000")),
            listOf(seriesRow, row(2, Instant.parse("2027-07-22T09:00:00Z").toEpochMilli(), originalSyncId = "series",
                originalInstanceTime = storedOccurrence))
        )["o"]!!
        assertEquals(Verdict.RULE_FREE, utcOverride(occurrence).verdict)
        val unlinked = utcOverride(occurrence + hour)
        assertEquals(Verdict.TAG, unlinked.verdict)
        assertEquals("occurrence", unlinked.reason)
    }

    @Test
    fun `in a fall-back overlap, the series and its override linked at the provider's instant are consistent`() {
        // New York, 2026-11-01: 01:15 occurs at 05:15Z and at 06:15Z. CalendarProvider expands the series with
        // GregorianCalendar, which gives 06:15Z, and links the override only at that millisecond.
        val z = "America/New_York"
        val series = mapping("series", 1, start = "DTSTART;TZID=$z:20261018T011500", end = "DTEND;TZID=$z:20261018T021500", uid = "u")
        val seriesRow = row(1, at("20261018T011500", z), end = null, duration = "P3600S", rrule = "FREQ=WEEKLY")
        fun override(storedOccurrence: Long) = plan(
            listOf(series, mapping("o", 2, start = "DTSTART;TZID=$z:20261101T090000", end = "DTEND;TZID=$z:20261101T100000",
                uid = "u", recurrenceId = "RECURRENCE-ID;TZID=$z:20261101T011500")),
            listOf(seriesRow, row(2, at("20261101T090000", z), originalSyncId = "series", originalInstanceTime = storedOccurrence))
        )
        val linked = override(Instant.parse("2026-11-01T06:15:00Z").toEpochMilli())
        assertEquals(Verdict.CONSISTENT, linked["series"]!!.verdict)
        assertEquals(Verdict.CONSISTENT, linked["o"]!!.verdict)
        val earlier = override(Instant.parse("2026-11-01T05:15:00Z").toEpochMilli())["o"]!!
        assertEquals(Verdict.TAG, earlier.verdict)
        assertEquals("occurrence", earlier.reason)
    }

    @Test
    fun `an end in a zone whose rules cannot be had makes the row unevaluable too`() {
        // A flight from Berlin to Edmonton; this run could not get Edmonton's online rules.
        val flight = mapping("flight", 1, start = "DTSTART;TZID=Europe/Berlin:20261201T100000",
            end = "DTEND;TZID=America/Edmonton:20261201T130000")
        val d = EventRetimePlanner.plan(
            listOf(flight), mapOf(1L to row(1, at("20261201T100000", "Europe/Berlin"), end = at("20261201T130000", "America/Edmonton") + hour)),
            emptyMap(), emptySet(), ZoneRulesLookup.PHONE,
            available = { zone, _, _ -> zone.id != "America/Edmonton" }
        ).single()
        assertEquals(Verdict.UNEVALUABLE, d.verdict)
        assertTrue(d.unavailable)
        assertTrue(d.reason, d.reason.contains("America/Edmonton"))
    }

    @Test
    fun `a flagged series never pulls in an override whose rules are unavailable, nor one with a local change`() {
        val series = mapping("series", 1, end = null, uid = "u")
        val seriesRow = row(1, cairo + hour, end = null, duration = "P0S", rrule = "FREQ=WEEKLY")
        val occurrence = at("20270722T100000", "Africa/Cairo")
        val noRules = mapping("noRules", 2, start = "DTSTART;TZID=America/Edmonton:20270722T120000", end = null, uid = "u",
            recurrenceId = "RECURRENCE-ID;TZID=Africa/Cairo:20270722T100000")
        val edited = mapping("edited", 3, start = "DTSTART;TZID=Africa/Cairo:20270729T120000", end = null, uid = "u",
            recurrenceId = "RECURRENCE-ID;TZID=Africa/Cairo:20270729T100000")
        val ds = EventRetimePlanner.plan(
            listOf(series, noRules, edited),
            listOf(
                seriesRow,
                row(2, at("20270722T120000", "America/Edmonton"), originalSyncId = "series", originalInstanceTime = occurrence),
                row(3, at("20270729T120000", "Africa/Cairo"), originalSyncId = "series",
                    originalInstanceTime = at("20270729T100000", "Africa/Cairo"), fingerprint = "edited")
            ).associateBy { it.id },
            emptyMap(), emptySet(), ZoneRulesLookup.PHONE,
            available = { zone, standalone, _ -> !(standalone && zone.id == "America/Edmonton") }
        ).associateBy { it.mapping.protonEventId }
        assertEquals(Verdict.TAG, ds["series"]!!.verdict)
        assertEquals(Verdict.UNEVALUABLE, ds["noRules"]!!.verdict)
        assertTrue(ds["noRules"]!!.unavailable)
        assertEquals(Verdict.LEAVE_LOCAL_CHANGE, ds["edited"]!!.verdict)
    }

    @Test
    fun `a consistent series with an exclusion off its wall-clock time is marked - the placeholder came from other rules`() {
        val series = mapping("series", 1, end = null)
        val seriesRow = row(1, cairo, end = null, duration = "P0S", rrule = "FREQ=WEEKLY")
        val right = at("20270722T100000", "Africa/Cairo")
        assertEquals(Verdict.CONSISTENT, plan(listOf(series), listOf(seriesRow), placeholders = mapOf("series" to listOf(right)))["series"]!!.verdict)
        val d = plan(listOf(series), listOf(seriesRow), placeholders = mapOf("series" to listOf(right + hour)))["series"]!!
        assertEquals(Verdict.TAG, d.verdict)
        assertEquals("exclusion", d.reason)
        // A rule that sets its own hours is not judged by wall-clock time.
        val byHour = row(1, cairo, end = null, duration = "P0S", rrule = "FREQ=DAILY;BYHOUR=10,14")
        assertEquals(Verdict.CONSISTENT, plan(listOf(series), listOf(byHour), placeholders = mapOf("series" to listOf(right + 4 * hour)))["series"]!!.verdict)
    }

    @Test
    fun `rules that cannot be had right now make a row unevaluable, never compared against a fallback`() {
        val d = plan(listOf(mapping("a", 1)), listOf(row(1, cairo + hour)), available = false)["a"]!!
        assertEquals(Verdict.UNEVALUABLE, d.verdict)
        assertTrue("worth another run", d.unavailable)
        assertTrue(EventRetimePlanner.summary(listOf(d)).contains("rules unavailable for 1"))
        // The other unevaluable rows are not: another run would find the same.
        assertFalse(plan(listOf(mapping("b", 2, start = null)), listOf(row(2, cairo)))["b"]!!.unavailable)
    }

    @Test
    fun `the pure fingerprint is the collision check's - null and empty alike, trimmed, unit-separated`() {
        val sep = 31.toChar()
        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest("a$sep${sep}b$sep".toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, EventConflictGuard.fingerprintOf(listOf("a", null, " b ")))
        assertEquals(EventConflictGuard.fingerprintOf(listOf("a", "", "b")), EventConflictGuard.fingerprintOf(listOf("a", null, "b")))
        assertEquals(13, EventConflictGuard.SHARED_COLUMNS.size)
        assertEquals("dtstart", EventConflictGuard.SHARED_COLUMNS[EventConflictGuard.COLUMN_DTSTART])
        assertEquals("dtend", EventConflictGuard.SHARED_COLUMNS[EventConflictGuard.COLUMN_DTEND])
        assertEquals("duration", EventConflictGuard.SHARED_COLUMNS[EventConflictGuard.COLUMN_DURATION])
        assertEquals("allDay", EventConflictGuard.SHARED_COLUMNS[EventConflictGuard.COLUMN_ALL_DAY])
        assertEquals("rrule", EventConflictGuard.SHARED_COLUMNS[EventConflictGuard.COLUMN_RRULE])
        assertEquals("rdate", EventConflictGuard.SHARED_COLUMNS[EventConflictGuard.COLUMN_RDATE])
        assertEquals("eventTimezone", EventConflictGuard.SHARED_COLUMNS[EventConflictGuard.COLUMN_EVENT_TIMEZONE])
    }

    @Test
    fun `the pass reads a provider row into the planner's row by those columns`() {
        val shared = listOf("t", "d", "l", "1796144400000", null, "P3600S", "1", "FREQ=WEEKLY", "20261201T100000", "x", "Africa/Cairo", "1", "0")
        val r = EventRetimePass.rowOf(7L, shared, "series", 1796144400000L, dirty = true, deleted = false)
        assertEquals(1796144400000L, r.dtStart)
        assertNull(r.dtEnd)
        assertEquals("P3600S", r.duration)
        assertTrue(r.allDay)
        assertEquals("FREQ=WEEKLY", r.rrule)
        assertEquals("20261201T100000", r.rdate)
        assertTrue(r.isSeries && r.dirty && !r.deleted)
        assertEquals("series", r.originalSyncId)
        assertEquals(EventConflictGuard.fingerprintOf(shared), r.fingerprint)
    }

    @Test
    fun `idempotent and bounded - once corrected, a second run finds nothing`() {
        val mappings = (1..50).map { mapping("e$it", it.toLong()) }
        val stale = (1..50).map { row(it.toLong(), cairo + hour) }
        val first = plan(mappings, stale)
        assertEquals(50, first.size)
        assertTrue(first.values.all { it.verdict == Verdict.TAG })
        val corrected = (1..50).map { row(it.toLong(), cairo) }
        assertTrue(plan(mappings, corrected).values.all { it.verdict == Verdict.CONSISTENT })
        val summary = EventRetimePlanner.summary(first.values.toList())
        assertTrue(summary, summary.startsWith("tag 50"))
        assertTrue(summary, summary.contains("Africa/Cairo 50 (+60min x50)"))
    }

    // ---- 2.2.10 (B-036): a series a version before 2.2.10 wrote, which kept what Proton dropped ----------------------------

    /**
     * A series mapping as a version before 2.2.10 left it: no carry-over lines (null on older rows, database version 15).
     * Of this account's own unless [isOrganizer] says otherwise (review finding R13-UPG-1).
     */
    private fun before2210(
        id: String, row: Long, cachedRrule: String? = "FREQ=WEEKLY", known: Boolean = false, baseline: String? = null, isOrganizer: Int? = 1
    ) =
        EventRetimePlanner.Mapping(
            id, "cal", row, "DTSTART;TZID=Africa/Cairo:20270715T100000", "DTEND;TZID=Africa/Cairo:20270715T110000",
            "uid-$id", null, baseline, cachedRrule = cachedRrule, carryOverKnown = known, isOrganizer = isOrganizer
        )

    /** A weekly series row whose times are what the download writes now, with an EXDATE column [exdate]. */
    private fun weekly(id: Long, exdate: String? = null, rrule: String? = "FREQ=WEEKLY", start: Long = cairo, dirty: Boolean = false) =
        EventRetimePass.rowOf(
            id, listOf("t", null, null, start.toString(), null, "P3600S", "0", rrule, null, exdate, "Africa/Cairo", "1", "0"),
            originalSyncId = null, originalInstanceTime = null, dirty = dirty, deleted = false
        )

    private val week = 7 * 24 * hour

    @Test
    fun `a series an older version wrote with exclusions is downloaded once more, without its overrides`() {
        val override = EventRetimePlanner.Mapping(
            "override", "cal", 3, "DTSTART;TZID=Africa/Cairo:20270722T120000", null, "uid-column",
            "RECURRENCE-ID;TZID=Africa/Cairo:20270722T100000", null, carryOverKnown = false
        )
        val ds = plan(
            listOf(before2210("column", 1), before2210("placeholders", 2), override),
            listOf(
                weekly(1, exdate = "20270722T100000"),
                weekly(2),
                row(3, at("20270722T120000", "Africa/Cairo"), originalSyncId = "column",
                    originalInstanceTime = at("20270722T100000", "Africa/Cairo"))
            ),
            // A clean placeholder on the series' own wall-clock time: its times are right, only its exclusions may be stale.
            placeholders = mapOf("placeholders" to listOf(cairo + week))
        )
        for (id in listOf("column", "placeholders")) {
            assertEquals(id, Verdict.TAG, ds[id]!!.verdict)
            assertEquals(id, EventRetimePlanner.STALE_SERIES, ds[id]!!.reason)
        }
        // Its overrides' times are not in question: not pulled in.
        assertEquals(Verdict.CONSISTENT, ds["override"]!!.verdict)
        val summary = EventRetimePlanner.summary(ds.values.toList())
        assertTrue(summary, summary.contains("stale series 2"))
        // Not counted under the zones: those name times the pass corrects.
        assertFalse(summary, summary.contains("zones:"))
    }

    @Test
    fun `a series whose rule Proton's last copy did not have is downloaded once more`() {
        // 2.2.9 kept the RRULE of a series Proton made a single event: the phone repeated it ever since.
        val d = plan(listOf(before2210("single", 1, cachedRrule = null)), listOf(weekly(1)))["single"]!!
        assertEquals(Verdict.TAG, d.verdict)
        assertEquals(EventRetimePlanner.STALE_SERIES, d.reason)
        // A rule Proton has, and nothing excluded: nothing to fear.
        assertEquals(Verdict.CONSISTENT, plan(listOf(before2210("series", 1)), listOf(weekly(1)))["series"]!!.verdict)
    }

    @Test
    fun `rows written since the fix and single events are left alone`() {
        val ds = plan(
            listOf(
                before2210("known", 1, cachedRrule = null, known = true),
                before2210("single", 3, cachedRrule = null)
            ),
            listOf(weekly(1, exdate = "20270722T100000"), row(3, cairo))
        )
        assertEquals(Verdict.CONSISTENT, ds["known"]!!.verdict)
        assertEquals(Verdict.CONSISTENT, ds["single"]!!.verdict)
        // And once downloaded by 2.2.10 its carry-over lines are known: the next run finds nothing (idempotent).
        assertFalse(EventRetimePlanner.staleSeries(before2210("column", 1, known = true), weekly(1, exdate = "x"), null))
    }

    /**
     * A subscribed calendar's mapping: its iCal comes in clear cards, so no signed start or end line is cached. Proton's
     * IsOrganizer is 1 on a feed's events (measured: 312 of 312 and 6 of 6), which every download records.
     */
    private fun subscribed(id: String, row: Long, cachedRrule: String?, known: Boolean = false) =
        EventRetimePlanner.Mapping(id, "feed", row, null, null, "uid-$id", null, null, cachedRrule = cachedRrule, carryOverKnown = known, isOrganizer = 1)

    @Test
    fun `a subscribed calendar's series an older version wrote is downloaded once more too`() {
        // 2.2.10 review finding CTS-2: feeds are where exclusions and rules are dropped, and their events cache no signed
        // start line, which kept every one of them from the heal; their times stay unevaluable, which leaves them to it.
        val ds = plan(
            listOf(subscribed("excludes", 1, "FREQ=WEEKLY"), subscribed("madeSingle", 2, cachedRrule = null), subscribed("plain", 3, "FREQ=WEEKLY")),
            listOf(weekly(1, exdate = "20270722T100000"), weekly(2), weekly(3))
        )
        for (id in listOf("excludes", "madeSingle")) {
            assertEquals(id, Verdict.TAG, ds[id]!!.verdict)
            assertEquals(id, EventRetimePlanner.STALE_SERIES, ds[id]!!.reason)
        }
        // A rule the feed has, and nothing excluded: nothing to fear.
        assertEquals(Verdict.UNEVALUABLE, ds["plain"]!!.verdict)
        assertEquals("no cached start", ds["plain"]!!.reason)
        // Once downloaded by 2.2.10 its carry-over lines are known, a rebuilt event's too (EventCarryOver.ofDownload records
        // none for it): the next run finds nothing (idempotent).
        val again = plan(listOf(subscribed("excludes", 1, "FREQ=WEEKLY", known = true)), listOf(weekly(1, exdate = "20270722T100000")))
        assertEquals(Verdict.UNEVALUABLE, again["excludes"]!!.verdict)
    }

    @Test
    fun `a copy this account was invited to, or one whose organiser is not known, stays as the older version left it`() {
        // Review finding R13-UPG-1: of an invitation 2.2.9 sent Proton the answer alone, so its row may hold what only the
        // phone has, an occurrence the guest deleted and the guest's own reminders. Written over at the first sync after the
        // update, both were gone for good with nothing changed on Proton. The organiser's own is still healed (B-036).
        val shared = listOf("t", null, null, cairo.toString(), null, "P3600S", "0", "FREQ=WEEKLY", null, "20270722T100000", "Africa/Cairo", "1", "0")
        val atBaseline = EventConflictGuard.fingerprintOf(shared)
        val ds = plan(
            listOf(
                before2210("guest", 1, baseline = atBaseline, isOrganizer = 0),
                before2210("guestNoBaseline", 2, isOrganizer = 0),
                before2210("guestPlaceholders", 3, isOrganizer = 0),
                before2210("guestMadeSingle", 4, cachedRrule = null, isOrganizer = 0),
                before2210("unknown", 5, baseline = atBaseline, isOrganizer = null),
                before2210("own", 6, baseline = atBaseline),
                before2210("ownPlaceholders", 7)
            ),
            listOf(
                weekly(1, exdate = "20270722T100000"), weekly(2, exdate = "20270722T100000"), weekly(3), weekly(4),
                weekly(5, exdate = "20270722T100000"), weekly(6, exdate = "20270722T100000"), weekly(7)
            ),
            placeholders = mapOf("guestPlaceholders" to listOf(cairo + week), "ownPlaceholders" to listOf(cairo + week))
        )
        for (id in listOf("guest", "guestNoBaseline", "guestPlaceholders", "guestMadeSingle", "unknown")) {
            assertEquals(id, Verdict.CONSISTENT, ds[id]!!.verdict)
        }
        for (id in listOf("own", "ownPlaceholders")) {
            assertEquals(id, Verdict.TAG, ds[id]!!.verdict)
            assertEquals(id, EventRetimePlanner.STALE_SERIES, ds[id]!!.reason)
        }
        // By the rule itself, whatever the row holds.
        assertFalse(EventRetimePlanner.staleSeries(before2210("g", 1, isOrganizer = 0), weekly(1, exdate = "x"), listOf(cairo)))
        assertFalse(EventRetimePlanner.staleSeries(before2210("u", 1, isOrganizer = null), weekly(1, exdate = "x"), listOf(cairo)))
        assertTrue(EventRetimePlanner.staleSeries(before2210("o", 1), weekly(1, exdate = "x"), null))
        // Times that differ are another matter, as before: the pass corrects them for a guest's copy too.
        val late = plan(listOf(before2210("late", 1, isOrganizer = 0)), listOf(weekly(1, exdate = "x", start = cairo + hour)))["late"]!!
        assertEquals(Verdict.TAG, late.verdict)
        assertEquals("start", late.reason)
    }

    @Test
    fun `a stale series keeps the pass's rules for unsent and local edits, and its times decide first`() {
        val shared = listOf("t", null, null, cairo.toString(), null, "P3600S", "0", "FREQ=WEEKLY", null, "20270722T100000", "Africa/Cairo", "1", "0")
        val ds = plan(
            listOf(before2210("dirty", 1), before2210("edited", 2, baseline = "other"), before2210("held", 3),
                before2210("agreed", 4, baseline = EventConflictGuard.fingerprintOf(shared))),
            listOf(weekly(1, exdate = "x", dirty = true), weekly(2, exdate = "x"), weekly(3, exdate = "x"), weekly(4, exdate = "20270722T100000")),
            held = setOf("held")
        )
        assertEquals(Verdict.TAG_DIRTY, ds["dirty"]!!.verdict)
        assertEquals(Verdict.LEAVE_LOCAL_CHANGE, ds["edited"]!!.verdict)
        assertEquals(Verdict.HELD, ds["held"]!!.verdict)
        assertEquals(Verdict.TAG, ds["agreed"]!!.verdict)
        // Times that differ keep their own reason, and the download that re-times the series writes its exclusions too.
        val retimed = plan(listOf(before2210("late", 1)), listOf(weekly(1, exdate = "x", start = cairo + hour)))["late"]!!
        assertEquals(Verdict.TAG, retimed.verdict)
        assertEquals("start", retimed.reason)
        // Rules this run could not have: never downloaded with the fallback.
        val unavailable = plan(listOf(before2210("later", 1)), listOf(weekly(1, exdate = "x")), available = false)["later"]!!
        assertEquals(Verdict.UNEVALUABLE, unavailable.verdict)
        assertTrue(unavailable.unavailable)
    }

    @Test
    fun `the pass hands the planner the rule and whether the carry-over lines are known`() {
        assertEquals("exdate", EventConflictGuard.SHARED_COLUMNS[EventConflictGuard.COLUMN_EXDATE])
        assertEquals("x", weekly(1, exdate = "x").exdate)
        val pass = File("src/main/java/me/proton/sync/calendar/EventRetimePass.kt").readText().replace("\r\n", "\n")
        assertTrue(pass, pass.contains("cachedRrule = e.cachedRrule,"))
        assertTrue(pass, pass.contains("carryOverKnown = e.cachedSignedExtras != null,"))
        assertTrue(pass, pass.contains("isOrganizer = e.cachedIsOrganizer"))
    }

    @Test
    fun `a marked row the download leaves alone is logged for what it is, never as times kept`() {
        // 2.2.10 review finding CTS-3: the mark is also a stale series' (exclusions and rule, not times), so the download's
        // gate says what the pass says.
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")
        val gate = adapter.substringAfter("private fun isRetimeDue(").substringBefore("\n    }\n")
        assertTrue(gate, gate.contains("is not downloaded again: its shared fields differ from the last synced state"))
        assertFalse("the old wording is gone", adapter.contains("keeps its stored times"))
        val pass = File("src/main/java/me/proton/sync/calendar/EventRetimePass.kt").readText().replace("\r\n", "\n")
        assertTrue(pass, pass.contains("is not downloaded again (\${d.reason}): "))
    }
}
