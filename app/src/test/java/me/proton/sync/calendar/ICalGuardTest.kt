package me.proton.sync.calendar

import net.fortuna.ical4j.data.CalendarBuilder
import net.fortuna.ical4j.data.ParserException
import net.fortuna.ical4j.model.component.VEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.StringReader

/**
 * Text and rules ical4j 3.x would expand until the app has no memory left (GHSA-gcc9-8f3g-h5j8, GHSA-mxfq-9m8g-9hr5; 2.3.0): a time zone made for it, put beside
 * the event by a card that breaks out of the VEVENT all parts are merged into, ended the parse with an OutOfMemoryError. No catch of the sync takes that.
 */
class ICalGuardTest {

    @org.junit.Before
    fun relaxLikeTheApp() {
        System.setProperty("ical4j.parsing.relaxed", "true")
        System.setProperty("ical4j.unfolding.relaxed", "true")
        System.setProperty("ical4j.compatibility.outlook", "true")
    }

    /** What ical4j skips in a name; the merge compares whole lines, so a line with it stays. */
    private val hidden = "\u0001"

    private fun zone(vararg rules: String, begin: String = "BEGIN:VTIMEZONE", start: String = "19701025T030000") =
        (listOf(begin, "TZID:Custom/Zone", "BEGIN:STANDARD", "DTSTART:$start", "TZOFFSETFROM:+0200", "TZOFFSETTO:+0100") + rules + listOf("END:STANDARD", "END:VTIMEZONE")).joinToString("\r\n")

    private val own = "DTSTAMP:20261224T100000Z\r\nDTSTART;TZID=Europe/Berlin:20261224T100000\r\nSUMMARY:Lunch\r\n"

    /** A card as Proton sends one, merged as the app does. */
    private fun merged(inside: String) = me.proton.sync.crypto.CalendarDecryptor.mergeParts(
        listOf("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:a\r\n$own$inside\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"), "a"
    )

    /** One that ends the event, brings [zone] beside it, and begins another. */
    private fun brokenOut(zone: String) = merged("END:${hidden}VEVENT\r\n$zone\r\nBEGIN:${hidden}VEVENT\r\nUID:b\r\n$own")

    private fun refused(text: String): ParserException = assertThrows(ParserException::class.java) { ICalGuard.parse(text) }

    /** Each of these took all memory of a 256 MB process in 2.2.15; the last four also went past a look at the text itself. */
    @Test(timeout = 20_000)
    fun `a zone beside the event is refused before ical4j expands it, however it is written`() {
        fun by(from: Int, to: Int) = (from..to).joinToString(",")
        val eachSecond = "BYMONTHDAY=${by(1, 31)};BYHOUR=${by(0, 23)};BYMINUTE=${by(0, 59)};BYSECOND=${by(0, 59)}"
        for (zone in listOf(
            zone("RRULE:FREQ=SECONDLY"), zone("RRULE:FREQ=SECONDLY", begin = "begin:vtimezone"), zone("RRULE:FREQ=SECONDLY", begin = "BEGIN:${hidden}VTIMEZONE"),
            zone("RRULE:FREQ=YEARLY;FREQ=SECONDLY"), zone("RRULE:FREQ=MONTHLY;$eachSecond"), zone(*Array(300) { "RRULE:FREQ=MONTHLY" }, start = "00010101T000000")
        )) refused(brokenOut(zone))
        // A harmless one too: Proton never sends one there.
        refused(brokenOut(zone("RRULE:FREQ=YEARLY;BYMONTH=10;BYDAY=-1SU")))
    }

    @Test
    fun `everything else reads as ever, a zone inside the event too`() {
        for (text in listOf(
            merged("RRULE:FREQ=DAILY;COUNT=3"), merged("RRULE:FREQ=HOURLY;COUNT=30"), merged("BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT5M\r\nEND:VALARM"),
            merged(zone("RRULE:FREQ=SECONDLY")), merged(zone("RRULE:FREQ=WEEKLY"))
        )) {
            val read = ICalGuard.parse(text)
            assertEquals(CalendarBuilder().build(StringReader(text)).toString(), read.toString())
            assertEquals("Lunch", read.getComponents<VEvent>("VEVENT").single().text("SUMMARY"))
        }
        assertThrows(ParserException::class.java) { ICalGuard.parse("BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nDTSTART:never\r\n") }
        assertThrows(ParserException::class.java) { ICalGuard.parse("") }
    }

    @Test
    fun `a rule that would be stepped for ever is none`() {
        for (rule in listOf("FREQ=SECONDLY", "FREQ=MINUTELY;COUNT=5", "FREQ=DAILY;COUNT=-1", "FREQ=DAILY;COUNT=0", "freq=daily;count=-1", "FREQ=DAILY; COUNT = -5", "FREQ=DAILY;FREQ=SECONDLY",
            "FREQ=DAILY;COUNT=-1;COUNT=5", "FREQ=YEARLY;BYMONTH=${List(55) { "1" }.joinToString(",")};BYWEEKNO=${List(55) { "1" }.joinToString(",")};BYYEARDAY=${List(55) { "1" }.joinToString(",")};BYMONTHDAY=${List(55) { "1" }.joinToString(",")}", "FREQ=HOURLY;COUNT=99999999", "FREQ=YEARLY;BYDAY=${List(200) { "MO" }.joinToString(",")}"))
            assertThrows(rule, IllegalArgumentException::class.java) { ICalGuard.recur(rule) }
        for (rule in listOf("FREQ=DAILY", "FREQ=HOURLY;COUNT=5", "FREQ=WEEKLY;BYDAY=MO,TU;COUNT=10", "FREQ=YEARLY;UNTIL=20301231T000000Z", "FREQ=DAILY;BYHOUR=8,12,18;BYMINUTE=0,30", "FREQ=DAILY;BYHOUR=9,10,11,12,13,14,15,16,17;BYMINUTE=0,15,30,45", "FREQ=YEARLY;BYMONTH=${(1..12).joinToString(",")};BYMONTHDAY=${(1..31).joinToString(",")}", "FREQ=DAILY;COUNT=499",
            "FREQ=MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1", "FREQ=WEEKLY;BYDAY=${List(53) { "MO" }.joinToString(",")}")) assertNotNull(ICalGuard.recur(rule))
        // The callers take it as a rule they cannot read.
        assertNull(SeriesInstants.occurs(1_700_000_010_000L, 1_000_000_000_000L, "UTC", false, "FREQ=SECONDLY", null))
    }

    /** ical4j 4 writes an attachment of a megabyte or more that is part of the event into a temporary file, as it is. The app writes no event to a file. */
    @Test
    fun `a large attachment inside the event goes into no file`() {
        val files = File(System.getProperty("java.io.tmpdir"))
        val before = System.currentTimeMillis() - 1000
        val bytes = ByteArray(2_000_000) { (it % 251).toByte() }
        val read = ICalGuard.parse(merged("ATTACH;VALUE=BINARY;ENCODING=BASE64:" + java.util.Base64.getEncoder().encodeToString(bytes)))
        val attachment = read.getComponents<VEvent>("VEVENT").single().first("ATTACH") as net.fortuna.ical4j.model.property.Attach
        assertTrue("on the heap, not a mapped file", attachment.binary!!.hasArray())
        assertEquals(bytes.size, attachment.binary!!.remaining())
        assertEquals(emptyList<File>(), files.listFiles { f -> f.name.startsWith("ical4j-attach") && f.lastModified() > before }.orEmpty().toList())
    }

    /** The log's line about it says where, never a value. */
    @Test
    fun `what the log says of it`() {
        val text = brokenOut(zone("RRULE:FREQ=SECONDLY"))
        val said = iCalParseFailure(text, refused(text))
        assertTrue(said, Regex("line \\d+ \\(BEGIN:VTIMEZONE\\), ParserException.*").matches(said))
        assertFalse(said, said.contains("Lunch"))
    }

    /** ical4j reads texts and rules only through the guard, which reads the dates itself ([ICalDates]). */
    @Test
    fun `nothing goes round it`() {
        val own = setOf("ICalGuard.kt")
        val direct = File("src/main/java").walkTopDown().filter { it.extension == "kt" && it.name !in own }.flatMap { file ->
            file.readLines().filter { line -> Regex("CalendarBuilder\\(|\\bRecur(<\\w+>)?\\(").containsMatchIn(line) && !line.trim().startsWith("*") }.map { "${file.name}: ${it.trim()}" }
        }.toList()
        assertEquals(emptyList<String>(), direct)
    }
}
