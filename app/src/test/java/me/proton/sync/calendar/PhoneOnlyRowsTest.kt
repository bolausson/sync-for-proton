package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which rows came from Proton ([PhoneOnlyRows]): the rule the forced Remote to Local wipe has always used, now also
 * the bulk-deletion restore's and the removed calendar's, so an event that exists only on this phone (not sent yet,
 * waiting for the user's choice, kept here) is never deleted with Proton's.
 */
class PhoneOnlyRowsTest {

    @Test
    fun `a mapping or a Proton id makes a row Proton's, nothing else does`() {
        assertTrue(PhoneOnlyRows.isFromProton(5, null, null, setOf(5L)))
        assertTrue(PhoneOnlyRows.isFromProton(5, "proton-5", null, emptySet()))
        assertTrue(PhoneOnlyRows.isFromProton(5, null, "proton-parent", emptySet()))
        assertFalse(PhoneOnlyRows.isFromProton(5, null, null, emptySet()))
        assertFalse(PhoneOnlyRows.isFromProton(5, "", " ", setOf(6L)))
    }

    @Test
    fun `the bulk-deletion restore keeps a guest's own exclusion, though it carries its series' id (review finding CAL-DL-2)`() {
        // A marked cancelled row of a series this account was invited to: the series' ORIGINAL_SYNC_ID, no _SYNC_ID, no mapping.
        assertEquals(
            PhoneOnlyRows.Restore.GUEST_EXCLUSION,
            PhoneOnlyRows.restoreOf(5, null, "proton-parent", GuestExclusions.MARK, emptySet())
        )
        // Even mapped or with a _SYNC_ID (no such row is written, but the mark decides).
        assertEquals(PhoneOnlyRows.Restore.GUEST_EXCLUSION, PhoneOnlyRows.restoreOf(5, "proton-5", "proton-parent", GuestExclusions.MARK, setOf(5L)))
        // The download's placeholder of the same series and Proton's rows go; the phone's own stay.
        assertEquals(PhoneOnlyRows.Restore.GUEST_EXCLUSION, PhoneOnlyRows.restoreOf(8, null, "proton-parent", KeptDates.MARK, emptySet()))
        assertEquals(PhoneOnlyRows.Restore.DELETE, PhoneOnlyRows.restoreOf(6, null, "proton-parent", null, emptySet()))
        assertEquals(PhoneOnlyRows.Restore.DELETE, PhoneOnlyRows.restoreOf(7, "proton-7", null, "something else", emptySet()))
        assertEquals(PhoneOnlyRows.Restore.DELETE, PhoneOnlyRows.restoreOf(8, null, null, null, setOf(8L)))
        assertEquals(PhoneOnlyRows.Restore.PHONE_ONLY, PhoneOnlyRows.restoreOf(9, null, null, null, emptySet()))
        // The restore reads the mark and decides by this rule alone.
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")
        val delete = adapter.substringAfter("private fun deleteProtonRowsOfCalendar(").substringBefore("\n    }\n").replace(Regex("\\s+"), " ")
        assertTrue(delete, delete.contains("CalendarContract.Events.ORIGINAL_SYNC_ID, GuestExclusions.MARK_COLUMN ),"))
        assertTrue(delete, delete.contains(
            "when (PhoneOnlyRows.restoreOf(id, text(1), text(2), text(3), mappedIds)) { PhoneOnlyRows.Restore.DELETE -> fromProton.add(id) " +
                "PhoneOnlyRows.Restore.PHONE_ONLY -> stayed++ PhoneOnlyRows.Restore.GUEST_EXCLUSION -> { keptOwn++ " +
                "text(2)?.takeIf { it.isNotBlank() }?.let { awaited.add(it) } } }"
        ))
        assertTrue(delete, delete.contains("Triple(removed, stayed, keptOwn)"))
        val restore = adapter.substringAfter("private suspend fun applyBulkDeletionRestore(").substringBefore("\n    }\n")
        assertTrue(restore, restore.contains("?.let { (removed, stayed, keptOwn) ->"))
        assertTrue(restore, restore.contains("occurrence(s) this account deleted"))
    }

    @Test
    fun `a removed calendar stays while it holds rows of its own, or their number is unknown`() {
        assertFalse(PhoneOnlyRows.keepRemovedCalendarRow(0))
        assertTrue(PhoneOnlyRows.keepRemovedCalendarRow(1))
        assertTrue(PhoneOnlyRows.keepRemovedCalendarRow(null))
    }

    @Test
    fun `a kept calendar goes once nothing keeps it, and not before`() {
        // The shared calendar "team-1" was removed on Proton while an event waited in it; the user moved the event.
        fun goes(
            listed: Set<String> = setOf("own-1"),
            rowMapped: Boolean = false,
            keptEvents: Int = 0,
            liveRows: Int? = 0,
            phoneOnlyRows: Int? = 0,
        ) = PhoneOnlyRows.removeKeptCalendarRow("team-1", listed, rowMapped, keptEvents, liveRows, phoneOnlyRows)
        assertTrue(goes())
        // Shared again (its sync takes the row back), or a calendar maps the row.
        assertFalse(goes(listed = setOf("own-1", "team-1")))
        assertFalse(goes(rowMapped = true))
        // Events kept there with "Keep on phone" still have their mappings.
        assertFalse(goes(keptEvents = 1))
        // Anything left in it: a row of its own (waiting, kept, never sent), one of Proton's an app moved in, or a
        // count that could not be read.
        assertFalse(goes(phoneOnlyRows = 1))
        assertFalse(goes(liveRows = 1))
        assertFalse(goes(liveRows = null))
        assertFalse(goes(phoneOnlyRows = null))
    }

    @Test
    fun `the two selections name both Proton ids and are each other's complement`() {
        for (sql in listOf(PhoneOnlyRows.FROM_PROTON_SQL, PhoneOnlyRows.PHONE_ONLY_SQL)) {
            assertTrue(sql, sql.contains("COALESCE(_sync_id,'')"))
            assertTrue(sql, sql.contains("COALESCE(original_sync_id,'')"))
        }
        assertEquals(
            "(TRIM(COALESCE(_sync_id,'')) != '' OR TRIM(COALESCE(original_sync_id,'')) != '')",
            PhoneOnlyRows.FROM_PROTON_SQL
        )
        assertEquals(
            "TRIM(COALESCE(_sync_id,'')) = '' AND TRIM(COALESCE(original_sync_id,'')) = ''",
            PhoneOnlyRows.PHONE_ONLY_SQL
        )
    }
}
