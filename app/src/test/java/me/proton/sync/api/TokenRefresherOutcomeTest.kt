package me.proton.sync.api

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What an answer to POST auth/v4/refresh means for the session, as the sync preflight's refresh reads it (2.2.10, B-023).
 * Up to 2.2.9 every failure was the same null there, and the preflight asked the user to sign in again, and paused the
 * account's syncs for 30 minutes, when the phone simply had no network at the first sync after a restore. Only Proton
 * refusing the refresh token ends the session now. Made-up tokens only.
 */
class TokenRefresherOutcomeTest {

    private val tokens =
        """{"Code":1000,"AccessToken":"made-up-access","RefreshToken":"made-up-refresh","TokenType":"Bearer","UID":"made-up-uid","Scope":"full"}"""

    @Test
    fun newTokensAreTheRefreshedSession() {
        val outcome = TokenRefresher.outcomeOf(200, tokens)
        assertTrue(outcome is TokenRefresher.Outcome.Refreshed)
        val refreshed = (outcome as TokenRefresher.Outcome.Refreshed).tokens
        assertEquals("made-up-access", refreshed.accessToken)
        assertEquals("made-up-refresh", refreshed.refreshToken)
    }

    @Test
    fun protonRefusingTheRefreshTokenEndsTheSession() {
        // The answer seen on 2026-12-07 after a password change, and the other statuses Proton's clients end a session on.
        for ((status, body) in listOf(
            422 to """{"Code":10013,"Error":"Invalid refresh token"}""",
            400 to """{"Code":2001,"Error":"Invalid input"}""",
            401 to """{"Code":401,"Error":"Invalid access token"}""",
            422 to null,
        )) {
            val outcome = TokenRefresher.outcomeOf(status, body)
            assertTrue("$status $body", outcome is TokenRefresher.Outcome.Refused)
        }
        // Code 10013 in an answer without tokens, whatever its status.
        assertTrue(TokenRefresher.outcomeOf(200, """{"Code":10013,"Error":"Invalid refresh token"}""") is TokenRefresher.Outcome.Refused)
    }

    @Test
    fun anythingElseLeavesTheSessionAsItIs() {
        for ((status, body) in listOf(
            429 to """{"Code":2028,"Error":"Too many recent requests"}""",
            500 to null,
            503 to "<html>maintenance</html>",
            409 to """{"Code":2500}""",
            200 to "not json",
            200 to """{"Code":1000}""",
            200 to """{"Code":1000,"AccessToken":"made-up-access"}""",
            200 to """{"Code":12087,"Error":"Invalid verification token"}""",
        )) {
            val outcome = TokenRefresher.outcomeOf(status, body)
            assertTrue("$status $body", outcome is TokenRefresher.Outcome.Failed)
        }
    }

    @Test
    fun aSessionWithoutItsIdOrRefreshTokenCannotBeRefreshedAtAll() {
        // Nothing a later try could do better: the sign-in-again path, as before 2.2.10, never an endless IO retry.
        assertTrue(TokenRefresher.refresh("", "made-up-refresh") is TokenRefresher.Outcome.Refused)
        assertTrue(TokenRefresher.refresh("made-up-uid", "") is TokenRefresher.Outcome.Refused)
    }

    @Test
    fun theDetailCarriesTheStatusAndCodeButNeverTheBody() {
        val refused = TokenRefresher.outcomeOf(422, """{"Code":10013,"Error":"Invalid refresh token","RefreshToken":"made-up-secret"}""")
        val detail = (refused as TokenRefresher.Outcome.Refused).detail
        assertEquals("HTTP 422 (Code 10013: Invalid refresh token)", detail)
        assertFalse(detail.contains("made-up-secret"))
    }

    @Test
    fun aFailedRefreshCarriesTheReasonItsRunRecords() {
        // What the preflight's failed run stores and the failure notification names (2.2.10): the status, never a word
        // that reads as an expired session, and never the body.
        val limited = TokenRefresher.outcomeOf(429, """{"Code":2028,"Error":"Too many recent requests"}""") as TokenRefresher.Outcome.Failed
        assertEquals("Session refresh failed: HTTP 429", limited.reason)
        val down = TokenRefresher.outcomeOf(503, "<html>maintenance</html>") as TokenRefresher.Outcome.Failed
        assertEquals("Session refresh failed: HTTP 503", down.reason)
        val odd = TokenRefresher.outcomeOf(200, """{"Code":1000,"AccessToken":"made-up-secret"}""") as TokenRefresher.Outcome.Failed
        assertEquals("Session refresh failed: HTTP 200", odd.reason)
        assertFalse(odd.reason.contains("made-up-secret") || odd.detail.contains("made-up-secret"))
    }

    // ---- One more try after a short 429 (2.2.10) ---------------------------------------------------------------------

    @Test
    fun onlyAShort429IsAskedAgain() {
        // WebClients' retryHandler: the Retry-After's seconds when under RETRY_DELAY_MAX (10), else no retry.
        assertEquals(0L, TokenRefresher.rateLimitWaitMs(429, "0"))
        assertEquals(3_000L, TokenRefresher.rateLimitWaitMs(429, "3"))
        assertEquals(9_000L, TokenRefresher.rateLimitWaitMs(429, " 9 "))
        assertNull(TokenRefresher.rateLimitWaitMs(429, "10"))
        assertNull(TokenRefresher.rateLimitWaitMs(429, "3600"))
        assertNull(TokenRefresher.rateLimitWaitMs(429, "-1"))
        assertNull("an HTTP date is not waited for", TokenRefresher.rateLimitWaitMs(429, "Wed, 21 Oct 2026 07:28:00 GMT"))
        // Without the header, a second, as AuthInterceptor's first retry waits.
        assertEquals(1_000L, TokenRefresher.rateLimitWaitMs(429, null))
        assertEquals(1_000L, TokenRefresher.rateLimitWaitMs(429, ""))
        // Never for anything else: a refusal ends the session, a server error waits for the next run.
        for (status in listOf(200, 400, 401, 409, 422, 500, 503)) assertNull("$status", TokenRefresher.rateLimitWaitMs(status, "2"))
    }

    /** A client whose calls get [answers] in turn (status, Retry-After), without the network; [sent] records each call. */
    private fun canned(sent: MutableList<Request>, vararg answers: Pair<Int, String?>): OkHttpClient {
        val queue = ArrayDeque(answers.toList())
        return OkHttpClient.Builder().addInterceptor { chain ->
            sent += chain.request()
            val (code, retryAfter) = queue.removeFirst()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("made-up")
                .apply { if (retryAfter != null) header("Retry-After", retryAfter) }
                .body("""{"Code":$code}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
    }

    private val refreshRequest = Request.Builder()
        .url("https://made-up.example.test/auth/v4/refresh")
        .post("""{"RefreshToken":"made-up-refresh"}""".toRequestBody("application/json".toMediaType()))
        .build()

    @Test
    fun aShort429IsAskedOnceMoreWithTheSameRequestAfterItsWait() {
        val sent = mutableListOf<Request>()
        val waits = mutableListOf<Long>()
        val logged = mutableListOf<String>()
        val (status, body) = TokenRefresher.send(canned(sent, 429 to "2", 200 to null), refreshRequest, sleep = { waits += it }, log = { logged += it })
        assertEquals(200, status)
        assertEquals("""{"Code":200}""", body)
        assertEquals(listOf(2_000L), waits)
        assertEquals(2, sent.size)
        assertEquals(sent[0].url, sent[1].url)
        assertEquals(1, logged.size)
        assertFalse("never a token in the log", logged.single().contains("made-up-refresh"))
    }

    @Test
    fun onlyOnceAndNotForALongWaitOrAnotherStatus() {
        // A second 429 is the answer: the run fails as too many requests.
        val twice = mutableListOf<Request>()
        assertEquals(429, TokenRefresher.send(canned(twice, 429 to "1", 429 to "1"), refreshRequest, sleep = {}, log = {}).first)
        assertEquals(2, twice.size)
        // A wait of 10 seconds or more is not waited for.
        val long = mutableListOf<Request>()
        assertEquals(429, TokenRefresher.send(canned(long, 429 to "30"), refreshRequest, sleep = { throw AssertionError("no wait") }, log = {}).first)
        assertEquals(1, long.size)
        // Every other answer goes back at once.
        for (status in listOf(200, 422, 503)) {
            val once = mutableListOf<Request>()
            assertEquals(status, TokenRefresher.send(canned(once, status to "1"), refreshRequest, sleep = { throw AssertionError("no wait") }, log = {}).first)
            assertEquals(1, once.size)
        }
    }

    @Test
    fun anInterruptedWaitKeepsThe429() {
        val sent = mutableListOf<Request>()
        val answer = TokenRefresher.send(canned(sent, 429 to "1", 200 to null), refreshRequest, sleep = { throw InterruptedException() }, log = {})
        assertEquals(429, answer.first)
        assertEquals(1, sent.size)
        // The interrupt is kept for the thread's owner (cleared here, so later tests on this thread run as before).
        assertTrue(Thread.interrupted())
    }
}
