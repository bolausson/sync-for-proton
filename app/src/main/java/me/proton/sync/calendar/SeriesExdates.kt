package me.proton.sync.calendar

import android.provider.CalendarContract

/**
 * The excluded dates (EXDATE) of one series, whose values are read and written in its form: [zone], its row's zone
 * (normalised, ICalUtils.normalizeTimezone), and [allDay].
 *
 * The one rule (2.3.2, B-051): an excluded date is the occurrence it names, never its text. In a timed series that is the
 * occurrence's instant, in an all-day one its date. "20261224T090000Z" and "20261224T100000" are the same occurrence of a
 * series in Berlin. Proton's copy, a calendar app and this app write either form, so whatever collects, merges or compares
 * excluded dates asks here. Through 2.3.1 each place compared texts in a way of its own: a date the column held in UTC
 * counted as newly deleted at the series' next update, which mailed its guests about it and wrote it into the column a
 * second time.
 *
 * A series changed between timed and all-day drops the dates deleted in its old form (2.3.2), as Proton web does (updateAllRecurrence in WebClients
 * applications/calendar): none of them names an occurrence of the series as it is now, so those days are back, on Proton and on the phone
 * alike (CalendarSyncAdapter.dropDatesOfOldForm). [counts] and [ofForm] say what is of the form it has.
 *
 * What is stored keeps the text it has ([with], [without]); only the line that goes up ([line]) is written in the one form
 * RFC 5545 (3.8.5.1) and Proton web give it, that of the DTSTART (getLinkedDateTimeProperty in WebClients
 * packages/calendar/icsSurgery/vevent.ts). A local time in a zone java.time does not know, and a value that is no date at
 * all, stand for themselves, by their text: nothing drops out for want of a zone.
 *
 * Pure.
 */
internal class SeriesExdates(private val zone: String, private val allDay: Boolean) {

    private val zoneKnown: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        try {
            java.time.ZoneId.of(zone)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * The value that excludes the occurrence starting at [instance] (ORIGINAL_INSTANCE_TIME): its date in an all-day series,
     * its local time in the series' zone, or UTC, also for a zone java.time does not know. Only for a cancelled row that
     * [counts].
     */
    fun value(instance: Long): String = when {
        allDay -> ICalUtils.formatDate(instance)
        zone != "UTC" && zoneKnown -> ICalUtils.formatLocalTimestamp(instance, zone)
        else -> ICalUtils.formatTimestamp(instance)
    }

    /** The occurrences [column] (an EXDATE column, or values joined with commas) names: what two sets of dates are compared by. */
    fun occurrences(column: String?): Set<Any> = GuestExclusions.values(column).mapTo(LinkedHashSet()) { occurrence(it) }

    /** The dates of [dates] whose occurrence [column] does not name yet, each occurrence once, in order. */
    fun missing(column: String?, dates: Collection<String>): List<String> {
        val held = HashSet(occurrences(column))
        return dates.map { it.trim() }.filter { it.isNotEmpty() && held.add(occurrence(it)) }
    }

    /**
     * [column] with the dates of [dates] it lacks ([missing]) appended: [column] itself when it lacks none, null for no date
     * at all. The upload's write-back and the mapping's record of it both go through here, so they hold the same text.
     */
    fun with(column: String?, dates: Collection<String>): String? {
        val added = missing(column, dates)
        if (added.isEmpty()) return column?.takeIf { it.isNotEmpty() }
        return (missing(null, GuestExclusions.values(column)) + added).joinToString(",")
    }

    /**
     * [column] without the values that name an occurrence of [dates], the others as written: [column] itself when none does,
     * null when none is left.
     */
    fun without(column: String?, dates: Collection<String>): String? {
        val gone = dates.mapTo(HashSet()) { occurrence(it.trim()) }
        val all = column.orEmpty().split(',').filter { it.isNotBlank() }
        val left = all.filter { occurrence(it.trim()) !in gone }
        return if (left.size == all.size) column else left.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    /**
     * The EXDATE line, with its line end, of [dates], sorted, each occurrence once; empty for none. In the form of the
     * series' DTSTART, all of them, as Proton and the parser of its web ask for (B-137): dates say so (VALUE=DATE), and a
     * value in UTC takes no zone (RFC 5545, 3.2.19). The first text of an occurrence stands, so Proton's own, which the column
     * holds, before one made from a cancelled row. A lone date in a timed series, left by one that was all-day, names no
     * occurrence of it and stays out: Proton web cannot open a series that mixes the two.
     */
    fun line(dates: Collection<String>): String {
        val own = missing(null, dates.map { ownForm(it.trim()) }.filter { allDay || !DATE.matches(it) }).sorted()
        if (own.isEmpty()) return ""
        val param = if (allDay) ";VALUE=DATE" else if (zone != "UTC") ";TZID=$zone" else ""
        return own.joinToString(",", prefix = "EXDATE$param:", postfix = "\r\n")
    }

    /**
     * What [value] names, equal for two values of one occurrence: the instant the phone's provider gives it, a date's UTC
     * midnight (GuestExclusions.instantsOf). Read from its wall time in the series' zone, so a UTC time in the hour a clock
     * change repeats or skips names the occurrence that wall time names. Its text where nothing tells the instant.
     */
    private fun occurrence(value: String): Any {
        val own = ownForm(value)
        if (!allDay && !zoneKnown && !own.endsWith("Z")) return own
        return GuestExclusions.instantsOf(own, zone, allDay).firstOrNull() ?: own
    }

    /** [value] in the form of the series' DTSTART; as it is where it is no date and time, or the zone is not known. */
    private fun ownForm(value: String): String = when {
        !TIME.matches(value) && !DATE.matches(value) -> value
        allDay -> value.take(8)
        DATE.matches(value) -> value
        zone == "UTC" -> value.removeSuffix("Z") + "Z"
        value.endsWith("Z") && zoneKnown -> utcToLocal(value) ?: value
        else -> value
    }

    private fun utcToLocal(value: String): String? = try {
        java.time.LocalDateTime.parse(value.dropLast(1), IcalTimeValues.LOCAL_FORMAT).atOffset(java.time.ZoneOffset.UTC)
            .atZoneSameInstant(java.time.ZoneId.of(zone)).toLocalDateTime().format(IcalTimeValues.LOCAL_FORMAT)
    } catch (_: Exception) {
        null // An impossible date names nothing.
    }

    companion object {
        /**
         * Whether a cancelled row whose occurrence starts at [instance] excludes a date of its series as it is now ([seriesAllDay]). Once the series has
         * [switched]: only when it was a day in an all-day series, or a time in a timed one ([originalAllDay], ORIGINAL_ALL_DAY, whatever the row
         * itself became). Else an all-day series takes any row at a UTC midnight for its day, as through 2.3.1: some app may leave the flag at 0.
         */
        fun counts(instance: Long, originalAllDay: Boolean, seriesAllDay: Boolean, switched: Boolean): Boolean =
            originalAllDay == seriesAllDay || !switched && seriesAllDay && Math.floorMod(instance, me.proton.sync.SyncConstants.ONE_DAY_MS) == 0L

        /** [counts] for the row [c] is at, its start in column [start] and ORIGINAL_ALL_DAY in column [flag]. */
        fun counts(c: android.database.Cursor, start: Int, flag: Int, seriesAllDay: Boolean, switched: Boolean): Boolean =
            counts(c.getLong(start), !c.isNull(flag) && c.getInt(flag) == 1, seriesAllDay, switched)

        /**
         * Whether a series the phone has as all-day or timed ([allDay]) had the other form when Proton last had it: by the DTSTART line its last sync
         * recorded. Without one ([dtStartLine] null: it never went up, or no version recorded it) nothing says so.
         */
        fun switched(dtStartLine: String?, allDay: Boolean): Boolean =
            IcalPropLine.parse(dtStartLine)?.let { IcalTimeValues.single(it) }?.let { (it is IcalTimeValue.Day) != allDay } == true

        /** The values of EXDATE column [column] in the form of a series that is [allDay]: dates alone, or times alone. Itself when all are, null when none is. */
        fun ofForm(column: String?, allDay: Boolean): String? {
            val all = GuestExclusions.values(column)
            val left = all.filter { if (allDay) DATE.matches(it) else !DATE.matches(it) }
            return if (left.size == all.size) column else left.takeIf { it.isNotEmpty() }?.joinToString(",")
        }

        private val DATE = Regex("\\d{8}")
        private val TIME = Regex("\\d{8}T\\d{6}Z?")

        /** For a series row read as [timezone] (EVENT_TIMEZONE) and [allDay] (ALL_DAY), as getString gives them. */
        fun of(timezone: String?, allDay: String?): SeriesExdates =
            SeriesExdates(ICalUtils.normalizeTimezone(timezone ?: "UTC"), (allDay?.trim()?.toLongOrNull() ?: 0L) != 0L)

        /** For a series read as its expansion set ([row], EventExpansion.read). */
        fun of(row: Map<String, String?>): SeriesExdates =
            of(row[CalendarContract.Events.EVENT_TIMEZONE], row[CalendarContract.Events.ALL_DAY])

        /** For a series read as its shared values ([shared], EventConflictGuard.SHARED_COLUMNS). */
        fun of(shared: List<String?>): SeriesExdates =
            of(shared.getOrNull(EventConflictGuard.COLUMN_EVENT_TIMEZONE), shared.getOrNull(EventConflictGuard.COLUMN_ALL_DAY))

        /** The occurrences the EXDATE lines of [lines] (unfolded) name, each line's values read in its own zone and type. */
        fun occurrencesOf(lines: List<String>): Set<Any> = lines.mapNotNull { IcalPropLine.parse(it) }.filter { it.name == "EXDATE" }
            .flatMapTo(HashSet()) { line ->
                SeriesExdates(line.param("TZID")?.trim() ?: "UTC", line.param("VALUE").equals("DATE", ignoreCase = true)).occurrences(line.value)
            }
    }
}
