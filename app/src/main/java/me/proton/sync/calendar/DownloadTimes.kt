package me.proton.sync.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The time properties of an event's first VEVENT, read from the text the sync actually parsed.
 *
 * Mirrors what ical4j's getProperty and getProperties return: the FIRST DTSTART, DTEND, DURATION,
 * RECURRENCE-ID and RDATE (a merged Proton event repeats properties across its parts and ical4j takes the
 * first), and EVERY EXDATE. Since 2.2.10 also every RDATE line ([rdates], B-016): the provider expands each of
 * them, so a series written with its first line only lost the occurrences of the others. Only the VEVENT's own
 * properties count: a nested block (VALARM, or a VTIMEZONE a part carried along) is skipped, because its
 * DTSTART lines are rules, not the event's start.
 */
internal class RawEventTimes(
    val dtStart: IcalPropLine?,
    val dtEnd: IcalPropLine?,
    val duration: IcalPropLine?,
    val recurrenceId: IcalPropLine?,
    val rdate: IcalPropLine?,
    val exdates: List<IcalPropLine>,
    val hasRrule: Boolean,
    /** Every RDATE line in order, [rdate] first (2.2.10, B-016). */
    val rdates: List<IcalPropLine> = listOfNotNull(rdate)
) {
    /** A series in Android's sense: the provider expands it (RRULE or RDATE). */
    val isSeries: Boolean get() = hasRrule || rdate != null

    companion object {
        /** RFC 5545 3.1 unfolding, LF or CRLF, as CalendarDecryptor.mergeParts and ical4j's relaxed reader do. */
        private val FOLD = Regex("\r?\n[ \t]")

        /** The first VEVENT's time properties, or null when [ics] has no VEVENT. */
        fun scan(ics: String): RawEventTimes? {
            var inEvent = false
            var found = false
            var nested = 0
            var dtStart: IcalPropLine? = null
            var dtEnd: IcalPropLine? = null
            var duration: IcalPropLine? = null
            var recurrenceId: IcalPropLine? = null
            val rdates = ArrayList<IcalPropLine>()
            var hasRrule = false
            val exdates = ArrayList<IcalPropLine>()
            for (raw in ics.replace(FOLD, "").lines()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val upper = line.uppercase()
                if (upper.startsWith("BEGIN:")) {
                    if (inEvent) nested++
                    else if (!found && upper.substring(6).trim() == "VEVENT") { inEvent = true; found = true }
                    continue
                }
                if (upper.startsWith("END:")) {
                    if (inEvent) {
                        if (nested > 0) nested-- else if (upper.substring(4).trim() == "VEVENT") inEvent = false
                    }
                    continue
                }
                if (!inEvent || nested > 0) continue
                val prop = IcalPropLine.parse(line) ?: continue
                when (prop.name) {
                    "DTSTART" -> if (dtStart == null) dtStart = prop
                    "DTEND" -> if (dtEnd == null) dtEnd = prop
                    "DURATION" -> if (duration == null) duration = prop
                    "RECURRENCE-ID" -> if (recurrenceId == null) recurrenceId = prop
                    "RDATE" -> rdates.add(prop)
                    "EXDATE" -> exdates.add(prop)
                    "RRULE" -> hasRrule = true
                }
            }
            if (!found) return null
            return RawEventTimes(dtStart, dtEnd, duration, recurrenceId, rdates.firstOrNull(), exdates, hasRrule, rdates)
        }
    }
}

/**
 * Every time column the download writes for one event, computed with java.time from the raw text
 * ([DownloadTimes.compute]). CalendarMapper only copies these into ContentValues.
 */
internal data class EventTimeColumns(
    /** Events.DTSTART, null when the event has no DTSTART (never the case for a Proton event). */
    val dtStart: Long?,
    /** Events.EVENT_TIMEZONE, written whenever [dtStart] is. */
    val eventTimezone: String?,
    val allDay: Boolean,
    /** Events.DTEND; null when there is no end at all or for a series, which carries its length as [duration]. */
    val dtEnd: Long?,
    /** Events.EVENT_END_TIMEZONE, with [dtEnd]. */
    val endTimezone: String?,
    /**
     * Events.DURATION: "P<seconds>S" for every series ([DownloadTimes.seriesSeconds]), or the DURATION value of an
     * event without a start.
     */
    val duration: String?,
    /** RECURRENCE-ID as ORIGINAL_INSTANCE_TIME, null without one. */
    val originalInstanceTime: Long?,
    /** RECURRENCE-ID;VALUE=DATE: ORIGINAL_ALL_DAY. */
    val originalAllDay: Boolean,
    /** Events.EXDATE: every EXDATE value as Proton wrote it, de-duplicated, in order, without a TZID. */
    val exdateColumn: String?,
    /**
     * Events.RDATE: every RDATE value as the provider reads it ([DownloadTimes.compute]), de-duplicated, in order, a series
     * of RDATEs alone its own DTSTART first.
     */
    val rdateColumn: String?,
    /** ORIGINAL_INSTANCE_TIME of the cancelled rows a series' EXDATEs become, de-duplicated, in order. */
    val exdateInstants: List<Long>,
    /** EVENT_TIMEZONE of those cancelled rows: the series' own zone, or UTC. */
    val exdateRowTimezone: String,
    /** The RECURRENCE-ID line as Proton sent it, for cached_recurrence_id. */
    val recurrenceIdLine: String?,
    /** True when the start and end were "standalone" (one-off event or override), false for a series. */
    val standalone: Boolean
)

internal object DownloadTimes {

    /** The raw text cannot be read with certainty; the event keeps ical4j's times, as before 1.11.5. */
    class Unevaluable(message: String) : Exception(message)

    private const val DAY_MS = 86_400_000L
    private const val DAY_SECONDS = 86_400L

    /** An RDATE value of a timed series as the provider reads it without a TZID: a UTC instant (2.2.10, B-016). */
    private val UTC_TEXT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    /** An RDATE value of an all-day series: its date, which the provider reads as that day's UTC midnight. */
    private val DAY_TEXT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd").withZone(ZoneOffset.UTC)

    /**
     * Compute every time column of one event from [raw], with today's semantics kept exactly except where
     * they were ical4j's arithmetic:
     *  - VALUE=DATE: all-day, stored as the date's UTC midnight, zone "UTC", whatever the phone's zone;
     *  - a trailing Z: that instant, zone "UTC" (Z wins over a TZID);
     *  - a TZID: the local time under that zone's rules ([rules]), zone = the TZID as the phone knows it;
     *  - no TZID (floating): the local time in [deviceZone] with the phone's rules, zone "UTC";
     *  - no DTEND: DTSTART plus DURATION as exact seconds, else +0 for a timed and +1 day for an all-day
     *    event, in DTSTART's zone (ical4j's getEndDate(true));
     *  - every series (RRULE or RDATE) stores its length as DURATION "P<seconds>S" ([seriesSeconds]) and no DTEND;
     *  - RECURRENCE-ID, EXDATE and RDATE instants always use the phone's rules (the provider expands with them).
     *
     * Every series since 2.2.10 (B-016): before, only an RRULE series whose text had a DTEND and no DURATION
     * property got its DURATION. One written as DTSTART plus DURATION, and every RDATE-only series, kept the
     * derived DTEND and no DURATION, and Android's provider drops DTEND from a recurring row a sync adapter writes
     * (CalendarProvider2.scrubEventData): their occurrences had no length on the phone, or a single day for an
     * all-day series.
     *
     * The RDATE column holds every RDATE line's values since 2.2.10 (B-016), de-duplicated in order: an all-day
     * series' as dates, a timed series' as UTC instants ("...Z") computed with the phone's rules. The provider
     * reads a value without a "TZID;" prefix as UTC (calendarcommon2 RecurrenceSet.parseRecurrenceDates), so
     * Proton's local text, which the column held before, put every such occurrence off by the zone's offset; a
     * line after the first was dropped, and a VALUE=PERIOD line kept ical4j's "start/end" text, whose start the
     * provider reads only where it is a UTC time. A PERIOD is read by its start: Android has no length of its own
     * for one occurrence, which takes the series' DURATION. A series of RDATEs alone lists its DTSTART first, in the
     * same form: the provider adds the DTSTART occurrence only while expanding an RRULE (calendarcommon2
     * RecurrenceProcessor.expand), so without it the phone showed every RDATE but not the first occurrence (RFC 5545
     * counts DTSTART as one), the only one Proton's own clients show, as they read no RDATE (WebClients getIsRecurring).
     * DAVx5 does the same for the same reason (ical4android, Android issue 171292). An EXDATE on DTSTART still removes
     * it: the provider takes the exclusions out after adding the extra dates.
     *
     * A wall time that occurs twice (a fall-back overlap) is read the way its consumer reads it
     * ([LocalTimes.toInstant]): the first occurrence for a one-off event's or an override's own start and end
     * (RFC 5545), the later one for everything CalendarProvider expands itself and matches by the millisecond
     * (a series' start and end, RECURRENCE-ID, EXDATE, RDATE), as its GregorianCalendar does and ical4j did.
     *
     * Throws [Unevaluable] for anything it cannot read with certainty: a value that is not RFC 5545's DATE or
     * DATE-TIME (or a PERIOD's start), a TZID this phone does not know, a multi-valued DTSTART.
     */
    fun compute(
        raw: RawEventTimes,
        rules: ZoneRulesLookup,
        deviceZone: ZoneId,
        resolve: (String) -> ResolvedZone? = { EventZones.resolve(it) }
    ): EventTimeColumns {
        val standalone = !raw.isSeries
        fun instantOf(v: IcalTimeValue, standaloneScope: Boolean): Instant = when (v) {
            is IcalTimeValue.Day -> v.date.atStartOfDay(ZoneOffset.UTC).toInstant()
            is IcalTimeValue.Utc -> v.instant
            is IcalTimeValue.Floating -> LocalTimes.toInstant(v.local, deviceZone.rules, providerExpands = !standaloneScope)
            is IcalTimeValue.Zoned -> {
                val zone = resolve(v.tzid) ?: throw Unevaluable("unknown time zone '${v.tzid}'")
                LocalTimes.toInstant(
                    v.local, rules.rulesFor(zone.zone, standaloneScope, v.local), providerExpands = !standaloneScope
                )
            }
        }
        fun zoneColumn(v: IcalTimeValue): String = when (v) {
            is IcalTimeValue.Zoned -> resolve(v.tzid)?.columnId ?: throw Unevaluable("unknown time zone '${v.tzid}'")
            else -> "UTC"
        }
        fun single(line: IcalPropLine): IcalTimeValue =
            IcalTimeValues.single(line) ?: throw Unevaluable("unreadable ${line.name}")

        val start = raw.dtStart?.let { single(it) }
        val allDay = start is IcalTimeValue.Day
        val startMillis = start?.let { instantOf(it, standalone).toEpochMilli() }
        val startZone = start?.let { if (allDay) "UTC" else zoneColumn(it) }

        val end = raw.dtEnd?.let { single(it) }
        var dtEnd: Long?
        var endZone: String?
        // Proton's DURATION in seconds, only where there is no DTEND (which wins, as in ical4j).
        var durationSeconds: Long? = null
        if (end != null) {
            // Its instant also where only its date is kept: an unknown zone is Unevaluable either way.
            val endInstant = instantOf(end, standalone)
            dtEnd = if (allDay) utcMidnightOf(end) else endInstant.toEpochMilli()
            endZone = if (allDay) "UTC" else zoneColumn(end)
        } else if (start != null) {
            durationSeconds = raw.duration?.let {
                IcalDurations.seconds(it.value) ?: throw Unevaluable("unreadable DURATION")
            }
            val plusSeconds = durationSeconds ?: if (allDay) DAY_SECONDS else 0L
            val derived = startMillis!! + plusSeconds * 1000
            dtEnd = if (allDay) Math.floorDiv(derived, DAY_MS) * DAY_MS else derived
            endZone = startZone
        } else {
            dtEnd = null
            endZone = null
        }

        var duration: String? = null
        if (raw.isSeries && startMillis != null) {
            // Every series, RRULE or RDATE, from DTEND or DURATION alike (2.2.10, B-016).
            duration = "P${seriesSeconds(allDay, startMillis, if (end != null) dtEnd else null, durationSeconds)}S"
            dtEnd = null
            endZone = null
        } else if (start == null && end == null && raw.duration != null) {
            duration = raw.duration.value
        }

        // A DATE value is its UTC midnight (instantOf), as ORIGINAL_ALL_DAY occurrences are stored.
        val rid = raw.recurrenceId?.let { single(it) }
        val originalInstanceTime = rid?.let { instantOf(it, false).toEpochMilli() }

        val exdateInstants = LinkedHashSet<Long>()
        for (line in raw.exdates) {
            val values = IcalTimeValues.parse(line) ?: throw Unevaluable("unreadable EXDATE")
            for (v in values) {
                val instant = instantOf(v, false)
                exdateInstants.add(if (allDay) utcMidnightOf(v) else instant.toEpochMilli())
            }
        }
        val exdateRowTimezone = if (allDay || start == null) "UTC" else zoneColumn(start)

        val exdateColumn = raw.exdates
            .flatMap { it.value.split(',') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.joinToString(",")

        // Every RDATE line, each value as the provider reads it (2.2.10, B-016): see the KDoc. A series of RDATEs alone
        // lists its DTSTART first, without which the provider has no occurrence there (see the KDoc).
        val rdateValues = LinkedHashSet<String>()
        if (!raw.hasRrule && raw.rdates.isNotEmpty() && startMillis != null) rdateValues.add(rdateText(startMillis, allDay))
        for (line in raw.rdates) {
            val values = IcalTimeValues.parse(periodStarts(line)) ?: throw Unevaluable("unreadable RDATE")
            for (v in values) {
                val instant = instantOf(v, false)
                rdateValues.add(rdateText(if (allDay) utcMidnightOf(v) else instant.toEpochMilli(), allDay))
            }
        }
        val rdateColumn = rdateValues.takeIf { it.isNotEmpty() }?.joinToString(",")

        return EventTimeColumns(
            dtStart = startMillis,
            eventTimezone = startZone,
            allDay = allDay,
            dtEnd = dtEnd,
            endTimezone = endZone,
            duration = duration,
            originalInstanceTime = originalInstanceTime,
            originalAllDay = rid is IcalTimeValue.Day,
            exdateColumn = exdateColumn,
            rdateColumn = rdateColumn,
            exdateInstants = exdateInstants.toList(),
            exdateRowTimezone = exdateRowTimezone,
            recurrenceIdLine = raw.recurrenceId?.text,
            standalone = standalone
        )
    }

    /**
     * An all-day event's end, exclusion or extra date as Android stores it: the UTC midnight of the date the value
     * names. A DATE-TIME given where a date belongs names the date written in it since 2.2.10 (B-016): a UTC one its UTC
     * date, one with a TZID or a floating one its own local date. Until then it was the UTC date of its instant, which
     * east of UTC is the day before for a local midnight: "RDATE;TZID=Europe/Berlin:20261201T000000" added Nov 30 to an
     * all-day series, and such an EXDATE's cancelled row hid Nov 30 while Proton web (WebClients createExdateMap, the
     * written date and time) and the provider (the EXDATE column, Proton's text read as UTC) exclude Dec 1.
     */
    private fun utcMidnightOf(v: IcalTimeValue): Long = when (v) {
        is IcalTimeValue.Day -> utcMidnight(v.date)
        is IcalTimeValue.Utc -> Math.floorDiv(v.instant.toEpochMilli(), DAY_MS) * DAY_MS
        is IcalTimeValue.Floating -> utcMidnight(v.local.toLocalDate())
        is IcalTimeValue.Zoned -> utcMidnight(v.local.toLocalDate())
    }

    /** Midnight UTC of [date], Android's representation of an all-day date. */
    fun utcMidnight(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    /**
     * One value of the RDATE column (2.2.10, B-016): an all-day series' date of [millis] (its UTC midnight), else
     * [millis] as a UTC instant, the two forms the provider reads without a zone as the instants they are.
     */
    fun rdateText(millis: Long, allDay: Boolean): String =
        (if (allDay) DAY_TEXT else UTC_TEXT).format(Instant.ofEpochMilli(millis))

    /**
     * The length a series stores as DURATION, in seconds (2.2.10, B-016): DTEND minus DTSTART when the event has a
     * DTEND ([endMillis], an all-day one's UTC midnight), else Proton's DURATION ([durationSeconds]), else nothing for
     * a timed and one day for an all-day event, as for a one-off event.
     *
     * A timed series never gets a negative length: Android cannot read "P-<n>S" (calendarcommon2 Duration.parse
     * stops at the sign after the P), and a series whose DURATION it cannot read has no occurrences at all. Zero is
     * also what Proton's import makes of an end before the start (WebClients icsSurgery/vevent.ts drops such a
     * DTEND). An all-day series lasts whole days, rounded up, and at least one: Proton web shows an all-day event
     * whose DTEND equals its DTSTART, or whose DURATION is a day or less, as one day and rounds a part of a day up
     * (getDtendPropertyFromDuration), and the provider rounds an all-day "P<seconds>S" up to days as well
     * (CalendarProvider2.fixAllDayTime).
     */
    internal fun seriesSeconds(allDay: Boolean, startMillis: Long, endMillis: Long?, durationSeconds: Long?): Long {
        val length = when {
            endMillis != null -> Math.floorDiv(endMillis - startMillis, 1000L)
            durationSeconds != null -> durationSeconds
            else -> if (allDay) DAY_SECONDS else 0L
        }
        if (!allDay) return maxOf(0L, length)
        val days = maxOf(1L, Math.floorDiv(length + DAY_SECONDS - 1, DAY_SECONDS))
        return days * DAY_SECONDS
    }

    /**
     * Whether an event's cleartext (CalendarSyncAdapter.buildMasterIdByUid: its signed and cleartext parts, unfolded) is
     * a series master its single edits link to: an RRULE, or since 2.2.10 an RDATE (B-016), and no RECURRENCE-ID.
     * Before, the single edits of a series of RDATEs alone found no master and were written unlinked, next to the
     * occurrence they replace.
     */
    fun isSeriesMaster(cleartext: String): Boolean =
        cleartext.lineSequence().any { it.startsWith("RRULE:") || it.startsWith("RDATE:") || it.startsWith("RDATE;") } &&
            cleartext.lineSequence().none { it.startsWith("RECURRENCE-ID") }

    /**
     * [line] itself, or for a VALUE=PERIOD line the same line with each period's start alone (2.2.10, B-016): a period
     * is "start/end" or "start/duration" (RFC 5545 3.3.9), and its start is a DATE-TIME of the line's own TZID.
     */
    private fun periodStarts(line: IcalPropLine): IcalPropLine {
        if (line.param("VALUE")?.trim()?.uppercase() != "PERIOD") return line
        val starts = line.value.split(',').map { it.substringBefore('/').trim() }.filter { it.isNotEmpty() }
        val tzid = line.param("TZID")?.let { ";TZID=\"$it\"" } ?: ""
        return IcalPropLine.parse("RDATE$tzid:${starts.joinToString(",")}") ?: line
    }

    /**
     * Whether a series row on the phone has a shape the download no longer writes (2.2.10, B-016), so the re-time
     * pass downloads it again (EventRetimePlanner): no DURATION (a DURATION or an RDATE-only series before 2.2.10,
     * whose DTEND Android dropped), or an RDATE value the provider may read differently from what Proton holds. For a
     * timed series that is every value outside a "TZID;" line that is not a UTC instant (Proton's local text, read as
     * UTC) and every PERIOD (ical4j's "start/end" text); for an all-day series every value that is not a date. A series
     * of RDATEs alone ([hasRrule] false) whose column does not list its own start ([dtStart], as [compute] writes it
     * first) lacks the DTSTART occurrence on the phone. Rows this app wrote since 2.2.10 never match: [compute] writes
     * UTC instants and dates only, and an RDATE-only series' start among them.
     */
    fun seriesShapeOutdated(duration: String?, rdateColumn: String?, allDay: Boolean, dtStart: Long?, hasRrule: Boolean): Boolean {
        if (duration.isNullOrBlank()) return true
        var foreign = false
        val values = HashSet<String>()
        for (line in rdateColumn.orEmpty().split('\n')) {
            // A line with a "TZID;" prefix is read in that zone: another app wrote it, never this one.
            if (line.contains(';')) { foreign = true; continue }
            for (raw in line.split(',')) {
                val v = raw.trim()
                if (v.isEmpty()) continue
                val readAsWritten = if (allDay) v.length == 8 && v.all { it.isDigit() } else v.endsWith("Z") && '/' !in v
                if (!readAsWritten) return true
                values.add(v)
            }
        }
        return !hasRrule && !foreign && values.isNotEmpty() && dtStart != null && rdateText(dtStart, allDay) !in values
    }

    /**
     * Whether the scan saw the same time properties ical4j parsed. A disagreement (a property ical4j's relaxed
     * parser dropped, a folding the scan read differently) means the scan cannot be trusted for this event,
     * which then keeps ical4j's times as before. Cheap, and it turns any scanner bug into the old behaviour
     * instead of a wrong time.
     */
    fun agreesWithIcal4j(raw: RawEventTimes, vEvent: net.fortuna.ical4j.model.component.VEvent): Boolean {
        fun has(name: String) = vEvent.getProperty<net.fortuna.ical4j.model.Property>(name) != null
        val exdates = vEvent.getProperties<net.fortuna.ical4j.model.Property>("EXDATE")?.size ?: 0
        // Every RDATE line is read since 2.2.10 (B-016), so they are counted as the EXDATE lines are.
        val rdates = vEvent.getProperties<net.fortuna.ical4j.model.Property>("RDATE")?.size ?: 0
        return (raw.dtStart != null) == has("DTSTART") &&
            (raw.dtEnd != null) == has("DTEND") &&
            (raw.duration != null) == has("DURATION") &&
            (raw.recurrenceId != null) == has("RECURRENCE-ID") &&
            (raw.rdate != null) == has("RDATE") &&
            raw.hasRrule == has("RRULE") &&
            raw.exdates.size == exdates &&
            raw.rdates.size == rdates
    }
}
