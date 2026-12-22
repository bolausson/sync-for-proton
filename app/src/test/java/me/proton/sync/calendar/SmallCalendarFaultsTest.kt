package me.proton.sync.calendar

import me.proton.sync.SyncNotificationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-126: rare calendar faults found while 2.2.10 was reviewed, each with where its fix sits. */
class SmallCalendarFaultsTest {

    private val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")

    private fun body(signature: String): String {
        assertEquals(signature, 2, adapter.split(signature).size)
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines().filterNot { it.trim().startsWith("//") }
            .joinToString(" ").replace(Regex("\\s+"), " ")
    }

    @Test
    fun `the notice about events given up keeps the lines nobody has seen yet`() {
        assertEquals("b\na", SyncNotificationHelper.rejectedLines("Summary\na", listOf("b")))
        assertEquals("a", SyncNotificationHelper.rejectedLines("Summary\na", listOf("a")))
        for (none in listOf(null, "", "Summary")) assertEquals("b", SyncNotificationHelper.rejectedLines(none, listOf("b")))
    }

    @Test
    fun `an event listed without its content does not end its calendar's download`() {
        val masters = body("private fun buildMasterIdByUid(")
        assertTrue(masters, masters.indexOf("== null) continue") in 0 until masters.indexOf("event.sharedEvents.asSequence()"))
        // The reclaim reads the event before the loop's own try (review of B-126).
        assertTrue(body("private fun extractEventCacheFields(").contains("(event.sharedEvents as List<EventPart>?).orEmpty()"))
        // And so does the question about one edited on the phone too, outside that try (second review).
        val ask = body("private fun notifyEventConflict(")
        assertTrue(ask, ask.contains("listOf<List<EventPart>?>(event.sharedEvents, event.calendarEvents) .firstNotNullOfOrNull { parts -> parts?.firstNotNullOfOrNull { it.author } }"))
    }

    @Test
    fun `an answer without the event leaves the edit waiting, and a series gone by a plain 404 ends the guest's deletion`() {
        val read = body("private suspend fun resolveUpdateBaseline(")
        val none = read.indexOf("if (existingEvent == null) { updateReadFailed(account, syncResult, androidEventId, protonEventId, eventDetailResponse) return null }")
        assertTrue(read, none in 0 until read.indexOf("isOrganizerOnServer = cache?.isOrganizer ?: 0"))
        assertTrue(body("private fun sendGuestEditDeletion(").contains("if (RepairHold.eventGone(read.code(), errorBody)) return null"))
        assertTrue(RepairHold.eventGone(404, null) && !RepairHold.eventGone(500, null))
    }

    @Test
    fun `a changed occurrence written but not recorded is found again, never as its series or as a cancelled one`() {
        val find = body("private fun findLocalEventBySyncId(")
        assertTrue(find, find.contains("if (isException && !single || single && c.getInt(3) == CalendarContract.Events.STATUS_CANCELED) continue"))
        assertTrue(adapter.contains("single = !extractEventCacheFields(event).recurrenceId.isNullOrBlank()"))
    }

    @Test
    fun `a series deleted during the download keeps its changed occurrences from going up before it`() {
        val leave = body("private fun leaveRowsEditedDuringDownload(")
        assertTrue(leave, leave.indexOf("DeletedSeries.changedEdits(dirtyRows).filterKeys { notes.editedMeanwhile(it.androidEventId) }") in 0 until
            leave.indexOf("dirtyRows.removeAll { notes.editedMeanwhile(it.androidEventId) }"))
        // Their ids outlast the upload of the edits, which takes them out of editsDeletedWith (review of B-126).
        assertTrue(body("private fun pruneEventDeletionRefusals(").contains("pending += rowsDeletedWithSeries rowsDeletedWithSeries.clear()"))
        assertTrue(adapter.contains("edits.mapTo(rowsDeletedWithSeries) { it.androidEventId }"))
    }

    @Test
    fun `nobody is mailed for an occurrence only the organiser had, and a guest's copy brings nobody back`() {
        assertTrue(body("private suspend fun settleEditBySeries(").contains(
            "ownQuiet == false && edit.seriesGone && isOrganizersOwnEdit(account, provider, edit.row, edit.mapping)"
        ))
        val guests = body("private fun currentGuestsOfUid(")
        assertTrue(guests, guests.contains("mapping?.cachedIsOrganizer != 0 && ("))
        assertFalse(adapter.contains("fun recordedRecurrenceId("))
    }
}
