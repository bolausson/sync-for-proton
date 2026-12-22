package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Event
import ezvcard.property.Anniversary
import ezvcard.property.Birthday
import me.proton.sync.contacts.FakePhone.Companion.addNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

/**
 * How the phone spells a birthday or anniversary since 2.2.1 ([ContactDates]): the extended ISO forms every calendar
 * and birthday app reads, while Proton keeps the form it has, and gets a full date entered on the phone as web writes one.
 */
class ContactDatesTest {

    @Test
    fun `a basic full date gets its dashes`() {
        assertEquals("1990-02-15", ContactDates.toExtended("19900215"))
        assertEquals("2000-01-01", ContactDates.toExtended("20000101"))
        assertEquals("1992-02-29", ContactDates.toExtended("19920229"))
        assertEquals("0000-02-15", ContactDates.toExtended("00000215"))
    }

    @Test
    fun `a basic date without a year gets its dashes`() {
        assertEquals("--02-15", ContactDates.toExtended("--0215"))
        assertEquals("--02-29", ContactDates.toExtended("--0229"))
    }

    @Test
    fun `anything else is left alone`() {
        val arabicDigits = "19900215".map { (it - '0' + 0x0660).toChar() }.joinToString("")
        for (text in listOf(
            "1990-02-15", "--02-15", "", "19900230", "19901315", "19900229", "--0230", "--1315", "--0015",
            "1990/02/15", "1990-02", "1990", "---15", "0215", "1990021", "199002150", " 19900215", "19900215 ",
            "15.02.1990", "Feb 15", "19900215T120000", "19900215T000000Z", arabicDigits,
        )) {
            assertNull("'$text'", ContactDates.toExtended(text))
        }
    }

    @Test
    fun `the basic spelling of an extended date, for rules written against it`() {
        assertEquals("19900215", ContactDates.toBasic("1990-02-15"))
        assertEquals("--0215", ContactDates.toBasic("--02-15"))
        for (text in listOf("19900215", "--0215", "", "15.02.1990", "1990-2-15", " 1990-02-15")) {
            assertNull("'$text'", ContactDates.toBasic(text))
        }
        for (text in listOf("19900215", "--0215")) {
            assertEquals(text, ContactDates.toBasic(ContactDates.toExtended(text)!!))
        }
    }

    @Test
    fun `a second pass over its own result finds nothing`() {
        for (text in listOf("19900215", "20000101", "--0215", "19920229", "--0229")) {
            assertNull(text, ContactDates.toExtended(ContactDates.toExtended(text)!!))
        }
    }

    @Test
    fun `the download writes text dates in the extended spelling and other text verbatim`() {
        for (text in listOf("19900215", "--0215", "1990-02-15", "--02-15", "15.02.1990", "19900230", "")) {
            val expected = ContactDates.toExtended(text) ?: text
            assertEquals(text, expected, ContactsMapper.parseDateProperty(Birthday(text)))
            assertEquals(text, expected, ContactsMapper.parseDateProperty(Anniversary(text)))
        }
    }

    @Test
    fun `a full date goes to Proton as a date, however the phone spells it, and any other text as text`() {
        val day = LocalDate.of(1990, 2, 15)
        for (text in listOf("1990-02-15", "19900215", "1990/02/15", "1990-02-15T10:22:00Z", "1990-02-15 10:22")) {
            assertEquals(text, day, ContactDates.day(text))
            assertEquals(text, "19900215", ContactDates.digits(text))
        }
        for (text in listOf("20000101", "19920229", "00000215")) {
            assertEquals(text, ContactDates.digits(ContactDates.toExtended(text)!!))
        }
        // No date: one without a year, which web has no form for, a day there is none of, a day before its month, digits no
        // reader takes for a date. What the eight digits were they still are, as through 2.2.9.
        for ((text, sent) in listOf(
            "--02-15" to "--02-15", "15.02.1990" to "15.02.1990", "" to "", "1990-02" to "1990-02",
            "1990-02-30" to "19900230", "15/02/1990" to "15021990", "\u0661\u0669\u0669\u0660-\u0660\u0662-\u0661\u0665" to "\u0661\u0669\u0669\u0660\u0660\u0662\u0661\u0665",
        )) {
            assertNull(text, ContactDates.day(text))
            assertEquals(text, sent, ContactDates.digits(text))
        }
    }

    @Test
    fun `web's own form is what a date goes up in, and a phone edit keeps the form Proton has (2_2_10)`() {
        fun line(date: String) = ProtonCopy.of("NOTE:Sample").let { copy ->
            FakePhone().apply { download(copy); add(Event.CONTENT_ITEM_TYPE, Event.START_DATE to date, Event.TYPE to Event.TYPE_BIRTHDAY) }.upload(copy)
        }.lines("BDAY").single()
        assertEquals("BDAY:19900215", line("1990-02-15"))
        assertEquals("BDAY;VALUE=text:--02-15", line("--02-15"))
        // A note added on the phone: every form circulating stays as it is, where a full date became text. That text, as
        // this app sent it through 2.2.9, shows as bare digits in web, and goes up as the date it is.
        for ((proton, after) in listOf(
            "BDAY:19900215" to "BDAY:19900215", "BDAY:--0215" to "BDAY:--0215", "BDAY;VALUE=text:--02-15" to "BDAY;VALUE=text:--02-15",
            "BDAY;VALUE=text:--0215" to "BDAY;VALUE=text:--0215", "BDAY;X-APPLE-OMIT-YEAR=1604:16040215" to "BDAY;X-APPLE-OMIT-YEAR=1604:16040215",
            "BDAY:19900215T000000Z" to "BDAY:19900215T000000Z", "BDAY;VALUE=text:15.02.1990" to "BDAY;VALUE=text:15.02.1990",
            "BDAY;VALUE=text:circa 1800" to "BDAY;VALUE=text:circa 1800", "BDAY;VALUE=text:19900215" to "BDAY:19900215",
        )) {
            val copy = ProtonCopy.of(proton, proton.replace("BDAY", "ANNIVERSARY"))
            for (wrote in listOf<FakePhone.(ProtonCopy) -> Unit>({ download(it) }, { downloadBy229(it) })) {
                val phone = FakePhone().apply { wrote(copy); addNote() }
                assertEquals(listOf(after, after.replace("BDAY", "ANNIVERSARY")), phone.upload(copy).lines("BDAY", "ANNIVERSARY"))
            }
            // Changed there: the phone's day.
            val changed = FakePhone().apply { download(copy); edit(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "1991-03-16") }
            assertEquals(listOf("BDAY:19910316", after.replace("BDAY", "ANNIVERSARY")), changed.upload(copy).lines("BDAY", "ANNIVERSARY"))
        }
    }
}
