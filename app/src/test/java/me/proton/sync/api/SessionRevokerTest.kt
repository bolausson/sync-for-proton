package me.proton.sync.api

import kotlinx.coroutines.runBlocking
import me.proton.sync.api.SessionRevoker.Outcome
import me.proton.sync.api.SessionRevoker.Refresh
import me.proton.sync.api.SessionRevoker.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ending a Proton session the app no longer uses (2.2.5): DELETE auth/v4 with the session's own access token; on 401
 * (an expired access token) one refresh of that same session, and DELETE again. The network is stood in.
 */
class SessionRevokerTest {

    private val deletes = mutableListOf<String>()
    private var refreshes = 0

    /** What onRotated got, and how many DELETEs had gone out by then. */
    private val rotations = mutableListOf<Pair<Tokens, Int>>()

    private fun run(
        accessToken: String,
        canRefresh: Boolean,
        statuses: List<Int>,
        refresh: Refresh = Refresh.Token(Tokens("fresh", "fresh-refresh")),
        code: Int = 2001,
    ) = runBlocking {
        val answers = ArrayDeque(statuses)
        SessionRevoker.revokeNow(
            accessToken = accessToken,
            canRefresh = canRefresh,
            delete = { token -> deletes += token; answers.removeFirst() to """{"Code":$code}""" },
            refresh = { refreshes++; refresh },
            onRotated = { tokens -> rotations += tokens to deletes.size },
        )
    }

    @Test
    fun aValidSessionIsEndedWithItsOwnToken() {
        assertSame(Outcome.Ended, run("old-access", canRefresh = true, statuses = listOf(200)))
        assertEquals(listOf("old-access"), deletes)
        assertEquals(0, refreshes)
    }

    @Test
    fun anExpiredAccessTokenIsRefreshedOnceToEndTheSession() {
        assertSame(Outcome.Ended, run("old-access", canRefresh = true, statuses = listOf(401, 200)))
        assertEquals(listOf("old-access", "fresh"), deletes)
        assertEquals(1, refreshes)
    }

    @Test
    fun aSessionProtonNoLongerAcceptsIsAlreadyGone() {
        assertSame(Outcome.AlreadyGone, run("old-access", canRefresh = false, statuses = listOf(401)))
        assertSame(Outcome.AlreadyGone, run("old-access", canRefresh = true, statuses = listOf(401), refresh = Refresh.Refused("HTTP 422")))
        assertSame(Outcome.AlreadyGone, run("old-access", canRefresh = true, statuses = listOf(401, 401)))
    }

    @Test
    fun aRefreshThatFailsOtherwiseIsAFailureNotAGoneSession() {
        val outcome = run("old-access", canRefresh = true, statuses = listOf(401), refresh = Refresh.Failed("HTTP 503"))
        assertTrue(outcome is Outcome.Failed)
        assertEquals("HTTP 503", outcome.detail)
    }

    @Test
    fun anotherRefusalIsReportedWithProtonsCodeAndLeftToALaterStart() {
        // Neither ended nor gone (2.3.2): until then such an answer settled the end, and the session stayed valid.
        val outcome = run("old-access", canRefresh = true, statuses = listOf(422))
        assertTrue(outcome is Outcome.Failed && !outcome.settled)
        assertEquals("HTTP 422 (Code 2001)", outcome.detail)
        assertEquals(listOf("old-access"), deletes)
        assertEquals(0, refreshes)
    }

    @Test
    fun aRateLimitOrServerErrorIsAFailureToTryAgain() {
        for (status in listOf(429, 500, 503)) {
            deletes.clear()
            val outcome = run("old-access", canRefresh = true, statuses = listOf(status))
            assertTrue("$status", outcome is Outcome.Failed && !outcome.settled)
        }
        assertTrue("ended or gone: settled", Outcome.Ended.settled && Outcome.AlreadyGone.settled)
    }

    @Test
    fun aRefusalOfTheAccountOrTheAppLeavesTheSessionToALaterTry() {
        // A human verification (9001) or the app's version (5003) says nothing of the session: settled, it stayed valid.
        for (code in listOf(9001, 5003)) for (statuses in listOf(listOf(422), listOf(400), listOf(401, 422))) {
            val outcome = run("old-access", canRefresh = true, statuses = statuses, code = code)
            assertTrue("$code $statuses", outcome is Outcome.Failed && !outcome.settled)
        }
    }

    @Test
    fun theRefreshSaysGoneOnlyWhereProtonRefusesTheTokenItself() {
        fun refreshed(status: Int, body: String?) = SessionRevoker.refreshed(status, body)
        for ((status, code) in listOf(422 to 10013, 400 to 10013, 400 to 2001, 401 to 401, 200 to 10013)) {
            assertTrue("$status $code", refreshed(status, """{"Code":$code}""") is Refresh.Refused)
        }
        // The account's, the app's or the moment's: the session is still there.
        for ((status, code) in listOf(422 to 9001, 400 to 9001, 422 to 5003, 400 to 5003, 429 to 2028, 503 to 0, 409 to 2500, 200 to 12087)) {
            assertTrue("$status $code", refreshed(status, """{"Code":$code}""") is Refresh.Failed)
        }
        val tokens = refreshed(200, """{"Code":1000,"AccessToken":"a","RefreshToken":"r"}""") as Refresh.Token
        assertEquals("a" to "r", tokens.tokens.accessToken to tokens.tokens.refreshToken)
    }

    @Test
    fun theNewTokensOfItsOwnRefreshAreHandedOnBeforeTheSecondDelete() {
        // Proton retired the old refresh token with that refresh: a record kept for a later try takes the new pair at
        // once, before the DELETE that may fail or outlive the process, or that try is refused and takes the session for
        // gone while it stays valid (the skeptics' find).
        val outcome = run("old-access", canRefresh = true, statuses = listOf(401, 503))
        assertTrue(outcome is Outcome.Failed && !outcome.settled)
        assertEquals(1, rotations.size)
        assertEquals("fresh", rotations.single().first.accessToken)
        assertEquals("fresh-refresh", rotations.single().first.refreshToken)
        assertEquals("handed on after the first DELETE and before the second", 1, rotations.single().second)
    }

    @Test
    fun noTokensAreHandedOnWithoutARefresh() {
        run("old-access", canRefresh = true, statuses = listOf(200))
        run("old-access", canRefresh = true, statuses = listOf(503))
        run("old-access", canRefresh = true, statuses = listOf(401), refresh = Refresh.Refused("HTTP 422"))
        assertTrue(rotations.isEmpty())
        assertEquals("never printed", "Tokens", Tokens("secret-access", "secret-refresh").toString())
    }

    @Test
    fun aSessionWithoutAnAccessTokenIsRefreshedFirst() {
        assertSame(Outcome.Ended, run("", canRefresh = true, statuses = listOf(204)))
        assertEquals(listOf("fresh"), deletes)
    }
}
