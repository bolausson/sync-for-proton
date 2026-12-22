package me.proton.sync.api

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A refused session refresh ends the session in the same run (B-023, 2.2.10). On 2026-12-07 a calendar sync got 401, the
 * refresh 422 Code 10013 ("Invalid refresh token") after a password change, and the run ended as an ordinary failure
 * with no "sign in again": the refusal was only logged. [SessionRefusals] holds what Proton's own clients decide (which
 * answers end a session) and the marks the sync's end reads. Made-up names and tokens only.
 */
class SessionRefusalsTest {

    private val names = mutableListOf<String>()

    /** A fresh account name per test: the marks are process-wide. */
    private fun account(tag: String) = "refusal-$tag-${System.nanoTime()}@example.test".also { names += it }

    @After
    fun tearDown() {
        names.forEach { SessionRefusals.clear(it) }
        SessionRefusals.debugEndedSession = null
    }

    @Test
    fun theStatusesProtonsClientsTakeForAnEndedSessionAreRefusals() {
        // WebClients SESSION_INVALID_REFRESH_STATUSES (400, 401, 422); go-proton-api de-authenticates on 400 and 422.
        for (status in listOf(400, 401, 422)) assertTrue("$status", SessionRefusals.isRefusal(status, null))
        // Code 10013 says so whatever the status.
        assertTrue(SessionRefusals.isRefusal(422, 10013))
        assertTrue(SessionRefusals.isRefusal(200, 10013))
        assertTrue(SessionRefusals.isRefusal(409, ProtonApiError.CODE_REFRESH_TOKEN_INVALID))
        assertEquals(10013, ProtonApiError.CODE_REFRESH_TOKEN_INVALID)
    }

    @Test
    fun aRateLimitAServerErrorOrAConflictSaysNothingAboutTheSession() {
        for (status in listOf(200, 409, 429, 500, 502, 503)) {
            assertFalse("$status", SessionRefusals.isRefusal(status, null))
            assertFalse("$status with another code", SessionRefusals.isRefusal(status, 2001))
        }
    }

    @Test
    fun aMarkedSessionIsNotRefreshedAgainWithinTheWindow() {
        val name = account("known")
        SessionRefusals.mark(name, "uid-1", "refresh-1", nowMs = 1_000_000)
        assertTrue(SessionRefusals.isKnownRefused(name, "uid-1", "refresh-1", nowMs = 1_000_000 + 60_000))
        assertTrue(SessionRefusals.isKnownRefused(name, "uid-1", "refresh-1", nowMs = 1_000_000 + SessionRefusals.WINDOW_MS))
        // After the window Proton is asked again (one call per half hour for a session that is really gone).
        assertFalse(SessionRefusals.isKnownRefused(name, "uid-1", "refresh-1", nowMs = 1_000_000 + SessionRefusals.WINDOW_MS + 1))
    }

    @Test
    fun aMarkCountsOnlyForTheSessionAndRefreshTokenItWasMadeFor() {
        val name = account("other")
        SessionRefusals.mark(name, "uid-1", "refresh-1", nowMs = 1_000_000)
        // A sign-in stored another session, or a restore another refresh token: refreshed as usual.
        assertFalse(SessionRefusals.isKnownRefused(name, "uid-2", "refresh-1", nowMs = 1_000_100))
        assertFalse(SessionRefusals.isKnownRefused(name, "uid-1", "refresh-2", nowMs = 1_000_100))
        assertFalse(SessionRefusals.isKnownRefused(account("unmarked"), "uid-1", "refresh-1", nowMs = 1_000_100))
    }

    @Test
    fun aClockSetBackPastTheRefusalEndsIt() {
        val name = account("clock")
        SessionRefusals.mark(name, "uid-1", "refresh-1", nowMs = 5_000_000)
        assertFalse(SessionRefusals.isKnownRefused(name, "uid-1", "refresh-1", nowMs = 4_000_000))
    }

    @Test
    fun onlyARefusalMetSinceTheRunStartedMakesItsFailureOne() {
        val name = account("since")
        SessionRefusals.mark(name, "uid-1", "refresh-1", nowMs = 2_000_000)
        assertTrue(SessionRefusals.refusedSince(name, sinceMs = 1_900_000, nowMs = 2_000_500))
        assertTrue(SessionRefusals.refusedSince(name, sinceMs = 2_000_000, nowMs = 2_000_500))
        // A run that started after the refusal and never met it fails for its own reasons.
        assertFalse(SessionRefusals.refusedSince(name, sinceMs = 2_000_001, nowMs = 2_000_500))
        assertFalse(SessionRefusals.refusedSince(account("none"), sinceMs = 0L, nowMs = 2_000_500))
    }

    @Test
    fun aRequestStoppedByAKnownRefusalCountsAsMeetingIt() {
        // A later run's first 401 is not refreshed again, and that run has to end as an expired session too.
        val name = account("met")
        SessionRefusals.mark(name, "uid-1", "refresh-1", nowMs = 3_000_000)
        val laterRunStart = 3_000_000 + 10 * 60_000L
        assertFalse(SessionRefusals.refusedSince(name, sinceMs = laterRunStart, nowMs = laterRunStart + 1))
        assertTrue(SessionRefusals.isKnownRefused(name, "uid-1", "refresh-1", nowMs = laterRunStart + 500))
        assertTrue(SessionRefusals.refusedSince(name, sinceMs = laterRunStart, nowMs = laterRunStart + 1_000))
        // Another session's refresh never renews it.
        assertFalse(SessionRefusals.isKnownRefused(name, "uid-2", "refresh-9", nowMs = laterRunStart + 2_000))
    }

    @Test
    fun aStaleMarkIsDroppedAndAClearedOneIsGone() {
        val name = account("stale")
        SessionRefusals.mark(name, "uid-1", "refresh-1", nowMs = 1_000_000)
        assertFalse(SessionRefusals.refusedSince(name, sinceMs = 0L, nowMs = 1_000_000 + SessionRefusals.WINDOW_MS + 1))
        // Dropped: even a refusal window check right after finds nothing.
        assertFalse(SessionRefusals.isKnownRefused(name, "uid-1", "refresh-1", nowMs = 1_000_001))

        val cleared = account("cleared")
        SessionRefusals.mark(cleared, "uid-1", "refresh-1", nowMs = 1_000_000)
        SessionRefusals.clear(cleared)
        assertFalse(SessionRefusals.refusedSince(cleared, sinceMs = 0L, nowMs = 1_000_001))
        assertFalse(SessionRefusals.isKnownRefused(cleared, "uid-1", "refresh-1", nowMs = 1_000_001))
    }

    @Test
    fun theStoredReasonReadsAsAnExpiredSession() {
        // SyncNotificationHelper.friendlyMessageRes maps "session expired" to error_session_expired; FailureMessageTest
        // checks the mapping itself.
        assertTrue(SessionRefusals.SYNC_FAILURE_REASON.lowercase().contains("session expired"))
        assertFalse(SessionRefusals.SYNC_FAILURE_REASON.contains("network"))
    }

    @Test
    fun theDebugFixtureRefusesOnlyItsOwnSessionsRefresh() {
        assertNull(SessionRefusals.debugRefreshAnswer("uid-1"))
        SessionRefusals.debugEndedSession = SessionRefusals.DebugEndedSession(account("fixture"), "uid-1") { null }
        val (status, body) = SessionRefusals.debugRefreshAnswer("uid-1")!!
        assertEquals(422, status)
        assertEquals(10013, ProtonApiError.parse(body)?.first)
        assertTrue(SessionRefusals.isRefusal(status, ProtonApiError.parse(body)?.first))
        // A new sign-in's session is answered by Proton.
        assertNull(SessionRefusals.debugRefreshAnswer("uid-2"))
        assertEquals(401, ProtonApiError.parse(SessionRefusals.DEBUG_UNAUTHORIZED_BODY)?.first)
    }

    // ---- A refresh that got no answer about the session (2.2.10, found in B-023's review) ----------------------------

    @Test
    fun theDebugFixturesUnansweredModeAnswersTheRefreshAsUnavailable() {
        SessionRefusals.debugEndedSession = SessionRefusals.DebugEndedSession(account("fixture-503"), "uid-1", unanswered = true) { null }
        val (status, body) = SessionRefusals.debugRefreshAnswer("uid-1")!!
        assertEquals(503, status)
        // Never a refusal: the run fails as a server error, without asking to sign in again.
        assertFalse(SessionRefusals.isRefusal(status, ProtonApiError.parse(body)?.first))
        assertNull(SessionRefusals.debugRefreshAnswer("uid-2"))
    }

    @Test
    fun anUnansweredRefreshIsTheReasonOfTheRunThatMetIt() {
        val name = account("unanswered")
        SessionRefusals.markUnanswered(name, "Session refresh failed: HTTP 503", nowMs = 2_000_000)
        assertEquals("Session refresh failed: HTTP 503", SessionRefusals.unansweredSince(name, sinceMs = 1_900_000, nowMs = 2_000_500))
        assertEquals("Session refresh failed: HTTP 503", SessionRefusals.unansweredSince(name, sinceMs = 2_000_000, nowMs = 2_000_500))
        // A run that started after it never met it.
        assertNull(SessionRefusals.unansweredSince(name, sinceMs = 2_000_001, nowMs = 2_000_500))
        assertNull(SessionRefusals.unansweredSince(account("none"), sinceMs = 0L, nowMs = 2_000_500))
        // It says nothing about the session: no refusal, and a 401 of that session is refreshed again.
        assertFalse(SessionRefusals.refusedSince(name, sinceMs = 0L, nowMs = 2_000_500))
        assertFalse(SessionRefusals.isKnownRefused(name, "uid-1", "refresh-1", nowMs = 2_000_500))
    }

    @Test
    fun aStaleOrClearedUnansweredNoteIsGone() {
        val name = account("unanswered-stale")
        SessionRefusals.markUnanswered(name, "Session refresh failed: HTTP 429", nowMs = 1_000_000)
        assertNull(SessionRefusals.unansweredSince(name, sinceMs = 0L, nowMs = 1_000_000 + SessionRefusals.WINDOW_MS + 1))
        assertNull("dropped", SessionRefusals.unansweredSince(name, sinceMs = 0L, nowMs = 1_000_001))

        // A clock set back past it ends it too: a run that starts then cannot have met it.
        val clock = account("unanswered-clock")
        SessionRefusals.markUnanswered(clock, "Session refresh failed: HTTP 429", nowMs = 5_000_000)
        assertNull(SessionRefusals.unansweredSince(clock, sinceMs = 3_900_000, nowMs = 4_000_000))

        val cleared = account("unanswered-cleared")
        SessionRefusals.markUnanswered(cleared, "Session refresh failed: HTTP 429", nowMs = 1_000_000)
        SessionRefusals.mark(cleared, "uid-1", "refresh-1", nowMs = 1_000_000)
        SessionRefusals.clear(cleared)
        assertNull(SessionRefusals.unansweredSince(cleared, sinceMs = 0L, nowMs = 1_000_001))
        assertFalse(SessionRefusals.refusedSince(cleared, sinceMs = 0L, nowMs = 1_000_001))
    }

    @Test
    fun theRefreshsReasonStandsInForA401Only() {
        val reason = "Session refresh failed: HTTP 503"
        // The 401 such a refresh left standing, thrown (contacts) or recorded (the calendar list).
        assertEquals(reason, SessionRefusals.unansweredReasonFor("Auth failed fetching contacts: HTTP 401", reason))
        assertEquals(reason, SessionRefusals.unansweredReasonFor("Failed to fetch calendars: HTTP 401", reason))
        // Any other failure stands: a 403, a server error of its own, a 401 inside a longer number, nothing at all.
        assertNull(SessionRefusals.unansweredReasonFor("Auth failed fetching contacts: HTTP 403", reason))
        assertNull(SessionRefusals.unansweredReasonFor("Failed to fetch calendars: HTTP 500", reason))
        assertNull(SessionRefusals.unansweredReasonFor("Rejected (Code 24010)", reason))
        assertNull(SessionRefusals.unansweredReasonFor(null, reason))
        // And without such a refresh a 401 stays what it was.
        assertNull(SessionRefusals.unansweredReasonFor("Failed to fetch calendars: HTTP 401", null))
    }

    @Test
    fun theRefreshsReasonNamesTheStatusOrTheNetworkCause() {
        assertEquals("Session refresh failed: HTTP 429", SessionRefusals.unansweredReason(429, null))
        assertEquals("Session refresh failed: HTTP 503", SessionRefusals.unansweredReason(503, null))
        assertEquals(
            "Session refresh failed (network: no connection, UnknownHostException)",
            SessionRefusals.unansweredReason(null, java.net.UnknownHostException("made-up.example.test")),
        )
        assertEquals(
            "Session refresh failed (network: timeout, SocketTimeoutException)",
            SessionRefusals.unansweredReason(null, java.net.SocketTimeoutException("timeout")),
        )
        // An exception that is not the network: the plain text, which reads as an unexpected error.
        assertEquals("Session refresh failed", SessionRefusals.unansweredReason(null, IllegalStateException("made-up")))
    }
}
