package me.proton.sync.calendar

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A new series and a new occurrence of it, both made before the first sync, reach Proton as one series (2.2.12). */
class NewSeriesFirstTest {

    private fun row(id: Long, series: Long? = null, syncId: String? = null, deleted: Int = 0) =
        DirtyRow(androidEventId = id, androidCalId = 1, deleted = deleted, syncId = syncId, originalId = series)

    private fun batches(rows: List<DirtyRow>) = NewSeriesFirst.inOrder(rows, NewSeriesFirst.later(rows)).map { batch -> batch.map { it.androidEventId } }

    @Test
    fun `an occurrence of a new series goes up after the series, whichever row comes first`() {
        assertEquals(listOf(listOf(10L, 12L), listOf(11L)), batches(listOf(row(11, series = 10), row(10), row(12))))
        // The whole upload with rows that give a series its UID as they go, as the create does: no occurrence reads it too early.
        val uids = HashMap<Long, String>()
        val rows = listOf(row(21, series = 20), row(22, series = 20), row(20))
        val sent = ArrayList<Pair<Long, String?>>()
        for (batch in NewSeriesFirst.inOrder(rows, NewSeriesFirst.later(rows))) for (r in batch) {
            if (r.originalId == null) uids[r.androidEventId] = "made-up@example.test"
            sent += r.androidEventId to uids[r.originalId ?: r.androidEventId]
        }
        assertEquals(3, sent.size)
        assertTrue("$sent", sent.all { it.second == "made-up@example.test" })
    }

    @Test
    fun `every other row goes up as before`() {
        // One that is on Proton as well: the answer to its upload may have been lost, and then its invitation goes in this run (review of 2.2.12).
        assertEquals(listOf(listOf(10L), listOf(11L)), batches(listOf(row(11, series = 10), row(10, syncId = "made-up"))))
        // The series is deleted, or is not in this run; and a run with none of them is one batch.
        assertEquals(listOf(listOf(11L, 10L)), batches(listOf(row(11, series = 10), row(10, deleted = 1))))
        assertEquals(listOf(listOf(11L, 12L)), batches(listOf(row(11, series = 10), row(12))))
        assertEquals(listOf(listOf(11L, 10L)), batches(listOf(row(11, series = 10, deleted = 1), row(10))))
        assertEquals(emptyList<List<Long>>(), batches(emptyList()))
    }

    @Test
    fun `an occurrence waits only while its new series is still to go up`() {
        assertTrue(NewSeriesFirst.waits(cancelled = false, mapped = false, seriesMapped = false, seriesPending = true))
        // The series is there, or was given up; the occurrence is on Proton already; a cancelled one goes with its series.
        assertFalse(NewSeriesFirst.waits(cancelled = false, mapped = false, seriesMapped = true, seriesPending = true))
        assertFalse(NewSeriesFirst.waits(cancelled = false, mapped = false, seriesMapped = false, seriesPending = false))
        assertFalse(NewSeriesFirst.waits(cancelled = false, mapped = true, seriesMapped = false, seriesPending = true))
        assertFalse(NewSeriesFirst.waits(cancelled = true, mapped = false, seriesMapped = false, seriesPending = true))
    }

    @Test
    fun `the upload finishes one batch before the next`() {
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        val upload = adapter.substringAfter("private suspend fun uploadDirtyRows(")
        val batch = upload.indexOf("for (batch in NewSeriesFirst.inOrder(rows, afterSeries)) coroutineScope { batch.map { row ->")
        assertTrue(batch >= 0)
        assertTrue(upload.indexOf("}.awaitAll() }") > batch)
        assertTrue(upload.contains("} else if (row.androidEventId !in afterSeries || !waitsForSeries(account, provider, row, syncResult)) { uploadModifiedRow("))
    }
}
