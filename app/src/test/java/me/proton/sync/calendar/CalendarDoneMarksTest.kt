package me.proton.sync.calendar

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a calendar's sync stores of itself, and what a list of events shorter than Proton's count may take off the phone
 * (2.3.2, B-039). The two stories are those of whole syncs that lost an event through 2.3.1, around the adapter's few lines,
 * which the last tests hold to its source.
 */
class CalendarDoneMarksTest {

    private class Proton(vararg events: String) {
        var counter = 1
        val versions = events.associateWithTo(LinkedHashMap()) { 1 }
        fun change(event: String) { versions[event] = versions.getValue(event) + 1; counter++ }
    }

    /** The phone and what it stored, one sync as syncCalendarEvents goes. */
    private class Phone {
        val versions = HashMap<String, Int>()
        var stored: String? = null
        var range: String? = null
        var reads = 0

        /** [failing]: a GET of it fails and fails the run; [afterReading]: what happens on Proton once every event was read. */
        fun sync(proton: Proton, wanted: String, events: Collection<String>, failing: Set<String> = emptySet(), afterReading: () -> Unit = {}) {
            val before = "counter-${proton.counter}"
            val forced = range != null && range != wanted || range == null && stored != null
            if (before == stored && !forced) return
            reads++
            for (e in events) if (e !in failing) versions[e] = proton.versions.getValue(e)
            afterReading()
            val left = events.any { it in failing }
            if (!left) stored = before
            if (left) return
            range = wanted
        }
    }

    @Test
    fun `an event whose GET failed after a change of the range comes with the next sync, though Proton's counter is quiet`() {
        val proton = Proton("near", "far")
        val phone = Phone()
        repeat(2) { phone.sync(proton, "custom", listOf("near")) }
        assertEquals("a quiet calendar is skipped", 1, phone.reads)
        phone.sync(proton, "all", listOf("near", "far"), failing = setOf("far"))
        assertEquals("custom", phone.range)
        phone.sync(proton, "all", listOf("near", "far"))
        assertEquals(1, phone.versions["far"])
        repeat(3) { phone.sync(proton, "all", listOf("near", "far")) }
        assertEquals("then it is skipped again", 3, phone.reads)
    }

    @Test
    fun `a change made after its event was read comes with the next sync, however many runs in a row meet one`() {
        for (runs in 1..12) {
            val proton = Proton("a", "b")
            val phone = Phone()
            phone.sync(proton, "all", listOf("a", "b"))
            proton.change("b")
            repeat(runs) { phone.sync(proton, "all", listOf("a", "b"), afterReading = { proton.change("a") }) }
            val reads = phone.reads
            repeat(3) { phone.sync(proton, "all", listOf("a", "b")) }
            assertEquals("$runs", proton.versions, phone.versions)
            assertEquals("one more read, then none: $runs", reads + 1, phone.reads)
        }
    }

    // ---- The adapter ---------------------------------------------------------------------------------------------------

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")
    private val adapter = source("calendar/CalendarSyncAdapter.kt")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines()
            .filterNot { it.trim().startsWith("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
    }

    @Test
    fun `a run that failed and left something behind stores no mark, and the counter is the one read before the download`() {
        val sync = body("private suspend fun syncCalendarEvents(")
        val stop = sync.indexOf("if (left && syncResult.stats.numIoExceptions > failuresBefore) return")
        assertTrue(sync, sync.indexOf("val failuresBefore = syncResult.stats.numIoExceptions") in 0 until sync.indexOf("getCalendarModelEventLatest("))
        assertTrue(sync, sync.indexOf("val left = persistModelEventId(") in 0 until stop)
        for (mark in listOf("putString(rangeKey, currentRange)", "putString(sweepDayKey, today)", "fetchedWholeKey(account.name, calInfo.id), fetchedRange == null)")) {
            assertTrue(mark, sync.indexOf(mark) > stop && stop >= 0)
        }
        assertEquals("read once, before the download", 1, Regex(Regex.escape("getCalendarModelEventLatest(")).findAll(adapter).count())
        val persist = body("private suspend fun persistModelEventId(")
        assertTrue(persist, persist.contains("calendarSyncDao.setModelEventId(account.name, calInfo.id, currentModelEventId)"))
        assertTrue(persist, persist.trimEnd().endsWith("return fetchHadFailures || retryRemoval"))
        // The counter of a calendar still recorded, never the mapping as it was read before the download.
        assertFalse(persist, persist.contains("upsert("))
        assertTrue(source("db/daos/SyncDaos.kt").contains("UPDATE calendar_sync SET last_model_event_id = :modelEventId WHERE account_name = :accountName AND proton_calendar_id = :protonId"))
    }

    @Test
    fun `a list shorter than Proton's count takes only what Proton says does not exist, and never asks for what the user answered`() {
        val flat = body("private suspend fun fetchEventsFlat(")
        val check = flat.indexOf("if (allIds.size < totalEventCount) { val more = lackingInShortList(account, calInfo, calLogName, totalEventCount, known) ?: run { recordEventListingFailed(account, calInfo, null, null) return null }")
        assertTrue(flat, check in 0 until flat.indexOf("getEventOrNote("))
        assertTrue(body("private suspend fun fetchEventsDense(").contains("if (listed.size >= total) listed else lackingInShortList(account, calInfo, calLogName, total, listed)?.let { listed + it }"))
        val lacking = body("private suspend fun lackingInShortList(")
        assertTrue(lacking, lacking.contains("val more = (fetchAllEventIds(account, calInfo, calLogName) ?: return null) - listed"))
        assertTrue(lacking, lacking.contains("if (short <= 0) return more"))
        for (answer in listOf("pendingIds", "keptIds", "confirmedIds")) assertTrue(answer, lacking.contains("RemoteDeletionGuard.$answer(context, guard, account.name)"))
        assertTrue(lacking, lacking.contains(".filter { it !in listed && it !in more && it !in spokenOf }"))
        assertTrue(lacking, lacking.contains(
            "if (lacking.size > MAX_UNLISTED) { if (short <= prefs.getInt(shortKey, 0)) return more " +
                "if (short <= MAX_UNLISTED) prefs.edit().putInt(shortKey, short).apply() return null }"
        ))
        // One whose request failed otherwise counts as listed: it can never stop the calendar, and does not leave.
        assertTrue(lacking, lacking.contains("val there = lacking - failures.filter { EventDownloadFailures.isGone(it.httpCode, it.protonCode) }.mapTo(HashSet()) { it.eventId }"))
        assertTrue(lacking, lacking.trimEnd().endsWith("return more + there"))
        // It drops no answer and removes nothing itself.
        assertFalse(lacking, lacking.contains("prune") || lacking.contains("delete"))
    }
}
