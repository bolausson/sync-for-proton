package me.proton.sync.calendar

import android.provider.CalendarContract.Events
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An occurrence a guest deleted on the phone under 2.2.9 or older stays deleted after the update (2.2.10, review finding
 * R13-UPG-1; the owner's decision of 2026-12-19 that an occurrence a guest deletes stays deleted, GuestExclusions). Those
 * versions sent Proton the series' answer alone for it and cleared the calendar app's row, which kept the occurrence
 * hidden; 2.2.10 keeps only rows it marked itself, so the first download that wrote the series (the one-time stale-series
 * pass at the first sync, or the organiser's next change) purged the row as a placeholder and the occurrence showed again,
 * for good. The rows here are as 2.2.9 left them on a phone (read from a replay of 2.2.9's own code), on a real SQLite,
 * selected and written by the app's own rules in the order a download runs them. Made-up ids and times only.
 */
class OlderGuestExclusionsTest {

    private companion object {
        const val CALENDAR = 5L
        const val SERIES = 1L
        const val INSTANCE = 1_797_325_200_000L
        const val WEEK = 7 * 86_400_000L
    }

    private val adapter by lazy { File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n") }

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }.replace(Regex("\\s+"), " ")
    }

    /** A cancelled occurrence row of the series, [week] weeks after its first one. */
    private fun EventRowsOnSqlite.cancelled(id: Long, week: Int, vararg values: Pair<String, Any?>) = insert(
        id, Events.CALENDAR_ID to CALENDAR, Events.STATUS to Events.STATUS_CANCELED, Events.ORIGINAL_ID to SERIES,
        Events.ORIGINAL_SYNC_ID to "made-up-series", Events.ORIGINAL_INSTANCE_TIME to INSTANCE + week * WEEK, *values
    )

    /**
     * A guest's weekly series as 2.2.9 left it: the organiser's own exclusion (the download's placeholder, no title), and
     * the guest's deletion of another occurrence (the calendar app's row, titled, cleared by the upload, its date added to
     * the series' EXDATE column).
     */
    private fun phone() = EventRowsOnSqlite().apply {
        insert(
            SERIES, Events.CALENDAR_ID to CALENDAR, Events._SYNC_ID to "made-up-series", Events.TITLE to "Weekly", Events.STATUS to 1,
            Events.RRULE to "FREQ=WEEKLY", Events.EXDATE to "20261208T090000Z,20261215T090000Z"
        )
        cancelled(10, 0)                                          // the organiser's exclusion: the download's placeholder
        cancelled(11, 1, Events.TITLE to "Weekly")                // the guest's own deletion
    }

    private fun own(rowId: Long = SERIES) = GuestExclusions.olderOwn(CALENDAR, rowId, "made-up-series")

    /** The marking as the download runs it: the rows, less those a mapping names, then the mark's own update. */
    private fun EventRowsOnSqlite.mark(mapped: Set<Long> = emptySet(), rowId: Long = SERIES): Int {
        val found = ids(own(rowId)).filter { it !in mapped }
        return if (found.isEmpty()) 0 else update(mapOf(GuestExclusions.MARK_COLUMN to GuestExclusions.MARK), GuestExclusions.olderOwn(CALENDAR, rowId, "made-up-series", found))
    }

    /** The marked rows the download keeps for the series (GuestExclusions.readKept's selection). */
    private fun EventRowsOnSqlite.kept(): List<Long> = ids(
        "${Events.CALENDAR_ID} = ? AND (${Events.ORIGINAL_ID} = ? OR ${Events.ORIGINAL_SYNC_ID} = ?) AND ${Events.STATUS} = ? AND " +
            "${GuestExclusions.MARK_COLUMN} = ? AND ${Events.DELETED} = 0" to
            arrayOf(CALENDAR.toString(), SERIES.toString(), "made-up-series", Events.STATUS_CANCELED.toString(), GuestExclusions.MARK)
    )

    @Test
    fun `the guest's own deletion of 2,2,9 stays when the series is first written, the organiser's placeholder goes as before`() = phone().use { rows ->
        // Unmarked, the purge took both, and the guest's occurrence showed again.
        assertEquals(listOf(10L, 11L), rows.ids(PlaceholderPurge.selection(CALENDAR, "made-up-series", keepOwn = true, tracked = emptySet())))
        assertEquals(1, rows.mark())
        assertEquals(listOf(11L), rows.kept())
        assertEquals(1, rows.delete(PlaceholderPurge.selection(CALENDAR, "made-up-series", keepOwn = true, tracked = emptySet())))
        assertEquals(setOf(SERIES, 11L), rows.all())
        // Once marked it is 2.2.10's own: nothing more to mark at the next write.
        assertEquals(0, rows.mark())
        // The series gone or no longer repeating: it goes with the placeholders, as 2.2.10's own do.
        assertEquals(1, rows.delete(PlaceholderPurge.selection(CALENDAR, "made-up-series", keepOwn = false, tracked = emptySet())))
    }

    @Test
    fun `only a calendar app's clean, cancelled row of that series with neither a Proton id nor the mark is the guest's own`() = phone().use { rows ->
        rows.cancelled(12, 2, Events.TITLE to "Weekly", Events.DIRTY to 1)                        // deleted on the phone, not sent: the upload's
        rows.cancelled(13, 3, Events.TITLE to "Weekly", Events._SYNC_ID to "made-up-edit")        // Proton's own cancelled single edit
        rows.cancelled(14, 4, Events.TITLE to "Weekly", GuestExclusions.MARK_COLUMN to GuestExclusions.MARK) // marked by 2.2.10 already
        rows.cancelled(15, 5, Events.TITLE to "Weekly", Events.DELETED to 1)                      // a tombstone
        rows.cancelled(16, 6, Events.TITLE to "  ")                                               // no title to speak of
        rows.insert(17, Events.CALENDAR_ID to CALENDAR, Events.STATUS to 1, Events.TITLE to "Moved", Events.ORIGINAL_ID to SERIES,
            Events.ORIGINAL_SYNC_ID to "made-up-series", Events.ORIGINAL_INSTANCE_TIME to INSTANCE + 7 * WEEK) // a live occurrence
        rows.insert(18, Events.CALENDAR_ID to CALENDAR, Events.STATUS to 2, Events.TITLE to "Weekly", Events.ORIGINAL_ID to SERIES,
            Events.ORIGINAL_SYNC_ID to "made-up-series")                                           // names no occurrence
        rows.insert(19, Events.CALENDAR_ID to 6L, Events.STATUS to 2, Events.TITLE to "Weekly", Events.ORIGINAL_SYNC_ID to "made-up-series",
            Events.ORIGINAL_INSTANCE_TIME to INSTANCE)                                             // another calendar's
        rows.insert(20, Events.CALENDAR_ID to CALENDAR, Events.STATUS to 2, Events.TITLE to "Other", Events.ORIGINAL_SYNC_ID to "made-up-other",
            Events.ORIGINAL_INSTANCE_TIME to INSTANCE)                                             // another series'
        // Linked by the provider's ORIGINAL_SYNC_ID alone (a series row written again: the restore, a start-over).
        rows.insert(21, Events.CALENDAR_ID to CALENDAR, Events.STATUS to 2, Events.TITLE to "Weekly", Events.ORIGINAL_SYNC_ID to "made-up-series",
            Events.ORIGINAL_INSTANCE_TIME to INSTANCE + 8 * WEEK)
        assertEquals(listOf(11L, 21L), rows.ids(own()))
        assertEquals("a new series row, by its Proton id alone", listOf(11L, 21L), rows.ids(own(rowId = -1L)))
        // A row a mapping names is an event of its own on Proton (an edit whose id the upload took off): never marked.
        assertEquals(1, rows.mark(mapped = setOf(11L)))
        assertEquals(listOf(21L), rows.kept().filter { it != 14L })
    }

    @Test
    fun `a row changed between the read and the mark is left as it is`() = phone().use { rows ->
        val found = rows.ids(own())
        assertEquals(listOf(11L), found)
        // Restored in a calendar app meanwhile: no longer a deletion.
        rows.write(11L, mapOf(Events.STATUS to 1, Events.DIRTY to 1))
        assertEquals(0, rows.update(mapOf(GuestExclusions.MARK_COLUMN to GuestExclusions.MARK), GuestExclusions.olderOwn(CALENDAR, SERIES, "made-up-series", found)))
        assertEquals(null, rows.value(11L, GuestExclusions.MARK_COLUMN))
    }

    @Test
    fun `the download marks them before it reads the kept ones, for a guest's series only, and writes nothing it could not read`() {
        val write = body("private fun writeFetchedEventRows(")
        val mark = write.indexOf("markOlderGuestExclusions(provider, account, androidCalId, effectiveExistingId, event, vEvent)")
        assertTrue(write, mark >= 0 && mark < write.indexOf("val kept = keptGuestExclusions(provider, androidCalId, effectiveExistingId, event, vEvent, downloaded.times, existing?.cachedDtStartLine)"))
        assertEquals(1, Regex(Regex.escape("markOlderGuestExclusions(")).findAll(adapter).count() - 1)
        val marking = body("private fun markOlderGuestExclusions(")
        assertTrue(marking, marking.contains("if (event.isOrganizer != 0 || !CalendarMapper.isSeries(vEvent)) return"))
        assertTrue(marking, marking.contains("val (selection, args) = GuestExclusions.olderOwn(androidCalId, rowId ?: -1L, event.id)"))
        assertTrue(marking, marking.contains("provider.query(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), arrayOf(CalendarContract.Events._ID), selection, args, null)"))
        assertTrue(marking, marking.contains("?: throw IllegalStateException("))
        assertTrue(marking, marking.contains("val own = found - trackedRows(account, found)"))
        assertTrue(marking, marking.contains("GuestExclusions.markOlderOwn(provider, account, androidCalId, rowId ?: -1L, event.id, own)"))
        assertFalse("a failure stops this event's write", marking.contains("catch"))
        // The download's own placeholders have never had a title: the mark cannot take one of them.
        val mapper = File("src/main/java/me/proton/sync/calendar/CalendarMapper.kt").readText()
        val placeholders = mapper.substringAfter("fun buildExdateExceptionOps(").substringBefore("\n    }\n")
        assertTrue(placeholders, placeholders.contains("STATUS_CANCELED"))
        assertFalse(placeholders, placeholders.contains("TITLE"))
    }
}
