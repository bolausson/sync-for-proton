package me.proton.sync.backup

import android.provider.CalendarContract.Events
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import me.proton.sync.calendar.GuestExclusions
import me.proton.sync.calendar.NewEventHoldRules
import me.proton.sync.calendar.NewEventHoldRules.State
import me.proton.sync.contacts.ContactsMapper
import me.proton.sync.contacts.PhoneFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the screen after a lost key calls not on Proton yet (PhoneCopyUnsynced, 2.2.10), from the marks Android and the app
 * leave on the rows: the user's edits, new ones and deletions, and nothing the app itself added. What it keeps back is told
 * apart: only on this phone, and never counted with what goes up. Made-up rows.
 */
class PhoneCopyUnsyncedTest {

    /** What the reader asks only for the columns the writer selects: any other fails the test. */
    private fun columns(allowed: Array<String>, values: Map<String, Any?>) = PhoneFields.Row { column ->
        assertTrue("$column is not selected", column in allowed)
        values[column]?.toString()
    }

    // ---- Contacts ---------------------------------------------------------------------------------------------------

    private fun contact(id: Long, dirty: Int = 0, deleted: Int = 0, unfinished: Boolean = false, book: String = "bob") = PhoneCopyUnsynced.Contact(
        columns(
            PhoneCopyUnsynced.CONTACT_COLUMNS,
            mapOf(
                RawContacts._ID to id, RawContacts.ACCOUNT_NAME to book, RawContacts.DIRTY to dirty, RawContacts.DELETED to deleted,
                RawContacts.SYNC4 to if (unfinished) ContactsMapper.PARTIAL_WRITE_MARKER else null,
            )
        )
    )

    /** How many of [rows] wait to be sent, and whether others are only here. */
    private fun contacts(
        vararg rows: PhoneCopyUnsynced.Contact, refused: Set<Long> = emptySet(), byRule: Set<Long> = emptySet(), gone: Set<String> = emptySet(),
        own: Set<Long> = emptySet(), off: Set<String> = emptySet(),
    ): Pair<Int, Boolean> = PhoneCopyUnsynced.contacts(rows.toList(), refused, byRule, gone, own, off).let { it.unsent to it.onlyHere }

    @Test
    fun `an edited, a new and a deleted contact count, one in step with Proton does not`() {
        assertEquals(3 to false, contacts(contact(1), contact(2, dirty = 1), contact(3, dirty = 1), contact(4, dirty = 1, deleted = 1), contact(5)))
        assertEquals(0 to false, contacts(contact(1), contact(5)))
        assertEquals("the lists name contacts that are gone", 0 to false, contacts(refused = setOf(1L), byRule = setOf(2L), gone = setOf("p")))
        assertEquals(0 to false, contacts(contact(3), refused = setOf(1L), byRule = setOf(2L)))
    }

    @Test
    fun `a contact Proton refused is only here until it is edited, and goes up again then`() {
        assertEquals(0 to true, contacts(contact(1), contact(2), refused = setOf(2L)))
        assertEquals(1 to false, contacts(contact(1), contact(2, dirty = 1), refused = setOf(2L)))
        // Deleted: Proton never had it, and neither has the phone now.
        assertEquals(0 to false, contacts(contact(1), contact(2, dirty = 1, deleted = 1), refused = setOf(2L)))
    }

    @Test
    fun `a contact the user's own rule keeps from Proton is never among those that go up`() {
        assertEquals(0 to true, contacts(contact(1), contact(2), byRule = setOf(2L)))
        assertEquals("edited since", 0 to true, contacts(contact(2, dirty = 1), byRule = setOf(2L)))
        assertEquals("beside an edit of another", 1 to true, contacts(contact(1, dirty = 1), contact(2, dirty = 1), byRule = setOf(2L)))
        assertEquals(0 to false, contacts(contact(2, dirty = 1, deleted = 1), byRule = setOf(2L)))
    }

    @Test
    fun `a contact deleted on Proton and kept here is only here, whichever it is`() {
        assertEquals(0 to true, contacts(contact(1), contact(2), gone = setOf("proton-x")))
        assertEquals(1 to true, contacts(contact(1, dirty = 1), contact(2), gone = setOf("proton-x")))
        assertEquals("no contact is left that could be it", 1 to false, contacts(contact(1, dirty = 1, deleted = 1), gone = setOf("proton-x")))
    }

    @Test
    fun `nothing goes up from an address book whose sync is switched off`() {
        val bobOff = setOf("bob")
        assertEquals("what is on Proton too stays that", 0 to false, contacts(contact(1), off = bobOff))
        assertEquals(0 to true, contacts(contact(1), contact(2, dirty = 1), off = bobOff))
        assertEquals("a deletion is not sent, and nothing is left here", 0 to false, contacts(contact(2, dirty = 1, deleted = 1), off = bobOff))
        assertEquals(0 to true, contacts(contact(2), refused = setOf(2L), off = bobOff))
        assertEquals("another account's goes up", 1 to true, contacts(contact(2, dirty = 1), contact(3, dirty = 1, book = "alice"), off = bobOff))
    }

    @Test
    fun `what a download could not finish and a removal it left behind are none of the user's`() {
        assertEquals(0 to false, contacts(contact(1, dirty = 1, unfinished = true), contact(2, unfinished = true), contact(3, deleted = 1)))
    }

    @Test
    @Suppress("DEPRECATION")
    fun `a detail no upload sends is only here, though its contact is on Proton`() {
        assertEquals(0 to true, contacts(contact(1), contact(2), own = setOf(2L)))
        assertEquals("beside an edit of it", 1 to true, contacts(contact(2, dirty = 1), own = setOf(2L)))
        assertEquals("gone with the contact", 1 to false, contacts(contact(1), contact(2, dirty = 1, deleted = 1), own = setOf(2L)))
        assertEquals("what the rows of another table still name", 0 to false, contacts(contact(1), own = setOf(9L)))
        // An instant messenger entry.
        fun entry(name: String?) = PhoneCopyUnsynced.isMessenger(columns(PhoneCopyUnsynced.MESSENGER_COLUMNS, mapOf(Data.RAW_CONTACT_ID to 2, Im.DATA to name)))
        assertTrue(entry("ann@jabber.example"))
        assertFalse(entry(" ") || entry(null))
        // A group made here that Proton does not have: refused, on a plan without contact groups.
        fun group(vararg values: Pair<String, Any?>) = PhoneCopyUnsynced.isGroupOfThisPhone(
            columns(PhoneCopyUnsynced.GROUP_COLUMNS, mapOf<String, Any?>(Groups._ID to 7, Groups.TITLE to "Choir", Groups.DIRTY to 1, Groups.DELETED to 0) + values)
        )
        assertTrue(group())
        for (other in listOf<Pair<String, Any?>>(
            Groups.SOURCE_ID to "label", Groups.DIRTY to 0, Groups.DELETED to 1, Groups.AUTO_ADD to 1, Groups.FAVORITES to 1, Groups.SYSTEM_ID to "Friends",
        )) assertFalse("$other", group(other))
    }

    @Test
    fun `a copy has every contact that is here, and every event a calendar app shows`() {
        fun contacts(vararg rows: PhoneCopyUnsynced.Contact) = PhoneCopyUnsynced.contacts(rows.toList(), emptySet(), emptySet(), emptySet(), emptySet(), emptySet()).items
        assertEquals(2, contacts(contact(1), contact(2, dirty = 1), contact(3, deleted = 1)))
        assertEquals(0, contacts(contact(3, dirty = 1, deleted = 1)) + contacts() + PhoneCopyUnsynced.NOTHING.items)
        val events = counted(listOf(event(1), event(2, Events.DELETED to 1), event(3, Events.STATUS to 2), gone(4, 1, monday(1))))
        assertEquals(1, events.items)
        assertEquals("a cancelled event Proton never had is not on this phone alone, it is nowhere", 0 to false, counted(listOf(event(3, Events._SYNC_ID to null, Events.STATUS to 2))).let { it.unsent to it.onlyHere })
    }

    // ---- Events -----------------------------------------------------------------------------------------------------

    private val hour = 3_600_000L

    /** 2026-08-03, 09:00 in Berlin, a Monday, and the Mondays after it. */
    private fun monday(n: Int) = 1_785_740_400_000L + n * 7 * 24 * hour

    private fun event(id: Long, vararg values: Pair<String, Any?>) = PhoneCopyUnsynced.Event(
        columns(
            PhoneCopyUnsynced.EVENT_COLUMNS,
            mapOf<String, Any?>(
                Events._ID to id, Events.CALENDAR_ID to 1, Events.DIRTY to 0, Events.DELETED to 0, Events._SYNC_ID to "proton-$id",
                Events.STATUS to 1, Events.EVENT_TIMEZONE to "Europe/Berlin", Events.ALL_DAY to 0,
            ) + values
        )
    )

    /** The occurrence of series [of] at [instance], cancelled: by the user, or for one of Proton's exclusions. */
    private fun gone(id: Long, of: Long, instance: Long, vararg values: Pair<String, Any?>) = event(
        id, Events._SYNC_ID to null, Events.ORIGINAL_ID to of, Events.ORIGINAL_SYNC_ID to "proton-$of", Events.ORIGINAL_INSTANCE_TIME to instance,
        Events.STATUS to 2, *values
    )

    private fun counted(
        events: List<PhoneCopyUnsynced.Event>, held: List<NewEventHoldRules.Entry> = emptyList(), gone: Set<String> = emptySet(),
        leaving: Set<String> = emptySet(), removed: Set<Long> = emptySet(), off: Set<Long> = emptySet(),
    ) = PhoneCopyUnsynced.events(events, held, gone, leaving, removed, off)

    /** How many of [events] wait to be sent, where nothing is only here. */
    private fun count(vararg events: PhoneCopyUnsynced.Event): Int = counted(events.toList()).also { assertFalse("only here", it.onlyHere) }.unsent

    private fun hold(state: State, id: Long, uid: String? = null) = NewEventHoldRules.Entry(state, id, 1, 0L, "app.example.booking", uid)

    @Test
    fun `an edited, a new and a deleted event count, one in step with Proton does not`() {
        assertEquals(0, count(event(1), event(2)))
        assertEquals(3, count(event(1), event(2, Events.DIRTY to 1), event(3, Events._SYNC_ID to null, Events.DIRTY to 1), event(4, Events.DELETED to 1, Events.DIRTY to 1)))
        // Deleted before it ever reached Proton: nothing is left to send.
        assertEquals(0, count(event(5, Events._SYNC_ID to null, Events.DELETED to 1, Events.DIRTY to 1), event(6, Events._SYNC_ID to " ", Events.DELETED to 1)))
        // A changed occurrence is an event of its own, sent or not.
        assertEquals(1, count(event(8), event(9, Events.ORIGINAL_ID to 8, Events.ORIGINAL_SYNC_ID to "proton-8", Events.ORIGINAL_INSTANCE_TIME to monday(1), Events.DIRTY to 1)))
    }

    @Test
    fun `the days a download cancels for Proton are no change of the user's, also where the phone marks them`() {
        val series = event(1, Events.EXDATE to "20260810T090000,20260817T070000Z")
        assertEquals(0, count(series, gone(2, 1, monday(1)), gone(3, 1, monday(2)), gone(4, 1, monday(3))))
        // Samsung's calendar storage marks the rows an app's sync writes as changed.
        assertEquals(0, count(series, gone(2, 1, monday(1), Events.DIRTY to 1), gone(3, 1, monday(2), Events.DIRTY to 1)))
        // An all-day series names its days.
        val days = event(5, Events.ALL_DAY to 1, Events.EVENT_TIMEZONE to "UTC", Events.EXDATE to "20260810")
        assertEquals(0, count(days, gone(6, 5, 1_786_320_000_000L, Events.DIRTY to 1)))
    }

    @Test
    fun `the days the user cancelled are one change of their series`() {
        val series = event(1, Events.EXDATE to "20260810T090000")
        val cancelled = arrayOf(gone(2, 1, monday(2), Events.DIRTY to 1), gone(3, 1, monday(3), Events.DIRTY to 1))
        assertEquals(1, count(series, *cancelled))
        assertEquals("with a change of the series itself", 1, count(event(1, Events.DIRTY to 1), *cancelled))
        assertEquals("of a series Proton has not got", 1, count(event(1, Events._SYNC_ID to null, Events.DIRTY to 1), *cancelled))
        assertEquals("by the series' Proton id alone", 1, count(series, gone(2, 1, monday(2), Events.DIRTY to 1, Events.ORIGINAL_ID to null), event(1, Events.DIRTY to 1)))
        assertEquals("of a series that is gone", 1, count(gone(2, 9, monday(2), Events.DIRTY to 1)))
        // An occurrence that is an event of its own on Proton, cancelled here.
        assertEquals(1, count(event(1, Events.EXDATE to "20260817T090000"), gone(2, 1, monday(2), Events._SYNC_ID to "proton-2", Events.DIRTY to 1)))
    }

    @Test
    fun `a guest's own cancelled day is kept here for good, and waits for nothing`() {
        assertEquals(0, count(event(1), gone(2, 1, monday(2), GuestExclusions.MARK_COLUMN to GuestExclusions.MARK, Events.DIRTY to 1)))
    }

    @Test
    fun `an event Proton refused for good is only here, and goes up no more`() {
        // Clean, and without a Proton id, on a phone in step with Proton otherwise.
        val count = counted(listOf(event(1), event(2, Events._SYNC_ID to null)))
        assertEquals(0 to true, count.unsent to count.onlyHere)
        assertEquals("edited since, it goes up again", 1, count(event(1), event(2, Events._SYNC_ID to null, Events.DIRTY to 1)))
    }

    @Test
    fun `an event deleted on Proton and kept here is only here, edited or not`() {
        fun of(vararg events: PhoneCopyUnsynced.Event) = counted(events.toList(), gone = setOf("proton-2")).let { it.unsent to it.onlyHere }
        assertEquals(0 to true, of(event(1), event(2)))
        // Nothing sends the edit: the sync leaves it for the answer to the question, and so does the first one after a start-over.
        assertEquals("never said to be uploaded", 0 to true, of(event(1), event(2, Events.DIRTY to 1)))
        assertEquals("a changed day of such a series", 0 to true, of(event(1), event(9, Events._SYNC_ID to null, Events.ORIGINAL_SYNC_ID to "proton-2", Events.DIRTY to 1)))
        assertEquals("deleted here too: nobody has it", 0 to false, of(event(1), event(2, Events.DELETED to 1, Events.DIRTY to 1)))
        assertEquals("not on this phone any more", 0 to false, of(event(1)))
        // Let go with "Delete from phone": it goes at the next sync, and neither stays nor is sent.
        val leaving = counted(listOf(event(1), event(2, Events.DIRTY to 1), event(3)), leaving = setOf("proton-2", "proton-3"))
        assertEquals(0 to false, leaving.unsent to leaving.onlyHere)
    }

    @Test
    fun `a calendar removed on Proton and kept here sends nothing`() {
        fun of(vararg events: PhoneCopyUnsynced.Event) = counted(events.toList(), removed = setOf(1L)).let { it.unsent to it.onlyHere }
        assertEquals(0 to true, of(event(1), event(2, Events._SYNC_ID to null, Events.DIRTY to 1)))
        assertEquals(0 to false, of(event(1, Events.DELETED to 1, Events.DIRTY to 1), gone(2, 1, monday(1), Events.DIRTY to 1)))
        assertEquals("beside one in step", 1 to true, of(event(1), event(3, Events.CALENDAR_ID to 2, Events.DIRTY to 1)))
    }

    @Test
    fun `nothing goes up from an account whose calendar sync is switched off`() {
        fun of(vararg events: PhoneCopyUnsynced.Event) = counted(events.toList(), off = setOf(1L)).let { it.unsent to it.onlyHere }
        assertEquals("what is on Proton too stays that", 0 to false, of(event(1)))
        assertEquals(0 to true, of(event(1), event(2, Events._SYNC_ID to null, Events.DIRTY to 1)))
        assertEquals(0 to true, of(event(1, Events.DIRTY to 1)))
        assertEquals("a deletion is not sent, and nothing is left here", 0 to false, of(event(1, Events.DELETED to 1, Events.DIRTY to 1)))
        assertEquals("another account's goes up", 1 to true, of(event(2, Events.DIRTY to 1), event(3, Events.CALENDAR_ID to 2, Events.DIRTY to 1)))
        val kept = counted(listOf(event(1)), gone = setOf("proton-1"), off = setOf(1L))
        assertEquals("deleted on Proton, kept here", 0 to true, kept.unsent to kept.onlyHere)
    }

    @Test
    fun `an event the app keeps from a shared calendar until the user answers is not the user's change`() {
        val booking = arrayOf<Pair<String, Any?>>(Events._SYNC_ID to null, Events.DIRTY to 1, Events.UID_2445 to "booking-1")
        val rows = arrayOf(
            event(1, *booking), event(2, *booking, Events.ORIGINAL_ID to 1, Events.ORIGINAL_INSTANCE_TIME to monday(1)),
            gone(3, 1, monday(2), Events.ORIGINAL_SYNC_ID to null, Events.DIRTY to 1), event(4, *booking),
        )
        fun of(vararg held: NewEventHoldRules.Entry) = counted(rows.toList(), held.toList()).let { it.unsent to it.onlyHere }
        // The series with its changed and cancelled days, and the second half "this and following" made of it.
        assertEquals(0 to true, of(hold(State.WAITING, 1, "booking-1")))
        assertEquals(0 to true, of(hold(State.KEPT, 1, "booking-1")))
        // Published: it goes up at the next sync, and has not yet.
        assertEquals(3 to false, of(hold(State.PUBLISHED, 1, "booking-1")))
        assertEquals("one no list names is the user's", 3 to false, of())
        val other = counted(listOf(event(9, Events._SYNC_ID to null, Events.DIRTY to 1)), listOf(hold(State.WAITING, 1)))
        assertEquals("the hold of another event says nothing of it", 1 to false, other.unsent to other.onlyHere)
        val deleted = counted(listOf(event(1, *booking, Events.DELETED to 1)), listOf(hold(State.KEPT, 1, "booking-1")))
        assertEquals("deleted, it is not here either", 0 to false, deleted.unsent to deleted.onlyHere)
    }
}
