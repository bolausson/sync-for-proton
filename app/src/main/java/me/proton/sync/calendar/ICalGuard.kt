package me.proton.sync.calendar

import net.fortuna.ical4j.data.CalendarParserFactory
import net.fortuna.ical4j.data.ContentHandler
import net.fortuna.ical4j.data.DefaultContentHandler
import net.fortuna.ical4j.data.ParserException
import net.fortuna.ical4j.data.UnfoldingReader
import net.fortuna.ical4j.model.Calendar
import net.fortuna.ical4j.model.Component
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.Recur
import net.fortuna.ical4j.model.TimeZoneRegistryFactory
import java.io.StringReader
import java.text.ParseException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale

/**
 * Stands before ical4j for what comes from other people's calendars (2.3.0; before 3.2.14 first, which had no bounds, since B-141 before 4.5.2, which has some).
 *
 * A time zone beside the event does not parse here. ical4j works out its changes while it reads it (GHSA-gcc9-8f3g-h5j8): 3.x all of them, until the app's memory
 * was gone, an OutOfMemoryError no catch of the sync takes, at every sync again; 4.5.2 up to 5,000 steps for each STANDARD or DAYLIGHT, of which a text may hold
 * any number. Proton never sends one: the parts of an event are merged into one VEVENT (CalendarDecryptor.mergeParts), which only text made to break out of it
 * leaves. ical4j's own parser says where a component starts: looked for in the text, a control character or a second FREQ hid one (review of 2.3.0).
 *
 * To our own expansions ([recur]) a rule is unreadable when it has a COUNT below 1 (ical4j 4 takes that for none, 3.x stepped it without end, GHSA-mxfq-9m8g-9hr5),
 * comes each second or minute, or names too many dates by its lists: ical4j 4 stops at 100,000 a step, and the app takes 5,000 steps. Proton's own apps make none
 * of these. An event's rule still reaches the phone's calendar as it is.
 */
internal object ICalGuard {

    private val COUNT = Regex("COUNT\\s*=\\s*([^;\\s]*)", RegexOption.IGNORE_CASE)
    private val TOO_OFTEN = setOf("SECONDLY", "MINUTELY")

    /** The most dates one step of a rule may name by its lists together, the most characters of a rule, and the most occurrences. */
    private const val DATES_A_STEP = 1000
    private const val RULE_LENGTH = 500
    private const val OCCURRENCES = 10_000

    init {
        // ical4j 4 keeps an attachment of a megabyte or more that is part of the event in a file of its own, unencrypted: never.
        System.setProperty("net.fortuna.ical4j.attach.mapped.threshold", "-1")
    }

    /** [text] read by ical4j, with [zones] for its TZIDs (ical4j's own by default); ParserException when it does not parse, or brings a zone beside its events. */
    fun parse(text: String, zones: (String) -> ICalZone? = ICalZone::named): Calendar {
        var read: Calendar? = null
        val reader = DefaultContentHandler({ read = it }, TimeZoneRegistryFactory.getInstance().createRegistry())
        CalendarParserFactory.getInstance().get().parse(UnfoldingReader(StringReader(text)), Reader(reader, ICalDates(zones)))
        return read ?: throw ParserException("no calendar", 0)
    }

    /**
     * What ical4j's parser finds, passed on to [reader], but for a zone at the top level, and the dates, which [dates] reads. The parser makes an exception a
     * ParserException with its line.
     */
    private class Reader(private val reader: DefaultContentHandler, private val dates: ICalDates) : ContentHandler by reader {
        private var open = 0

        /** The property being read: its name and value, and its parameters while it is not for [reader] (null: it is). */
        private var name = ""
        private var parameters: ArrayList<Pair<String, String>>? = null
        private var value = ""

        override fun startComponent(name: String) {
            check(open > 0 || !name.trim().equals(Component.VTIMEZONE, ignoreCase = true)) { "a time zone beside the events" }
            open++
            reader.startComponent(name)
        }

        override fun endComponent(name: String) {
            open--
            reader.endComponent(name)
        }

        override fun startProperty(name: String) {
            this.name = name.uppercase(Locale.ROOT)
            parameters = if (open > 0 && ICalDates.reads(this.name)) ArrayList() else null
            if (parameters == null) reader.startProperty(name)
        }

        override fun parameter(name: String, value: String) {
            parameters?.add(name to value) ?: reader.parameter(name, value)
        }

        override fun propertyValue(value: String) = readable {
            // ASCII's spaces only, as 3.x: a no-break space at the end of a title is part of it.
            this.value = value.trim { it <= ' ' }.let { if (name in LENGTHS) inDays(it) else it }
            if (parameters == null) reader.propertyValue(if (name in RULES) dates.rule(this.value) else this.value)
        }

        override fun endProperty(name: String) = readable {
            val read = parameters?.let { dates.property(this.name, it, value) }
            if (read != null) {
                reader.componentBuilder!!.property(read)
            } else {
                parameters?.let { all ->
                    reader.startProperty(this.name)
                    // A TRIGGER that is a length of time: a zone means nothing to it, and ical4j 4 refuses one it does not know.
                    for ((key, text) in all) if (!key.equals("TZID", ignoreCase = true)) reader.parameter(key, text)
                    reader.propertyValue(value)
                }
                reader.endProperty(name)
            }
        }

        /** A date that is none as the kind of exception the parser takes. */
        private fun readable(read: () -> Unit) = try { read() } catch (e: ParseException) { throw IllegalArgumentException(e) }
    }

    private val RULES = setOf(Property.RRULE, Property.EXRULE)
    private val LENGTHS = setOf(Property.TRIGGER, Property.DURATION)
    private val WEEKS_AND_MORE = Regex("([+-]?P)(\\d{1,6})W(?:(\\d{1,6})D)?(T.+)?", RegexOption.IGNORE_CASE)

    /** A length of weeks and days, or weeks and a time, in days: ical4j 4 takes the weeks alone. Proton writes "two weeks before at 9:00" so (-P1W6DT15H). */
    private fun inDays(length: String): String = WEEKS_AND_MORE.matchEntire(length)?.let { read ->
        val (sign, weeks, days, time) = read.destructured
        if (days.isEmpty() && time.isEmpty()) null else "$sign${weeks.toInt() * 7 + (days.toIntOrNull() ?: 0)}D$time"
    } ?: length

    /** [rule] (without "RRULE:") as ical4j reads it; IllegalArgumentException when it is one of those that are not expanded. */
    fun recur(rule: String): ICalRule {
        require(rule.length <= RULE_LENGTH && COUNT.findAll(rule).none { (it.groupValues[1].toIntOrNull() ?: 0) < 1 }) { "a rule that is not expanded" }
        // An UNTIL is a moment on the clock the rule is stepped on, a date's its midnight.
        var until: ICalTime? = null
        val stepped = ICalDates(ICalZone::named).rule(rule) { until = it; DownloadTimes.rdateText(it.millis, allDay = false) }
        // Judged by what ical4j made of it: of two FREQ it takes the last, and its lists multiply, an entry named twice counting twice.
        val read = Recur<OffsetDateTime>(stepped)
        require(read.frequency.toString() !in TOO_OFTEN && read.count <= OCCURRENCES && read.maxCandidatesPerPeriod <= DATES_A_STEP) { "a rule that is not expanded" }
        return ICalRule(read, until)
    }
}

/** A rule the app expands ([ICalGuard.recur]), with its [until]; [count] is -1 without one. */
internal class ICalRule(private val recur: Recur<OffsetDateTime>, val until: ICalTime?) {
    val count: Int get() = recur.count

    /** Its occurrences in [from]..[to] for a series that starts at [seed], at most [most] of them, sorted. All of them UTC times, as the rule is stepped in UTC. */
    fun starts(seed: Long, from: Long, to: Long, most: Int = -1): List<Long> =
        recur.getDates(utc(seed), utc(from), utc(to), most).map { it.toInstant().toEpochMilli() }

    private fun utc(millis: Long): OffsetDateTime = Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC)
}
