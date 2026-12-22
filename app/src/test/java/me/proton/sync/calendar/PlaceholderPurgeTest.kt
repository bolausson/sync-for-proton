package me.proton.sync.calendar

import android.provider.CalendarContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2.2.10 (B-016): a series written over its row on the phone loses the cancelled EXDATE placeholders it had, also when it
 * has no EXDATE any more or no longer repeats. Until then they were deleted only before new ones were written, so an
 * occurrence Proton restored (or every EXDATE Proton web dropped when it saved the whole series) stayed hidden on the
 * phone by its old cancelled row. Since B-036 (2.2.10) that deletion without new rows needs Proton's copy to prove the
 * EXDATEs or the rule gone (ClearedFields.exclusionsGone): a copy missing a part keeps them, as it keeps the columns. And
 * since review finding CTS-1 a row that goes on repeating by extra dates only the phone holds keeps them too: Proton's
 * single event says nothing about that series' cancelled occurrences.
 */
class PlaceholderPurgeTest {

    private val adapter: String by lazy {
        File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")
    }

    private fun squash(text: String): String = text.lines()
        .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
        .joinToString("\n") { it.substringBefore(" // ") }
        .replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n")
    }

    @Test
    fun `a series written over its row loses its old placeholders, whatever it excludes now`() {
        fun work(series: Boolean, exdates: Boolean, existed: Boolean, override: Boolean = false, gone: Boolean = true) =
            CalendarMapper.placeholderWork(series, exdates, existed, override, gone)
        // A series with EXDATEs: the old ones go and one per EXDATE comes, on a new row as on one written over (as before).
        assertEquals(CalendarMapper.PlaceholderWork.PURGE_AND_INSERT, work(series = true, exdates = true, existed = true))
        assertEquals(CalendarMapper.PlaceholderWork.PURGE_AND_INSERT, work(series = true, exdates = true, existed = false))
        assertEquals(CalendarMapper.PlaceholderWork.PURGE_AND_INSERT, work(series = true, exdates = true, existed = true, gone = false))
        // Written over its row with no EXDATE any more, or no longer repeating: the old ones go (2.2.10).
        assertEquals(CalendarMapper.PlaceholderWork.PURGE, work(series = true, exdates = false, existed = true))
        assertEquals(CalendarMapper.PlaceholderWork.PURGE, work(series = false, exdates = false, existed = true))
        assertEquals(CalendarMapper.PlaceholderWork.PURGE, work(series = false, exdates = true, existed = true))
        // A new row has none to lose; a single edit has none of its own.
        assertEquals(CalendarMapper.PlaceholderWork.NONE, work(series = true, exdates = false, existed = false))
        assertEquals(CalendarMapper.PlaceholderWork.NONE, work(series = false, exdates = false, existed = false))
        assertEquals(CalendarMapper.PlaceholderWork.NONE, work(series = false, exdates = false, existed = true, override = true))
        // B-036: unless Proton's copy proves the EXDATEs or the rule gone, the old ones stay with the columns that hold them.
        assertEquals(CalendarMapper.PlaceholderWork.NONE, work(series = true, exdates = false, existed = true, gone = false))
        assertEquals(CalendarMapper.PlaceholderWork.NONE, work(series = false, exdates = false, existed = true, gone = false))
    }

    @Test
    fun `a series deleted on the phone whose deletion has not gone up yet gets no placeholders, whatever Proton excludes`() {
        // Round 9: the download writes Proton's newer copy into the tombstone, for the deletion's cancellation; the series
        // shows no occurrence to hide, and rows written for it then would stay behind once its row goes.
        for (series in listOf(true, false)) for (exdates in listOf(true, false)) for (gone in listOf(true, false)) {
            assertEquals(
                CalendarMapper.PlaceholderWork.NONE,
                CalendarMapper.placeholderWork(series, exdates, rowExisted = true, isOverride = false, exclusionsGone = gone, rowDeleted = true)
            )
        }
    }

    @Test
    fun `a single event on Proton purges the placeholders of a series it ended, never of one the phone made of extra dates`() {
        // Proton's copy of a single event, whole: no rule, no extra dates, no EXDATE.
        val single = ClearedFields.Proof(true, setOf("UID", "DTSTAMP", "DTSTART", "DTEND", "SUMMARY"))
        fun work(proof: ClearedFields.Proof) = CalendarMapper.placeholderWork(
            isSeries = false, hasExdates = false, rowExisted = true, isOverride = false, exclusionsGone = ClearedFields.exclusionsGone(proof)
        )
        // A personal calendar whose row holds no RDATE: the series Proton made a single event loses its cancelled rows.
        assertEquals(CalendarMapper.PlaceholderWork.PURGE, work(ClearedFields.forRow(single, false, null) { false }))
        // A subscribed calendar: its feed is the only source of the extra dates, which go with the rule.
        assertEquals(CalendarMapper.PlaceholderWork.PURGE, work(ClearedFields.forRow(single, true, null) { true }))
        // A personal calendar whose row repeats by an RDATE no upload sent (CTS-1): its cancelled occurrences stay, also when
        // the row could not be read.
        assertEquals(CalendarMapper.PlaceholderWork.NONE, work(ClearedFields.forRow(single, false, null) { true }))
        assertEquals(CalendarMapper.PlaceholderWork.NONE, work(ClearedFields.forRow(single, false, null) { null }))
    }

    @Test
    fun `the download asks for that work at every write, and writes new placeholders only for EXDATEs`() {
        val write = squash(body("private fun writeFetchedEventRows("))
        assertTrue(write, write.contains(
            "val placeholders = CalendarMapper.placeholderWork( isSeries = CalendarMapper.isSeries(vEvent), " +
                "hasExdates = vEvent.getProperties<net.fortuna.ical4j.model.property.ExDate>(\"EXDATE\")?.isNotEmpty() == true, " +
                "rowExisted = effectiveExistingId != null, " +
                "isOverride = vEvent.getProperty<net.fortuna.ical4j.model.property.RecurrenceId>(\"RECURRENCE-ID\") != null, " +
                "rowDeleted = deletedRow, exclusionsGone = ClearedFields.exclusionsGone(proof) )"
        ))
        assertTrue(write, write.contains(
            "if (placeholders != CalendarMapper.PlaceholderWork.NONE) { try { " +
                "val purged = purgeExdatePlaceholders(provider, account, androidCalId, event.id, keepOwn = CalendarMapper.isSeries(vEvent)) " +
                "if (placeholders == CalendarMapper.PlaceholderWork.PURGE) {"
        ))
        // New ones only where the series has EXDATEs, in the else branch, after the purge.
        val insert = write.indexOf("CalendarMapper.buildExdateExceptionOps(")
        assertTrue(write, insert > write.indexOf("if (placeholders == CalendarMapper.PlaceholderWork.PURGE) {"))
        assertEquals(write, 1, Regex(Regex.escape("CalendarMapper.buildExdateExceptionOps(")).findAll(write).count())
        assertTrue(write, !write.contains("if (isSeries && hasExdates)"))
        // The purge still takes only this app's clean placeholders: never a user's pending deletion of an occurrence
        // (DIRTY = 1), never a cancelled single edit of Proton's (it has a _SYNC_ID and a mapping, and the mapping alone
        // keeps it since review finding R13-UI-1: KeepProtonsAnswerTest).
        val purge = squash(body("private fun purgeExdatePlaceholders("))
        assertTrue(purge, purge.contains("val (selection, args) = PlaceholderPurge.selection(androidCalId, masterProtonId, keepOwn, tracked)"))
        val (selection, _) = PlaceholderPurge.selection(5L, "made-up-series", keepOwn = false, tracked = setOf(7L, 3L))
        assertTrue(selection, selection.contains(
            "${CalendarContract.Events.STATUS} = ? AND ${CalendarContract.Events._SYNC_ID} IS NULL AND ${CalendarContract.Events.DIRTY} = 0"
        ))
        assertTrue(selection, selection.endsWith(" AND ${CalendarContract.Events._ID} NOT IN (3,7)"))
    }
}
