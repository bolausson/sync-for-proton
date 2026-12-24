package me.proton.sync.rating

import me.proton.sync.rating.RatingRules.Sync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** When the Play version may ask Google Play for its rating card (2.2.15, B-112). */
class RatingRulesTest {

    private val hour = 3_600_000L
    private val day = 24 * hour
    private val now = 1_800_000_000_000L
    private val works = listOf(Sync(now - hour, 0), Sync(now - 2 * hour, now - 5 * day))

    private fun whyNot(
        installed: Long = now - 31 * day, syncs: List<Sync> = works, requests: Int = 0, lastRequest: Long = 0, lastTry: Long = 0, at: Long = now,
        stopped: Boolean = false, signIn: Boolean = false, questions: Int = 0
    ) = RatingRules.whyNot(RatingRules.State(installed, syncs, requests, lastRequest, lastTry, stopped, signIn, questions), at)

    @Test
    fun `after a month in which syncing works`() {
        assertNull(whyNot())
        assertNull("to the hour", whyNot(installed = now - 30 * day))
        assertNotNull(whyNot(installed = now - 30 * day + 1))
        assertNotNull("the clock set back before the install", whyNot(installed = now + day))
        // One of the two types is enough, the other switched off or never run.
        assertNull(whyNot(syncs = listOf(Sync(now - hour, 0), Sync(0, 0))))
    }

    @Test
    fun `never while something does not work`() {
        assertEquals("a sync failed last", whyNot(syncs = works + Sync(now - day, now - hour)))
        assertEquals("a sync failed last", whyNot(syncs = listOf(Sync(0, now - hour))))
        assertEquals("nothing synced within 7 days", whyNot(syncs = listOf(Sync(now - 8 * day, 0))))
        assertEquals("nothing synced within 7 days", whyNot(syncs = emptyList()))
        assertEquals("an account's syncs are paused", whyNot(syncs = listOf(Sync(now - hour, 0, pausedUntilMs = now + hour))))
        // None of these three is a failed sync, and the last success may be of yesterday.
        assertEquals("the subscription lets no sync start", whyNot(stopped = true))
        assertEquals("an account has to sign in again", whyNot(signIn = true))
        assertEquals("a question waits for an answer", whyNot(questions = 1))
        assertNull("a pause that is over", whyNot(syncs = listOf(Sync(now - hour, 0, pausedUntilMs = now - hour))))
    }

    @Test
    fun `three times in all, four months apart, and one try a day`() {
        assertNotNull(whyNot(requests = 1, lastRequest = now - 119 * day))
        assertNull(whyNot(requests = 1, lastRequest = now - 120 * day))
        assertNull(whyNot(requests = 2, lastRequest = now - 200 * day))
        assertEquals("asked 3 times already", whyNot(requests = 3, lastRequest = now - 900 * day))
        assertNotNull("the clock set back since", whyNot(requests = 1, lastRequest = now + day))
        assertEquals("tried within a day", whyNot(lastTry = now - 23 * hour))
        assertNull(whyNot(lastTry = now - day))
        assertNull("a try in the future is a clock set back", whyNot(lastTry = now + day))
    }

    @Test
    fun `the debug line names no account`() {
        assertEquals(
            "installed 744 h ago; syncs: succeeded 1 h ago, failed never; succeeded 2 h ago, failed 120 h ago; 0 question(s) waiting; 0 request(s), last never; last try never; due",
            RatingDebug.describe(RatingRules.State(now - 31 * day, works, 0, 0, 0), now)
        )
    }
}
