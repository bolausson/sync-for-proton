package me.proton.sync.calendar

import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import me.proton.sync.api.models.CalendarModelEvent
import me.proton.sync.api.models.CalendarModelEventsResponse
import me.proton.sync.db.entities.CalendarEventSyncEntity
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

/**
 * A sync fetches what changed and not the whole calendar (2.3.4, B-146): with "All events" one moved appointment, or a tap on
 * "Sync now" alone, fetched every event of the calendar again.
 */
class CalendarChangesTest {

    private fun page(next: String?, vararg ids: String?, more: Int = 0, refresh: Int = 0): Response<CalendarModelEventsResponse> =
        Response.success(CalendarModelEventsResponse(next, refresh, more, ids.map { CalendarModelEvent(it, 2) }))

    private fun since(cursor: String, pages: Map<String, Response<CalendarModelEventsResponse>>) =
        runBlocking { CalendarChanges.since(cursor) { pages.getValue(it) }?.ids }

    @Test
    fun `the feed is read to its end`() {
        assertEquals(emptySet<String>(), since("a", mapOf("a" to page("a"))))
        assertEquals(setOf("1", "2", "3"), since("a", mapOf("a" to page("b", "1", "2", more = 1), "b" to page("c", "2", "3"))))
        // Proton leaves the list out when nothing changed.
        assertEquals(emptySet<String>(), since("a", mapOf("a" to Response.success(CalendarModelEventsResponse("a", 0, 0, null)))))
    }

    @Test
    fun `whatever it cannot tell means fetch everything`() {
        val refused = Response.error<CalendarModelEventsResponse>(400, """{"Code":2061,"Error":"Invalid ID"}""".toResponseBody(null))
        assertNull("a cursor Proton does not know", since("a", mapOf("a" to refused)))
        assertNull("load everything anew", since("a", mapOf("a" to page("b", "1", refresh = 1))))
        assertNull("a page further on fails", since("a", mapOf("a" to page("b", "1", more = 1), "b" to refused)))
        assertNull("no way on", since("a", mapOf("a" to page("a", "1", more = 1))))
        assertNull("no way on", since("a", mapOf("a" to page(null, "1", more = 1))))
        assertNull("an event without an id", since("a", mapOf("a" to page("b", null))))
        // A feed without an end.
        var n = 0
        assertNull(runBlocking { CalendarChanges.since("0") { page("${++n}", "x$n", more = 1) } })
        assertEquals(CalendarChanges.MAX_PAGES, n)
    }

    @Test
    fun `a feed that only did not answer is asked again, not taken for one that cannot tell`() {
        fun answer(http: Int, code: Int) = Response.error<CalendarModelEventsResponse>(http, """{"Code":$code}""".toResponseBody(null))
        for ((http, code) in listOf(503 to 0, 500 to 2000, 429 to 85131, 401 to 401, 422 to 9001)) {
            val thrown = runCatching { since("a", mapOf("a" to answer(http, code))) }.exceptionOrNull()
            assertEquals("HTTP $http, Code $code", http, (thrown as? CalendarChanges.Unanswered)?.httpCode)
        }
        for ((http, code) in listOf(400 to 2061, 404 to 0, 422 to 2501)) assertNull(since("a", mapOf("a" to answer(http, code))))
    }

    @Test
    fun `the first switch for emails to guests asks for the sync that records the guests`() {
        val screen = java.io.File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText()
        assertTrue(screen.contains("if (on && !before) onCalendarSettingStored(account, \"emails to guests\")"))
        for (key in listOf("sendInvitesKey", "sendUpdatesKey", "sendCancellationsKey")) assertTrue(key, screen.contains("setSendsToGuests(account, $key, checked)"))
    }

    @Test
    fun `it reads Proton's answer`() {
        // As Proton sent it on 2026-12-26 (shortened, ids made up): a deleted event has no body, the other lists are not read.
        val answer = Gson().fromJson(
            """{"Code":1000,"CalendarModelEventID":"next==","Refresh":0,"More":0,"CalendarAlarms":[{"ID":"a","Action":1}],
               "CalendarEvents":[{"ID":"one","Action":0},{"ID":"two","Action":2,"Event":{"ID":"two","ModifyTime":1798300592}}]}""",
            CalendarModelEventsResponse::class.java
        )
        assertEquals(setOf("one", "two"), since("x", mapOf("x" to Response.success(answer))))
        assertEquals("next==", answer.next)
    }

    @Test
    fun `changed settings are told, as no event is named for new default reminders`() {
        fun settings(vararg pages: Response<CalendarModelEventsResponse>) = runBlocking { var n = 0; CalendarChanges.since("a") { pages[n++] }?.settings }
        assertEquals(false, settings(page("b", "1")))
        val changed = Response.success(CalendarModelEventsResponse("b", 0, 1, emptyList(), settings = listOf(mapOf("ID" to "s"))))
        assertEquals("also on a page before the last", true, settings(changed, page("c", "1")))
        val sync = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText()
        assertTrue(sync.contains("return changesSince(account, calInfo, calLogName, storedModelEventId, SyncPreferences.feedUnansweredKey(account.name, calInfo.id))?.takeIf { !it.settings }?.let { FlatStart(stand, it) }"))
    }

    private fun mapping(id: String, row: Long? = 1, lastModified: Long = 100, tag: String? = null, modify: Long? = 100) = CalendarEventSyncEntity(
        protonEventId = id, protonCalendarId = "c", androidEventId = row, accountName = "a", lastModified = lastModified, syncTag = tag, cachedModifyTime = modify
    )

    @Test
    fun `new, changed, marked and left ones are fetched, the others not`() {
        val mappings = listOf(
            mapping("same"), mapping("changed"), mapping("left"), mapping("no row", row = null), mapping("reset", lastModified = 0),
            mapping("retime", tag = EventRetimePlanner.RETIME_TAG), mapping("to look at", modify = -1), mapping("gone")
        ).associateBy { it.protonEventId }
        val listed = listOf("same", "changed", "left", "no row", "reset", "retime", "to look at", "new")
        assertEquals(listed - "same", CalendarChanges.toFetch(listed, mappings, setOf("changed", "gone"), stand(left = setOf("left"))))
        assertEquals(emptyList<String>(), CalendarChanges.toFetch(listOf("same"), mappings, emptySet(), stand()))
    }

    private val day = 24L * 3600 * 1000
    private fun stand(at: Long = 100 * day, left: Set<String> = emptySet()) = CalendarChanges.Stand(at, CalendarChanges.Stand.marks(left))

    @Test
    fun `what a run left is kept, and nothing kept is not the same as nothing left`() {
        for (left in listOf(emptySet(), setOf("a"), setOf("a", "b=="))) {
            val back = CalendarChanges.Stand.of(stand(5, left).text())!!
            assertEquals(5L, back.lookedAt)
            assertEquals(left, listOf("a", "b==", "c").filterTo(HashSet()) { back.isLeft(it) })
        }
        assertNull("the first run of this version", CalendarChanges.Stand.of(null))
        assertNull(CalendarChanges.Stand.of("")); assertNull(CalendarChanges.Stand.of("someEventId=="))
        assertNull("too many", stand(left = (0..CalendarChanges.MOST_LEFT).map { "id$it" }.toSet()).text())
    }

    @Test
    fun `every event is looked at once a week, by the user's own sync once a month`() {
        fun look(days: Int, every: Long = CalendarChanges.LOOK_MILLIS) = stand().needsLook((100 + days) * day, every)
        assertEquals(listOf(false, false, true, true), listOf(0, 7, 8, 40).map { look(it) })
        assertEquals(listOf(false, false, true), listOf(8, 30, 31).map { look(it, CalendarChanges.LOOK_LATEST_MILLIS) })
        assertTrue("a clock set back", look(-1))
    }

    @Test
    fun `the run stores what it left before the calendar's counter`() {
        val sync = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText()
        val body = sync.substringAfter("private suspend fun syncCalendarEvents(").substringBefore("\n    }\n")
        assertTrue(body.indexOf("noteForNextFetch(") in 0 until body.indexOf("persistModelEventId("))
        assertTrue(sync.contains("if (text == null) remove(key) else putString(key, text) }.commit()"))
        // The feed before the list of ids: what happens between the two is named by the feed the next time.
        val flat = sync.substringAfter("private suspend fun fetchEventsFlat(").substringBefore("\n    }\n")
        assertTrue(flat.indexOf("flatStartOf(") in 0 until flat.indexOf("getCalendarEventIds("))
    }
}
