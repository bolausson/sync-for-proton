package me.proton.sync.calendar

import android.provider.CalendarContract
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Which cancelled occurrences of a series go up as its EXDATE set (CancelledExdates, B-119, 2.2.10): the user's own
 * deletions and the download's placeholders, never Proton's own cancelled single edit (a cancelled exception with its own
 * _SYNC_ID), nor a tombstone. Through 2.2.9 every update of a series that carried a deleted occurrence sent the date of
 * each such edit as an EXDATE of the series too.
 */
class CancelledExdatesTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    /** The code of the function that starts with [signature], up to its closing brace at four spaces, on one line. */
    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    @Test
    fun `the set takes a series' live cancelled occurrences that are no event of their own on Proton`() {
        val (selection, args) = CancelledExdates.selection(42)
        assertEquals(
            "${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.STATUS} = ? AND " +
                "${CalendarContract.Events.DELETED} = 0 AND TRIM(COALESCE(${CalendarContract.Events._SYNC_ID},'')) = '' AND " +
                "(${GuestExclusions.MARK_COLUMN} IS NULL OR ${GuestExclusions.MARK_COLUMN} != ?)",
            selection
        )
        assertArrayEquals(arrayOf("42", CalendarContract.Events.STATUS_CANCELED.toString(), CancelledExdates.OLD_FORM), args)
        assertEquals("one argument per placeholder", selection.count { it == '?' }, args.size)
        // Wherever the occurrence sits: a cancelled date in another calendar than its series is still one of its dates
        // (NewEventHoldRules counts on that). Pending or sent: a deletion sent earlier and a placeholder hold dates Proton
        // has, which every update of the series carries.
        assertFalse(selection, selection.contains(CalendarContract.Events.CALENDAR_ID))
        assertFalse(selection, selection.contains(CalendarContract.Events.DIRTY))
    }

    @Test
    fun `the series' update and the full re-sync's check read the same set`() {
        // The upload collects the set with this selection, and nothing else decides it.
        val collect = body("private fun collectCancelledExdates(")
        assertTrue(collect, collect.contains("val (selection, args) = CancelledExdates.selection(parentAndroidId)"))
        assertTrue(collect, collect.contains("selection, args, null ) ?: return exdates"))
        assertFalse(collect, collect.contains("${'$'}{CalendarContract.Events.ORIGINAL_ID} = ?"))
        // A row without an original instance time names no date (getLong read it as 0, an EXDATE of 1970).
        assertTrue(collect, collect.indexOf("if (c.isNull(0)) continue") in 0 until collect.indexOf("exdates.add(dates.value(c.getLong(0)))"))
        // The rows whose state decides the update's emails in a Local to Remote full re-sync are those it carries.
        val (series, seriesArgs) = FullResyncCalendar.seriesRowsQuery(42)
        assertTrue(series, series.endsWith(
            "(${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.STATUS} = ? AND " +
                "${CancelledExdates.NO_PROTON_EVENT_SQL}))"
        ))
        assertEquals(CalendarContract.Events.STATUS_CANCELED.toString(), seriesArgs.last())
    }

    @Test
    fun `a series with none of the phone's cancelled dates goes up only for its own change`() {
        // Proton's own cancelled single edit still asks for its series' upload (uploadModifiedRow): with no date in the set
        // the series goes up only when its own row waits for an upload (the review of the merge of B-119 with the guest's
        // deletions: an empty set answered DONE and sent nothing, and the series' own row, a guest's answer or the
        // organiser's edit, then read that outcome as its own upload and waited a sync), and then once in the run.
        val parent = body("private suspend fun uploadCancelledOccurrenceParent(")
        val collected = parent.indexOf("val exdates = collectCancelledExdates(provider, account, parentId)")
        val guarded = parent.indexOf(
            "val outcome = before ?: if (!parentUpdateGoes(provider, parentId, exdates.size, guest)) UploadOutcome.DONE else uploadModifiedEvent("
        )
        assertTrue(parent, collected >= 0 && guarded > collected)
        val goes = body("private fun parentUpdateGoes(")
        assertTrue(goes, goes.contains("val goes = dates > 0 || isRowDirty(provider, parentId)"))
        assertTrue(goes, goes.contains("if (!guest) SyncLog.i(TAG, CancelledExdates.uploadLine(parentId, dates, goes))"))
        // Its log line says which it was; the one of an upload with dates reads as through 2.2.9.
        assertEquals("Uploading parent 7 EXDATE update (2 exclusion(s))", CancelledExdates.uploadLine(7, 2, goes = true))
        assertEquals(
            "Uploading parent 7 for its own change only: no EXDATE of it to send (its cancelled rows that asked are events " +
                "of their own on Proton, or name no occurrence)",
            CancelledExdates.uploadLine(7, 0, goes = true)
        )
        // With none and nothing of its own it no longer claims nothing was deleted (the review of B-119): a single edit a
        // calendar app cancelled went before (CancelledSingleEdits), and the rows that still ask are events of their own.
        assertEquals(
            "Parent 7: no EXDATE of it to send, so it is not sent (its cancelled rows that asked are events of their own on " +
                "Proton, or name no occurrence)",
            CancelledExdates.uploadLine(7, 0, goes = false)
        )
        // The write-back follows only an accepted set with a date in it.
        assertTrue(parent, parent.contains("if (outcome == UploadOutcome.DONE && exdates.isNotEmpty()) {"))
        // The series' own row asks for that upload with a date in its set, or while a cancelled occurrence of it waits;
        // else it goes up as itself (goesUpAlone, EventUploadRefusalsTest).
        val own = body("private suspend fun uploadOwnRow(")
        assertTrue(own, own.contains(
            "val ownExdates = collectCancelledExdates(provider, account, row.androidEventId) " +
                "if (goesUpAlone(provider, row.androidEventId, ownExdates)) { dropDatesOfOldForm(provider, account, row.androidEventId, quiet) uploadModifiedEvent("
        ))
        // And a refused upload never deletes such an edit's row (settleCancelledOccurrence): its _SYNC_ID says so.
        val read = body("private fun cancelledRowExdates(")
        assertTrue(read, read.contains("onProton = !c.isNull(1) && c.getString(1).isNotBlank()"))
    }
}
