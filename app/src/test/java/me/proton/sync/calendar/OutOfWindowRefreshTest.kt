package me.proton.sync.calendar

import me.proton.sync.db.entities.CalendarEventSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-013 (2.2.10): a windowed run of a Custom range downloads by id the mapped events Proton's window did not return
 * but whose phone row still reaches into the range (Proton moved them out, or ended the series before it), and those
 * marked to be downloaded again (the re-time pass's tag, the blank-event repair's stamp 0), which a windowed run never
 * downloaded outside the window. Made-up ids only.
 */
class OutOfWindowRefreshTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val DAY = 86_400_000L
        // The window: 30 days from day 100.
        const val FROM = 100 * DAY
        const val TO = 130 * DAY
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n")
    }

    private fun mapping(id: String, row: Long?, lastModified: Long = 1_000L, tag: String? = null) =
        CalendarEventSyncEntity("a@example.test", "cal", id, androidEventId = row, lastModified = lastModified, syncTag = tag)

    private fun row(id: Long, start: Long?, end: Long? = start?.plus(3_600_000L), lastDate: Long? = end,
                    series: Boolean = false, deleted: Boolean = false) =
        OutOfWindowRefresh.Row(id, start, end, lastDate, series, deleted)

    private fun pick(mappings: List<CalendarEventSyncEntity>, rows: List<OutOfWindowRefresh.Row>, window: Set<String> = emptySet(),
                     allTime: Set<String> = mappings.map { it.protonEventId }.toSet()) =
        OutOfWindowRefresh.pick(mappings, window, allTime, rows.associateBy { it.id }, FROM, TO)

    @Test
    fun `a row the window did not return but that still reaches into the range is downloaded by id`() {
        // Moved on Proton from day 110 to four months ahead: the phone still has day 110.
        val p = pick(listOf(mapping("moved", 1)), listOf(row(1, 110 * DAY)))
        assertEquals(listOf("moved"), p.ids)
        assertEquals(1, p.inRange)
        assertEquals(0, p.marked)
    }

    @Test
    fun `a series counts only by an occurrence inside the window when Android's expansion is known`() {
        // Found on the test phone (2.2.10): a yearly or quarterly series with no occurrence in a 90-day window, which
        // Proton's window rightly does not list, came down by id at every run. With the occurrences known it is left.
        val mappings = listOf(mapping("yearly", 1), mapping("weekly", 2), mapping("oneoff", 3))
        val rows = listOf(
            row(1, 10 * DAY, end = null, lastDate = null, series = true),
            row(2, 10 * DAY, end = null, lastDate = null, series = true),
            row(3, 110 * DAY)
        ).associateBy { it.id }
        val all = mappings.map { it.protonEventId }.toSet()
        val known = OutOfWindowRefresh.pick(mappings, emptySet(), all, rows, FROM, TO, occurring = setOf(2L, 3L))
        assertEquals(listOf("weekly", "oneoff"), known.ids)
        // A one-off row still counts by its own dates, whatever the expansion says.
        val oneOffOnly = OutOfWindowRefresh.pick(mappings, emptySet(), all, rows, FROM, TO, occurring = emptySet())
        assertEquals(listOf("oneoff"), oneOffOnly.ids)
        // Not known (the expansion could not be read): a series counts by its first and last dates, as before.
        val unknown = OutOfWindowRefresh.pick(mappings, emptySet(), all, rows, FROM, TO, occurring = null)
        assertEquals(listOf("yearly", "weekly", "oneoff"), unknown.ids)
        // The adapter reads the occurrences inside the same margins pick() uses, and passes them.
        val refresh = body("private suspend fun refreshOutsideWindow(")
        assertTrue(refresh, refresh.contains("val (inFrom, inTo) = OutOfWindowRefresh.innerWindow(plan.syncStart * 1000, plan.syncEnd * 1000)"))
        assertTrue(refresh, refresh.contains("OutOfWindowRefresh.readOccurring(provider, androidCalId, inFrom, inTo)"))
        assertEquals(FROM + OutOfWindowRefresh.EDGE_MARGIN_MILLIS to TO - OutOfWindowRefresh.EDGE_MARGIN_MILLIS,
            OutOfWindowRefresh.innerWindow(FROM, TO))
    }

    @Test
    fun `a series without an end reaches every later range, one that ended before it does not`() {
        // A series Proton ended before the range ("this and all future events" deleted in Proton): the phone's row has
        // no LAST_DATE yet, so it is downloaded and gets its UNTIL.
        val open = pick(listOf(mapping("s", 1)), listOf(row(1, 10 * DAY, end = null, lastDate = null, series = true)))
        assertEquals(listOf("s"), open.ids)
        val ended = pick(listOf(mapping("s", 1)), listOf(row(1, 10 * DAY, end = null, lastDate = 50 * DAY, series = true)))
        assertTrue(ended.ids.isEmpty())
        // A one-off event without LAST_DATE falls back to DTEND, then DTSTART.
        assertTrue(OutOfWindowRefresh.overlaps(row(1, 105 * DAY, end = null, lastDate = null), FROM, TO))
        assertTrue(OutOfWindowRefresh.overlaps(row(1, 90 * DAY, end = 105 * DAY, lastDate = null), FROM, TO))
        assertFalse(OutOfWindowRefresh.overlaps(row(1, 90 * DAY, end = 95 * DAY, lastDate = null), FROM, TO))
        assertFalse(OutOfWindowRefresh.overlaps(row(1, null), FROM, TO))
    }

    @Test
    fun `the window's own, Proton's deleted, rows that are gone and rows outside the range are left`() {
        val mappings = listOf(
            mapping("returned", 1), mapping("deleted", 2), mapping("gone", 3), mapping("noRow", null),
            mapping("being-deleted", 4), mapping("later", 5), mapping("earlier", 6)
        )
        val rows = listOf(
            row(1, 110 * DAY), row(2, 110 * DAY), row(4, 110 * DAY, deleted = true),
            row(5, 200 * DAY), row(6, 10 * DAY)
        )
        val p = pick(mappings, rows, window = setOf("returned"),
            allTime = setOf("returned", "gone", "noRow", "being-deleted", "later", "earlier"))
        assertTrue(p.ids.toString(), p.ids.isEmpty())
    }

    @Test
    fun `a row at the range's edge is not taken for its time alone, so it is not fetched at every run`() {
        // Within a day of either end, where Proton's reading of the range and the phone's can differ by a zone.
        val p = pick(
            listOf(mapping("start-edge", 1), mapping("end-edge", 2), mapping("inside", 3)),
            listOf(row(1, FROM - 3_600_000L, end = FROM + 3_600_000L), row(2, TO - 3_600_000L), row(3, FROM + 2 * DAY))
        )
        assertEquals(listOf("inside"), p.ids)
        // A range of two days or less takes nothing for its time.
        assertTrue(OutOfWindowRefresh.pick(listOf(mapping("a", 1)), emptySet(), setOf("a"),
            mapOf(1L to row(1, FROM + DAY / 2)), FROM, FROM + 2 * DAY).ids.isEmpty())
    }

    @Test
    fun `the one-time look takes no event that is over already`() {
        fun look(id: String, row: Long) = mapping(id, row).copy(cachedModifyTime = -1)
        val past = row(1, FROM - 90L * 86_400_000); val later = row(2, TO + 90L * 86_400_000)
        val endless = row(3, FROM - 400L * 86_400_000, lastDate = null, series = true); val ended = row(4, FROM - 400L * 86_400_000, lastDate = FROM - 86_400_000L, series = true)
        val picked = pick(listOf(look("past", 1), look("later", 2), look("endless", 3), look("ended", 4)), listOf(past, later, endless, ended))
        assertEquals(listOf("later", "endless"), picked.ids)
        // Marked for another reason it is taken all the same.
        assertEquals(listOf("past"), pick(listOf(mapping("past", 1, tag = EventRetimePlanner.RETIME_TAG).copy(cachedModifyTime = -1)), listOf(past)).ids)
    }

    @Test
    fun `an event marked to be downloaded again is taken wherever its row is`() {
        val mappings = listOf(
            mapping("retimed", 1, tag = EventRetimePlanner.RETIME_TAG),
            mapping("repaired", 2, lastModified = 0L),
            mapping("plain", 3)
        )
        val rows = listOf(row(1, 400 * DAY), row(2, 5 * DAY), row(3, 400 * DAY))
        val p = pick(mappings, rows)
        assertEquals(listOf("retimed", "repaired"), p.ids)
        assertEquals(2, p.marked)
        assertEquals(0, p.inRange)
        assertTrue(OutOfWindowRefresh.needsDownload(mappings[0]))
        assertTrue(OutOfWindowRefresh.needsDownload(mappings[1]))
        assertFalse(OutOfWindowRefresh.needsDownload(mappings[2]))
        // One the one-time look has still to see (SyncDaos.forgetModifyTimes, 2.2.11): once, as it gets its time back then.
        assertTrue(OutOfWindowRefresh.needsDownload(mappings[2].copy(cachedModifyTime = -1_790_000_000)))
        assertFalse(OutOfWindowRefresh.needsDownload(mappings[2].copy(cachedModifyTime = 1_790_000_000)))
        // Still never one the window returned (it is downloaded there), one Proton no longer has, or one whose row is gone.
        assertTrue(pick(mappings, rows, window = setOf("retimed", "repaired")).ids.isEmpty())
        assertTrue(pick(mappings, rows, allTime = setOf("plain")).ids.isEmpty())
        assertTrue(pick(mappings, emptyList()).ids.isEmpty())
    }

    @Test
    fun `the windowed fetch downloads them by id after the window, and keeps them out of the window's ids`() {
        val dense = squash(body("private suspend fun fetchEventsDense("))
        assertTrue(dense, dense.contains(
            "val windowIds = filteredMetadata.mapTo(HashSet()) { it.id }.also { ids -> filteredEvents.mapTo(ids) { it.id } }"
        ))
        assertTrue(dense, dense.contains(
            "val refreshed = refreshOutsideWindow( account, provider, calInfo, androidCalId, calLogName, plan, " +
                "existingEventMappings, windowIds, authoritativeServerIds, failedGets )"
        ))
        assertTrue(dense, dense.contains("filteredEvents + refreshed, serverEventIds, fetchHadFailures || failedGets.isNotEmpty(),"))
        assertTrue(dense, dense.contains("windowIds = windowIds,"))
        val refresh = squash(body("private suspend fun refreshOutsideWindow("))
        // Only with this run's all-time list: without it, which events are still on Proton is not known.
        assertTrue(refresh, refresh.contains("if (allTimeIds == null || existingEventMappings.isEmpty() && back.isEmpty()) return emptyList()"))
        // Since the 2.2.10 device check, with the window's occurrences (a series counts only by one inside it).
        assertTrue(refresh, refresh.contains("OutOfWindowRefresh.pick( existingEventMappings.values, windowIds, allTimeIds, rows, " +
            "plan.syncStart * 1000, plan.syncEnd * 1000, occurring )"))
        assertTrue(refresh, refresh.contains("sem.withPermit { getEventOrNote(account, calInfo, id, failures) }"))
        // The run applies them through the same gate as every other event: only what Proton changed is written.
        val sync = squash(body("private suspend fun syncCalendarEvents("))
        assertTrue(sync, sync.contains(
            "fetchEventsDense(account, provider, calInfo, androidCalId, calLogName, plan, existingEventMappings)"
        ))
    }
}
