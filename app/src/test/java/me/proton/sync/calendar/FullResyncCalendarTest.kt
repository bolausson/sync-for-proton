package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.FullResyncRecord
import me.proton.sync.FullResyncRules
import me.proton.sync.SyncPreferences
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The calendar side of a full re-sync's record that runs without a device (FullResyncCalendar, B-092, 2.2.10): which rows
 * decide a series' emails right before it goes up (finding F1 of the review), which rows an insert batch wrote, the
 * cancelled dates the download stamps for a prepared series (finding F2), and which rows of an upload may keep a Local to
 * Remote record open after a clean run (review findings RV-1 of the round-2 merge and F1 of round 7).
 */
class FullResyncCalendarTest {

    @Test
    fun `a series' update is judged by its row and its cancelled occurrences still pending`() {
        val (selection, args) = FullResyncCalendar.seriesRowsQuery(42)
        // Only the rows the update carries that are not on Proton yet: dirty and live. One cleared earlier is on Proton.
        assertTrue(selection, selection.startsWith("${CalendarContract.Events.DIRTY} = 1 AND ${CalendarContract.Events.DELETED} = 0 AND "))
        // The series row itself, and its cancelled occurrences, the EXDATE set its update carries (collectCancelledExdates):
        // since 2.2.10 (B-119) not Proton's own cancelled single edits, which that set leaves out (CancelledExdates).
        assertTrue(selection, selection.endsWith(
            "(${CalendarContract.Events._ID} = ? OR (${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.STATUS} = ? AND " +
                "TRIM(COALESCE(${CalendarContract.Events._SYNC_ID},'')) = ''))"
        ))
        assertArrayEquals(arrayOf("42", "42", CalendarContract.Events.STATUS_CANCELED.toString()), args)
        assertEquals("one argument per placeholder", selection.count { it == '?' }, args.size)
    }

    @Test
    fun `the rows an insert batch wrote are read from its answers`() {
        assertEquals(listOf(17L, 18L), FullResyncCalendar.insertedIds(listOf("17", "18")))
        // An answer without a row id (no uri, a segment that is no id) names no row.
        assertEquals(listOf(5L), FullResyncCalendar.insertedIds(listOf(null, "events", "5", "-1", "0", "")))
        assertEquals(emptyList<Long>(), FullResyncCalendar.insertedIds(emptyList()))
    }

    @Test
    fun `the rows an upload took keep a record, but those of an event the deletion rules keep on the phone`() {
        // Review finding RV-1 of the round-2 merge: the upload's rows (readDirtyRows has held back the collisions and the new
        // events in shared calendars) less those of an event Proton deleted that the question about a large deletion waits
        // for, the user kept, or whose confirmed removal is not carried out: its edit is skipped while Proton answers not
        // found (RV-CAL-GONE-EDIT), and it waits for the user's answer as the others held back do.
        val rows = listOf(
            DirtyRow(androidEventId = 1, androidCalId = 7, deleted = 0, syncId = "kept-event"),
            DirtyRow(androidEventId = 2, androidCalId = 7, deleted = 0, syncId = "listed-event"),
            DirtyRow(androidEventId = 3, androidCalId = 7, deleted = 0, originalId = 1, originalSyncId = "kept-event"),
            DirtyRow(androidEventId = 4, androidCalId = 7, deleted = 1, syncId = "asked-event"),
            DirtyRow(androidEventId = 5, androidCalId = 7, deleted = 0),
            DirtyRow(androidEventId = 6, androidCalId = 7, deleted = 0, originalId = 2, originalSyncId = "listed-event"),
        )
        assertEquals(setOf(2L, 5L, 6L), FullResyncCalendar.uploadTook(rows, setOf("kept-event", "asked-event")))
        assertEquals("with nothing held, every row it took", (1L..6L).toSet(), FullResyncCalendar.uploadTook(rows, emptySet()))
        assertEquals(emptySet<Long>(), FullResyncCalendar.uploadTook(emptyList(), setOf("kept-event")))
    }

    @Test
    fun `the rows of a series held for its collision prompt keep no record once the upload holds them`() {
        // Review finding F1 of round 7: readDirtyRows holds back the series' own row, but its cancelled occurrences (here a
        // placeholder of one of Proton's EXDATEs, which the preparation marked) and its cancelled or deleted single edits
        // ask for its update, and wait for the same answer only once their turn comes (CalendarSyncAdapter
        // .beforeParentUpload, singleEditDeletesNow). Counted, they kept the record, and its no-emails status, for up to
        // seven days: a "Keep mine" given meanwhile sent the series' update to its guests with no email.
        val placeholder = DirtyRow(androidEventId = 10, androidCalId = 7, deleted = 0, originalId = 1, originalSyncId = "held-series")
        val cancelledEdit = DirtyRow(androidEventId = 11, androidCalId = 7, deleted = 0, syncId = "edit-a", originalId = 1, originalSyncId = "held-series")
        val deletedEdit = DirtyRow(androidEventId = 12, androidCalId = 7, deleted = 1, syncId = "edit-b", originalId = 1, originalSyncId = "held-series")
        // A changed single edit of the series is no part of its update: it goes up as itself, and stays counted.
        val changedEdit = DirtyRow(androidEventId = 13, androidCalId = 7, deleted = 0, syncId = "edit-c", originalId = 1, originalSyncId = "held-series")
        val took = FullResyncCalendar.uploadTook(listOf(placeholder, cancelledEdit, deletedEdit, changedEdit), emptySet())
        assertEquals(setOf(10L, 11L, 12L, 13L), took)
        // The run's parallel uploads take out of it the rows they hold (CalendarSyncAdapter.heldForAnswer).
        assertTrue(took.javaClass.name, took is java.util.concurrent.ConcurrentHashMap.KeySetView<*, *>)
        took.removeAll(setOf(10L, 11L))
        took.remove(12L)
        assertEquals(setOf(13L), took)
        // After the otherwise clean run every row is still as prepared: the held ones keep nothing, the edit Proton refused
        // does, and once it went up the record ends.
        val record = FullResyncRecord.Record(SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE, "aaaaaaaaaaaaaaaa", 0L, 0L, FullResyncRecord.LIFETIME_MS)
        val fp = "0123456789abcdef"
        val asStamped = (10L..13L).map { FullResyncRules.RowNow(it, FullResyncRecord.stamp(record.id, fp), fp) }
        assertEquals(1, FullResyncRules.preparedLeft(record, asStamped, took))
        assertEquals(0, FullResyncRules.preparedLeft(record, asStamped.filter { it.id != 13L }, took))
        // Before the review all four counted, held or not, and the record stayed.
        assertEquals(4, FullResyncRules.preparedLeft(record, asStamped, setOf(10L, 11L, 12L, 13L)))
    }

    @Test
    fun `a row read again that cannot be read fails with its own reason`() {
        // The run's failure names what happened, and no keyword of it picks another text (SyncNotificationHelper).
        for (reason in listOf(FullResyncCalendar.UNREADABLE_REASON, FullResyncCalendar.UNREADABLE_ROW_REASON)) {
            val lower = reason.lowercase()
            for (word in listOf("timeout", "http", "auth", "ssl", "certificate", "socket", "host")) {
                assertTrue("$word in $reason", !lower.contains(word))
            }
        }
    }
}
