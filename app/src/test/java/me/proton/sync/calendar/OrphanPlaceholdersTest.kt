package me.proton.sync.calendar

import android.provider.CalendarContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The download's cancelled-occurrence placeholders whose series is gone from the phone are swept (2.2.10, found on the
 * S23: four left in a calendar by series deleted before 2.1.0 purged them), and nothing else is.
 */
class OrphanPlaceholdersTest {

    private val cancelled = CalendarContract.Events.STATUS_CANCELED

    private fun row(id: Long, syncId: String? = null, origSync: String? = null, origId: Long? = null,
                    status: Int = 1, dirty: Boolean = false, marked: Boolean = false) =
        OrphanPlaceholders.Row(id, syncId, origSync, origId, status, dirty, marked = marked)

    @Test
    fun `a clean placeholder whose series row is gone is picked, every other row is left`() {
        val rows = listOf(
            row(1, syncId = "series"),                                                    // a live series
            row(2, origSync = "series", origId = 1, status = cancelled),                  // its placeholder
            row(3, origSync = "gone", origId = 99, status = cancelled),                   // series gone: picked
            row(4, origSync = "gone-too", origId = null, status = cancelled),             // no ORIGINAL_ID either: picked
            row(5, origSync = "gone", origId = 99, status = cancelled, dirty = true),     // the user's unsent delete
            row(6, syncId = "single-edit", origSync = "gone", status = cancelled),        // Proton's cancelled single edit
            row(7, origSync = "gone", origId = 99, status = 1),                           // not cancelled
            row(8, syncId = "deleted-series"),                                            // a series being deleted
            row(9, origSync = "deleted-series", origId = 8, status = cancelled),          // its placeholder stays
            row(10, origSync = "other-id", origId = 1, status = cancelled),               // its row is still here
        )
        assertEquals(setOf(3L, 4L), OrphanPlaceholders.pick(rows))
    }

    @Test
    fun `a guest's own exclusion of a series whose download is awaited stays, of a series gone it goes (review finding CAL-DL-2)`() {
        // "Keep on Proton" deleted the series' row and kept the guest's own exclusions; the series is not written yet.
        val rows = listOf(
            row(1, syncId = "other-series"),
            row(2, origSync = "awaited-series", origId = 77, status = cancelled, marked = true),  // waits for its series
            row(3, origSync = "awaited-series", origId = 77, status = cancelled),                 // a placeholder: goes
            row(4, origSync = "gone-series", origId = 78, status = cancelled, marked = true),     // its series is gone: goes
        )
        assertEquals(setOf(3L, 4L), OrphanPlaceholders.pick(rows, waiting = setOf("awaited-series")))
        // With nothing waiting, a series gone takes those too.
        assertEquals(setOf(2L, 3L, 4L), OrphanPlaceholders.pick(rows))
        // The sweep hands it the series the restore awaits (AwaitedSeries, review finding R7-CALDL-REV-1) and the calendar's
        // events whose download counted a failure (EventDownloadFailures' counts); a record it cannot read has every
        // guest's own exclusion of the calendar wait.
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")
        val awaited = adapter.substringAfter("private fun seriesAwaited(").substringBefore("\n    }\n")
        assertTrue(awaited, awaited.contains("val calendarId = eventMappings.firstOrNull()?.protonCalendarId ?: return emptySet()"))
        // And the events the calendar still maps: a series whose row a provider lost waits for the question's answer.
        assertTrue(awaited, awaited.contains("val out = eventMappings.mapTo(HashSet()) { it.protonEventId }"))
        assertTrue(awaited, awaited.contains("out.addAll(AwaitedSeries.of(prefs, account.name, calendarId))"))
        assertTrue(awaited, awaited.contains("rows.filter { it.marked }.mapNotNullTo(out) { it.originalSyncId }"))
        assertTrue(awaited, awaited.contains("out.addAll(EventDownloadFailures.strikesOf(prefs, account.name, calendarId).keys)"))
        assertFalse(adapter.contains("failedDownloads("))
    }

    @Test
    fun `the sweep checks the series row in every calendar and re-checks the placeholder in the delete`() {
        assertTrue(OrphanPlaceholders.DELETE_SELECTION.contains("${CalendarContract.Events.DIRTY} = 0"))
        assertTrue(OrphanPlaceholders.DELETE_SELECTION.contains("${CalendarContract.Events._SYNC_ID} IS NULL"))
        assertTrue(OrphanPlaceholders.DELETE_SELECTION.contains("${CalendarContract.Events.STATUS} = $cancelled"))
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText()
        val sweep = adapter.substringAfter("private fun sweepOrphanPlaceholders(").substringBefore("\n    }\n")
        assertTrue(sweep.contains("val picked = OrphanPlaceholders.pick(rows, waiting, mappedIds).filter { it !in alreadyGoing }"))
        assertTrue(sweep.contains("\"\${CalendarContract.Events._ID} IN (\${chunk.joinToString(\",\") { \"?\" }})\""))
        assertTrue(sweep.contains("provider.delete(uri, OrphanPlaceholders.DELETE_SELECTION, arrayOf(id.toString()))"))
        val dup = adapter.substringAfter("private fun sweepDuplicateLocalRows(").substringBefore("\n    }\n")
        assertTrue(dup.contains("sweepOrphanPlaceholders(provider, account, rows, mappedIds, toDelete + stacked, seriesAwaited(account, eventMappings, rows), calLogName)"))
    }
}
