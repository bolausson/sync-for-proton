package me.proton.sync.calendar

import me.proton.sync.db.entities.CalendarEventSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Remote to Local, a restore or "Remove" during a running sync: that sync writes mappings of events whose rows are gone, and two
 * syncs later the events were deleted on Proton (2.3.2, found by the full review with whole syncs on simulated phone storage).
 */
class WipedMappingsTest {

    private fun mapping(event: String, row: Long?) =
        CalendarEventSyncEntity(accountName = "a@example.test", protonCalendarId = "cal-1", protonEventId = event, androidEventId = row)

    @Test
    fun `mappings without their row are forgotten, those whose row is there or was never known stay`() {
        val mapped = listOf(mapping("written-back", 1), mapping("kept-on-phone", 2), mapping("no-row-yet", null))
        assertEquals(listOf("written-back"), WipedMappings.leftBehind(mapped, rows = setOf(2L)))
        assertEquals(emptyList<String>(), WipedMappings.leftBehind(mapped, rows = setOf(1L, 2L)))
    }

    @Test
    fun `asked before anything comes down, of every calendar while Remote to Local is open, never while Local to Remote is`() {
        val source = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText()
        val run = source.substringAfter("private suspend fun performCalendarSync(").substringBefore("\n    /**")
        val at = run.indexOf("forgetWipedMappings(account, provider)")
        assertTrue("called", at >= 0)
        assertTrue("before the calendar list and every download", at < run.indexOf("fetchCalendarList("))
        assertTrue("after the restore, which leaves mappings on purpose", at > run.indexOf("applyBulkDeletionRestore("))
        val step = source.substringAfter("private suspend fun forgetWipedMappings(").substringBefore("\n    }").replace(Regex("\\s+"), " ")
        assertTrue(step, step.contains("mappedCalendarIdsByAccount(account.name).filter { it !in recorded }"))
        assertTrue(step, step.contains("?.localToRemote == true) return"))
        assertTrue("rows that cannot be read forget nothing", step.contains("?: continue"))
        assertTrue(step, step.contains("val recorded = if (resync != null) emptySet() else"))
        assertTrue("a deletion the user confirmed still goes up", step.contains("leftBehind(mapped, rows).filter { it !in confirmed }"))
        assertTrue("the calendar is read again", step.contains("setModelEventId(account.name, calendarId, null)"))
        val pass = source.substringAfter("private suspend fun reconcileDeletedEvents(").substringBefore("BulkDeletionGuard.startPass(")
        assertTrue("nothing missing counts as deleted while Remote to Local is open", pass.contains("?.remoteToLocal == true) {"))
    }

    @Test
    fun `Remove takes the calendars' mappings before the rows and the events' after them`() {
        val source = File("src/main/java/me/proton/sync/SyncedDataRemover.kt").readText()
        val remove = source.substringAfter("suspend fun removeCalendars(").substringBefore("\n    }\n")
        val calendars = remove.indexOf("db.calendarSyncDao().deleteAllByAccount(account.name)")
        val rows = remove.indexOf("CalendarLeavesPhone.deleteRows(")
        val events = remove.indexOf("db.calendarEventSyncDao().deleteAllByAccount(account.name)")
        assertTrue("$calendars $rows $events", calendars in 0 until rows && rows < events)
        assertTrue("and the calendars' once more", remove.lastIndexOf("db.calendarSyncDao().deleteAllByAccount(account.name)") > events)
    }
}
