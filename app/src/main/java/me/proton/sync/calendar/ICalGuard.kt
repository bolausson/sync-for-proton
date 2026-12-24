package me.proton.sync.calendar

import net.fortuna.ical4j.data.CalendarParserFactory
import net.fortuna.ical4j.data.ContentHandler
import net.fortuna.ical4j.data.DefaultContentHandler
import net.fortuna.ical4j.data.ParserException
import net.fortuna.ical4j.data.UnfoldingReader
import net.fortuna.ical4j.model.Calendar
import net.fortuna.ical4j.model.Component
import net.fortuna.ical4j.model.Recur
import net.fortuna.ical4j.model.TimeZoneRegistry
import net.fortuna.ical4j.model.TimeZoneRegistryFactory
import java.io.StringReader

/**
 * Stands before ical4j 3.x, which gets no more fixes, for what comes from other people's calendars (2.3.0).
 *
 * ical4j works out the changes of a time zone the text brings while it reads it, all of them from the zone's DTSTART on (GHSA-gcc9-8f3g-h5j8). A zone made
 * for that takes the app's whole memory: an OutOfMemoryError, which no catch of the sync takes, at every sync again. It does so only for a VTIMEZONE beside
 * the event, not for one inside it, and Proton never sends one: the parts of an event are merged into one VEVENT (CalendarDecryptor.mergeParts), which
 * only text made to break out of it leaves. So text with such a zone does not parse here. ical4j's own parser says where a component starts:
 * looked for in the text, a control character or a second FREQ hid one (review of 2.3.0).
 *
 * To our own expansions ([recur]) a rule is unreadable when ical4j would step it without end (a COUNT below 1, GHSA-mxfq-9m8g-9hr5), each second or minute, or
 * many times a day by its lists. Proton's own apps make none of these. An event's rule still reaches the phone's calendar as it is.
 */
internal object ICalGuard {

    private val COUNT = Regex("COUNT\\s*=\\s*([^;\\s]*)", RegexOption.IGNORE_CASE)
    private val TOO_OFTEN = setOf("SECONDLY", "MINUTELY")

    /** The most dates one step of a rule may name by its lists together, the most characters of a rule, and the most occurrences. */
    private const val DATES_A_STEP = 1000
    private const val RULE_LENGTH = 500
    private const val OCCURRENCES = 10_000

    /** [text] read by ical4j, with [zones] for its TZIDs (null: ical4j's own); ParserException when it does not parse, or brings a zone beside its events. */
    fun parse(text: String, zones: TimeZoneRegistry? = null): Calendar {
        var read: Calendar? = null
        val reader = DefaultContentHandler({ read = it }, zones ?: TimeZoneRegistryFactory.getInstance().createRegistry())
        CalendarParserFactory.getInstance().get().parse(UnfoldingReader(StringReader(text)), NoZoneBesideEvents(reader))
        return read ?: throw ParserException("no calendar", 0)
    }

    /** What ical4j's parser finds, passed on to [reader], but for a zone at the top level: the parser makes the exception a ParserException with its line. */
    private class NoZoneBesideEvents(private val reader: ContentHandler) : ContentHandler by reader {
        private var open = 0

        override fun startComponent(name: String) {
            check(open > 0 || !name.trim().equals(Component.VTIMEZONE, ignoreCase = true)) { "a time zone beside the events" }
            open++
            reader.startComponent(name)
        }

        override fun endComponent(name: String) {
            open--
            reader.endComponent(name)
        }
    }

    /** [rule] (without "RRULE:") as ical4j reads it; IllegalArgumentException when it is one of those that are not expanded. */
    fun recur(rule: String): Recur {
        require(rule.length <= RULE_LENGTH && COUNT.findAll(rule).none { (it.groupValues[1].toIntOrNull() ?: 0) < 1 }) { "a rule that is not expanded" }
        // Judged by what ical4j made of it: of two FREQ it takes the last, and its lists multiply, an entry named twice counting twice.
        return Recur(rule).also { read ->
            val lists = listOf(read.monthList, read.weekNoList, read.yearDayList, read.monthDayList, read.dayList, read.hourList, read.minuteList, read.secondList)
            val dates = lists.fold(1L) { all, list -> all * maxOf(1, list.size) }
            require(read.frequency.toString() !in TOO_OFTEN && read.count <= OCCURRENCES && dates <= DATES_A_STEP) { "a rule that is not expanded" }
        }
    }
}
