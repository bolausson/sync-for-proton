package me.proton.sync.calendar

import android.provider.CalendarContract.Events
import me.proton.sync.backup.IcsSerializer
import net.fortuna.ical4j.data.ParserException
import net.fortuna.ical4j.model.TimeZoneRegistryFactory
import net.fortuna.ical4j.model.component.VEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone

/**
 * What ical4j 4 would refuse, or read otherwise than 3.2.14 did, and the app still reads as before (B-141): beside IcalGoldenTest's corpus, found by running
 * 7,000 made-up texts and rules through both versions.
 */
class ICalDatesTest {

    private val zone = TimeZone.getDefault()

    @After
    fun restore() = TimeZone.setDefault(zone)

    private fun parse(vararg lines: String): VEvent = ICalGuard.parse(
        (listOf("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a") + lines + listOf("END:VEVENT", "END:VCALENDAR", "")).joinToString("\r\n")
    ).getComponents<VEvent>("VEVENT").single()

    private fun at(text: String) = Instant.parse(text).toEpochMilli()

    /** ical4j 4 refuses the whole event for a LINK or STRUCTURED-DATA without a VALUE, and takes GROUP.SUMMARY for the title. */
    @Test
    fun `a property ical4j 4 refuses, or takes for another, costs nobody the event`() {
        val lines = arrayOf("LINK:https://example.test/a,b", "STRUCTURED-DATA:x", "GROUP.SUMMARY:Not the title", "GROUP.DTSTART:20200101T000000Z", "SUMMARY:Lunch", "DTSTART:20260615T100000Z")
        val event = parse(*lines)
        assertEquals("Lunch", event.plainText("SUMMARY"))
        assertEquals(at("2026-06-15T10:00:00Z"), CalendarMapper.ical4jTimeColumns(event)[Events.DTSTART])
        val backup = IcsSerializer.serialize("-//t//t//EN", "", listOf(event), emptyMap())
        for (line in lines) assertTrue("$line in $backup", backup.contains("\r\n$line\r\n"))
    }

    @Test
    fun `a title with another VALUE than TEXT has no escapes in it`() {
        val event = parse("SUMMARY;VALUE=X-HTML:Lunch\\, then\\na walk", "LOCATION;VALUE=TEXT:Here\\, there", "DESCRIPTION;VALUE=text:So\\; so")
        assertEquals(
            listOf("Lunch, then\na walk", "Here, there", "So; so"), listOf(Events.TITLE, Events.EVENT_LOCATION, Events.DESCRIPTION).map { CalendarMapper.textColumns(event)[it] }
        )
    }

    @Test
    fun `an UNTIL without its T is its day, a day that is none is refused`() {
        assertEquals("FREQ=DAILY;UNTIL=20261231", CalendarMapper.rruleText(parse("RRULE:FREQ=DAILY;UNTIL=20261231225959Z")))
        for (line in listOf("DTSTART;VALUE=DATE:2026-06-15", "DTSTART;VALUE=DATE:", "RRULE:FREQ=DAILY;UNTIL=never", "EXDATE;VALUE=DATE:never")) {
            assertThrows(line, ParserException::class.java) { parse(line) }
        }
    }

    /** ical4j's own TimeZone keeps what it last worked out, and lost the summer time of every later event after one in the year 9999. */
    @Test
    fun `a time in the year 9999 leaves the zone as it is`() {
        parse("DTSTART;TZID=Europe/Berlin:99991231T235959")
        assertEquals(at("2026-07-01T10:00:00Z"), parse("DTSTART;TZID=Europe/Berlin:20260701T120000").times("DTSTART")!!.single().millis)
    }

    /** ical4j 4 also knows Windows' names; 3.2.14 did not, and the app reads such a time in the phone's zone. */
    @Test
    fun `a Windows zone name is no zone`() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        for (name in listOf("W. Europe Standard Time", "Eastern Standard Time", "UTC+12", "\"(UTC-11:00)Samoa\"", "Nowhere/Land")) {
            val start = parse("DTSTART;TZID=$name:20260701T120000").times("DTSTART")!!.single()
            assertNull(name, start.zone)
            assertEquals(name, at("2026-07-01T16:00:00Z"), start.millis)
        }
        assertEquals("Europe/Berlin", ICalZone.named("/mozilla.org/20050126_1/Europe/Berlin")!!.id)
        assertEquals("Europe/Brussels", ICalZone.named("Europe/Amsterdam")!!.id)
        for (own in listOf("CET", "EST", "America/Yellowknife")) assertEquals(own, ICalZone.named(own)!!.id)
    }

    /**
     * For a zone the phone's data lacks. Up to the middle of 2026, as this JVM's data may be older than ical4j's 2026e, and from then on where the clock changes by
     * a yearly rule for good. (4.5.2 cannot tell some rules: Cairo's Thursday at 24:00, Havana's, Gaza's by Ramadan.)
     */
    @Test
    fun `the zones ical4j brings have the rules java time gives them`() {
        val registry = TimeZoneRegistryFactory.getInstance().createRegistry()
        val settled = setOf("Europe/Berlin", "Europe/London", "Europe/Dublin", "America/New_York", "America/Santiago", "Australia/Sydney", "Australia/Lord_Howe", "Antarctica/Troll", "Asia/Kolkata", "UTC")
        // ical4j keeps every zone it has loaded, and IcalTimeZoneUpdatesTest has to see these three loaded for the first time.
        val leaveAlone = setOf("Pacific/Marquesas", "Atlantic/Azores", "Indian/Mauritius")
        val wrong = ArrayList<String>()
        var seen = 0
        for (id in knownZoneIds() - leaveAlone) {
            val brought = ICalZone.brought(registry.getTimeZone(id) ?: continue)
            seen++
            var t = Instant.parse("2015-01-01T00:00:00Z")
            val end = Instant.parse(if (id in settled) "2060-01-01T00:00:00Z" else "2026-07-01T00:00:00Z")
            while (t.isBefore(end)) {
                if (brought.getOffset(t) != ZoneId.of(id).rules.getOffset(t)) { wrong += "$id at $t"; break }
                t = t.plusSeconds(5 * 86_400 + 3_600)
            }
        }
        assertTrue("$seen zones", seen > 500)
        assertEquals(emptyList<String>(), wrong)
        assertNotNull(ICalZone.named("Europe/Kyiv"))
    }

    private fun event(vararg lines: String) = ICalGuard.parse(
        (listOf("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:a", "DTSTART;VALUE=DATE:20260615") + lines + listOf("END:VEVENT", "END:VCALENDAR", "")).joinToString("\r\n")
    ).getComponents<net.fortuna.ical4j.model.component.VEvent>("VEVENT").single()

    /** "Two weeks before at 9:00" of an all-day event, as Proton web and ReminderTriggers write it: ical4j 4 takes the weeks and drops the rest (review of B-141). */
    @Test
    fun `weeks with days and a time`() {
        for ((written, read) in listOf("-P1W6DT15H" to "-P13DT15H", "P1W2DT3H" to "P9DT3H", "-P2WT9H" to "-P14DT9H", "-P1W2D" to "-P9D", "-P1W" to "-P1W", "-P1DT15H" to "-P1DT15H", "-PT15M" to "-PT15M")) {
            val alarm = event("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:$written", "END:VALARM").alarms.single()
            assertEquals(written, read, alarm.first("TRIGGER")!!.value)
        }
        assertEquals("P9DT3H", event("DURATION:P1W2DT3H").first("DURATION")!!.value)
        assertEquals("a title is no length", "P1W2DT3H", event("SUMMARY:P1W2DT3H").plainText("SUMMARY"))
        // The same through a backup's own reminders.
        val backedUp = event("SUMMARY:x").also { me.proton.sync.backup.IcsSerializer.addReminders(it, listOf(me.proton.sync.api.models.EventNotification(1, "-P1W6DT15H"))) }
        assertEquals("-P13DT15H", backedUp.alarms.single().first("TRIGGER")!!.value)
    }

    @Test
    fun `a title keeps the spaces of its own at its ends`() {
        assertEquals("\u00a0Lunch\u3000", event("SUMMARY:\u00a0Lunch\u3000").plainText("SUMMARY"))
        assertEquals("Lunch", event("SUMMARY: Lunch \t").plainText("SUMMARY"))
    }

    /** What 3.2.14 read and 4.5.2 refuses, the whole event with it (review of B-141). */
    @Test
    fun `blanks in BYDAY, a participant's type, a trigger in an unknown zone`() {
        for (rule in listOf("FREQ=WEEKLY;BYDAY=MO ;WKST=SU", "FREQ=WEEKLY;BYDAY= MO", "FREQ=MONTHLY;BYDAY=1 MO", "FREQ=WEEKLY;BYDAY=MO, TU")) {
            assertEquals(rule, event("RRULE:${rule.replace(" ", "")}").first("RRULE")!!.value, event("RRULE:$rule").first("RRULE")!!.value)
            assertTrue(rule, ICalGuard.recur(rule).starts(1_781_517_600_000L, 1_781_517_600_000L, 1_790_000_000_000L, 5).isNotEmpty())
        }
        assertEquals("x", event("PARTICIPANT-TYPE:ACTIVE", "SUMMARY:x").plainText("SUMMARY"))
        assertEquals(listOf(15 to 1), CalendarMapper.alarmReminders(event("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER;TZID=Nowhere/Land:-PT15M", "END:VALARM")))
    }

    /** An alarm of whole days or weeks was "15 minutes before", in every version: only where Proton gives no reminders of its own. */
    @Test
    fun `an alarm days before`() {
        for ((length, minutes) in listOf("-P1D" to 1440, "-P1W" to 10_080, "-P2W" to 20_160, "-P1DT15H" to 2340, "-P1W6DT15H" to 19_620, "-PT15M" to 15, "PT0S" to 0,
            // After the start, as Proton's own reminders are read: "9:00 on the day" of an all-day event rang at 15:00 of the day before.
            "PT9H" to -540, "P1D" to -1440, "PT15M" to -15)) {
            assertEquals(length, listOf(minutes to 1), CalendarMapper.alarmReminders(event("BEGIN:VALARM", "ACTION:DISPLAY", "TRIGGER:$length", "END:VALARM")))
        }
    }
}
