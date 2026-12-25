package me.proton.sync.backup

import net.fortuna.ical4j.model.component.VEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * The backup is written with ASCII digits whatever the phone's language. With the default locale, an Arabic, Persian,
 * Hindi or Thai phone wrote its own digits into the zone definitions the backup read its times with until 2.3.0, which
 * then did not parse. Its dates are read and written by the app since ical4j 4 (ICalDates, B-141).
 */
class IcsSerializerLocaleTest {

    private val saved = Locale.getDefault()

    @After
    fun restoreLocale() = Locale.setDefault(saved)

    @Test
    fun `a backup is the same whatever the phone's language`() {
        Locale.setDefault(Locale.ROOT)
        val expected = backup()
        assertTrue(expected, expected.contains("DTSTART;TZID=America/Asuncion:20260615T120000\r\n") && expected.contains("DTEND:20260615T163000Z\r\n") && expected.contains("RDATE:20260701T120000\r\n"))
        for (tag in listOf("ar-EG", "fa-IR", "hi-IN-u-nu-deva", "th-TH-u-nu-thai", "th-TH", "ja-JP-u-ca-japanese")) {
            Locale.setDefault(Locale.forLanguageTag(tag))
            assertEquals(tag, expected, backup())
        }
    }

    private fun backup(): String {
        val ics = listOf(
            "BEGIN:VCALENDAR", "VERSION:2.0", "BEGIN:VEVENT", "UID:a", "DTSTART;TZID=America/Asuncion:20260615T120000", "DTEND:20260615T163000Z", "RDATE:20260701T120000",
            "RRULE:FREQ=WEEKLY;UNTIL=20261231T120000Z", "END:VEVENT", "END:VCALENDAR", ""
        ).joinToString("\r\n")
        return IcsSerializer.serialize("-//t//t//EN", "cal", IcsSerializer.parseFaithfully(ics).getComponents<VEvent>("VEVENT").toList(), emptyMap())
    }
}
