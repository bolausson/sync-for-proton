package me.proton.sync.api

import me.proton.sync.NetworkCause
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap

/**
 * Proton refusing a session's refresh token (B-023, 2.2.10).
 *
 * When a request's access token has expired, TokenRefreshAuthenticator refreshes the session with its refresh token.
 * Proton refusing that ([isRefusal]: HTTP 400, 401 or 422, or Code 10013 "Invalid refresh token") means the session is
 * over: ended in Proton's session list, signed out by a password change, or expired. Up to 2.2.9 the refusal was only
 * logged and the original 401 went on, so a sync whose failed call was recorded rather than thrown (the calendar list)
 * ended as an ordinary failure: no "sign in again" notification, no pause, and the next sync asked Proton again. Seen on
 * 2026-12-07 (S23, 2.2.6) after a password change: 401, then the refresh 422 Code 10013, then only "FAILED". Proton's own
 * clients end such a session at once: WebClients (withApiHandlers.ts, SESSION_INVALID_REFRESH_STATUSES: 400, 401 and
 * 422) sends no further request of it, and go-proton-api (client.go authRefresh) runs its de-auth handlers on 400 and 422.
 *
 * Now a refusal marks the account here, in memory ([mark]), for the session it was made for (its id and refresh token;
 * a sign-in stores another). A sync that fails having met the refusal since it started ends as an expired session in the
 * same run ([refusedSince], SyncUtils.savePostSyncResult: the "sign in again" notification and the pause), and a 401 of
 * that same session within [WINDOW_MS] is not refreshed again ([isKnownRefused]): Proton's answer would be the same, and
 * every call of a run asked it once more. A mark counts as met each time it stops such a refresh, so the next run fails
 * the same way. Pure, apart from the debug fixture's hook: a JVM test runs it.
 *
 * The other outcome too (2.2.10, found in B-023's review): a refresh that got no answer about the session (no network for
 * it, too many requests, a server error: WebClients retries those later and throws the refresh's own error, never the
 * 401) left the 401 standing as well, and a run that threw it asked the user to sign in again and paused the account for
 * 30 minutes, for a session Proton never refused. Now such a refresh is noted ([markUnanswered]) with the reason it failed
 * ([unansweredReason]); a failed run that met it is an IO error that stores that reason instead of its 401
 * ([unansweredSince], [unansweredReasonFor]; SyncUtils.savePostSyncResult).
 */
internal object SessionRefusals {

    /** How long a refusal stands: no refresh of the refused session within it, and a failed sync that met it is a refusal. */
    const val WINDOW_MS = 30 * 60 * 1000L

    /**
     * What a sync that failed for a refused session stores as its reason. "Session expired" makes the failure
     * notification and the account card's failure dialog say R.string.error_session_expired
     * (SyncNotificationHelper.friendlyMessageRes).
     */
    const val SYNC_FAILURE_REASON = "Session expired: Proton refused its refresh token"

    private class Mark(val uid: String, val refreshToken: String, val refusedAtMs: Long, @Volatile var metAtMs: Long)

    private val marks = ConcurrentHashMap<String, Mark>()

    /**
     * True when Proton's answer to POST auth/v4/refresh says the session is over: HTTP 400, 401 or 422 (WebClients'
     * SESSION_INVALID_REFRESH_STATUSES; go-proton-api de-authenticates on 400 and 422), or Code 10013 whatever the
     * status. Not one that refuses the app's version (Code 5003, 2.3.2): the session is as good as before, and an update
     * of the app goes on with it. Anything else (409, 429, 5xx, no answer at all) says nothing about the session, which may still be valid.
     */
    fun isRefusal(httpStatus: Int, protonCode: Int?): Boolean =
        protonCode == ProtonApiError.CODE_REFRESH_TOKEN_INVALID ||
            (httpStatus == 400 || httpStatus == 401 || httpStatus == 422) &&
            ProtonRefusal.of(httpStatus, protonCode) != ProtonRefusal.APP_VERSION

    /** Proton refused [refreshToken], the refresh token of [accountName]'s session [uid], at [nowMs]. */
    fun mark(accountName: String, uid: String, refreshToken: String, nowMs: Long = System.currentTimeMillis()) {
        marks[accountName] = Mark(uid, refreshToken, nowMs, nowMs)
    }

    /**
     * True when Proton refused this very session of [accountName] (the id [uid] and [refreshToken]) within [WINDOW_MS]:
     * its 401 is not refreshed again. Counts as met now ([refusedSince]). A clock set back past the refusal ends it.
     */
    fun isKnownRefused(accountName: String, uid: String, refreshToken: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val mark = marks[accountName] ?: return false
        if (mark.uid != uid || mark.refreshToken != refreshToken) return false
        if (nowMs < mark.refusedAtMs || nowMs - mark.refusedAtMs > WINDOW_MS) return false
        mark.metAtMs = nowMs
        return true
    }

    /**
     * True when a request of [accountName] met a refused session at or after [sinceMs] (a sync passes its own start: a
     * refusal an earlier run met does not make this run's unrelated failure one), and within [WINDOW_MS]. A stale mark is
     * dropped.
     */
    fun refusedSince(accountName: String, sinceMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        val mark = marks[accountName] ?: return false
        if (nowMs - mark.metAtMs > WINDOW_MS) {
            marks.remove(accountName, mark)
            return false
        }
        return mark.metAtMs >= sinceMs
    }

    private class Unanswered(val reason: String, val atMs: Long)

    private val unanswered = ConcurrentHashMap<String, Unanswered>()

    /**
     * What a failed run stores for a refresh that got no answer about the session ([httpStatus], Proton's status for it;
     * else [error], why no answer came), which the failure notification and the account card read
     * (SyncNotificationHelper.friendlyMessageRes): too many requests for a 429, a server error for a 5xx, and a network
     * failure by the cause written after it (NetworkCause.describe). One refused for the app's version ([protonCode] 5003)
     * says that ([ProtonRefusal.reason]). No word of it reads as an expired session.
     */
    fun unansweredReason(httpStatus: Int?, error: Throwable?, protonCode: Int? = null): String =
        if (httpStatus != null) "$UNANSWERED_PREFIX: ${ProtonRefusal.reason(httpStatus, protonCode)}"
        else NetworkCause.describe(UNANSWERED_PREFIX, error) ?: UNANSWERED_PREFIX

    /** A refresh of [accountName]'s session got no answer about the session at [nowMs], for [reason] ([unansweredReason]). */
    fun markUnanswered(accountName: String, reason: String, nowMs: Long = System.currentTimeMillis()) {
        unanswered[accountName] = Unanswered(reason, nowMs)
    }

    /**
     * The reason of a refresh of [accountName]'s session that got no answer about the session at or after [sinceMs] (a
     * sync passes its own start), or null. One older than [WINDOW_MS], or noted after [nowMs] (the clock was set back), is
     * dropped.
     */
    fun unansweredSince(accountName: String, sinceMs: Long, nowMs: Long = System.currentTimeMillis()): String? {
        val note = unanswered[accountName] ?: return null
        if (nowMs < note.atMs || nowMs - note.atMs > WINDOW_MS) {
            unanswered.remove(accountName, note)
            return null
        }
        return note.reason.takeIf { note.atMs >= sinceMs }
    }

    /**
     * [unanswered] ([unansweredSince]) in place of [failure], a failed run's reason (its thrown error's text, or the first
     * failure it recorded), when [failure] is a 401: the 401 a refresh that got no answer left standing, which says
     * nothing about the session. Null when [failure] stands: no such refresh, or another failure (a 403, a 5xx, ...).
     */
    fun unansweredReasonFor(failure: String?, unanswered: String?): String? =
        if (unanswered != null && failure != null && UNAUTHORIZED.containsMatchIn(failure)) unanswered else null

    /** A 401 in a failure's text ("HTTP 401"), never within a longer number (a Code 24010). */
    private val UNAUTHORIZED = Regex("(?<![0-9])401(?![0-9])")

    /** How [unansweredReason] begins. */
    private const val UNANSWERED_PREFIX = "Session refresh failed"

    /** Drops the marks of [accountName]: after a sign-in that finished, and in the debug fixture's off and stop. */
    fun clear(accountName: String) {
        marks.remove(accountName)
        unanswered.remove(accountName)
    }

    /**
     * The debug build's session-refusal fixture (tools/debug/sync-debug.sh session-refusal): [accountName]'s session [uid]
     * answers as a session Proton ended, without the network. AuthInterceptor gives each of its requests a 401 and hands
     * that to [onUnauthorized] (TokenRefreshAuthenticator, as OkHttp would below the interceptor), whose refresh of the
     * session gets [debugRefreshAnswer]: refused (HTTP 422, Code 10013), or with [unanswered] Proton unavailable (HTTP
     * 503), a refresh that says nothing about the session. A session a new sign-in stores has another id and is not affected.
     */
    class DebugEndedSession(
        val accountName: String,
        val uid: String,
        val unanswered: Boolean = false,
        val onUnauthorized: (Response) -> Request?,
    )

    /** Set only by the debug build's session-refusal fixture; release builds have no code that sets it. */
    @Volatile var debugEndedSession: DebugEndedSession? = null

    /** What the fixture's requests get: Proton's answer to an access token it no longer accepts. */
    const val DEBUG_UNAUTHORIZED_BODY = "{\"Code\":401,\"Error\":\"Invalid access token (debug fixture)\"}"

    private const val DEBUG_REFUSED_REFRESH_BODY = "{\"Code\":10013,\"Error\":\"Invalid refresh token (debug fixture)\"}"

    private const val DEBUG_UNAVAILABLE_BODY = "{\"Code\":503,\"Error\":\"Service unavailable (debug fixture)\"}"

    /**
     * The fixture's answer to a refresh of the session [uid]: HTTP 422 Code 10013, or HTTP 503 when it is armed as
     * [DebugEndedSession.unanswered]; null: the real refresh.
     */
    fun debugRefreshAnswer(uid: String): Pair<Int, String>? =
        debugEndedSession?.takeIf { it.uid == uid }
            ?.let { if (it.unanswered) 503 to DEBUG_UNAVAILABLE_BODY else 422 to DEBUG_REFUSED_REFRESH_BODY }
}
