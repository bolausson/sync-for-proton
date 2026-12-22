package me.proton.sync.account

import me.proton.sync.api.SessionRevoker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ending the session of an account Android removes (B-022, 2.2.10): what can be ended, and the one answer Android gets
 * whichever comes first, the end's outcome or the five-second timer. A second answer would make Android act on the
 * removal again. Made-up sessions only.
 */
class RemovedAccountSessionTest {

    private fun session(uid: String = "uid-1", access: String = "access-1", refresh: String = "refresh-1") =
        AccountSession(accountName = "removed@example.test", accessToken = access, refreshToken = refresh, uid = uid)

    @Test
    fun aSessionWithItsIdAndATokenCanBeEnded() {
        assertTrue(RemovedAccountSession.canEnd(session()))
        // An expired access token is refreshed once with the refresh token, only to end it (SessionRevoker).
        assertTrue(RemovedAccountSession.canEnd(session(access = "")))
        assertTrue(RemovedAccountSession.canEnd(session(refresh = "")))
    }

    @Test
    fun withoutItsIdOrAnyTokenThereIsNothingToEnd() {
        assertFalse(RemovedAccountSession.canEnd(session(uid = "")))
        assertFalse(RemovedAccountSession.canEnd(session(access = "", refresh = "")))
    }

    @Test
    fun theAnswerGoesOnceWhicheverComesFirst() {
        val sent = AtomicInteger()
        val answer = RemovedAccountSession.AnswerOnce { sent.incrementAndGet() }
        assertTrue("the end's outcome", answer.send())
        assertFalse("the timer after it", answer.send())
        assertEquals(1, sent.get())
    }

    @Test
    fun anOutcomeAndTheTimerAtOnceStillAnswerOnce() {
        repeat(50) {
            val sent = AtomicInteger()
            val answer = RemovedAccountSession.AnswerOnce { sent.incrementAndGet() }
            val start = CountDownLatch(1)
            val threads = List(4) { Thread { start.await(); answer.send() }.apply { start() } }
            start.countDown()
            threads.forEach { it.join() }
            assertEquals(1, sent.get())
        }
    }

    @Test
    fun theWaitIsShort() {
        // Android's Settings wait for the answer before they close the account's page.
        assertTrue(RemovedAccountSession.REMOVAL_WAIT_MS in 1_000L..10_000L)
    }

    @Test
    fun everyOutcomeIsDescribedInWords() {
        assertEquals("ended", RemovedAccountSession.describe(SessionRevoker.Outcome.Ended))
        assertEquals("already gone", RemovedAccountSession.describe(SessionRevoker.Outcome.AlreadyGone))
        assertEquals("refused by Proton", RemovedAccountSession.describe(SessionRevoker.Outcome.Refused("HTTP 422")))
        assertTrue(RemovedAccountSession.describe(SessionRevoker.Outcome.Failed("UnknownHostException")).contains("next start"))
    }
}
