package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Note
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2.2.12: of two birthdays or anniversaries of one contact on the phone only the last reached Proton. The others go up as
 * labelled dates, and the one Proton has stays what it is there. Made-up contacts only.
 */
class SecondDatesTest {

    private fun FakePhone.date(date: String, type: Int = Event.TYPE_ANNIVERSARY, label: String? = null) =
        add(Event.CONTENT_ITEM_TYPE, Event.START_DATE to date, Event.TYPE to type, Event.LABEL to label)

    private fun FakePhone.addNote() = add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Added on the phone")

    private fun ProtonCopy.dates() = lines("BDAY", "ANNIVERSARY", "X-ABDATE").sorted()

    /** The phone's dates, each with its type and label. */
    private fun FakePhone.dates() = rows.filter { it.mimeType == Event.CONTENT_ITEM_TYPE }
        .map { listOf(it[Event.START_DATE], it[Event.TYPE], it[Event.LABEL]) }.sortedBy { it.toString() }

    private val names = listOf("FN:Sample Person", "N:Person;Sample;;;")
    private fun proton(vararg lines: String) = ProtonCopy.of(*(names + lines).toTypedArray())

    @Test
    fun `every birthday and anniversary reaches Proton, and comes back down once`() {
        val phone = FakePhone().apply {
            download(proton())
            date("2001-06-10"); date("2011-07-11"); date("--08-12")
            date("1990-02-15", Event.TYPE_BIRTHDAY); date("1991-03-16", Event.TYPE_BIRTHDAY)
        }
        val sent = phone.upload(proton())
        val all = listOf(
            "ANNIVERSARY:20010610", "BDAY:19900215", "X-ABDATE;X-ABLABEL=Anniversary:--08-12",
            "X-ABDATE;X-ABLABEL=Anniversary:2011-07-11", "X-ABDATE;X-ABLABEL=Birthday:1991-03-16",
        )
        assertEquals(all, sent.dates())
        // The next edit of the same rows sends the same.
        assertEquals(all, phone.apply { addNote() }.upload(sent).dates())
        // Edited in Proton web: the download writes each date once, and the phone's next edit changes none of them.
        val other = FakePhone().apply { download(sent) }
        assertEquals(5, other.dates().map { it.first() }.distinct().size)
        assertEquals(5, other.dates().size)
        assertEquals(all, other.apply { addNote() }.upload(sent).dates())
    }

    @Test
    fun `the date Proton has as the anniversary stays it, wherever it is among the phone's`() {
        val copy = proton("ANNIVERSARY:20110711")
        // Added after Proton's, which up to 2.2.11 took its place there.
        val after = FakePhone().apply { download(copy); date("2015-08-12") }
        assertEquals(listOf("ANNIVERSARY:20110711", "X-ABDATE;X-ABLABEL=Anniversary:2015-08-12"), after.upload(copy).dates())
        // And as the last of the phone's, as an upload up to 2.2.11 left the two.
        val before = FakePhone().apply { date("2001-06-10"); date("2011-07-11") }
        val sent = before.upload(copy)
        assertEquals(listOf("ANNIVERSARY:20110711", "X-ABDATE;X-ABLABEL=Anniversary:2001-06-10"), sent.dates())
        assertEquals(sent.dates(), before.apply { addNote() }.upload(sent).dates())
        // In the form Proton has it.
        val yearless = proton("BDAY:--0215")
        val birthdays = FakePhone().apply { date("1991-03-16", Event.TYPE_BIRTHDAY); date("--02-15", Event.TYPE_BIRTHDAY) }
        assertEquals(listOf("BDAY:--0215", "X-ABDATE;X-ABLABEL=Birthday:1991-03-16"), birthdays.upload(yearless).dates())
    }

    @Test
    fun `changed or deleted on the phone, the others stay what they are`() {
        val copy = proton("ANNIVERSARY:20110711", "X-ABDATE;X-ABLABEL=Anniversary:2001-06-10")
        fun phone() = FakePhone().apply { date("2001-06-10"); date("2011-07-11") }
        val changed = phone().apply { edit(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "2012-07-12") { it[Event.START_DATE] == "2011-07-11" } }
        assertEquals(listOf("ANNIVERSARY:20120712", "X-ABDATE;X-ABLABEL=Anniversary:2001-06-10"), changed.upload(copy).dates())
        val deleted = phone().apply { delete(Event.CONTENT_ITEM_TYPE) { it[Event.START_DATE] == "2001-06-10" } }
        assertEquals(listOf("ANNIVERSARY:20110711"), deleted.upload(copy).dates())
    }

    @Test
    fun `a birthday corrected on the phone goes up beside a date the user named so`() {
        val copy = proton("BDAY:19900215")
        val phone = FakePhone().apply {
            download(copy)
            edit(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "1991-03-16")
            date("1990-02-15", Event.TYPE_CUSTOM, "Birthday")
        }
        val all = listOf("BDAY:19910316", "X-ABDATE;X-ABLABEL=Birthday:1990-02-15")
        assertEquals(all, phone.upload(copy).dates())
        assertEquals(all, phone.apply { addNote() }.upload(proton(*all.toTypedArray())).dates())
        // The two swapped, after a download that named the second one so.
        val two = proton("BDAY:19900215", "X-ABDATE;X-ABLABEL=Birthday:1991-03-16")
        val swapped = FakePhone().apply {
            download(two)
            edit(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "x") { it[Event.START_DATE] == "1990-02-15" }
            edit(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "1990-02-15") { it[Event.START_DATE] == "1991-03-16" }
            edit(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "1991-03-16") { it[Event.START_DATE] == "x" }
        }
        assertEquals(all, swapped.upload(two).dates())
    }

    @Test
    fun `with Proton's birthday deleted on the phone the second one is the contact's`() {
        val two = proton("BDAY:19900215", "X-ABDATE;X-ABLABEL=Birthday:1991-03-16")
        val phone = FakePhone().apply { download(two); delete(Event.CONTENT_ITEM_TYPE) { it[Event.START_DATE] == "1990-02-15" } }
        assertEquals(listOf("BDAY:19910316"), phone.upload(two).dates())
        // None is left, or another kind of date.
        val none = FakePhone().apply { download(two); delete(Event.CONTENT_ITEM_TYPE) }
        assertEquals(emptyList<String>(), none.upload(two).dates())
        val other = proton("BDAY:19900215", "X-ABDATE;X-ABLABEL=First day:1991-03-16")
        val only = FakePhone().apply { download(other); delete(Event.CONTENT_ITEM_TYPE) { it[Event.START_DATE] == "1990-02-15" } }
        assertEquals(listOf("X-ABDATE;X-ABLABEL=First day:1991-03-16"), only.upload(other).dates())
    }

    @Test
    fun `a birthday an older version never brought down is no deleted one`() {
        // Written so by some clients; no version before 2.2.1 put it on the phone (second round of the review).
        val copy = proton("BDAY:19900215T000000Z", "X-ABDATE;X-ABLABEL=Birthday:2020-05-01")
        val old = FakePhone().apply { date("2020-05-01", Event.TYPE_CUSTOM, "Birthday"); addNote() }
        assertEquals(listOf("BDAY:19900215T000000Z", "X-ABDATE;X-ABLABEL=Birthday:2020-05-01"), old.upload(copy).dates())
        // Only a day and nothing more takes the place of a deleted one; an empty one does not.
        for (second in listOf("2020-05-01T18:30:00", "")) {
            val two = proton("BDAY:19900215", "X-ABDATE;X-ABLABEL=Birthday:$second")
            val phone = FakePhone().apply { download(two); delete(Event.CONTENT_ITEM_TYPE) { it[Event.START_DATE] == "1990-02-15" } }
            assertTrue(second, phone.upload(two).dates().none { it.startsWith("BDAY") })
        }
    }

    @Test
    fun `the same day twice goes up once, and an empty date takes no other's place`() {
        val phone = FakePhone().apply {
            date(""); date("2011-07-11"); date("20110711"); date("2015-08-12"); date("2015-08-12", Event.TYPE_CUSTOM, "Anniversary"); date("2015/08/12")
        }
        assertEquals(listOf("ANNIVERSARY:20110711", "X-ABDATE;X-ABLABEL=Anniversary:2015-08-12"), phone.upload(proton()).dates())
    }

    @Test
    fun `one birthday and one anniversary go up as before, and so does a custom date`() {
        val phone = FakePhone().apply { date("2011-07-11"); date("1990-02-15", Event.TYPE_BIRTHDAY); date("2002-07-01", Event.TYPE_CUSTOM, "Birthday"); date("2003-08-02", Event.TYPE_OTHER) }
        assertEquals(listOf("ANNIVERSARY:20110711", "BDAY:19900215", "X-ABDATE:2003-08-02", "X-ABDATE;X-ABLABEL=Birthday:2002-07-01"), phone.upload(proton()).dates())
        // A labelled date of Proton's never becomes the birthday, which the phone changed.
        val copy = proton("BDAY:19900215", "X-ABDATE;X-ABLABEL=Birthday:1990-02-15")
        val changed = FakePhone().apply { download(copy); edit(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "1990-02-16") { it[Event.TYPE] == "${Event.TYPE_BIRTHDAY}" } }
        assertEquals(listOf("BDAY:19900216", "X-ABDATE;X-ABLABEL=Birthday:1990-02-15"), changed.upload(copy).dates())
    }

    @Test
    fun `after a start-over a date that came down as a labelled one is not taken along again`() {
        val old = FakePhone().apply { date("2001-06-10"); date("2011-07-11") }
        val copy = FakePhone().apply { download(proton("ANNIVERSARY:20110711", "X-ABDATE;X-ABLABEL=Anniversary:2001-06-10")) }
        val details = UnsentDetails.of(old.rows, copy.rows, "")
        assertTrue(details.changes.isEmpty() && details.rows.isEmpty())
    }
}
