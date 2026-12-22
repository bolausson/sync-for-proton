package me.proton.sync.backup

import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import me.proton.sync.calendar.CalendarInviteSender.Companion.icsParamValue
import me.proton.sync.calendar.EventZones
import me.proton.sync.calendar.GuestExclusions
import me.proton.sync.calendar.ICalUtils
import me.proton.sync.calendar.LocalTimes
import me.proton.sync.calendar.ResolvedZone
import me.proton.sync.calendar.UploadTimes
import me.proton.sync.calendar.VTimezoneBuilder
import me.proton.sync.calendar.androidToProtonStatus
import me.proton.sync.calendar.normalizeGuestEmail
import me.proton.sync.calendar.protonStatusToPartstat
import me.proton.sync.contacts.PhoneFields
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.zone.ZoneRules
import java.util.TreeMap
import java.util.TreeSet
import java.util.UUID

/**
 * The phone's events as one iCalendar file, for the phone's copy (PhoneCopyWriter, 2.2.10): [plan] says which event rows
 * go into it, under which UID and with which times, from the rows' columns alone, and [text] writes one of them. Pure, so
 * that it is tested without a phone.
 *
 * The times come from the stored instants with java.time and the phone's own zone rules, which are what every calendar app
 * on the phone shows, never through ical4j's dates. So a zone keeps its name (IcsSerializer.parseFaithfully says what
 * ical4j makes of it), and it goes into the file with the definition of those same rules (VTimezoneBuilder): a reader that
 * uses the definition gets the phone's instants back also where the phone's zone data is old. That is why this file
 * defines its zones, while a backup defines none that Proton did not send (IcsSerializer.serialize): there the text is
 * Proton's, and an old definition would move it.
 *
 * What the importers take (WebClients packages/calendar/import and icsSurgery/vevent.ts, read 2026-12-21):
 *  - Proton web reads no STATUS, so what is cancelled would come back as it was: an event cancelled as a whole, which no
 *    calendar app shows, is left out, and every cancelled occurrence is an EXDATE of its series, as Google writes one too.
 *  - It reads no RDATE either, and refuses an EXDATE and a changed day of a series without an RRULE: a series made of extra
 *    dates alone goes as one event for each day it has left, each under a UID of its own, or importing one would write it
 *    over the series it came from. The extra dates of a series with a rule are there for the readers that know them.
 *  - It refuses a single edit whose series is neither in the file nor in the calendar: such a row goes as an event of its
 *    own, under a UID of its own too.
 *  - One value ICAL.js cannot read costs the whole file, so a rule is checked first ([isRule]).
 *  - It leaves the guests and the organiser out, and without a METHOD no reader takes the file for an invitation. But a
 *    calendar server that sends its users' invitations itself (RFC 6638, as iCloud does) does so for every event
 *    stored there whose ORGANIZER is one of them, whatever file it came from. SCHEDULE-AGENT=NONE, on the organiser and on
 *    each guest, is that RFC's word for "nobody is to hear of it" ([people]).
 */
internal object PhoneCopyEvents {

    /** What [Row] reads. */
    val COLUMNS = arrayOf(
        Events._ID, Events.CALENDAR_ID, Events._SYNC_ID, Events.UID_2445, Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID,
        Events.ORIGINAL_INSTANCE_TIME, Events.STATUS, Events.DTSTART, Events.DTEND, Events.DURATION, Events.ALL_DAY,
        Events.EVENT_TIMEZONE, Events.EVENT_END_TIMEZONE, Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE,
        Events.AVAILABILITY, Events.ORGANIZER,
    )

    /** What [Details], [Reminder], [Guest] and [Calendar] read. */
    val TEXT_COLUMNS = arrayOf(Events._ID, Events.TITLE, Events.DESCRIPTION, Events.EVENT_LOCATION)
    val REMINDER_COLUMNS = arrayOf(Reminders.EVENT_ID, Reminders.MINUTES, Reminders.METHOD)
    val GUEST_COLUMNS = arrayOf(
        Attendees.EVENT_ID, Attendees.ATTENDEE_EMAIL, Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_TYPE
    )
    val CALENDAR_COLUMNS = arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.OWNER_ACCOUNT)

    private const val CR = "\r\n"
    private const val DAY_MS = 86_400_000L

    /** Starts and ends a four-digit year can hold in every zone. */
    private val READABLE = -62_135_510_400_000L..253_402_214_400_000L

    private fun PhoneFields.Row.text(column: String): String? = this[column]?.trim()?.takeIf { it.isNotEmpty() }

    private fun PhoneFields.Row.number(column: String): Long? = text(column)?.toLongOrNull()

    /** An event row's columns but for its texts, which are read when it is written ([Details]). */
    class Row(columns: PhoneFields.Row) {
        val id: Long = columns.number(Events._ID) ?: 0L
        val calendarId: Long = columns.number(Events.CALENDAR_ID) ?: 0L
        val syncId: String? = columns.text(Events._SYNC_ID)
        val uid: String? = columns.text(Events.UID_2445)
        val originalId: Long? = columns.number(Events.ORIGINAL_ID)?.takeIf { it > 0 }
        val originalSyncId: String? = columns.text(Events.ORIGINAL_SYNC_ID)
        val originalInstance: Long? = columns.number(Events.ORIGINAL_INSTANCE_TIME)
        val status: Long? = columns.number(Events.STATUS)
        val start: Long? = columns.number(Events.DTSTART)
        val end: Long? = columns.number(Events.DTEND)
        val duration: String? = columns.text(Events.DURATION)
        val allDay: Boolean = (columns.number(Events.ALL_DAY) ?: 0L) != 0L
        val zone: String? = columns.text(Events.EVENT_TIMEZONE)
        val endZone: String? = columns.text(Events.EVENT_END_TIMEZONE)
        val rrule: String? = columns.text(Events.RRULE)
        val rdate: String? = columns.text(Events.RDATE)
        val exrule: String? = columns.text(Events.EXRULE)
        val exdate: String? = columns.text(Events.EXDATE)
        val availability: Long? = columns.number(Events.AVAILABILITY)
        val organizer: String? = columns.text(Events.ORGANIZER)

        val repeats: Boolean get() = rrule != null || rdate != null

        /** Whether it repeats by its extra dates alone, without a rule. */
        val datesAlone: Boolean get() = rrule == null && rdate != null

        /** Whether it stands for one occurrence of a series, changed or cancelled. */
        val ofSeries: Boolean get() = originalId != null || originalSyncId != null
        val cancelled: Boolean get() = status == Events.STATUS_CANCELED.toLong()
    }

    /** An event's texts, [reminders] and [guests], as its rows hold them. */
    class Details(columns: PhoneFields.Row, val reminders: List<Reminder>, val guests: List<Guest>) {
        val title: String? = columns[Events.TITLE]
        val description: String? = columns[Events.DESCRIPTION]
        val location: String? = columns[Events.EVENT_LOCATION]
    }

    class Reminder(columns: PhoneFields.Row) {
        val eventId: Long = columns.number(Reminders.EVENT_ID) ?: 0L
        val minutes: Int? = columns.number(Reminders.MINUTES)?.toInt()
        val byEmail: Boolean = columns.number(Reminders.METHOD) == Reminders.METHOD_EMAIL.toLong()
    }

    class Guest(columns: PhoneFields.Row) {
        val eventId: Long = columns.number(Attendees.EVENT_ID) ?: 0L
        val address: String? = columns.text(Attendees.ATTENDEE_EMAIL)?.takeIf(::isAddress)
        val name: String? = columns.text(Attendees.ATTENDEE_NAME)
        val status: Int = columns.number(Attendees.ATTENDEE_STATUS)?.toInt() ?: Attendees.ATTENDEE_STATUS_NONE
        val optional: Boolean = columns.number(Attendees.ATTENDEE_TYPE) == Attendees.TYPE_OPTIONAL.toLong()
    }

    class Calendar(columns: PhoneFields.Row) {
        val id: Long = columns.number(Calendars._ID) ?: 0L
        val name: String? = columns.text(Calendars.CALENDAR_DISPLAY_NAME)
        val owner: String? = columns.text(Calendars.OWNER_ACCOUNT)?.takeIf(::isAddress)
    }

    /** An event of the file: its [row], or one day of it, its [uid], and its [times], the lines from DTSTART to EXDATE. */
    class Event(val row: Row, val uid: String, val times: String)

    /** The file: its [head], with the definition of every zone the [events] name, and the rows that [failed]. */
    class Plan(val head: String, val events: List<Event>, val failed: List<Long>)

    /** The file's last line. */
    const val END = "END:VCALENDAR$CR"

    // ---- Which rows, under which UID --------------------------------------------------------------------------------

    /**
     * The file made of [rows], the live event rows of the app's calendars. A row whose times or rule cannot be read has
     * failed and costs no other row; the single edits of a series that failed go as events of their own. A series is
     * followed by its single edits. An occurrence cancelled on the phone is no event but an EXDATE of its series, and an
     * event cancelled as a whole none at all, nor one that failed.
     */
    fun plan(rows: List<Row>): Plan {
        val (dates, live) = rows.filter { it.ofSeries || !it.cancelled }.partition { it.cancelled }
        val (readable, unreadable) = live.partition { isReadable(it) }
        val series = readable.filter { it.repeats && !it.ofSeries }
        val byId = series.associateBy { it.id }
        val bySyncId = series.filter { it.syncId != null }.associateBy { it.calendarId to it.syncId }
        fun seriesOf(row: Row): Row? =
            if (!row.ofSeries) null else row.originalId?.let { byId[it] } ?: bySyncId[row.calendarId to row.originalSyncId]

        // The single edits, by their series. One that names no occurrence would stand for the whole series under its UID,
        // and one of a series without a rule has none in the file to belong to.
        val edits = readable.filter { !it.repeats && seriesOf(it)?.let { of -> of.rrule != null && occurrence(it.originalInstance, of) != null } == true }
            .groupBy { seriesOf(it)?.id }
        val edited = edits.values.flatten().mapTo(HashSet()) { it.id }
        // The occurrences each series lost: cancelled, or gone their own way as a series or, without a rule, an event of their own.
        val lost = HashMap<Long, TreeSet<Long>>()
        for (row in dates + readable.filter { it.repeats || seriesOf(it)?.datesAlone == true }) {
            val of = seriesOf(row) ?: continue
            occurrence(row.originalInstance ?: row.start, of)?.let { lost.getOrPut(of.id) { TreeSet() }.add(it) }
        }
        val own = readable.filter { it.id !in edited }
        val uids = uidsOf(own)

        val zones = TreeMap<String, Zone>()
        val events = ArrayList<Event>()
        for (row in own) {
            if (row.datesAlone) {
                for (day in daysOf(row, lost[row.id].orEmpty())) events += Event(row, madeUid(row, day), TimeLines(zones).single(row, null, on = day))
                continue
            }
            val uid = uids.getValue(row.id)
            if (!row.repeats) {
                events += Event(row, uid, TimeLines(zones).single(row, null))
                continue
            }
            // An edit stands for its occurrence, whatever hides that one too.
            val changed = edits[row.id].orEmpty()
            val shown = changed.mapNotNullTo(HashSet()) { occurrence(it.originalInstance, row) }
            TimeLines(zones).repeating(row, lost[row.id].orEmpty(), shown)?.let { events += Event(row, uid, it) }
            for (edit in changed) events += Event(edit, uid, TimeLines(zones).single(edit, row))
        }
        val head = "BEGIN:VCALENDAR${CR}VERSION:2.0${CR}PRODID:${CalendarBackupBuilder.PRODID}${CR}CALSCALE:GREGORIAN$CR" +
            zones.entries.joinToString("") { (id, zone) -> VTimezoneBuilder.build(id, zone.earliest, zone.rules).orEmpty() }
        return Plan(head, events, unreadable.map { it.id })
    }

    /**
     * The UID of each event that is no single edit: the row's own, but for a row without one (made on this phone, never
     * sent), one that stood for an occurrence of a series the file does not have, and a second row of a calendar with the
     * same UID ("this and following" in a calendar app copies the series' UID), which an import would write over the first.
     * The series keeps it, then the one Proton knows. A made one is the same in every copy of the event, so importing two
     * copies does not double it.
     */
    private fun uidsOf(rows: List<Row>): Map<Long, String> {
        val taken = HashSet<Pair<Long, String>>()
        return rows.sortedWith(compareBy({ !it.repeats }, { it.syncId == null }, { it.id })).associate { row ->
            val own = row.uid?.takeIf { !row.ofSeries && taken.add(row.calendarId to it) }
            row.id to (own ?: madeUid(row, row.start))
        }
    }

    /** A UID made for what starts at [start] of [row]: the same in every copy. */
    private fun madeUid(row: Row, start: Long?): String =
        "${UUID.nameUUIDFromBytes("${row.calendarId}/${row.id}/$start".toByteArray())}@proton.me"

    /** Whether the row's start, end and rules can be written; Android itself shows nothing of a rule it cannot read. */
    private fun isReadable(row: Row): Boolean = try {
        row.id > 0 && row.start != null && row.start in READABLE && endOf(row) in READABLE &&
            (rules(row.rrule) + rules(row.exrule)).all { isRule(it) }
    } catch (e: Exception) {
        false
    }

    // ---- Times ------------------------------------------------------------------------------------------------------

    /** A zone the file names: its [rules], and the [earliest] time written in it, from which its definition starts. */
    private class Zone(val rules: ZoneRules, val earliest: Long)

    /** How a time is written: as a date, in UTC, or as the local time of the zone [tzid]. */
    private class Form(val date: Boolean, val tzid: String?, val rules: ZoneRules?) {

        fun line(name: String, millis: Long): String = when {
            date -> "$name;VALUE=DATE:${ICalUtils.formatDate(millis)}"
            tzid == null || rules == null -> "$name:${ICalUtils.formatTimestamp(millis)}"
            else -> "$name;TZID=${icsParamValue(tzid)}:${LocalTimes.formatLocal(Instant.ofEpochMilli(millis), rules)}"
        }

        /**
         * This form where its local time comes once, else UTC: of an hour a clock change repeats, one reader takes the first
         * (RFC 5545) and another the second (ical4j, and Proton web, timezone.ts convertZonedDateTimeToUTC).
         */
        fun exactFor(millis: Long): Form {
            if (rules == null) return this
            val at = Instant.ofEpochMilli(millis)
            return if (rules.getValidOffsets(LocalDateTime.ofInstant(at, rules.getOffset(at))).size == 1) this else UTC
        }
    }

    private val DATE = Form(date = true, tzid = null, rules = null)
    private val UTC = Form(date = false, tzid = null, rules = null)

    /**
     * How [row]'s times are written: the dates of an all-day event, the times of its own zone, or UTC. UTC also for a zone
     * the phone does not know, as Android reads one, and for a mere offset ("GMT+02:00", which Samsung's calendar writes):
     * Proton web reads its name as UTC. Not a series such an offset puts on another day than UTC, or that repeats by the
     * hour: its rule names the days and hours of its own zone.
     */
    private fun formOf(row: Row): Form {
        if (row.allDay) return DATE
        val zone = zoneOf(row.zone) ?: return UTC
        val rules = zone.zone.rules
        if (!rules.isFixedOffset) return Form(false, zone.columnId, rules)
        val offset = rules.getOffset(Instant.EPOCH).totalSeconds
        val start = row.start ?: 0L
        val otherDay = Math.floorDiv(start, DAY_MS) != Math.floorDiv(start + offset * 1000L, DAY_MS)
        if (offset == 0 || !row.repeats || !(otherDay || HOURS.containsMatchIn(row.rrule.orEmpty()))) return UTC
        // By the name of the offset every reader knows, whose sign is the other way round.
        val name = if (offset % 3600 == 0) "Etc/GMT%+d".format(java.util.Locale.ROOT, -offset / 3600) else zone.columnId
        return Form(false, name, rules)
    }

    /** How the end of an event that does not repeat is written: a flight ends in another zone than it starts in. */
    private fun endFormOf(row: Row, form: Form): Form {
        val zone = if (row.allDay) null else zoneOf(row.endZone)
        return if (zone == null || zone.zone.rules.isFixedOffset) form else Form(false, zone.columnId, zone.zone.rules)
    }

    private val HOURS = Regex("BY(HOUR|MINUTE|SECOND)=|FREQ=(HOURLY|MINUTELY|SECONDLY)", RegexOption.IGNORE_CASE)

    private fun zoneOf(id: String?): ResolvedZone? {
        if (id == null) return null
        return EventZones.resolve(id) ?: try { ZoneId.of(id).let { ResolvedZone(it.id, it) } } catch (_: Exception) { null }
    }

    /**
     * When [row]'s event (a series' first occurrence) ends, read as the upload reads it (UploadTimes.endMillis): its
     * DTEND, or its DURATION for a series and a row without DTEND. Never before its start; an all-day event lasts whole
     * days, at least one.
     */
    private fun endOf(row: Row): Long {
        val start = row.start ?: 0L
        val byDuration = row.duration != null && (row.repeats || row.end == null)
        val end = if (byDuration) UploadTimes.endMillis(start, start, row.duration, series = true) else maxOf(start, row.end ?: start)
        if (!row.allDay) return end
        val first = Math.floorDiv(start, DAY_MS)
        val days = if (byDuration) Math.floorDiv(end - start + DAY_MS - 1, DAY_MS) else Math.floorDiv(end, DAY_MS) - first
        return (first + maxOf(1L, days)) * DAY_MS
    }

    /** The start of an occurrence of [series] as its sets compare it: a whole day or second. Null for none to be read. */
    private fun occurrence(millis: Long?, series: Row): Long? {
        val unit = if (series.allDay) DAY_MS else 1000L
        return millis?.takeIf { it in READABLE }?.let { Math.floorDiv(it, unit) * unit }
    }

    /**
     * The starts an RDATE or EXDATE column of [row] names (GuestExclusions.instantsOf): a date, a UTC time, or a local time
     * of the event's own zone, which is Proton's own text there and wrong where Android reads it as UTC; a line that
     * begins with a zone ("Europe/Berlin;20260821T200000", Android's own form) in that one, a period by its start.
     */
    private fun starts(column: String?, row: Row): Set<Long> {
        val own = zoneOf(row.zone)?.zone?.id ?: "UTC"
        return column.orEmpty().lines().flatMapTo(TreeSet()) { line ->
            val zone = zoneOf(line.substringBefore(';', "").trim().ifEmpty { null })?.zone?.id ?: own
            val values = line.substringAfter(';').split(',').joinToString(",") { it.substringBefore('/') }
            GuestExclusions.instantsOf(values, zone, row.allDay).mapNotNull { occurrence(it, row) }
        }
    }

    /** The starts of a series of extra dates alone, without those it [lost] and those its EXDATE column names. */
    private fun daysOf(row: Row, lost: Set<Long>): Set<Long> =
        TreeSet(starts(row.rdate, row) + listOfNotNull(occurrence(row.start, row))) - lost - starts(row.exdate, row)

    /** The time lines of one event; [zones] takes the zones they name. */
    private class TimeLines(private val zones: MutableMap<String, Zone>) {
        private val text = StringBuilder()

        private fun add(line: String) {
            text.append(ICalUtils.foldLine(line)).append(CR)
        }

        private fun add(name: String, form: Form, millis: Long) {
            add(form.line(name, millis))
            if (form.tzid == null || form.rules == null) return
            zones.merge(form.tzid, Zone(form.rules, millis)) { a, b -> if (b.earliest < a.earliest) b else a }
        }

        /**
         * Those of an event that does not repeat, [series] the one it is a changed occurrence of; or, with [on], those of
         * the day of series [row] that starts then.
         */
        fun single(row: Row, series: Row?, on: Long? = null): String {
            val form = formOf(row)
            val start = on ?: row.start ?: 0L
            val end = if (on == null) endOf(row) else on + endOf(row) - (occurrence(row.start, row) ?: on)
            add("DTSTART", form.exactFor(start), start)
            // Without a DTEND it ends as it starts.
            if (end > start) add("DTEND", endFormOf(row, form).exactFor(end), end)
            val instance = series?.let { occurrence(row.originalInstance, it) }
            if (series != null && instance != null) add("RECURRENCE-ID", formOf(series), instance)
            return text.toString()
        }

        /**
         * Those of a series with a rule, without the occurrences it [lost] to rows of their own and those its EXDATE column
         * names, but for the [shown] ones, each a single edit of the file. Null for one without a start to write.
         */
        fun repeating(row: Row, lost: Set<Long>, shown: Set<Long>): String? {
            val form = formOf(row)
            val start = occurrence(row.start, row) ?: return null
            val length = endOf(row) - start
            val out = TreeSet(lost + starts(row.exdate, row) - shown)
            val extra = TreeSet(starts(row.rdate, row) - start)
            add("DTSTART", form, start)
            val end = start + length
            // The length where the end, or the start it is counted from, falls into an hour a clock change repeats.
            if (length > 0 && form.exactFor(start) === form && form.exactFor(end) === form) add("DTEND", form, end)
            else if (length > 0) add("DURATION:PT${length / 1000}S")
            for (rule in rules(row.rrule)) add("RRULE:$rule")
            for (rule in rules(row.exrule)) add("EXRULE:$rule")
            for (date in extra) add("RDATE", form.exactFor(date), date)
            for (date in out) add("EXDATE", form, date)
            return text.toString()
        }
    }

    // ---- Rules ------------------------------------------------------------------------------------------------------

    /** The rules of an RRULE or EXRULE column, one a line as Android reads it, without the parts of a program's own. */
    private fun rules(column: String?): List<String> = column.orEmpty().uppercase().lines().map { line ->
        line.split(';').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("X-") }.joinToString(";")
    }.filter { it.isNotEmpty() }

    private const val WEEKDAY = "(SU|MO|TU|WE|TH|FR|SA)"
    private const val WEEKDAYS = "([+-]?(5[0-3]|[1-4][0-9]|[1-9]))?$WEEKDAY"
    private val RULE_PART = Regex(
        "FREQ=(SECONDLY|MINUTELY|HOURLY|DAILY|WEEKLY|MONTHLY|YEARLY)|(COUNT|INTERVAL)=[0-9]{1,6}|UNTIL=[0-9]{8}(T[0-9]{6}Z?)?|" +
            "WKST=$WEEKDAY|BYDAY=$WEEKDAYS(,$WEEKDAYS)*|BY[A-Z]+=[+-]?[0-9]{1,3}(,[+-]?[0-9]{1,3})*"
    )

    /** The numbers the parts of a rule take (RFC 5545 3.3.10); those of [FROM_THE_END] with a minus too. */
    private val NUMBERS = mapOf(
        "BYSECOND" to 0..60, "BYMINUTE" to 0..59, "BYHOUR" to 0..23, "BYMONTH" to 1..12,
        "BYMONTHDAY" to 1..31, "BYYEARDAY" to 1..366, "BYWEEKNO" to 1..53, "BYSETPOS" to 1..366,
    )
    private val FROM_THE_END = setOf("BYMONTHDAY", "BYYEARDAY", "BYWEEKNO", "BYSETPOS")

    /** Whether every reader can read [rule]: one frequency, and only parts RFC 5545 knows, with values it allows. */
    private fun isRule(rule: String): Boolean {
        val parts = rule.split(';')
        return parts.count { it.startsWith("FREQ=") } == 1 && parts.all { part ->
            val name = part.substringBefore('=')
            RULE_PART.matches(part) && (!name.startsWith("BY") || name == "BYDAY" || part.substringAfter('=').split(',').all { text ->
                val number = text.toInt()
                val range = NUMBERS[name] ?: IntRange.EMPTY
                number in range || (name in FROM_THE_END && -number in range)
            })
        }
    }

    // ---- One event --------------------------------------------------------------------------------------------------

    /**
     * [event] as a VEVENT with what its rows say of it ([details]). [calendar]: the one it is in, whose name goes along as
     * its category, for the calendars all go into one file. [stamp]: when the copy is made, a UTC time.
     */
    fun text(event: Event, details: Details, calendar: Calendar?, stamp: String): String = buildString {
        fun line(text: String) {
            append(ICalUtils.foldLine(text)).append(CR)
        }
        fun words(name: String, text: String?) {
            if (!text.isNullOrBlank()) append(ICalUtils.textProperty(name, text))
        }
        line("BEGIN:VEVENT")
        words("UID", event.uid)
        line("DTSTAMP:$stamp")
        append(event.times)
        words("SUMMARY", details.title)
        words("DESCRIPTION", details.description)
        words("LOCATION", details.location)
        words("CATEGORIES", calendar?.name)
        STATUS[event.row.status]?.let { line("STATUS:$it") }
        event.row.availability?.let { line(if (it == Events.AVAILABILITY_FREE.toLong()) "TRANSP:TRANSPARENT" else "TRANSP:OPAQUE") }
        people(event.row, details.guests, calendar?.owner).forEach(::line)
        for ((minutes, byEmail) in details.reminders.mapNotNull { r -> r.minutes?.let { it to r.byEmail } }.distinct()) {
            line("BEGIN:VALARM")
            line(if (byEmail) "ACTION:EMAIL" else "ACTION:DISPLAY")
            line("TRIGGER:${trigger(minutes)}")
            words("DESCRIPTION", details.title?.takeIf { it.isNotBlank() } ?: "Reminder")
            line("END:VALARM")
        }
        line("END:VEVENT")
    }

    private val STATUS = mapOf(
        Events.STATUS_TENTATIVE.toLong() to "TENTATIVE", Events.STATUS_CONFIRMED.toLong() to "CONFIRMED",
        Events.STATUS_CANCELED.toLong() to "CANCELLED",
    )

    /**
     * Android's minutes before the start, less than none for after it, in days, hours and minutes: Proton web shows a
     * reminder in the unit it is given in, and drops one of 10,000 minutes or more, a week before the event among them.
     * Android's word for "the calendar's default reminder" says no time, and counts as the start.
     */
    private fun trigger(minutes: Int): String {
        if (minutes == 0 || minutes == Reminders.MINUTES_DEFAULT) return "PT0S"
        fun part(amount: Int, unit: String) = if (amount == 0) "" else "$amount$unit"
        val length = Math.abs(minutes)
        val time = part(length % MINUTES_A_DAY / 60, "H") + part(length % 60, "M")
        return (if (minutes > 0) "-P" else "P") + part(length / MINUTES_A_DAY, "D") + (if (time.isEmpty()) "" else "T$time")
    }

    private const val MINUTES_A_DAY = 1440

    /**
     * The ORGANIZER and ATTENDEE lines of an event somebody else is invited to, or somebody else invited to; none for any
     * other. On the phone every event has an organiser, and Android adds the calendar's [owner] as a guest to events
     * nobody was invited to. The organiser is no guest, as for Proton's own clients. A name with an '@' is an address a
     * contacts app mangled, as the upload has it (CalendarSyncAdapter.buildAttendeeIcs). Each says that no server is to write
     * to anybody about it (RFC 6638, SCHEDULE-AGENT); readers that do not know that parameter pass over it.
     */
    private fun people(row: Row, guests: List<Guest>, owner: String?): List<String> {
        val organizer = row.organizer?.takeIf(::isAddress) ?: owner
        val invited = guests.filter { it.address != null && normalizeGuestEmail(it.address) != organizer?.let(::normalizeGuestEmail) }
            .distinctBy { normalizeGuestEmail(it.address.orEmpty()) }
        if (invited.isEmpty()) return emptyList()
        fun name(address: String) = guests.firstOrNull { it.address != null && normalizeGuestEmail(it.address) == normalizeGuestEmail(address) }
            ?.name?.takeIf { '@' !in it } ?: address
        return listOfNotNull(organizer?.let { "ORGANIZER;SCHEDULE-AGENT=NONE;CN=${icsParamValue(name(it))}:mailto:$it" }) + invited.map { guest ->
            val address = guest.address.orEmpty()
            "ATTENDEE;SCHEDULE-AGENT=NONE;CN=${icsParamValue(name(address))};ROLE=${if (guest.optional) "OPT-PARTICIPANT" else "REQ-PARTICIPANT"};" +
                "PARTSTAT=${protonStatusToPartstat(androidToProtonStatus(guest.status))}:mailto:$address"
        }
    }
}

/** Whether [text] can be a mail address: calendar apps and older versions of this one left names there too. */
private fun isAddress(text: String): Boolean = '@' in text && text.none { it.isWhitespace() || it < ' ' }
