package me.proton.sync.backup

import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import me.proton.sync.calendar.LocalTimes
import me.proton.sync.calendar.VtimezoneRules
import me.proton.sync.contacts.PhoneFields
import net.fortuna.ical4j.data.CalendarBuilder
import net.fortuna.ical4j.model.Calendar
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.component.VEvent
import net.fortuna.ical4j.model.component.VTimeZone
import net.fortuna.ical4j.model.property.DateProperty
import net.fortuna.ical4j.model.property.ExDate
import net.fortuna.ical4j.model.property.RecurrenceId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone

/**
 * The events of the phone's copy (PhoneCopyEvents, 2.2.10): made-up event rows as the calendar storage holds them, to the
 * lines of the file, and back through ical4j as another program reads them, whose instants must be the rows'. Every name,
 * title and address is made up.
 */
class PhoneCopyEventsTest {

    private val berlin = "Europe/Berlin"
    private val hour = 3_600_000L
    private val day = 86_400_000L

    /** The instant of a local time, as a calendar app on the phone stores it. */
    private fun at(local: String, zone: String = berlin): Long = LocalDateTime.parse(local).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()

    private fun date(text: String): Long = LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    /** What the reader asks only for the columns the writer selects: any other fails the test. */
    private fun columns(allowed: Array<String>, values: Map<String, Any?>) = PhoneFields.Row { column ->
        assertTrue("$column is not selected", column in allowed)
        values[column]?.toString()
    }

    private fun row(id: Long, vararg values: Pair<String, Any?>): PhoneCopyEvents.Row = PhoneCopyEvents.Row(
        columns(
            PhoneCopyEvents.COLUMNS,
            mapOf<String, Any?>(
                Events._ID to id, Events.CALENDAR_ID to 1, Events._SYNC_ID to "proton-$id", Events.UID_2445 to "uid-$id@example.test",
                Events.EVENT_TIMEZONE to berlin, Events.ALL_DAY to 0, Events.STATUS to 1, Events.AVAILABILITY to 0,
            ) + values
        )
    )

    private fun details(
        title: String? = "Sample", description: String? = null, location: String? = null,
        reminders: List<PhoneCopyEvents.Reminder> = emptyList(), guests: List<PhoneCopyEvents.Guest> = emptyList(),
    ) = PhoneCopyEvents.Details(
        columns(PhoneCopyEvents.TEXT_COLUMNS, mapOf(Events.TITLE to title, Events.DESCRIPTION to description, Events.EVENT_LOCATION to location)),
        reminders, guests
    )

    private fun reminder(minutes: Any?, method: Int = Reminders.METHOD_ALERT) =
        PhoneCopyEvents.Reminder(columns(PhoneCopyEvents.REMINDER_COLUMNS, mapOf(Reminders.MINUTES to minutes, Reminders.METHOD to method)))

    private fun guest(address: String?, name: String? = null, status: Int = 0, type: Int = Attendees.TYPE_REQUIRED) = PhoneCopyEvents.Guest(
        columns(
            PhoneCopyEvents.GUEST_COLUMNS,
            mapOf(Attendees.ATTENDEE_EMAIL to address, Attendees.ATTENDEE_NAME to name, Attendees.ATTENDEE_STATUS to status, Attendees.ATTENDEE_TYPE to type)
        )
    )

    private fun calendar(name: String? = "Work, mostly", owner: String? = "me@example.test") = PhoneCopyEvents.Calendar(
        columns(PhoneCopyEvents.CALENDAR_COLUMNS, mapOf(Calendars._ID to 1, Calendars.CALENDAR_DISPLAY_NAME to name, Calendars.OWNER_ACCOUNT to owner))
    )

    private val stamp = "20261221T120000Z"

    private fun file(
        vararg rows: PhoneCopyEvents.Row, calendar: PhoneCopyEvents.Calendar? = null, details: (PhoneCopyEvents.Row) -> PhoneCopyEvents.Details = { details() },
    ): String {
        val plan = PhoneCopyEvents.plan(rows.toList())
        return plan.head + plan.events.joinToString("") { PhoneCopyEvents.text(it, details(it.row), calendar, stamp) } + PhoneCopyEvents.END
    }

    /**
     * The file as another program reads it: ical4j with the definitions the file brings, and nothing of the app's. In UTC,
     * for ical4j looks a local time up in the machine's own zone first, and misses the hour that zone skips in spring.
     */
    private fun read(file: String): Calendar {
        val here = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            return CalendarBuilder().build(StringReader(file))
        } finally {
            TimeZone.setDefault(here)
        }
    }

    private fun events(file: String): List<VEvent> = read(file).getComponents<VEvent>("VEVENT").toList()

    /** The unfolded lines of the only event but BEGIN, END, UID, DTSTAMP and what [details] gives every one here. */
    private fun lines(file: String): List<String> {
        val all = file.replace("\r\n ", "").split("\r\n")
        return all.subList(all.indexOf("BEGIN:VEVENT") + 1, all.indexOf("END:VEVENT"))
            .filterNot { it.startsWith("UID:") || it.startsWith("DTSTAMP:") || it == "SUMMARY:Sample" || it == "STATUS:CONFIRMED" || it == "TRANSP:OPAQUE" }
    }

    private fun VEvent.start(): Long = startDate.date.time
    private fun VEvent.end(): Long = getEndDate(true).date.time
    private fun VEvent.exdates(): List<Long> = getProperties<ExDate>("EXDATE").flatMap { e -> e.dates.map { it.time } }
    private fun VEvent.occurrence(): Long = (getProperty<Property>("RECURRENCE-ID") as RecurrenceId).date.time

    // ---- The whole event --------------------------------------------------------------------------------------------

    @Test
    fun `an event with everything reads back as it was`() {
        val start = at("2026-08-21T20:00:00")
        val description = "Grüße aus Köln 🎉, mit; allem\nund \\ einer zweiten Zeile ".repeat(12).trim()
        val file = file(
            row(5, Events.DTSTART to start, Events.DTEND to start + 2 * hour, Events.AVAILABILITY to 1, Events.ORGANIZER to "me@example.test"),
            calendar = calendar(),
        ) {
            details(
                "Dinner, at last; with everybody 🍝", description, "Sample Street 1, Köln",
                listOf(reminder(15), reminder(1440, Reminders.METHOD_EMAIL), reminder(15), reminder(-540), reminder(-1), reminder(null)),
                listOf(
                    guest("me@example.test", "Me", 1), guest("bo@example.test", "Bo \"the\" Sample; friend", 1),
                    guest("cy@example.test", null, 2, Attendees.TYPE_OPTIONAL), guest("di@example.test", "di@example test", 4),
                    guest("BO@example.test", "Bo again", 2), guest("nobody", "No address", 1), guest(null),
                ),
            )
        }
        assertTrue("no line is longer than 75 octets", file.split("\r\n").all { it.toByteArray().size <= 75 })
        assertFalse("a file with a METHOD can be taken for an invitation", file.contains("METHOD"))
        assertFalse(file.contains("RSVP"))
        val event = events(file).single()
        assertEquals("uid-5@example.test", event.uid.value)
        assertEquals("Dinner, at last; with everybody 🍝", event.summary.value)
        assertEquals(description, event.description.value)
        assertEquals("Sample Street 1, Köln", event.location.value)
        assertEquals(start, event.start())
        assertEquals(start + 2 * hour, event.end())
        assertEquals(
            listOf(
                "DTSTART;TZID=Europe/Berlin:20260821T200000", "DTEND;TZID=Europe/Berlin:20260821T220000",
                "SUMMARY:Dinner\\, at last\\; with everybody 🍝",
            ),
            lines(file).take(3)
        )
        assertEquals(
            listOf(
                "LOCATION:Sample Street 1\\, Köln", "CATEGORIES:Work\\, mostly", "TRANSP:TRANSPARENT",
                "ORGANIZER;SCHEDULE-AGENT=NONE;CN=Me:mailto:me@example.test",
                "ATTENDEE;SCHEDULE-AGENT=NONE;CN=\"Bo the Sample; friend\";ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED:mailto:bo@example.test",
                "ATTENDEE;SCHEDULE-AGENT=NONE;CN=cy@example.test;ROLE=OPT-PARTICIPANT;PARTSTAT=DECLINED:mailto:cy@example.test",
                "ATTENDEE;SCHEDULE-AGENT=NONE;CN=di@example.test;ROLE=REQ-PARTICIPANT;PARTSTAT=TENTATIVE:mailto:di@example.test",
            ),
            lines(file).filter { it.startsWith("LOC") || it.startsWith("CAT") || it.startsWith("TRANSP") || it.startsWith("ORG") || it.startsWith("ATT") }
        )
        // An alert and an email each once, one after the start as the all-day reminders are, and the default one at the start.
        assertEquals(
            listOf("DISPLAY -PT15M", "EMAIL -P1D", "DISPLAY PT9H", "DISPLAY PT0S"),
            Regex("ACTION:(\\w+)\r\nTRIGGER:(\\S+)").findAll(file).map { "${it.groupValues[1]} ${it.groupValues[2]}" }.toList()
        )
        assertEquals(4, event.alarms.size)
        assertTrue(event.alarms.all { it.description.value == event.summary.value })
        assertTrue(file.startsWith("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Sync for Proton//Sync for Proton//EN\r\nCALSCALE:GREGORIAN\r\nBEGIN:VTIMEZONE\r\n"))
        assertTrue(file.endsWith("END:VEVENT\r\nEND:VCALENDAR\r\n"))
    }

    @Test
    fun `a reminder is said in days, hours and minutes, however long before`() {
        val triggers = listOf(1, 60, 90, 1440, 10_080, 10_080 - 540, 20_160 + 61, -60, -1500).map { minutes ->
            val file = file(row(5, Events.DTSTART to at("2026-08-21T20:00:00"))) { details(reminders = listOf(reminder(minutes))) }
            // The same length for a reader of RFC 5545, whose durations java.time reads too.
            val trigger = Regex("TRIGGER:(\\S+)").find(file)!!.groupValues[1]
            assertEquals(-minutes.toLong(), java.time.Duration.parse(trigger).toMinutes())
            trigger
        }
        assertEquals(listOf("-PT1M", "-PT1H", "-PT1H30M", "-P1D", "-P7D", "-P6DT15H", "-P14DT1H1M", "PT1H", "P1DT1H"), triggers)
    }

    @Test
    fun `an event nobody else is in names nobody`() {
        val start = at("2026-08-21T20:00:00")
        fun people(organizer: String?, vararg guests: PhoneCopyEvents.Guest, owner: String? = "me@example.test") = lines(
            file(row(5, Events.DTSTART to start, Events.DTEND to start, Events.ORGANIZER to organizer), calendar = calendar(null, owner)) {
                details(guests = guests.toList())
            }
        ).filter { it.startsWith("ORGANIZER") || it.startsWith("ATTENDEE") }
        assertEquals(emptyList<String>(), people("me@example.test"))
        // Android gives the calendar's owner a guest row of its own, and every event an organiser.
        assertEquals(emptyList<String>(), people("me@example.test", guest("Me@example.test")))
        assertEquals(emptyList<String>(), people("someone", guest("me@example.test")))
        // An invitation: somebody else's event with the account's answer.
        assertEquals(
            listOf(
                "ORGANIZER;SCHEDULE-AGENT=NONE;CN=bo@example.test:mailto:bo@example.test",
                "ATTENDEE;SCHEDULE-AGENT=NONE;CN=me@example.test;ROLE=REQ-PARTICIPANT;PARTSTAT=ACCEPTED:mailto:me@example.test",
            ),
            people("bo@example.test", guest("me@example.test", status = 1))
        )
        // An organiser that is a bare name, from an older version, is the calendar's owner.
        assertEquals("ORGANIZER;SCHEDULE-AGENT=NONE;CN=me@example.test:mailto:me@example.test", people("someone", guest("bo@example.test")).first())
        assertEquals(
            listOf("ATTENDEE;SCHEDULE-AGENT=NONE;CN=bo@example.test;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION:mailto:bo@example.test"),
            people(null, guest("bo@example.test"), owner = "local"),
        )
    }

    @Test
    fun `no calendar server the file goes to writes to anybody`() {
        // RFC 6638: a server invites the guests of an event stored there whose ORGANIZER is its user, unless each says it is
        // not to. The file has no METHOD, which it does not look at anyway.
        val file = file(row(5, Events.DTSTART to seriesStart, Events.DTEND to seriesStart + hour, Events.ORGANIZER to "me@example.test"), calendar = calendar()) {
            details(guests = listOf(guest("bo@example.test"), guest("cy@example.test")))
        }
        val people = events(file).single().properties.filter { it.name == "ORGANIZER" || it.name == "ATTENDEE" }
        assertEquals(3, people.size)
        for (one in people) assertEquals(one.toString(), "NONE", one.getParameter<net.fortuna.ical4j.model.Parameter>("SCHEDULE-AGENT")?.value)
    }

    @Test
    fun `status and availability are the row's, and none where it has none`() {
        val start = at("2026-08-21T20:00:00")
        fun stateOf(status: Any?, availability: Any?) =
            file(row(5, Events.DTSTART to start, Events.STATUS to status, Events.AVAILABILITY to availability)).split("\r\n")
                .filter { it.startsWith("STATUS") || it.startsWith("TRANSP") }
        assertEquals(listOf("STATUS:TENTATIVE", "TRANSP:OPAQUE"), stateOf(0, 2))
        assertEquals(listOf("STATUS:CONFIRMED", "TRANSP:TRANSPARENT"), stateOf(1, 1))
        assertEquals(emptyList<String>(), stateOf(null, null))
    }

    @Test
    fun `an event cancelled as a whole is not brought back, and counts as nothing`() {
        // Android shows none, and Proton web reads no STATUS: it would be there again.
        val meeting = row(5, Events.DTSTART to seriesStart, Events.STATUS to 2)
        val plan = PhoneCopyEvents.plan(listOf(meeting, series(6, Events.STATUS to 2), gone(12, 6, week(1)), row(7, Events.DTSTART to seriesStart)))
        assertEquals(listOf(7L), plan.events.map { it.row.id })
        assertEquals(emptyList<Long>(), plan.failed)
        assertEquals("nor one that could not be read", emptyList<Long>(), PhoneCopyEvents.plan(listOf(row(5, Events.STATUS to 2))).failed)
        // A changed day of such a series is there by itself, as on the phone.
        val day = events(file(series(6, Events.STATUS to 2), edit(11, 6, week(2)))).single()
        assertEquals(week(2), day.start())
        assertNotEquals("uid-6@example.test", day.uid.value)
    }

    // ---- Times ------------------------------------------------------------------------------------------------------

    @Test
    fun `an all-day event is dates, whatever clock change it spans`() {
        fun times(vararg values: Pair<String, Any?>) = lines(file(row(5, Events.ALL_DAY to 1, Events.EVENT_TIMEZONE to "UTC", *values)))
        // The weekend the clocks go forward, and the one they go back.
        assertEquals(
            listOf("DTSTART;VALUE=DATE:20260328", "DTEND;VALUE=DATE:20260330"),
            times(Events.DTSTART to date("2026-03-28"), Events.DTEND to date("2026-03-30"))
        )
        val file = file(row(5, Events.ALL_DAY to 1, Events.EVENT_TIMEZONE to "UTC", Events.DTSTART to date("2026-10-24"), Events.DTEND to date("2026-10-27")))
        val event = events(file).single()
        assertEquals("20261024", event.startDate.value)
        assertEquals("20261027", event.endDate.value)
        assertFalse(file.contains("VTIMEZONE"))
        // Never shorter than a day, and a part of a day is a day.
        for (end in listOf<Pair<String, Any?>>(Events.DTEND to date("2026-03-28"), Events.DTEND to null, Events.DURATION to "PT3600S", Events.DURATION to "P1D")) {
            assertEquals(listOf("DTSTART;VALUE=DATE:20260328", "DTEND;VALUE=DATE:20260329"), times(Events.DTSTART to date("2026-03-28"), end))
        }
        assertEquals("DTEND;VALUE=DATE:20260331", times(Events.DTSTART to date("2026-03-28"), Events.DURATION to "P3D")[1])
        // A birthday from before Android's epoch.
        assertEquals(
            listOf("DTSTART;VALUE=DATE:19500315", "DTEND;VALUE=DATE:19500316", "RRULE:FREQ=YEARLY"),
            times(Events.DTSTART to date("1950-03-15"), Events.DURATION to "P1D", Events.RRULE to "FREQ=YEARLY")
        )
    }

    @Test
    fun `the end is the DTEND, or the length where Android keeps that`() {
        val start = at("2026-08-21T20:00:00")
        fun end(vararg values: Pair<String, Any?>) = lines(file(row(5, Events.DTSTART to start, *values))).drop(1)
        assertEquals(listOf("DTEND;TZID=Europe/Berlin:20260821T213000"), end(Events.DTEND to start + 90 * 60_000))
        assertEquals(listOf("DTEND;TZID=Europe/Berlin:20260821T213000"), end(Events.DURATION to "P5400S"))
        // No length at all, and an end before the start, which Android shows as none.
        assertEquals(emptyList<String>(), end())
        assertEquals(emptyList<String>(), end(Events.DTEND to start - hour))
        // One that starts before Android's epoch and says no end does not end there.
        assertEquals(listOf("DTSTART:19690721T025600Z"), lines(file(row(5, Events.DTSTART to Instant.parse("1969-07-21T02:56:00Z").toEpochMilli(), Events.EVENT_TIMEZONE to "UTC"))))
        // A flight: where it lands.
        assertEquals(
            listOf("DTEND;TZID=America/New_York:20260821T230000"),
            end(Events.DTEND to at("2026-08-21T23:00:00", "America/New_York"), Events.EVENT_END_TIMEZONE to "America/New_York")
        )
        assertEquals(listOf("DTEND;TZID=Europe/Berlin:20260821T210000"), end(Events.DTEND to start + hour, Events.EVENT_END_TIMEZONE to "UTC"))
    }

    @Test
    fun `an hour a clock change repeats is written in UTC, so that no reader takes the other one`() {
        // 2026-10-25, 03:00 CEST becomes 02:00 CET: 02:30 comes twice.
        val first = Instant.parse("2026-10-25T00:30:00Z").toEpochMilli()
        val second = first + hour
        assertEquals(listOf("DTSTART:20261025T003000Z", "DTEND:20261025T013000Z"), lines(file(row(5, Events.DTSTART to first, Events.DTEND to second))))
        assertEquals(
            listOf("DTSTART;TZID=Europe/Berlin:20261025T013000", "DTEND;TZID=Europe/Berlin:20261025T033000"),
            lines(file(row(5, Events.DTSTART to first - hour, Events.DTEND to second + hour)))
        )
        for ((start, end) in listOf(first to second, second to second + hour, first - hour to first, first - hour to second)) {
            val event = events(file(row(5, Events.DTSTART to start, Events.DTEND to end))).single()
            assertEquals(start, event.start())
            assertEquals(end, event.end())
        }
        // A series keeps its zone, whose clock its occurrences follow, and says its length instead of its end.
        val series = lines(file(row(5, Events.DTSTART to first - hour, Events.DURATION to "P7200S", Events.RRULE to "FREQ=YEARLY")))
        assertEquals(listOf("DTSTART;TZID=Europe/Berlin:20261025T013000", "DURATION:PT7200S", "RRULE:FREQ=YEARLY"), series)
    }

    @Test
    fun `a zone keeps its name and brings its definition, once, from the year before its first event`() {
        val summer = at("2026-08-21T20:00:00", "Europe/Amsterdam")
        val winter = at("2015-01-10T09:00:00", "Europe/Amsterdam")
        val file = file(
            row(5, Events.DTSTART to summer, Events.DTEND to summer + hour, Events.EVENT_TIMEZONE to "Europe/Amsterdam"),
            row(6, Events.DTSTART to winter, Events.DTEND to winter + hour, Events.EVENT_TIMEZONE to "Europe/Amsterdam"),
            row(7, Events.DTSTART to summer, Events.DTEND to summer + hour, Events.EVENT_TIMEZONE to "UTC"),
            row(8, Events.DTSTART to summer, Events.DTEND to summer + hour, Events.EVENT_TIMEZONE to "Asia/Kolkata"),
        )
        // ical4j calls Amsterdam Brussels when it is left to itself.
        assertFalse(file.contains("Brussels"))
        assertEquals(listOf("Asia/Kolkata", "Europe/Amsterdam"), read(file).getComponents<VTimeZone>("VTIMEZONE").map { it.timeZoneId.value })
        val events = events(file)
        assertEquals(listOf(summer, winter, summer, summer), events.map { it.start() })
        assertEquals(listOf("Europe/Amsterdam", "Europe/Amsterdam", null, "Asia/Kolkata"), events.map { it.startDate.timeZone?.id })
        assertTrue(file.contains("DTSTART:20260821T180000Z\r\n"))
    }

    @Test
    fun `every zone of the phone gives its instants back`() {
        val instants = listOf("2026-01-15T11:00:00Z", "2026-07-15T11:00:00Z", "2027-03-28T00:30:00Z", "2026-11-15T23:59:00Z").map { Instant.parse(it).toEpochMilli() }
        val zones = ZoneId.getAvailableZoneIds().filter { '/' in it && !it.startsWith("Etc/") && !it.startsWith("SystemV/") }.sorted()
        assertTrue("${zones.size} zones", zones.size > 400)
        // Their definitions are right; ical4j 3.2.14 reads summer times of half an hour and of two hours wrong (DownloadTimes).
        val misread = setOf("Antarctica/Troll", "Australia/LHI", "Australia/Lord_Howe")
        val wrong = ArrayList<String>()
        for (zone in zones) {
            val rows = instants.mapIndexed { i, t -> row(i + 1L, Events.DTSTART to t, Events.DTEND to t + hour, Events.EVENT_TIMEZONE to zone) }
            val file = file(*rows.toTypedArray())
            // By the definition the file brings, with the app's own reader of RFC 5545's rules, and by the zone's name.
            val definition = file.substring(0, file.indexOf("BEGIN:VEVENT")) + "END:VCALENDAR\r\n"
            val brought = if ("VTIMEZONE" in definition) VtimezoneRules.build(definition).rules else null
            val local = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
            for ((how, rules) in listOf("its definition" to brought, "its name" to ZoneId.of(zone).rules)) {
                val read = Regex("DTSTART(?:;TZID=([^:\r]+))?:(\\d{8}T\\d{6})(Z?)\r").findAll(file.substring(file.indexOf("BEGIN:VEVENT"))).map { m ->
                    val time = LocalDateTime.parse(m.groupValues[2], local)
                    if (m.groupValues[3] == "Z") time.toInstant(ZoneOffset.UTC).toEpochMilli() else LocalTimes.toInstant(time, rules!!).toEpochMilli()
                }.toList()
                if (read != instants) wrong += "$zone by $how: ${read.map(Instant::ofEpochMilli)}"
            }
            val read = events(file).map { it.start() }
            if (read != instants && zone !in misread) wrong += "$zone by ical4j: ${read.map(Instant::ofEpochMilli)}"
        }
        assertEquals("", wrong.joinToString("\n"))
    }

    @Test
    fun `a zone the phone does not know is read as UTC, as Android reads it, and so is an offset`() {
        val start = Instant.parse("2026-08-21T18:00:00Z").toEpochMilli()
        for (zone in listOf("Mars/Olympus_Mons", null, "", "UTC", "Etc/UTC", "GMT", "GMT+02:00", "Etc/GMT-2")) {
            assertEquals("$zone", listOf("DTSTART:20260821T180000Z"), lines(file(row(5, Events.DTSTART to start, Events.EVENT_TIMEZONE to zone))))
        }
        // A series in an offset: UTC says the same while both have the same day.
        fun series(zone: String, start: String, rule: String) = lines(
            file(row(5, Events.DTSTART to Instant.parse(start).toEpochMilli(), Events.DURATION to "P3600S", Events.EVENT_TIMEZONE to zone, Events.RRULE to rule))
        )
        assertEquals("DTSTART:20260824T080000Z", series("GMT+02:00", "2026-08-24T08:00:00Z", "FREQ=WEEKLY;BYDAY=MO")[0])
        // Monday 05:00 there is Sunday 19:00 in UTC, and the rule says Monday.
        assertEquals("DTSTART;TZID=Etc/GMT-10:20260824T050000", series("GMT+10:00", "2026-08-23T19:00:00Z", "FREQ=WEEKLY;BYDAY=MO")[0])
        assertEquals("DTSTART;TZID=\"GMT+05:30\":20260824T050000", series("GMT+05:30", "2026-08-23T23:30:00Z", "FREQ=WEEKLY;BYDAY=MO")[0])
        assertEquals("DTSTART;TZID=Etc/GMT-2:20260824T100000", series("GMT+02:00", "2026-08-24T08:00:00Z", "FREQ=DAILY;BYHOUR=10,12")[0])
        val monday = events(file(row(5, Events.DTSTART to Instant.parse("2026-08-23T19:00:00Z").toEpochMilli(), Events.DURATION to "P3600S", Events.EVENT_TIMEZONE to "GMT+10:00", Events.RRULE to "FREQ=WEEKLY;BYDAY=MO"))).single()
        assertEquals(Instant.parse("2026-08-23T19:00:00Z").toEpochMilli(), monday.start())
    }

    // ---- Series -----------------------------------------------------------------------------------------------------

    private val seriesStart = at("2026-08-03T09:00:00")

    /** A weekly series on Mondays, 09:00 in Berlin, as the download writes it. */
    private fun series(id: Long, vararg values: Pair<String, Any?>) = row(
        id, Events.DTSTART to seriesStart, Events.DURATION to "P3600S", Events.RRULE to "FREQ=WEEKLY;BYDAY=MO;UNTIL=20261231T225959Z", *values
    )

    private fun week(n: Int): Long = at(LocalDateTime.parse("2026-08-03T09:00:00").plusWeeks(n.toLong()).toString() + ":00")

    private fun edit(id: Long, of: Long, instance: Long, vararg values: Pair<String, Any?>) = row(
        id, Events.UID_2445 to "uid-$of@example.test", Events.ORIGINAL_ID to of, Events.ORIGINAL_SYNC_ID to "proton-$of", Events.ORIGINAL_INSTANCE_TIME to instance,
        Events.DTSTART to instance, Events.DTEND to instance + hour, *values
    )

    /** An occurrence cancelled in a calendar app, or the download's row for one of Proton's exclusions. */
    private fun gone(id: Long, of: Long, instance: Long, vararg values: Pair<String, Any?>) =
        edit(id, of, instance, Events._SYNC_ID to null, Events.UID_2445 to null, Events.STATUS to 2, *values)

    @Test
    fun `a series with an edit and cancelled days reads back as one`() {
        val moved = week(2) + 5 * hour
        val file = file(
            edit(11, 5, week(2), Events.DTSTART to moved, Events.DTEND to moved + 2 * hour),
            gone(12, 5, week(1)), gone(13, 5, week(13)),
            series(5, Events.EXDATE to "20260810T090000,20260907T090000"),
        ) { details(if (it.id == 11L) "Moved" else "Weekly") }
        assertEquals(
            listOf(
                "DTSTART;TZID=Europe/Berlin:20260803T090000", "DTEND;TZID=Europe/Berlin:20260803T100000",
                "RRULE:FREQ=WEEKLY;BYDAY=MO;UNTIL=20261231T225959Z", "EXDATE;TZID=Europe/Berlin:20260810T090000",
                "EXDATE;TZID=Europe/Berlin:20260907T090000", "EXDATE;TZID=Europe/Berlin:20261102T090000", "SUMMARY:Weekly",
            ),
            lines(file)
        )
        val (master, edit) = events(file)
        assertEquals("the series and its edit are one by their UID", "uid-5@example.test", master.uid.value)
        assertEquals("uid-5@example.test", edit.uid.value)
        assertEquals(listOf(week(1), week(5), week(13)), master.exdates())
        assertEquals(week(2), edit.occurrence())
        assertTrue(file.contains("RECURRENCE-ID;TZID=Europe/Berlin:20260817T090000\r\n"))
        assertEquals(moved, edit.start())
        assertEquals("Moved", edit.summary.value)
        assertFalse("a cancelled day is no event of its own", file.contains("STATUS:CANCELLED"))
    }

    @Test
    fun `an edit shows, whatever else hides its day, and Proton's own cancelled edit hides one`() {
        val file = file(series(5, Events.EXDATE to "20260817T090000"), gone(12, 5, week(2)), edit(11, 5, week(2)), gone(14, 5, week(3), Events._SYNC_ID to "proton-14"))
        assertEquals(listOf(week(3)), events(file).first().exdates())
        assertEquals(2, events(file).size)
    }

    @Test
    fun `an all-day series has dates throughout`() {
        val file = file(
            row(5, Events.ALL_DAY to 1, Events.EVENT_TIMEZONE to "UTC", Events.DTSTART to date("2026-10-23"), Events.DURATION to "P172800S", Events.RRULE to "FREQ=DAILY;COUNT=5", Events.EXDATE to "20261024"),
            gone(12, 5, date("2026-10-25"), Events.ALL_DAY to 1),
            edit(11, 5, date("2026-10-26"), Events.ORIGINAL_SYNC_ID to null, Events.ALL_DAY to 1, Events.EVENT_TIMEZONE to "UTC", Events.DTSTART to date("2026-10-27"), Events.DTEND to date("2026-10-28")),
        )
        assertEquals(
            listOf("DTSTART;VALUE=DATE:20261023", "DTEND;VALUE=DATE:20261025", "RRULE:FREQ=DAILY;COUNT=5", "EXDATE;VALUE=DATE:20261024", "EXDATE;VALUE=DATE:20261025"),
            lines(file)
        )
        assertTrue(file.contains("DTSTART;VALUE=DATE:20261027\r\nDTEND;VALUE=DATE:20261028\r\nRECURRENCE-ID;VALUE=DATE:20261026\r\n"))
    }

    @Test
    fun `the extra dates of a series with a rule are the event's own time`() {
        // As the download writes them (UTC times, the start among those of a series without a rule), and as Proton's text
        // stood there through 2.2.9 (a local time), in Android's own form with a zone, and a period.
        for (column in listOf("20260805T160000Z", "20260805T180000", "America/New_York;20260805T120000", "20260805T160000Z/PT2H")) {
            assertEquals(column, "RDATE;TZID=Europe/Berlin:20260805T180000", lines(file(series(5, Events.RDATE to column))).single { it.startsWith("RDATE") })
        }
    }

    @Test
    fun `a series of extra dates alone is one event for each day it has left`() {
        // Proton web reads no RDATE, so it would take the first day only, and it refuses a changed day of such a series and an
        // EXDATE of it, the whole file with it.
        val first = seriesStart
        val (second, third) = at("2026-08-05T18:00:00") to at("2026-08-12T18:00:00")
        val alone = arrayOf(Events.RRULE to null, Events.RDATE to "20260803T070000Z,20260805T160000Z,20260812T160000Z")
        val file = file(series(5, *alone))
        val days = events(file)
        assertEquals(listOf(first, second, third), days.map { it.start() })
        assertEquals("each as long as the series' occurrences", listOf(hour, hour, hour), days.map { it.end() - it.start() })
        val own = file.substringAfter("BEGIN:VEVENT")
        for (line in listOf("RDATE", "EXDATE", "RECURRENCE-ID", "RRULE")) assertFalse(line, own.contains("\r\n$line"))
        // Never the series' own UID: importing one day would write it over the series Proton still has.
        assertEquals(3, days.map { it.uid.value }.toSet().size)
        assertFalse(days.any { it.uid.value == "uid-5@example.test" })
        assertEquals("the same in every copy", days.map { it.uid.value }, events(file(series(5, *alone))).map { it.uid.value })
        // Without the days that are cancelled, by a row or by the EXDATE column; a changed one is there as it is now.
        assertEquals(listOf(second), events(file(series(5, *alone, Events.EXDATE to "20260812T180000"), gone(12, 5, first))).map { it.start() })
        val moved = events(file(series(5, *alone), edit(11, 5, second, Events.DTSTART to second + 2 * hour, Events.DTEND to second + 3 * hour)))
        assertEquals(listOf(first, third, second + 2 * hour), moved.map { it.start() })
        assertEquals(3, moved.map { it.uid.value }.toSet().size)
        val nothing = PhoneCopyEvents.plan(listOf(series(5, *alone), gone(12, 5, first), gone(13, 5, second), gone(14, 5, third)))
        assertEquals("a series with no day left shows nowhere", 0, nothing.events.size + nothing.failed.size)
        // All-day ones are whole days.
        val dates = lines(file(row(5, Events.ALL_DAY to 1, Events.EVENT_TIMEZONE to "UTC", Events.DTSTART to date("2026-10-23"), Events.DURATION to "P2D", Events.RDATE to "20261030")))
        assertEquals(listOf("DTSTART;VALUE=DATE:20261023", "DTEND;VALUE=DATE:20261025"), dates)
    }

    @Test
    fun `the rules are as stored, and one no reader can read costs only its event`() {
        fun rules(vararg values: Pair<String, Any?>) = lines(file(series(5, *values))).filter { "RULE" in it }
        assertEquals(
            listOf("RRULE:FREQ=MONTHLY;BYDAY=2MO,-1FR;BYSETPOS=1", "RRULE:FREQ=YEARLY;BYMONTH=12;BYMONTHDAY=-1", "EXRULE:FREQ=WEEKLY;INTERVAL=4"),
            rules(Events.RRULE to "freq=monthly;BYDAY=2MO,-1FR;BYSETPOS=1;\nFREQ=YEARLY;BYMONTH=12;BYMONTHDAY=-1;X-OWN=1", Events.EXRULE to "FREQ=WEEKLY;INTERVAL=4")
        )
        for (bad in listOf("FREQ=SOMETIMES", "INTERVAL=2", "FREQ=DAILY;BYMONTH=13", "FREQ=DAILY;BYMONTHDAY=0", "FREQ=DAILY;BYDAY=XX", "FREQ=DAILY;COUNT=a", "FREQ=DAILY;UNTIL=soon", "FREQ=DAILY;NEW=1")) {
            val plan = PhoneCopyEvents.plan(listOf(series(5, Events.RRULE to bad), row(6, Events.DTSTART to seriesStart)))
            assertEquals(bad, listOf(5L), plan.failed)
            assertEquals(bad, listOf(6L), plan.events.map { it.row.id })
        }
    }

    // ---- Rows that do not fit ---------------------------------------------------------------------------------------

    @Test
    fun `a row without a start or with an impossible one costs only itself`() {
        val good = row(6, Events.DTSTART to seriesStart)
        for (bad in listOf(row(5), row(5, Events.DTSTART to "soon"), row(5, Events.DTSTART to Long.MAX_VALUE), row(5, Events.DTSTART to seriesStart, Events.DURATION to "P99999999999999999999S"))) {
            val plan = PhoneCopyEvents.plan(listOf(bad, good))
            assertEquals(listOf(5L), plan.failed)
            assertEquals(listOf(6L), plan.events.map { it.row.id })
        }
        val empty = PhoneCopyEvents.plan(emptyList())
        assertEquals("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:${CalendarBackupBuilder.PRODID}\r\nCALSCALE:GREGORIAN\r\n", empty.head)
    }

    @Test
    fun `an edit whose series is not in the file is an event of its own, which can never write over that series`() {
        // The series is not on the phone, cannot be written, no longer repeats, or the edit names no occurrence.
        val edit = edit(11, 5, week(2))
        for (rows in listOf(
            listOf(edit), listOf(series(5, Events.RRULE to "FREQ=SOMETIMES"), edit), listOf(series(5, Events.RRULE to null), edit),
            listOf(series(5), edit(11, 5, week(2), Events.ORIGINAL_INSTANCE_TIME to null)),
            listOf(series(5), edit(11, 5, week(2), Events.ORIGINAL_INSTANCE_TIME to Long.MIN_VALUE)),
        )) {
            val file = file(*rows.toTypedArray())
            val event = events(file).last()
            assertEquals(week(2), event.start())
            assertNull(event.getProperty<Property>("RECURRENCE-ID"))
            assertNotEquals("uid-5@example.test", event.uid.value)
            assertTrue(event.uid.value.endsWith("@proton.me"))
        }
        // By the Proton id alone, as a download may leave it: the series is there.
        val linked = events(file(series(5), edit(11, 5, week(2), Events.ORIGINAL_ID to null)))
        assertEquals(week(2), linked.last().occurrence())
        // Not by that of another calendar.
        assertNull(events(file(series(5), edit(11, 5, week(2), Events.ORIGINAL_ID to null, Events.CALENDAR_ID to 2))).last().getProperty<Property>("RECURRENCE-ID"))
    }

    @Test
    fun `an occurrence that became a series of its own leaves its place in the old one`() {
        val file = file(series(5), edit(11, 5, week(2), Events.DTEND to null, Events.DURATION to "P3600S", Events.RRULE to "FREQ=DAILY;COUNT=3"))
        val (old, new) = events(file)
        assertEquals(listOf(week(2)), old.exdates())
        assertEquals(week(2), new.start())
        assertNotEquals(old.uid.value, new.uid.value)
    }

    @Test
    fun `an event without a UID gets one, the same in every copy, and its edits share it`() {
        val rows = arrayOf(series(5, Events.UID_2445 to null, Events._SYNC_ID to null), edit(11, 5, week(2), Events.UID_2445 to null, Events.ORIGINAL_SYNC_ID to null))
        val (first, edit) = events(file(*rows)).map { it.uid.value }
        assertEquals(first, edit)
        assertEquals(first, events(file(*rows)).first().uid.value)
        assertTrue(Regex("[0-9a-f-]{36}@proton\\.me").matches(first))
        assertNotEquals(first, events(file(row(6, Events.DTSTART to seriesStart, Events.UID_2445 to null))).single().uid.value)
    }

    @Test
    fun `two events of a calendar never share a UID, and the series keeps it with its edits`() {
        // "This and following" in a calendar app: the new series is a copy of the old one, UID included.
        val split = series(9, Events.UID_2445 to "uid-5@example.test", Events._SYNC_ID to null, Events.DTSTART to week(8))
        // An edit the download could not link to its series (it has its UID and nothing else).
        val loose = row(3, Events.UID_2445 to "uid-5@example.test", Events.DTSTART to week(4))
        val events = events(file(loose, split, series(5), edit(11, 5, week(2)), edit(12, 9, week(10), Events.ORIGINAL_SYNC_ID to null)))
        fun uidOf(start: Long) = events.single { it.start() == start }.uid.value
        assertEquals("uid-5@example.test", uidOf(week(0)))
        assertEquals("uid-5@example.test", uidOf(week(2)))
        assertEquals(uidOf(week(8)), uidOf(week(10)))
        assertEquals(3, events.map { it.uid.value }.distinct().size)
        // The same event in two calendars stays one: whoever imports the file wants it once.
        assertEquals(1, events(file(series(5), series(6, Events.UID_2445 to "uid-5@example.test", Events.CALENDAR_ID to 2))).map { it.uid.value }.distinct().size)
    }

    @Test
    fun `a UID with a comma or a line break stays one line`() {
        val file = file(row(5, Events.DTSTART to seriesStart, Events.UID_2445 to "a,b;c\nd"))
        assertTrue(file.contains("UID:a\\,b\\;c\\nd\r\n"))
    }
}
