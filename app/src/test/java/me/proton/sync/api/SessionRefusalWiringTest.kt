package me.proton.sync.api

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A refused session refresh leads to "sign in again" in the same run (B-023, 2.2.10): the wiring a JVM test cannot run
 * (OkHttp's authenticator, the sync adapters' end), pinned in the source as HumanVerificationWiringTest does.
 */
class SessionRefusalWiringTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** The body of the function [name] in [text], up to the next member at the same indent. */
    private fun body(text: String, name: String): String {
        val start = text.indexOf("fun $name(")
        assertTrue("fun $name not found", start >= 0)
        val next = Regex("\n    (private |internal |override |@)*(fun|val|var|class|object|companion) ").find(text, start + 10)
        return text.substring(start, next?.range?.first ?: text.length)
    }

    /** The text of [text] between [from] and the first [to] after it. */
    private fun between(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("$from not found", start >= 0)
        val end = text.indexOf(to, start + from.length)
        assertTrue("$to not found after $from", end >= 0)
        return text.substring(start, end)
    }

    @Test
    fun theAuthenticatorMarksARefusedRefreshOfTheSessionTheAccountStillHolds() {
        val refresh = source("api/TokenRefreshAuthenticator.kt")
        // Proton's answer is read with the one rule (400, 401, 422, or Code 10013), and Code 10013 in an answer without
        // tokens counts too.
        assertTrue(refresh.contains("if (SessionRefusals.isRefusal(status, code)) noteRefusal(accountName, latestSession)"))
        assertTrue(refresh.contains("if (newTokens?.code == ProtonApiError.CODE_REFRESH_TOKEN_INVALID) noteRefusal(accountName, latestSession)"))
        // Only when the account still holds the refused session id and refresh token: a sign-in or a restore stored others.
        val note = body(refresh, "noteRefusal")
        val guard = note.indexOf("if (current == null || current.uid != refused.uid || current.refreshToken != refused.refreshToken) {")
        assertTrue(guard >= 0 && guard < note.indexOf("SessionRefusals.mark(accountName, refused.uid, refused.refreshToken)"))
        // A failed refresh still goes on with a session a re-authentication stored meanwhile.
        assertEquals(2, Regex(Regex.escape("return retryWithCurrentSession(response, accountName, latestSession.uid)")).findAll(refresh).count())
    }

    @Test
    fun aKnownRefusalIsNotRefreshedAgainButANewerTokenIsTriedFirst() {
        val refresh = source("api/TokenRefreshAuthenticator.kt")
        val newer = refresh.indexOf("if (latestSession.accessToken.isNotEmpty() && requestToken != latestSession.accessToken) {")
        val known = refresh.indexOf("if (SessionRefusals.isKnownRefused(accountName, latestSession.uid, latestSession.refreshToken)) {")
        val call = refresh.indexOf("SyncLog.i(TAG, \"Refreshing token...\")")
        assertTrue(newer in 0 until known)
        assertTrue(known in 0 until call)
        assertTrue(between(refresh, "if (SessionRefusals.isKnownRefused(", "}").contains("return null"))
        // The debug fixture's answer stands in for the network only for its own session; a real refresh goes through the
        // one send that asks once more after a short 429 (2.2.10).
        assertTrue(refresh.contains("SessionRefusals.debugRefreshAnswer(latestSession.uid)\n                    ?: TokenRefresher.send(refreshClient, refreshHttpRequest, log = { SyncLog.i(TAG, it) })"))
        assertFalse(refresh.contains("refreshClient.newCall("))
        assertTrue(body(source("api/TokenRefresher.kt"), "exchange").contains("val (status, respBody) = send(client, request)"))
    }

    @Test
    fun aRefreshWithoutAnAnswerAboutTheSessionIsNotedWithItsReason() {
        // Found in B-023's review (2.2.10): a 429, a 5xx or no answer at all left the 401 standing with nothing noted, and
        // a run that threw it asked to sign in again and paused the account.
        val refresh = source("api/TokenRefreshAuthenticator.kt")
        assertTrue(refresh.contains(
            "if (SessionRefusals.isRefusal(status, code)) noteRefusal(accountName, latestSession)\n" +
                "                    else SessionRefusals.markUnanswered(accountName, SessionRefusals.unansweredReason(status, null, code))"
        ))
        assertTrue(refresh.contains(
            "if (newTokens?.code == ProtonApiError.CODE_REFRESH_TOKEN_INVALID) noteRefusal(accountName, latestSession)\n" +
                "                        else SessionRefusals.markUnanswered(accountName, SessionRefusals.unansweredReason(status, null))"
        ))
        val failed = between(refresh, "} catch (e: Exception) {\n                SyncLog.e(TAG, \"Token refresh failed\", e)", "return retryWithCurrentSession(")
        assertTrue(failed.contains("SessionRefusals.markUnanswered(accountName, SessionRefusals.unansweredReason(null, e))"))
    }

    @Test
    fun aFailedRunWhose401MetSuchARefreshIsAnIoErrorWithItsReason() {
        val post = body(source("SyncUtils.kt"), "savePostSyncResult")
        // Only when no verification and no refusal decided the run, and for the session the account still stores.
        val noted = post.indexOf("val refreshUnanswered = if (verificationRequired || sessionRefused || !sessionStillCurrent) null")
        assertTrue(noted > post.indexOf("val sessionRefused = "))
        assertTrue(post.contains("else SessionRefusals.unansweredSince(parentAccountName, sinceMs = syncStartedMs)"))
        // A thrown 401: an IO error, after the replaced-session branch and before the sign-in-again one.
        val branch = post.indexOf("} else if (err !is KeysNotUnlockedException && SessionRefusals.unansweredReasonFor(err.message, refreshUnanswered) != null) {")
        assertTrue(branch > post.indexOf("if (isAuthFailure(err) && !sessionStillCurrent) {"))
        assertTrue(branch < post.indexOf("} else if (isAuthFailure(err)) {"))
        val io = between(post, "SessionRefusals.unansweredReasonFor(err.message, refreshUnanswered) != null) {", "} else if (isAuthFailure(err)) {")
        assertTrue(io.contains("syncResult.stats.numIoExceptions++"))
        assertFalse(io.contains("pauseSyncAfterAuthFailure") || io.contains("notifyReLoginRequired") || io.contains("numAuthExceptions"))
        // Thrown or recorded, the stored reason is the refresh's where the run's reason is that 401.
        assertTrue(post.contains("val failure = SessionRefusals.unansweredReasonFor(reason, refreshUnanswered) ?: reason"))
        assertTrue(post.contains("else -> failure ?: \"Sync incomplete\""))
    }

    @Test
    fun anUnansweredRefreshsReasonIsShownAsWhatHappenedNeverAsAnExpiredSession() {
        val cases = listOf(
            SessionRefusals.unansweredReason(429, null) to listOf(R.string.error_too_many_requests, R.string.error_too_many_requests_tap_sync),
            SessionRefusals.unansweredReason(503, null) to listOf(R.string.error_server_error, R.string.error_server_error_tap_sync),
            SessionRefusals.unansweredReason(null, java.net.UnknownHostException("made-up.example.test")) to
                listOf(R.string.error_no_internet, R.string.error_no_internet_tap_sync),
        )
        for ((reason, texts) in cases) {
            assertEquals(reason, texts[0], SyncNotificationHelper.friendlyMessageRes(reason, true))
            assertEquals(reason, texts[1], SyncNotificationHelper.friendlyMessageRes(reason, false))
        }
        assertEquals(R.string.error_timeout, SyncNotificationHelper.friendlyMessageRes(SessionRefusals.unansweredReason(null, java.net.SocketTimeoutException("timeout")), true))
        assertTrue(SyncNotificationHelper.friendlyMessageRes(SessionRefusals.unansweredReason(null, IllegalStateException()), true) != R.string.error_session_expired)
        // The 401 it stands in for read as an expired session.
        assertEquals(R.string.error_session_expired, SyncNotificationHelper.friendlyMessageRes("Failed to fetch calendars: HTTP 401", true))
    }

    @Test
    fun everyRefreshOfAnAccountsOwnSessionTakesOneLock() {
        assertTrue(source("api/TokenRefreshAuthenticator.kt").contains("private val lock = REFRESH_LOCK"))
        val utils = source("SyncUtils.kt")
        assertTrue(utils.contains("synchronized(me.proton.sync.api.TokenRefreshAuthenticator.REFRESH_LOCK) {"))
        assertFalse("the preflight's own lock is gone", utils.contains("refreshLocks"))
    }

    @Test
    fun aFailedRunThatMetARefusalEndsAsAnExpiredSessionInThatRun() {
        val utils = source("SyncUtils.kt")
        val post = body(utils, "savePostSyncResult")
        assertTrue(post.contains("val sessionRefused = !verificationRequired && sessionStillCurrent && (err != null || syncResult.hasError()) &&"))
        assertTrue(post.contains("SessionRefusals.refusedSince(parentAccountName, sinceMs = syncStartedMs)"))
        // Thrown or recorded: the run's failure of either kind, before the thrown errors' own branch.
        assertTrue(post.indexOf("} else if (sessionRefused) {") in 0 until post.indexOf("} else if (err != null) {"))
        assertTrue(post.contains("endAsRefusedSession(context, parentAccountName, syncTypeLabel, err, syncResult, tag, forcedResync)"))
        assertTrue(post.contains("sessionRefused -> SessionRefusals.SYNC_FAILURE_REASON"))
        val end = body(utils, "endAsRefusedSession")
        // A hard error only (Android would retry an IO error past the pause), except a full re-sync's forced run.
        val zeroed = end.indexOf("if (forcedResync == null) syncResult.stats.numIoExceptions = 0")
        assertTrue(zeroed in 0 until end.indexOf("syncResult.stats.numAuthExceptions++"))
        assertTrue(end.contains("pauseSyncAfterAuthFailure(context, parentAccountName)"))
        assertTrue(end.contains("ProtonSyncApp.notifyReLoginRequired(context, parentAccountName, ProtonSyncApp.AuthFailReason.SESSION_EXPIRED)"))
    }

    @Test
    fun theStoredReasonIsShownAsAnExpiredSession() {
        for (retries in listOf(true, false)) {
            assertEquals(R.string.error_session_expired, SyncNotificationHelper.friendlyMessageRes(SessionRefusals.SYNC_FAILURE_REASON, retries))
        }
    }

    @Test
    fun thePreflightAsksToSignInAgainOnlyWhenProtonRefusedTheRefresh() {
        val utils = source("SyncUtils.kt")
        val flight = between(utils, "var refreshFailure: TokenRefresher.Outcome.Failed? = null", "if (session.mailboxPassword == null) {")
        assertTrue(flight.contains("if (outcome is TokenRefresher.Outcome.Failed) refreshFailure = outcome"))
        val failed = between(flight, "if (unanswered != null) {", "return PreflightResult.Abort")
        assertTrue(failed.contains("syncResult.stats.numIoExceptions++"))
        assertFalse(failed.contains("pauseSyncAfterAuthFailure") || failed.contains("notifyReLoginRequired"))
        // A hard error only for a refused app version (2.3.2, B-045), which no retry of Android's gets past.
        assertEquals(1, Regex("numAuthExceptions").findAll(failed).count())
        assertTrue(failed.contains("if (unanswered.reason.contains(ProtonRefusal.APP_VERSION_REASON)) syncResult.stats.numAuthExceptions++"))
        // A failed run with the refresh's reason, recorded and notified: Android retries no sync the user started while its
        // automatic sync is off or the account on Manual only, and a log line alone said nothing (2.2.10).
        assertTrue(failed.contains("recordPreflightFailure(context, parentAccount.name, syncTypeLabel, unanswered.reason, tag)"))
        // After the replaced-session check, before the sign-in-again path a refusal (or no refresh token) takes.
        val replaced = flight.indexOf("if (!sessionManager.isAccountsSession(parentAccount.name, session.uid)) {")
        val transient = flight.indexOf("if (unanswered != null) {")
        assertTrue(replaced in 0 until transient)
        assertTrue(transient < flight.indexOf("ProtonSyncApp.notifyReLoginRequired(context, parentAccount.name, ProtonSyncApp.AuthFailReason.SESSION_EXPIRED)"))
    }

    @Test
    fun thePreflightsFailedRunIsRecordedAsTheSyncsEndRecordsOne() {
        val record = body(source("SyncUtils.kt"), "recordPreflightFailure")
        // The adapters' labels in lower case are the sync types of the failure keys: "contacts" and "calendar".
        assertTrue(record.contains("val syncType = syncTypeLabel.lowercase()"))
        assertEquals("contacts", "Contacts".lowercase())
        assertEquals("calendar", "Calendar".lowercase())
        assertTrue(source("contacts/ContactsSyncAdapter.kt").contains("syncTypeLabel = \"Contacts\","))
        assertTrue(source("calendar/CalendarSyncAdapter.kt").contains("syncTypeLabel = \"Calendar\","))
        for (call in listOf(
            ".putLong(SyncPreferences.lastSyncFailedKey(parentAccountName, syncType), System.currentTimeMillis())",
            ".putString(SyncPreferences.lastSyncErrorMsgKey(syncType, parentAccountName), reason)",
            "SyncNotificationHelper.notifyFailure(context, parentAccountName, syncType, reason)",
        )) {
            assertTrue(call, record.contains(call))
        }
        // The same keys savePostSyncResult writes for a failed run, which the account card reads.
        val post = body(source("SyncUtils.kt"), "savePostSyncResult")
        assertTrue(post.contains(".putLong(SyncPreferences.lastSyncFailedKey(parentAccountName, syncType), now)"))
        assertTrue(post.contains(".putString(SyncPreferences.lastSyncErrorMsgKey(syncType, parentAccountName), errMsg)"))
    }

    @Test
    fun aFinishedSignInDropsTheMark() {
        assertTrue(body(source("account/LoginActivity.kt"), "onReauthComplete").contains("me.proton.sync.api.SessionRefusals.clear(existingAccountName)"))
        assertTrue(source("backup/AccountProvisioner.kt").contains("me.proton.sync.api.SessionRefusals.clear(name)"))
    }

    @Test
    fun theRevokersRefreshReadsTheSameRule() {
        val revoker = source("api/SessionRevoker.kt")
        assertTrue(revoker.contains("SessionRefusals.isRefusal(status, code) && ProtonRefusal.of(status, code) != ProtonRefusal.HUMAN_VERIFICATION -> Refresh.Refused(detail)"))
        assertFalse(revoker.contains("setOf(400, 401, 422)"))
    }

    @Test
    fun theFixtureIsDebugOnlyAndSparesSignInsAndOwnCredentials() {
        val interceptor = source("api/AuthInterceptor.kt")
        assertTrue(interceptor.contains("?: debugSessionEnded(chain, requestBuilder.build(), isAuthEndpoint || carriesOwnAuth || signInOwner != null)"))
        assertTrue(body(interceptor, "debugSessionEnded").contains("if (exempt || request.header(\"x-pm-uid\") != ended.uid) return null"))
        // Armed by the debug command only, which a release build never runs.
        val arming = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("SessionRefusals.debugEndedSession = SessionRefusals.DebugEndedSession(") }
            .map { it.name }.toList()
        assertEquals(listOf("SessionDebug.kt"), arming)
        val settings = source("settings/SyncSettingsActivity.kt")
        assertTrue(settings.contains("SessionDebug.sessionRefusal(this, account, mode)"))
        // Its unanswered mode arms the same fixture, the refresh answered 503 (2.2.10).
        val fixture = body(source("settings/SessionDebug.kt"), "sessionRefusal")
        assertTrue(fixture.contains("\"on\", \"unanswered\" -> {"))
        assertTrue(fixture.contains("SessionRefusals.DebugEndedSession(name, uid, unanswered) { authenticator.authenticate(null, it) }"))
        assertTrue(body(settings, "handleDebugCommand").contains("if (!me.proton.sync.BuildConfig.DEBUG || intent == null) return"))
    }
}
