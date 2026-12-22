package me.proton.sync.calendar

import net.fortuna.ical4j.model.DateTime
import net.fortuna.ical4j.model.Recur
import net.fortuna.ical4j.model.parameter.Value
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Whether an instant is still an occurrence of a series as the phone's calendar provider expands its row (2.2.10): its
 * DTSTART, EVENT_TIMEZONE, ALL_DAY, RRULE and RDATE columns as the download writes them (DownloadTimes). Pure, so it is
 * tested without a phone.
 *
 * For a guest's own exclusions (GuestExclusions): a marked cancelled row names its occurrence by ORIGINAL_INSTANCE_TIME,
 * the start the provider gave that occurrence. When the organiser moves the series (start time, date, zone) or changes
 * its rule, the occurrence moves with the others, and the marked row names none any more.
 *
 * The provider turns DTSTART into a wall time of EVENT_TIMEZONE with the phone's rules, steps the rule on wall times of
 * that zone, and turns each back into an instant with the phone's rules (calendarcommon2 RecurrenceProcessor, Time; the
 * later instant in a fall-back overlap, LocalTimes.toInstant with providerExpands). So does this: ical4j's Recur steps
 * the rule on the wall times written as UTC (no transition on the way, as RangeTrimPlanner expands a COUNT rule), only
 * from a little before the instant to a little after it ([WINDOW_DAYS]), never the whole series, and an UNTIL is read as
 * the instant it names, apart from the stepping (stepped on wall times written as UTC, a UTC UNTIL cut an occurrence east
 * of UTC that lies before it). An all-day series steps on UTC dates, as the provider stores them. DTSTART and every RDATE
 * value are occurrences whatever the rule says (RFC 5545; the download writes an RDATE-only series' DTSTART into the
 * column too). EXDATEs are no part of it: an occurrence the organiser excluded is still one of the series' dates, and the
 * guest's own exclusion of it stays for when the organiser restores it.
 *
 * Null when it cannot be told (a rule ical4j refuses, a zone java.time does not know, an UNTIL that is no UTC time or
 * date, an RDATE value of another form): the caller keeps what it has.
 */
internal object SeriesInstants {

    /** How far before and after the instant the rule is stepped: a few days covers any zone's offset and any DST shift. */
    const val WINDOW_DAYS = 3L

    private const val DAY_MS = 86_400_000L
    private val LOCAL_TEXT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")
    private val DAY_TEXT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd")

    /**
     * Whether [instant] is an occurrence of the series whose row holds [dtStart] (DTSTART), [zone] (EVENT_TIMEZONE),
     * [allDay], [rrule] (RRULE, null or blank for none) and [rdateColumn] (RDATE as the download writes it: UTC times and
     * dates, comma-separated). Null when that cannot be told.
     */
    fun occurs(instant: Long, dtStart: Long, zone: String?, allDay: Boolean, rrule: String?, rdateColumn: String?): Boolean? {
        if (instant == dtStart) return true
        for (raw in rdateColumn.orEmpty().split(',')) {
            val value = raw.trim()
            if (value.isEmpty()) continue
            val millis = rdateMillis(value) ?: return null
            if (millis == instant) return true
        }
        val rule = rrule?.trim()?.removePrefix("RRULE:")?.takeIf { it.isNotEmpty() } ?: return false
        val zoneId = if (allDay) ZoneOffset.UTC else (try { ZoneId.of(zone ?: return null) } catch (_: Exception) { return null })
        // The UNTIL as the instant it names, read from the text (ical4j reads a time without Z in the JVM's own zone): a UTC
        // time, or a date and every occurrence of that UTC day; any other form cannot be told.
        val untilText = rule.split(';').firstOrNull { it.trim().uppercase().startsWith("UNTIL=") }?.substringAfter('=')?.trim()
        if (untilText != null) {
            val last = when {
                Regex("\\d{8}T\\d{6}Z", RegexOption.IGNORE_CASE).matches(untilText) -> rdateMillis(untilText.uppercase()) ?: return null
                Regex("\\d{8}").matches(untilText) -> (rdateMillis(untilText) ?: return null) + DAY_MS - 1
                else -> return null
            }
            if (instant > last) return false
        }
        return try {
            val stepped = Recur(rule.split(';').filterNot { it.trim().uppercase().startsWith("UNTIL=") }.joinToString(";"))
            fun wallAsUtc(millis: Long): DateTime =
                DateTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zoneId).toInstant(ZoneOffset.UTC).toEpochMilli()).apply { isUtc = true }
            val seed = wallAsUtc(dtStart)
            val target = wallAsUtc(instant)
            val from = DateTime(target.time - WINDOW_DAYS * DAY_MS).apply { isUtc = true }
            val to = DateTime(target.time + WINDOW_DAYS * DAY_MS).apply { isUtc = true }
            stepped.getDates(seed, from, to, Value.DATE_TIME).any { date ->
                val wall = LocalDateTime.ofInstant(Instant.ofEpochMilli(date.time), ZoneOffset.UTC)
                val at = if (allDay) wall.toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
                    else LocalTimes.toInstant(wall, zoneId.rules, providerExpands = true).toEpochMilli()
                at == instant
            }
        } catch (_: Exception) {
            null
        }
    }

    /** One RDATE column value as the download writes it ("...Z" or a date), as an instant; null for any other form. */
    private fun rdateMillis(value: String): Long? = try {
        when {
            Regex("\\d{8}T\\d{6}Z").matches(value) ->
                LocalDateTime.parse(value.dropLast(1), LOCAL_TEXT).toInstant(ZoneOffset.UTC).toEpochMilli()
            Regex("\\d{8}").matches(value) ->
                java.time.LocalDate.parse(value, DAY_TEXT).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
            else -> null
        }
    } catch (_: Exception) {
        null
    }
}
