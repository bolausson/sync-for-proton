package me.proton.sync.calendar

import me.proton.sync.api.models.CalendarEventListResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Proton's typed event listing is paged by its More field, not by full pages (2.2.10, EventListPaging): Proton filters
 * each page after paging it, so a short page can still have more behind it (the test account's 90-day window: 97 of
 * 100, More 1, then 14 more pages).
 */
class EventListPagingTest {

    @Test
    fun `a short page with More 1 is followed, a full page with More 0 is the last`() {
        assertTrue(EventListPaging.hasMore(more = 1, pageSize = 100, received = 97, page = 0))
        assertFalse(EventListPaging.hasMore(more = 0, pageSize = 100, received = 100, page = 3))
        assertFalse(EventListPaging.hasMore(more = 0, pageSize = 100, received = 15, page = 14))
    }

    @Test
    fun `without More the page size decides, as before 2_2_10`() {
        assertTrue(EventListPaging.hasMore(more = null, pageSize = 100, received = 100, page = 0))
        assertFalse(EventListPaging.hasMore(more = null, pageSize = 100, received = 99, page = 0))
    }

    @Test
    fun `a More that never ends stops at the cap`() {
        assertTrue(EventListPaging.hasMore(more = 1, pageSize = 100, received = 100, page = EventListPaging.MAX_PAGES - 2))
        assertFalse(EventListPaging.hasMore(more = 1, pageSize = 100, received = 100, page = EventListPaging.MAX_PAGES - 1))
    }

    @Test
    fun `the response reads More, absent as null`() {
        val gson = com.google.gson.Gson()
        val withMore = gson.fromJson("""{"Code":1000,"Events":[],"More":1}""", CalendarEventListResponse::class.java)
        assertEquals(1, withMore.more)
        val without = gson.fromJson("""{"Code":1000,"Events":[]}""", CalendarEventListResponse::class.java)
        assertNull(without.more)
    }

    @Test
    fun `the windowed fetch pages by More`() {
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText()
        assertTrue(adapter.contains("if (EventListPaging.hasMore(resp.body()?.more, pageSize, events.size, page)) {"))
        assertFalse(adapter.contains("if (events.size < pageSize) {"))
    }

    @Test
    fun `the list of ids goes on after a short page while the calendar holds more events`() {
        fun more(received: Int, fresh: Int, soFar: Int, total: Int?) = EventListPaging.moreIds(100, received, fresh, soFar, total)
        assertTrue(more(received = 97, fresh = 97, soFar = 97, total = 180))
        assertFalse(more(received = 83, fresh = 83, soFar = 180, total = 180))
        assertTrue(more(received = 100, fresh = 100, soFar = 100, total = 100))
        // Nothing new ends it whatever the count says, or it would never end.
        assertFalse(more(received = 0, fresh = 0, soFar = 97, total = 180))
        assertFalse(more(received = 100, fresh = 0, soFar = 100, total = 180))
        // Without a count the short page is the last, as before.
        for (total in listOf(null, -1)) assertFalse(more(received = 97, fresh = 97, soFar = 97, total = total))
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText()
        assertEquals(2, adapter.split("EventListPaging.moreIds(").size - 1)
        assertFalse(adapter.contains("if (pageIds.size < 100) break"))
    }
}
