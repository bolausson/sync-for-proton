package me.proton.sync.calendar

import android.provider.CalendarContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Class (b) of the duplicate sweep takes only the download's placeholders stacked on one occurrence (StackedPlaceholders,
 * 2.2.10, the reviews of B-119 and of the guest's deletions, one rule since their merge). Through 2.2.9 it hard-deleted
 * every cancelled row of an occurrence but the first, so Proton's own cancelled single edit next to a placeholder at its
 * date (Proton keeps an EXDATE there for its invitations, and 2.2.9 sent one up with every deleted occurrence) could be the
 * row that went: its mapping stayed, and the next deletion pass deleted the edit on Proton. A deletion made on this phone
 * that had not gone up went the same way, and a guest's own exclusion, which Proton keeps nowhere. Now no row goes but a
 * placeholder: one stays of each occurrence, none where another row hides the occurrence already. Made-up ids only.
 */
class StackedPlaceholdersTest {

    private val cancelled = CalendarContract.Events.STATUS_CANCELED
    private val instant = 1_800_000_000_000L

    private fun row(
        id: Long, syncId: String? = null, origSync: String? = "series", origId: Long? = 1, status: Int = cancelled,
        dirty: Boolean = false, at: Long? = instant, marked: Boolean = false
    ) = OrphanPlaceholders.Row(id, syncId, origSync, origId, status, dirty, at, marked)

    @Test
    fun `Proton's own cancelled single edit always stays, and a placeholder beside it goes`() {
        // The placeholder first (a first download that met the series before the edit), then the edit, mapped: through the
        // review of B-119 the placeholder stayed and the edit went whenever it came second.
        assertEquals(setOf(10L), StackedPlaceholders.pick(listOf(row(10), row(11, syncId = "single-edit")), mappedIds = setOf(11L)))
        // The edit first.
        assertEquals(setOf(12L), StackedPlaceholders.pick(listOf(row(11, syncId = "single-edit"), row(12)), mappedIds = setOf(11L)))
        // Tracked by its mapping alone (its _SYNC_ID not written back, or cleared for its deletion), or by its _SYNC_ID alone.
        assertEquals(setOf(10L), StackedPlaceholders.pick(listOf(row(10), row(11)), mappedIds = setOf(11L)))
        assertEquals(setOf(10L), StackedPlaceholders.pick(listOf(row(10), row(11, syncId = "single-edit")), mappedIds = emptySet()))
        // Two tracked rows of one occurrence: both stay.
        assertEquals(emptySet<Long>(), StackedPlaceholders.pick(listOf(row(1, syncId = "a"), row(2, syncId = "b")), setOf(1L, 2L)))
    }

    @Test
    fun `a guest's kept row and Proton's own cancelled single edit of one occurrence both stay, a placeholder beside them goes`() {
        // The guest deleted the occurrence (kept row 1); later the organiser cancelled it too, and Proton's cancelled single
        // edit came down (row 2, with its _SYNC_ID and a mapping); a placeholder of an older download (row 3).
        assertEquals(setOf(3L), StackedPlaceholders.pick(listOf(row(1, marked = true), row(2, syncId = "single-edit"), row(3)), setOf(2L)))
        // Two kept rows of one occurrence: neither goes (through the review of the guest's deletions the second did).
        assertEquals(emptySet<Long>(), StackedPlaceholders.pick(listOf(row(1, marked = true), row(2, marked = true)), emptySet()))
        // A kept row beside placeholders: they all go, it stays.
        assertEquals(setOf(1L, 3L), StackedPlaceholders.pick(listOf(row(1), row(2, marked = true), row(3)), emptySet()))
    }

    @Test
    fun `a deletion made on this phone that has not gone up stays, and the placeholders beside it go`() {
        // The user's deletion, not sent yet (DIRTY): the only record of it. Whichever comes first.
        assertEquals(setOf(40L), StackedPlaceholders.pick(listOf(row(40), row(41, dirty = true)), mappedIds = emptySet()))
        assertEquals(setOf(40L), StackedPlaceholders.pick(listOf(row(41, dirty = true), row(40)), mappedIds = emptySet()))
        assertEquals(setOf(1L, 3L), StackedPlaceholders.pick(listOf(row(1), row(2, dirty = true), row(3)), emptySet()))
        // Beside a kept row: both stay (through the review of the guest's deletions the dirty one went).
        assertEquals(emptySet<Long>(), StackedPlaceholders.pick(listOf(row(1, marked = true), row(2, dirty = true)), emptySet()))
    }

    @Test
    fun `of placeholders alone one stays`() {
        assertEquals(setOf(21L), StackedPlaceholders.pick(listOf(row(20), row(21)), mappedIds = emptySet()))
        assertEquals(setOf(31L, 32L), StackedPlaceholders.pick(listOf(row(30), row(31), row(32)), mappedIds = emptySet()))
        // One alone is no stack.
        assertEquals(emptySet<Long>(), StackedPlaceholders.pick(listOf(row(33)), mappedIds = emptySet()))
    }

    @Test
    fun `only one occurrence of one series is a group, and only cancelled rows that name one count`() {
        val rows = listOf(
            row(50), row(51, at = instant + 86_400_000L),               // another occurrence
            row(52, origSync = "other-series"),                         // another series
            row(53, status = CalendarContract.Events.STATUS_CONFIRMED), // a live occurrence edit
            row(54, origSync = null), row(55, origSync = ""),           // no series named
            row(56, at = null), row(57, at = null),                     // no occurrence named
        )
        assertEquals(emptySet<Long>(), StackedPlaceholders.pick(rows, mappedIds = emptySet()))
        // A live single edit of the occurrence hides nothing: the placeholder is no stack beside it.
        assertEquals(emptySet<Long>(), StackedPlaceholders.pick(listOf(row(60), row(61, syncId = "edit", status = 1)), setOf(61L)))
    }

    @Test
    fun `a placeholder is clean, unmarked, without a Proton id and without a mapping`() {
        assertTrue(StackedPlaceholders.isPlaceholder(row(1), emptySet()))
        assertFalse(StackedPlaceholders.isPlaceholder(row(1), setOf(1L)))
        assertFalse(StackedPlaceholders.isPlaceholder(row(1, syncId = "edit"), emptySet()))
        assertFalse(StackedPlaceholders.isPlaceholder(row(1, dirty = true), emptySet()))
        assertFalse(StackedPlaceholders.isPlaceholder(row(1, marked = true), emptySet()))
    }

    @Test
    fun `the sweep reads the mark by name, deletes with the placeholder's conditions re-checked, and class (c) leaves them to it`() {
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")
        val dup = adapter.substringAfter("private fun sweepDuplicateLocalRows(").substringBefore("\n    }\n")
        assertTrue(dup, dup.contains("val mark = c.getColumnIndexOrThrow(GuestExclusions.MARK_COLUMN)"))
        assertTrue(dup, dup.contains("marked = c.getString(mark) == GuestExclusions.MARK"))
        assertTrue(dup, dup.contains("originalInstance = if (c.isNull(3)) null else c.getLong(3),"))
        assertTrue(dup, dup.contains("val stacked = sweepStackedPlaceholders(provider, account, rows, mappedIds, toDelete, calLogName)"))
        assertTrue(dup, dup.contains("sweepOrphanPlaceholders(provider, account, rows, mappedIds, toDelete + stacked, seriesAwaited(account, eventMappings, rows), calLogName)"))
        // No other grouping of the cancelled rows is left in the sweep, nor a second rule.
        assertFalse(dup, dup.contains("STATUS_CANCELED"))
        assertFalse(dup, dup.contains("drop(1)"))
        assertFalse(adapter.contains("DuplicateSweep"))
        assertFalse(File("src/main/java/me/proton/sync/calendar/DuplicateSweep.kt").exists())
        val sweep = adapter.substringAfter("private fun sweepStackedPlaceholders(").substringBefore("\n    }\n")
        assertTrue(sweep, sweep.contains("val picked = StackedPlaceholders.pick(rows, mappedIds).filterTo(LinkedHashSet()) { it !in alreadyGoing }"))
        assertTrue(sweep, sweep.contains("provider.delete(uri, StackedPlaceholders.DELETE_SELECTION, arrayOf(id.toString()))"))
        assertFalse(sweep, sweep.contains("withAppendedId"))
        // Logs the calendar by its log name, never its title (B-117).
        assertTrue(sweep, sweep.contains("calLogName: String"))
        assertFalse(sweep, sweep.contains("calDisplayName"))
        // The re-check: a row that became dirty, took a _SYNC_ID, another status or the guest's mark meanwhile stays.
        val selection = StackedPlaceholders.DELETE_SELECTION
        assertTrue(selection, selection.startsWith(OrphanPlaceholders.DELETE_SELECTION))
        assertTrue(selection, selection.contains("${CalendarContract.Events.DIRTY} = 0"))
        assertTrue(selection, selection.contains("${CalendarContract.Events._SYNC_ID} IS NULL"))
        assertTrue(selection, selection.contains("${CalendarContract.Events.STATUS} = $cancelled"))
        assertTrue(selection, selection.endsWith(" AND (${GuestExclusions.MARK_COLUMN} IS NULL OR ${GuestExclusions.MARK_COLUMN} = '')"))
        assertEquals("one argument, the row", 1, selection.count { it == '?' })
    }
}
