package me.proton.sync.calendar

import android.database.Cursor
import android.provider.CalendarContract
import me.proton.sync.calendar.ResyncFingerprint.Guest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A Local to Remote full re-sync's fingerprint of an event row and how its stamp is read (ResyncFingerprint, B-092,
 * 2.2.10): what changes it (what decides an email) and what does not, and the read by column name and type that never
 * stops on a value of an unexpected type. Made-up values only.
 */
class ResyncFingerprintTest {

    private val columns = EventConflictGuard.SHARED_COLUMNS.toList()

    /** Shared values in SHARED_COLUMNS order, with [changes] by column name. */
    private fun shared(changes: Map<String, String?> = emptyMap()): List<String?> = columns.map { c ->
        if (c in changes) changes[c] else when (c) {
            CalendarContract.Events.TITLE -> "Planning"
            CalendarContract.Events.DESCRIPTION -> "Agenda"
            CalendarContract.Events.EVENT_LOCATION -> "Room 1"
            CalendarContract.Events.DTSTART -> "1800000000000"
            CalendarContract.Events.DTEND -> "1800003600000"
            CalendarContract.Events.ALL_DAY -> "0"
            CalendarContract.Events.RRULE -> "FREQ=WEEKLY"
            CalendarContract.Events.EVENT_TIMEZONE -> "Europe/Berlin"
            CalendarContract.Events.STATUS -> "1"
            CalendarContract.Events.AVAILABILITY -> "0"
            else -> null
        }
    }

    private val guests = listOf(
        Guest("anna@example.test", CalendarContract.Attendees.TYPE_REQUIRED, CalendarContract.Attendees.RELATIONSHIP_ATTENDEE),
        Guest("bo@example.test", CalendarContract.Attendees.TYPE_OPTIONAL, CalendarContract.Attendees.RELATIONSHIP_ATTENDEE),
        Guest("me@example.test", CalendarContract.Attendees.TYPE_NONE, CalendarContract.Attendees.RELATIONSHIP_ORGANIZER),
    )

    private val base = ResyncFingerprint.of(shared(), false, guests)

    @Test
    fun `sixteen hex characters, the same for the same row whatever the guest order`() {
        assertTrue(base, Regex("[0-9a-f]{16}").matches(base))
        assertEquals(base, ResyncFingerprint.of(shared(), false, guests.reversed()))
        assertEquals(base, ResyncFingerprint.of(shared(), false, listOf(guests[1], guests[2], guests[0])))
    }

    @Test
    fun `null and empty read the same, and so do spaces around a value and the case of an address`() {
        assertEquals(base, ResyncFingerprint.of(shared(mapOf(CalendarContract.Events.RDATE to "")), false, guests))
        assertEquals(base, ResyncFingerprint.of(shared(mapOf(CalendarContract.Events.TITLE to " Planning ")), false, guests))
        assertEquals(base, ResyncFingerprint.of(shared(), false, guests.map { it.copy(email = " ${it.email!!.uppercase()} ") }))
    }

    @Test
    fun `everything that decides an email changes it`() {
        val changed = mapOf(
            CalendarContract.Events.TITLE to "Planning 2",
            CalendarContract.Events.DESCRIPTION to "Other agenda",
            CalendarContract.Events.EVENT_LOCATION to "Room 2",
            CalendarContract.Events.DTSTART to "1800000600000",
            CalendarContract.Events.DTEND to "1800007200000",
            CalendarContract.Events.ALL_DAY to "1",
            CalendarContract.Events.RRULE to "FREQ=DAILY",
            CalendarContract.Events.EXDATE to "20270105T090000Z",
            CalendarContract.Events.EVENT_TIMEZONE to "Europe/Paris",
            CalendarContract.Events.STATUS to "2",
            CalendarContract.Events.AVAILABILITY to "1",
        )
        for ((column, value) in changed) {
            assertNotEquals(column, base, ResyncFingerprint.of(shared(mapOf(column to value)), false, guests))
        }
        assertNotEquals("deleted", base, ResyncFingerprint.of(shared(), true, guests))
        assertNotEquals("a guest added", base, ResyncFingerprint.of(shared(), false, guests + Guest("cy@example.test", 1, 1)))
        assertNotEquals("a guest removed", base, ResyncFingerprint.of(shared(), false, guests.drop(1)))
        assertNotEquals("a guest made optional", base, ResyncFingerprint.of(shared(), false, listOf(guests[0].copy(type = 2)) + guests.drop(1)))
        assertNotEquals("the organiser row changed", base, ResyncFingerprint.of(shared(), false, guests.dropLast(1) + guests.last().copy(relationship = 1)))
        // Fields never run together: moving text from one field into the next is a change.
        assertNotEquals(
            ResyncFingerprint.of(shared(mapOf(CalendarContract.Events.TITLE to "ab", CalendarContract.Events.DESCRIPTION to "c")), false, emptyList()),
            ResyncFingerprint.of(shared(mapOf(CalendarContract.Events.TITLE to "a", CalendarContract.Events.DESCRIPTION to "bc")), false, emptyList()),
        )
    }

    @Test
    fun `answers, reminders and colour are not in it`() {
        // The fingerprint reads no answer (ATTENDEE_STATUS), no reminder row and no EVENT_COLOR: none of them is an input,
        // and none of them is a shared column.
        for (personal in listOf(CalendarContract.Events.EVENT_COLOR, CalendarContract.Attendees.ATTENDEE_STATUS, CalendarContract.Reminders.MINUTES)) {
            assertTrue(personal, personal !in columns)
        }
        assertTrue(ResyncFingerprint.STATE_COLUMNS.toList().containsAll(columns))
        assertTrue(CalendarContract.Events.EVENT_COLOR !in ResyncFingerprint.STATE_COLUMNS)
    }

    // ---- The read by name and type ----

    private fun names(vararg extra: String) = arrayOf(CalendarContract.Events._ID, CalendarContract.Events.DELETED, *extra) + EventConflictGuard.SHARED_COLUMNS

    private fun readRow(names: Array<String>, types: Map<Int, Int>, values: Map<Int, Any?>): ResyncFingerprint.RowState {
        val c = ResyncFingerprint.columns(names)
        return ResyncFingerprint.read(
            c,
            type = { i -> types[i] ?: if (values[i] == null) Cursor.FIELD_TYPE_NULL else Cursor.FIELD_TYPE_STRING },
            text = { i -> if ((types[i] ?: Cursor.FIELD_TYPE_STRING) == Cursor.FIELD_TYPE_BLOB) throw IllegalStateException("getString on a BLOB") else values[i]?.toString() },
            number = { i -> (values[i] as Number).toLong() },
        )
    }

    @Test
    fun `the stamp column is read by name, as text only`() {
        val withStamp = names(ResyncFingerprint.STAMP_COLUMN)
        val stampAt = withStamp.indexOf(ResyncFingerprint.STAMP_COLUMN)
        val values = mapOf<Int, Any?>(0 to 7L, 1 to 0L, stampAt to "aaaaaaaaaaaaaaaa:0123456789abcdef")
        val types = mapOf(0 to Cursor.FIELD_TYPE_INTEGER, 1 to Cursor.FIELD_TYPE_INTEGER)
        val row = readRow(withStamp, types, values)
        assertEquals(7L, row.id)
        assertEquals("aaaaaaaaaaaaaaaa:0123456789abcdef", row.stamp)
        assertEquals(false, row.deleted)
        // A projection without the column reads as no stamp.
        assertNull(readRow(names(), types, mapOf(0 to 7L, 1 to 0L)).stamp)
        // A BLOB never throws and is no stamp; nor is a number.
        assertNull(readRow(withStamp, types + (stampAt to Cursor.FIELD_TYPE_BLOB), values).stamp)
        assertNull(readRow(withStamp, types + (stampAt to Cursor.FIELD_TYPE_INTEGER), values + (stampAt to 5L)).stamp)
    }

    @Test
    fun `shared values are read as text, a BLOB as a fixed text, and the order follows the shared columns`() {
        val all = names(ResyncFingerprint.STAMP_COLUMN)
        val titleAt = all.indexOf(CalendarContract.Events.TITLE)
        val statusAt = all.indexOf(CalendarContract.Events.STATUS)
        val types = mapOf(0 to Cursor.FIELD_TYPE_INTEGER, 1 to Cursor.FIELD_TYPE_INTEGER, statusAt to Cursor.FIELD_TYPE_INTEGER, titleAt to Cursor.FIELD_TYPE_BLOB)
        val row = readRow(all, types, mapOf(0 to 3L, 1 to 1L, statusAt to 2L, titleAt to "x"))
        assertEquals(true, row.deleted)
        assertEquals(columns.size, row.shared.size)
        assertEquals(ResyncFingerprint.BLOB_VALUE, row.shared[columns.indexOf(CalendarContract.Events.TITLE)])
        assertEquals("2", row.shared[columns.indexOf(CalendarContract.Events.STATUS)])
        assertEquals(2, row.status)
        assertNull(row.shared[columns.indexOf(CalendarContract.Events.DESCRIPTION)])
        // A projection that lacks a shared column reads it as null; _ID and DELETED are required.
        val shorter = arrayOf(CalendarContract.Events._ID, CalendarContract.Events.DELETED)
        assertEquals(List<String?>(columns.size) { null }, readRow(shorter, mapOf(0 to Cursor.FIELD_TYPE_INTEGER, 1 to Cursor.FIELD_TYPE_INTEGER), mapOf(0 to 1L, 1 to 0L)).shared)
        try {
            ResyncFingerprint.columns(arrayOf(CalendarContract.Events._ID))
            throw AssertionError("DELETED is required")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("required"))
        }
    }

    @Test
    fun `the stamp lives in a column calendar apps cannot write`() {
        // A sync-adapter column (Events.SYNC_DATA10): the provider refuses it in any write that does not come as the sync
        // adapter, and keeps it through a calendar app's edit.
        assertEquals(CalendarContract.Events.SYNC_DATA10, ResyncFingerprint.STAMP_COLUMN)
    }
}
