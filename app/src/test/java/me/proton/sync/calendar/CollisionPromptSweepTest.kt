package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The calendar's collision prompts go with their event (2.2.10, checked with the contacts' two stuck prompts on the Note
 * 10+): the sweep that takes them down ran at the start of each calendar sync only, so the prompt about an event that very
 * sync removed asked on until the next one. It runs once more when the sync is done. Made-up ids only.
 */
class CollisionPromptSweepTest {

    /** The events held for an answer, sync after sync: [endSweep] whether a sync sweeps when it is done, as it does since 2.2.10. */
    private class Phone(val endSweep: Boolean) {
        val mapped = linkedSetOf("e1", "e2")
        var held = linkedSetOf("e1", "e2")

        private fun sweep() { held = LinkedHashSet(sweepHolds(held, stillMapped = held.intersect(mapped), stillOnPhone = emptySet()).remaining) }

        /** One sync, which removes [gone] from the phone, or sends their deletion: row and mapping go. */
        fun sync(gone: Set<String> = emptySet()) {
            sweep()
            mapped -= gone
            if (endSweep) sweep()
        }
    }

    @Test
    fun `the prompt goes in the sync that removes its event, and the open one's stays`() {
        val phone = Phone(endSweep = true)
        phone.sync(gone = setOf("e1"))
        assertEquals(setOf("e2"), phone.held)
        phone.sync()
        phone.sync()
        assertEquals("still there, still asked about", setOf("e2"), phone.held)

        // Through 2.2.9: up until the next sync, whose start took it down.
        val old = Phone(endSweep = false)
        old.sync(gone = setOf("e1"))
        assertEquals(setOf("e1", "e2"), old.held)
        old.sync()
        assertEquals(setOf("e2"), old.held)
    }

    private val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines()
            .filterNot { it.trim().startsWith("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
    }

    @Test
    fun `each calendar sync sweeps before its download and once more when it is done`() {
        val run = body("private fun doPerformSync(")
        val performed = run.indexOf("performCalendarSync(account, provider, syncResult, triggerType)")
        val swept = run.indexOf("sweepStaleConflictHolds(account, provider)")
        // Inside the run, so a sync that failed on the way leaves it to the next one, and off performCalendarSync, which it
        // would grow (the ART limits).
        assertTrue(run, performed >= 0 && swept > performed && swept < run.indexOf("SyncUtils.savePostSyncResult("))
        val perform = body("private suspend fun performCalendarSync(")
        assertTrue(perform, perform.indexOf("sweepStaleConflictHolds(") in 0 until perform.indexOf("fetchCalendarList("))
        // Its removals, and the uploads that send the phone's deletions, are performCalendarSync's: all before the last sweep.
        for (step in listOf("applyConfirmedRemoteDeletions(", "reconcileDeletedEvents(", "uploadDirtyEvents(", "removeCalendarsGoneFromServer(")) {
            assertTrue(step, perform.contains(step))
        }
    }

    @Test
    fun `it takes a prompt down only on evidence that the event is gone`() {
        val sweep = body("private suspend fun sweepStaleConflictHolds(")
        // The provider could not be read: every hold stays, and so does its prompt.
        assertTrue(sweep, sweep.contains("?: return"))
        assertTrue(sweep, sweep.contains("protonIdsOnPhone(account, provider, unmapped) ?: held"))
        assertTrue(sweep, sweep.contains("SyncNotificationHelper.cancelEventConflict(context, account.name, protonId)"))
    }
}
