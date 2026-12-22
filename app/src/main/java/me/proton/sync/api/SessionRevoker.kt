package me.proton.sync.api

import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog
import me.proton.sync.account.AccountSession
import me.proton.sync.api.models.RefreshTokenRequest
import me.proton.sync.api.models.RefreshTokenResponse
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Ends Proton sessions the app no longer uses (DELETE auth/v4, go-proton-api AuthDelete), with each session's own
 * credentials and never through the session store (2.2.5): the session a re-authentication replaced, the one of a
 * sign-in attempt that did not finish (account.SignInSessions), and a removed account's. Proton limits how many
 * sessions an account may have (Code 10406), and each one left behind counts until it expires.
 *
 * Safe for the session in use: the request carries the old session's own Authorization and x-pm-uid, which
 * AuthInterceptor keeps, and a 401 on auth/v4 is never refreshed or retried by TokenRefreshAuthenticator (it would retry
 * with the account's current token). Only here, on a 401 (an expired access token), the old session is refreshed once
 * with its own refresh token, explicitly, and the new tokens go to the DELETE and, at once, to the caller's
 * onRotated: Proton has retired the old refresh token by then, so a record kept for a later try (PendingSessionEnds)
 * takes the new pair before the DELETE is even sent, or a process that ends meanwhile, or a failed DELETE, would leave a
 * try that takes the session for gone. Never logs a token or a session id.
 */
internal object SessionRevoker {

    private const val TAG = "SessionRevoker"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshClient by lazy { OkHttpClient.Builder().build() }
    private val gson = Gson()

    /**
     * How an attempt to end a session went; [detail] is Proton's status and Code, or the exception, for the log.
     * [settled]: nothing more to try (ended, no longer valid, or refused for good); a [Failed] one (no network, a rate
     * limit, a server error) may be tried again later.
     */
    sealed class Outcome(val detail: String = "", val settled: Boolean = true) {
        object Ended : Outcome()
        object AlreadyGone : Outcome()
        class Refused(detail: String) : Outcome(detail)
        class Failed(detail: String) : Outcome(detail, settled = false)
    }

    /** A session's access and refresh token. toString never prints them. */
    class Tokens(val accessToken: String, val refreshToken: String) {
        override fun toString() = "Tokens"
    }

    /** A refresh of the session to end: its new tokens, Proton refusing the refresh token, or another failure. */
    sealed class Refresh {
        class Token(val tokens: Tokens) : Refresh()
        class Refused(val detail: String) : Refresh()
        class Failed(val detail: String) : Refresh()
    }

    /**
     * Ends [session] on Proton in the background; [why] says which session it is, for the log. [onRotated] gets the new
     * tokens as soon as an end had to refresh the session first, before the DELETE; [onDone] gets the outcome. Both on a
     * background thread (PendingSessionEnds keeps a record, with the latest tokens, until the outcome is settled).
     */
    fun revoke(
        api: ProtonApiClient,
        session: AccountSession,
        why: String,
        onRotated: (Tokens) -> Unit = {},
        onDone: (Outcome) -> Unit = {},
    ) {
        if (session.uid.isEmpty() || (session.accessToken.isEmpty() && session.refreshToken.isEmpty())) {
            SyncLog.i(TAG, "Nothing to end on Proton for $why: it has no credentials")
            onDone(Outcome.AlreadyGone)
            return
        }
        scope.launch {
            val outcome = try {
                revokeNow(
                    accessToken = session.accessToken,
                    canRefresh = session.refreshToken.isNotEmpty(),
                    delete = { token ->
                        val response = api.revokeSession(session.accountName, "Bearer $token", session.uid)
                        // Read before it is closed: Proton's Code and Error only, never the body.
                        response.code() to response.protonErrorSuffix()
                    },
                    refresh = { refreshAccessToken(session.uid, session.refreshToken) },
                    onRotated = { tokens ->
                        try {
                            onRotated(tokens)
                        } catch (e: Exception) {
                            SyncLog.w(TAG, "Keeping the new tokens of $why: ${e.javaClass.simpleName}")
                        }
                    },
                )
            } catch (e: Exception) {
                Outcome.Failed(e.javaClass.simpleName)
            }
            when (outcome) {
                Outcome.Ended -> SyncLog.i(TAG, "Ended $why on Proton")
                Outcome.AlreadyGone -> SyncLog.i(TAG, "Nothing to end for $why: Proton no longer accepts it")
                is Outcome.Refused ->
                    SyncLog.w(TAG, "Proton refused to end $why (${outcome.detail}); it stays valid until it expires")
                is Outcome.Failed ->
                    SyncLog.w(TAG, "Could not end $why on Proton (${outcome.detail}); it stays valid until it expires or a later try ends it")
            }
            try {
                onDone(outcome)
            } catch (e: Exception) {
                SyncLog.w(TAG, "After ending $why: ${e.javaClass.simpleName}")
            }
        }
    }

    /** A DELETE answered with this status may succeed later: a rate limit or a server error. */
    private fun retryable(status: Int) = status == 429 || status >= 500

    /**
     * The steps, apart from the network so a JVM test runs them: DELETE with [accessToken]; on 401, one [refresh] of the
     * same session (when [canRefresh]), its new tokens handed to [onRotated] at once, and DELETE again with the new
     * access token. [delete] answers the HTTP status and Proton's Code and Error (ProtonApiError's suffix) for the log.
     */
    internal suspend fun revokeNow(
        accessToken: String,
        canRefresh: Boolean,
        delete: suspend (String) -> Pair<Int, String>,
        refresh: suspend () -> Refresh,
        onRotated: suspend (Tokens) -> Unit = {},
    ): Outcome {
        if (accessToken.isNotEmpty()) {
            val (status, detail) = delete(accessToken)
            if (status in 200..299) return Outcome.Ended
            if (retryable(status)) return Outcome.Failed("HTTP $status$detail")
            if (status != 401) return Outcome.Refused("HTTP $status$detail")
        }
        if (!canRefresh) return Outcome.AlreadyGone
        val fresh = when (val refreshed = refresh()) {
            is Refresh.Token -> refreshed.tokens
            is Refresh.Refused -> return Outcome.AlreadyGone
            is Refresh.Failed -> return Outcome.Failed(refreshed.detail)
        }
        // Proton has retired the old refresh token: whoever keeps this session for a later try takes the new pair now.
        onRotated(fresh)
        val (status, detail) = delete(fresh.accessToken)
        return when {
            status in 200..299 -> Outcome.Ended
            status == 401 -> Outcome.AlreadyGone
            retryable(status) -> Outcome.Failed("HTTP $status$detail")
            else -> Outcome.Refused("HTTP $status$detail")
        }
    }

    /**
     * Ends the session [uid] at once, on the calling thread, with [accessToken] only (DELETE auth/v4 on the plain client):
     * a session a re-authentication replaced while a refresh rotated its tokens (TokenRefreshAuthenticator, the sync
     * preflight), whose new tokens nobody keeps. True when it is ended or Proton no longer accepts it; false when the end
     * failed, which the caller records for the next start (PendingSessionEnds.remember).
     */
    fun endNowBlocking(uid: String, accessToken: String): Boolean {
        val request = Request.Builder()
            .url(ProtonSyncApp.BASE_URL + "auth/v4")
            .delete()
            .header("Authorization", "Bearer $accessToken")
            .header("x-pm-uid", uid)
            .header("x-pm-appversion", ProtonSyncApp.APP_VERSION)
            .header("x-pm-apiversion", "3")
            .header("Accept", "application/vnd.protonmail.v1+json")
            .build()
        return try {
            refreshClient.newCall(request).execute().use { response ->
                val done = response.isSuccessful || response.code == 401
                if (done) SyncLog.i(TAG, "Ended a replaced session refreshed meanwhile (HTTP ${response.code})")
                else SyncLog.w(TAG, "Could not end a replaced session refreshed meanwhile (HTTP ${response.code}); the next start tries again")
                done
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not end a replaced session refreshed meanwhile (${e.javaClass.simpleName}); the next start tries again")
            false
        }
    }

    /**
     * New tokens for the session [uid], from its own [refreshToken] (POST auth/v4/refresh, as TokenRefreshAuthenticator
     * sends it). Proton refusing the refresh token (HTTP 400, 401 or 422, or Code 10013: the session expired or was ended;
     * SessionRefusals.isRefusal) is [Refresh.Refused]; anything else that fails ([Refresh.Failed]) leaves the session
     * valid. The new tokens go to the DELETE that follows and to the caller's onRotated.
     */
    private fun refreshAccessToken(uid: String, refreshToken: String): Refresh {
        val request = Request.Builder()
            .url(ProtonSyncApp.BASE_URL + "auth/v4/refresh")
            .post(gson.toJson(RefreshTokenRequest(refreshToken = refreshToken, uid = uid)).toRequestBody("application/json".toMediaType()))
            .header("x-pm-uid", uid)
            .header("x-pm-appversion", ProtonSyncApp.APP_VERSION)
            .header("x-pm-apiversion", "3")
            .header("Accept", "application/vnd.protonmail.v1+json")
            .build()
        return try {
            refreshClient.newCall(request).execute().use { response ->
                val body = response.body?.string()
                // Code and Error only, never the body: a refresh reply carries tokens.
                val detail = "HTTP ${response.code}" + ProtonApiError.describe(body)
                // The one rule for what a refused refresh is (SessionRefusals.isRefusal, 2.2.10): 400, 401, 422, or Code 10013.
                val code = ProtonApiError.parse(body)?.first
                if (!response.isSuccessful) {
                    return if (SessionRefusals.isRefusal(response.code, code)) Refresh.Refused(detail) else Refresh.Failed(detail)
                }
                val tokens = runCatching { gson.fromJson(body, RefreshTokenResponse::class.java) }.getOrNull()?.takeIf { it.code == 1000 }
                val access = tokens?.accessToken
                val refresh = tokens?.refreshToken
                if (access.isNullOrEmpty() || refresh.isNullOrEmpty()) {
                    if (code == ProtonApiError.CODE_REFRESH_TOKEN_INVALID) Refresh.Refused(detail) else Refresh.Failed(detail)
                } else {
                    Refresh.Token(Tokens(access, refresh))
                }
            }
        } catch (e: Exception) {
            Refresh.Failed(e.javaClass.simpleName)
        }
    }
}
